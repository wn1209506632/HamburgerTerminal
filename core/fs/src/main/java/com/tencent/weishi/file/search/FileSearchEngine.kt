package com.tencent.weishi.file.search

import com.tencent.weishi.core.common.AppLog
import com.tencent.weishi.core.root.RootShell
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * ─────────────────────────────────────────────────────────────────────────────
 * 文件搜索引擎（P3-B2b）—— 把 MT §2 的四维过滤落成一个可取消的 [Flow]。
 *
 * 三条硬约束：
 *  1. **必须跑在 IO 派发器**：[search] 用 `flowOn(dispatcher)`（默认 [Dispatchers.IO]），
 *     调用方在 Main 上 `collect` 也不会把遍历压在主线程 —— 旧实现是 14 个目录 × 10s
 *     串行的 `su find`，直接在 onCreate 主线程跑，最坏 140s。
 *  2. **逐条发射**：命中一条立刻 `emit(Found)`，不攒到最后；每 [PROGRESS_EVERY] 项补一次
 *     [SearchProgress.Scanned] 心跳。用户看到结果就能取消。
 *  3. **协作式取消**：每个条目、每个目录前都 `ensureActive()`；取消时整个遍历立刻停下，
 *     不会继续读盘、也不会残留 su 子进程（root 分支按目录分次调用，取消发生在两次之间）。
 *
 * 遍历通道：
 *  - 默认 `File.walkTopDown()`（Java），普通存储走这条，最快；
 *  - [SearchSpec.useRoot] 为 true 时走 [RootShell] 逐目录 `ls`（每目录一次 su，带批量 stat），
 *    用于应用无权直读的目录。两条通道的匹配判据完全一致（[SearchSpec.accepts]）。
 * ─────────────────────────────────────────────────────────────────────────────
 */
object FileSearchEngine {

    private const val TAG = "FileSearchEngine"

    /** 内容扫描上限：超过就只查前 8 MiB（避免动辄 GB 的镜像/视频把搜索拖死） */
    private const val MAX_CONTENT_SCAN_BYTES = 8L * 1024L * 1024L

    private const val CONTENT_CHUNK_CHARS = 64 * 1024

    /** 每检查多少项发一次进度心跳（太密会淹没 UI 重组） */
    private const val PROGRESS_EVERY = 128

    /** root 通道最大深度：软链接被 [RootShell] 当目录，需要一个兜底上限防环 */
    private const val MAX_ROOT_DEPTH = 32

    private class Counter {
        var scanned = 0
        var found = 0
    }

    private class Node(val path: String, val depth: Int)

    /**
     * 在 [root] 下按 [spec] 搜索。
     *
     * 事件序列：若干 [SearchProgress.Found] / [SearchProgress.Scanned] → 一条
     * [SearchProgress.Finished]；被取消时直接抛 `CancellationException`，不会发 Finished。
     */
    fun search(
        root: String,
        spec: SearchSpec,
        dispatcher: CoroutineDispatcher = Dispatchers.IO
    ): Flow<SearchProgress> = flow {
        val rootDir = File(root)
        val query = FileQuery.parse(spec.pattern)
        val counter = Counter()

        val readable = rootDir.isDirectory
        if (!readable) {
            AppLog.w(TAG, "search root not a directory: $root")
            emit(SearchProgress.Finished(0))
            return@flow
        }

        if (spec.useRoot && RootShell.isAvailable()) {
            walkAsRoot(rootDir, spec, query, counter, this)
        } else {
            walkAsJava(rootDir, spec, query, counter, this)
        }
        emit(SearchProgress.Finished(counter.found))
    }.flowOn(dispatcher)

    /**
     * 只取第一条命中 —— 给「按文件名定位」这类单结果场景用（外部 Intent 打开文件）。
     * 命中即取消上游，不会继续遍历整盘。
     */
    suspend fun findFirst(root: String, spec: SearchSpec): SearchResult? =
        search(root, spec)
            .filterIsInstance<SearchProgress.Found>()
            .map { it.result }
            .firstOrNull()

    // ── Java 通道 ───────────────────────────────────────────────────────────

    private suspend fun walkAsJava(
        rootDir: File,
        spec: SearchSpec,
        query: FileQuery,
        counter: Counter,
        out: FlowCollector<SearchProgress>
    ) {
        // maxDepth(1) = 根 + 直接子项；递归时不限深度
        val seq = if (spec.recursive) {
            rootDir.walkTopDown()
        } else {
            rootDir.walkTopDown().maxDepth(1)
        }

        for (f in seq) {
            currentCoroutineContext().ensureActive()
            if (f == rootDir) continue
            counter.scanned++
            if (counter.scanned % PROGRESS_EVERY == 0) {
                out.emit(SearchProgress.Scanned(counter.scanned, counter.found))
            }

            val isDir = f.isDirectory
            val size = if (isDir) 0L else runCatching { f.length() }.getOrDefault(0L)
            if (!spec.accepts(f.name, isDir, size, query)) continue

            if (!isDir) {
                val keyword = spec.contentFilter
                if (keyword != null && !fileContains(f, keyword, spec.caseSensitive)) continue
            }

            counter.found++
            out.emit(
                SearchProgress.Found(
                    SearchResult(
                        name = f.name,
                        path = f.absolutePath,
                        sizeBytes = size,
                        isDirectory = isDir,
                        modifiedMs = runCatching { f.lastModified() }.getOrDefault(0L)
                    )
                )
            )
        }
    }

