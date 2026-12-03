package com.tencent.weishi.core.root

import android.content.Context
import com.tencent.weishi.core.common.AppLog

/**
 * SELinux 临时宽容窗口的唯一守门人（P0-2）。
 *
 * 背景：/data/adb 等目录在 Enforcing 下写不进去，旧代码直接在 shell 串里
 * `setenforce 0 && cmd; setenforce 1`，有三个致命问题：
 * 1. 恢复值写死 1 —— 本来主动设成 Permissive 的设备会被改成 Enforcing；
 * 2. RootShell 超时会 `destroyForcibly()` 杀掉 su，shell 串里的恢复语句永远执行不到；
 * 3. 没有任何落盘记录，进程被杀后没人知道设备还停在 Permissive。
 *
 * 现在的约定：
 * - 放宽前必须先 [markPending] 把「原值 + 时间戳」用 commit() 同步写进 SharedPreferences；
 * - 放宽与恢复都只走本对象，业务代码里不再出现裸的 setenforce；
 * - 恢复在 Kotlin 侧 finally 里做（[restoreAndClear]），不依赖 shell 串的收尾；
 * - 下次启动由 [recoverIfNeeded] 兜底：marker 还在就补恢复，超过 [STALE_AFTER_MS] 的
 *   marker 视为异常残留，强制回 Enforcing 并打 error 日志。
 */
object SelinuxGuard {

    private const val TAG = "SelinuxGuard"

    internal const val SP_NAME = "selinux_guard"
    internal const val KEY_MARKER = "pending_marker"

    /** 超过这个时长的 marker 视为异常残留（正常窗口最长 120s，给足 5 倍余量）。 */
    const val STALE_AFTER_MS = 10 * 60 * 1000L

    internal const val MAX_RESTORE_ATTEMPTS = 3

    private const val STATE_ENFORCING = "Enforcing"
    private const val STATE_PERMISSIVE = "Permissive"
    private const val RESTORE_TIMEOUT_MS = 5_000L

    /**
     * 本进程是否正处在宽容窗口内。
     * 启动自检跑在独立线程，若用户启动后立刻触发解压，自检不能把当前窗口的 marker
     * 当成残留清掉——看到窗口活跃就直接跳过。
     */
    @Volatile
    private var windowActive = false

    // ======================== 可注入的抽象（纯 JVM 单测用） ========================

    /** marker 存储抽象；生产实现是 SharedPreferences。 */
    internal interface Store {
        fun read(): String?
        fun write(raw: String?)
    }

    /** getenforce / setenforce 抽象；生产实现走 RootShell。 */
    internal interface Enforcer {
        /** 当前状态（Enforcing / Permissive）；读不到返回 null。 */
        fun current(): String?

        /** 写入目标状态；返回命令是否成功。 */
        fun set(value: String): Boolean
    }

    /** 落盘内容：`<epochMillis>|<Enforcing|Permissive>`。 */
    internal data class Marker(val original: String, val timestampMs: Long) {

        fun encode(): String = "$timestampMs|$original"

        fun isStale(nowMs: Long): Boolean = nowMs - timestampMs > STALE_AFTER_MS

        companion object {
            fun decode(raw: String?): Marker? {
                val s = raw?.trim().orEmpty()
                if (s.isEmpty()) return null
                val sep = s.indexOf('|')
                if (sep <= 0 || sep >= s.length - 1) return null
                val ts = s.substring(0, sep).toLongOrNull() ?: return null
                val original = normalizeState(s.substring(sep + 1)) ?: return null
                return Marker(original, ts)
            }
        }
    }

    /** 只认这两个值；其它（Disabled、空串、乱码）一律返回 null，调用方不得据此放宽。 */
    internal fun normalizeState(raw: String?): String? {
        val v = raw?.trim().orEmpty()
        return when {
            v.equals(STATE_ENFORCING, ignoreCase = true) -> STATE_ENFORCING
            v.equals(STATE_PERMISSIVE, ignoreCase = true) -> STATE_PERMISSIVE
            else -> null
        }
    }

    // ======================== 生产实现 ========================

    private class PrefsStore(ctx: Context) : Store {
        private val sp = ((ctx.applicationContext ?: ctx))
            .getSharedPreferences(SP_NAME, Context.MODE_PRIVATE)

        override fun read(): String? = try {
            sp.getString(KEY_MARKER, null)
        } catch (_: Exception) {
            null
        }

        override fun write(raw: String?) {
            // commit() 同步写：进程可能在 setenforce 0 之后立刻被 SIGKILL，
            // apply() 的异步落盘会丢掉 marker，启动自检就无从恢复。
            val editor = sp.edit()
            if (raw == null) editor.remove(KEY_MARKER) else editor.putString(KEY_MARKER, raw)
            editor.commit()
        }
    }

    private object RootEnforcer : Enforcer {

        override fun current(): String? {
            val r = try {
                RootShell.execSu("getenforce 2>/dev/null", RESTORE_TIMEOUT_MS)
            } catch (_: Exception) {
                return null
            }
            if (r.exitCode != 0) return null
            return normalizeState(r.stdout.lineSequence().firstOrNull())
        }

        override fun set(value: String): Boolean {
            val numeric = if (normalizeState(value) == STATE_ENFORCING) "1" else "0"
            return try {
                RootShell.execSu("setenforce $numeric 2>/dev/null", RESTORE_TIMEOUT_MS).exitCode == 0
            } catch (_: Exception) {
                false
            }
        }
    }

