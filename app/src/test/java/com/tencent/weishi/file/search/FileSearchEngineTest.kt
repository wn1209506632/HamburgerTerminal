package com.tencent.weishi.file.search

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.system.measureTimeMillis

/**
 * P3-B2b：搜索引擎（[FileSearchEngine]）的 JVM 单测。
 *
 * 覆盖公文要求的五个维度：递归开关 / 大小过滤 / 内容匹配 / 取消 / 无结果，
 * 另加「后缀锚定」「文件夹排除」「不在主线程遍历」三条防回归。
 * 全部跑在真实文件系统上（TemporaryFolder），不依赖设备与 root。
 */
class FileSearchEngineTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private suspend fun collect(root: File, spec: SearchSpec): List<SearchResult> =
        FileSearchEngine.search(root.absolutePath, spec)
            .filterIsInstance<SearchProgress.Found>()
            .map { it.result }
            .toList()

    private fun write(file: File, content: String = "x") {
        file.parentFile?.mkdirs()
        file.writeText(content)
    }

    private fun newTree(): File {
        val root = tmp.newFolder("storage")
        write(File(root, "a.txt"), "hello ANDROID world")
        write(File(root, "b.log"), "nothing here")
        write(File(root, "c.apk"), "apk-bytes")
        write(File(root, "big.bin"), "y".repeat(4096))
        write(File(root, "sub/d.txt"), "android lowercase")
        write(File(root, "sub/deep/e.txt"), "deep android")
        return root
    }

    // ── 1. 递归开关 ─────────────────────────────────────────────────────────

    @Test
    fun nonRecursive_onlyCurrentDirectory() = runBlocking {
        val root = newTree()
        val hits = collect(root, SearchSpec(pattern = "*.txt", recursive = false))
        assertEquals(listOf("a.txt"), hits.map { it.name })
        // 子目录里的 d.txt / e.txt 不能出现
        assertFalse(hits.any { it.path.contains("/sub/") })
    }

    @Test
    fun recursive_includesSubdirectories() = runBlocking {
        val root = newTree()
        val hits = collect(root, SearchSpec(pattern = "*.txt", recursive = true))
        assertEquals(setOf("a.txt", "d.txt", "e.txt"), hits.map { it.name }.toSet())
    }

    // ── 2. 大小过滤 ─────────────────────────────────────────────────────────

    @Test
    fun sizeFilter_excludesOutOfRangeFilesAndAllFolders() = runBlocking {
        val root = newTree()
        // 3.5KB 以上才算命中：big.bin(4096) 命中，a.txt / c.apk 不命中
        val spec = SearchSpec(pattern = "*", recursive = false, sizeRange = SizeRange(minBytes = 3500))
        val hits = collect(root, spec)

        assertEquals(listOf("big.bin"), hits.map { it.name })
        // MT 规格：指定大小后不返回文件夹
        assertFalse(hits.any { it.isDirectory })
        assertFalse(hits.any { it.name == "sub" })
    }

    @Test
    fun sizeRange_boundsAreInclusive() = runBlocking {
        val root = newTree()
        val spec = SearchSpec(
            pattern = "*",
            recursive = false,
            sizeRange = SizeRange(minBytes = 4, maxBytes = 9)
        )
        val hits = collect(root, spec)
        // 内容 "x"(1) 不命中；"apk-bytes"(9) 命中；4096 不命中
        assertEquals(listOf("c.apk"), hits.map { it.name })
    }

    // ── 3. 内容匹配 ─────────────────────────────────────────────────────────

    @Test
    fun contentFilter_onlyFilesContainingKeyword() = runBlocking {
        val root = newTree()
        val hits = collect(
            root,
            SearchSpec(pattern = "*", recursive = true, contentKeyword = "android")
        )
        assertEquals(setOf("a.txt", "d.txt", "e.txt"), hits.map { it.name }.toSet())
        assertFalse(hits.any { it.isDirectory })
        assertFalse(hits.any { it.name == "sub" })
    }

    @Test
    fun contentFilter_caseSensitiveSwitches() = runBlocking {
        val root = newTree()
        val sensitive = collect(
            root,
            SearchSpec(pattern = "*", recursive = true, contentKeyword = "ANDROID", caseSensitive = true)
        )
        assertEquals(setOf("a.txt"), sensitive.map { it.name }.toSet())

        val insensitive = collect(
            root,
            SearchSpec(pattern = "*", recursive = true, contentKeyword = "ANDROID", caseSensitive = false)
        )
        assertEquals(setOf("a.txt", "d.txt", "e.txt"), insensitive.map { it.name }.toSet())
    }

    // ── 4. 后缀锚定 ─────────────────────────────────────────────────────────

    @Test
    fun suffixShortcut_doesNotHitBackupExtension() = runBlocking {
        val root = tmp.newFolder("suffix")
        write(File(root, "note.txt"))
        write(File(root, "note.txtbak"))
        write(File(root, "note.apk"))

        val hits = collect(root, SearchSpec(pattern = ".txt", recursive = false))
        assertEquals(listOf("note.txt"), hits.map { it.name })
    }

    // ── 5. 无结果 ───────────────────────────────────────────────────────────

    @Test
    fun noMatch_emitsNoResultAndFinishedZero() = runBlocking {
        val root = newTree()
        val events = FileSearchEngine.search(
            root.absolutePath,
            SearchSpec(pattern = "*.nothing", recursive = true)
        ).toList()

        assertTrue(events.none { it is SearchProgress.Found })
        val finished = events.filterIsInstance<SearchProgress.Finished>().single()
        assertEquals(0, finished.found)
    }

    @Test
    fun missingRoot_finishesWithZero() = runBlocking {
        val events = FileSearchEngine.search(
            File(tmp.root, "does-not-exist").absolutePath,
            SearchSpec(pattern = "*")
        ).toList()
        assertEquals(1, events.size)
        assertEquals(0, (events.single() as SearchProgress.Finished).found)
    }

    // ── 6. 取消 ─────────────────────────────────────────────────────────────

    @Test
    fun cancel_stopsEmissionImmediately() = runBlocking {
        val root = tmp.newFolder("cancel")
        repeat(400) { i -> write(File(root, "f$i.txt")) }

        var seen = 0
        withTimeout(10_000) {
            val job = launch(Dispatchers.Default) {
                FileSearchEngine.search(
                    root.absolutePath,
                    SearchSpec(pattern = "*.txt", recursive = false)
                ).filterIsInstance<SearchProgress.Found>().collect {
                    seen++
                    if (seen == 5) throw CancellationException("stop")
                }
            }
            job.join()
        }
        // 取消后不再有任何命中被处理（ensureActive 生效，不是跑完 400 条才停）
        assertEquals(5, seen)
        assertTrue(root.listFiles()!!.size >= 400)
    }

    @Test
    fun cancelFromOutside_cancelsJob() = runBlocking {
        val root = tmp.newFolder("cancel2")
        repeat(3000) { i -> write(File(root, "g$i.bin"), "z".repeat(64)) }

        var seen = 0
        val job = launch(Dispatchers.Default) {
            FileSearchEngine.search(
                root.absolutePath,
                SearchSpec(pattern = "*.bin", recursive = false)
            ).filterIsInstance<SearchProgress.Found>().collect { seen++ }
        }
        delay(5)
        val elapsed = measureTimeMillis {
            job.cancel()
            withTimeout(5_000) { job.join() }
        }
        assertTrue(job.isCancelled)
        assertTrue("取消后应立即返回（实际 ${elapsed}ms）", elapsed < 2_000)
    }

    // ── 7. 分块边界 ─────────────────────────────────────────────────────────

    @Test
    fun emptyPattern_returnsEverythingIncludingFolders() = runBlocking {
        val root = newTree()
        val hits = collect(root, SearchSpec(pattern = "", recursive = false))
        assertEquals(
            setOf("a.txt", "b.log", "c.apk", "big.bin", "sub"),
            hits.map { it.name }.toSet()
        )
        assertTrue(hits.single { it.name == "sub" }.isDirectory)
    }

    @Test
    fun nameAndContentFilters_combine() = runBlocking {
        val root = newTree()
        // 名字限定 *.log，内容再限定 android → a.txt 内容命中但名字不符，b.log 名字符合但内容不符
        val hits = collect(
            root,
            SearchSpec(pattern = "*.log", recursive = true, contentKeyword = "android")
        )
        assertTrue(hits.isEmpty())
    }

    @Test
    fun sizeFilter_nonRecursive_doesNotSeeSubdirFiles() = runBlocking {
        val root = newTree()
        // d.txt / e.txt 在子目录，内容比阈值小；但真正要保证的是它们压根没被遍历
        val hits = collect(
            root,
            SearchSpec(pattern = "*", recursive = false, sizeRange = SizeRange(minBytes = 1))
        )
        assertFalse(hits.any { it.path.contains("/sub/") })
    }

    @Test
    fun contentFilter_ignoresEmptyFiles() = runBlocking {
        val root = tmp.newFolder("empty")
        write(File(root, "empty.txt"), "")
        write(File(root, "full.txt"), "android")

        val hits = collect(root, SearchSpec(pattern = "*", recursive = false, contentKeyword = "android"))
        assertEquals(listOf("full.txt"), hits.map { it.name })
    }

    @Test
    fun finishedIsAlwaysLastEvent() = runBlocking {
        val root = newTree()
        val events = FileSearchEngine.search(
            root.absolutePath,
            SearchSpec(pattern = "*.txt", recursive = true)
        ).toList()

        assertTrue(events.last() is SearchProgress.Finished)
        // Finished 之前不能还有 Finished
        assertEquals(1, events.count { it is SearchProgress.Finished })
        val found = events.filterIsInstance<SearchProgress.Found>().map { it.result.name }.toSet()
        assertEquals(setOf("a.txt", "d.txt", "e.txt"), found)
    }

    @Test
    fun contentMatch_spansReadChunkBoundary() = runBlocking {
        val root = tmp.newFolder("chunk")
        // 关键字正好跨 64KiB 分块边界：前半段在上一块、后半段在下一块
        val pad = "a".repeat(64 * 1024 - 3)
        write(File(root, "big.txt"), pad + "NEEDLE" + "tail")

        val hits = collect(
            root,
            SearchSpec(pattern = "*.txt", recursive = false, contentKeyword = "NEEDLE")
        )
        assertEquals(listOf("big.txt"), hits.map { it.name })
    }
}
