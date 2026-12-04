package com.tencent.weishi.file

import com.tencent.weishi.core.common.AppLog
import com.tencent.weishi.core.root.RootShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

/**
 * 受限目录归档的「读取副本」缓存。
 *
 * 背景：`/data/adb` 这类目录的 SELinux context 是 `adb_data_file`，`untrusted_app`
 * 连文件都打不开（`stat` 拿到的是假信息、读出来是 0 字节），纯 Java 解析只能得到
 * 「压缩包为空」。写入已经有「缓存中转 + su 搬回」（compressViaStage /
 * updateArchiveViaStage）；读取同样需要 su 把归档拷进 app 私有缓存后解析副本。
 *
 * 约定：
 * - 副本键 = 原路径 + mtime + size；命中直接复用（不重拷）；
 * - 副本总量超过 [MAX_TOTAL_BYTES] 淘汰最旧的，刚拷进来的那份永远保留；
 * - 写操作仍回原路径（ArchiveUtils 里的 updateArchiveViaStage），本对象只管读；
 * - 副本放在 `context.cacheDir/archive-read/`，`pm clear` 会随缓存一起清掉，
 *   另外 App 启动时调 [clearAll] 再清一次。
 *
 * 不用 `su -c 'unzip -l'` 解析文本：中文 / 特殊字符文件名在部分 toybox 上是按
 * 本地编码输出的，逐条对比会乱；拷副本后走 commons-compress 才和写路径一致。
 */
object ArchiveReadCache {

    private const val TAG = "ArchiveReadCache"

    /** 副本目录名（`context.cacheDir/archive-read/`）。 */
    const val DIR_NAME = "archive-read"

    /** 副本总量上限：超过就按最近使用时间淘汰最旧的。 */
    const val MAX_TOTAL_BYTES: Long = 50L * 1024 * 1024

    /** 超过这个体积才在 UI 上提示「正在从受限目录提取副本…」。 */
    const val LARGE_COPY_BYTES: Long = 100L * 1024 * 1024

    /** 大文件搬运超时：和写链路一致，给 5 分钟。 */
    private const val COPY_TIMEOUT_MS = 300_000L

    /** 同一时刻只允许一个副本提取，避免并发 cp 同一份归档。 */
    private val copyLock = Mutex()

    // ======================== 探测 ========================

    /** 打开归档前的探测结论。 */
    sealed class Probe {
        /** App 进程能直接读原文件 → 走原有纯 Java 路径，不复制、不额外起 su。 */
        data class Direct(val file: File) : Probe()

        /** 原路径读不动，需要 su 拷副本。[sizeBytes] 来自 root stat，-1 表示未知。 */
        data class NeedsCopy(val sizeBytes: Long, val mtimeMs: Long) : Probe()

        /** 连 root stat 都拿不到（无 root / 路径不存在），带具体原因给 UI。 */
        data class Blocked(val path: String, val reason: String) : Probe()
    }

    /** 副本就绪 / 失败。 */
    sealed class Outcome {
        /** [file] 可以直接交给 commons-compress 解析；[isCopy] 表示它是不是缓存副本。 */
        data class Ready(val file: File, val isCopy: Boolean) : Outcome()

        /** [path] 是原路径，[reason] 是具体失败原因（给 UI 拼文案）。 */
        data class Failed(val path: String, val reason: String) : Outcome()
    }

    /**
     * 判断打开 [archive] 要不要先拷副本。
     *
     * 先用普通 uid 真读一个字节探一次：能读就直接用原文件（大多数目录走这条，
     * `/sdcard/Download` 等同理，保持原来的「瞬间出列表」）。读不动（`/data/adb`、
     * 第三方 `Android/data`、被 SELinux 拦住的目录）才去 root stat + 拷副本。
     */
    suspend fun probe(archive: File): Probe = withContext(Dispatchers.IO) {
        if (canReadDirectly(archive)) return@withContext Probe.Direct(archive)

        if (!RootShell.isAvailable()) {
            return@withContext Probe.Blocked(
                archive.absolutePath,
                "没有 root 权限，无法从受限目录提取副本"
            )
        }
        val st = statWithRetry(archive.absolutePath)
            ?: return@withContext Probe.Blocked(archive.absolutePath, "无法读取归档信息（root stat 失败）")
        if (st.isDirectory) {
            return@withContext Probe.Blocked(archive.absolutePath, "目标不是文件")
        }
        Probe.NeedsCopy(st.size, st.mtimeMs)
    }

    // ======================== 提取副本 ========================

