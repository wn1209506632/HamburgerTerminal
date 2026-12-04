package com.tencent.weishi.file

import android.os.Environment
import com.tencent.weishi.core.root.RootShell
import com.tencent.weishi.core.root.SelinuxGuard
import com.tencent.weishi.core.common.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock

/** 保留旧名，等价于 [ArchiveEntryMeta]，ArchiveBrowserPane 等 UI 无需改动字段名。 */
typealias ZipChildEntry = ArchiveEntryMeta

/**
 * 压缩与解压缩统一入口。
 *
 * 路径分流策略（核心，不依赖 7z 二进制）：
 * - 源在隔离目录（Android/data/obb）→ su cp 源到 app cache → app 读 cache 副本
 * - 普通目标目录 → 纯 Java commons-compress，性能最优
 * - 受限目标目录 → chmod 放开 → Java 解压；SELinux 阻断则降级 cache+su cp
 *
 * 彻底不依赖设备上的 7z / busybox 二进制。
 */
object ArchiveUtils {

    private const val TAG = "ArchiveUtils"

    /** 缓存中转目录名（`context.cacheDir/archive-stage/`）。 */
    private const val STAGE_DIR_NAME = "archive-stage"

    /** 纯 Java 操作符（commons-compress）。 */
    private val javaOp = PureJavaArchiveOperator()

    /** Root 二进制操作符（7z 命令行兜底）。 */
    private val rootOp = RootBinaryArchiveOperator()

    /** 按目标目录绝对路径做内存锁，防止并发解压/压缩导致 chmod 时序竞争。 */
    private val chmodLocks = ConcurrentHashMap<String, Mutex>()

    // ======================== 路径判断（核心路由） ========================

    /**
     * 判断目标路径是否需要启用 Root 处理。
     *
     * - false：App 沙箱（filesDir / cacheDir）、Download 目录 → 直接 Java commons-compress
     * - true：第三方 Android/data、外置任意文件夹等受限目录 → 直接 root 链路
     *
     * 不再先尝试 Java 写入失败再降级，而是根据路径直接分流。
     */
    fun needRootForWrite(path: String): Boolean {
        val abs = File(path).absolutePath
        val ctx = appContext()
        val appData = ctx.filesDir.absolutePath
        val appCache = ctx.cacheDir.absolutePath
        val appExternal = ctx.getExternalFilesDir(null)?.absolutePath
        val downloadDir = Environment.getExternalStoragePublicDirectory(
            Environment.DIRECTORY_DOWNLOADS
        ).absolutePath

        if (abs.startsWith(appData) || abs.startsWith(appCache)) return false
        if (abs.startsWith(downloadDir)) return false
        if (appExternal != null && abs.startsWith(appExternal)) return false

        // 其余全部判定需要 root（含 Android/data 第三方包、外置存储任意目录等）
        return true
    }

    /**
     * 判断路径是否属于【视图隔离目录】：第三方 Android/data / Android/obb。
     *
     * 普通 uid 读取会得到虚假 stat、0 字节文件流，必须 root 进程才能拿到真实信息。
     * 本应用自己的 Android/data 不算隔离（可以正常读写）。
     */
    fun isViewIsolatedPath(path: String): Boolean {
        val abs = File(path).absolutePath
        val ctx = appContext()
        // 本 app 自己的 Android/data 不隔离
        val myExternal = ctx.getExternalFilesDir(null)?.absolutePath
        if (myExternal != null && abs.startsWith(myExternal)) return false

        // 匹配 /storage/emulated/0/Android/data/、/sdcard/Android/data/、
        // /storage/*/Android/data/ 等多种路径形式
        val hasAndroidData = abs.contains("/Android/data/") || abs.contains("/Android/obb/")
        if (!hasAndroidData) return false

        return abs.contains("/storage/") || abs.contains("/sdcard/")
    }

    /**
     * 判断路径是否属于 SELinux 高度受限目录（如 /data/adb/）。
     *
     * 这些目录的 SELinux context 为 adb_data_file / magisk_file 等，
     * 即使 chmod 777 + su cp 也会被 SELinux 拦截，需要专用的四层降级链路。
     */
    fun isAdbRestrictedPath(path: String): Boolean {
        val abs = File(path).absolutePath
        return abs.startsWith("/data/adb/") || abs.startsWith("/data/adb")
            || abs.contains("/data/adb/")
    }

    /** 获取应用 Context。 */
    private fun appContext(): android.content.Context {
        val cls = Class.forName("android.app.ActivityThread")
        val method = cls.getMethod("currentApplication")
        return method.invoke(null) as android.content.Context
    }

    // ======================== 格式检测 ========================

    /** 检测文件的归档格式。 */
    fun detectFormat(file: File): ArchiveFormat = ArchiveFormat.detect(file)

    /**
     * 判断文件是否为可处理的归档。
     * 扩展到所有已知格式（zip/jar/apk/7z/rar/tar/gz/bz2/xz/zst 及其组合）。
     */
    fun isArchive(file: File): Boolean = detectFormat(file).isKnown()

    /**
     * 判断文件是否需要 Root 才能处理（RAR / 加密 7z）。
     * UI 可据此显示友好提示。
     */
    fun needsRootForFormat(file: File): Boolean {
        val fmt = detectFormat(file)
        if (fmt.requiresRootBinary()) return true
        if (fmt == ArchiveFormat.SEVEN_Z && ArchiveFormat.isEncrypted7z(file)) return true
        return false
    }

    // ======================== 浏览（列出子项） ========================

    /**
     * 列出归档内指定前缀下的直接子项（通用版，支持所有格式）。
     *
     * 读路径分流：
     * - 原文件能直读 → 纯 Java（和以前一样，`/sdcard/Download` 走这条）；
     * - 受限目录（`/data/adb`、第三方 `Android/data` 等）读不动 → su 拷副本到
     *   `cacheDir/archive-read/` 再解析，中文/特殊字符文件名不会像 `7z l` 文本那样乱。
     */
    suspend fun listArchiveChildren(
        archive: File, prefix: String = ""
    ): List<ArchiveEntryMeta> = withContext(Dispatchers.IO) {
        val format = detectFormat(archive)
        if (!format.isKnown()) return@withContext emptyList()

        val source = when (val probe = ArchiveReadCache.probe(archive)) {
            is ArchiveReadCache.Probe.Direct -> probe.file
            is ArchiveReadCache.Probe.NeedsCopy -> when (val outcome = ArchiveReadCache.materialize(archive)) {
                is ArchiveReadCache.Outcome.Ready -> outcome.file
                is ArchiveReadCache.Outcome.Failed -> {
                    AppLog.w(TAG, "listArchiveChildren: copy failed: ${outcome.reason}")
                    return@withContext emptyList()
                }
            }
            is ArchiveReadCache.Probe.Blocked -> {
                AppLog.w(TAG, "listArchiveChildren: unreadable: ${probe.reason}")
                return@withContext emptyList()
            }
        }

        if (format.isJavaReadable()) {
            javaOp.listChildren(source, prefix, format)
        } else if (RootShell.isAvailable()) {
            rootOp.listChildren(source, prefix, format)
        } else {
            emptyList()
        }
    }

    /**
     * 保留旧 API 名：列出 ZIP 内子项。现在内部支持所有格式。
     */
    suspend fun listZipChildren(archive: File, prefix: String = ""): List<ZipChildEntry> =
        listArchiveChildren(archive, prefix)

    // ======================== 操作符选择 ========================

    private fun operatorFor(format: ArchiveFormat, file: File? = null): ArchiveOperator {
        return when {
            file != null && isViewIsolatedPath(file.absolutePath) -> rootOp
            format == ArchiveFormat.RAR -> rootOp
            format == ArchiveFormat.SEVEN_Z && file != null && ArchiveFormat.isEncrypted7z(file) -> rootOp
            else -> javaOp
        }
    }

    // ======================== 解压 ========================

    /**
     * 全量解压（通用版，支持所有格式）。
     *
     * 路径分流：
     * - 源在隔离目录 → su cp 到 cache → Java 解压
     * - 普通目标 → 直接 Java commons-compress
     * - 受限目标 → chmod 放开 → Java 解压；失败则降级 cache+su cp
     */
    suspend fun extractArchive(
        archive: File, targetDir: File,
        onProgress: ((Long, Long) -> Unit)? = null
    ): Boolean = withContext(Dispatchers.IO) {
        val startedAt = System.currentTimeMillis()
        val format = detectFormat(archive)
        // P0 埋点：源 / 目标 / 格式 / 走哪条链（副本 or 中转 or 直读）
        val route = when {
            !format.isKnown() -> "unknown-format"
            isAdbRestrictedPath(targetDir.absolutePath) -> "adb-restricted-root"
            isViewIsolatedPath(archive.absolutePath) -> "isolated-source"
            needRootForWrite(targetDir.absolutePath) -> "root-chmod"
            format.isJavaReadable() -> "java-direct"
            else -> "java-unsupported"
        }
        AppLog.i(TAG, "解压开始 src=${archive.absolutePath} dst=${targetDir.absolutePath} format=$format route=$route")
        val ok = try {
            extractArchiveInner(archive, targetDir, format, onProgress)
        } catch (e: Exception) {
            AppLog.e(TAG, "解压异常 src=${archive.absolutePath} dst=${targetDir.absolutePath}", e)
            logIfPermissionFailure("extract", targetDir.absolutePath, e)
            false
        }
        AppLog.i(
            TAG,
            "解压结束 ok=$ok 耗时=${System.currentTimeMillis() - startedAt}ms " +
                "route=$route src=${archive.absolutePath} dst=${targetDir.absolutePath}"
        )
        ok
    }

