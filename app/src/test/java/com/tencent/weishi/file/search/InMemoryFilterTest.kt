package com.tencent.weishi.file.search

import com.tencent.weishi.file.ListedItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import java.io.File

/** P3-B1：内存过滤纯函数 —— 只按 FileQuery 裁剪，不排序、不读设置。 */
class InMemoryFilterTest {

    private fun item(name: String, isDir: Boolean = false, displayName: String? = null) = ListedItem(
        file = File(name),
        isDirectory = isDir,
        sizeBytes = 0L,
        modifiedMs = 0L,
        permissionDisplay = null,
        displayName = displayName
    )

    @Test
    fun filtersByMtPattern() {
        val items = listOf(
            item("1abc.txt"),
            item("1abxxxc.txt"),
            item("1abx.txt"),
            item("abc", isDir = true)
        )
        val out = com.tencent.weishi.file.search.filter(items, FileQuery.parse("ab*c"))
        assertEquals(listOf("1abc.txt", "1abxxxc.txt", "abc"), out.map { it.file.name })
    }

    @Test
    fun suffixShortcutOnlyKeepsApk() {
        val items = listOf(item("123.apk"), item("123.apka"), item("note.txt"))
        val out = com.tencent.weishi.file.search.filter(items, FileQuery.parse(".apk"))
        assertEquals(listOf("123.apk"), out.map { it.file.name })
    }

    @Test
    fun emptyQueryReturnsSameListInstance() {
        val items = listOf(item("a.txt"), item("b.bin"))
        val out = com.tencent.weishi.file.search.filter(items, FileQuery.parse(""))
        assertSame(items, out)
    }

    @Test
    fun usesDisplayNameForVirtualEntries() {
        val items = listOf(item("/tmp", isDir = true, displayName = ".."), item("a.txt"))
        val out = com.tencent.weishi.file.search.filter(items, FileQuery.parse(".."))
        assertEquals(1, out.size)
        assertEquals("..", out[0].displayName)
    }
}
