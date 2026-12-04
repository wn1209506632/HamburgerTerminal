package com.tencent.weishi.core.root

import androidx.core.content.pm.PackageInfoCompat
import com.tencent.weishi.core.root.spi.SuPathBridge
import com.tencent.weishi.core.prefs.AppSettings
import com.tencent.weishi.core.common.AppExecutors
import com.tencent.weishi.core.common.AppLog
import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 统一探测 su：区分「展示路径」与「实际执行命令」。
 *
 * KernelSU 等方案在应用里**不能直接 exec** `/data/adb/ksu/bin/su`，
 * 必须通过 PATH 上的 `su`（由管理器注入）；展示仍可为真实安装路径。
 */
object SuResolver {

    private const val TAG = "SuResolver"

    // ── 超时语义（这次修的核心之一：超时值决定了「有没有 root」的判断对不对） ──

    /**
     * 单次 root 探测的超时。
     * 旧值是 500ms：首次启动时 Magisk/APatch 的授权弹窗还没点，500ms 必然超时，
     * 于是「有 root 但还没授权」被当成「没 root」，而且被写进 SP 长期缓存。
     */
    private const val ROOT_PROBE_TIMEOUT_MS = 3_000L

    /**
     * 首次授权用的显式探测超时：用户需要在弹窗上点一下「允许」，
     * 给足 8s，避免又一次把「还没点」误判成「没有」。
     */
    private const val FIRST_AUTH_PROBE_TIMEOUT_MS = 8_000L

    /** 路径类探测（`su -c` 问 su 装在哪）单次超时；旧值 500ms 对慢设备偏短。 */
    private const val PATH_PROBE_TIMEOUT_MS = 2_000L

    /** 直连 argv 探针（`<path> -c id`）单次超时。 */
    private const val DIRECT_PROBE_TIMEOUT_MS = 1_000L

    /** 路径解析的总预算：候选再多也只花这么久，别把冷启动拖成好几秒。 */
    private const val DETECTION_BUDGET_MS = 4_000L

    /** 等别人探测结果的旁观线程最多等这么久，超时不再陪跑。 */
    private const val DETECT_WAIT_MS = 5_000L

    /** reader 线程 join 的二次超时：进程已销毁后最多再等这么久。 */
    private const val READER_JOIN_MS = 800L

    /**
     * 负缓存（本次没探到 root）的最长存活时间。
     * 见 [isRootedCached] 与 [persistDetection] 的注释：
     * 「false」只是这一次的观测结果，不是永久事实。
     */
    private const val NEGATIVE_CACHE_TTL_MS = 10 * 60 * 1000L

    /** 探测 argv 的候选顺序，与 RootShell 的前缀候选保持一致（先全局 mount namespace）。 */
    private val PROBE_ARGV_VARIANTS: List<List<String>> = listOf(
        listOf("-mm"),
        listOf("--mount-master"),
        emptyList()
    )

    private val SU_CANDIDATES = listOf(
        "/sbin/su",
        "/data/adb/ksu/bin/su",
        "/data/adb/ap/bin/su",
        "/data/adb/magisk/su",
        "/data/adb/magisk/magisk",
        "/debug_ramdisk/su",
        "/system/bin/su",
        "/system/xbin/su",
        "/system/sbin/su",
        "/su/bin/su",
        "/magisk/.core/bin/su"
    )

    @Volatile
    private var cachedDisplayPath: String? = null

    @Volatile
    private var cachedExecBinary: String = "su"

    @Volatile
    private var initialized = false

    /**
     * 唯一的初始化互斥量。
     * 旧实现把「整段探测（多个 su 子进程）」放在锁里，共享的 4 线程 IO 池
     * （双栏列目录 + 预加载）会一起堵在这里，冷启动表现为界面空白数秒。
     * 现在锁内只做标志位读写，进程 IO 一律在锁外做。
     */
    private val initLock = ReentrantLock()
    private val detectSignal = initLock.newCondition()

    /** 是否有线程正在做真探测（guarded by [initLock]）。 */
    private var detectInFlight = false

    @Volatile
    private var appSettings: AppSettings? = null

    @Volatile
    private var appContext: android.content.Context? = null