    /** [extractArchive] 的实现体：只做分流，埋点在外层统一做。 */
    private suspend fun extractArchiveInner(
        archive: File, targetDir: File, format: ArchiveFormat,
        onProgress: ((Long, Long) -> Unit)?,
    ): Boolean {
        // ★★ 最高优先级：目标在 /data/adb 等 SELinux 高度受限目录 → 四层专用链路
        if (isAdbRestrictedPath(targetDir.absolutePath)) {
            return extractToAdbRestricted(
                archive, targetDir, format, onProgress, false, emptyList()
            )
        }

        // ★ 源文件在隔离目录：app 进程打不开源压缩包，源侧必须 root 处理
        if (isViewIsolatedPath(archive.absolutePath)) {
            return extractFromIsolatedSource(archive, targetDir, format, onProgress, false)
        }

        // 源在 /data/adb 等 SELinux 受限目录：先用 su 拷的可读副本（只读出，不写归档）
        val readArchive = readableSourceOf(archive)

        if (needRootForWrite(targetDir.absolutePath)) {
            // 受限目标目录：走 root-chmod 主路径
            return stagedExtractRootChmod(readArchive, targetDir, format, onProgress, false)
        }

        // 普通目录：直接 Java
        if (format.isJavaReadable()) {
            val result = javaOp.extractAll(readArchive, targetDir, format, onProgress)
            if (result.isSuccess) return true
            AppLog.w(TAG, "Java extractAll failed: ${result.exceptionOrNull()?.message}")
        }
        return false
    }

    /** 保留旧 API 名：解压 ZIP。现在内部支持所有格式。 */
    suspend fun extractZip(zipFile: File, targetDir: File): Boolean =
        extractArchive(zipFile, targetDir)

    /**
     * 权限类失败的统一埋点：EROFS / EACCES / SELinux。
     *
     * 这三类是「看起来莫名其妙」的失败主因（目标在只读分区、模式位不对、SELinux 策略拦截），
     * 用户看到的只有「操作失败」，日志里必须带上**路径 + 具体 errno 文本**才能定位。
     */
    internal fun logIfPermissionFailure(op: String, path: String, e: Throwable?) {
        if (e == null) return
        val text = buildString {
            var cur: Throwable? = e
            var depth = 0
            while (cur != null && depth < 5) {
                append(cur.message ?: "").append(' ')
                cur = cur.cause
                depth++
            }
        }
        val kind = when {
            text.contains("EROFS", true) || text.contains("Read-only", true) -> "EROFS(只读分区)"
            text.contains("EACCES", true) || text.contains("Permission denied", true) -> "EACCES(权限不足)"
            text.contains("SELinux", true) || text.contains(" avc", true) -> "SELinux 拦截"
            else -> return
        }
        AppLog.e("ArchiveUtils", "权限失败[$kind] op=$op path=$path detail=${e.message}", e)
    }

    /**
     * 解压归档内指定条目（通用版）。
     * @param selectionPaths 归档内路径，目录以 `/` 结尾。
     */
    suspend fun extractArchiveEntries(
        archive: File, targetDir: File, selectionPaths: Collection<String>,
        onProgress: ((Long, Long) -> Unit)? = null
    ): Boolean = withContext(Dispatchers.IO) {
        val format = detectFormat(archive)
        if (!format.isKnown()) return@withContext false

        // ★★ 最高优先级：目标在 /data/adb 等 SELinux 高度受限目录 → 四层专用链路
        if (isAdbRestrictedPath(targetDir.absolutePath)) {
            return@withContext extractToAdbRestricted(
                archive, targetDir, format, onProgress, true, selectionPaths
            )
        }

        // ★ 源文件在隔离目录
        if (isViewIsolatedPath(archive.absolutePath)) {
            return@withContext extractFromIsolatedSource(
                archive, targetDir, format, onProgress, true, selectionPaths
            )
        }

        // 源在 /data/adb 等 SELinux 受限目录：先用 su 拷的可读副本
        val readArchive = readableSourceOf(archive)

        if (needRootForWrite(targetDir.absolutePath)) {
            return@withContext stagedExtractRootChmod(
                readArchive, targetDir, format, onProgress, true, selectionPaths
            )
        }

        if (format.isJavaReadable()) {
            val result = javaOp.extractEntries(readArchive, targetDir, selectionPaths, format, onProgress)
            if (result.isSuccess) return@withContext true
            AppLog.w(TAG, "Java extractEntries failed: ${result.exceptionOrNull()?.message}")
        }
        false
    }

    /** 保留旧 API 名：解压 ZIP 内指定条目。 */
    suspend fun extractZipEntries(
        zipFile: File, targetDir: File, selectionPaths: Collection<String>
    ): Boolean = extractArchiveEntries(zipFile, targetDir, selectionPaths)

    // ======================== Root-chmod 主解压链路 ========================

    /**
     * Root 主解压链路：chmod 放开目录 + App 进程 commons-compress 解压。
     *
     * 所有 IO 在 App 进程，只使用 root 做 stat/chmod/mkdir，不做文件拷贝、不做解压。
     * 这是最高性能路径。
     *
     * SELinux 阻断或 Java 解压失败时降级到 cache+su cp 方案。
     */
    private suspend fun stagedExtractRootChmod(
        archive: File, targetDir: File, format: ArchiveFormat,
        onProgress: ((Long, Long) -> Unit)?,
        entriesOnly: Boolean,
        selectionPaths: Collection<String> = emptyList()
    ): Boolean = withContext(Dispatchers.IO) {
        val absPath = targetDir.absolutePath
        val lock = chmodLocks.computeIfAbsent(absPath) { Mutex() }

        try {
            lock.withLock {
                doChmodExtract(archive, targetDir, format, onProgress, entriesOnly, selectionPaths)
            }
        } finally {
            chmodLocks.remove(absPath)
        }
    }

    /** chmod 方案核心逻辑（在锁内执行）。 */
    private suspend fun doChmodExtract(
        archive: File, targetDir: File, format: ArchiveFormat,
        onProgress: ((Long, Long) -> Unit)?,
        entriesOnly: Boolean,
        selectionPaths: Collection<String>
    ): Boolean {
        val absPath = targetDir.absolutePath
        var origMode: String? = null
        var dirCreatedByUs = false

        try {
            // 1) root 处理目标目录：不存在则创建，存在则读取原始权限
            if (!targetDir.exists()) {
                if (!RootShell.mkdir(absPath)) {
                    throw RootExecuteException("Failed to create target directory: $absPath")
                }
                dirCreatedByUs = true
            } else {
                origMode = readDirModeAsRoot(absPath)
                AppLog.d(TAG, "Chmod: original mode for $absPath = $origMode")
            }

            // 2) root chmod 777 放开 DAC 权限
            val q = RootShell.shellSingleQuote(absPath)
            val chmodResult = RootShell.execSu("chmod 777 $q 2>&1", 10_000L)
            if (chmodResult.exitCode != 0) {
                throw RootExecuteException("chmod 777 failed: exitCode=${chmodResult.exitCode}")
            }

            // 3) 探针检测：确认 App 进程真正可写（SELinux 拦截会在这里暴露）
            if (!probeDirWritable(targetDir)) {
                AppLog.w(TAG, "Chmod: probe failed after chmod 777 → SELinux blocking, fallback to cache+su cp")
                restoreMode(absPath, origMode, dirCreatedByUs)
                return extractViaCacheAndRootCopy(archive, targetDir, format, onProgress, entriesOnly, selectionPaths)
            }

            // 4) App 进程直接 Java 解压，全部 IO 在 App 进程，性能最优
            val javaResult = if (entriesOnly) {
                javaOp.extractEntries(archive, targetDir, selectionPaths, format, onProgress)
            } else {
                javaOp.extractAll(archive, targetDir, format, onProgress)
            }

            if (javaResult.isSuccess) {
                AppLog.i(TAG, "Chmod extraction succeeded for $absPath")
                return true
            }

            // Java 解压失败（非权限原因），降级 cache+su cp
            AppLog.w(TAG, "Chmod: Java extract failed (${javaResult.exceptionOrNull()?.message}), fallback to cache+su cp")
            return extractViaCacheAndRootCopy(archive, targetDir, format, onProgress, entriesOnly, selectionPaths)

        } catch (e: Exception) {
            AppLog.e(TAG, "Chmod: unexpected error during Java extract, fallback to cache+su cp", e)
            restoreMode(absPath, origMode, dirCreatedByUs)
            return extractViaCacheAndRootCopy(archive, targetDir, format, onProgress, entriesOnly, selectionPaths)
        } finally {
            // 5) 恢复原始权限（仅在 Java 解压路径内提前 return 时执行；
            //    若已走 fallback 分支，restoreMode 已在 catch/probe 分支中调用）
            restoreMode(absPath, origMode, dirCreatedByUs)
        }
    }

    /**
     * 恢复目录原始权限（P1-5）。
     *
     * 不变量：`chmod 777` 只允许存在于解压/压缩窗口内，函数返回前必须恢复。
     * - 目录是我们新建的 → 没有原值可读，统一回落到 755（旧实现直接 skip，把 777 留在磁盘上）；
     * - 目录本来就在 → 恢复读到的原值；读不到（origMode=null）就不动，避免把别人的目录降权。
     * 失败重试 3 次并落可查日志。
     */
    private fun restoreMode(absPath: String, origMode: String?, dirCreatedByUs: Boolean) {
        val targetMode = when {
            dirCreatedByUs -> origMode?.takeIf { it.isNotBlank() } ?: "755"
            !origMode.isNullOrBlank() -> origMode
            else -> return
        }
        // 日志只留目录名，避免 release logcat 里出现完整路径（P1-4）
        val shown = absPath.substringAfterLast('/')
        runCatching {
            val q = RootShell.shellSingleQuote(absPath)
            repeat(3) { attempt ->
                val r = RootShell.execSu("chmod $targetMode $q 2>&1", 10_000L)
                if (r.exitCode == 0) {
                    AppLog.d(
                        TAG,
                        "Chmod: restored mode $targetMode for $shown " +
                            "(created=$dirCreatedByUs, attempt=${attempt + 1})"
                    )
                    return@runCatching
                }
                AppLog.w(
                    TAG,
                    "Chmod: restore attempt ${attempt + 1}/3 failed for $shown: ${r.stdout.take(120)}"
                )
            }
            // TODO(P1-5)：3 次仍失败时，复用 P0-2 SelinuxGuard 的「marker + 启动自检」补恢复。
            //  当前至少留下可查记录：logcat 搜 "restore mode ... FAILED"。
            AppLog.e(
                TAG,
                "Chmod: restore mode $targetMode FAILED after 3 attempts for $shown; manual chmod required"
            )
        }
    }