    /**
     * 确保缓存里有一份与 [archive] 当前版本（路径 + mtime + size）对应的可读副本。
     *
     * 命中直接返回；未命中则 `su` 依次 mkdir / cp / chmod 644，再校验大小与可读性。
     * 副本提取失败不会碰原文件，也不会退回 `unzip -l` 文本解析。
     */
    suspend fun materialize(archive: File): Outcome = withContext(Dispatchers.IO) {
        copyLock.withLock {
            val st = statWithRetry(archive.absolutePath)
                ?: return@withLock Outcome.Failed(
                    archive.absolutePath,
                    "无法读取归档信息（root stat 失败）"
                )
            val size = st.size
            val mtime = st.mtimeMs
            val dir = cacheDir()
            if (!dir.exists() && !dir.mkdirs() && !dir.exists()) {
                return@withLock Outcome.Failed(
                    archive.absolutePath,
                    "无法创建私有缓存目录 ${dir.absolutePath}"
                )
            }

            val key = keyOf(archive.absolutePath)
            val copy = File(dir, key + archiveExt(archive))
            val meta = File(dir, "$key.meta")

            // 命中：键一致 + 副本完整可读 → 复用（touch 一下，配合 LRU 淘汰）
            if (metaMatches(meta, archive.absolutePath, mtime, size) && copyUsable(copy, size)) {
                copy.setLastModified(System.currentTimeMillis())
                AppLog.i(TAG, "cache hit: ${archive.name} → ${copy.name} ($size bytes)")
                return@withLock Outcome.Ready(copy, true)
            }

            // 未命中：先清掉旧副本/旧 meta，别留半新半旧
            runCatching { copy.delete() }
            runCatching { meta.delete() }

            val dirQ = RootShell.shellSingleQuote(dir.absolutePath)
            val srcQ = RootShell.shellSingleQuote(archive.absolutePath)
            val dstQ = RootShell.shellSingleQuote(copy.absolutePath)

            val mk = RootShell.execSu("mkdir -p $dirQ 2>&1", 15_000L)
            if (mk.exitCode != 0) {
                return@withLock Outcome.Failed(
                    archive.absolutePath,
                    "su 无法创建缓存目录（${firstLine(mk.stdout)}）"
                )
            }

            AppLog.i(TAG, "copy from restricted dir: ${archive.absolutePath} ($size bytes)")
            val cp = RootShell.execSu("cp -f $srcQ $dstQ 2>&1", COPY_TIMEOUT_MS)
            if (cp.exitCode != 0) {
                runCatching { copy.delete() }
                return@withLock Outcome.Failed(
                    archive.absolutePath,
                    "su cp 失败（${firstLine(cp.stdout).ifBlank { "exit=${cp.exitCode}" }}）"
                )
            }
            if (!copy.exists() || copy.length() != size) {
                val got = if (copy.exists()) copy.length().toString() else "不存在"
                runCatching { copy.delete() }
                return@withLock Outcome.Failed(
                    archive.absolutePath,
                    "副本大小不符（期望 $size，实际 $got）"
                )
            }

            // 644 + 重新打标：避免副本继承受限目录的 context 让 App 依旧读不了
            RootShell.execSu("chmod 644 $dstQ 2>&1; restorecon $dstQ >/dev/null 2>&1", 15_000L)
            if (!canReadDirectly(copy)) {
                runCatching { copy.delete() }
                return@withLock Outcome.Failed(
                    archive.absolutePath,
                    "副本权限不对，App 仍无法读取（${copy.absolutePath}）"
                )
            }

            writeMeta(meta, archive.absolutePath, mtime, size)
            evictIfNeeded(dir, keep = copy)
            AppLog.i(TAG, "cache ready: ${archive.name} → ${copy.name} ($size bytes)")
            Outcome.Ready(copy, true)
        }
    }

    /**
     * 归档被改过（删条目 / 重命名 / 文本写回）后主动作废副本，
     * 不依赖 mtime 精度——同一秒内改两次也不会读到旧内容。
     */
    fun invalidate(archive: File) {
        val dir = cacheDir()
        val key = keyOf(archive.absolutePath)
        runCatching { File(dir, key + archiveExt(archive)).delete() }
        runCatching { File(dir, "$key.meta").delete() }
    }

    /** App 启动时清一次（`pm clear` 会连缓存目录一起清掉，这里再兜一次）。 */
    fun clearAll() {
        val dir = cacheDir()
        val files = dir.listFiles() ?: return
        var removed = 0
        files.forEach { f ->
            if (runCatching { f.delete() }.getOrDefault(false)) removed++
        }
        if (removed > 0) AppLog.i(TAG, "startup cleanup: removed $removed cached copies")
    }

