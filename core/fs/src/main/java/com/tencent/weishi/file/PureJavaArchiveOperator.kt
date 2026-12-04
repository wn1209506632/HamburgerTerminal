package com.tencent.weishi.file

import com.tencent.weishi.core.common.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry
import org.apache.commons.compress.archivers.zip.ZipFile
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorOutputStream
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorInputStream
import org.apache.commons.compress.compressors.zstandard.ZstdCompressorOutputStream
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * 纯 Java 归档操作实现，基于 Apache Commons Compress。
 *
 * 支持格式：
 * - ZIP（读写，ZIP64，流直接复制不重压缩）
 * - TAR / TAR.GZ / TAR.BZ2 / TAR.XZ / TAR.ZST（读写）
 * - 7z（只读解压，不支持加密 7z / 创建 7z）
 * - GZ / BZ2 / XZ / ZST（单文件压缩流）
 *
 * 全部使用 128KB 缓冲区，支持进度回调与协程取消。
 */
class PureJavaArchiveOperator : ArchiveOperator {

    companion object {
        private const val TAG = "PureJavaArchive"
        private const val BUF = 128 * 1024 // 128 KB

        /** 探针结果短时缓存：key=目录绝对路径，value=(过期时间戳, 是否可写)。TTL 3 秒。 */
        private val dirWritableCache = ConcurrentHashMap<String, Pair<Long, Boolean>>()
        private const val PROBE_TTL_MS = 3000L

        /**
         * P1-1：判断 [out] 是否确实位于 [root] 目录内。
         *
         * 不能写成 `out.canonicalPath.startsWith(root.canonicalPath)`——裸前缀比较会把
         * `/tmp/DownloadEvil` 当成 `/tmp/Download` 的子路径（Zip Slip 前缀绕过）。
         * 必须先 canonical 化，再要求「完全相等」或「以 root + 分隔符 开头」。
         *
         * 公开给 :app 的纯 JVM 单测（ZipSlipTest）用。
         */
        @JvmStatic
        fun isPathInside(root: File, out: File): Boolean {
            return try {
                val rootPath = root.canonicalPath
                val outPath = out.canonicalPath
                outPath == rootPath || outPath.startsWith(rootPath + File.separator)
            } catch (_: Exception) {
                false
            }
        }
    }

    // ======================== ArchiveOperator 接口 ========================

    override suspend fun listChildren(
        archive: File, prefix: String, format: ArchiveFormat
    ): List<ArchiveEntryMeta> = withContext(Dispatchers.IO) {
        when {
            format == ArchiveFormat.ZIP -> listZipChildren(archive, prefix)
            format.isTarComposite() || format == ArchiveFormat.TAR -> listTarChildren(archive, prefix, format)
            format == ArchiveFormat.SEVEN_Z -> list7zChildren(archive, prefix)
            else -> emptyList()
        }
    }

    override suspend fun extractEntries(
        archive: File, targetDir: File, selectionPaths: Collection<String>,
        format: ArchiveFormat, onProgress: ((Long, Long) -> Unit)?
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val selectors = selectionPaths.map { normalizeSel(it) }.filter { it.isNotEmpty() }.toSet()
        if (selectors.isEmpty()) return@withContext Result.failure(
            ArchiveCorruptedException("No valid selection paths")
        )
        try {
            val ok = when {
                format == ArchiveFormat.ZIP -> extractZipSelected(archive, targetDir, selectors, onProgress)
                format.isTarComposite() || format == ArchiveFormat.TAR ->
                    extractTarSelected(archive, targetDir, selectors, format, onProgress)
                format == ArchiveFormat.SEVEN_Z -> extract7zSelected(archive, targetDir, selectors, onProgress)
                else -> return@withContext Result.failure(
                    ArchiveCorruptedException("Unsupported format for extraction: $format")
                )
            }
            if (ok) Result.success(Unit) else Result.failure(
                ArchiveCorruptedException("Extraction returned no results for $format")
            )
        } catch (e: InsufficientWritePermissionException) {
            Result.failure(e)
        }
    }