    /**
     * 用 root 读取目录的 octal 权限模式。
     * 兼容不同 Android 版本的 stat/toybox 语法差异。
     */
    private fun readDirModeAsRoot(path: String): String? {
        val q = RootShell.shellSingleQuote(path)
        // 尝试 GNU stat 格式
        val r1 = RootShell.execSu("stat -c '%a' $q 2>/dev/null", 10_000L)
        if (r1.exitCode == 0) {
            val mode = r1.stdout.trim()
            if (mode.matches(Regex("\\d{3,4}"))) return mode
        }
        // 尝试 busybox stat
        val r2 = RootShell.execSu("busybox stat -c '%a' $q 2>/dev/null", 10_000L)
        if (r2.exitCode == 0) {
            val mode = r2.stdout.trim()
            if (mode.matches(Regex("\\d{3,4}"))) return mode
        }
        // 兜底：解析 ls -ld 输出
        val r3 = RootShell.execSu("ls -ld $q 2>/dev/null", 10_000L)
        if (r3.exitCode == 0) {
            val permStr = r3.stdout.trim().split("\\s+".toRegex()).firstOrNull() ?: ""
            if (permStr.length >= 10) {
                val chars = permStr.substring(1, 10)
                val owner = modeFromChars(chars[0], chars[1], chars[2])
                val group = modeFromChars(chars[3], chars[4], chars[5])
                val other = modeFromChars(chars[6], chars[7], chars[8])
                return "$owner$group$other"
            }
        }
        AppLog.w(TAG, "Chmod: could not read mode for $path, defaulting to 755")
        return "755"
    }

    /** 将 rwx 字符转为 0-7 数字。 */
    private fun modeFromChars(r: Char, w: Char, x: Char): Int {
        var v = 0
        if (r == 'r') v += 4
        if (w == 'w') v += 2
        if (x == 'x' || x == 's' || x == 't') v += 1
        return v
    }

    /**
     * 探针探测：在目标目录创建临时文件验证 App 进程是否可写。
     * 返回 true = 可写；false = 被 SELinux 或其他 MAC 拦截。
     */
    private fun probeDirWritable(dir: File): Boolean {
        val probeFile = File(dir, ".perm_probe_${System.nanoTime()}.tmp")
        return try {
            FileOutputStream(probeFile).use { fos -> fos.write(0); fos.flush() }
            true
        } catch (_: Exception) {
            false
        } finally {
            runCatching { probeFile.delete() }
        }
    }

    // ======================== 降级：root 7z 二进制兜底 ========================

    /**
     * 已废弃：不再依赖设备上的 7z 二进制。直接返回 false，让调用方走 cache+su cp 降级。
     */
    private suspend fun extractByRoot7z(
        archive: File, targetDir: File, format: ArchiveFormat
    ): Boolean = withContext(Dispatchers.IO) {
        AppLog.d(TAG, "extractByRoot7z disabled (no 7z binary dependency), skipping")
        return@withContext false
    }

    // ======================== SELinux-aware root 操作 ========================

    /**
     * 同一时刻只允许一个「临时 SELinux 宽容窗口」。
     *
     * 窗口是进程级全局状态（SELinux 状态全设备共享），两个解压并发时如果各自放宽/恢复，
     * 先结束的那个会把还需要的窗口关掉。这里串行化，拿不到窗口的调用排队等待。
     */
    private val selinuxWindowLock = ReentrantLock()

    /**
     * 在「临时 SELinux 宽容窗口」内执行 root 命令。
     *
     * 安全不变量（P0-2，顺序不能改）：
     * 1. 先读原值；**读不到 → 不放宽**，直接跑原命令（宁可失败也不把设备留在未知状态）；
     * 2. 原值已是 Permissive → 跳过放宽，也就不需要恢复；
     * 3. 原值不是 Enforcing/Permissive（如 Disabled）→ 不放宽；
     * 4. 需要放宽 → 先落盘 marker → 切到 Permissive → try/finally 恢复；
     * 5. 恢复在 Kotlin 侧 finally 执行，**不依赖 shell 串里的收尾**：
     *    RootShell 超时会 destroyForcibly 杀 su，shell 内任何清理都不会执行。
     */
    private fun execSuPermissiveWindow(command: String, timeoutMs: Long): RootShell.ExecResult {
        selinuxWindowLock.lock()
        try {
            val before = readSelinuxEnforceState()
            if (before == null) {
                AppLog.w(TAG, "permissive window: getenforce unreadable, refuse to relax")
                return RootShell.execSu(command, timeoutMs)
            }
            if (before.equals("Permissive", ignoreCase = true)) {
                AppLog.i(TAG, "permissive window: already Permissive, run without relax")
                return RootShell.execSu(command, timeoutMs)
            }
            if (!before.equals("Enforcing", ignoreCase = true)) {
                AppLog.w(TAG, "permissive window: unexpected state '$before', refuse to relax")
                return RootShell.execSu(command, timeoutMs)
            }

            val ctx = appContext()
            SelinuxGuard.markPending(ctx, before)
            if (!SelinuxGuard.enterPermissive(ctx)) {
                // 放宽失败：状态没变，restoreAndClear 会把 marker 当作「已是原值」清掉
                runCatching { SelinuxGuard.restoreAndClear(ctx) }
                return RootShell.execSu(command, timeoutMs)
            }
            return try {
                RootShell.execSu(command, timeoutMs)
            } finally {
                val restored = runCatching { SelinuxGuard.restoreAndClear(ctx) }.getOrElse { false }
                if (!restored) {
                    AppLog.e(TAG, "permissive window: restore failed, marker kept for startup recovery")
                }
            }
        } finally {
            selinuxWindowLock.unlock()
        }
    }

    /**
     * SELinux-aware root mkdir：先尝试正常 su mkdir，失败再进宽容窗口重试。
     * 用于 /data/adb/ 等 SELinux 上下文受限目录。
     */
    private fun suMkdir(path: String): Boolean {
        val q = RootShell.shellSingleQuote(path)
        if (RootShell.execSu("mkdir -p $q 2>&1", 10_000L).exitCode == 0) return true
        AppLog.w(TAG, "suMkdir: normal mkdir failed for $path, retrying in permissive window")
        return execSuPermissiveWindow("mkdir -p $q 2>&1", 15_000L).exitCode == 0
    }

    /**
     * SELinux-aware root cp：先尝试正常 su cp，失败再进宽容窗口重试。
     * 用于向 /data/adb/ 等 SELinux 受限目录写入文件。
     * 调用方负责拼接完整 cp 命令（含 -d -p -R 等参数）。
     */
    private fun suCopyWithSeLinuxFallback(cpCmd: String): RootShell.ExecResult {
        val r = RootShell.execSu(cpCmd, 120_000L)
        if (r.exitCode == 0) return r
        AppLog.w(TAG, "su cp failed (exitCode=${r.exitCode}), retrying in permissive window")
        val r2 = execSuPermissiveWindow(cpCmd, 120_000L)
        if (r2.exitCode == 0) {
            AppLog.i(TAG, "su cp succeeded in permissive window")
        } else {
            AppLog.e(TAG, "su cp still failed in permissive window (exitCode=${r2.exitCode}): ${r2.stdout}")
        }
        return r2
    }

    /** 用 root rm -rf 清理目录/文件（Java delete 无法删除 root 拥有的文件）。 */
    private fun suRm(path: String) {
        val q = RootShell.shellSingleQuote(path)
        RootShell.execSu("rm -rf $q 2>&1", 15_000L)
    }

    /**
     * 读取当前 SELinux 强制状态（"Enforcing" / "Permissive"）；取不到返回 null。
     * 只服务 [execSuPermissiveWindow] 的前置判断：null 时绝不放宽。
     */
    private fun readSelinuxEnforceState(): String? {
        return try {
            val r = RootShell.execSu("getenforce 2>/dev/null", 5_000L)
            if (r.exitCode != 0) return null
            r.stdout.trim().lineSequence().firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        }
    }

    // ======================== /data/adb 四层专用解压链路 ========================