    /** 在 Application 启动时绑定，用于读取/保存默认 su 路径。 */
    fun bind(settings: AppSettings, context: android.content.Context? = null) {
        appSettings = settings
        appContext = context ?: try {
            // 反射获取 Application 实例（避免直接引用隐藏 API AppGlobals）
            val cls = Class.forName("android.app.ActivityThread")
            val method = cls.getMethod("currentApplication")
            method.invoke(null) as? android.content.Context
        } catch (_: Exception) { null }

        // 每次 App 启动都在后台复核一次 root（长超时；无缓存/负缓存时才真探）。
        // 为什么必须复核：SP 里的 rooted=false 只是「上次某一刻没探到」，不是事实。
        // 旧实现把首启那一刻（Magisk 授权弹窗还没点）的失败当成永久结论并按 versionCode
        // 长期有效，RootShell.isAvailable() 走缓存快速路径恒返回 false，用户重启 App 也翻不了身。
        AppExecutors.executeIo {
            try {
                ensureInitialized()
                // 正缓存（上次真拿到 uid=0）已经可信，不必再起子进程；
                // 只有「无缓存 / 负缓存」才在每次启动重探一次 —— 那正是旧实现把
                // 一次授权超时写成永久结论的场景。这样也避免「每次询问」授权策略的
                // 用户一开 App 就被弹窗。
                if (isRootedCached() != true) probeRootedExplicit(FIRST_AUTH_PROBE_TIMEOUT_MS)
            } catch (e: Exception) {
                AppLog.w(TAG, "startup root probe failed", e)
            }
        }
    }

    fun hasPersistedCustomPath(): Boolean = appSettings?.useCustomSuPath == true

    fun persistedCustomPath(): String? = appSettings?.customSuPath

    /**
     * 快速同步检查：从 SP 缓存读取 root 状态，**不产生任何子进程**。
     * 返回 null 表示「无缓存 / 缓存已过期」，需要调用 ensureInitialized 做真正探测。
     *
     * 缓存策略（修掉的 bug 就在这里）：
     * - 正结果（true）可以长期复用，能省掉每次冷启动的 su 子进程；
     * - 负结果（false）只活 [NEGATIVE_CACHE_TTL_MS]，因为一次超时（授权弹窗没点、
     *   su 守护进程正在重启）和「这台机器永远没有 root」是两件事。旧实现只按
     *   versionCode 判有效，于是首启的误判能活到下次升级；
     * - 版本号变了直接作废（保留原有语义）。
     */
    fun isRootedCached(): Boolean? {
        val s = appSettings ?: return null
        val time = s.suCacheTime
        if (time <= 0L) return null
        val ver = currentVersionCode() ?: return null
        if (s.suCacheVersion != ver) return null
        if (s.suCacheRooted) return true
        val age = System.currentTimeMillis() - time
        return if (age >= 0L && age < NEGATIVE_CACHE_TTL_MS) false else null
    }

    /**
     * 把「已经确认有 root」的结论写回 SP（供 [RootShell] 轻量实探成功 /
     * Native 扫描层外部证据回写调用）。
     *
     * 这是这次 P0 修复的对称面：旧实现只在 `persistDetection` 里写过一次
     * `su_cache_rooted=false`，之后**再没有任何代码把它改回 true**，于是一次误判
     * 就变成了永久事实。现在任何一条确凿证据（实探 uid=0、Native 用 su 列出
     * app 读不到的目录）都能把缓存纠正过来。
     */
    fun noteRootConfirmed() {
        val settings = appSettings ?: return
        settings.suCacheRooted = true
        settings.suCacheTime = System.currentTimeMillis()
        currentVersionCode()?.let { if (it > 0) settings.suCacheVersion = it }
        AppLog.w(TAG, "root confirmed, su SP cache corrected to true")
    }

    /** 清除 SP 中的 su 探测缓存（手动刷新 / 设置变更时调用） */
    fun invalidateSuCache() {
        appSettings?.clearSuCache()
        initLock.withLock {
            initialized = false
            detectInFlight = false
            cachedDisplayPath = null
            cachedExecBinary = "su"
        }
        // 只清 SuResolver 自己的缓存不够：RootShell 里还有一份 argv／可用性缓存，
        // 不清掉的话「手动刷新」看着像没生效。
        RootShell.invalidateCache()
    }

