package com.tencent.weishi.file

import com.tencent.weishi.core.root.RootShell
import com.tencent.weishi.core.common.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/**
 * Root 二进制兜底归档操作。
 *
 * 通过 RootShell 调用设备上的 7z / busybox 7z 二进制，处理纯 Java 无法解决的场景：
 * - RAR 解压
 * - 加密 7z 解压
 * - 创建 7z 压缩包
 *
 * 懒加载策略：不在冷启动时释放二进制，仅在首次需要时才检查。
 */
class RootBinaryArchiveOperator : ArchiveOperator {

    companion object {
        private const val TAG = "RootBinaryArchive"
        private const val TIMEOUT_EXTRACT = 300_000L  // 5 min
        private const val TIMEOUT_CREATE = 300_000L
    }

    /** 检查 root 是否可用。 */
    private fun rootAvailable(): Boolean {
        return try {
            RootShell.isAvailable()
        } catch (_: Exception) {
            false
        }
    }

    private fun q(path: String) = RootShell.shellSingleQuote(path)

    // ======================== ArchiveOperator 接口 ========================

    override suspend fun listChildren(
        archive: File, prefix: String, format: ArchiveFormat
    ): List<ArchiveEntryMeta> = withContext(Dispatchers.IO) {
        if (!rootAvailable()) return@withContext emptyList()
        // 使用 7z l 列出归档内容
        val archivePath = q(archive.absolutePath)
        val cmd = "7z l -slt $archivePath 2>&1"
        val result = RootShell.execSu(cmd, 30_000L)
        if (result.exitCode != 0 && !result.stdout.contains("path =")) {
            AppLog.w(TAG, "7z list failed: ${result.stdout}")
            return@withContext emptyList()
        }
        parse7zListOutput(result.stdout, prefix)
    }

    override suspend fun extractEntries(
        archive: File, targetDir: File, selectionPaths: Collection<String>,
        format: ArchiveFormat, onProgress: ((Long, Long) -> Unit)?
    ): Result<Unit> = withContext(Dispatchers.IO) {
        if (!rootAvailable()) return@withContext Result.failure(
            MissingBinaryException("Root not available")
        )
        if (!targetDir.exists()) {
            if (!RootShell.mkdir(targetDir.absolutePath)) return@withContext Result.failure(
                RootExecuteException("Failed to create target directory: ${targetDir.absolutePath}")
            )
        }
        val archivePath = q(archive.absolutePath)
        val targetPath = q(targetDir.absolutePath)
        val patterns = selectionPaths.map { path ->
            val n = path.replace('\\', '/')
            q(if (n.endsWith("/")) "${n}*" else n)
        }
        val patternArg = patterns.joinToString(" ")

        val commands = listOf(
            "7z x -y $archivePath $patternArg -o$targetPath 2>&1",
            "busybox 7z x -y $archivePath $patternArg -o$targetPath 2>&1"
        )
        for (cmd in commands) {
            val result = RootShell.execSu(cmd, TIMEOUT_EXTRACT)
            if (result.exitCode == 0 || result.stdout.contains("Everything is Ok")) {
                RootShell.execSu("chmod -R 755 $targetPath 2>&1", 30_000L)
                return@withContext Result.success(Unit)
            }
        }
        AppLog.w(TAG, "Root extract entries failed for $format")
        Result.failure(RootExecuteException("Root 7z extract entries failed for $format"))
    }

    override suspend fun extractAll(
        archive: File, targetDir: File, format: ArchiveFormat,
        onProgress: ((Long, Long) -> Unit)?
    ): Result<Unit> = withContext(Dispatchers.IO) {
        if (!rootAvailable()) return@withContext Result.failure(
            MissingBinaryException("Root not available")
        )
        if (!targetDir.exists()) {
            if (!RootShell.mkdir(targetDir.absolutePath)) return@withContext Result.failure(
                RootExecuteException("Failed to create target directory: ${targetDir.absolutePath}")
            )
        }
        val archivePath = q(archive.absolutePath)
        val targetPath = q(targetDir.absolutePath)

        val commands = listOf(
            "7z x -y $archivePath -o$targetPath 2>&1",
            "busybox 7z x -y $archivePath -o$targetPath 2>&1"
        )
        for (cmd in commands) {
            val result = RootShell.execSu(cmd, TIMEOUT_EXTRACT)
            if (result.exitCode == 0 || result.stdout.contains("Everything is Ok")) {
                RootShell.execSu("chmod -R 755 $targetPath 2>&1", 30_000L)
                return@withContext Result.success(Unit)
            }
        }
        AppLog.w(TAG, "Root extractAll failed for $format")
        Result.failure(RootExecuteException("Root 7z extractAll failed for $format"))
    }

