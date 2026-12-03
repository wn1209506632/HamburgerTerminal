package com.tencent.weishi.file

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * P3-B5 多选规则单测（纯 JVM，不碰真实文件系统）。
 *
 * 覆盖四条在模拟器上很难稳定复现、但错了会直接误删/误选的规则：
 *  1. `..` 父目录占位行永远不参与多选（P0 事故根因）；
 *  2. 反选 = 当前列表里未选中的项，选中项不在列表里时不会「反选回来」；
 *  3. 类选锚点必须是**有后缀的文件**，同名后缀整类选中，目录不参与；
 *  4. 类型菜单按个数降序、个数相同按后缀字典序（菜单顺序稳定，不随 Map 迭代抖动）。
 */
class SelectionRulesTest {

    /** 造一条列表项；[displayName] 用来模拟 ".." 占位行。 */
    private fun item(name: String, isDirectory: Boolean = false, displayName: String? = null) =
        ListedItem(
            file = File("/sandbox/$name"),
            isDirectory = isDirectory,
            sizeBytes = 0L,
            modifiedMs = 0L,
            permissionDisplay = null,
            displayName = displayName
        )

    /** 期望值一律由同一个 File 算出来：Windows JVM 上 `/sandbox` 会解析成盘符路径。 */
    private fun pathOf(name: String): String = File("/sandbox/$name").absolutePath

    private fun parentRow() = item("..", isDirectory = true, displayName = "..")

    @Test
    fun selectable_dropsParentPlaceholder() {
        val items = listOf(parentRow(), item("a.txt"), item("b.txt"))
        val selectable = SelectionRules.selectable(items)
        assertEquals(listOf("a.txt", "b.txt"), selectable.map { it.file.name })
        assertTrue(selectable.none { it.file.name == ".." })
    }

    @Test
    fun invert_returnsItemsNotSelected_excludingParent() {
        val items = listOf(parentRow(), item("a.txt"), item("b.txt"), item("c.log"))
        val selected = setOf(pathOf("a.txt"), pathOf("c.log"))
        val inverted = SelectionRules.invertPaths(items, selected)
        assertEquals(setOf(pathOf("b.txt")), inverted)
    }

    @Test
    fun invert_withStaleSelection_doesNotResurrectMissingItems() {
        // 选中集合里残留了一个已经不在当前目录的路径：反选不能把它算进来
        val items = listOf(item("a.txt"), item("b.txt"))
        val inverted = SelectionRules.invertPaths(items, setOf(pathOf("gone.apk"), pathOf("a.txt")))
        assertEquals(setOf(pathOf("b.txt")), inverted)
    }

    @Test
    fun sameType_usesFirstSelectedFileWithExtension() {
        val items = listOf(
            item("a.txt"), item("b.txt"), item("c.log"), item("d.txt"), item("sub", isDirectory = true)
        )
        // 选中里同时有 txt 与 log；列表顺序上 a.txt 在前 → 锚点后缀 = txt
        val result = SelectionRules.sameTypePaths(
            items,
            setOf(pathOf("c.log"), pathOf("a.txt"))
        )
        assertEquals("txt", result.extension)
        assertEquals(setOf(pathOf("a.txt"), pathOf("b.txt"), pathOf("d.txt")), result.paths)
    }

    @Test
    fun sameType_ignoresDirectoriesAndSuffixlessFiles() {
        val items = listOf(item("Makefile"), item("sub", isDirectory = true), item("a.txt"))
        val result = SelectionRules.sameTypePaths(
            items,
            setOf(pathOf("Makefile"), pathOf("sub"))
        )
        assertNull(result.extension)
        assertTrue(result.paths.isEmpty())
    }

    @Test
    fun sameType_extensionMatchIsCaseInsensitive() {
        val items = listOf(item("A.TXT"), item("b.txt"), item("c.Txt"), item("d.log"))
        val result = SelectionRules.sameTypePaths(items, setOf(pathOf("A.TXT")))
        assertEquals("txt", result.extension)
        assertEquals(3, result.paths.size)
    }

    @Test
    fun pathsOfExtension_nullMeansSuffixless() {
        val items = listOf(item("README"), item("build.gradle"), item("notes.txt"), item("dir", isDirectory = true))
        assertEquals(setOf(pathOf("README")), SelectionRules.pathsOfExtension(items, null))
        assertEquals(setOf(pathOf("notes.txt")), SelectionRules.pathsOfExtension(items, "txt"))
    }

    @Test
    fun typeOptions_sortedByCountThenExtension_andDirsExcluded() {
        val items = listOf(
            item("a.txt"), item("b.txt"), item("c.txt"),
            item("d.log"), item("e.log"),
            item("f.apk"),
            item("sub", isDirectory = true)
        )
        val options = SelectionRules.typeOptions(items)
        assertEquals(listOf("txt", "log", "apk"), options.map { it.extension })
        assertEquals(listOf(3, 2, 1), options.map { it.count })
    }
}