    /**
     * /data/adb 等 SELinux 高度受限目录的专用解压链路。
     *
     * 四层递进降级（全兼容 Magisk/KernelSU/APatch，不依赖系统预装 unzip）：
     * - Tier1：su 进程内直接调用 unzip 解压到目标（su 域权限高于 app 域）
     * - Tier2：SELinux 临时策略注入（magiskpolicy/supolicy --live）+ 重试 Tier1
     * - Tier3：临时 SELinux 宽容模式（SelinuxGuard 统一管理）+ 重试 Tier1
     * - Tier4：管道流式解压（Java stdin → su 进程 unzip 从 stdin 读取写入目标）
     *
     * 核心思路：让 su 进程（而非 app 进程）执行全部写入操作，
     * su 域（u:r:su:s0 / u:r:magisk:s0）对 adb_data_file 有比 app 域更大的操作空间。
     */
    private suspend fun extractToAdbRestricted(
        archive: File, targetDir: File, format: ArchiveFormat,
        onProgress: ((Long, Long) -> Unit)?,
        entriesOnly: Boolean,
        selectionPaths: Collection<String>
    ): Boolean = withContext(Dispatchers.IO) {
        if (!RootShell.isAvailable()) {
            AppLog.e(TAG, "AdbRestricted: root not available")
            return@withContext false
        }
        // 仅支持 ZIP 格式（系统 unzip / 内置二进制只处理 ZIP；.jar .apk 也属于 ZIP）
        if (format != ArchiveFormat.ZIP) {
            AppLog.e(TAG, "AdbRestricted: format $format not supported by su unzip, falling back to cache+cp")
            return@withContext extractViaCacheAndRootCopy(
                archive, targetDir, format, onProgress, entriesOnly, selectionPaths
            )
        }

        val ctx = appContext()
        val targetPath = targetDir.absolutePath
        val targetQ = RootShell.shellSingleQuote(targetPath)

        // ★ 源文件可能在隔离目录（Android/data/obb），需先 su cp 到可访问位置
        val accessibleArchive: File
        val archiveNeedsCleanup: Boolean
        if (isViewIsolatedPath(archive.absolutePath)) {
            val cacheTmp = copyIsolatedSourceToCache(archive) ?: return@withContext false
            accessibleArchive = cacheTmp
            archiveNeedsCleanup = true
        } else {
            accessibleArchive = archive
            archiveNeedsCleanup = false
        }

        // 如果源不在 su 可直接读取的位置（如 /sdcard/ 某些设备 su 也受限），
        // 先 su cp 到 /data/local/tmp/
        val workArchive: File
        val workNeedsCleanup: Boolean
        val dataLocalTmp = java.io.File("/data/local/tmp/",
            "ht_extract_${System.nanoTime()}_${accessibleArchive.name}")
        val tmpQ = RootShell.shellSingleQuote(dataLocalTmp.absolutePath)
        val srcQ = RootShell.shellSingleQuote(accessibleArchive.absolutePath)
        val cpToTmp = RootShell.execSu("cp $srcQ $tmpQ 2>&1", 60_000L)
        if (cpToTmp.exitCode == 0) {
            workArchive = dataLocalTmp
            workNeedsCleanup = true
        } else {
            AppLog.w(TAG, "AdbRestricted: su cp to /data/local/tmp failed, using original path")
            workArchive = accessibleArchive
            workNeedsCleanup = false
        }
        val workQ = RootShell.shellSingleQuote(workArchive.absolutePath)

        try {
            // 查找可用 unzip 二进制
            val unzipBin = RootShell.findUnzipBinary()
            if (unzipBin == null) {
                // 尝试部署内置二进制
                RootShell.prepareRootBin(ctx)
            }
            val bin = RootShell.findUnzipBinary()
            if (bin == null) {
                AppLog.e(TAG, "AdbRestricted: no unzip binary available at all")
                return@withContext false
            }
            val binQ = RootShell.shellSingleQuote(bin)

            // 构造 unzip 命令（全量 or 指定条目）
            //
            // 注意：本串**不允许出现 exit**。Tier3 会把它交给 execSuPermissiveWindow，
            // 内层一旦 exit，su shell 会在 Kotlin 侧恢复之前结束，虽然 marker 还在、
            // 下次启动能补恢复，但会让设备多停一段 Permissive。
            // 需要在收尾时清掉临时列表文件又要保留返回码，就用
            //   `rc=$?; rm -f $list; [ $rc -eq 0 ]`
            // 把状态收敛成 0/1 作为最后一条命令的退出码，而不是 exit。
            val unzipCmd = if (entriesOnly && selectionPaths.isNotEmpty()) {
                // 写入文件列表到临时文件，用 unzip -l @listfile 方式
                val listFile = java.io.File("/data/local/tmp/",
                    "ht_list_${System.nanoTime()}.txt")
                val listQ = RootShell.shellSingleQuote(listFile.absolutePath)
                // 通过 su 写入列表文件
                val pathsContent = selectionPaths.joinToString("\n")
                val writeListCmd = "printf '%s' '${pathsContent.replace("'", "'\\''")}' > $listQ"
                RootShell.execSu(writeListCmd, 5_000L)
                // 用 ';' 而不是 '&&' 串收尾：即使 mkdir/cd 失败，rc 也一定被赋值，
                // 临时列表文件也一定会被删掉，不留垃圾
                "mkdir -p $targetQ && cd $targetQ && $binQ -o $workQ -l @${listQ} 2>&1; " +
                    "rc=\$?; rm -f $listQ; [ \$rc -eq 0 ]"
            } else {
                "mkdir -p $targetQ && $binQ -o $workQ -d $targetQ 2>&1"
            }

            // ═══ Tier1：su 进程内直接解压 ═══
            AppLog.i(TAG, "AdbRestricted Tier1: su unzip direct to $targetPath")
            val tier1 = RootShell.execSu(unzipCmd, 120_000L)
            if (tier1.exitCode == 0) {
                AppLog.i(TAG, "AdbRestricted Tier1 succeeded")
                return@withContext true
            }
            AppLog.w(TAG, "AdbRestricted Tier1 failed (exitCode=${tier1.exitCode}): ${tier1.stdout}")

            // ═══ Tier2：SELinux 策略注入 + 重试 ═══
            AppLog.i(TAG, "AdbRestricted Tier2: inject SELinux policy + retry")
            if (RootShell.injectAdbDataAllowRule()) {
                val tier2 = RootShell.execSu(unzipCmd, 120_000L)
                if (tier2.exitCode == 0) {
                    AppLog.i(TAG, "AdbRestricted Tier2 succeeded (after policy injection)")
                    return@withContext true
                }
                AppLog.w(TAG, "AdbRestricted Tier2 failed (exitCode=${tier2.exitCode}): ${tier2.stdout}")
            } else {
                AppLog.w(TAG, "AdbRestricted Tier2: policy injection not available")
            }

            // ═══ Tier3：临时 SELinux 宽容窗口 + 重试 ═══
            //
            // 放宽/恢复全部交给 execSuPermissiveWindow + SelinuxGuard：
            //   1) 读 getenforce 原值，读不到就不放宽；
            //   2) 原值已是 Permissive 就直接跑，不动设备状态；
            //   3) 需要放宽时先落盘 marker，再切到 Permissive；
            //   4) 恢复在 Kotlin 侧 finally 执行——su 被超时 destroyForcibly 时 shell 内清理不会执行，
            //      所以不能再把恢复语句写在命令串里当唯一保障。
            AppLog.i(TAG, "AdbRestricted Tier3: permissive window + retry")
            val tier3 = execSuPermissiveWindow(unzipCmd, 120_000L)
            if (tier3.exitCode == 0) {
                AppLog.i(TAG, "AdbRestricted Tier3 succeeded (in permissive window)")
                return@withContext true
            }
            AppLog.w(TAG, "AdbRestricted Tier3 failed (exitCode=${tier3.exitCode}): ${tier3.stdout}")

            // ═══ Tier4：管道流式解压（Java stdin → su unzip stdin） ═══
            AppLog.i(TAG, "AdbRestricted Tier4: pipe streaming Java→su unzip")
            try {
                val pipeCmd = "mkdir -p $targetQ && $binQ -o - -d $targetQ 2>&1"
                val tier4 = RootShell.execPipeSu(pipeCmd, workArchive.inputStream(), 180_000L)
                if (tier4.exitCode == 0) {
                    AppLog.i(TAG, "AdbRestricted Tier4 succeeded (pipe streaming)")
                    return@withContext true
                }
                AppLog.w(TAG, "AdbRestricted Tier4 failed (exitCode=${tier4.exitCode}): ${tier4.stdout}")
            } catch (e: Exception) {
                AppLog.e(TAG, "AdbRestricted Tier4 exception", e)
            }

            // 四层全部失败，降级到原有 cache+su cp（虽然大概率也失败，但不损失什么）
            AppLog.e(TAG, "AdbRestricted: all 4 tiers failed, last resort: cache+su cp")
            extractViaCacheAndRootCopy(archive, targetDir, format, onProgress, entriesOnly, selectionPaths)
        } finally {
            if (workNeedsCleanup) suRm(dataLocalTmp.absolutePath)
            if (archiveNeedsCleanup) suRm(accessibleArchive.absolutePath)
        }
    }

    // ======================== 降级：cache + root cp 兜底 ========================

