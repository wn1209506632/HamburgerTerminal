package com.tencent.weishi.file

import android.os.Environment
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import com.tencent.weishi.core.common.AppLog
import com.tencent.weishi.core.prefs.AppSettings
import com.tencent.weishi.file.search.FileSearchEngine
import com.tencent.weishi.file.search.SearchProgress
import com.tencent.weishi.file.search.SearchResult
import com.tencent.weishi.file.search.SearchSpec
import com.tencent.weishi.file.nav.FileNavigator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File

private const val TAG = "DualPaneViewModel"

/**
 * 搜索页的内存态（P3-B2b）。放 VM 而不是 Composable 局部状态：
 * 旋转屏幕 / 切后台回来时结果还在，不会因为重组把用户刚等出来的列表清空。
 */
data class SearchViewState(
    val rootPath: String = "",
    val spec: SearchSpec? = null,
    val results: List<SearchResult> = emptyList(),
    val scanned: Int = 0,
    val running: Boolean = false
)

/**
 * 双栏路径、浏览器式前进/后退栈、选中项与跨栏传输。
 */
class DualPaneViewModel : ViewModel() {

    var activePane by mutableIntStateOf(0)
        private set
    
    // 标记是否有外部Intent，用于禁用主页设置
    var hasExternalIntent by mutableStateOf(false)
        private set
    
    // 刷新触发器 - 用于强制刷新文件列表
    var refreshTrigger by mutableIntStateOf(0)
        private set

    /**
     * 内联过滤条（P3-B2a）：纯内存态，**不写 SharedPreferences**。
     *
     * 为什么放 VM：过滤串要在栏切换、配置变更（旋转）后仍然有效，
     * 但又绝对不能落盘——冷启动必须是「未过滤」的完整列表（MT 的行为）。
     * 持久化统一不走这里，见 B1 的 nameFilter 去持久化。
     */
    private val _filterQuery = MutableStateFlow("")

    /** 当前过滤串；空串 = 不过滤 */
    val filterQuery: StateFlow<String> = _filterQuery.asStateFlow()

    /** 过滤条是否展开（同样只在内存里） */
    var filterOpen by mutableStateOf(false)
        private set

    /** 输入变化：只改内存值，调用方负责按 [FileQuery] 重新裁剪列表 */
    fun setFilterQuery(q: String) {
        _filterQuery.value = q
    }

    /** 菜单入口：唤出过滤条（不清空已有输入） */
    fun openFilter() {
        filterOpen = true
    }

    /** 关闭过滤条：清空查询，列表立即恢复全量 */
    fun dismissFilter() {
        _filterQuery.value = ""
        filterOpen = false
    }

    /** 外部调用：强制刷新当前文件列表（不改变目录） */
    fun requestRefresh() {
        refreshTrigger++
    }

    // ── P3-B2b 搜索（对话框 → 结果页）────────────────────────────────────────

    /** 当前 / 上次搜索的状态；null = 从未搜索过（菜单里「上次搜索结果」置灰） */
    var searchView by mutableStateOf<SearchViewState?>(null)
        private set

    /** 搜索协程只在 VM 自己的作用域里跑：离开文件页不打断，onCleared 才取消 */
    private val searchScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var searchJob: Job? = null

    /**
     * 增量结果缓冲。
     * 每条 Found 都往 UI 状态里塞会触发上万次重组；这里先攒在 ArrayList，
     * 每 [SEARCH_PUBLISH_EVERY] 条才 publish 一次副本（取消/结束时再补一次终态）。
     */
    private val searchAccumulator = ArrayList<SearchResult>()

    /**
     * 发起搜索（会先取消上一次）。
     *
     * 真正的遍历在 [FileSearchEngine] 里 `flowOn(Dispatchers.IO)`，这里只收集事件：
     * 主线程永远只做「把结果拼进状态」，不做目录 IO —— 拖动界面不会卡。
     */
    fun startSearch(root: String, spec: SearchSpec) {
        searchJob?.cancel()
        searchAccumulator.clear()
        searchView = SearchViewState(rootPath = root, spec = spec, running = true)
        searchJob = searchScope.launch {
            try {
                FileSearchEngine.search(root, spec).collect { progress ->
                    val current = searchView ?: return@collect
                    when (progress) {
                        is SearchProgress.Found -> {
                            searchAccumulator.add(progress.result)
                            if (searchAccumulator.size % SEARCH_PUBLISH_EVERY == 0) {
                                searchView = current.copy(results = ArrayList(searchAccumulator))
                            }
                        }
                        is SearchProgress.Scanned -> {
                            searchView = current.copy(
                                results = ArrayList(searchAccumulator),
                                scanned = progress.scanned
                            )
                        }
                        is SearchProgress.Finished -> {
                            searchView = current.copy(
                                results = ArrayList(searchAccumulator),
                                scanned = maxOf(current.scanned, searchAccumulator.size),
                                running = false
                            )
                        }
                    }
                }
            } catch (e: CancellationException) {
                searchView = searchView?.copy(results = ArrayList(searchAccumulator), running = false)
                throw e
            }
        }
    }

