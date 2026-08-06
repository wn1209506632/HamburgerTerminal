package com.tencent.weishi.root

import com.tencent.weishi.file.NativeFileScanner
import com.tencent.weishi.prefs.AppSettings
import com.tencent.weishi.util.AppExecutors
import com.tencent.weishi.util.AppLog
import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

/**
 * 统一探测 su：区分「展示路径」与「实际执行命令」。
 *
 * KernelSU 等方案在应用里**不能直接 exec** `/data/adb/ksu/bin/su`，
 * 必须通过 PATH 上的 `su`（由管理器注入）；展示仍可为真实安装路径。
 */
object SuResolver {

    private const val TAG = "SuResolver"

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

    private val initLock = Any()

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
    }

    fun hasPersistedCustomPath(): Boolean = appSettings?.useCustomSuPath == true

    fun persistedCustomPath(): String? = appSettings?.customSuPath

    /**
     * 快速同步检查：从 SP 缓存读取 root 状态，**不产生任何子进程**。
     * 返回 null 表示无缓存（需要调用 ensureInitialized 做真正探测）。
     */
    fun isRootedCached(): Boolean? {
        val s = appSettings ?: return null
        val ver = try {
            val ctx = appContext ?: return null
            ctx.packageManager.getPackageInfo(ctx.packageName, 0)?.let {
                @Suppress("DEPRECATION")
                it.longVersionCode.toInt()
            }
        } catch (_: Exception) { null }
        // 缓存存在且版本匹配 → 直接返回
        if (s.suCacheTime > 0L && ver != null && s.suCacheVersion == ver) {
            return s.suCacheRooted
        }
        return null
    }

    /** 清除 SP 中的 su 探测缓存（手动刷新 / 设置变更时调用） */
    fun invalidateSuCache() {
        appSettings?.clearSuCache()
        synchronized(initLock) {
            initialized = false
            cachedDisplayPath = null
            cachedExecBinary = "su"
        }
    }

    fun ensureInitialized() {
        if (initialized) return
        synchronized(initLock) {
            if (initialized) return
            detectAndCache()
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
            synchronized(initLock) {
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
            synchronized(initLock) {
                appSettings?.clearCustomSuPath()
                initialized = false
                cachedDisplayPath = null
                cachedExecBinary = "su"
                if (NativeFileScanner.isAvailable()) {
                    NativeFileScanner.setCustomSuPath(null)
                }
                detectAndCache()
            }
            onComplete?.let { AppExecutors.runOnMain(it) }
        }
    }

    private fun detectAndCache() {
        // 0. 自定义路径优先（不走缓存，直接验证）
        val saved = appSettings?.customSuPath?.takeIf { appSettings?.useCustomSuPath == true }
        if (!saved.isNullOrBlank()) {
            val exec = quickExecForDisplayPath(saved)
            applyCachedPath(saved, exec)
            AppLog.i(TAG, "su loaded from prefs display=$saved exec=$exec")
            return
        }

        // 1. 检查 SP 持久化缓存（避免非 root 设备每次冷启动都跑子进程）
        val settings = appSettings
        if (settings != null) {
            val cachePath = settings.suCachePath
            val cacheExec = settings.suCacheExec
            val cacheTime = settings.suCacheTime
            val cacheVer = settings.suCacheVersion
            val currentVer = try {
                val ctx = appContext
                ctx?.packageManager?.getPackageInfo(ctx.packageName, 0)?.let {
                    @Suppress("DEPRECATION")
                    it.longVersionCode.toInt()
                }
            } catch (_: Exception) { null }

            if (cacheTime > 0L && cachePath != null && cacheExec != null
                && currentVer != null && cacheVer == currentVer
            ) {
                applyCachedPath(cachePath, cacheExec)
                AppLog.i(TAG, "su from SP cache display=$cachePath exec=$cacheExec rooted=${settings.suCacheRooted}")
                return
            }
        }

        // 2. 无缓存 → 真正执行探测（短超时，快速失败）
        val display = detectDisplayPath()
        val exec = resolveExecBinary(display)
        applyCachedPath(display, exec)

        // 3. 探测结果写入 SP 缓存
        val rooted = display != "su" || exec != "su"
        settings?.suCachePath = display
        settings?.suCacheExec = exec
        settings?.suCacheRooted = rooted
        settings?.suCacheTime = System.currentTimeMillis()
        val ver = try {
            val ctx = appContext
            ctx?.packageManager?.getPackageInfo(ctx.packageName, 0)?.let {
                @Suppress("DEPRECATION")
                it.longVersionCode.toInt()
            } ?: 0
        } catch (_: Exception) { 0 }
        if (ver > 0) settings?.suCacheVersion = ver

        AppLog.i(TAG, "su detected & cached display=$display exec=$exec rooted=$rooted")
    }

    private fun applyCachedPath(display: String, exec: String) {
        cachedDisplayPath = display
        cachedExecBinary = exec
        initialized = true
        syncToNative(exec)
        RootShell.invalidateCache()
    }

    private fun syncToNative(execBinary: String) {
        if (NativeFileScanner.isAvailable()) {
            NativeFileScanner.setCustomSuPath(execBinary)
        }
    }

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

    private fun detectDisplayPath(): String {
        queryPathViaWorkingSu()?.let { return it }

        for (candidate in SU_CANDIDATES) {
            if (probeExistsViaSu(candidate)) {
                AppLog.d(TAG, "display path via su: $candidate")
                return candidate
            }
        }

        if (probeDirectId("su")) return "su"
        AppLog.w(TAG, "no display path matched, fallback su")
        return "su"
    }

    private fun resolveExecBinary(displayPath: String): String {
        val quick = quickExecForDisplayPath(displayPath)
        if (quick == "su") return "su"
        if (probeDirectId("su")) return "su"
        if (displayPath != "su" && probeDirectId(displayPath)) return displayPath
        if (genericSuWorks()) return "su"
        return displayPath
    }

    private fun genericSuWorks(): Boolean {
        val out = runSuScript("id") ?: return false
        return out.contains("uid=0")
    }

    private fun queryPathViaWorkingSu(): String? {
        if (!genericSuWorks()) return null
        val script = """
            for p in /sbin/su /data/adb/ksu/bin/su /data/adb/ap/bin/su /data/adb/magisk/su /data/adb/magisk/magisk /system/bin/su /system/xbin/su; do
              if [ -x "${'$'}p" ]; then echo "${'$'}p"; exit 0; fi
            done
            command -v su 2>/dev/null || which su 2>/dev/null || echo su
        """.trimIndent().replace("\n", " ")
        return runSuScript(script)?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    private fun probeDirectId(path: String): Boolean {
        return probeDirectArgv(arrayOf(path, "-c", "id")) ||
            probeDirectArgv(arrayOf(path, "-mm", "-c", "id")) ||
            probeDirectArgv(arrayOf(path, "--mount-master", "-c", "id"))
    }

    private fun probeExistsViaSu(candidate: String): Boolean {
        if (!genericSuWorks()) return false
        val q = RootShell.shellSingleQuote(candidate)
        val out = runSuScript("if [ -x $q ]; then echo 1; fi")?.trim()
        return out == "1"
    }

    private fun runSuScript(script: String): String? {
        for (prefix in listOf(
            arrayOf("su", "-c", script),
            arrayOf("su", "-mm", "-c", script),
            arrayOf("su", "--mount-master", "-c", script)
        )) {
            val r = execCollect(prefix, timeoutMs = 500)
            if (r != null && r.exitCode == 0 && r.stdout.isNotBlank()) {
                return r.stdout
            }
        }
        return null
    }

    private fun probeDirectArgv(argv: Array<String>): Boolean {
        val r = execCollect(argv, timeoutMs = 500) ?: return false
        return r.exitCode == 0 && r.stdout.contains("uid=0")
    }

    private data class ExecOut(val stdout: String, val exitCode: Int)

    private fun execCollect(argv: Array<String>, timeoutMs: Long): ExecOut? {
        return try {
            val proc = ProcessBuilder(*argv)
                .redirectErrorStream(true)
                .apply { environment()["PATH"] = rootPathEnv() }
                .start()
            val out = StringBuilder()
            val t = Thread {
                BufferedReader(InputStreamReader(proc.inputStream, StandardCharsets.UTF_8)).use { br ->
                    br.lineSequence().forEach { out.append(it).append('\n') }
                }
            }
            t.start()
            val finished = proc.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                proc.destroyForcibly()
                t.interrupt()
                return null
            }
            t.join(1_500)
            ExecOut(out.toString(), proc.exitValue())
        } catch (e: Exception) {
            AppLog.w(TAG, "exec failed: ${argv.joinToString(" ")}", e)
            null
        }
    }

    fun rootPathEnv(): String =
        "/data/adb/ksu/bin:/data/adb/ap/bin:/data/adb/magisk:" +
            "/sbin:/su/bin:/su/xbin:/system/sbin:/system/bin:/system/xbin:/vendor/bin:/product/bin"
}