    /**
     * 最终降级方案：Java 解压到 app cache 临时目录 → su cp -d -p -R 复制到目标。
     * 不依赖设备上有 7z 二进制，只要 root 可用就能工作。
     * 适用于 chmod 方案被 SELinux 阻断且设备无 7z 二进制的场景。
     *
     * 注意：
     * - 不使用 cp -a（toybox 不支持），显式展开为 -d -p -R
     * - SELinux 可能阻止 su 进程读取 app 私有 cache 目录，需先探针检测
     */
    private suspend fun extractViaCacheAndRootCopy(
        archive: File, targetDir: File, format: ArchiveFormat,
        onProgress: ((Long, Long) -> Unit)?,
        entriesOnly: Boolean,
        selectionPaths: Collection<String>
    ): Boolean = withContext(Dispatchers.IO) {
        if (!RootShell.isAvailable()) {
            AppLog.e(TAG, "Cache+cp fallback: root not available")
            return@withContext false
        }
        if (!format.isJavaReadable()) {
            AppLog.e(TAG, "Cache+cp fallback: format not Java-readable ($format)")
            return@withContext false
        }

        val ctx = appContext()
        val tempDir = File(ctx.cacheDir, "extract_${System.nanoTime()}")
        if (!tempDir.mkdir()) {
            AppLog.e(TAG, "Cache+cp fallback: failed to create temp dir")
            return@withContext false
        }

        try {
            // 1) Java 解压到 cache（app 沙箱必定可写）
            val javaResult = try {
                if (entriesOnly) {
                    javaOp.extractEntries(archive, tempDir, selectionPaths, format, onProgress)
                } else {
                    javaOp.extractAll(archive, tempDir, format, onProgress)
                }
            } catch (e: Exception) {
                AppLog.e(TAG, "Cache+cp fallback: Java extract threw exception: ${e.message}")
                return@withContext false
            }

            if (!javaResult.isSuccess) {
                AppLog.w(TAG, "Cache+cp fallback: Java extract to cache failed: ${javaResult.exceptionOrNull()?.message}")
                return@withContext false
            }

            // 2) SELinux 探针：su 进程能否读取 app cache 目录？
            val probeFile = File(tempDir, ".su_probe")
            probeFile.writeText("probe")
            val probeQ = RootShell.shellSingleQuote(probeFile.absolutePath)
            val probeResult = RootShell.execSu("cat $probeQ 2>&1", 10_000L)
            if (probeResult.exitCode != 0 || probeResult.stdout.trim() != "probe") {
                AppLog.e(TAG, "Cache+cp fallback: SELinux blocks su from reading app cache " +
                        "(exitCode=${probeResult.exitCode}, stdout=${probeResult.stdout.trim()})")
                // 降级：su cp 压缩包到 /data/local/tmp/（root 可读），从那里 Java 解压
                val dataLocalTmp = File("/data/local/tmp/",
                    "extract_${System.nanoTime()}_${archive.name}")
                val archiveQ = RootShell.shellSingleQuote(archive.absolutePath)
                val dstQ2 = RootShell.shellSingleQuote(dataLocalTmp.absolutePath)
                val cpResult2 = RootShell.execSu("cp $archiveQ $dstQ2 2>&1", 60_000L)
                if (cpResult2.exitCode != 0 || !dataLocalTmp.exists() || dataLocalTmp.length() <= 0) {
                    AppLog.e(TAG, "Cache+cp fallback: su cp to /data/local/tmp also failed: ${cpResult2.stdout}")
                    return@withContext false
                }
                AppLog.i(TAG, "Cache+cp fallback: archive copied to /data/local/tmp: ${dataLocalTmp.name}")
                try {
                    if (!targetDir.exists()) {
                        if (!suMkdir(targetDir.absolutePath)) return@withContext false
                    }
                    val javaResult2 = try {
                        if (entriesOnly) {
                            javaOp.extractEntries(dataLocalTmp, targetDir, selectionPaths, format, onProgress)
                        } else {
                            javaOp.extractAll(dataLocalTmp, targetDir, format, onProgress)
                        }
                    } catch (e: Exception) {
                        AppLog.e(TAG, "Cache+cp fallback: /data/local/tmp extract threw: ${e.message}")
                        return@withContext false
                    }
                    if (javaResult2.isSuccess) {
                        AppLog.i(TAG, "Cache+cp fallback: /data/local/tmp extraction succeeded")
                        return@withContext true
                    }
                    AppLog.w(TAG, "Cache+cp fallback: /data/local/tmp extraction failed: ${javaResult2.exceptionOrNull()?.message}")
                    return@withContext false
                } finally {
                    RootShell.execSu("rm ${RootShell.shellSingleQuote(dataLocalTmp.absolutePath)} 2>&1", 5_000L)
                }
            }
            runCatching { probeFile.delete() }
            AppLog.d(TAG, "Cache+cp fallback: SELinux probe passed, su can read cache")

            // 3) 确保目标目录存在（SELinux-aware，支持 /data/adb/ 等受限目录）
            if (!targetDir.exists()) {
                if (!suMkdir(targetDir.absolutePath)) {
                    AppLog.e(TAG, "Cache+cp fallback: mkdir failed for ${targetDir.name}")
                    return@withContext false
                }
            }

            // 4) root cp -d -p -R 从 cache 临时目录到目标（保留权限/时间戳）
            //    不使用 -a（toybox 不支持），显式展开：-d 保留链接、-p 保留属性、-R 递归
            val srcQ = RootShell.shellSingleQuote(tempDir.absolutePath)
            val dstQ = RootShell.shellSingleQuote(targetDir.absolutePath)
            val cpCmd = "cp -d -p -R $srcQ/. $dstQ/ 2>&1"
            AppLog.d(TAG, "Cache+cp fallback: executing su command: $cpCmd")
            val cpResult = suCopyWithSeLinuxFallback(cpCmd)
            if (cpResult.exitCode != 0) {
                AppLog.e(TAG, "Cache+cp fallback: su cp failed (exitCode=${cpResult.exitCode}): ${cpResult.stdout}")
                return@withContext false
            }

            AppLog.i(TAG, "Cache+cp fallback extraction succeeded for ${targetDir.name}")
            true
        } finally {
            suRm(tempDir.absolutePath)
        }
    }

    // ======================== 隔离源解压 ========================

    /**
     * 源归档在视图隔离目录（Android/data 第三方包、Android/obb）。
     *
     * App 普通 uid 无法打开源文件的真实流（VFS 层隔离欺骗，DAC 权限无法绕过），
     * commons-compress 打开源文件读到 0 字节，直接报格式错误。
     *
     * 唯一可行路径（不依赖 7z 二进制）：
     * 1) su cp 源压缩包到 app cache 临时文件（root 进程读真实文件流）
     * 2) 验证 cache 副本大小 > 0（确认不是假数据）
     * 3) app 读 cache 副本 → Java 解压到目标
     */
    private suspend fun extractFromIsolatedSource(
        archive: File, targetDir: File, format: ArchiveFormat,
        onProgress: ((Long, Long) -> Unit)?,
        entriesOnly: Boolean,
        selectionPaths: Collection<String> = emptyList()
    ): Boolean = withContext(Dispatchers.IO) {
        AppLog.i(TAG, "Isolated source detected: ${archive.name}")

        if (!RootShell.isAvailable()) {
            AppLog.e(TAG, "Isolated source but root not available: ${archive.name}")
            return@withContext false
        }

        // 1) su cp 源压缩包到 app cache（root 进程绕过 app uid 隔离）
        val cacheTmp = copyIsolatedSourceToCache(archive)
            ?: return@withContext false

        try {
            AppLog.i(TAG, "Isolated source cache copy: ${cacheTmp.name} (${cacheTmp.length()} bytes)")

            // 2) 判断目标目录是否需要 root 写入
            val dstNeedRoot = needRootForWrite(targetDir.absolutePath)
            AppLog.d(TAG, "Isolated source: target needRoot=$dstNeedRoot, target=${targetDir.name}")

            if (dstNeedRoot) {
                // 目标受限：走 chmod+Java 降级链（cache 副本作为源，app 可读）
                return@withContext stagedExtractRootChmod(
                    cacheTmp, targetDir, format, onProgress, entriesOnly, selectionPaths
                )
            }

            // 3) 目标普通可写：直接 Java 解压 cache 副本
            val javaResult = try {
                if (entriesOnly) {
                    javaOp.extractEntries(cacheTmp, targetDir, selectionPaths, format, onProgress)
                } else {
                    javaOp.extractAll(cacheTmp, targetDir, format, onProgress)
                }
            } catch (e: Exception) {
                AppLog.e(TAG, "Isolated source Java extract threw: ${e.message}")
                return@withContext false
            }

            if (javaResult.isSuccess) {
                AppLog.i(TAG, "Isolated source Java extraction succeeded from cache copy")
                return@withContext true
            }

            AppLog.e(TAG, "Isolated source Java extract failed: ${javaResult.exceptionOrNull()?.message}")
            false
        } finally {
            suRm(cacheTmp.absolutePath)
        }
    }

    /**
     * 通过 root 将隔离目录中的源归档复制到 app cache 临时目录。
     * 这是处理隔离源目录（Android/data/obb）的唯一路径：
     * root 进程读取真实文件流，绕过 app uid 的 VFS 隔离。
     * @return cache 中的临时文件副本，失败返回 null。
     */
    private suspend fun copyIsolatedSourceToCache(archive: File): File? = withContext(Dispatchers.IO) {
        val ctx = appContext()
        val tmpFile = File(ctx.cacheDir, "isolated_${System.nanoTime()}_${archive.name}")
        val srcQ = RootShell.shellSingleQuote(archive.absolutePath)
        val dstQ = RootShell.shellSingleQuote(tmpFile.absolutePath)
        val r = RootShell.execSu("cp $srcQ $dstQ 2>&1", 60_000L)
        if (r.exitCode != 0 || !tmpFile.exists() || tmpFile.length() <= 0) {
            AppLog.e(TAG, "su cp isolated source to cache failed: ${r.stdout}")
            runCatching { tmpFile.delete() }
            return@withContext null
        }
        AppLog.i(TAG, "Isolated source copied to cache: ${tmpFile.name} (${tmpFile.length()} bytes)")
        tmpFile
    }

    // ======================== 压缩 ========================