    fun ensureInitialized() {
        if (initialized) return

        // 快路径：自定义路径 / SP 缓存命中 —— 纯 SharedPreferences 读，零子进程。
        if (tryApplyFromPrefs()) return

        // 慢路径：真探测。只让一个线程进去跑进程 IO，其余线程最多等 DETECT_WAIT_MS；
        // 旧实现是整段探测都持锁，4 个 IO 线程全堵在 initLock 上。
        var owner = false
        initLock.withLock {
            if (initialized) return
            if (!detectInFlight) {
                detectInFlight = true
                owner = true
            }
        }
        if (owner) {
            try {
                performDetection()
            } finally {
                initLock.withLock {
                    detectInFlight = false
                    initialized = true
                    detectSignal.signalAll()
                }
            }
        } else {
            awaitDetection()
        }
    }

    /** 旁观线程：等正在探测的那条线程给出结果，最多 [DETECT_WAIT_MS]。 */
    private fun awaitDetection() {
        var left = DETECT_WAIT_MS
        initLock.withLock {
            try {
                while (!initialized && left > 0L) {
                    val start = System.nanoTime()
                    detectSignal.await(left, TimeUnit.MILLISECONDS)
                    val spent = (System.nanoTime() - start) / 1_000_000L
                    left -= if (spent > 0L) spent else 1L
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    fun displaySuPath(): String = cachedDisplayPath ?: "自动探测"

    fun execSuBinary(): String = cachedExecBinary

    fun resolvedSuPath(): String = execSuBinary()

    /**
     * 设置自定义 su（后台执行，避免主线程 probe 卡死）。
     */
    fun applyCustomSuPath(path: String, onComplete: (() -> Unit)? = null) {
        val trimmed = path.trim()
        if (trimmed.isEmpty()) {
            onComplete?.let { AppExecutors.runOnMain(it) }
            return
        }
        AppExecutors.executeIo {
            val exec = quickExecForDisplayPath(trimmed)
            initLock.withLock {
                appSettings?.customSuPath = trimmed
                applyCachedPath(trimmed, exec)
                AppLog.i(TAG, "custom su saved display=$trimmed exec=$exec")
            }
            RootShell.invalidateCache()
            onComplete?.let { AppExecutors.runOnMain(it) }
        }
    }

    fun reset(onComplete: (() -> Unit)? = null) {
        AppExecutors.executeIo {
            initLock.withLock {
                appSettings?.clearCustomSuPath()
                initialized = false
                detectInFlight = false
                cachedDisplayPath = null
                cachedExecBinary = "su"
                // 原来的 NativeFileScanner.isAvailable() 前置判断搬进了 SuPathBridge：
                // sink 未注册 / native 库未加载时同样什么都不做。
                SuPathBridge.publish(null)
            }
            RootShell.invalidateCache()
            // 真探测放在锁外：旧实现在锁内跑完整的 detectAndCache，设置页点一下
            // 「重置」就把整个 IO 池堵住了。
            runCatching { ensureInitialized() }
            onComplete?.let { AppExecutors.runOnMain(it) }
        }
    }

    /**
     * 真正的探测流程（调用方必须是拿到 [detectInFlight] 的那条线程）。
     * 顺序：解析路径 → 立刻放行等待者 → 再探「到底有没有 root」→ 落缓存。
     * root 探测可能要等授权弹窗（秒级），不能让双栏列表陪着等。
     */
    private fun performDetection() {
        val deadline = System.nanoTime() + DETECTION_BUDGET_MS * 1_000_000L
        val display = detectDisplayPath(deadline)
        val exec = resolveExecBinary(display, deadline)
        applyCachedPath(display, exec)
        releaseWaiters()

        val rooted = probeRootedExplicit(ROOT_PROBE_TIMEOUT_MS)
        persistDetection(display, exec, rooted)
        AppLog.i(TAG, "su detected display=$display exec=$exec rooted=$rooted")
    }

    private fun releaseWaiters() {
        initLock.withLock {
            initialized = true
            detectSignal.signalAll()
        }
    }

    /**
     * 零成本装载：自定义路径 / SP 缓存命中时直接应用，不产生子进程。
     * @return true 表示已 initialized，调用方不必再探测。
     */
    private fun tryApplyFromPrefs(): Boolean {
        val settings = appSettings

        // 0. 自定义路径优先（不走自动探测缓存）
        val saved = settings?.customSuPath?.takeIf { settings.useCustomSuPath }
        if (!saved.isNullOrBlank()) {
            val exec = quickExecForDisplayPath(saved)
            applyCachedPath(saved, exec)
            AppLog.i(TAG, "su loaded from prefs display=$saved exec=$exec")
            return true
        }

        // 1. 检查 SP 持久化缓存（避免非 root 设备每次冷启动都跑子进程）
        if (settings != null && settings.suCacheTime > 0L) {
            val cachePath = settings.suCachePath
            val cacheExec = settings.suCacheExec
            if (cachePath != null && cacheExec != null) {
                val currentVer = currentVersionCode()
                if (currentVer != null && settings.suCacheVersion == currentVer) {
                    applyCachedPath(cachePath, cacheExec)
                    AppLog.i(
                        TAG,
                        "su from SP cache display=$cachePath exec=$cacheExec rooted=${settings.suCacheRooted}"
                    )
                    return true
                }
            }
        }
        return false
    }

    /**
     * 写 SP 缓存。语义边界（这次修的 bug 的核心）：
     * - path/exec 描述「怎么调 su」，与「有没有 root」无关，可以长期缓存；
     * - rooted=false 只是「这一次没探到」，所以同时写入 suCacheTime，由
     *   [isRootedCached] 按 [NEGATIVE_CACHE_TTL_MS] 做过期，并且每次 App 启动
     *   都会再跑一次显式探测覆盖它 —— 绝不允许它变成永久结论。
     */
    private fun persistDetection(display: String, exec: String, rooted: Boolean) {
        val settings = appSettings ?: return
        settings.suCachePath = display
        settings.suCacheExec = exec
        settings.suCacheRooted = rooted
        settings.suCacheTime = System.currentTimeMillis()
        currentVersionCode()?.let { if (it > 0) settings.suCacheVersion = it }
        // 刚拿到「有 root」的结论时，顺手清掉 RootShell 里可能已经缓存的 false
        // （并发首次调用可能在探测完成前就把结果缓存成不可用），否则要等它的
        // 10s 负 TTL 过期才生效，用户会看到「刚给了 root 权限，界面还是不行」。
        if (rooted) RootShell.invalidateCache()
    }

    /**
     * 读取 versionCode。
     *
     * minSdk 是 26，而 `PackageInfo.longVersionCode` 是 API 28 才有的方法：
     * 直接调用会让 lintDebug 报 NewApi **硬错**（`@Suppress("DEPRECATION")` 压不住
     * NewApi），并且在 API 26/27 真机上抛 NoSuchMethodError —— 那是 Error，
     * `catch (Exception)` 抓不到，会直接崩进程。
     * PackageInfoCompat 内部自带 SDK_INT 分支（>=28 用 longVersionCode，否则用弃用的
     * versionCode），所以这里统一走它，三处调用点一次收敛成一个函数。
     */
    @Suppress("DEPRECATION")
    private fun currentVersionCode(): Int? {
        val ctx = appContext ?: return null
        return try {
            val pi = ctx.packageManager.getPackageInfo(ctx.packageName, 0) ?: return null
            PackageInfoCompat.getLongVersionCode(pi).toInt()
        } catch (_: Exception) {
            null
        }
    }

    private fun applyCachedPath(display: String, exec: String) {
        cachedDisplayPath = display
        cachedExecBinary = exec
        initialized = true
        syncToNative(exec)
        RootShell.invalidateCache()
    }

    private fun syncToNative(execBinary: String) = SuPathBridge.publish(execBinary)

    /**
     * 自定义路径时快速推断执行体，不做多次 ProcessBuilder（防卡死）。
     */
    private fun quickExecForDisplayPath(display: String): String {
        if (display == "su") return "su"
        val lower = display.lowercase()
        if (lower.contains("/ksu/") ||
            lower.contains("/magisk/") ||
            lower.contains("/ap/bin/") ||
            lower.contains("/adb/")
        ) {
            return "su"
        }
        return display
    }

    private fun detectDisplayPath(deadline: Long): String {
        // su 到底能不能用，只问一次。
        // 旧实现在 11 个候选的循环里每个候选都重跑一遍 genericSuWorks()，
        // 非 root 设备上一次冷启动就是几十次子进程，白白烧掉整个探测预算。
        val suUsable = genericSuWorks(timeoutMs(deadline))
        queryPathViaWorkingSu(suUsable, deadline)?.let { return it }

        if (suUsable) {
            for (candidate in SU_CANDIDATES) {
                if (timeoutMs(deadline, DIRECT_PROBE_TIMEOUT_MS) < 400L) break
                if (probeExistsViaSu(candidate, deadline)) {
                    AppLog.d(TAG, "display path via su: $candidate")
                    return candidate
                }
            }
        }

        if (probeDirectId("su", deadline)) return "su"
        AppLog.w(TAG, "no display path matched, fallback su")
        return "su"
    }

    private fun resolveExecBinary(displayPath: String, deadline: Long): String {
        val quick = quickExecForDisplayPath(displayPath)
        if (quick == "su") return "su"
        if (probeDirectId("su", deadline)) return "su"
        if (displayPath != "su" && probeDirectId(displayPath, deadline)) return displayPath
        if (genericSuWorks(timeoutMs(deadline))) return "su"
        return displayPath
    }

    /**
     * 「有 root」的判定：只看真实命令输出（`id` 里出现 uid=0）。
     * 旧实现用 `display != "su" || exec != "su"` 的路径启发式推断 —— 既判不出
     * 「su 存在但没授权」，也会在 su 就装在默认路径时判成没有 root。
     *
     * @param budgetMs 所有尝试共享的总预算；首次授权传 [FIRST_AUTH_PROBE_TIMEOUT_MS]。
     * @return 只有真拿到 uid=0 才是 true；超时/失败一律 false，交给短 TTL 负缓存处理。
     */
    @Synchronized
    private fun probeRootedExplicit(budgetMs: Long): Boolean {
        val exec = cachedExecBinary
        val deadline = System.nanoTime() + budgetMs * 1_000_000L
        for (extra in PROBE_ARGV_VARIANTS) {
            val left = (deadline - System.nanoTime()) / 1_000_000L
            // 预算用尽就不再试：继续等只会让调用方以为卡死。
            if (left < 500L) break
            if (runIdCheck(exec, left, extra)) return true
        }
        return false
    }

    private fun runIdCheck(execBinary: String, timeoutMs: Long, extra: List<String>): Boolean {
        val argv = ArrayList<String>(3 + extra.size)
        argv.add(execBinary)
        argv.addAll(extra)
        argv.add("-c")
        argv.add("id")
        val r = execCollect(argv.toTypedArray(), timeoutMs) ?: return false
        return r.exitCode == 0 && r.stdout.contains("uid=0")
    }

    private fun genericSuWorks(timeoutMs: Long): Boolean {
        if (timeoutMs < 400L) return false
        val out = runSuScript("id", timeoutMs) ?: return false
        return out.contains("uid=0")
    }

    private fun queryPathViaWorkingSu(suUsable: Boolean, deadline: Long): String? {
        if (!suUsable) return null
        val script = """
            for p in /sbin/su /data/adb/ksu/bin/su /data/adb/ap/bin/su /data/adb/magisk/su /data/adb/magisk/magisk /system/bin/su /system/xbin/su; do
              if [ -x "${'$'}p" ]; then echo "${'$'}p"; exit 0; fi
            done
            command -v su 2>/dev/null || which su 2>/dev/null || echo su
        """.trimIndent().replace("\n", " ")
        return runSuScript(script, timeoutMs(deadline))?.lineSequence()
            ?.firstOrNull { it.isNotBlank() }?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    private fun probeDirectId(path: String, deadline: Long): Boolean {
        val budget = timeoutMs(deadline, DIRECT_PROBE_TIMEOUT_MS)
        if (budget < 400L) return false
        return probeDirectArgv(arrayOf(path, "-c", "id"), budget) ||
            probeDirectArgv(arrayOf(path, "-mm", "-c", "id"), budget) ||
            probeDirectArgv(arrayOf(path, "--mount-master", "-c", "id"), budget)
    }

    /** 调用方已确认 su 可用（[genericSuWorks]），这里只问「这个路径存在且可执行吗」。 */
    private fun probeExistsViaSu(candidate: String, deadline: Long): Boolean {
        val q = RootShell.shellSingleQuote(candidate)
        val out = runSuScript("if [ -x $q ]; then echo 1; fi", timeoutMs(deadline))?.trim()
        return out == "1"
    }

    /**
     * 依次试 `su -c` / `su -mm -c` / `su --mount-master -c`，总耗时不超过 budgetMs。
     * 旧实现是「每个前缀各 500ms」，非 root 设备上三次全超时，还会被上层循环放大。
     */
    private fun runSuScript(script: String, budgetMs: Long): String? {
        if (budgetMs < 400L) return null
        val deadline = System.nanoTime() + budgetMs * 1_000_000L
        for (prefix in listOf(
            arrayOf("su", "-c", script),
            arrayOf("su", "-mm", "-c", script),
            arrayOf("su", "--mount-master", "-c", script)
        )) {
            val left = (deadline - System.nanoTime()) / 1_000_000L
            if (left < 400L) break
            val r = execCollect(prefix, timeoutMs = left)
            if (r != null && r.exitCode == 0 && r.stdout.isNotBlank()) {
                return r.stdout
            }
        }
        return null
    }

    private fun probeDirectArgv(argv: Array<String>, timeoutMs: Long): Boolean {
        val r = execCollect(argv, timeoutMs) ?: return false
        return r.exitCode == 0 && r.stdout.contains("uid=0")
    }

    /** 取「不超过单次上限、也不超过探测总预算」的超时。 */
    private fun timeoutMs(deadline: Long, capMs: Long = PATH_PROBE_TIMEOUT_MS): Long {
        val left = (deadline - System.nanoTime()) / 1_000_000L
        return if (left < capMs) left else capMs
    }

    private data class ExecOut(val stdout: String, val exitCode: Int)

    /**
     * 线程安全的输出缓冲。
     * 旧实现是 reader 线程往裸 StringBuilder 里 append，主线程 `join(1500)` 之后直接
     * toString()：join 有超时，reader 可能还活着，于是两边并发读写同一个 StringBuilder，
     * 读到半截行甚至抛 StringIndexOutOfBounds。
     * 现在写侧同步；超时路径直接 discard()，此后所有 append 被丢弃，读侧拿到空串。
     */
    private class OutBuf {
        private val sb = StringBuilder()
        private var discarded = false

        @Synchronized
        fun appendLine(line: String) {
            if (!discarded) sb.append(line).append('\n')
        }

        @Synchronized
        fun discard() {
            discarded = true
            sb.setLength(0)
        }

        @Synchronized
        fun text(): String = if (discarded) "" else sb.toString()
    }

    private fun execCollect(argv: Array<String>, timeoutMs: Long): ExecOut? {
        if (timeoutMs < 200L) return null
        val budget = timeoutMs.coerceAtMost(30_000L)
        return try {
            val proc = ProcessBuilder(*argv)
                .redirectErrorStream(true)
                .apply { environment()["PATH"] = rootPathEnv() }
                .start()
            val buf = OutBuf()
            val t = Thread({
                try {
                    BufferedReader(InputStreamReader(proc.inputStream, StandardCharsets.UTF_8)).use { br ->
                        br.lineSequence().forEach { buf.appendLine(it) }
                    }
                } catch (_: Exception) {
                }
            }, "su-probe-out")
            t.isDaemon = true
            t.start()
            val finished = proc.waitFor(budget, TimeUnit.MILLISECONDS)
            if (!finished) {
                // 超时：先销毁进程，再丢弃缓冲（写侧从此被挡住），最后才 join。
                // 顺序不能反 —— 先 join 再 discard 的话，join 期间 reader 还在往里写。
                proc.destroyForcibly()
                buf.discard()
                t.interrupt()
                t.join(READER_JOIN_MS)
                return null
            }
            t.join(READER_JOIN_MS)
            ExecOut(buf.text(), proc.exitValue())
        } catch (e: Exception) {
            AppLog.w(TAG, "exec failed: ${argv.joinToString(" ")}", e)
            null
        }
    }

    fun rootPathEnv(): String =
        "/data/adb/ksu/bin:/data/adb/ap/bin:/data/adb/magisk:" +
            "/sbin:/su/bin:/su/xbin:/system/sbin:/system/bin:/system/xbin:/vendor/bin:/product/bin"
}