    /** 用户按「取消」：立刻停住遍历，保留已命中的结果 */
    fun cancelSearch() {
        val view = searchView ?: return
        searchJob?.cancel()
        searchJob = null
        searchView = view.copy(results = ArrayList(searchAccumulator), running = false)
    }

    /** 结果页点击：跳到文件所在目录并选中它（文件夹则直接进入） */
    fun revealSearchResult(pane: Int, path: String) {
        val file = File(path)
        val targetDir = if (file.isDirectory) file else (file.parentFile ?: return)
        // 先导航（含刷新），再补选中：导航会清空选中，顺序反了会把刚设的选中抹掉
        if (!navigateTo(pane, targetDir)) return
        if (!file.isDirectory) {
            when (pane) {
                0 -> leftSelection = setOf(file)
                1 -> rightSelection = setOf(file)
            }
        }
    }

    override fun onCleared() {
        searchJob?.cancel()
        searchScope.cancel()
        super.onCleared()
    }

    var leftDir by mutableStateOf(defaultRoot())
        private set

    var rightDir by mutableStateOf(defaultRoot())
        private set

    /**
     * 路径导航管线（P3-B3）：两栏当前目录与前后历史全归它管，
     * 这里是唯一的写入口——本类不再给任何调用方开「直接改目录」的口子。
     *
     * 回调里只做三件事：落 Compose 状态、清选中、`refreshTrigger++`。
     * 「路径变了」与「列表要刷新」是同一个动作，结构上不可能再漏一处。
     */
    private val navigator = FileNavigator(
        canOpen = { path -> FileLister.canOpenDir(File(path)) },
        onPathChanged = { pane, path -> applyPath(pane, File(path)) }
    )

    init {
        navigator.seed(0, leftDir.absolutePath)
        navigator.seed(1, rightDir.absolutePath)
    }

    /**
     * 导航收口后的唯一落点。
     *
     * 故意**不清** `FileLister` 的目录缓存：`listSortedFlow` 会先按目录 mtime 校验缓存，
     * 没变就秒复用（后退 / 前进回大目录时不白屏重扫），变了才重扫。
     * 在这里一刀切清缓存，等于把「后退」变成每次重新扫描。
     */
    private fun applyPath(pane: Int, dir: File) {
        if (pane == 0) leftDir = dir else rightDir = dir
        if (pane == 0) leftSelection = emptySet() else rightSelection = emptySet()
        selectionAnchorPane = null
        selectionAnchorIndex = null
        refreshTrigger++
    }

    private var appliedSavedHomeOnLaunch = false

    var leftSelection by mutableStateOf<Set<File>>(emptySet())
        private set

    var rightSelection by mutableStateOf<Set<File>>(emptySet())
        private set

    /** 点选范围锚点：记录当前选中的起始栏和行索引 */
    private var selectionAnchorPane: Int? = null
    private var selectionAnchorIndex: Int? = null

    fun selectPane(index: Int) {
        activePane = index.coerceIn(0, 1)
    }

    /**
     * 统一跳转入口（P3-B3）：换目录 + 记历史 + 触发刷新，一次完成。
     * 所有跳转点（行点击 / 侧拉栏 / 书签 / 搜索 / 路径栏 / 工具栏）都走这里。
     */
    fun navigateTo(pane: Int, dir: File): Boolean = navigator.navigateTo(pane, dir.absolutePath)