    /** `context.cacheDir/archive-read/`。 */
    fun cacheDir(): File = File(appCacheRoot(), DIR_NAME)

    // ======================== 纯逻辑（可单测） ========================

    /** 副本键：原路径的 SHA-256 前 16 位十六进制（路径含中文也稳定）。 */
    fun keyOf(absolutePath: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(absolutePath.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(16)
        for (i in 0 until 8) {
            val b = digest[i].toInt() and 0xFF
            sb.append(HEX[b ushr 4]).append(HEX[b and 0x0F])
        }
        return sb.toString()
    }

    /**
     * 从候选副本里挑出要淘汰的（最旧优先），直到总量压到 [maxTotal] 以下。
     * 刚拷进来的 [keep] 永不淘汰；候选按 lastModified 升序。
     */
    fun pickEvictions(candidates: List<File>, keep: File, maxTotal: Long): List<File> {
        var total = candidates.sumOf { it.length() }
        if (total <= maxTotal) return emptyList()
        val out = ArrayList<File>()
        for (f in candidates.sortedBy { it.lastModified() }) {
            if (total <= maxTotal) break
            if (f.absolutePath == keep.absolutePath) continue
            total -= f.length()
            out.add(f)
        }
        return out
    }

    // ======================== 内部实现 ========================

    private val HEX = "0123456789abcdef".toCharArray()

    /** 真的能用普通 uid 打开并读到字节吗（假 stat / 0 字节流都算读不到）。 */
    private fun canReadDirectly(file: File): Boolean {
        if (!file.exists() || !file.isFile || file.length() <= 0L) return false
        return try {
            FileInputStream(file).use { it.read() != -1 }
        } catch (_: Exception) {
            false
        }
    }

    private fun copyUsable(copy: File, expectedSize: Long): Boolean {
        if (!copy.exists() || copy.length() != expectedSize) return false
        return canReadDirectly(copy)
    }

    /** 副本文件的扩展名：保留原格式（`.tar.gz` 这类复合后缀由 ArchiveFormat 给出）。 */
    private fun archiveExt(archive: File): String {
        val fmt = ArchiveFormat.detect(archive)
        return if (fmt.isKnown()) fmt.defaultExtension() else ""
    }

    private fun metaMatches(meta: File, path: String, mtimeMs: Long, size: Long): Boolean {
        if (!meta.exists()) return false
        return try {
            val lines = meta.readLines()
            lines.size >= 3 &&
                lines[0] == path &&
                lines[1].toLongOrNull() == mtimeMs &&
                lines[2].toLongOrNull() == size
        } catch (_: Exception) {
            false
        }
    }

    private fun writeMeta(meta: File, path: String, mtimeMs: Long, size: Long) {
        runCatching { meta.writeText("$path\n$mtimeMs\n$size\n") }
    }

    /** 超限淘汰：只删副本文件本身和它的 meta，刚拷进来的那份保留。 */
    private fun evictIfNeeded(dir: File, keep: File) {
        val copies = dir.listFiles { f ->
            f.isFile && !f.name.endsWith(".meta")
        }?.toList() ?: return
        val evicted = pickEvictions(copies, keep, MAX_TOTAL_BYTES)
        for (f in evicted) {
            val key = f.name.substringBefore('.')
            val len = f.length()
            if (!f.delete()) continue
            runCatching { File(dir, "$key.meta").delete() }
            AppLog.i(TAG, "evicted cached copy: ${f.name} ($len bytes)")
        }
    }

    private fun firstLine(s: String): String =
        s.trim().lines().firstOrNull()?.take(160).orEmpty()

    /**
     * root stat，带两次短重试。
     *
     * 写回刚结束的一瞬间归档正被 `mv -f` 换名，`stat` 可能落空；直接判「读不了」
     * 会让列表在写后瞬间变成「压缩包为空」。重试 2 次（间隔 150ms）足够跨过这个窗口。
     */
    private suspend fun statWithRetry(path: String): RootShell.StatResult? {
        var st = RootShell.statFile(path)
        var attempt = 0
        while (st == null && attempt < 2) {
            kotlinx.coroutines.delay(150)
            st = RootShell.statFile(path)
            attempt++
        }
        return st
    }

    /** cacheDir 由 ActivityThread 反射拿，和 ArchiveUtils 保持一致（不额外持有 Context）。 */
    private fun appCacheRoot(): File {
        val cls = Class.forName("android.app.ActivityThread")
        val method = cls.getMethod("currentApplication")
        val ctx = method.invoke(null) as android.content.Context
        return ctx.cacheDir
    }
}
