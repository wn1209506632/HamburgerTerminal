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
import java.util.ArrayDeque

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
        jumpTo(pane, targetDir)
        if (!file.isDirectory) {
            when (pane) {
                0 -> leftSelection = setOf(file)
                1 -> rightSelection = setOf(file)
            }
        }
        refreshTrigger++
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

    private val leftBack = ArrayDeque<File>()
    private val leftForward = ArrayDeque<File>()
    private val rightBack = ArrayDeque<File>()
    private val rightForward = ArrayDeque<File>()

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

    fun navigatePane(pane: Int, dir: File) {
        if (!FileLister.canOpenDir(dir)) return
        when (pane) {
            0 -> {
                leftForward.clear()
                leftBack.addLast(leftDir)
                leftDir = dir
                leftSelection = emptySet()
                selectionAnchorPane = null
                selectionAnchorIndex = null
            }
            1 -> {
                rightForward.clear()
                rightBack.addLast(rightDir)
                rightDir = dir
                rightSelection = emptySet()
                selectionAnchorPane = null
                selectionAnchorIndex = null
            }
        }
    }
    
    /**
     * 强制跳转到目录。
     *
     * [allowedRoots] 非空时作为外部 Intent 的白名单：目标必须落在其中之一，
     * 且不得落在 [ExternalPathGuard] 的禁区（/data、/system、/data/adb ...）。
     * 越界直接拒绝并返回 false，界面保持原目录——绝不把 root 目录树暴露给外部调用方。
     *
     * 传 null 表示应用内部跳转（用户自己点路径栏/书签），不受白名单限制。
     */
    fun forceJumpTo(pane: Int, dir: File, allowedRoots: List<File>? = null): Boolean {
        if (allowedRoots != null && !ExternalPathGuard.isAllowed(dir.absolutePath, allowedRoots)) {
            AppLog.w(TAG, "forceJumpTo rejected outside allowed roots: ${dir.absolutePath}")
            return false
        }
        when (pane) {
            0 -> {
                leftDir = dir
                leftBack.clear()
                leftForward.clear()
                leftSelection = emptySet()
                selectionAnchorPane = null
                selectionAnchorIndex = null
            }
            1 -> {
                rightDir = dir
                rightBack.clear()
                rightForward.clear()
                rightSelection = emptySet()
                selectionAnchorPane = null
                selectionAnchorIndex = null
            }
        }
        refreshTrigger++
        return true
    }

    fun goBack(pane: Int) {
        when (pane) {
            0 -> {
                if (leftBack.isEmpty()) return
                leftForward.addLast(leftDir)
                leftDir = leftBack.removeLast()
                leftSelection = emptySet()
                selectionAnchorPane = null
                selectionAnchorIndex = null
            }
            1 -> {
                if (rightBack.isEmpty()) return
                rightForward.addLast(rightDir)
                rightDir = rightBack.removeLast()
                rightSelection = emptySet()
                selectionAnchorPane = null
                selectionAnchorIndex = null
            }
        }
    }

    fun goForward(pane: Int) {
        when (pane) {
            0 -> {
                if (leftForward.isEmpty()) return
                leftBack.addLast(leftDir)
                leftDir = leftForward.removeLast()
                leftSelection = emptySet()
                selectionAnchorPane = null
                selectionAnchorIndex = null
            }
            1 -> {
                if (rightForward.isEmpty()) return
                rightBack.addLast(rightDir)
                rightDir = rightForward.removeLast()
                rightSelection = emptySet()
                selectionAnchorPane = null
                selectionAnchorIndex = null
            }
        }
    }

    fun jumpTo(pane: Int, dir: File) {
        if (!FileLister.canOpenDir(dir)) return
        when (pane) {
            0 -> {
                leftDir = dir
                leftBack.clear()
                leftForward.clear()
                leftSelection = emptySet()
                selectionAnchorPane = null
                selectionAnchorIndex = null
            }
            1 -> {
                rightDir = dir
                rightBack.clear()
                rightForward.clear()
                rightSelection = emptySet()
                selectionAnchorPane = null
                selectionAnchorIndex = null
            }
        }
    }
    
    /**
     * 标记有外部Intent，用于禁用主页设置
     */
    fun markExternalIntent() {
        hasExternalIntent = true
        appliedSavedHomeOnLaunch = true // 同时标记已应用，防止后续应用
    }

    fun goUp(pane: Int) {
        val cur = currentDir(pane)
        val parent = cur.parentFile ?: return
        if (!FileLister.canOpenDir(parent)) return
        navigatePane(pane, parent)
    }

    fun refreshRootsIfNeeded() {
        val root = defaultRoot()
        if (!FileLister.canOpenDir(leftDir)) {
            leftDir = root
            leftBack.clear()
            leftForward.clear()
        }
        if (!FileLister.canOpenDir(rightDir)) {
            rightDir = root
            rightBack.clear()
            rightForward.clear()
        }
    }

    /**
     * 冷启动或首次进入文件页时应用「左/右栏首页」偏好（各栏独立）。
     */
    fun applySavedHomeOnLaunch(settings: AppSettings) {
        if (appliedSavedHomeOnLaunch) return
        appliedSavedHomeOnLaunch = true
        settings.homeLeftPath?.trim()?.takeIf { it.isNotEmpty() }?.let { path ->
            val f = File(path)
            if (FileLister.canOpenDir(f)) jumpTo(0, f)
        }
        settings.homeRightPath?.trim()?.takeIf { it.isNotEmpty() }?.let { path ->
            val f = File(path)
            if (FileLister.canOpenDir(f)) jumpTo(1, f)
        }
    }

    /** 将指定栏跳转到已保存的首页；未设置或不可读时返回 false。 */
    fun goHomeForPane(settings: AppSettings, pane: Int): Boolean {
        val path = (if (pane == 0) settings.homeLeftPath else settings.homeRightPath)
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: return false
        val f = File(path)
        if (!FileLister.canOpenDir(f)) return false
        jumpTo(pane, f)
        return true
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
        val t = leftDir
        leftDir = rightDir
        rightDir = t
        val eb = ArrayDeque(leftBack)
        leftBack.clear()
        leftBack.addAll(rightBack)
        rightBack.clear()
        rightBack.addAll(eb)
        val ef = ArrayDeque(leftForward)
        leftForward.clear()
        leftForward.addAll(rightForward)
        rightForward.clear()
        rightForward.addAll(ef)
        val es = leftSelection
        leftSelection = rightSelection
        rightSelection = es
    }

    /**
     * 将当前焦点栏已选条目复制/移动到另一栏当前目录。
     */
    fun transferSelectionToOtherPane(copy: Boolean): Boolean {
        val from = activePane
        val to = if (from == 0) 1 else 0
        val files = selection(from).toList()
        if (files.isEmpty()) return false
        val dst = currentDir(to)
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

    fun currentDir(pane: Int): File = if (pane == 0) leftDir else rightDir

    fun selection(pane: Int): Set<File> = if (pane == 0) leftSelection else rightSelection

    fun canGoBack(pane: Int): Boolean =
        if (pane == 0) leftBack.isNotEmpty() else rightBack.isNotEmpty()

    fun canGoForward(pane: Int): Boolean =
        if (pane == 0) leftForward.isNotEmpty() else rightForward.isNotEmpty()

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
