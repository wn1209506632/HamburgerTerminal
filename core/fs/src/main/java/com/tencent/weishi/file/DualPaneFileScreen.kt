package com.tencent.weishi.file

import android.os.Environment
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.style.TextOverflow
import com.tencent.weishi.core.res.R
import com.tencent.weishi.core.prefs.AppSettings
import com.tencent.weishi.core.root.RootShell
import com.tencent.weishi.core.prefs.TerminalPrefs
import com.tencent.weishi.designsystem.Duration
import com.tencent.weishi.designsystem.Easing
import com.tencent.weishi.designsystem.TouchMin
import com.tencent.weishi.designsystem.appColors
import com.tencent.weishi.file.search.FileQuery
import com.tencent.weishi.file.search.filter as filterItems
import com.tencent.weishi.file.ui.FilterBar
import com.tencent.weishi.file.ui.SearchDialog
import com.tencent.weishi.file.ui.SearchResultSheet
import com.tencent.weishi.file.ui.SelectionActionBar
import com.tencent.weishi.file.ui.FeedbackHost
import com.tencent.weishi.file.ui.FeedbackHostState
import com.tencent.weishi.file.ui.FeedbackSnackbarHost
import com.tencent.weishi.file.ui.LocalFeedback
import com.tencent.weishi.file.SelectionRules
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.awaitCancellation
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.io.File

/**
 * P3-B8：反馈层宿主挂在页面最外层。
 *
 * 为什么不塞进 Scaffold 里面：Dialog / ModalBottomSheet 是独立子组合，
 * 只有挂在外层（CompositionLocal 的提供点）它们才拿得到同一个 Feedback；
 * Scaffold 的 snackbarHost 槽位再用 [FeedbackSnackbarHost] 接同一个宿主状态。
 */