    /**
     * 创建归档（通用版）。
     *
     * 路径分流：
     * - 普通目录 → 直接 Java commons-compress
     * - 受限目录 → chmod 窗口内 Java 压缩（快路）；探针发现被 SELinux 拦住
     *   （`/data/adb` 的 `adb_data_file`）→ 缓存中转 + su 搬运
     *
     * @param level ZIP 压缩级别（7 档 + APK 模式）；TAR 家族忽略。
     */
    suspend fun compressArchive(
        sources: List<File>, targetArchive: File,
        format: ArchiveFormat = ArchiveFormat.ZIP,
        level: ZipCompressLevel = ZipCompressLevel.NORMAL,
        onProgress: ((Long, Long) -> Unit)? = null
    ): Boolean = withContext(Dispatchers.IO) {
        val startedAt = System.currentTimeMillis()
        val route = when {
            !format.isJavaWritable() -> "unsupported-format"
            needRootForWrite(targetArchive.absolutePath) -> "root-chmod-or-stage"
            else -> "java-direct"
        }
        // P0 埋点：源的第一个 + 数量、目标、格式、级别、路线
        AppLog.i(
            TAG,
            "压缩开始 n=${sources.size} first=${sources.firstOrNull()?.absolutePath ?: "-"} " +
                "dst=${targetArchive.absolutePath} format=$format level=$level route=$route"
        )
        val ok = try {
            compressArchiveInner(sources, targetArchive, format, level, onProgress)
        } catch (e: Exception) {
            AppLog.e(TAG, "压缩异常 dst=${targetArchive.absolutePath}", e)
            logIfPermissionFailure("compress", targetArchive.absolutePath, e)
            false
        }
        AppLog.i(
            TAG,
            "压缩结束 ok=$ok 耗时=${System.currentTimeMillis() - startedAt}ms " +
                "dst=${targetArchive.absolutePath} route=$route"
        )
        ok
    }

    /** [compressArchive] 的实现体：埋点在外层统一做。 */
    private suspend fun compressArchiveInner(
        sources: List<File>, targetArchive: File,
        format: ArchiveFormat,
        level: ZipCompressLevel,
        onProgress: ((Long, Long) -> Unit)?,
    ): Boolean {
        if (!format.isJavaWritable()) return false

        // 源本身在受限目录（/data/adb、第三方 Android/data）时 App 读不到真实字节，
        // 先 su cp 到缓存再压；否则会静默产出空归档。
        val staged = stageUnreadableSources(sources)
        try {
            if (needRootForWrite(targetArchive.absolutePath)) {
                AppLog.i(TAG, "压缩走中转：dst 在受限目录，源副本=${staged.sources.firstOrNull()?.absolutePath}")
                return stagedCompressRootChmod(
                    staged.sources, targetArchive, format, level, onProgress
                )
            }

            // 普通目录：直接 Java
            val result = javaOp.createArchive(targetArchive, staged.sources, format, onProgress, level)
            if (result.isSuccess) {
                ArchiveReadCache.invalidate(targetArchive)
                return true
            }
            AppLog.w(TAG, "Java compress failed: ${result.exceptionOrNull()?.message}")
            return false
        } finally {
            staged.cleanup()
        }
    }

    /** 保留旧 API 名：压缩为 ZIP。 */
    suspend fun compressToZip(sources: List<File>, targetZip: File): Boolean =
        compressArchive(sources, targetZip, ArchiveFormat.ZIP)

    /**
     * 向已有 ZIP 添加 / 替换文件（更新方式三选一）。
     *
     * 与压缩同一条路：先试 chmod 快路；父目录被 SELinux 锁死时把归档拷到缓存改完再搬回去，
     * 全程不让 App 进程碰受限目录。
     * 返回 null 表示失败；成功返回计数（added / replaced / skipped）。
     */
    suspend fun addFilesToZip(
        archive: File, sources: List<File>,
        level: ZipCompressLevel = ZipCompressLevel.NORMAL,
        updateMode: ZipUpdateMode = ZipUpdateMode.REPLACE_ALL,
        onProgress: ((Long, Long) -> Unit)? = null
    ): ZipAddStats? = withContext(Dispatchers.IO) {
        if (sources.isEmpty()) return@withContext null

        // 要加进去的源文件本身可能就在 /data/adb：同样先 su cp 到缓存，App 才读得到
        val stagedSources = stageUnreadableSources(sources)
        try {
            val fast = withChmodWindow(archive) {
                javaOp.addEntriesToZip(archive, stagedSources.sources, level, updateMode, onProgress)
            }
            if (fast is ChmodWindow.Done) {
                val result = fast.value
                if (result.isSuccess) {
                    ArchiveReadCache.invalidate(archive)
                    return@withContext result.getOrNull()
                }
                AppLog.w(TAG, "addFilesToZip failed: ${result.exceptionOrNull()?.message}")
                if (!isSelinuxBlockedError(result.exceptionOrNull())) return@withContext null
            }

            val stage = newStageFile(archive.name)
            val stagedResult = try {
                updateArchiveViaStage(archive, stage) { staged ->
                    javaOp.addEntriesToZip(staged, stagedSources.sources, level, updateMode, onProgress)
                }
            } finally {
                suRm(stage.absolutePath)
            }
            if (stagedResult != null) ArchiveReadCache.invalidate(archive)
            stagedResult
        } finally {
            stagedSources.cleanup()
        }
    }

    /**
     * ZIP 内重命名（完整内部路径名，可跨目录；父目录自动创建）。
     *
     * @return true 成功。
     */
    suspend fun renameZipEntry(archive: File, fromPath: String, toPath: String): Boolean =
        withContext(Dispatchers.IO) {
            val fast = withChmodWindow(archive) {
                javaOp.renameZipEntry(archive, fromPath, toPath)
            }
            if (fast is ChmodWindow.Done) {
                if (!fast.value.isSuccess) {
                    AppLog.w(TAG, "renameZipEntry failed: ${fast.value.exceptionOrNull()?.message}")
                    if (!isSelinuxBlockedError(fast.value.exceptionOrNull())) return@withContext false
                } else {
                    ArchiveReadCache.invalidate(archive)
                    return@withContext true
                }
            }

            val stage = newStageFile(archive.name)
            val stagedOk = try {
                updateArchiveViaStage(archive, stage) { staged ->
                    javaOp.renameZipEntry(staged, fromPath, toPath)
                } != null
            } finally {
                suRm(stage.absolutePath)
            }
            if (stagedOk) ArchiveReadCache.invalidate(archive)
            stagedOk
        }

    /**
     * 读取 ZIP 内文本条目内容（MT §4 第 4 条「ZIP 内直接编辑」的读通路）。
     *
     * 只有 ZIP 走这条纯 Java 通路；RAR / 7z / TAR 家族一律 [ZipTextRead.Failed]，
     * UI 侧在调用前就按格式拦掉了（见 ArchiveBrowserPane）。
     *
     * 归档在受限目录时先拿副本再读（同列表路径），写入仍由 [writeZipEntryText]
     * 回原路径——见那里的 updateArchiveViaStage。
     */
    suspend fun readZipEntryText(archive: File, entryPath: String): ZipTextRead =
        withContext(Dispatchers.IO) {
            if (detectFormat(archive) != ArchiveFormat.ZIP) return@withContext ZipTextRead.Failed
            val source = when (val probe = ArchiveReadCache.probe(archive)) {
                is ArchiveReadCache.Probe.Direct -> probe.file
                is ArchiveReadCache.Probe.NeedsCopy ->
                    when (val outcome = ArchiveReadCache.materialize(archive)) {
                        is ArchiveReadCache.Outcome.Ready -> outcome.file
                        is ArchiveReadCache.Outcome.Failed -> return@withContext ZipTextRead.Failed
                    }
                is ArchiveReadCache.Probe.Blocked -> return@withContext ZipTextRead.Failed
            }
            javaOp.readZipEntryText(source, entryPath)
        }

    /**
     * 读归档时用的源：受限目录（`/data/adb` 等）su 拷副本后返回副本；
     * 能直读、或副本提取失败时原样返回（保持旧行为，让上层按原逻辑报错）。
     *
     * 只用于「读」——解压、列目录、读条目文本；归档本身的写操作永远回原路径。
     */
    private suspend fun readableSourceOf(archive: File): File {
        return when (val probe = ArchiveReadCache.probe(archive)) {
            is ArchiveReadCache.Probe.Direct -> probe.file
            is ArchiveReadCache.Probe.NeedsCopy -> when (val outcome = ArchiveReadCache.materialize(archive)) {
                is ArchiveReadCache.Outcome.Ready -> outcome.file
                is ArchiveReadCache.Outcome.Failed -> {
                    AppLog.w(TAG, "readableSourceOf: copy failed: ${outcome.reason}")
                    archive
                }
            }
            is ArchiveReadCache.Probe.Blocked -> archive
        }
    }

    /**
     * 把编辑后的文本写回 ZIP 内单个条目（替换该条目，其余条目原样搬）。
     *
     * 与「添加到压缩包」共用同一条路：[withChmodWindow] 快路写不动就走缓存中转，
     * 避免在 `/data/adb` 这类 SELinux 受限目录里写半截。
     *
     * @return true 写回成功。
     */
    suspend fun writeZipEntryText(archive: File, entryPath: String, text: String): Boolean =
        withContext(Dispatchers.IO) {
            if (detectFormat(archive) != ArchiveFormat.ZIP) return@withContext false

            val fast = withChmodWindow(archive) {
                javaOp.replaceZipEntryText(archive, entryPath, text)
            }
            if (fast is ChmodWindow.Done) {
                if (fast.value.isSuccess) {
                    ArchiveReadCache.invalidate(archive)
                    return@withContext true
                }
                AppLog.w(TAG, "writeZipEntryText failed: ${fast.value.exceptionOrNull()?.message}")
                if (!isSelinuxBlockedError(fast.value.exceptionOrNull())) return@withContext false
            }

            val stage = newStageFile(archive.name)
            val stagedOk = try {
                updateArchiveViaStage(archive, stage) { staged ->
                    javaOp.replaceZipEntryText(staged, entryPath, text)
                } != null
            } finally {
                suRm(stage.absolutePath)
            }
            if (stagedOk) ArchiveReadCache.invalidate(archive)
            stagedOk
        }

    // ======================== chmod 快路 ========================

    /** [withChmodWindow] 的两种结局：拿到 block 结果 / 父目录对 App 进程不可写（SELinux 拦截）。 */
    private sealed class ChmodWindow<out T> {
        data class Done<T>(val value: T) : ChmodWindow<T>()
        object Blocked : ChmodWindow<Nothing>()
    }