    override suspend fun extractAll(
        archive: File, targetDir: File, format: ArchiveFormat,
        onProgress: ((Long, Long) -> Unit)?
    ): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val ok = when {
                format == ArchiveFormat.ZIP -> extractZipAll(archive, targetDir, onProgress)
                format.isTarComposite() || format == ArchiveFormat.TAR ->
                    extractTarAll(archive, targetDir, format, onProgress)
                format == ArchiveFormat.SEVEN_Z -> extract7zAll(archive, targetDir, onProgress)
                else -> return@withContext Result.failure(
                    ArchiveCorruptedException("Unsupported format for extraction: $format")
                )
            }
            if (ok) Result.success(Unit) else Result.failure(
                ArchiveCorruptedException("Extraction returned no results for $format")
            )
        } catch (e: InsufficientWritePermissionException) {
            Result.failure(e)
        }
    }

    override suspend fun createArchive(
        targetArchive: File, sources: List<File>, format: ArchiveFormat,
        onProgress: ((Long, Long) -> Unit)?, level: ZipCompressLevel
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val ok = when {
            format == ArchiveFormat.ZIP -> createZip(targetArchive, sources, onProgress, level)
            format.isTarComposite() || format == ArchiveFormat.TAR ->
                createTar(targetArchive, sources, format, onProgress)
            else -> return@withContext Result.failure(
                IOException("Unsupported format for creation: $format")
            )
        }
        if (ok) Result.success(Unit) else Result.failure(
            IOException("Archive creation failed for $format")
        )
    }

    override suspend fun removeEntries(
        archive: File, selectionPaths: Collection<String>, format: ArchiveFormat
    ): Result<Unit> = withContext(Dispatchers.IO) {
        if (format != ArchiveFormat.ZIP) {
            AppLog.w(TAG, "removeEntries: only ZIP supported, got $format")
            return@withContext Result.failure(
                IOException("Unsupported format for removal: $format")
            )
        }
        val selectors = selectionPaths.map { normalizeSel(it) }.filter { it.isNotEmpty() }.toSet()
        if (selectors.isEmpty()) return@withContext Result.failure(
            ArchiveCorruptedException("No valid selection paths")
        )
        val ok = removeZipSelected(archive, selectors)
        if (ok) Result.success(Unit) else Result.failure(
            IOException("Remove entries failed")
        )
    }

    // ======================== ZIP ========================

    private fun listZipChildren(archive: File, prefix: String): List<ArchiveEntryMeta> {
        if (!archive.exists() || !archive.canRead()) return emptyList()
        val norm = normalizePrefix(prefix)
        val children = linkedMapOf<String, ArchiveEntryMeta>()
        try {
            ZipFile.builder().setFile(archive).get().use { zf ->
                val entries = zf.entries
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    val name = entry.name.replace('\\', '/')
                    if (norm.isNotEmpty() && !name.startsWith(norm)) continue
                    val relative = if (norm.isEmpty()) name else name.removePrefix(norm)
                    if (relative.isEmpty()) continue
                    val slash = relative.indexOf('/')
                    if (slash < 0) {
                        if (!children.containsKey(relative)) {
                            children[relative] = ArchiveEntryMeta(
                                displayName = relative,
                                zipPath = norm + relative,
                                isDirectory = false,
                                sizeBytes = entry.size.coerceAtLeast(0L),
                                modifiedMs = entry.lastModifiedDate.time.coerceAtLeast(0L)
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
                                modifiedMs = entry.lastModifiedDate.time.coerceAtLeast(0L)
                            )
                        }
                    }
                }
            }
        } catch (e: Exception) {
            AppLog.e(TAG, "listZipChildren failed", e)
            return emptyList()
        }
        return children.values.sortedWith(
            compareBy<ArchiveEntryMeta> { !it.isDirectory }.thenBy { it.displayName.lowercase() }
        )
    }

    private fun extractZipAll(
        archive: File, targetDir: File, onProgress: ((Long, Long) -> Unit)?
    ): Boolean {
        if (!ensureDirWritable(targetDir)) {
            throw InsufficientWritePermissionException(targetDir.absolutePath)
        }
        var extracted = 0
        var bytesDone = 0L
        try {
            ZipFile.builder().setFile(archive).get().use { zf ->
                val totalSize = zf.entries.asSequence()
                    .filter { !it.isDirectory }.map { it.size.coerceAtLeast(0L) }.sum()
                val entries = zf.entries
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    val out = File(targetDir, entry.name.replace('\\', '/'))
                    if (!isSafePath(targetDir, out)) {
                        AppLog.e(TAG, "Zip Slip: ${entry.name}")
                        return false
                    }
                    if (entry.isDirectory) {
                        out.mkdirs()
                    } else {
                        out.parentFile?.mkdirs()
                        zf.getInputStream(entry).use { ins ->
                            // 输出流必须 use 关闭：BufferedOutputStream 默认 8KB 缓冲，
                            // 小文件（<8KB）不 close 就是一个 0 字节空文件
                            BufferedOutputStream(FileOutputStream(out)).use { bos ->
                                copyWithProgress(ins, bos, onProgress, bytesDone, totalSize)
                            }
                        }
                        extracted++
                        bytesDone += entry.size.coerceAtLeast(0L)
                    }
                }
            }
        } catch (e: InsufficientWritePermissionException) {
            throw e
        } catch (e: Exception) {
            if (isPermissionError(e)) {
                throw InsufficientWritePermissionException(targetDir.absolutePath, e)
            }
            AppLog.e(TAG, "extractZipAll failed", e)
            return false
        }
        return extracted > 0
    }

    private fun extractZipSelected(
        archive: File, targetDir: File, selectors: Set<String>,
        onProgress: ((Long, Long) -> Unit)?
    ): Boolean {
        if (!ensureDirWritable(targetDir)) {
            throw InsufficientWritePermissionException(targetDir.absolutePath)
        }
        var extracted = 0
        var bytesDone = 0L
        try {
            ZipFile.builder().setFile(archive).get().use { zf ->
                val matching = zf.entries.asSequence()
                    .filter { entryMatches(it.name, selectors) }.toList()
                val totalSize = matching.filter { !it.isDirectory }
                    .map { it.size.coerceAtLeast(0L) }.sum()
                for (entry in matching) {
                    val out = File(targetDir, entry.name.replace('\\', '/'))
                    if (!isSafePath(targetDir, out)) {
                        AppLog.e(TAG, "Zip Slip: ${entry.name}")
                        return false
                    }
                    if (entry.isDirectory) {
                        out.mkdirs()
                    } else {
                        out.parentFile?.mkdirs()
                        zf.getInputStream(entry).use { ins ->
                            BufferedOutputStream(FileOutputStream(out)).use { bos ->
                                copyWithProgress(ins, bos, onProgress, bytesDone, totalSize)
                            }
                        }
                        extracted++
                        bytesDone += entry.size.coerceAtLeast(0L)
                    }
                }
            }
        } catch (e: InsufficientWritePermissionException) {
            throw e
        } catch (e: Exception) {
            if (isPermissionError(e)) {
                throw InsufficientWritePermissionException(targetDir.absolutePath, e)
            }
            AppLog.e(TAG, "extractZipSelected failed", e)
            return false
        }
        return extracted > 0 || selectors.any { it.endsWith("/") }
    }

    private fun createZip(
        target: File, sources: List<File>, onProgress: ((Long, Long) -> Unit)?,
        level: ZipCompressLevel = ZipCompressLevel.NORMAL
    ): Boolean {
        try {
            val totalSize = sources.sumOf { calcTotalSize(it) }
            var bytesDone = 0L
            ZipArchiveOutputStream(BufferedOutputStream(FileOutputStream(target))).use { zos ->
                zos.setEncoding("UTF-8")
                val dirs = LinkedHashSet<String>()
                for (source in sources) {
                    if (source.isDirectory) {
                        bytesDone = addDirToZip(source, source.name, zos, onProgress, bytesDone, totalSize, level, dirs)
                    } else {
                        bytesDone = addFileToZip(source, source.name, zos, onProgress, bytesDone, totalSize, level, dirs)
                    }
                }
            }
            return true
        } catch (e: Exception) {
            AppLog.e(TAG, "createZip failed", e)
            return false
        }
    }

    private fun addDirToZip(
        dir: File, basePath: String, zos: ZipArchiveOutputStream,
        onProgress: ((Long, Long) -> Unit)?, bytesDone: Long, totalSize: Long,
        level: ZipCompressLevel = ZipCompressLevel.NORMAL,
        dirs: MutableSet<String> = LinkedHashSet()
    ): Long {
        val files = dir.listFiles() ?: return bytesDone
        val dirEntry = ZipArchiveEntry("$basePath/")
        zos.putArchiveEntry(dirEntry)
        zos.closeArchiveEntry()
        dirs.add("$basePath/")
        var bd = bytesDone
        for (file in files.sortedBy { it.name }) {
            val entryPath = "$basePath/${file.name}"
            bd = if (file.isDirectory) {
                addDirToZip(file, entryPath, zos, onProgress, bd, totalSize, level, dirs)
            } else {
                addFileToZip(file, entryPath, zos, onProgress, bd, totalSize, level, dirs)
            }
        }
        return bd
    }

    /**
     * 写入单个文件条目。
     *
     * 压缩级别在这层落地：
     * - STORE / APK 模式命中已压缩后缀 → method=STORED（0），size + crc 必须先备好；
     * - 其余 → method=DEFLATED，`zos.setLevel()` 按条目设置（APK 模式逐条 0/6）。
     */
    private fun addFileToZip(
        file: File, entryPath: String, zos: ZipArchiveOutputStream,
        onProgress: ((Long, Long) -> Unit)?, bytesDone: Long, totalSize: Long,
        level: ZipCompressLevel = ZipCompressLevel.NORMAL,
        dirs: MutableSet<String> = LinkedHashSet()
    ): Long {
        ensureParentDirs(zos, entryPath, dirs)
        val stored = ZipEntryPolicy.isStored(level, entryPath)
        val entry = ZipArchiveEntry(file, entryPath)
        if (stored) {
            entry.method = ZipArchiveEntry.STORED
            entry.size = file.length()
            entry.compressedSize = file.length()
            entry.crc = crc32Of(file)
        } else {
            entry.method = ZipArchiveEntry.DEFLATED
            zos.setLevel(ZipEntryPolicy.deflateLevelFor(level, entryPath).coerceIn(0, 9))
        }
        zos.putArchiveEntry(entry)
        BufferedInputStream(FileInputStream(file)).use { bis ->
            copyWithProgress(bis, zos, onProgress, bytesDone, totalSize)
        }
        zos.closeArchiveEntry()
        return bytesDone + file.length()
    }

    /** 计算文件 CRC32（STORED 条目必须在写头之前给出）。 */
    private fun crc32Of(file: File): Long {
        val crc = java.util.zip.CRC32()
        BufferedInputStream(FileInputStream(file), BUF).use { ins ->
            val buf = ByteArray(BUF)
            var n: Int
            while (ins.read(buf).also { n = it } != -1) {
                crc.update(buf, 0, n)
            }
        }
        return crc.value
    }

    /** 写一个目录条目（已写过的不重复写；空路径＝根目录，不写条目）。 */
    private fun writeDirEntry(zos: ZipArchiveOutputStream, dirPath: String, dirs: MutableSet<String>) {
        val clean = dirPath.trim('/')
        if (clean.isEmpty()) return
        val name = "$clean/"
        if (!dirs.add(name)) return
        val entry = ZipArchiveEntry(name)
        zos.putArchiveEntry(entry)
        zos.closeArchiveEntry()
    }

    /** 逐级补出父目录条目，`dir/file` 的 `dir/` 不存在就自动创建（MT §4）。 */
    private fun ensureParentDirs(zos: ZipArchiveOutputStream, entryPath: String, dirs: MutableSet<String>) {
        for (parent in ZipEntryPolicy.parentChain(entryPath)) {
            writeDirEntry(zos, parent, dirs)
        }
    }

    /** 收集待写入条目：目录递归展开，空目录也保留目录条目。 */
    private fun collectIncoming(
        sources: List<File>, basePath: String, out: MutableList<IncomingEntry>
    ) {
        for (source in sources) {
            val path = if (basePath.isEmpty()) source.name else "$basePath/${source.name}"
            val clean = ZipEntryPolicy.normalizeEntryPath(path)
            if (clean.isEmpty()) continue
            if (source.isDirectory) {
                out.add(IncomingEntry("$clean/", source, true))
                source.listFiles()?.sortedBy { it.name }?.forEach { child ->
                    collectIncoming(listOf(child), clean, out)
                }
            } else {
                out.add(IncomingEntry(clean, source, false))
            }
        }
    }

    private data class IncomingEntry(val path: String, val file: File, val isDirectory: Boolean)

    /**
     * 向已有 ZIP 添加 / 替换文件（MT §4「往 ZIP 里添加/替换」+ 更新方式三选一）。
     *
     * 规则：
     * - [ZipUpdateMode.REPLACE_ALL]：同路径一律覆盖；
     * - [ZipUpdateMode.UPDATE_NEWER]：源文件修改时间更晚才覆盖，旧的保留旧内容；
     * - [ZipUpdateMode.SKIP_ALL]：同路径一律跳过（新路径仍会追加）。
     *
     * 实现：未变化条目走 [copyZipEntryRaw]（原始压缩流直接搬，不解压不重压），只在末尾重命名临时文件。
     * 若没有任何条目需要写入，直接返回且**不重写 ZIP**（文件字节不变）。
     */
    fun addEntriesToZip(
        archive: File, sources: List<File>, level: ZipCompressLevel,
        updateMode: ZipUpdateMode, onProgress: ((Long, Long) -> Unit)? = null
    ): Result<ZipAddStats> {
        val incoming = ArrayList<IncomingEntry>()
        try {
            collectIncoming(sources, "", incoming)
        } catch (e: Exception) {
            return Result.failure(IOException("collect sources failed: ${e.message}", e))
        }
        if (incoming.isEmpty()) return Result.success(ZipAddStats(0, 0, 0))

        val temp = File(archive.parentFile, ".${archive.name}.rebuild")
        try {
            val existing = LinkedHashMap<String, ZipArchiveEntry>()
            if (archive.exists() && archive.length() > 0L) {
                ZipFile.builder().setFile(archive).get().use { zf ->
                    val en = zf.entries
                    while (en.hasMoreElements()) {
                        val e = en.nextElement()
                        existing[e.name.replace('\\', '/')] = e
                    }
                }
            }

            // 决策：path → (条目, 是否写入)
            val plan = LinkedHashMap<String, Pair<IncomingEntry, Boolean>>()
            var skipped = 0
            for (inc in incoming) {
                val willWrite = if (inc.isDirectory) {
                    // 目录条目：已存在就不重复写（否则「全部跳过」也会改包）
                    !existing.containsKey(inc.path)
                } else {
                    updateMode.shouldWrite(inc.file.lastModified(), existing[inc.path]?.time)
                }
                plan[inc.path] = inc to willWrite
                if (!willWrite && !inc.isDirectory) skipped++
            }
            val toWrite = plan.filterValues { it.second }.keys
            if (toWrite.isEmpty()) {
                return Result.success(ZipAddStats(0, 0, skipped))
            }

            val totalSize = incoming.filter { !it.isDirectory }.sumOf { it.file.length() }
            var bytesDone = 0L
            var added = 0
            var replaced = 0
            val writtenPaths = HashSet<String>()
            val dirs = LinkedHashSet<String>()

            ZipArchiveOutputStream(BufferedOutputStream(FileOutputStream(temp))).use { zos ->
                zos.setEncoding("UTF-8")
                // 1) 原条目按原顺序搬；同路径需覆盖的，在原位置写新内容
                if (existing.isNotEmpty()) {
                    ZipFile.builder().setFile(archive).get().use { zf ->
                        val en = zf.entries
                        while (en.hasMoreElements()) {
                            val e = en.nextElement()
                            val name = e.name.replace('\\', '/')
                            if (e.isDirectory) {
                                copyZipEntryRaw(zf, e, zos, name)
                                dirs.add(name)
                                continue
                            }
                            if (name in toWrite) {
                                val inc = plan[name]!!.first
                                writeDirEntry(zos, ZipEntryPolicy.parentOf(name), dirs)
                                bytesDone = addFileToZip(
                                    inc.file, name, zos, onProgress, bytesDone, totalSize, level, dirs
                                )
                                writtenPaths.add(name)
                                replaced++
                            } else {
                                copyZipEntryRaw(zf, e, zos, name)
                            }
                        }
                    }
                }
                // 2) 新条目：目录先补，文件追加
                for (inc in incoming) {
                    val decision = plan[inc.path] ?: continue
                    if (!decision.second) continue
                    if (inc.path in writtenPaths) continue
                    if (inc.isDirectory) {
                        writeDirEntry(zos, inc.path, dirs)
                    } else {
                        val existed = existing.containsKey(inc.path)
                        bytesDone = addFileToZip(
                            inc.file, inc.path, zos, onProgress, bytesDone, totalSize, level, dirs
                        )
                        writtenPaths.add(inc.path)
                        if (existed) replaced++ else added++
                    }
                }
            }

            if (!replaceTarget(temp, archive)) {
                return Result.failure(IOException("replace archive failed"))
            }
            return Result.success(ZipAddStats(added, replaced, skipped))
        } catch (e: Exception) {
            AppLog.e(TAG, "addEntriesToZip failed", e)
            temp.delete()
            return Result.failure(IOException("add entries failed: ${e.message}", e))
        }
    }

    /**
     * ZIP 内重命名：改的是**完整内部路径名**（MT §4）。
     *
     * `a.txt` → `sub/a.txt` 等于移动，`sub/` 不存在时自动补目录条目；
     * 目录条目本身重命名时整棵子树跟着搬。
     *
     * @return 成功 / 失败（源不存在、目标已存在、路径非法）。
     */
    fun renameZipEntry(archive: File, fromPath: String, toPath: String): Result<Unit> {
        val from = ZipEntryPolicy.normalizeEntryPath(fromPath)
        val to = ZipEntryPolicy.normalizeEntryPath(toPath)
        if (from.isEmpty() || to.isEmpty()) {
            return Result.failure(IOException("empty entry path"))
        }
        if (!archive.exists() || !archive.canRead()) {
            return Result.failure(IOException("archive not readable"))
        }
        if (from == to) return Result.success(Unit)

        val temp = File(archive.parentFile, ".${archive.name}.rebuild")
        try {
            val names = ArrayList<String>()
            ZipFile.builder().setFile(archive).get().use { zf ->
                val en = zf.entries
                while (en.hasMoreElements()) {
                    val e = en.nextElement()
                    names.add(e.name.replace('\\', '/'))
                }
            }

            val mapping = LinkedHashMap<String, String>()
            for (name in names) {
                when {
                    name == from || name == "$from/" ->
                        mapping[name] = if (name.endsWith("/")) "$to/" else to
                    name.startsWith("$from/") -> mapping[name] = to + name.removePrefix(from)
                }
            }
            if (mapping.isEmpty()) {
                return Result.failure(IOException("entry not found: $from"))
            }
            val untouched = names.filterTo(HashSet()) { it !in mapping }
            for (newName in mapping.values) {
                if (newName in untouched) {
                    return Result.failure(IOException("target already exists: $newName"))
                }
            }

            val dirs = LinkedHashSet<String>()
            ZipArchiveOutputStream(BufferedOutputStream(FileOutputStream(temp))).use { zos ->
                zos.setEncoding("UTF-8")
                // 先占位父目录：目标路径的父链若不在搬移结果里就补出来
                val targetDirs = HashSet<String>()
                for (newName in mapping.values) {
                    if (newName.endsWith("/")) targetDirs.add(newName)
                    else targetDirs.addAll(ZipEntryPolicy.parentChain(newName).map { "$it/" })
                }
                val resultingDirs = names.mapNotNullTo(HashSet()) { name ->
                    mapping[name]?.takeIf { it.endsWith("/") } ?: name.takeIf { it.endsWith("/") }
                }
                for (d in targetDirs) {
                    if (d !in resultingDirs) writeDirEntry(zos, d, dirs)
                }
                ZipFile.builder().setFile(archive).get().use { zf ->
                    val en = zf.entries
                    while (en.hasMoreElements()) {
                        val e = en.nextElement()
                        val name = e.name.replace('\\', '/')
                        val newName = mapping[name] ?: name
                        if (e.isDirectory) {
                            copyZipEntryRaw(zf, e, zos, newName)
                            dirs.add(newName)
                        } else {
                            copyZipEntryRaw(zf, e, zos, newName)
                        }
                    }
                }
            }

            if (!replaceTarget(temp, archive)) {
                return Result.failure(IOException("replace archive failed"))
            }
            return Result.success(Unit)
        } catch (e: Exception) {
            AppLog.e(TAG, "renameZipEntry failed", e)
            temp.delete()
            return Result.failure(IOException("rename failed: ${e.message}", e))
        }
    }

    // ======================== ZIP 内单条目直编（MT §4 第 4 条） ========================

    /**
     * 读取 ZIP 内单个文本条目（「ZIP 内直接编辑」的读通路）。
     *
     * 只打开目标条目的流，不解压整包。失败原因分得细，UI 才能分别提示：
     * 后缀不在白名单 → [ZipTextRead.NotText]；条目 > [maxBytes] 或前 8KB 含 NUL →
     * [ZipTextRead.BinaryOrTooLarge]；加密条目 → [ZipTextRead.Encrypted]。
     */
    fun readZipEntryText(
        archive: File,
        entryPath: String,
        maxBytes: Int = ZipTextEditPolicy.MAX_EDIT_BYTES
    ): ZipTextRead {
        val target = ZipEntryPolicy.normalizeEntryPath(entryPath)
        if (target.isEmpty()) return ZipTextRead.NotText
        if (!ZipTextEditPolicy.isTextName(target)) return ZipTextRead.NotText
        if (!archive.exists() || !archive.canRead()) return ZipTextRead.Failed
        try {
            ZipFile.builder().setFile(archive).get().use { zf ->
                val entry = zf.getEntry(target) ?: return ZipTextRead.NotFound
                if (entry.isDirectory) return ZipTextRead.NotFound
                if (entry.generalPurposeBit.usesEncryption()) return ZipTextRead.Encrypted
                // 中央目录里的 size 未知（-1）时不据此拦，交给下面的读取上限兜底
                if (entry.size > maxBytes) return ZipTextRead.BinaryOrTooLarge
                val bytes = zf.getInputStream(entry).use { ins -> readAtMost(ins, maxBytes + 1) }
                if (bytes.size > maxBytes) return ZipTextRead.BinaryOrTooLarge
                if (ZipTextEditPolicy.looksBinary(bytes)) return ZipTextRead.BinaryOrTooLarge
                val size = if (entry.size >= 0) entry.size else bytes.size.toLong()
                return ZipTextRead.Ok(String(bytes, Charsets.UTF_8), size)
            }
        } catch (e: Exception) {
            AppLog.e(TAG, "readZipEntryText failed: $target", e)
            return ZipTextRead.Failed
        }
    }

    /**
     * 用新文本替换 ZIP 内单个条目（「ZIP 内直接编辑」的写回通路）。
     *
     * - 只换目标条目；其余条目逐条走 [copyZipEntryRaw] 原样搬进新包（内容字节不变），
     *   不做「解压到磁盘再重新打包」；
     * - 目标条目**沿用原条目的压缩方法**：原先是 STORED 就还是 STORED（重算 CRC +
     *   compressedSize），原先是 DEFLATED 就按 [level] 重压（默认标准级）；
     * - 先写同目录临时文件，成功后才替换原包；任何一步失败都不动原包。
     */
    fun replaceZipEntryText(
        archive: File,
        entryPath: String,
        text: String,
        level: ZipCompressLevel = ZipCompressLevel.NORMAL
    ): Result<Unit> {
        val target = ZipEntryPolicy.normalizeEntryPath(entryPath)
        if (target.isEmpty()) return Result.failure(IOException("empty entry path"))
        if (!archive.exists() || !archive.canRead()) {
            return Result.failure(IOException("archive not readable"))
        }
        val content = text.toByteArray(Charsets.UTF_8)
        val temp = File(archive.parentFile, ".${archive.name}.rebuild")
        try {
            var replaced = false
            ZipArchiveOutputStream(BufferedOutputStream(FileOutputStream(temp))).use { zos ->
                zos.setEncoding("UTF-8")
                ZipFile.builder().setFile(archive).get().use { zf ->
                    val en = zf.entries
                    while (en.hasMoreElements()) {
                        val e = en.nextElement()
                        val name = e.name.replace('\\', '/')
                        if (name != target) {
                            // 其他条目：原始压缩字节整块搬运（不解压不重压）。
                            // 老路径 [copyZipEntryRaw] 会「解压→按当前级别重压」，内容一致但
                            // 压缩字节会变（实测 photo.png 65→59 字节），不符合「其他条目字节不变」。
                            if (!copyZipEntryVerbatim(zf, e, zos, name)) {
                                copyZipEntryRaw(zf, e, zos, name)
                            }
                        } else {
                            writeReplacedEntry(zos, e, name, content, level)
                            replaced = true
                        }
                    }
                }
            }
            if (!replaced) {
                temp.delete()
                return Result.failure(IOException("entry not found: $target"))
            }
            if (!replaceTarget(temp, archive)) {
                return Result.failure(IOException("replace archive failed"))
            }
            return Result.success(Unit)
        } catch (e: Exception) {
            AppLog.e(TAG, "replaceZipEntryText failed: $target", e)
            temp.delete()
            return Result.failure(IOException("replace entry failed: ${e.message}", e))
        }
    }

    /** 写回时按原条目的压缩方法重写目标条目（属性/时间沿用原条目）。 */
    private fun writeReplacedEntry(
        zos: ZipArchiveOutputStream,
        original: ZipArchiveEntry,
        name: String,
        content: ByteArray,
        level: ZipCompressLevel
    ) {
        val entry = ZipArchiveEntry(name)
        entry.time = original.time
        entry.size = content.size.toLong()
        entry.setInternalAttributes(original.internalAttributes)
        entry.setExternalAttributes(original.externalAttributes)
        if (original.method == ZipArchiveEntry.STORED) {
            // 原本就没压缩：写回也不压，STORED 必须在写头之前给足 size + crc
            entry.method = ZipArchiveEntry.STORED
            entry.compressedSize = content.size.toLong()
            val crc = java.util.zip.CRC32()
            crc.update(content)
            entry.crc = crc.value
        } else {
            entry.method = ZipArchiveEntry.DEFLATED
            zos.setLevel(ZipEntryPolicy.deflateLevelFor(level, name).coerceIn(0, 9))
        }
        zos.putArchiveEntry(entry)
        if (content.isNotEmpty()) zos.write(content)
        zos.closeArchiveEntry()
    }

    /**
     * 原样搬运条目：压缩字节、crc、compressedSize 全部照抄，不解压不重压。
     *
     * ZIP 内直编写回时用来保证「其他条目字节不变」（MT §4 第 4 条）。
     *
     * @return false 表示该条目缺少必要元数据（size / compressedSize / crc 未知），
     *   调用方应退回 [copyZipEntryRaw]；返回 false 时**没有**写过任何字节。
     */
    private fun copyZipEntryVerbatim(
        zf: ZipFile, entry: ZipArchiveEntry, zos: ZipArchiveOutputStream,
        newName: String = entry.name
    ): Boolean {
        if (entry.isDirectory) {
            copyZipEntryRaw(zf, entry, zos, newName)
            return true
        }
        if (entry.size < 0 || entry.compressedSize < 0 || entry.crc < 0) return false
        val newEntry = ZipArchiveEntry(newName)
        newEntry.time = entry.time
        newEntry.method = entry.method
        newEntry.size = entry.size
        newEntry.compressedSize = entry.compressedSize
        newEntry.crc = entry.crc
        newEntry.setInternalAttributes(entry.internalAttributes)
        newEntry.setExternalAttributes(entry.externalAttributes)
        for (extra in entry.extraFields) {
            newEntry.addExtraField(extra)
        }
        zf.getRawInputStream(entry).use { raw ->
            zos.addRawArchiveEntry(newEntry, raw)
        }
        return true
    }

    /** 最多读 [cap] 字节（多读 1 字节即可判定「超限」，不必读完整个条目）。 */
    private fun readAtMost(ins: InputStream, cap: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream(minOf(cap, BUF).coerceAtLeast(64))
        val buf = ByteArray(BUF)
        var total = 0
        while (total < cap) {
            val want = minOf(buf.size, cap - total)
            val n = ins.read(buf, 0, want)
            if (n <= 0) break
            out.write(buf, 0, n)
            total += n
        }
        return out.toByteArray()
    }

    /** 用临时文件替换目标（同目录 rename，失败退回流复制）。 */
    private fun replaceTarget(temp: File, target: File): Boolean {
        if (target.exists() && !target.delete()) {
            temp.delete()
            return false
        }
        if (temp.renameTo(target)) return true
        return try {
            FileOutputStream(target).use { out ->
                temp.inputStream().use { it.copyTo(out) }
            }
            temp.delete()
            true
        } catch (e: Exception) {
            AppLog.e(TAG, "replaceTarget failed", e)
            temp.delete()
            false
        }
    }

    /**
     * 删除 ZIP 内指定条目并重建。
     * 使用 commons-compress 的 ZipFile 读取原始压缩流 → 直接写入新 ZIP，
     * 不做解压再重压缩，仅复制原始字节。
     */
    private fun removeZipSelected(archive: File, selectors: Set<String>): Boolean {
        if (!archive.exists() || !archive.canRead()) return false
        val temp = File(archive.parentFile, ".${archive.name}.rebuild")
        try {
            var kept = 0
            ZipArchiveOutputStream(BufferedOutputStream(FileOutputStream(temp))).use { zos ->
                ZipFile.builder().setFile(archive).get().use { zf ->
                    val entries = zf.entries
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        val name = entry.name.replace('\\', '/')
                        if (entryMatches(name, selectors)) continue
                        copyZipEntryRaw(zf, entry, zos)
                        kept++
                    }
                }
            }
            if (kept == 0) {
                ZipArchiveOutputStream(BufferedOutputStream(FileOutputStream(temp))).use { }
            }
            if (!archive.delete()) {
                temp.delete()
                return false
            }
            if (!temp.renameTo(archive)) {
                FileOutputStream(archive).use { out ->
                    temp.inputStream().use { input -> input.copyTo(out) }
                }
                temp.delete()
            }
            return true
        } catch (e: Exception) {
            AppLog.e(TAG, "removeZipSelected failed", e)
            temp.delete()
            return false
        }
    }

    /**
     * 直接复制 ZIP 条目的原始压缩字节流，不解压不重压缩。
     * 这是 commons-compress 相比旧 java.util.zip 的关键性能提升。
     */
    private fun copyZipEntryRaw(
        zf: ZipFile, entry: ZipArchiveEntry, zos: ZipArchiveOutputStream,
        newName: String = entry.name
    ) {
        val newEntry = ZipArchiveEntry(newName)
        newEntry.time = entry.time
        newEntry.method = entry.method
        if (entry.size >= 0) {
            newEntry.size = entry.size
            newEntry.setInternalAttributes(entry.internalAttributes)
            newEntry.setExternalAttributes(entry.externalAttributes)
        }
        // STORED 条目在写头之前必须有 crc，否则 commons-compress 直接抛异常
        if (entry.method == ZipArchiveEntry.STORED && entry.crc >= 0) {
            newEntry.crc = entry.crc
            newEntry.compressedSize = entry.size
        }
        // 复制 extra fields
        for (extra in entry.extraFields) {
            newEntry.addExtraField(extra)
        }
        zos.putArchiveEntry(newEntry)
        if (!entry.isDirectory) {
            zf.getInputStream(entry).use { ins ->
                val buf = ByteArray(BUF)
                var n: Int
                while (ins.read(buf).also { n = it } != -1) {
                    zos.write(buf, 0, n)
                }
            }
        }
        zos.closeArchiveEntry()
    }

    // ======================== TAR ========================

    /** 打开 TAR 输入流，自动根据格式添加解压缩包装。 */
    private fun openTarInput(archive: File, format: ArchiveFormat): TarArchiveInputStream {
        val raw = BufferedInputStream(FileInputStream(archive), BUF)
        val decompressed: InputStream = when (format) {
            ArchiveFormat.TAR_GZ -> GzipCompressorInputStream(raw)
            ArchiveFormat.TAR_BZ2 -> BZip2CompressorInputStream(raw)
            ArchiveFormat.TAR_XZ -> XZCompressorInputStream(raw)
            ArchiveFormat.TAR_ZST -> ZstdCompressorInputStream(raw)
            else -> raw
        }
        return TarArchiveInputStream(decompressed)
    }

    /** 打开 TAR 输出流，自动根据格式添加压缩包装。 */
    private fun openTarOutput(
        target: File, format: ArchiveFormat
    ): Pair<TarArchiveOutputStream, OutputStream> {
        val raw = BufferedOutputStream(FileOutputStream(target), BUF)
        val compressed: OutputStream = when (format) {
            ArchiveFormat.TAR_GZ -> GzipCompressorOutputStream(raw)
            ArchiveFormat.TAR_BZ2 -> BZip2CompressorOutputStream(raw)
            ArchiveFormat.TAR_XZ -> XZCompressorOutputStream(raw)
            ArchiveFormat.TAR_ZST -> ZstdCompressorOutputStream(raw)
            else -> raw
        }
        val tar = TarArchiveOutputStream(compressed)
        tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX)
        tar.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX)
        return tar to compressed
    }

    private fun listTarChildren(
        archive: File, prefix: String, format: ArchiveFormat
    ): List<ArchiveEntryMeta> {
        if (!archive.exists() || !archive.canRead()) return emptyList()
        val norm = normalizePrefix(prefix)
        val children = linkedMapOf<String, ArchiveEntryMeta>()
        try {
            openTarInput(archive, format).use { tarIn ->
                var entry: TarArchiveEntry?
                while (tarIn.nextTarEntry.also { entry = it } != null) {
                    val e = entry ?: continue
                    val name = e.name.replace('\\', '/')
                    if (norm.isNotEmpty() && !name.startsWith(norm)) continue
                    val relative = if (norm.isEmpty()) name else name.removePrefix(norm)
                    if (relative.isEmpty()) continue
                    val slash = relative.indexOf('/')
                    if (slash < 0) {
                        if (!children.containsKey(relative)) {
                            children[relative] = ArchiveEntryMeta(
                                displayName = relative,
                                zipPath = norm + relative,
                                isDirectory = e.isDirectory,
                                sizeBytes = e.size.coerceAtLeast(0L),
                                modifiedMs = e.lastModifiedDate.time.coerceAtLeast(0L)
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
                                modifiedMs = e.lastModifiedDate.time.coerceAtLeast(0L)
                            )
                        }
                    }
                }
            }
        } catch (e: Exception) {
            AppLog.e(TAG, "listTarChildren failed", e)
            return emptyList()
        }
        return children.values.sortedWith(
            compareBy<ArchiveEntryMeta> { !it.isDirectory }.thenBy { it.displayName.lowercase() }
        )
    }

    private fun extractTarAll(
        archive: File, targetDir: File, format: ArchiveFormat,
        onProgress: ((Long, Long) -> Unit)?
    ): Boolean {
        if (!ensureDirWritable(targetDir)) {
            throw InsufficientWritePermissionException(targetDir.absolutePath)
        }
        var extracted = 0
        var bytesDone = 0L
        try {
            openTarInput(archive, format).use { tarIn ->
                var entry: TarArchiveEntry?
                while (tarIn.nextTarEntry.also { entry = it } != null) {
                    val e = entry ?: continue
                    val out = File(targetDir, e.name.replace('\\', '/'))
                    if (!isSafePath(targetDir, out)) {
                        AppLog.e(TAG, "Tar Slip: ${e.name}")
                        return false
                    }
                    if (e.isDirectory) {
                        out.mkdirs()
                    } else {
                        out.parentFile?.mkdirs()
                        BufferedOutputStream(FileOutputStream(out)).use { bos ->
                            copyWithProgress(tarIn, bos, onProgress, bytesDone, -1L)
                        }
                        extracted++
                        bytesDone += e.size.coerceAtLeast(0L)
                    }
                }
            }
        } catch (e: InsufficientWritePermissionException) {
            throw e
        } catch (e: Exception) {
            if (isPermissionError(e)) {
                throw InsufficientWritePermissionException(targetDir.absolutePath, e)
            }
            AppLog.e(TAG, "extractTarAll failed", e)
            return false
        }
        return extracted > 0
    }

    private fun extractTarSelected(
        archive: File, targetDir: File, selectors: Set<String>,
        format: ArchiveFormat, onProgress: ((Long, Long) -> Unit)?
    ): Boolean {
        if (!ensureDirWritable(targetDir)) {
            throw InsufficientWritePermissionException(targetDir.absolutePath)
        }
        var extracted = 0
        var bytesDone = 0L
        try {
            openTarInput(archive, format).use { tarIn ->
                var entry: TarArchiveEntry?
                while (tarIn.nextTarEntry.also { entry = it } != null) {
                    val e = entry ?: continue
                    val name = e.name.replace('\\', '/')
                    if (!entryMatches(name, selectors)) continue
                    val out = File(targetDir, name)
                    if (!isSafePath(targetDir, out)) {
                        AppLog.e(TAG, "Tar Slip: ${e.name}")
                        return false
                    }
                    if (e.isDirectory) {
                        out.mkdirs()
                    } else {
                        out.parentFile?.mkdirs()
                        BufferedOutputStream(FileOutputStream(out)).use { bos ->
                            copyWithProgress(tarIn, bos, onProgress, bytesDone, -1L)
                        }
                        extracted++
                        bytesDone += e.size.coerceAtLeast(0L)
                    }
                }
            }
        } catch (e: InsufficientWritePermissionException) {
            throw e
        } catch (e: Exception) {
            if (isPermissionError(e)) {
                throw InsufficientWritePermissionException(targetDir.absolutePath, e)
            }
            AppLog.e(TAG, "extractTarSelected failed", e)
            return false
        }
        return extracted > 0 || selectors.any { it.endsWith("/") }
    }

    private fun createTar(
        target: File, sources: List<File>, format: ArchiveFormat,
        onProgress: ((Long, Long) -> Unit)?
    ): Boolean {
        try {
            val totalSize = sources.sumOf { calcTotalSize(it) }
            var bytesDone = 0L
            val (tarOut, _) = openTarOutput(target, format)
            tarOut.use {
                for (source in sources) {
                    bytesDone = addDirEntryTar(source, source.name, it, onProgress, bytesDone, totalSize)
                }
            }
            return true
        } catch (e: Exception) {
            AppLog.e(TAG, "createTar failed", e)
            return false
        }
    }

    private fun addDirEntryTar(
        file: File, basePath: String, tar: TarArchiveOutputStream,
        onProgress: ((Long, Long) -> Unit)?, bytesDone: Long, totalSize: Long
    ): Long {
        if (file.isDirectory) {
            val entry = TarArchiveEntry("$basePath/")
            tar.putArchiveEntry(entry)
            tar.closeArchiveEntry()
            var bd = bytesDone
            val children = file.listFiles() ?: return bd
            for (child in children) {
                bd = addDirEntryTar(child, "$basePath/${child.name}", tar, onProgress, bd, totalSize)
            }
            return bd
        } else {
            val entry = TarArchiveEntry(file, basePath)
            tar.putArchiveEntry(entry)
            BufferedInputStream(FileInputStream(file)).use { bis ->
                copyWithProgress(bis, tar, onProgress, bytesDone, totalSize)
            }
            tar.closeArchiveEntry()
            return bytesDone + file.length()
        }
    }

    // ======================== 7z ========================

    private fun list7zChildren(archive: File, prefix: String): List<ArchiveEntryMeta> {
        if (!archive.exists() || !archive.canRead()) return emptyList()
        val norm = normalizePrefix(prefix)
        val children = linkedMapOf<String, ArchiveEntryMeta>()
        try {
            SevenZFile.builder().setFile(archive).get().use { sz ->
                var entry: org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry?
                while (sz.nextEntry.also { entry = it } != null) {
                    val e = entry ?: continue
                    val name = e.name.replace('\\', '/')
                    if (norm.isNotEmpty() && !name.startsWith(norm)) continue
                    val relative = if (norm.isEmpty()) name else name.removePrefix(norm)
                    if (relative.isEmpty()) continue
                    val slash = relative.indexOf('/')
                    if (slash < 0) {
                        if (!children.containsKey(relative)) {
                            children[relative] = ArchiveEntryMeta(
                                displayName = relative,
                                zipPath = norm + relative,
                                isDirectory = e.isDirectory,
                                sizeBytes = e.size.coerceAtLeast(0L),
                                modifiedMs = e.lastModifiedDate.time.coerceAtLeast(0L)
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
                                modifiedMs = e.lastModifiedDate.time.coerceAtLeast(0L)
                            )
                        }
                    }
                }
            }
        } catch (e: Exception) {
            AppLog.e(TAG, "list7zChildren failed", e)
            return emptyList()
        }
        return children.values.sortedWith(
            compareBy<ArchiveEntryMeta> { !it.isDirectory }.thenBy { it.displayName.lowercase() }
        )
    }

    private fun extract7zAll(
        archive: File, targetDir: File, onProgress: ((Long, Long) -> Unit)?
    ): Boolean {
        if (!ensureDirWritable(targetDir)) {
            throw InsufficientWritePermissionException(targetDir.absolutePath)
        }
        var extracted = 0
        var bytesDone = 0L
        try {
            SevenZFile.builder().setFile(archive).get().use { sz ->
                val totalSize = sz.entries.asSequence()
                    .filter { !it.isDirectory }.map { it.size.coerceAtLeast(0L) }.sum()
                var entry: org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry?
                while (sz.nextEntry.also { entry = it } != null) {
                    val e = entry ?: continue
                    val out = File(targetDir, e.name.replace('\\', '/'))
                    if (!isSafePath(targetDir, out)) {
                        AppLog.e(TAG, "7z Slip: ${e.name}")
                        return false
                    }
                    if (e.isDirectory) {
                        out.mkdirs()
                    } else {
                        out.parentFile?.mkdirs()
                        val content = ByteArray(e.size.toInt())
                        sz.read(content)
                        BufferedOutputStream(FileOutputStream(out)).use { bos ->
                            bos.write(content)
                        }
                        extracted++
                        bytesDone += e.size.coerceAtLeast(0L)
                        onProgress?.invoke(bytesDone, totalSize)
                    }
                }
            }
        } catch (e: InsufficientWritePermissionException) {
            throw e
        } catch (e: Exception) {
            if (isPermissionError(e)) {
                throw InsufficientWritePermissionException(targetDir.absolutePath, e)
            }
            AppLog.e(TAG, "extract7zAll failed", e)
            return false
        }
        return extracted > 0
    }

    private fun extract7zSelected(
        archive: File, targetDir: File, selectors: Set<String>,
        onProgress: ((Long, Long) -> Unit)?
    ): Boolean {
        if (!ensureDirWritable(targetDir)) {
            throw InsufficientWritePermissionException(targetDir.absolutePath)
        }
        var extracted = 0
        var bytesDone = 0L
        try {
            SevenZFile.builder().setFile(archive).get().use { sz ->
                var entry: org.apache.commons.compress.archivers.sevenz.SevenZArchiveEntry?
                while (sz.nextEntry.also { entry = it } != null) {
                    val e = entry ?: continue
                    val name = e.name.replace('\\', '/')
                    if (!entryMatches(name, selectors)) continue
                    val out = File(targetDir, name)
                    if (!isSafePath(targetDir, out)) {
                        AppLog.e(TAG, "7z Slip: ${e.name}")
                        return false
                    }
                    if (e.isDirectory) {
                        out.mkdirs()
                    } else {
                        out.parentFile?.mkdirs()
                        val content = ByteArray(e.size.toInt())
                        sz.read(content)
                        BufferedOutputStream(FileOutputStream(out)).use { bos ->
                            bos.write(content)
                        }
                        extracted++
                        bytesDone += e.size.coerceAtLeast(0L)
                        onProgress?.invoke(bytesDone, -1L)
                    }
                }
            }
        } catch (e: InsufficientWritePermissionException) {
            throw e
        } catch (e: Exception) {
            if (isPermissionError(e)) {
                throw InsufficientWritePermissionException(targetDir.absolutePath, e)
            }
            AppLog.e(TAG, "extract7zSelected failed", e)
            return false
        }
        return extracted > 0 || selectors.any { it.endsWith("/") }
    }

    // ======================== 工具方法 ========================

    /**
     * 探测 [dir] 是否存在且可写。
     *
     * 不使用 `File.canWrite()`——Android 11+ 对 `/storage/emulated/0/Android/data/<其他包>/`
     * 的 Scoped Storage 拦截发生在 Framework 层，`canWrite()` 底层 `access(W_OK)` 只检查 DAC 权限位，
     * 会误判为"可写"。改为真实 [FileOutputStream] 探测写入，完整触发 Framework 校验。
     *
     * 探测结果缓存 3 秒（[ConcurrentHashMap]），避免短时间多次解压同一目录重复 IO。
     * 缓存仅内存级，进程退出自动清空；不做持久化（权限状态可动态变化）。
     *
     * @return true 目录可写；false 目录受保护或无法创建，需要 root 兜底
     */
    private fun ensureDirWritable(dir: File): Boolean {
        // 1. 先保证目录存在
        if (!dir.exists()) {
            if (!dir.mkdirs() && !dir.exists()) {
                return false
            }
        }

        val absPath = dir.absolutePath
        val now = System.currentTimeMillis()

        // 2. 读短时缓存，TTL 内不重复探测
        dirWritableCache[absPath]?.let { (expireTs, ok) ->
            if (now < expireTs) {
                return ok
            } else {
                dirWritableCache.remove(absPath)
            }
        }

        // 3. 探针写入——真实触发 Framework 层权限校验
        val probeFile = File(dir, ".perm_probe_${System.nanoTime()}.tmp")
        var probeSuccess = false
        try {
            FileOutputStream(probeFile).use { fos ->
                fos.write(0)
                fos.flush()
            }
            probeSuccess = true
        } catch (_: Exception) {
            // 探测失败 = 目录受保护，返回 false 让上层走 root 兜底
        } finally {
            runCatching { probeFile.delete() }
        }

        // 4. 写入缓存，有效期 3 秒
        dirWritableCache[absPath] = Pair(now + PROBE_TTL_MS, probeSuccess)
        return probeSuccess
    }

    /**
     * 判断异常是否为文件系统权限错误。
     * 用于 catch 块中区分权限不足与其他 IOException（磁盘满、归档损坏等）。
     */
    private fun isPermissionError(e: Throwable): Boolean {
        val msg = e.message?.lowercase() ?: return false
        return "permission denied" in msg ||
                "eacces" in msg ||
                "read-only file system" in msg ||
                "erofs" in msg
    }

    /**
     * 带进度回调的流复制。
     * @param totalSize 总字节数，-1 表示未知（仅回调已写字节）。
     */
    private fun copyWithProgress(
        ins: InputStream, outs: OutputStream,
        onProgress: ((Long, Long) -> Unit)?,
        bytesDone: Long, totalSize: Long
    ) {
        val buf = ByteArray(BUF)
        var n: Int
        var written = bytesDone
        while (ins.read(buf).also { n = it } != -1) {
            outs.write(buf, 0, n)
            written += n
            onProgress?.invoke(written, totalSize)
        }
    }

    /** 计算文件/目录总大小（用于进度条总量估算）。 */
    private fun calcTotalSize(file: File): Long {
        if (!file.exists()) return 0
        if (file.isFile) return file.length()
        var total = 0L
        file.listFiles()?.forEach { total += calcTotalSize(it) }
        return total
    }

    /** Zip Slip 防护：确保输出路径在目标目录内（canonical 化 + 目录边界比较，见 [isPathInside]）。 */
    private fun isSafePath(targetDir: File, outFile: File): Boolean = isPathInside(targetDir, outFile)

    /** 路径归一化（选择器匹配用）。 */
    private fun normalizeSel(path: String): String {
        return path.replace('\\', '/').trimStart('/')
    }

    /** 前缀归一化（浏览用）。 */
    private fun normalizePrefix(prefix: String): String {
        if (prefix.isEmpty()) return ""
        val p = prefix.replace('\\', '/').trimStart('/')
        return if (p.endsWith("/")) p else "$p/"
    }

    /**
     * 条目名是否匹配选择器集合。
     * - 选择器以 `/` 结尾 → 目录匹配（精确匹配或前缀匹配）
     * - 选择器不以 `/` 结尾 → 精确匹配
     */
    private fun entryMatches(entryName: String, selectors: Set<String>): Boolean {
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
