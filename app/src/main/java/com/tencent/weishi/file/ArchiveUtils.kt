package com.tencent.weishi.file

import com.tencent.weishi.util.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * 压缩与解压缩工具类
 */
object ArchiveUtils {

    /** 压缩包内某一层的子项（用于预览浏览）。 */
    data class ZipChildEntry(
        val displayName: String,
        /** ZIP 内完整路径，目录以 `/` 结尾。 */
        val zipPath: String,
        val isDirectory: Boolean,
        val sizeBytes: Long,
        val modifiedMs: Long
    )

    /**
     * 压缩文件或文件夹为 ZIP
     * @param sources 要压缩的文件列表
     * @param targetZip 目标 ZIP 文件
     * @return 是否成功
     */
    suspend fun compressToZip(sources: List<File>, targetZip: File): Boolean = withContext(Dispatchers.IO) {
        try {
            ZipOutputStream(BufferedOutputStream(FileOutputStream(targetZip))).use { zos ->
                for (source in sources) {
                    if (source.isDirectory) {
                        zipDirectory(source, source.name, zos)
                    } else {
                        zipFile(source, source.name, zos)
                    }
                }
            }
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    private fun zipDirectory(dir: File, basePath: String, zos: ZipOutputStream) {
        val files = dir.listFiles() ?: return
        // 添加目录条目
        val dirEntry = ZipEntry("$basePath/")
        zos.putNextEntry(dirEntry)
        zos.closeEntry()
        
        for (file in files) {
            val entryPath = "$basePath/${file.name}"
            if (file.isDirectory) {
                zipDirectory(file, entryPath, zos)
            } else {
                zipFile(file, entryPath, zos)
            }
        }
    }

    private fun zipFile(file: File, entryPath: String, zos: ZipOutputStream) {
        BufferedInputStream(FileInputStream(file)).use { bis ->
            val entry = ZipEntry(entryPath)
            zos.putNextEntry(entry)
            bis.copyTo(zos, 8192)
            zos.closeEntry()
        }
    }

    /**
     * 解压 ZIP 文件（支持 Root 权限）
     * @param zipFile ZIP 文件
     * @param targetDir 目标目录
     * @return 是否成功
     */
    suspend fun extractZip(zipFile: File, targetDir: File): Boolean = withContext(Dispatchers.IO) {
        val all = collectAllEntryNames(zipFile)
        if (all.isEmpty()) return@withContext false
        extractZipEntries(zipFile, targetDir, all)
    }

    /** 列出 ZIP 内指定前缀下的直接子项（用于压缩包预览）。 */
    suspend fun listZipChildren(zipFile: File, prefix: String = ""): List<ZipChildEntry> =
        withContext(Dispatchers.IO) {
            listZipChildrenBlocking(zipFile, prefix)
        }

    private fun listZipChildrenBlocking(zipFile: File, prefix: String): List<ZipChildEntry> {
        if (!zipFile.exists() || !zipFile.canRead()) return emptyList()
        val normPrefix = normalizeZipPrefix(prefix)
        val children = linkedMapOf<String, ZipChildEntry>()
        try {
            ZipFile(zipFile).use { zf ->
                val entries = zf.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    val name = entry.name.replace('\\', '/')
                    if (normPrefix.isNotEmpty() && !name.startsWith(normPrefix)) continue
                    val relative = if (normPrefix.isEmpty()) name else name.removePrefix(normPrefix)
                    if (relative.isEmpty()) continue
                    val slash = relative.indexOf('/')
                    if (slash < 0) {
                        if (!children.containsKey(relative)) {
                            children[relative] = ZipChildEntry(
                                displayName = relative,
                                zipPath = normPrefix + relative,
                                isDirectory = false,
                                sizeBytes = entry.size.coerceAtLeast(0L),
                                modifiedMs = entry.time.coerceAtLeast(0L)
                            )
                        }
                    } else {
                        val dirSeg = relative.substring(0, slash + 1)
                        if (!children.containsKey(dirSeg)) {
                            children[dirSeg] = ZipChildEntry(
                                displayName = dirSeg.removeSuffix("/"),
                                zipPath = normPrefix + dirSeg,
                                isDirectory = true,
                                sizeBytes = 0L,
                                modifiedMs = entry.time.coerceAtLeast(0L)
                            )
                        }
                    }
                }
            }
        } catch (e: Exception) {
            AppLog.e("ArchiveUtils", "listZipChildren failed", e)
            return emptyList()
        }
        return children.values.sortedWith(
            compareBy<ZipChildEntry> { !it.isDirectory }
                .thenBy { it.displayName.lowercase() }
        )
    }

    /**
     * 解压 ZIP 内指定条目（文件或整个目录树）。
     * @param selectionPaths ZIP 内路径，目录应以 `/` 结尾。
     */
    suspend fun extractZipEntries(
        zipFile: File,
        targetDir: File,
        selectionPaths: Collection<String>
    ): Boolean = withContext(Dispatchers.IO) {
        val names = expandSelectionToEntryNames(zipFile, selectionPaths)
        if (names.isEmpty()) return@withContext false
        val standard = tryExtractSelectedStandard(zipFile, targetDir, names)
        if (standard) return@withContext true
        AppLog.w("ArchiveUtils", "Selective standard extraction failed, trying root...")
        tryExtractSelectedWithRoot(zipFile, targetDir, selectionPaths)
    }

    /**
     * 将 ZIP 内选中项解压到 [targetDir]；若 [removeFromZip] 为 true，成功后从原压缩包删除这些条目。
     */
    suspend fun transferZipEntries(
        zipFile: File,
        targetDir: File,
        selectionPaths: Collection<String>,
        removeFromZip: Boolean
    ): Boolean = withContext(Dispatchers.IO) {
        val selectors = selectionPaths.map { normalizeSelector(it) }.filter { it.isNotEmpty() }
        if (selectors.isEmpty()) return@withContext false
        if (!extractZipEntries(zipFile, targetDir, selectors)) return@withContext false
        if (!removeFromZip) return@withContext true
        removeZipEntries(zipFile, selectors)
    }

    /** 从 ZIP 中删除指定路径（及其子树）。 */
    suspend fun removeZipEntries(
        zipFile: File,
        selectionPaths: Collection<String>
    ): Boolean = withContext(Dispatchers.IO) {
        val selectors = selectionPaths.map { normalizeSelector(it) }.filter { it.isNotEmpty() }.toSet()
        if (selectors.isEmpty()) return@withContext false
        if (tryRemoveZipEntriesStandard(zipFile, selectors)) return@withContext true
        AppLog.w("ArchiveUtils", "Standard zip remove failed, trying root...")
        tryRemoveZipEntriesWithRoot(zipFile, selectors)
    }

    fun normalizeSelector(path: String): String {
        val n = path.replace('\\', '/').trimStart('/')
        if (n.isEmpty()) return ""
        return if (n.endsWith("/")) n else n
    }

    fun selectorForEntry(entry: ZipChildEntry): String {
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

    private fun normalizeZipPrefix(prefix: String): String {
        if (prefix.isEmpty()) return ""
        val p = prefix.replace('\\', '/').trimStart('/')
        return if (p.endsWith("/")) p else "$p/"
    }

    private fun collectAllEntryNames(zipFile: File): List<String> {
        if (!zipFile.exists() || !zipFile.canRead()) return emptyList()
        return try {
            ZipFile(zipFile).use { zf ->
                zf.entries().asSequence().map { it.name.replace('\\', '/') }.toList()
            }
        } catch (e: Exception) {
            AppLog.e("ArchiveUtils", "collectAllEntryNames failed", e)
            emptyList()
        }
    }

    private fun expandSelectionToEntryNames(zipFile: File, selectionPaths: Collection<String>): List<String> {
        if (!zipFile.exists() || !zipFile.canRead()) return emptyList()
        val selectors = selectionPaths.map { path ->
            val n = path.replace('\\', '/')
            if (n.endsWith("/")) n else n
        }.toSet()
        if (selectors.isEmpty()) return emptyList()
        return try {
            ZipFile(zipFile).use { zf ->
                zf.entries().asSequence()
                    .map { it.name.replace('\\', '/') }
                    .filter { name ->
                        selectors.any { sel ->
                            if (sel.endsWith("/")) {
                                name == sel.trimEnd('/') || name.startsWith(sel)
                            } else {
                                name == sel
                            }
                        }
                    }
                    .distinct()
                    .toList()
            }
        } catch (e: Exception) {
            AppLog.e("ArchiveUtils", "expandSelection failed", e)
            emptyList()
        }
    }

    private fun tryExtractSelectedStandard(
        zipFile: File,
        targetDir: File,
        entryNames: List<String>
    ): Boolean {
        if (entryNames.isEmpty()) return false
        try {
            if (!targetDir.exists() && !targetDir.mkdirs() && !targetDir.exists()) {
                return false
            }
            val nameSet = entryNames.toSet()
            var extracted = 0
            ZipFile(zipFile).use { zf ->
                for (entryName in nameSet) {
                    val entry = zf.getEntry(entryName) ?: continue
                    val out = File(targetDir, entry.name.replace('\\', '/'))
                    if (!isSafeZipTarget(targetDir, out)) {
                        AppLog.e("ArchiveUtils", "Zip Slip: $entryName")
                        return false
                    }
                    if (entry.isDirectory) {
                        out.mkdirs()
                    } else {
                        out.parentFile?.mkdirs()
                        zf.getInputStream(entry).use { input ->
                            BufferedOutputStream(FileOutputStream(out)).use { bos ->
                                input.copyTo(bos, 8192)
                            }
                        }
                        extracted++
                    }
                }
            }
            return extracted > 0 || entryNames.any { it.endsWith("/") }
        } catch (e: Exception) {
            AppLog.e("ArchiveUtils", "Selective extraction failed", e)
            return false
        }
    }

    private fun tryExtractSelectedWithRoot(
        zipFile: File,
        targetDir: File,
        selectionPaths: Collection<String>
    ): Boolean {
        if (!com.tencent.weishi.root.RootShell.isAvailable()) return false
        if (!targetDir.exists()) {
            if (!com.tencent.weishi.root.RootShell.mkdir(targetDir.absolutePath)) return false
        }
        val zipPath = com.tencent.weishi.root.RootShell.shellSingleQuote(zipFile.absolutePath)
        val targetPath = com.tencent.weishi.root.RootShell.shellSingleQuote(targetDir.absolutePath)
        val patterns = selectionPaths.map { path ->
            val n = path.replace('\\', '/')
            com.tencent.weishi.root.RootShell.shellSingleQuote(
                if (n.endsWith("/")) "${n}*" else n
            )
        }
        val patternArg = patterns.joinToString(" ")
        val commands = listOf(
            "unzip -o $zipPath $patternArg -d $targetPath 2>&1",
            "busybox unzip -o $zipPath $patternArg -d $targetPath 2>&1"
        )
        for (cmd in commands) {
            val result = com.tencent.weishi.root.RootShell.execSu(cmd, 300000L)
            if (result.exitCode == 0 ||
                result.stdout.contains("inflating:") ||
                result.stdout.contains("extracting:")
            ) {
                com.tencent.weishi.root.RootShell.execSu("chmod -R 755 $targetPath 2>&1", 30000L)
                return true
            }
        }
        return false
    }

    private fun isSafeZipTarget(targetDir: File, outFile: File): Boolean {
        return try {
            outFile.canonicalPath.startsWith(targetDir.canonicalPath)
        } catch (_: Exception) {
            false
        }
    }

    private fun tryRemoveZipEntriesStandard(zipFile: File, selectors: Set<String>): Boolean {
        if (!zipFile.exists() || !zipFile.canRead()) return false
        val tempFile = File(zipFile.parentFile, ".${zipFile.name}.rebuild")
        try {
            var kept = 0
            ZipOutputStream(BufferedOutputStream(FileOutputStream(tempFile))).use { zos ->
                ZipFile(zipFile).use { zf ->
                    val entries = zf.entries()
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        val name = entry.name.replace('\\', '/')
                        if (entryMatchesSelector(name, selectors)) continue
                        copyZipEntry(zf, entry, zos)
                        kept++
                    }
                }
            }
            if (kept == 0) {
                ZipOutputStream(BufferedOutputStream(FileOutputStream(tempFile))).use { }
            }
            if (!zipFile.delete()) {
                tempFile.delete()
                return false
            }
            if (!tempFile.renameTo(zipFile)) {
                FileOutputStream(zipFile).use { out ->
                    tempFile.inputStream().use { input -> input.copyTo(out) }
                }
                tempFile.delete()
            }
            return true
        } catch (e: Exception) {
            AppLog.e("ArchiveUtils", "removeZipEntries failed", e)
            tempFile.delete()
            return false
        }
    }

    private fun copyZipEntry(zf: ZipFile, entry: ZipEntry, zos: ZipOutputStream) {
        val newEntry = ZipEntry(entry.name)
        newEntry.time = entry.time
        newEntry.method = entry.method
        if (entry.size >= 0) {
            newEntry.size = entry.size
            newEntry.compressedSize = entry.compressedSize
            newEntry.crc = entry.crc
        }
        zos.putNextEntry(newEntry)
        if (!entry.isDirectory) {
            zf.getInputStream(entry).use { input -> input.copyTo(zos, 8192) }
        }
        zos.closeEntry()
    }

    private fun tryRemoveZipEntriesWithRoot(zipFile: File, selectors: Set<String>): Boolean {
        if (!com.tencent.weishi.root.RootShell.isAvailable()) return false
        val zipPath = com.tencent.weishi.root.RootShell.shellSingleQuote(zipFile.absolutePath)
        val patterns = selectors.map { sel ->
            val n = sel.replace('\\', '/')
            com.tencent.weishi.root.RootShell.shellSingleQuote(
                if (n.endsWith("/")) "${n}*" else n
            )
        }
        val patternArg = patterns.joinToString(" ")
        val commands = listOf(
            "zip -d $zipPath $patternArg 2>&1",
            "busybox zip -d $zipPath $patternArg 2>&1"
        )
        for (cmd in commands) {
            val result = com.tencent.weishi.root.RootShell.execSu(cmd, 120000L)
            if (result.exitCode == 0) return true
        }
        return false
    }
    
    /**
     * 标准方法解压 ZIP
     */
    private fun tryExtractZipStandard(zipFile: File, targetDir: File): Boolean {
        try {
            // 检查源文件
            if (!zipFile.exists() || !zipFile.canRead()) {
                AppLog.e("ArchiveUtils", "Cannot read zip file: ${zipFile.absolutePath}")
                return false
            }
            
            // 创建目标目录
            if (!targetDir.exists()) {
                val created = targetDir.mkdirs()
                if (!created && !targetDir.exists()) {
                    AppLog.e("ArchiveUtils", "Cannot create target directory: ${targetDir.absolutePath}")
                    return false
                }
            }
            
            var extractedCount = 0
            ZipInputStream(BufferedInputStream(FileInputStream(zipFile))).use { zis ->
                var entry: ZipEntry? = zis.nextEntry
                while (entry != null) {
                    val file = File(targetDir, entry.name)
                    if (!isSafeZipTarget(targetDir, file)) {
                        AppLog.e("ArchiveUtils", "Zip Slip detected: ${entry.name}")
                        return false
                    }
                    
                    if (entry.isDirectory) {
                        file.mkdirs()
                    } else {
                        file.parentFile?.mkdirs()
                        try {
                            BufferedOutputStream(FileOutputStream(file)).use { bos ->
                                zis.copyTo(bos, 8192)
                            }
                            extractedCount++
                        } catch (e: Exception) {
                            AppLog.e("ArchiveUtils", "Failed to extract: ${entry.name}", e)
                            throw e
                        }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
            
            AppLog.d("ArchiveUtils", "Successfully extracted $extractedCount files")
            return extractedCount > 0
        } catch (e: Exception) {
            AppLog.e("ArchiveUtils", "Standard extraction failed", e)
            return false
        }
    }
    
    /**
     * 使用 Root 权限解压 ZIP
     */
    private fun tryExtractZipWithRoot(zipFile: File, targetDir: File): Boolean {
        try {
            // 检查 Root 权限
            if (!com.tencent.weishi.root.RootShell.isAvailable()) {
                AppLog.e("ArchiveUtils", "Root not available")
                return false
            }
            
            // 确保目标目录存在
            if (!targetDir.exists()) {
                val mkdirResult = com.tencent.weishi.root.RootShell.mkdir(targetDir.absolutePath)
                if (!mkdirResult) {
                    AppLog.e("ArchiveUtils", "Failed to create target directory with root")
                    return false
                }
            }
            
            // 使用 unzip 命令解压
            val zipPath = com.tencent.weishi.root.RootShell.shellSingleQuote(zipFile.absolutePath)
            val targetPath = com.tencent.weishi.root.RootShell.shellSingleQuote(targetDir.absolutePath)
            
            // 尝试多种解压命令
            val commands = listOf(
                // 标准 unzip
                "unzip -o $zipPath -d $targetPath 2>&1",
                // busybox unzip
                "busybox unzip -o $zipPath -d $targetPath 2>&1",
                // toybox unzip (如果有)
                "toybox unzip -o $zipPath -d $targetPath 2>&1"
            )
            
            for (cmd in commands) {
                AppLog.d("ArchiveUtils", "Trying: $cmd")
                val result = com.tencent.weishi.root.RootShell.execSu(cmd, 300000L)
                
                if (result.exitCode == 0 || result.stdout.contains("inflating:") || result.stdout.contains("extracting:")) {
                    AppLog.d("ArchiveUtils", "✓ Root extraction successful")
                    AppLog.d("ArchiveUtils", "Output: ${result.stdout}")
                    
                    // 修复权限，确保应用可以访问
                    val chmodResult = com.tencent.weishi.root.RootShell.execSu(
                        "chmod -R 755 $targetPath 2>&1",
                        30000L
                    )
                    AppLog.d("ArchiveUtils", "Chmod result: ${chmodResult.exitCode}")
                    
                    return true
                } else {
                    AppLog.w("ArchiveUtils", "Command failed: exit=${result.exitCode}")
                    AppLog.w("ArchiveUtils", "stdout: ${result.stdout}")
                    AppLog.w("ArchiveUtils", "stderr: ${result.stderr}")
                }
            }
            
            AppLog.e("ArchiveUtils", "All root extraction methods failed")
            return false
            
        } catch (e: Exception) {
            AppLog.e("ArchiveUtils", "Root extraction error", e)
            return false
        }
    }

    /**
     * 判断文件是否为压缩包
     */
    fun isArchive(file: File): Boolean {
        val ext = file.extension.lowercase()
        return ext in setOf("zip", "jar", "apk")
    }
}