    /**
     * 强制跳转到目录。
     *
     * [allowedRoots] 非空时作为外部 Intent 的白名单：目标必须落在其中之一，
     * 且不得落在 [ExternalPathGuard] 的禁区（/data、/system、/data/adb ...）。
     * 越界直接拒绝并返回 false，界面保持原目录——绝不把 root 目录树暴露给外部调用方。
     *
     * 传 null 表示应用内部跳转（用户自己点路径栏/书签），不受白名单限制。
     *
     * 与 [navigateTo] 的区别是**清空两栏历史**：外部 Intent 是一次重新定锚，
     * 旧历史指向的路径对新上下文没有意义，留着只会让「后退」跳到别处。
     */
    fun forceJumpTo(pane: Int, dir: File, allowedRoots: List<File>? = null): Boolean {
        if (allowedRoots != null && !ExternalPathGuard.isAllowed(dir.absolutePath, allowedRoots)) {
            AppLog.w(TAG, "forceJumpTo rejected outside allowed roots: ${dir.absolutePath}")
            return false
        }
        return navigator.resetTo(pane, dir.absolutePath)
    }

    /** 后退：回「上一个访问过的路径」，与目录层级无关（MT §3：后退 ≠ 返回上级） */
    fun goBack(pane: Int): Boolean = navigator.goBack(pane)

    /** 前进：后退的逆操作，只沿着后退留下的栈走 */
    fun goForward(pane: Int): Boolean = navigator.goForward(pane)

    /** 工具栏「后退」按钮置灰用 */
    fun canGoBack(pane: Int): Boolean = navigator.canGoBack(pane)

    /** 工具栏「前进」按钮置灰用 */
    fun canGoForward(pane: Int): Boolean = navigator.canGoForward(pane)
    
    /**
     * 标记有外部Intent，用于禁用主页设置
     */
    fun markExternalIntent() {
        hasExternalIntent = true
        appliedSavedHomeOnLaunch = true // 同时标记已应用，防止后续应用
    }

    /**
     * 返回上级：回文件系统父目录，**不读历史栈**（MT §3：后退 ≠ 返回上级）。
     * 落点不可读（权限/已删除）时原地不动并返回 false。
     */
    fun goUp(pane: Int): Boolean = navigator.goUp(pane)

    fun refreshRootsIfNeeded() {
        val root = defaultRoot()
        // 原目录已不可读（卸载/删除/掉权限）：回落到默认根，并把旧历史清掉
        if (!FileLister.canOpenDir(leftDir)) navigator.resetTo(0, root.absolutePath)
        if (!FileLister.canOpenDir(rightDir)) navigator.resetTo(1, root.absolutePath)
    }

    /**
     * 冷启动或首次进入文件页时应用「左/右栏首页」偏好（各栏独立）。
     */
    fun applySavedHomeOnLaunch(settings: AppSettings) {
        if (appliedSavedHomeOnLaunch) return
        appliedSavedHomeOnLaunch = true
        settings.homeLeftPath?.trim()?.takeIf { it.isNotEmpty() }?.let { path ->
            navigator.navigateTo(0, path)
        }
        settings.homeRightPath?.trim()?.takeIf { it.isNotEmpty() }?.let { path ->
            navigator.navigateTo(1, path)
        }
    }

    /** 将指定栏跳转到已保存的首页；未设置或不可读时返回 false。 */
    fun goHomeForPane(settings: AppSettings, pane: Int): Boolean {
        val path = (if (pane == 0) settings.homeLeftPath else settings.homeRightPath)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return false
        return navigator.navigateTo(pane, path)
    }

    fun toggleSelect(pane: Int, file: File) {
        when (pane) {
            0 -> {
                leftSelection = if (leftSelection.contains(file)) {
                    leftSelection - file
                } else {
                    leftSelection + file
                }
            }
            1 -> {
                rightSelection = if (rightSelection.contains(file)) {
                    rightSelection - file
                } else {
                    rightSelection + file
                }
            }
        }
    }

    fun clearSelection(pane: Int) {
        when (pane) {
            0 -> { leftSelection = emptySet() }
            1 -> { rightSelection = emptySet() }
        }
        selectionAnchorPane = null
        selectionAnchorIndex = null
    }

    fun selectAll(pane: Int, files: List<File>) {
        when (pane) {
            0 -> leftSelection = files.toSet()
            1 -> rightSelection = files.toSet()
        }
    }

    fun selectAllItems(pane: Int, items: List<ListedItem>) {
        selectAll(pane, items.map { it.file })
    }

