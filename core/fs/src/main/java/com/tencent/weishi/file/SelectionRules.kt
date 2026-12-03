package com.tencent.weishi.file

/**
 * 多选规则内核（P3-B5）。
 *
 * 为什么单独抽出来：全选 / 反选 / 类选 / 按类型全选，本质都是同一件事——
 * 「当前条目列表 + 已选路径集合 → 新的已选路径集合」，与 Compose、ViewModel、
 * 文件 IO 全都无关。抽成纯函数后可以在 JVM 单测里直接验证，VM 只负责把结果写回状态。
 *
 * 键一律用 `File.absolutePath`，不用 [java.io.File] 对象：
 *  1) `File.equals` 比的是 path 字符串，相对路径与绝对路径混用会漏选；
 *  2) 路径是跨刷新的稳定键——列表重扫后同一文件仍是同一个选中项；
 *  3) 「是否选中」「选中几项」都能 O(1)，不必每行 new 一个 File。
 *
 * 父目录占位行（`..`）永远不参与多选：它的 file 指向当前目录的父目录本身，
 * 混进选区后批量删除会作用到整棵父目录树（P0 事故的直接根因）。
 * 这里与 [MtFilePane] 的 `selectableForSelection()` 共用同一个口径。
 */
object SelectionRules {

    /** 「返回上级」占位行的展示名。 */
    const val PARENT_ENTRY = ".."

    /** 该条目是否允许参与多选与批量操作：父目录占位行永远不允许。 */
    fun isSelectable(item: ListedItem): Boolean = item.displayName != PARENT_ENTRY

    /** 去掉父目录占位行后的可选项列表；没有占位行时原样返回（不复制）。 */
    fun selectable(items: List<ListedItem>): List<ListedItem> =
        if (items.none { !isSelectable(it) }) items else items.filter { isSelectable(it) }

    /** 反选：可选项中当前未选中的全部路径。 */
    fun invertPaths(items: List<ListedItem>, selectedPaths: Set<String>): Set<String> =
        selectable(items).asSequence()
            .map { it.file.absolutePath }
            .filter { it !in selectedPaths }
            .toSet()

    /**
     * 类选结果。
     *
     * @property extension 命中的后缀（小写、不含点）；null = 选中项里没有带后缀的文件
     * @property paths     当前目录同后缀的全部路径（未命中时为空集）
     */
    data class SameTypeResult(val extension: String?, val paths: Set<String>)

    /**
     * 类选（MT §1）：从当前选中项里挑**第一个有后缀的文件**作锚点，
     * 返回当前目录同后缀的全部路径。目录与无后缀文件不参与——文件夹没有「类型」。
     *
     * 顺序取「列表顺序」而不是 Set 的遍历顺序：Set 无序，同一操作两次结果可能不同。
     */
    fun sameTypePaths(items: List<ListedItem>, selectedPaths: Set<String>): SameTypeResult {
        val list = selectable(items)
        val anchor = list.firstOrNull { item ->
            !item.isDirectory &&
                item.file.extension.isNotEmpty() &&
                item.file.absolutePath in selectedPaths
        } ?: return SameTypeResult(null, emptySet())
        val ext = anchor.file.extension.lowercase()
        return SameTypeResult(ext, pathsOfExtension(list, ext))
    }

    /**
     * 当前目录里某个后缀的全部路径。
     *
     * @param extension 小写后缀（不含点）；null = 无后缀的文件（`README`、`Makefile` 这类）
     */
    fun pathsOfExtension(items: List<ListedItem>, extension: String?): Set<String> =
        selectable(items).asSequence()
            .filter { !it.isDirectory }
            .filter { item ->
                val ext = item.file.extension.lowercase()
                if (extension == null) ext.isEmpty() else ext == extension.lowercase()
            }
            .map { it.file.absolutePath }
            .toSet()

    /**
     * 「全选类型」菜单项：当前目录出现过的后缀与个数。
     *
     * @property extension 后缀；null = 无后缀文件
     * @property count     该类型的条目数
     */
    data class TypeOption(val extension: String?, val count: Int)

    /** 按个数降序取前 [limit] 个类型，个数相同按后缀字典序（菜单顺序稳定）。 */
    fun typeOptions(items: List<ListedItem>, limit: Int = 6): List<TypeOption> =
        selectable(items).asSequence()
            .filter { !it.isDirectory }
            .groupingBy { it.file.extension.lowercase().ifEmpty { null } }
            .eachCount()
            .entries
            .sortedWith(
                compareByDescending<Map.Entry<String?, Int>> { it.value }
                    .thenBy { it.key ?: "" }
            )
            .take(limit)
            .map { TypeOption(it.key, it.value) }
}