@Composable
fun DualPaneFileScreen(
    vm: DualPaneViewModel,
    settings: AppSettings,
    terminalPrefs: TerminalPrefs,
    onDarkThemeChange: (Boolean) -> Unit,
    onOpenTerminal: (cwd: String, scriptPath: String?, runAsRoot: Boolean, extensionEnv: Boolean) -> Unit,
    onRequestStorageAccess: () -> Unit = {},
    onExitApp: () -> Unit = {},
    onOpenApkExtract: () -> Unit = {}
) {
    FeedbackHost { feedbackHost ->
        DualPaneFileScreenBody(
            vm = vm,
            settings = settings,
            terminalPrefs = terminalPrefs,
            onDarkThemeChange = onDarkThemeChange,
            onOpenTerminal = onOpenTerminal,
            onRequestStorageAccess = onRequestStorageAccess,
            onExitApp = onExitApp,
            onOpenApkExtract = onOpenApkExtract,
            feedbackHost = feedbackHost
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class, kotlinx.coroutines.FlowPreview::class)
@Composable
private fun DualPaneFileScreenBody(
    vm: DualPaneViewModel,
    settings: AppSettings,
    terminalPrefs: TerminalPrefs,
    onDarkThemeChange: (Boolean) -> Unit,
    onOpenTerminal: (cwd: String, scriptPath: String?, runAsRoot: Boolean, extensionEnv: Boolean) -> Unit,
    onRequestStorageAccess: () -> Unit,
    onExitApp: () -> Unit,
    onOpenApkExtract: () -> Unit,
    feedbackHost: FeedbackHostState
) {
    val feedback = LocalFeedback.current
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val drawerState = rememberDrawerState(DrawerValue.Closed)

    // ── 文件变化监听 ──
    val fileWatcher = remember { FileWatcher(scope) }

    // P2-b：深浅切换只在 MiniDualFileTheme 里发生（LocalAppColors 下发），组件只读语义令牌
    val c = MaterialTheme.appColors
    val barBg = c.chrome.copy(alpha = 0.88f)
    val bottomBarBg = c.chrome.copy(alpha = 0.85f)
    val bottomIconTint = c.textPrimary
    val paneBg = c.paneBackground
    val onBar = c.textPrimary
    val subBar = c.textSecondary
    val paneDivider = c.divider

    var dialogPickCreate by remember { mutableStateOf<Int?>(null) }
    var dialogCreateName by remember { mutableStateOf<Pair<Int, CreateKind>?>(null) }
    var dialogRename by remember { mutableStateOf<File?>(null) }
    var dialogProps by remember { mutableStateOf<File?>(null) }
    var dialogSort by remember { mutableStateOf(false) }
    // 底栏书签按钮：自增信号 → 侧栏展开并滚到书签分组（旧弹窗入口已删，全 App 只剩侧栏这一套书签 UI）
    var bookmarksFocusSignal by remember { mutableIntStateOf(0) }
    var dialogSettings by remember { mutableStateOf(false) }
    var showAppLog by remember { mutableStateOf(false) }
    var overflowOpen by remember { mutableStateOf(false) }
    // B6 详情模式：文件名多行显示（默认单行固定行高，保证滑选区间按真实行索引算得准）
    var detailMode by rememberSaveable { mutableStateOf(false) }
    var bottomSheetOpen by remember { mutableStateOf(false) }
    var inlineEditorFile by remember { mutableStateOf<File?>(null) }
    var compressDialogFiles by remember { mutableStateOf<List<File>?>(null) }
    var extractDialogFile by remember { mutableStateOf<File?>(null) }
    var dialogPathJump by remember { mutableStateOf(false) }
    var scriptRunDialogFile by remember { mutableStateOf<File?>(null) }
    // P3-B2b：搜索对话框 + 结果页（与 B2a 的内联过滤条并存，互不替代）
    var searchDialogOpen by remember { mutableStateOf(false) }
    var searchSheetOpen by remember { mutableStateOf(false) }
    // P3-COPY：危险操作（删除 / 移动）点击只记录待办，确认框点了「确定」才真正执行
    var pendingDelete by remember { mutableStateOf<List<File>?>(null) }
    var pendingMove by remember { mutableStateOf<List<File>?>(null) }
    // P3-B5/B8：多选操作栏与所有操作结果的即时反馈都走统一 Snackbar 宿主，
    // 状态由 FeedbackHost 提供，页面不再自建 SnackbarHostState

    fun openFileEntry(f: File) {
        when {
            EditableTextFiles.isProbablyEditable(f) -> inlineEditorFile = f
            else -> handleOpenFile(context, f)
        }
    }

    var tick by remember { mutableStateOf(0) }
    var propsRefreshTick by remember { mutableStateOf(0) }

    var leftFiles by remember { mutableStateOf<List<ListedItem>>(emptyList()) }
    var rightFiles by remember { mutableStateOf<List<ListedItem>>(emptyList()) }
    var leftLoading by remember { mutableStateOf(false) }
    var rightLoading by remember { mutableStateOf(false) }
    
    // 文件夹缓存：路径 -> (文件列表, 缓存时间戳)
    val fileCache = remember { mutableMapOf<String, Pair<List<ListedItem>, Long>>() }

    // FileChangeBus → 自动刷新（GUI 操作、终端命令、FileObserver 统一触发）
    LaunchedEffect(vm.leftDir.absolutePath, vm.rightDir.absolutePath) {
        FileChangeBus.events
            .debounce(300L)
            .distinctUntilChanged { old, new -> old.path == new.path }
            .collectLatest {
                FileLister.clearCacheForDir(vm.leftDir)
                FileLister.clearCacheForDir(vm.rightDir)
                fileCache.clear()
                tick++
            }
    }

    // FileWatcher 生命周期：两栏各一路监听，目录变化时整体重建。
    // 不能再逐栏「先停后起」：旧 startWatching 内部第一行就是 stopWatching，
    // 第二栏调用时会把第一栏刚建好的 observer 全停掉（表现就是只有一栏会自动刷新）。
    // addWatch 内部按绝对路径去重，所以两栏停在同一目录时**只会有一个** observer。
    LaunchedEffect(vm.leftDir.absolutePath, vm.rightDir.absolutePath) {
        fileWatcher.stopAllWatching()
        fileWatcher.addWatch(vm.leftDir)
        fileWatcher.addWatch(vm.rightDir)
    }

    // 界面销毁时释放 observer / 轮询协程：remember { FileWatcher(...) } 不会自动清理，
    // 否则退出页面后 observer 仍挂在 inotify 上，继续往 FileChangeBus 推事件。
    DisposableEffect(Unit) {
        onDispose { fileWatcher.stopAllWatching() }
    }

    fun refresh() {
        FileLister.clearCacheForDir(vm.leftDir)
        FileLister.clearCacheForDir(vm.rightDir)
        fileCache.clear()
        tick++
        propsRefreshTick++
        vm.requestRefresh()  // 确保 LaunchedEffect 重新触发
    }

    /**
     * 双栏之间复制 / 移动。
     *
     * 为什么先做一次 checkCopyTarget：把「源复制到自己的子目录」和「复制到自己身上」这两类操作
     * 在真正写盘之前就拦住，并给出具体原因。前者会无限嵌套直到 StackOverflowError，
     * 后者会先打开输出流把源文件截断成 0 字节——都是不可逆的数据丢失，不能只报「操作失败」。
     */
    fun transferToOtherPane(file: File, copy: Boolean, dst: File) {
        val rejectReason = FileIoUtils.checkCopyTarget(file, dst)
        if (rejectReason != null) {
            feedback.error(rejectReason)
            return
        }
        val ok = try {
            if (copy) RootAwareFileOps.copyRecursive(file, dst)
            else RootAwareFileOps.moveRecursive(file, dst)
        } catch (e: FileIoUtils.CopyRejectedException) {
            // 兜底：RootAwareFileOps 现在会 catch 掉异常返回 false，万一以后改回直接抛，
            // 也不能让「拒绝了什么」这个信息退化成通用的「操作失败」
            feedback.error(e.message ?: "目标非法")
            return
        }
        if (ok) {
            feedback.success(if (copy) R.string.toast_copied else R.string.toast_moved)
        } else {
            feedback.error(R.string.error_generic)
        }
        refresh()
    }

    /**
     * 真正删除：只在确认框点「确定」后调用。
     * 批量与单个共用同一条路径，避免两处各删一遍、结果提示还不一致。
     */
    fun deleteFiles(files: List<File>) {
        if (files.isEmpty()) return
        val pane = vm.activePane
        feedback.info(R.string.delete_running, files.size)
        scope.launch(Dispatchers.IO) {
            var okCount = 0
            var failCount = 0
            for (f in files) {
                if (RootAwareFileOps.deleteRecursive(f)) okCount++ else failCount++
            }
            withContext(Dispatchers.Main) {
                vm.clearSelection(pane)
                refresh()
                // 全部成功是结果（SUCCESS）；有失败按错误处理，可长按复制失败明细
                if (failCount == 0) {
                    feedback.success(context.getString(R.string.delete_done, okCount))
                } else {
                    feedback.error(context.getString(R.string.delete_partial, okCount, failCount))
                }
            }
        }
    }

    /** 真正移动：只在确认框点「确定」后调用。目标固定为另一栏当前目录。 */
    fun moveFilesToOtherPane(files: List<File>) {
        if (files.isEmpty()) return
        val pane = vm.activePane
        val dst = vm.dirOf(if (pane == 0) 1 else 0)
        var allSuccess = true
        for (f in files) {
            if (!RootAwareFileOps.moveRecursive(f, dst)) allSuccess = false
        }
        if (allSuccess) feedback.success(R.string.toast_moved) else feedback.error(R.string.error_generic)
        if (allSuccess) vm.clearSelection(pane)
        refresh()
    }

    /** 多选栏的即时反馈：Snackbar 不阻挡操作，也不会像 Toast 那样排队堆积。 */
    fun hint(message: String) = feedback.info(message)

    /**
     * 批量删除：>=2 项先走 B4 的确认框（pendingDelete → MtDialogs 的「删除这 N 个文件？」）；
     * 单项不进确认，直接删 —— 选一个文件再删在 MT 里就是一步的事。
     */
    fun requestDeleteOrConfirm(files: List<File>) {
        if (files.isEmpty()) return
        if (files.size >= 2) pendingDelete = files else deleteFiles(files)
    }

    /** 批量移动：同样 >=2 项先确认；单项直接移到另一栏。 */
    fun requestMoveOrConfirm(files: List<File>) {
        if (files.isEmpty()) return
        if (files.size >= 2) pendingMove = files else moveFilesToOtherPane(files)
    }

    /**
     * 批量复制到另一栏：与单项 transferToOtherPane 同一条写盘路径（RootAwareFileOps），
     * 只是结果改为 Snackbar 汇报，失败不静默。
     */
    fun copySelectionToOtherPane(files: List<File>) {
        if (files.isEmpty()) return
        val pane = vm.activePane
        val dst = vm.dirOf(if (pane == 0) 1 else 0)
        scope.launch {
            val okCount = withContext(Dispatchers.IO) {
                files.count { RootAwareFileOps.copyRecursive(it, dst) }
            }
            if (okCount == files.size) vm.clearSelection(pane)
            refresh()
            hint(
                if (okCount == files.size) {
                    context.getString(R.string.selection_copy_done, okCount)
                } else {
                    context.getString(R.string.selection_copy_failed)
                }
            )
        }
    }
    val CACHE_DURATION_MS = 3000L // 3秒缓存有效期（缩短以更快反映文件变更）
    val MAX_CACHE_SIZE = 30 // 最多缓存30个目录
    
    // 清理过期缓存
    fun cleanCache() {
        val now = System.currentTimeMillis()
        val iterator = fileCache.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (now - entry.value.second > CACHE_DURATION_MS) {
                iterator.remove()
            }
        }
        // 如果缓存过多，删除最旧的
        if (fileCache.size > MAX_CACHE_SIZE) {
            val sorted = fileCache.entries.sortedBy { it.value.second }
            val toRemove = sorted.take(fileCache.size - MAX_CACHE_SIZE)
            toRemove.forEach { fileCache.remove(it.key) }
        }
    }

    LaunchedEffect(Unit) {
        vm.refreshRootsIfNeeded()
        vm.applySavedHomeOnLaunch(settings)
    }

    // 前台自动刷新：app 从后台恢复时刷新两栏目录（跳过首次 ON_RESUME，初始加载已覆盖）
    val lifecycleOwner = LocalLifecycleOwner.current
    LaunchedEffect(lifecycleOwner) {
        var firstResume = true
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                if (firstResume) {
                    firstResume = false
                } else {
                    refresh()
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        try { awaitCancellation() } finally { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(vm.leftDir.absolutePath) {
        settings.noteRecentOpened(vm.leftDir.absolutePath)
    }
    LaunchedEffect(vm.rightDir.absolutePath) {
        settings.noteRecentOpened(vm.rightDir.absolutePath)
    }

    // 系统返回键处理：有选中→清除选中；有上级目录→返回上一层；根目录→退出
    // 三个动作都问 navigator 的 canXxx，不在 UI 里再判一次目录结构（否则两处判断会分叉）
    BackHandler {
        val pane = vm.activePane
        val sel = vm.selection(pane)
        if (sel.isNotEmpty()) {
            vm.clearSelection(pane)
        } else if (vm.canGoUp(pane)) {
            vm.goUp(pane)
        } else {
            onExitApp()
        }
    }

    // 左栏文件加载 - 流式加载（缓存优先 + 后台刷新）
    LaunchedEffect(
        vm.leftDir.absolutePath,
        tick,
        vm.refreshTrigger,
        settings.showHidden,
        settings.sortMode,
        settings.sortAscending
    ) {
        cleanCache()
        leftLoading = true
        FileLister.listSortedFlow(vm.leftDir, settings).collectLatest { files ->
            leftFiles = files
            leftLoading = false
        }
    }

    // 右栏文件加载 - 流式加载（缓存优先 + 后台刷新）
    LaunchedEffect(
        vm.rightDir.absolutePath,
        tick,
        vm.refreshTrigger,
        settings.showHidden,
        settings.sortMode,
        settings.sortAscending
    ) {
        cleanCache()
        rightLoading = true
        FileLister.listSortedFlow(vm.rightDir, settings).collectLatest { files ->
            rightFiles = files
            rightLoading = false
        }
    }

    val activeList = if (vm.activePane == 0) leftFiles else rightFiles
    val folderCount = activeList.count { it.isDirectory }
    val fileCount = activeList.count { !it.isDirectory }

    // ── P3-B2a 内联过滤 ──
    // 单一 query，只裁剪**当前活动栏**：切栏时过滤条跟着切到新活动栏（同一串继续生效），
    // 非活动栏保持全量。查询串是 VM 的内存态，冷启动必为空 → 不会出现「打开就少文件」。
    val filterQuery by vm.filterQuery.collectAsState()
    val activeQuery = remember(vm.filterOpen, filterQuery) {
        if (vm.filterOpen) FileQuery.parse(filterQuery) else null
    }
    val leftShown = remember(leftFiles, activeQuery, vm.activePane) {
        if (activeQuery != null && vm.activePane == 0) filterItems(leftFiles, activeQuery) else leftFiles
    }
    val rightShown = remember(rightFiles, activeQuery, vm.activePane) {
        if (activeQuery != null && vm.activePane == 1) filterItems(rightFiles, activeQuery) else rightFiles
    }
    val activeShownCount = (if (vm.activePane == 0) leftShown else rightShown).size
    val filterEmptyHint = if (activeQuery != null && !activeQuery.matchesAll && activeShownCount == 0) {
        stringResource(R.string.filter_empty)
    } else {
        null
    }
    var storageStr by remember { mutableStateOf("") }
    LaunchedEffect(tick) {
        storageStr = withContext(Dispatchers.IO) { StorageStats.formatUsedTotal() }
    }

    ModalNavigationDrawer(
        drawerState = drawerState,
        drawerContent = {
            ModalDrawerSheet(drawerContainerColor = Color.Transparent) {
            MtSideDrawerContent(
                modifier = Modifier.fillMaxHeight(),
                settings = settings,
                drawerOpen = drawerState.isOpen,
                focusBookmarksSignal = bookmarksFocusSignal,
                onDarkThemeChange = onDarkThemeChange,
                onOpenBookmark = { path ->
                    scope.launch {
                        drawerState.close()
                        // 书签跳转同样只走 navigateTo（含可读性判断与刷新）
                        if (!vm.navigateTo(vm.activePane, File(path))) {
                            feedback.error(R.string.path_jump_error_missing)
                        }
                    }
                },
                onNavigateInternal = {
                    scope.launch {
                        drawerState.close()
                        val target = firstOpenableInternalDir()
                        // navigateTo 内部判可读性并触发刷新，UI 不再补 refresh()
                        if (target == null || !vm.navigateTo(vm.activePane, target)) {
                            feedback.error(R.string.drawer_internal_unavailable)
                        }
                    }
                },
                onNavigateRoot = {
                    scope.launch {
                        drawerState.close()
                        val root = File("/")
                        // FileLister.canOpenDir 内部会自动尝试 ROOT，不需要额外判断
                        if (!vm.navigateTo(vm.activePane, root)) {
                            feedback.error("无法访问根目录")
                        }
                    }
                },
                onSetHome = {
                    scope.launch {
                        drawerState.close()
                        val p = vm.dirOf(vm.activePane).absolutePath
                        if (vm.activePane == 0) settings.homeLeftPath = p else settings.homeRightPath = p
                        feedback.success(R.string.home_set)
                    }
                },
                onApkExtract = {
                    scope.launch { drawerState.close() }
                    onOpenApkExtract()
                },
                onTerminal = {
                    scope.launch { drawerState.close() }
                    onOpenTerminal(vm.dirOf(vm.activePane).absolutePath, null, true, false)
                },
                onStoragePermission = {
                    scope.launch { drawerState.close() }
                    onRequestStorageAccess()
                },
                onSettings = {
                    scope.launch { drawerState.close() }
                    dialogSettings = true
                },
                onExitApp = {
                    scope.launch { drawerState.close() }
                    onExitApp()
                },
                onNavigateToDfm = {
                    scope.launch {
                        drawerState.close()
                        val dfmPath = File("/data/data/com.tencent.tmgp.dfm/files/ano_tmp")
                        val targetDir = if (dfmPath.exists() && dfmPath.isDirectory) {
                            dfmPath
                        } else {
                            // 目录不存在，返回上一级
                            dfmPath.parentFile ?: File("/data/data/com.tencent.tmgp.dfm/files")
                        }
                        
                        // FileLister.canOpenDir 内部会自动尝试 ROOT，不需要额外判断
                        if (!vm.navigateTo(vm.activePane, targetDir)) {
                            feedback.error("无法访问目录: ${targetDir.absolutePath}")
                        }
                    }
                }
            )
            }
        }
    ) {
        Box(Modifier.fillMaxSize()) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = paneBg,
            snackbarHost = { FeedbackSnackbarHost(feedbackHost) },
            topBar = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .windowInsetsPadding(WindowInsets.statusBars)
                        .background(barBg)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(onClick = { scope.launch { drawerState.open() } }) {
                            Icon(Icons.Default.Menu, contentDescription = stringResource(R.string.drawer_open), tint = onBar)
                        }
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState())
                                .background(
                                    color = c.paneBackground,
                                    shape = RoundedCornerShape(10.dp)
                                )
                                .combinedClickable(
                                    onClick = { dialogPathJump = true },
                                    // P3-B4 / MT §6：长按顶栏路径直接复制（提示统一走 COPY-DECK 的 toast_path_copied）
                                    onLongClick = {
                                        copyPathToClipboard(context, vm.dirOf(vm.activePane).absolutePath)
                                    }
                                )
                        ) {
                            Text(
                                text = vm.dirOf(vm.activePane).absolutePath,
                                color = onBar,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 2,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
                            )
                        }
                        Box {
                            IconButton(onClick = { overflowOpen = true }) {
                                Icon(Icons.Default.MoreVert, contentDescription = stringResource(R.string.menu_more), tint = onBar)
                            }
                            DropdownMenu(expanded = overflowOpen, onDismissRequest = { overflowOpen = false }, modifier = Modifier.heightIn(max = 480.dp)) {
                                // 后退 / 前进 / 返回上级：三者由 FileNavigator 分派，
                                // 路径变更本身就会触发刷新，这里不再手动 refresh()
                                DropdownMenuItem(text = { Text(stringResource(R.string.bar_back)) }, onClick = {
                                    overflowOpen = false
                                    vm.goBack(vm.activePane)
                                }, enabled = vm.canGoBack(vm.activePane))
                                DropdownMenuItem(text = { Text(stringResource(R.string.bar_forward)) }, onClick = {
                                    overflowOpen = false
                                    vm.goForward(vm.activePane)
                                }, enabled = vm.canGoForward(vm.activePane))
                                DropdownMenuItem(text = { Text(stringResource(R.string.bar_up)) }, onClick = {
                                    overflowOpen = false
                                    vm.goUp(vm.activePane)
                                }, enabled = vm.canGoUp(vm.activePane))
                                HorizontalDivider()
                                DropdownMenuItem(text = { Text(stringResource(R.string.menu_open_terminal)) }, onClick = {
                                    overflowOpen = false
                                    onOpenTerminal(vm.dirOf(vm.activePane).absolutePath, null, true, false)
                                })
                                DropdownMenuItem(text = { Text(stringResource(R.string.menu_search_dialog)) }, onClick = {
                                    overflowOpen = false
                                    // P3-B2b：MT 入口 —— 弹搜索对话框（表达式 / 子目录 / 大小 / 内容）
                                    searchDialogOpen = true
                                })
                                DropdownMenuItem(text = { Text(stringResource(R.string.menu_search_last)) }, onClick = {
                                    overflowOpen = false
                                    // 回看上次搜索结果（VM 内存态，冷启动后置灰）
                                    searchSheetOpen = true
                                }, enabled = vm.searchView != null)
                                DropdownMenuItem(text = { Text(stringResource(R.string.menu_search)) }, onClick = {
                                    overflowOpen = false
                                    // P3-B2a：内联过滤条 —— 只筛当前目录已列出的项，不扫盘
                                    vm.openFilter()
                                })
                                DropdownMenuItem(text = { Text(stringResource(R.string.menu_refresh)) }, onClick = {
                                    overflowOpen = false
                                    refresh()
                                })
                                HorizontalDivider()
                                // P0：日志入口（用户点名要的第一项）——放在「刷新」下面单独一组，
                                // 出问题时不用连电脑抓 logcat
                                DropdownMenuItem(text = { Text(stringResource(R.string.menu_logs)) }, onClick = {
                                    overflowOpen = false
                                    showAppLog = true
                                })
                                HorizontalDivider()
                                DropdownMenuItem(text = { Text(stringResource(R.string.menu_add_bookmark)) }, onClick = {
                                    overflowOpen = false
                                    settings.addBookmark(vm.dirOf(vm.activePane).absolutePath)
                                    feedback.success(R.string.bookmark_added)
                                })
                                DropdownMenuItem(text = { Text(stringResource(R.string.menu_set_home)) }, onClick = {
                                    overflowOpen = false
                                    val pane = vm.activePane
                                    val path = vm.dirOf(pane).absolutePath
                                    if (pane == 0) {
                                        settings.homeLeftPath = path
                                    } else {
                                        settings.homeRightPath = path
                                    }
                                    feedback.success(R.string.home_set)
                                })
                                DropdownMenuItem(text = { Text(if (detailMode) "单行文件名" else "多行文件名（详情）") }, onClick = {
                                    overflowOpen = false
                                    detailMode = !detailMode
                                })
                                DropdownMenuItem(text = { Text("全选") }, onClick = {
                                    overflowOpen = false
                                    val currentFiles = if (vm.activePane == 0) leftFiles else rightFiles
                                    vm.selectAllItems(vm.activePane, currentFiles)
                                })
                                DropdownMenuItem(text = { Text("取消选择") }, onClick = {
                                    overflowOpen = false
                                    vm.clearSelection(vm.activePane)
                                })
                            }
                        }
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 48.dp, end = 12.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(R.string.header_stats_line, folderCount, fileCount, storageStr),
                            color = subBar,
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        // 导航栏副标题：次要色、小一号；窄屏（<360dp）隐藏，不挤功能信息
                        if (LocalConfiguration.current.screenWidthDp >= 360) {
                            Text(
                                text = stringResource(R.string.nav_subtitle),
                                color = c.textTertiary,
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                                modifier = Modifier.padding(start = 12.dp)
                            )
                        }
                    }
                    // 内联过滤条：展开时贴顶栏下沿，不改动路径栏/统计行的既有对齐
                    AnimatedVisibility(
                        visible = vm.filterOpen,
                        enter = fadeIn(tween(Duration.fast, easing = Easing.standard)),
                        exit = fadeOut(tween(Duration.fast, easing = Easing.standard))
                    ) {
                        FilterBar(
                            query = filterQuery,
                            matchedCount = activeShownCount,
                            totalCount = activeList.size,
                            onQueryChange = { vm.setFilterQuery(it) },
                            onDismiss = { vm.dismissFilter() }
                        )
                    }
                }
            },
            bottomBar = {
                val paneIdx = vm.activePane
                val shownItems = if (paneIdx == 0) leftShown else rightShown
                val selectedCount = vm.selectionCount(paneIdx)
                if (selectedCount > 0 || vm.chainSelectMode) {
                    // P3-B5：多选态底栏换成 MT 五键工具条（全选/反选/取消/类选/连选）
                    SelectionActionBar(
                        selectedCount = selectedCount,
                        background = bottomBarBg,
                        chainSelectMode = vm.chainSelectMode,
                        chainAwaitingFirstSwipe = vm.chainAwaitingFirstSwipe,
                        typeOptions = remember(shownItems) { SelectionRules.typeOptions(shownItems) },
                        onSelectAll = {
                            vm.selectAllItems(paneIdx, shownItems)
                        },
                        onInvertSelection = {
                            val n = vm.invertSelection(paneIdx, shownItems)
                            hint(context.getString(R.string.selection_invert_done, n))
                        },
                        onCancel = { vm.clearSelection(paneIdx) },
                        onSelectSameType = {
                            val result = vm.selectSameType(paneIdx, shownItems)
                            hint(
                                if (result.extension == null) {
                                    context.getString(R.string.selection_same_type_no_ext)
                                } else {
                                    context.getString(R.string.selection_same_type_done, result.extension, result.paths.size)
                                }
                            )
                        },
                        onToggleChainSelect = { vm.toggleChainSelectMode() },
                        onCopyToOtherPane = { copySelectionToOtherPane(vm.selection(paneIdx).toList()) },
                        // 批量（>=2）必须先二次确认；单项按 MT 习惯直接执行
                        onMove = { requestMoveOrConfirm(vm.selection(paneIdx).toList()) },
                        onDelete = { requestDeleteOrConfirm(vm.selection(paneIdx).toList()) },
                        onCompress = { compressDialogFiles = vm.selection(paneIdx).toList() },
                        onSelectType = { extension ->
                            val n = vm.selectExtension(paneIdx, shownItems, extension)
                            hint(context.getString(R.string.selection_type_done, n))
                        }
                    )
                } else {
                    MtBottomNavBar(
                        vm = vm,
                        settings = settings,
                        background = bottomBarBg,
                        contentTint = bottomIconTint,
                        onExpandSheet = { bottomSheetOpen = true },
                        onAdd = { dialogPickCreate = vm.activePane },
                        onOpenBookmarks = {
                            // 与侧栏合并：不再开旧 AlertDialog，直接打开侧栏并聚焦书签分组
                            bookmarksFocusSignal++
                            scope.launch { drawerState.open() }
                        },
                        onLongPressUp = { dialogPathJump = true }
                    )
                }
            }
        ) { padding ->
            Column(
                modifier = Modifier
                    .padding(padding)
                    .fillMaxSize()
                    .background(paneBg)
            ) {
            val leftListState = rememberLazyListState()
            val rightListState = rememberLazyListState()
            Row(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                if (settings.useDualPane) {
                    // Dual pane layout
                    FilePane(
                        paneIndex = 0,
                        vm = vm,
                        dir = vm.leftDir,
                        items = leftShown,
                        listLoading = leftLoading,
                        emptyHint = if (vm.activePane == 0) filterEmptyHint else null,
                        emptySubHint = if (vm.activePane == 0 && filterEmptyHint != null) {
                            stringResource(R.string.filter_empty_sub)
                        } else {
                            null
                        },
                        listState = leftListState,
                        paneDivider = paneDivider,
                        onActivate = { vm.selectPane(0) },
                        onOpenFile = { openFileEntry(it) },
                        onEditTextFile = { inlineEditorFile = it },
                        onRequestRename = { dialogRename = it },
                        onRequestProps = { dialogProps = it },
                        onRefresh = { refresh() },
                        onCompressFiles = { compressDialogFiles = it },
                        onExtractArchive = { extractDialogFile = it },
                        onTransferToOther = { file, copy ->
                            transferToOtherPane(file, copy, vm.dirOf(1))
                        },
                        onRequestDelete = { pendingDelete = it },
                        onRequestMove = { pendingMove = it },
                        onRequestRunScript = { scriptRunDialogFile = it },
                        detailMode = detailMode,
                        modifier = Modifier.weight(1f).fillMaxHeight()
                    )
                    Box(modifier = Modifier.width(1.dp).fillMaxHeight().background(paneDivider))
                    FilePane(
                        paneIndex = 1,
                        vm = vm,
                        dir = vm.rightDir,
                        items = rightShown,
                        listLoading = rightLoading,
                        emptyHint = if (vm.activePane == 1) filterEmptyHint else null,
                        emptySubHint = if (vm.activePane == 1 && filterEmptyHint != null) {
                            stringResource(R.string.filter_empty_sub)
                        } else {
                            null
                        },
                        listState = rightListState,
                        paneDivider = paneDivider,
                        onActivate = { vm.selectPane(1) },
                        onOpenFile = { openFileEntry(it) },
                        onEditTextFile = { inlineEditorFile = it },
                        onRequestRename = { dialogRename = it },
                        onRequestProps = { dialogProps = it },
                        onRefresh = { refresh() },
                        onCompressFiles = { compressDialogFiles = it },
                        onExtractArchive = { extractDialogFile = it },
                        onTransferToOther = { file, copy ->
                            transferToOtherPane(file, copy, vm.dirOf(0))
                        },
                        onRequestDelete = { pendingDelete = it },
                        onRequestMove = { pendingMove = it },
                        onRequestRunScript = { scriptRunDialogFile = it },
                        detailMode = detailMode,
                        modifier = Modifier.weight(1f).fillMaxHeight()
                    )
                } else {
                    // Single pane layout - only show active pane
                    val activePane = vm.activePane
                    FilePane(
                        paneIndex = activePane,
                        vm = vm,
                        dir = if (activePane == 0) vm.leftDir else vm.rightDir,
                        items = if (activePane == 0) leftShown else rightShown,
                        listLoading = if (activePane == 0) leftLoading else rightLoading,
                        emptyHint = filterEmptyHint,
                        emptySubHint = if (filterEmptyHint != null) stringResource(R.string.filter_empty_sub) else null,
                        listState = if (activePane == 0) leftListState else rightListState,
                        paneDivider = paneDivider,
                        onActivate = { vm.selectPane(activePane) },
                        onOpenFile = { openFileEntry(it) },
                        onEditTextFile = { inlineEditorFile = it },
                        onRequestRename = { dialogRename = it },
                        onRequestProps = { dialogProps = it },
                        onRefresh = { refresh() },
                        onCompressFiles = { compressDialogFiles = it },
                        onExtractArchive = { extractDialogFile = it },
                        onTransferToOther = { file, copy ->
                            transferToOtherPane(file, copy, vm.dirOf(if (activePane == 0) 1 else 0))
                        },
                        onRequestDelete = { pendingDelete = it },
                        onRequestMove = { pendingMove = it },
                        onRequestRunScript = { scriptRunDialogFile = it },
                        detailMode = detailMode,
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
            } // close paneBg Column
        }
        if (bottomSheetOpen) {
            ModalBottomSheet(
                onDismissRequest = { bottomSheetOpen = false }
            ) {
                BottomRecentBookmarksSheetContent(
                    settings = settings,
                    onOpenPath = { f ->
                        vm.navigateTo(vm.activePane, f)
                    },
                    onDismiss = { bottomSheetOpen = false }
                )
            }
        }
        }
    }

    inlineEditorFile?.let { editFile ->
        InlineTextEditorOverlay(
            file = editFile,
            onClose = { inlineEditorFile = null },
            onSaved = { refresh() }
        )
    }

    compressDialogFiles?.let { files ->
        CompressDialog(
            files = files,
            targetDir = vm.dirOf(vm.activePane),
            onDismiss = { compressDialogFiles = null },
            onSuccess = { refresh() },
            onRequestStorageAccess = onRequestStorageAccess
        )
    }

    extractDialogFile?.let { zipFile ->
        ExtractDialog(
            zipFile = zipFile,
            baseDir = vm.dirOf(vm.activePane),
            onDismiss = { extractDialogFile = null },
            onSuccess = { refresh() },
            onRequestStorageAccess = onRequestStorageAccess
        )
    }

    scriptRunDialogFile?.let { scriptFile ->
        ScriptRunDialog(
            file = scriptFile,
            terminalPrefs = terminalPrefs,
            onDismiss = { scriptRunDialogFile = null },
            onExecute = { cwd, scriptPath, runAsRoot, extensionEnv ->
                onOpenTerminal(cwd, scriptPath, runAsRoot, extensionEnv)
            },
            onEditBuiltin = { file ->
                inlineEditorFile = file
            }
        )
    }

    MtDialogs(
        vm = vm,
        settings = settings,
        context = context,
        dialogPickCreate = dialogPickCreate,
        setPick = { dialogPickCreate = it },
        dialogCreateName = dialogCreateName,
        setCreate = { dialogCreateName = it },
        dialogRename = dialogRename,
        setRename = { dialogRename = it },
        dialogProps = dialogProps,
        setProps = { dialogProps = it },
        dialogSort = dialogSort,
        setSort = { dialogSort = it },
        dialogSettings = dialogSettings,
        setSettings = { dialogSettings = it },
        dialogPathJump = dialogPathJump,
        setPathJump = { dialogPathJump = it },
        pendingDelete = pendingDelete,
        setPendingDelete = { pendingDelete = it },
        onConfirmDelete = { files ->
            pendingDelete = null
            deleteFiles(files)
        },
        pendingMove = pendingMove,
        setPendingMove = { pendingMove = it },
        onConfirmMove = { files ->
            pendingMove = null
            moveFilesToOtherPane(files)
        },
        refresh = { refresh() },
        propsRefreshTick = propsRefreshTick,
        onDarkThemeChange = onDarkThemeChange
    )

    // ── 日志页（⋮ → 日志）：全屏、倒序、可复制/清空/分享 ──
    if (showAppLog) {
        AppLogDialog(onDismiss = { showAppLog = false })
    }

    // ── P3-B2b 搜索：对话框 → 结果页 ──
    // 搜索起点固定为「按下搜索时」活动栏的目录：结果页里回看时仍显示这个路径。
    if (searchDialogOpen) {
        SearchDialog(
            rootPath = vm.dirOf(vm.activePane).absolutePath,
            initial = vm.searchView?.spec,
            onDismiss = { searchDialogOpen = false },
            onSearch = { spec ->
                searchDialogOpen = false
                vm.startSearch(vm.dirOf(vm.activePane).absolutePath, spec)
                searchSheetOpen = true
            }
        )
    }

    val searchView = vm.searchView
    if (searchSheetOpen && searchView != null) {
        SearchResultSheet(
            rootPath = searchView.rootPath,
            results = searchView.results,
            running = searchView.running,
            scanned = searchView.scanned,
            onOpen = { result ->
                // revealSearchResult 内部已走 navigateTo（含刷新），不再补 refresh()
                vm.revealSearchResult(vm.activePane, result.path)
                searchSheetOpen = false
            },
            onCancel = { vm.cancelSearch() },
            onDismiss = { searchSheetOpen = false }
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MtBottomNavBar(
    vm: DualPaneViewModel,
    settings: AppSettings,
    background: Color,
    contentTint: Color,
    onExpandSheet: () -> Unit,
    onAdd: () -> Unit,
    onOpenBookmarks: () -> Unit,
    onLongPressUp: () -> Unit,
    modifier: Modifier = Modifier
) {
    val accent = MaterialTheme.appColors.accent
    var recentMenuOpen by remember { mutableStateOf(false) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(background)
            .windowInsetsPadding(WindowInsets.navigationBars)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onExpandSheet() }
                .padding(vertical = 4.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            // 最近
            Box(modifier = Modifier.weight(1f)) {
                IconButton(
                    onClick = { recentMenuOpen = true },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(
                        Icons.Default.History,
                        contentDescription = "最近",
                        tint = contentTint,
                        modifier = Modifier.size(22.dp)
                    )
                }
                DropdownMenu(expanded = recentMenuOpen, onDismissRequest = { recentMenuOpen = false }, modifier = Modifier.heightIn(max = 400.dp)) {
                    val recents = settings.recentPaths()
                    if (recents.isEmpty()) {
                        DropdownMenuItem(text = { Text("暂无最近记录") }, onClick = { recentMenuOpen = false })
                    } else {
                        for (path in recents.take(15)) {
                            DropdownMenuItem(
                                text = { Text(path, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium) },
                                onClick = {
                                    recentMenuOpen = false
                                    // 之前这里漏了 refresh()：进目录后列表不刷新（审计 3 处之一）
                                    vm.navigateTo(vm.activePane, File(path))
                                }
                            )
                        }
                    }
                }
            }
            // 书签
            IconButton(
                onClick = onOpenBookmarks,
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    Icons.Default.Bookmark,
                    contentDescription = "书签",
                    tint = contentTint,
                    modifier = Modifier.size(22.dp)
                )
            }
            // 添加
            IconButton(
                onClick = onAdd,
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    Icons.Default.Add,
                    contentDescription = "添加",
                    tint = accent,
                    modifier = Modifier.size(24.dp)
                )
            }
            // 同步到另一栏
            IconButton(
                onClick = {
                    val from = vm.activePane
                    val to = if (from == 0) 1 else 0
                    vm.navigateTo(to, vm.dirOf(from))
                },
                modifier = Modifier.weight(1f)
            ) {
                Icon(
                    Icons.Default.SwapHoriz,
                    contentDescription = "同步",
                    tint = contentTint,
                    modifier = Modifier.size(22.dp)
                )
            }
            // 返回上级（MT §6：单击上翻，长按输入路径直接跳）
            val canUp = vm.canGoUp(vm.activePane)
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(TouchMin)
                    .combinedClickable(
                        role = Role.Button,
                        onClick = { if (canUp) vm.goUp(vm.activePane) },
                        onLongClick = onLongPressUp
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    Icons.Default.ArrowUpward,
                    contentDescription = stringResource(R.string.action_up),
                    tint = if (canUp) contentTint else contentTint.copy(alpha = 0.38f),
                    modifier = Modifier.size(22.dp)
                )
            }
        }
    }
}

/** 内部存储：依次尝试系统主存储路径与常见模拟器挂载点。 */
private fun firstOpenableInternalDir(): File? {
    val paths = linkedSetOf<String>().apply {
        Environment.getExternalStorageDirectory()?.absolutePath?.let { add(it) }
        add("/storage/emulated/0")
    }
    for (path in paths) {
        val f = File(path)
        if (FileLister.canOpenDir(f)) return f
    }
    return null
}