    /**
     * 在目标文件的父目录可写窗口内执行 [block]（root 设备走 chmod 777 → 探针 → 执行 → 恢复原 mode）。
     *
     * 为什么一定要探针：`/data/adb` 这类目录 chmod 777 之后 App 域照样被 SELinux 拦住
     * （context 是 `adb_data_file`，`untrusted_app_34` 没有写权限），DAC 位在这里毫无意义。
     * 探针写不进去就**不执行** [block]，返回 [ChmodWindow.Blocked]，让调用方走缓存中转；
     * 否则只会留下半截文件和一串看不懂的 EACCES。
     */
    private suspend fun <T> withChmodWindow(
        target: File, block: suspend () -> T
    ): ChmodWindow<T> = withContext(Dispatchers.IO) {
        if (!needRootForWrite(target.absolutePath)) return@withContext ChmodWindow.Done(block())
        val parentDir = target.parentFile ?: return@withContext ChmodWindow.Blocked
        if (!parentDir.exists()) return@withContext ChmodWindow.Blocked
        val absPath = parentDir.absolutePath
        val lock = chmodLocks.computeIfAbsent(absPath) { Mutex() }
        try {
            lock.withLock {
                var origMode: String? = null
                try {
                    origMode = readDirModeAsRoot(absPath)
                    val q = RootShell.shellSingleQuote(absPath)
                    RootShell.execSu("chmod 777 $q 2>&1", 10_000L)
                    if (!probeDirWritable(parentDir)) {
                        AppLog.w(
                            TAG,
                            "Chmod window: parent of ${target.name} still not writable after chmod 777 " +
                                "→ SELinux blocked, needs root bridge"
                        )
                        return@withLock ChmodWindow.Blocked
                    }
                    return@withLock ChmodWindow.Done(block())
                } finally {
                    restoreMode(absPath, origMode, dirCreatedByUs = false)
                }
            }
        } finally {
            chmodLocks.remove(absPath)
        }
    }

    /**
     * Root 压缩链路：受限目录。
     *
     * 1) 快路：chmod 父目录 777 → 探针确认 App 进程真能写（普通 root 目录、外置存储）
     *    → commons-compress 直接写目标，性能最优；
     * 2) 慢路：探针失败 = SELinux 拦住（`/data/adb` 是 `adb_data_file`，怎么 chmod 都写不进去）
     *    → 压缩到 `cacheDir/archive-stage/`，再由 su 进程搬进目标目录。
     *
     * 慢路失败一律抛 [ArchiveWriteBlockedException]（带路径 + 失败阶段），UI 才能给具体文案。
     */
    private suspend fun stagedCompressRootChmod(
        sources: List<File>, targetArchive: File, format: ArchiveFormat,
        level: ZipCompressLevel,
        onProgress: ((Long, Long) -> Unit)?
    ): Boolean = withContext(Dispatchers.IO) {
        val absPath = targetArchive.parentFile?.absolutePath ?: "?"

        val fast = withChmodWindow(targetArchive) {
            javaOp.createArchive(targetArchive, sources, format, onProgress, level)
        }
        if (fast is ChmodWindow.Done) {
            val result = fast.value
            if (result.isSuccess) {
                AppLog.i(TAG, "Chmod compression succeeded for $absPath")
                return@withContext true
            }
            AppLog.w(TAG, "Chmod: Java compress failed: ${result.exceptionOrNull()?.message}")
            // 压缩本身出错（源不可读、磁盘满）→ 中转也救不回来
            if (!isSelinuxBlockedError(result.exceptionOrNull())) return@withContext false
        }

        AppLog.i(TAG, "Compress via cache bridge → ${targetArchive.name} (parent=$absPath)")
        compressViaStage(sources, targetArchive, format, level, onProgress)
    }

    /** 判断失败原因是不是「被权限/SELinux/只读拦住」——只有这类才值得再走一次缓存中转。 */
    private fun isSelinuxBlockedError(e: Throwable?): Boolean {
        val msg = e?.message ?: return false
        return msg.contains("EACCES", ignoreCase = true) ||
            msg.contains("Permission denied", ignoreCase = true) ||
            msg.contains("Read-only file system", ignoreCase = true) ||
            msg.contains("EROFS", ignoreCase = true)
    }

    // ======================== 缓存中转（SELinux 受限目录） ========================