    // ======================== 对外 API ========================

    /**
     * 放宽前落盘 marker：原值 + 当前时间戳，commit() 同步写。
     * 只在原值是 Enforcing / Permissive 时写入；其它值打 error 并拒绝（调用方不得放宽）。
     */
    fun markPending(ctx: Context, original: String) {
        val value = normalizeState(original)
        if (value == null) {
            AppLog.e(TAG, "markPending: invalid SELinux state '$original', refuse to relax")
            return
        }
        markPending(PrefsStore(ctx), value, System.currentTimeMillis())
        windowActive = true
    }

    /** 真正执行 `setenforce 0` 并读回校验；失败返回 false，由调用方决定是否继续。 */
    fun enterPermissive(ctx: Context): Boolean {
        val ok = RootEnforcer.set(STATE_PERMISSIVE)
        val now = RootEnforcer.current()
        val entered = ok && (now == null || now == STATE_PERMISSIVE)
        if (!entered) {
            AppLog.e(TAG, "enterPermissive failed (setOk=$ok, current=$now)")
        } else {
            AppLog.w(TAG, "SELinux relaxed to Permissive for restricted-root window")
        }
        return entered
    }

    /**
     * 读回 marker 里的原值并恢复，成功才清 marker。
     *
     * - 没有 marker → true（无事可做）；
     * - 当前状态已等于目标 → 直接清 marker；
     * - 写回失败 → 重试 [MAX_RESTORE_ATTEMPTS] 次，仍失败则保留 marker 交给下次启动；
     * - marker 超过 [STALE_AFTER_MS] → 不再信任其中的原值，强制 Enforcing 并打 error。
     *
     * @return 设备已处于（或已恢复到）目标状态
     */
    fun restoreAndClear(ctx: Context): Boolean {
        try {
            return restoreAndClear(PrefsStore(ctx), RootEnforcer, System.currentTimeMillis())
        } finally {
            windowActive = false
        }
    }

    /**
     * 启动自检：有残留 marker 就恢复。
     *
     * 主线程只做一次 SharedPreferences 读；真正的 su 恢复放到独立线程，
     * 避免授权弹窗/超时把冷启动拖成 ANR。恢复失败时 marker 保留，下次启动继续。
     */
    fun recoverIfNeeded(ctx: Context) {
        if (windowActive) {
            AppLog.w(TAG, "recoverIfNeeded: permissive window active, skip startup recovery")
            return
        }
        val pending = try {
            PrefsStore(ctx).read()
        } catch (_: Exception) {
            null
        } ?: return
        AppLog.w(TAG, "found pending SELinux marker at startup: $pending")
        Thread({
            val ok = runCatching { restoreAndClear(ctx) }.getOrElse { false }
            if (!ok) AppLog.e(TAG, "startup SELinux recovery failed, marker kept for next launch")
        }, "selinux-guard-recover").apply { isDaemon = true }.start()
    }

    // ======================== 内部核心（纯 JVM 可直接测） ========================

    internal fun markPending(store: Store, original: String, nowMs: Long) {
        val value = normalizeState(original)
        if (value == null) {
            AppLog.e(TAG, "markPending: invalid SELinux state '$original', marker not written")
            return
        }
        store.write(Marker(value, nowMs).encode())
        AppLog.w(TAG, "SELinux marker written: original=$value ts=$nowMs")
    }

    internal fun restoreAndClear(store: Store, enforcer: Enforcer, nowMs: Long): Boolean {
        val raw = store.read() ?: return true
        val marker = Marker.decode(raw)
        if (marker == null) {
            // 不认识的 marker 不动设备状态（可能把用户主动设的 Permissive 改坏），只报错保留。
            AppLog.e(TAG, "unparsable SELinux marker, skip restore: $raw")
            return false
        }
        val stale = marker.isStale(nowMs)
        val target = if (stale) STATE_ENFORCING else marker.original
        if (stale) {
            AppLog.e(
                TAG,
                "stale SELinux marker age=${nowMs - marker.timestampMs}ms " +
                    "(original=${marker.original}), forcing Enforcing"
            )
        }

        val already = enforcer.current()
        if (already != null && already.equals(target, ignoreCase = true)) {
            store.write(null)
            AppLog.i(TAG, "SELinux already $target, marker cleared")
            return true
        }

        repeat(MAX_RESTORE_ATTEMPTS) { attempt ->
            val setOk = enforcer.set(target)
            val now = enforcer.current()
            if (setOk && (now == null || now.equals(target, ignoreCase = true))) {
                store.write(null)
                AppLog.w(TAG, "SELinux restored to $target (attempt ${attempt + 1}), marker cleared")
                return true
            }
            AppLog.w(
                TAG,
                "SELinux restore attempt ${attempt + 1}/$MAX_RESTORE_ATTEMPTS failed " +
                    "(target=$target, current=$now, setOk=$setOk)"
            )
        }
        AppLog.e(TAG, "SELinux restore FAILED after $MAX_RESTORE_ATTEMPTS attempts, marker kept")
        return false
    }

    /** 同步版启动自检（单测用）；返回是否真的执行了恢复并成功。 */
    internal fun recoverIfNeeded(store: Store, enforcer: Enforcer, nowMs: Long): Boolean {
        val raw = store.read() ?: return false
        AppLog.w(TAG, "recoverIfNeeded: pending marker $raw")
        return restoreAndClear(store, enforcer, nowMs)
    }
}