    // ── root 通道 ───────────────────────────────────────────────────────────

    private suspend fun walkAsRoot(
        rootDir: File,
        spec: SearchSpec,
        query: FileQuery,
        counter: Counter,
        out: FlowCollector<SearchProgress>
    ) {
        val queue = ArrayDeque<Node>()
        val visited = HashSet<String>()
        queue.addLast(Node(rootDir.absolutePath, 0))
        visited.add(rootDir.absolutePath)

        while (queue.isNotEmpty()) {
            currentCoroutineContext().ensureActive()
            val node = queue.removeFirst()
            val entries = RootShell.listDirEntriesAsRoot(node.path)

            for (e in entries) {
                currentCoroutineContext().ensureActive()
                counter.scanned++
                if (counter.scanned % PROGRESS_EVERY == 0) {
                    out.emit(SearchProgress.Scanned(counter.scanned, counter.found))
                }

                val childPath = if (node.path == "/") "/${e.name}" else "${node.path}/${e.name}"
                if (e.isDirectory) {
                    if (spec.accepts(e.name, true, 0L, query)) {
                        counter.found++
                        out.emit(
                            SearchProgress.Found(
                                SearchResult(e.name, childPath, 0L, true, e.mtimeMs)
                            )
                        )
                    }
                    if (spec.recursive && node.depth < MAX_ROOT_DEPTH && visited.add(childPath)) {
                        queue.addLast(Node(childPath, node.depth + 1))
                    }
                } else {
                    if (!spec.accepts(e.name, false, e.sizeBytes, query)) continue
                    val keyword = spec.contentFilter
                    if (keyword != null && !rootFileContains(childPath, keyword, spec.caseSensitive)) continue
                    counter.found++
                    out.emit(
                        SearchProgress.Found(
                            SearchResult(e.name, childPath, e.sizeBytes, false, e.mtimeMs)
                        )
                    )
                }
            }
        }
    }

    /** root 通道下的内容匹配：Java 能读就先读，读不了才回到 su 里 grep。 */
    private fun rootFileContains(path: String, keyword: String, caseSensitive: Boolean): Boolean {
        val local = File(path)
        if (local.canRead() && local.isFile) return fileContains(local, keyword, caseSensitive)

        val q = RootShell.shellSingleQuote(path)
        val kw = RootShell.shellSingleQuote(keyword)
        val flags = if (caseSensitive) "-qF" else "-qiF"
        val r = RootShell.execSu("grep $flags -e $kw -- $q >/dev/null 2>&1 && echo 1", 10_000)
        return r.stdout.trim() == "1"
    }

    // ── 内容匹配 ────────────────────────────────────────────────────────────

    /**
     * 文件内容是否包含 [keyword]（按 UTF-8 解码，最多看前 8 MiB）。
     *
     * 分块读 + 保留 `keyword.length - 1` 个字符的尾巴：跨块的关键字也能命中，
     * 不会因为 64KB 分块边界漏掉。
     */
    private fun fileContains(file: File, keyword: String, caseSensitive: Boolean): Boolean {
        if (keyword.isEmpty()) return true
        if (!file.isFile) return false
        val total = runCatching { file.length() }.getOrDefault(0L)
        if (total <= 0L) return false

        val needle = if (caseSensitive) keyword else keyword.lowercase(Locale.ROOT)
        val carryLen = (needle.length - 1).coerceAtLeast(0)
        var remaining = minOf(total, MAX_CONTENT_SCAN_BYTES)
        var carry = ""

        return try {
            FileInputStream(file).use { input ->
                InputStreamReader(input, StandardCharsets.UTF_8).use { reader ->
                    val buf = CharArray(CONTENT_CHUNK_CHARS)
                    while (remaining > 0L) {
                        val want = minOf(buf.size.toLong(), remaining).toInt()
                        val read = reader.read(buf, 0, want)
                        if (read <= 0) break
                        remaining -= read

                        val chunk = String(buf, 0, read)
                        val hay = if (caseSensitive) chunk else chunk.lowercase(Locale.ROOT)
                        val window = if (carry.isEmpty()) hay else carry + hay
                        if (window.contains(needle)) return true

                        carry = if (carryLen > 0 && window.length > carryLen) {
                            window.takeLast(carryLen)
                        } else {
                            ""
                        }
                    }
                }
            }
            false
        } catch (e: Exception) {
            // 读不了就当不命中：搜索不该因为某个文件的权限问题整体失败
            AppLog.w(TAG, "content scan failed: ${file.absolutePath}", e)
            false
        }
    }
}