    override suspend fun createArchive(
        targetArchive: File, sources: List<File>, format: ArchiveFormat,
        onProgress: ((Long, Long) -> Unit)?, level: ZipCompressLevel
    ): Result<Unit> = withContext(Dispatchers.IO) {
        if (!rootAvailable()) return@withContext Result.failure(
            MissingBinaryException("Root not available")
        )
        if (format != ArchiveFormat.SEVEN_Z) {
            AppLog.w(TAG, "RootBinary only supports creating 7z, got $format")
            return@withContext Result.failure(
                IOException("RootBinary only supports creating 7z, got $format")
            )
        }
        val targetPath = q(targetArchive.absolutePath)
        val sourceArgs = sources.joinToString(" ") { q(it.absolutePath) }

        val commands = listOf(
            "7z a -y $targetPath $sourceArgs 2>&1",
            "busybox 7z a -y $targetPath $sourceArgs 2>&1"
        )
        for (cmd in commands) {
            val result = RootShell.execSu(cmd, TIMEOUT_CREATE)
            if (result.exitCode == 0 || result.stdout.contains("Everything is Ok")) {
                return@withContext Result.success(Unit)
            }
        }
        AppLog.w(TAG, "Root create 7z failed")
        Result.failure(RootExecuteException("Root 7z create failed"))
    }

    override suspend fun removeEntries(
        archive: File, selectionPaths: Collection<String>, format: ArchiveFormat
    ): Result<Unit> = withContext(Dispatchers.IO) {
        if (!rootAvailable()) return@withContext Result.failure(
            MissingBinaryException("Root not available")
        )
        if (format != ArchiveFormat.ZIP && format != ArchiveFormat.SEVEN_Z) {
            return@withContext Result.failure(
                IOException("RootBinary does not support removing from $format")
            )
        }
        val archivePath = q(archive.absolutePath)
        val patterns = selectionPaths.map { sel ->
            val n = sel.replace('\\', '/')
            q(if (n.endsWith("/")) "${n}*" else n)
        }
        val patternArg = patterns.joinToString(" ")

        val commands = listOf(
            "7z d -y $archivePath $patternArg 2>&1",
            "busybox 7z d -y $archivePath $patternArg 2>&1"
        )
        for (cmd in commands) {
            val result = RootShell.execSu(cmd, 120_000L)
            if (result.exitCode == 0) return@withContext Result.success(Unit)
        }
        AppLog.w(TAG, "Root remove entries failed")
        Result.failure(RootExecuteException("Root 7z remove entries failed"))
    }

    // ======================== 工具方法 ========================

    /**
     * 解析 7z l -slt 的输出为 ArchiveEntryMeta 列表。
     * 输出格式：每个条目以 "path = xxx" 开头，后续行包含 size / modified / isDir 等。
     */
    private fun parse7zListOutput(output: String, prefix: String): List<ArchiveEntryMeta> {
        val norm = if (prefix.isEmpty()) "" else {
            val p = prefix.replace('\\', '/').trimStart('/')
            if (p.endsWith("/")) p else "$p/"
        }
        val children = linkedMapOf<String, ArchiveEntryMeta>()
        var currentPath = ""
        var currentSize = 0L
        var currentModified = 0L
        var currentIsDir = false

        fun flushEntry() {
            if (currentPath.isEmpty()) return
            val name = currentPath.replace('\\', '/')
            if (norm.isNotEmpty() && !name.startsWith(norm)) {
                currentPath = ""; return
            }
            val relative = if (norm.isEmpty()) name else name.removePrefix(norm)
            if (relative.isEmpty()) { currentPath = ""; return }
            val slash = relative.indexOf('/')
            if (slash < 0) {
                if (!children.containsKey(relative)) {
                    children[relative] = ArchiveEntryMeta(
                        displayName = relative,
                        zipPath = norm + relative,
                        isDirectory = currentIsDir,
                        sizeBytes = currentSize.coerceAtLeast(0L),
                        modifiedMs = currentModified
                    )
                }
            } else {
                val dirSeg = relative.substring(0, slash + 1)
                if (!children.containsKey(dirSeg)) {
                    children[dirSeg] = ArchiveEntryMeta(
                        displayName = dirSeg.removeSuffix("/"),
                        zipPath = norm + dirSeg,
                        isDirectory = true,
                        sizeBytes = 0L,
                        modifiedMs = currentModified
                    )
                }
            }
            currentPath = ""
        }

        for (line in output.lines()) {
            val trimmed = line.trim()
            when {
                trimmed.startsWith("path = ") -> {
                    flushEntry()
                    currentPath = trimmed.removePrefix("path = ")
                    currentSize = 0L
                    currentModified = 0L
                    currentIsDir = false
                }
                trimmed.startsWith("size = ") -> {
                    currentSize = trimmed.removePrefix("size = ").toLongOrNull() ?: 0L
                }
                trimmed.startsWith("folder = ") -> {
                    currentIsDir = trimmed.removePrefix("folder = ").trim() == "+"
                }
            }
        }
        flushEntry()

        return children.values.sortedWith(
            compareBy<ArchiveEntryMeta> { !it.isDirectory }.thenBy { it.displayName.lowercase() }
        )
    }
}