    /** 缓存中转目录 `context.cacheDir/archive-stage/`：App 沙箱内，Java 必定可写。 */
    private fun stageDir(): File {
        val dir = File(appContext().cacheDir, STAGE_DIR_NAME)
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    /** 中转文件路径（文件名带纳秒，避免并发串味；真正创建由 Java / su 负责）。 */
    private fun newStageFile(targetName: String): File =
        File(stageDir(), "${System.nanoTime()}_$targetName")

    /**
     * su 进程能否读到 App 私有 cache。
     *
     * 有些设备 SELinux 不允许 su 读 `untrusted_app` 数据目录，这时整条缓存中转都走不通。
     * 必须提前探一次并给出明确原因，而不是让后面的 cp 报一句看不懂的 EACCES。
     */
    private fun suCanReadStageDir(): Boolean {
        val probe = File(stageDir(), ".su_probe_${System.nanoTime()}")
        return try {
            probe.writeText("probe")
            val q = RootShell.shellSingleQuote(probe.absolutePath)
            val r = RootShell.execSu("cat $q 2>&1", 10_000L)
            r.exitCode == 0 && r.stdout.trim() == "probe"
        } catch (_: Exception) {
            false
        } finally {
            runCatching { probe.delete() }
        }
    }

    /** root 读文件大小；读不到返回 -1。 */
    private fun rootFileSize(path: String): Long {
        val q = RootShell.shellSingleQuote(path)
        val r = RootShell.execSu(
            "stat -c '%s' $q 2>/dev/null || busybox stat -c '%s' $q 2>/dev/null", 10_000L
        )
        return r.stdout.trim().toLongOrNull() ?: -1L
    }

    /**
     * 缓存里的归档 → 受限目录（整段由 su 进程执行）。
     *
     * 1. `mkdir -p <父目录>`（父目录不存在时建出来）
     * 2. 同分区 `mv` 最快；跨分区（或 SELinux 不许跨类型 rename）退回 `cp`
     * 3. 先落到目标目录里的隐藏临时名，再 `mv -f` 换名 —— 目标名上永远不会出现半成品
     * 4. `chmod 644` + `chown 0:0` + `restorecon`（按默认策略重新打标，别留下 app 的 context）
     * 5. 校验大小与源一致；不一致删半成品并抛 [ArchiveWriteBlockedException]
     */
    private fun bridgeFileIntoPlace(stage: File, target: File) {
        val parent = target.parentFile
            ?: throw ArchiveWriteBlockedException(target.absolutePath, "目标路径没有父目录")
        val stageLen = stage.length()
        if (stageLen <= 0L) {
            throw ArchiveWriteBlockedException(target.absolutePath, "缓存中转文件为空（压缩没有产出内容）")
        }
        val tmp = File(parent, ".${target.name}.bridge_${System.nanoTime()}")
        val cmd = RootBridgeCommand.build(
            parentQ = RootShell.shellSingleQuote(parent.absolutePath),
            stageQ = RootShell.shellSingleQuote(stage.absolutePath),
            tmpQ = RootShell.shellSingleQuote(tmp.absolutePath),
            targetQ = RootShell.shellSingleQuote(target.absolutePath)
        )
        val r = RootShell.execSu(cmd, 300_000L)
        if (r.exitCode != 0 || !r.stdout.contains(RootBridgeCommand.OK_MARKER)) {
            suRm(tmp.absolutePath)
            throw ArchiveWriteBlockedException(
                target.absolutePath,
                "root 搬运失败（exit=${r.exitCode}）：${r.stdout.trim().take(200)}"
            )
        }
        val written = rootFileSize(target.absolutePath)
        if (written != stageLen) {
            suRm(tmp.absolutePath)
            suRm(target.absolutePath)
            throw ArchiveWriteBlockedException(
                target.absolutePath,
                "写入后大小不符（期望 $stageLen，实际 $written）"
            )
        }
        AppLog.i(TAG, "Bridge moved ${stage.name} → ${target.name} ($written bytes)")
    }

    /** 压缩到缓存再搬进受限目录；失败抛 [ArchiveWriteBlockedException]。 */
    private suspend fun compressViaStage(
        sources: List<File>, targetArchive: File, format: ArchiveFormat,
        level: ZipCompressLevel,
        onProgress: ((Long, Long) -> Unit)?
    ): Boolean = withContext(Dispatchers.IO) {
        requireRootBridge(targetArchive)
        val stage = newStageFile(targetArchive.name)
        try {
            val result = javaOp.createArchive(stage, sources, format, onProgress, level)
            if (!result.isSuccess) {
                AppLog.w(TAG, "Stage compress: Java compress failed: ${result.exceptionOrNull()?.message}")
                return@withContext false
            }
            bridgeFileIntoPlace(stage, targetArchive)
            true
        } finally {
            suRm(stage.absolutePath)
        }
    }

    /**
     * 受限目录里「改归档」的通用中转：su cp 归档到缓存 → [block] 用 Java 改 → 搬回目标。
     *
     * @return block 的结果；block 失败返回 null（归档保持原样，不会被半成品覆盖）。
     */
    private suspend fun <T> updateArchiveViaStage(
        archive: File, stage: File, block: suspend (File) -> Result<T>
    ): T? {
        requireRootBridge(archive)
        val srcQ = RootShell.shellSingleQuote(archive.absolutePath)
        val dstQ = RootShell.shellSingleQuote(stage.absolutePath)
        val cp = RootShell.execSu("cp -f $srcQ $dstQ 2>&1", 300_000L)
        if (cp.exitCode != 0 || !stage.exists() || stage.length() <= 0L) {
            throw ArchiveWriteBlockedException(
                archive.absolutePath,
                "缓存中转失败：无法把归档复制到 ${STAGE_DIR_NAME}/（${cp.stdout.trim().take(160)}）"
            )
        }
        val result = block(stage)
        if (result.isFailure) {
            AppLog.w(TAG, "Stage update failed for ${archive.name}: ${result.exceptionOrNull()?.message}")
            return null
        }
        bridgeFileIntoPlace(stage, archive)
        return result.getOrNull()
    }

    /** 中转前置条件：root 可用 + su 读得到缓存；不满足直接给具体原因。 */
    private fun requireRootBridge(target: File) {
        if (!RootShell.isAvailable()) {
            throw ArchiveWriteBlockedException(
                target.absolutePath,
                "SELinux 受限目录需要 root 中转，当前没有 root 权限"
            )
        }
        if (!suCanReadStageDir()) {
            throw ArchiveWriteBlockedException(
                target.absolutePath,
                "su 读不到缓存中转目录 ${stageDir().absolutePath}，无法搬运"
            )
        }
    }

    /** 中转用的源列表 + 清理动作。 */
    private class StagedSources(val sources: List<File>, val cleanup: () -> Unit)

    /** 这个源 App 进程读不到真实字节吗（需要 su 拷到缓存）。 */
    private fun needsRootStaging(src: File): Boolean =
        isViewIsolatedPath(src.absolutePath) ||
            isAdbRestrictedPath(src.absolutePath) ||
            !src.canRead()

    /**
     * 受限源（第三方 Android/data、Android/obb、/data/adb，以及 App 读不到的路径）
     * 先 su cp 到缓存：App 普通 uid 读到的是假 stat / 0 字节流，直接压会得到空归档。
     * 非受限源原样保留；单个源复制失败就退回原路径（压缩会自己报错，不静默丢内容）。
     */
    private suspend fun stageUnreadableSources(sources: List<File>): StagedSources {
        if (!sources.any { needsRootStaging(it) }) return StagedSources(sources) {}
        val dir = File(stageDir(), "src_${System.nanoTime()}")
        if (!dir.mkdirs()) {
            AppLog.w(TAG, "Stage: cannot create source dir in cache, using original sources")
            return StagedSources(sources) {}
        }
        val mapped = ArrayList<File>(sources.size)
        for (src in sources) {
            if (!needsRootStaging(src)) {
                mapped.add(src)
                continue
            }
            val dst = File(dir, src.name)
            val r = RootShell.execSu(
                "cp -d -p -R ${RootShell.shellSingleQuote(src.absolutePath)} " +
                    "${RootShell.shellSingleQuote(dst.absolutePath)} 2>&1",
                300_000L
            )
            if (r.exitCode != 0 || !dst.exists()) {
                AppLog.w(TAG, "Stage: source copy failed for ${src.name}: ${r.stdout.trim()}")
                mapped.add(src)
            } else {
                mapped.add(dst)
            }
        }
        return StagedSources(mapped) { suRm(dir.absolutePath) }
    }

    // ======================== 删除条目 ========================

    /**
     * 从归档中删除指定条目（通用版）。
     *
     * 纯 ZIP 支持 Java 路径；受限目录（`/data/adb` 等）走缓存中转；其他格式需 root 二进制。
     */
    suspend fun removeArchiveEntries(
        archive: File, selectionPaths: Collection<String>
    ): Boolean = withContext(Dispatchers.IO) {
        val format = detectFormat(archive)
        if (!format.isKnown()) return@withContext false

        val fast = withChmodWindow(archive) {
            javaOp.removeEntries(archive, selectionPaths, format)
        }
        if (fast is ChmodWindow.Done) {
            if (fast.value.isSuccess) {
                ArchiveReadCache.invalidate(archive)
                return@withContext true
            }
            AppLog.w(
                TAG,
                "Java removeEntries failed for $format: ${fast.value.exceptionOrNull()?.message}, " +
                    if (isSelinuxBlockedError(fast.value.exceptionOrNull())) "fallback to cache bridge"
                    else "trying root..."
            )
            if (!isSelinuxBlockedError(fast.value.exceptionOrNull())) {
                return@withContext removeEntriesViaRootBinary(archive, selectionPaths, format)
            }
        }

        // SELinux 拦住 App 进程：拷到缓存删完再搬回去
        val stagedOk = runCatching {
            val stage = newStageFile(archive.name)
            try {
                updateArchiveViaStage(archive, stage) { staged ->
                    javaOp.removeEntries(staged, selectionPaths, format)
                } != null
            } finally {
                suRm(stage.absolutePath)
            }
        }.getOrElse { e ->
            AppLog.e(TAG, "removeEntries cache bridge failed: ${e.message}")
            false
        }
        if (stagedOk) {
            ArchiveReadCache.invalidate(archive)
            return@withContext true
        }

        removeEntriesViaRootBinary(archive, selectionPaths, format)
    }

    /** 最后兜底：root 7z 二进制删条目（设备上不一定有）。 */
    private suspend fun removeEntriesViaRootBinary(
        archive: File, selectionPaths: Collection<String>, format: ArchiveFormat
    ): Boolean {
        if (!RootShell.isAvailable()) return false
        val rootResult = rootOp.removeEntries(archive, selectionPaths, format)
        if (rootResult.isSuccess) {
            ArchiveReadCache.invalidate(archive)
            return true
        }
        val rootEx = rootResult.exceptionOrNull()
        if (rootEx is MissingBinaryException || rootEx is RootExecuteException) {
            throw rootEx
        }
        return false
    }

    /** 保留旧 API 名：从 ZIP 中删除指定条目。 */
    suspend fun removeZipEntries(
        zipFile: File, selectionPaths: Collection<String>
    ): Boolean = removeArchiveEntries(zipFile, selectionPaths)

    // ======================== 传输（解压 + 可选删除） ========================

    /**
     * 将归档内选中项解压到 [targetDir]；若 [removeFromArchive] 为 true，成功后删除。
     */
    suspend fun transferArchiveEntries(
        archive: File, targetDir: File,
        selectionPaths: Collection<String>,
        removeFromArchive: Boolean
    ): Boolean = withContext(Dispatchers.IO) {
        val selectors = selectionPaths.map { normalizeSelector(it) }.filter { it.isNotEmpty() }
        if (selectors.isEmpty()) return@withContext false
        if (!extractArchiveEntries(archive, targetDir, selectors)) return@withContext false
        if (!removeFromArchive) return@withContext true
        removeArchiveEntries(archive, selectors)
    }

    /** 保留旧 API 名。 */
    suspend fun transferZipEntries(
        zipFile: File, targetDir: File,
        selectionPaths: Collection<String>,
        removeFromZip: Boolean
    ): Boolean = transferArchiveEntries(zipFile, targetDir, selectionPaths, removeFromZip)

    // ======================== 选择器工具方法 ========================

    fun normalizeSelector(path: String): String {
        val n = path.replace('\\', '/').trimStart('/')
        if (n.isEmpty()) return ""
        return n
    }

    fun selectorForEntry(entry: ArchiveEntryMeta): String {
        if (entry.zipPath.isEmpty()) return ""
        return if (entry.isDirectory && !entry.zipPath.endsWith("/")) {
            "${entry.zipPath}/"
        } else {
            entry.zipPath
        }
    }

    fun entryMatchesSelector(entryName: String, selectors: Set<String>): Boolean {
        val name = entryName.replace('\\', '/')
        return selectors.any { sel ->
            if (sel.endsWith("/")) {
                name == sel.trimEnd('/') || name.startsWith(sel)
            } else {
                name == sel
            }
        }
    }
}

/**
 * 「缓存 → SELinux 受限目录」的搬运命令。
 *
 * 独立成对象的原因：这段 shell 一旦拼错，真机上只会得到一句 `exitCode=1`，
 * 拆出来后可以在 JVM 单测里逐条断言（mkdir / mv→cp 兜底 / 原子换名 / chmod / restorecon）。
 *
 * 语义：
 * - `mv` 先走：同一分区（cache 与 /data/adb 都在 /data）纯 rename，最快；
 * - `mv` 失败（跨分区、或 SELinux 不许跨类型 rename）→ `cp` 兜底；
 * - 先写 `<目标目录>/.<名字>.bridge_<纳秒>` 再 `mv -f` 换名：目标名上不会出现半成品；
 * - `chmod 644` + `chown 0:0` + `restorecon`：新文件统一给最保守的权限，并让 SELinux
 *   按默认策略重新打标（否则会继承到 app 的 context，别的进程依旧读不了）。
 *
 * 公开而不是 internal：app 模块的 JVM 单测要能直接断言拼出来的命令。
 */
object RootBridgeCommand {

    /** 成功标记：光看 exitCode 不够（`restorecon` 之类失败不该毁掉整次搬运）。 */
    const val OK_MARKER = "HT_BRIDGE_OK"

    fun build(parentQ: String, stageQ: String, tmpQ: String, targetQ: String): String = buildString {
        append("mkdir -p $parentQ 2>/dev/null || { echo HT_BRIDGE_MKDIR_FAILED; exit 1; }; ")
        append("( mv -f $stageQ $tmpQ 2>/dev/null || cp -f $stageQ $tmpQ ) ")
        append("|| { rm -f $tmpQ; echo HT_BRIDGE_COPY_FAILED; exit 1; }; ")
        append("mv -f $tmpQ $targetQ || { rm -f $tmpQ; echo HT_BRIDGE_MOVE_FAILED; exit 1; }; ")
        append("chmod 644 $targetQ 2>/dev/null; ")
        append("chown 0:0 $targetQ 2>/dev/null; ")
        append("restorecon $targetQ >/dev/null 2>&1; ")
        append("echo $OK_MARKER")
    }
}
