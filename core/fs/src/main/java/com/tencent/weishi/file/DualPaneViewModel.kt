package com.tencent.weishi.file

import android.os.Environment
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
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
private const val KEY_LEFT_DIR = "left_dir"
private const val KEY_RIGHT_DIR = "right_dir"
private const val KEY_ACTIVE_PANE = "active_pane"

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
 *
 * @param savedState 当前两栏路径 / 活动栏落盘（SavedStateHandle）。
 *   旋转时 ViewModel 本身不会重建，这个参数不参与；但进程被系统回收后恢复、
 *   或 ROM 强制重建 Activity 时，靠它把用户拉回原目录，而不是默认首页。
 */
class DualPaneViewModel(
    private val savedState: SavedStateHandle = SavedStateHandle(),
) : ViewModel() {

    var activePane by mutableIntStateOf(savedState.get<Int>(KEY_ACTIVE_PANE) ?: 0)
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
            setSelectionPaths(pane, setOf(file.absolutePath))
        }
    }

    override fun onCleared() {
        searchJob?.cancel()
        searchScope.cancel()
        super.onCleared()
    }

    var leftDir by mutableStateOf(
        savedState.get<String>(KEY_LEFT_DIR)?.let(::File) ?: defaultRoot()
    )
        private set

    var rightDir by mutableStateOf(
        savedState.get<String>(KEY_RIGHT_DIR)?.let(::File) ?: defaultRoot()
    )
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

    /** 首页设置是否已应用；恢复场景在 init 里直接置 true，避免顶掉恢复出来的目录。 */
    private var appliedSavedHomeOnLaunch = false

    init {
        navigator.seed(0, leftDir.absolutePath)
        navigator.seed(1, rightDir.absolutePath)
        // SavedStateHandle 里已有路径 = 这次是「恢复」而不是冷启动：
        // 别再让 applySavedHomeOnLaunch 把用户拉回首页设置，把恢复出来的目录顶掉。
        if (savedState.contains(KEY_LEFT_DIR) || savedState.contains(KEY_RIGHT_DIR)) {
            appliedSavedHomeOnLaunch = true
        }
    }

    /** 当前目录写进 SavedStateHandle；旋转不重建 VM，进程回收后靠它复位。 */
    private fun persistLocation() {
        savedState[KEY_LEFT_DIR] = leftDir.absolutePath
        savedState[KEY_RIGHT_DIR] = rightDir.absolutePath
        savedState[KEY_ACTIVE_PANE] = activePane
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
        setSelectionPaths(pane, emptySet())
        selectionAnchorPane = null
        selectionAnchorIndex = null
        refreshTrigger++
        persistLocation()
    }

    // ── P3-B5 多选状态 ────────────────────────────────────────────────────────
    // 唯一真相是**绝对路径集合**（不是 Set<File>）：
    //   1) File.equals 比 path 字符串，相对/绝对混用会漏选；
    //   2) 路径是跨刷新的稳定键，列表重扫后同一文件仍是同一个选中项；
    //   3) 「是否选中」O(1)，行渲染不必每行构造 File。
    // 对外的 selection(pane) 仍给 Set<File>，只为兼容既有菜单 / 批量操作调用点。
    private var leftSelectionPaths by mutableStateOf<Set<String>>(emptySet())
    private var rightSelectionPaths by mutableStateOf<Set<String>>(emptySet())

    /** 选中项数量（派生值，不单独存，避免与集合不同步） */
    fun selectionCount(pane: Int = activePane): Int = selectionPaths(pane).size

    /** 选中项的绝对路径集合 */
    fun selectionPaths(pane: Int): Set<String> =
        if (pane == 0) leftSelectionPaths else rightSelectionPaths

    /** 该文件是否被选中（按绝对路径判定） */
    fun isSelected(pane: Int, file: File): Boolean = selectionPaths(pane).contains(file.absolutePath)

    /**
     * 选区唯一写入口。
     * 清空即退出连选模式：没有选中项时「连选」无从开始，留着标记只会让下一次滑选莫名变成区间。
     */
    private fun setSelectionPaths(pane: Int, paths: Set<String>) {
        if (pane == 0) leftSelectionPaths = paths else rightSelectionPaths = paths
        if (paths.isEmpty()) exitChainSelectMode()
    }

    /** 点选范围锚点：记录当前选中的起始栏和行索引 */
    private var selectionAnchorPane: Int? = null
    private var selectionAnchorIndex: Int? = null

    fun selectPane(index: Int) {
        activePane = index.coerceIn(0, 1)
        savedState[KEY_ACTIVE_PANE] = activePane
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
        val key = file.absolutePath
        val cur = selectionPaths(pane)
        setSelectionPaths(pane, if (key in cur) cur - key else cur + key)
    }

    fun clearSelection(pane: Int) {
        setSelectionPaths(pane, emptySet())
        selectionAnchorPane = null
        selectionAnchorIndex = null
        exitChainSelectMode()
    }

    fun selectAll(pane: Int, files: List<File>) {
        setSelectionPaths(pane, files.mapTo(LinkedHashSet(files.size * 2 + 1)) { it.absolutePath })
    }

    fun selectAllItems(pane: Int, items: List<ListedItem>) {
        selectAll(pane, SelectionRules.selectable(items).map { it.file })
    }

    /** 反选：当前目录里未选中的全部项。返回反选后的选中数量。 */
    fun invertSelection(pane: Int, items: List<ListedItem>): Int {
        val inverted = SelectionRules.invertPaths(items, selectionPaths(pane))
        setSelectionPaths(pane, inverted)
        return inverted.size
    }

    /**
     * 类选（MT §1）：取选中项里第一个**有后缀**的文件，选中当前目录同后缀的全部项。
     * 找不到带后缀的锚点时不改选区，返回 extension == null 的结果，由 UI 给出提示。
     */
    fun selectSameType(pane: Int, items: List<ListedItem>): SelectionRules.SameTypeResult {
        val result = SelectionRules.sameTypePaths(items, selectionPaths(pane))
        if (result.paths.isNotEmpty()) setSelectionPaths(pane, result.paths)
        return result
    }

    /** 「全选类型」菜单：按后缀整类选中（extension = null 表示无后缀文件）。 */
    fun selectExtension(pane: Int, items: List<ListedItem>, extension: String?): Int {
        val paths = SelectionRules.pathsOfExtension(items, extension)
        if (paths.isNotEmpty()) setSelectionPaths(pane, paths)
        return paths.size
    }

    /**
     * 点选处理：
     * - 已选中 → 仅取消该项，其他不受影响
     * - 未选中且当前无选中 → 选中该项，设为锚点
     * - 未选中且已有选中 → 从锚点到该项全部选中（追加到已有选中）
     */
    fun handleItemClick(pane: Int, file: File, displayedItems: List<ListedItem>, clickedIndex: Int) {
        val currentSel = selectionPaths(pane)
        if (currentSel.contains(file.absolutePath)) {
            // 已选中 → 仅取消该项
            setSelectionPaths(pane, currentSel - file.absolutePath)
            // 如果取消后无选中项，清除锚点
            if (selectionPaths(pane).isEmpty()) {
                selectionAnchorPane = null
                selectionAnchorIndex = null
            }
        } else if (currentSel.isEmpty()) {
            // 无选中 → 选中该项并设为锚点
            setSelectionPaths(pane, currentSel + file.absolutePath)
            selectionAnchorPane = pane
            selectionAnchorIndex = clickedIndex
        } else if (selectionAnchorPane == pane && selectionAnchorIndex != null) {
            // 同栏已有选中 → 从锚点到当前项追加范围选中
            selectIndexRangeInclusive(pane, displayedItems, selectionAnchorIndex!!, clickedIndex)
        } else {
            // 不同栏或无锚点 → 仅选中该项
            setSelectionPaths(pane, currentSel + file.absolutePath)
            selectionAnchorPane = pane
            selectionAnchorIndex = clickedIndex
        }
    }

    /** 按列表索引闭区间追加选中（添加到已有选中项中） */
    fun selectIndexRangeInclusive(pane: Int, displayedItems: List<ListedItem>, fromIndex: Int, toIndex: Int) {
        val range = rangePaths(displayedItems, fromIndex, toIndex) ?: return
        setSelectionPaths(pane, selectionPaths(pane) + range)
    }

    /**
     * 连续滑动多选：将选中范围替换为 [fromIndex, toIndex] 闭区间内的全部条目
     * 与 [selectIndexRangeInclusive] 不同，此方法会清除旧选中再设置新范围
     */
    fun selectRange(pane: Int, displayedItems: List<ListedItem>, fromIndex: Int, toIndex: Int) {
        val range = rangePaths(displayedItems, fromIndex, toIndex) ?: return
        setSelectionPaths(pane, range)
    }

    /** 闭区间 → 路径集合；索引起止自动夹取，空列表返回 null。 */
    private fun rangePaths(items: List<ListedItem>, fromIndex: Int, toIndex: Int): Set<String>? {
        val selectable = SelectionRules.selectable(items)
        if (selectable.isEmpty()) return null
        val a = fromIndex.coerceIn(selectable.indices)
        val b = toIndex.coerceIn(selectable.indices)
        val lo = minOf(a, b)
        val hi = maxOf(a, b)
        return selectable.subList(lo, hi + 1)
            .mapTo(LinkedHashSet((hi - lo + 1) * 2)) { it.file.absolutePath }
    }

    // ── 连选（MT §1）─────────────────────────────────────────────────────────
    // 语义：点「连选」只把模式打开（按钮只负责显示操作提示），**不直接改选区**；
    // 之后第一笔滑选定起点，第二笔滑选定终点，闭区间整段选中，随后自动退出连选。
    var chainSelectMode by mutableStateOf(false)
        private set

    /** 连选起点（可选项列表索引）；null = 连选已开启但还没滑第一笔 */
    private var chainAnchorIndex by mutableStateOf<Int?>(null)

    /** 连选已开启、还差第一笔 */
    val chainAwaitingFirstSwipe: Boolean
        get() = chainSelectMode && chainAnchorIndex == null

    fun toggleChainSelectMode() {
        chainSelectMode = !chainSelectMode
        chainAnchorIndex = null
    }

    fun exitChainSelectMode() {
        chainSelectMode = false
        chainAnchorIndex = null
    }

    /**
     * 滑选落点（普通模式 = 原来的 toggleSelect；连选模式 = 记起点 / 收区间）。
     *
     * 手势阈值、方向判定、行距估算一行没动 —— 这里只决定「选中集合怎么变」，
     * 所以 B6 重写手势时不需要再碰这段状态机。
     */
    fun onSwipeSelectionCommitted(pane: Int, file: File, items: List<ListedItem>, index: Int) {
        if (!chainSelectMode) {
            toggleSelect(pane, file)
            return
        }
        val anchor = chainAnchorIndex
        if (anchor == null) {
            // 第一笔：记起点，只选中它（保留已有选中，不吞掉用户之前的挑选）
            chainAnchorIndex = index
            setSelectionPaths(pane, selectionPaths(pane) + file.absolutePath)
            return
        }
        // 第二笔：起点到落点整段选中，然后自动退出连选
        val range = rangePaths(items, anchor, index)
        if (range != null) setSelectionPaths(pane, selectionPaths(pane) + range)
        exitChainSelectMode()
    }

    /** 连选第一笔不允许拖拽扩展区间（区间要等第二笔落点才知道）；普通模式保持原行为。 */
    fun onSwipeSelectionDrag(pane: Int, items: List<ListedItem>, fromIndex: Int, toIndex: Int) {
        if (chainSelectMode) return
        selectRange(pane, items, fromIndex, toIndex)
    }

    fun swapPanes() {
        // 路径与两套历史一起换边：只换路径不换历史，会让「后退」跳到另一栏走过的地方
        navigator.swapPanes()
        val es = leftSelectionPaths
        leftSelectionPaths = rightSelectionPaths
        rightSelectionPaths = es
        selectionAnchorPane = null
        selectionAnchorIndex = null
        exitChainSelectMode()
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

    fun selection(pane: Int): Set<File> {
        val paths = selectionPaths(pane)
        if (paths.isEmpty()) return emptySet()
        return paths.mapTo(LinkedHashSet(paths.size * 2)) { File(it) }
    }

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