    /**
     * 点选处理：
     * - 已选中 → 仅取消该项，其他不受影响
     * - 未选中且当前无选中 → 选中该项，设为锚点
     * - 未选中且已有选中 → 从锚点到该项全部选中（追加到已有选中）
     */
    fun handleItemClick(pane: Int, file: File, displayedItems: List<ListedItem>, clickedIndex: Int) {
        val currentSel = selection(pane)
        if (currentSel.contains(file)) {
            // 已选中 → 仅取消该项
            when (pane) {
                0 -> leftSelection = currentSel - file
                1 -> rightSelection = currentSel - file
            }
            // 如果取消后无选中项，清除锚点
            val remaining = if (pane == 0) leftSelection else rightSelection
            if (remaining.isEmpty()) {
                selectionAnchorPane = null
                selectionAnchorIndex = null
            }
        } else if (currentSel.isEmpty()) {
            // 无选中 → 选中该项并设为锚点
            when (pane) {
                0 -> leftSelection = currentSel + file
                1 -> rightSelection = currentSel + file
            }
            selectionAnchorPane = pane
            selectionAnchorIndex = clickedIndex
        } else if (selectionAnchorPane == pane && selectionAnchorIndex != null) {
            // 同栏已有选中 → 从锚点到当前项追加范围选中
            selectIndexRangeInclusive(pane, displayedItems, selectionAnchorIndex!!, clickedIndex)
        } else {
            // 不同栏或无锚点 → 仅选中该项
            when (pane) {
                0 -> leftSelection = currentSel + file
                1 -> rightSelection = currentSel + file
            }
            selectionAnchorPane = pane
            selectionAnchorIndex = clickedIndex
        }
    }

    /**
     * 按列表索引闭区间追加选中（添加到已有选中项中）
     */
    fun selectIndexRangeInclusive(pane: Int, displayedItems: List<ListedItem>, fromIndex: Int, toIndex: Int) {
        if (displayedItems.isEmpty()) return
        val a = fromIndex.coerceIn(displayedItems.indices)
        val b = toIndex.coerceIn(displayedItems.indices)
        val lo = minOf(a, b)
        val hi = maxOf(a, b)
        val files = displayedItems.subList(lo, hi + 1).map { it.file }.toSet()
        when (pane) {
            0 -> leftSelection = leftSelection + files
            1 -> rightSelection = rightSelection + files
        }
    }

    /**
     * 连续滑动多选：将选中范围替换为 [fromIndex, toIndex] 闭区间内的全部条目
     * 与 [selectIndexRangeInclusive] 不同，此方法会清除旧选中再设置新范围
     */
    fun selectRange(pane: Int, displayedItems: List<ListedItem>, fromIndex: Int, toIndex: Int) {
        if (displayedItems.isEmpty()) return
        val a = fromIndex.coerceIn(displayedItems.indices)
        val b = toIndex.coerceIn(displayedItems.indices)
        val lo = minOf(a, b)
        val hi = maxOf(a, b)
        val files = displayedItems.subList(lo, hi + 1).map { it.file }.toSet()
        when (pane) {
            0 -> leftSelection = files
            1 -> rightSelection = files
        }
    }

    fun swapPanes() {
        // 路径与两套历史一起换边：只换路径不换历史，会让「后退」跳到另一栏走过的地方
        navigator.swapPanes()
        val es = leftSelection
        leftSelection = rightSelection
        rightSelection = es
        selectionAnchorPane = null
        selectionAnchorIndex = null
    }

    /**
     * 将当前焦点栏已选条目复制/移动到另一栏当前目录。
     */
    fun transferSelectionToOtherPane(copy: Boolean): Boolean {
        val from = activePane
        val to = if (from == 0) 1 else 0
        val files = selection(from).toList()
        if (files.isEmpty()) return false
        val dst = dirOf(to)
        var allSuccess = true
        for (f in files) {
            val success = if (copy) {
                RootAwareFileOps.copyRecursive(f, dst)
            } else {
                RootAwareFileOps.moveRecursive(f, dst)
            }
            if (!success) {
                allSuccess = false
            }
        }
        if (!copy && allSuccess) {
            clearSelection(from)
        }
        return allSuccess
    }

    /** 该栏当前目录。只读：改目录只能走 [navigateTo] / [goBack] / [goForward] / [goUp] / [forceJumpTo] */
    fun dirOf(pane: Int): File {
        return if (pane == 0) leftDir else rightDir
    }

    fun selection(pane: Int): Set<File> = if (pane == 0) leftSelection else rightSelection

    fun canGoUp(pane: Int): Boolean = navigator.canGoUp(pane)

    companion object {
        /** 每命中多少条才 publish 一次结果快照（减少重组） */
        private const val SEARCH_PUBLISH_EVERY = 24

        fun defaultRoot(): File {
            val ext = Environment.getExternalStorageDirectory()
            return when {
                ext != null && ext.exists() && ext.canRead() -> ext
                else -> File("/")
            }
        }
    }
}
