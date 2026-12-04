package com.tencent.weishi.file

import android.content.Context
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.Spring
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.style.TextOverflow
import com.tencent.weishi.core.res.R
import com.tencent.weishi.core.root.RootShell
import com.tencent.weishi.designsystem.RowHeight
import com.tencent.weishi.designsystem.Space
import com.tencent.weishi.designsystem.appColors
import com.tencent.weishi.file.ui.FeedbackBus
import com.tencent.weishi.file.ui.FeedbackKind
import com.tencent.weishi.file.ui.LocalFeedback
import com.tencent.weishi.file.ui.SwipeSelectionState
import com.tencent.weishi.file.ui.ellipsizeMiddleFileName
import com.tencent.weishi.file.ui.fileRowSwipe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs

/** 父目录占位行的展示名。 */
internal const val PARENT_ENTRY_LABEL = ".."

/** 文件名正文字号（sp）：中段省略按它换算可用宽度，改字号这里一起改。 */
private const val NAME_FONT_SP = 15f

/**
 * 过滤掉父目录占位行（".."），只留真正可参与多选的条目。
 *
 * 为什么必须过滤：占位行的 [ListedItem.file] 指向当前目录的**父目录**本身，
 * 一旦它混进 vm 的 selection，批量删除/移动/压缩就会作用到父目录整棵树
 * （在 /sdcard 之类的目录里等于一次手势删掉整张卡）。
 *
 * 为什么放在 UI 层：DualPaneViewModel 的 toggleSelect / selectRange /
 * handleItemClick 会把入参原样写进 selection，自身不做任何校验，而 VM 不在
 * 本次改动范围内，所以在这三个 VM 调用点的上游统一收口——凡是要交给 VM 的
 * 「列表」都先过本函数，凡是要交给 VM 的「单个 entry」都先用
 * [isSelectableEntry] 判一次。
 *
 * 配套注意：过滤后的列表比 displayedItems 短，LazyColumn 的 rowIndex 与可选项
 * 索引**不再相等**，滑选的 anchorIndex / rowsMoved 必须基于过滤后的列表重算，
 * 否则会选中相邻的错误行。
 */
internal fun List<ListedItem>.selectableForSelection(): List<ListedItem> =
    SelectionRules.selectable(this)

/** 该条目是否允许参与多选与批量操作：父目录占位行永远不允许。 */
internal fun ListedItem.isSelectableEntry(): Boolean = SelectionRules.isSelectable(this)

// 滑选手势已抽到 com.tencent.weishi.file.ui.fileRowSwipe（B6）：
// 轴判定 / 左右双向 / 真实行索引全在那里面，本文件只负责接线与行外观。

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun FilePane(
    paneIndex: Int,
    vm: DualPaneViewModel,
    /** 本栏当前目录。只用于渲染（".." 行、空态判断）；换目录一律走 vm.navigateTo / vm.goUp */
    dir: File,
    items: List<ListedItem>,
    listLoading: Boolean = false,
    /** 过滤后无命中时的空态提示；null 表示不显示（未过滤） */
    emptyHint: String? = null,
    /** 空态第二行（趣味句，次要色小字）；只做补充，不替代 [emptyHint] */
    emptySubHint: String? = null,
    listState: LazyListState,
    paneDivider: Color,
    onActivate: () -> Unit,
    onOpenFile: (File) -> Unit,
    onEditTextFile: (File) -> Unit,
    onRequestRename: (File) -> Unit,
    onRequestProps: (File) -> Unit,
    onRefresh: () -> Unit,
    onCompressFiles: (List<File>) -> Unit,
    onExtractArchive: (File) -> Unit,
    onTransferToOther: (File, Boolean) -> Unit,
    /** 删除必须先弹确认框：这里只上报待删列表，真正删除由调用方执行 */
    onRequestDelete: (List<File>) -> Unit = {},
    /** 移动（含批量）先弹确认框：这里只上报待移动列表 */
    onRequestMove: (List<File>) -> Unit = {},
    onRequestRunScript: (File) -> Unit,
    /** 详情模式：文件名多行显示（只影响行高与换行，不影响滑选手势）。默认单行固定行高。 */
    detailMode: Boolean = false,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val feedback = LocalFeedback.current
    val selection = vm.selection(paneIndex)
    val isActive = vm.activePane == paneIndex
    // P2-b：深浅切换只在 MiniDualFileTheme 里发生，组件只读语义令牌
    val c = MaterialTheme.appColors
    val titleColor = c.textPrimary
    val fgSub = c.textSecondary
    val paneCol = c.paneBackground
    val accentCol = c.accent
    val selectedOverlay = c.hover
    val rowDivider = c.outlineVariant

    val displayedItems = remember(dir, items) {
        val p = dir.parentFile
        if (p != null && FileLister.canOpenDir(p)) {
            listOf(
                ListedItem(
                    file = p,
                    isDirectory = true,
                    sizeBytes = 0L,
                    modifiedMs = p.lastModified().coerceAtLeast(0L),
                    permissionDisplay = null,
                    displayName = PARENT_ENTRY_LABEL
                )
            ) + items
        } else {
            items
        }
    }

    // ── P0 防御（UI 侧收口）：可多选条目 + 路径→可选项索引 ──
    // 1) selectableItems 是去掉 ".." 之后的列表，所有交给 vm.toggleSelect /
    //    vm.selectRange / vm.handleItemClick 的列表都用它；
    // 2) selectableIndexByPath 把「行」映射到「可选项索引」，滑选的 anchorIndex
    //    与 handleItemClick 的 clickedIndex 都取这里的值，避免 ".." 行让索引偏移一位；
    // 3) ".." 行不会出现在映射里（值为 null），各处据此直接跳过选择逻辑，
    //    但它在 displayedItems 里仍然存在，点击照样能进入父目录。
    val selectableItems = remember(displayedItems) { displayedItems.selectableForSelection() }
    val selectableIndexByPath = remember(selectableItems) {
        HashMap<String, Int>(selectableItems.size * 2 + 1).apply {
            selectableItems.forEachIndexed { index, item -> put(item.file.absolutePath, index) }
        }
    }

    // B6：滑选状态（每栏一个）。rowIndex → 可选项索引 的映射在这里收口，
    // 手势层拿到的 anchor / target 永远是「可选项索引」，与 ".." 行无关。
    val swipeState = remember(listState, selectableIndexByPath) {
        SwipeSelectionState(listState) { rowIndex ->
            displayedItems.getOrNull(rowIndex)?.let { selectableIndexByPath[it.file.absolutePath] }
        }
    }

    var browseZip by remember { mutableStateOf<File?>(null) }

    LaunchedEffect(dir.absolutePath) {
        browseZip = null
        // 换目录时手势锚点必须丢弃，否则上一目录的区间会套到新目录的同名行上
        swipeState.reset()
    }

    val paneBackdrop = remember(isActive, paneCol, c.inactivePaneTint) {
        if (isActive) {
            // 活动栏：正常亮度
            paneCol
        } else {
            // 非活动栏：1 档微差底色（状态由活动栏顶边 accent 承担，不再整栏压暗）
            c.inactivePaneTint
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .pointerInput(paneIndex) {
                // 捕获所有触摸事件（点击、滑动、拖拽等）来激活栏位
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        // 只要有触摸按下事件就激活
                        if (event.changes.any { it.pressed }) {
                            onActivate()
                        }
                    }
                }
            }
            .background(paneBackdrop)
            .padding(vertical = 0.dp)
    ) {
        HorizontalDivider(color = paneDivider, thickness = 0.5.dp)
        if (browseZip == null && listLoading) {
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth(),
                color = accentCol,
                trackColor = Color.Transparent
            )
            // 加载副文案只做第二行：进度条本身仍然是唯一的功能信息
            if (items.isEmpty()) {
                Text(
                    text = stringResource(R.string.loading_list_sub),
                    style = MaterialTheme.typography.labelSmall,
                    color = fgSub,
                    modifier = Modifier.padding(start = 16.dp, top = 6.dp, bottom = 2.dp)
                )
            }
        }
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            val zipBrowsing = browseZip
            if (zipBrowsing != null) {
                ArchiveBrowserPane(
                    zipFile = zipBrowsing,
                    paneIndex = paneIndex,
                    vm = vm,
                    extractToDir = dir,
                    paneDivider = paneDivider,
                    onDismiss = { browseZip = null },
                    onTransferred = onRefresh,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
            LazyColumn(
                state = listState,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 4.dp),
                // 性能优化：启用项目动画
                userScrollEnabled = true
            ) {
                itemsIndexed(
                    items = displayedItems,
                    key = { index, it -> "${index}_${it.file.absolutePath}" }
                ) { rowIndex, entry ->
                    // 流畅的进入动画
                    val animatedAlpha by animateFloatAsState(
                        targetValue = 1f,
                        animationSpec = spring(
                            dampingRatio = Spring.DampingRatioMediumBouncy,
                            stiffness = Spring.StiffnessLow
                        ),
                        label = "itemAlpha"
                    )
                    
                    var menuOpen by remember(entry.file.path, entry.displayName) { mutableStateOf(false) }

                    // 按压缩放动画（按压态由滑选手势的拖拽状态驱动）
                    val animatedScale by animateFloatAsState(
                        targetValue = if (swipeState.draggingRow == rowIndex) 0.97f else 1f,
                        animationSpec = spring(
                            dampingRatio = Spring.DampingRatioMediumBouncy,
                            stiffness = Spring.StiffnessHigh
                        ),
                        label = "itemScale"
                    )

                    val selected = vm.isSelected(paneIndex, entry.file)
                    // 该行在「可选项列表」中的索引；null 表示这是 ".." 占位行（不参与多选）
                    val selectableIndex = selectableIndexByPath[entry.file.absolutePath]
                    val (painter, typeTint) = FileTypeIcon.painterFor(entry)
                    val rawName = entry.displayName ?: entry.file.name
                    val timeStr = FileIoUtils.formatDisplayTime(entry.modifiedMs)
                    val sizeStr = FileIoUtils.formatListSize(entry.sizeBytes, entry.isDirectory)
                    val metaLine = buildString {
                        append(timeStr)
                        if (!entry.isDirectory && sizeStr.isNotEmpty()) {
                            append("  ")
                            append(sizeStr)
                        }
                        entry.permissionDisplay?.let { perm ->
                            append("  ")
                            append(perm)
                        }
                    }
                    
                    // 滑选跟手动画：位移由 SwipeSelectionState 统一持有，同一时刻只有一行在拖。
                    // 旧实现按「左滑阈值 48dp / 角度 25°」自定义了一套判定，右滑直接不命中；
                    // B6 之后判定全在 Modifier.fileRowSwipe 里，这里只管视觉。
                    val dragging = swipeState.draggingRow == rowIndex
                    val backgroundColor = when {
                        dragging -> selectedOverlay
                        selected -> c.selectedContainer
                        else -> Color.Transparent
                    }

                    val offsetX by animateFloatAsState(
                        targetValue = if (dragging) swipeState.dragOffsetX else 0f,
                        animationSpec = spring(
                            dampingRatio = Spring.DampingRatioMediumBouncy,
                            stiffness = Spring.StiffnessLow
                        ),
                        label = "swipeOffset"
                    )

                    // 选中指示器透明度：左右滑都亮（判据是绝对值，不分正负）
                    val indicatorAlpha = if (abs(offsetX) > 12f) 0.6f else 0f

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .animateItem(
                                fadeInSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium),
                                fadeOutSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium),
                                placementSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium)
                            )
                            .background(
                                color = if (selected) c.selectedContainer else Color.Transparent,
                                shape = RoundedCornerShape(8.dp)
                            )
                    ) {
                        // 选中指示：左右滑都在滑动反方向的一侧露出（判据是绝对值）
                        if (abs(offsetX) > 12f) {
                            Box(
                                modifier = Modifier
                                    .align(if (offsetX < 0f) Alignment.CenterEnd else Alignment.CenterStart)
                                    .padding(horizontal = 16.dp)
                                    .alpha(indicatorAlpha)
                            ) {
                                Text(
                                    text = "\u2713",
                                    color = accentCol,
                                    fontSize = 20.sp
                                )
                            }
                        }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .alpha(animatedAlpha)
                            .scale(animatedScale)
                            .graphicsLayer { translationX = offsetX }
                            .background(
                                color = backgroundColor,
                                shape = RoundedCornerShape(8.dp)
                            )
                            // B6：手势全在 Modifier 里，左右滑都命中；anchor/target 均为可选项索引
                            .fileRowSwipe(
                                state = swipeState,
                                index = rowIndex,
                                onSwipeStart = { anchor ->
                                    onActivate()
                                    // 普通模式 = 切换本行；连选模式 = 记起点/收区间（B5）
                                    vm.onSwipeSelectionCommitted(
                                        paneIndex,
                                        entry.file,
                                        selectableItems,
                                        anchor
                                    )
                                }
                            ) { anchor, target ->
                                // 连选第一笔不扩展区间；普通模式保持原 selectRange
                                vm.onSwipeSelectionDrag(paneIndex, selectableItems, anchor, target)
                            }
                            .combinedClickable(
                                onClick = {
                                    onActivate()
                                    // P0 防御：父目录占位行（".."）只负责「进入上级」，
                                    // 永远不进选择逻辑——否则批量删除/移动/压缩会作用到父目录整棵树。
                                    if (!entry.isSelectableEntry()) {
                                        // ".." 行 = 返回上级：落点由文件系统父目录算出，不读历史栈
                                        vm.goUp(paneIndex)
                                    } else if (selected) {
                                        // 已选中 → 仅取消该项
                                        vm.toggleSelect(paneIndex, entry.file)
                                        if (selection.isEmpty()) vm.clearSelection(paneIndex)
                                    } else if (selection.isNotEmpty()) {
                                        // 已有选中项 → 范围选中（列表与索引都基于可选项）
                                        vm.handleItemClick(
                                            paneIndex,
                                            entry.file,
                                            selectableItems,
                                            selectableIndex ?: 0
                                        )
                                    } else {
                                        // 无选中 → 正常打开文件/目录
                                        when {
                                            !entry.isDirectory &&
                                                isApkFileName(entry.file.name) -> {
                                                try {
                                                    IntentOpen.tryInstallApkDirect(context, entry.file)
                                                } catch (_: Exception) {
                                                    feedback.error(context.getString(R.string.error_generic))
                                                }
                                            }
                                            !entry.isDirectory &&
                                                entry.file.extension.equals("sh", ignoreCase = true) -> {
                                                onRequestRunScript(entry.file)
                                            }
                                            entry.isDirectory -> vm.navigateTo(paneIndex, entry.file)
                                            !entry.isDirectory &&
                                                ArchiveUtils.isArchive(entry.file) -> {
                                                browseZip = entry.file
                                            }
                                            else -> onOpenFile(entry.file)
                                        }
                                    }
                                },
                                onLongClick = {
                                    onActivate()
                                    // 同一根因的残留：长按菜单里有删除/压缩/移动，
                                    // 对 ".." 打开菜单等于给了「删掉父目录」的入口，故不弹出。
                                    if (entry.isSelectableEntry()) menuOpen = true
                                }
                            )
                            // B6：行高固定（RowHeight 令牌）。滑选区间按真实行索引算，
                            // 行高必须可预算；要多看文件名走「详情模式」，不靠行高浮动。
                            .then(
                                if (detailMode) Modifier.heightIn(min = RowHeight)
                                else Modifier.height(RowHeight)
                            )
                            .padding(horizontal = Space.x2),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            painter = painter,
                            contentDescription = null,
                            tint = typeTint ?: accentCol,
                            modifier = Modifier
                                .size(40.dp)
                                .padding(end = 10.dp)
                        )
                        // 按可用宽度算省略预算：双栏窄屏也保留扩展名（尾部），
                        // 详情模式下不省略，直接换行显示完整名。
                        BoxWithConstraints(
                            modifier = Modifier
                                .weight(1f)
                                .padding(end = 4.dp)
                        ) {
                            val unitPx = with(LocalDensity.current) {
                                (0.5f * NAME_FONT_SP).sp.toPx()
                            }
                            val nameBudget = (constraints.maxWidth / unitPx)
                                .toInt()
                                .coerceIn(8, 64)
                            Column(modifier = Modifier.fillMaxWidth()) {
                                Text(
                                    text = if (detailMode) rawName else ellipsizeMiddleFileName(rawName, nameBudget),
                                    color = titleColor,
                                    fontSize = 15.sp,
                                    lineHeight = 19.sp,
                                    // 单行固定行高（默认）+ 中段省略；详情模式才放开行数
                                    maxLines = if (detailMode) 3 else 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Text(
                                    text = metaLine,
                                    color = fgSub,
                                    fontSize = 12.sp,
                                    lineHeight = 15.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            // 如果有选中的文件，显示批量操作菜单
                            if (selection.isNotEmpty()) {
                                Text(
                                    text = stringResource(R.string.archive_selection_count, selection.size),
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                                    fontSize = 12.sp,
                                    color = accentCol
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.menu_copy_to_other)) },
                                    onClick = {
                                        menuOpen = false
                                        // 批量复制选中的文件
                                        val otherPane = if (paneIndex == 0) 1 else 0
                                        val dst = vm.dirOf(otherPane)
                                        var allSuccess = true
                                        for (file in selection) {
                                            val ok = RootAwareFileOps.copyRecursive(file, dst)
                                            if (!ok) allSuccess = false
                                        }
                                        if (allSuccess) {
                                            feedback.success(R.string.toast_copied)
                                        } else {
                                            feedback.error(R.string.error_generic)
                                        }
                                        if (allSuccess) vm.clearSelection(paneIndex)
                                        onRefresh()
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.menu_move_to_other)) },
                                    onClick = {
                                        menuOpen = false
                                        // 移动会删源文件：先进确认框，确认后由调用方执行
                                        onRequestMove(selection.toList())
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.menu_compress)) },
                                    onClick = {
                                        menuOpen = false
                                        onActivate()
                                        onCompressFiles(selection.toList())
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.menu_delete)) },
                                    onClick = {
                                        menuOpen = false
                                        // 危险操作：先弹确认框（主行只放「删几个」），不在这里直接删
                                        onRequestDelete(selection.toList())
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.archive_clear_selection)) },
                                    onClick = {
                                        menuOpen = false
                                        vm.clearSelection(paneIndex)
                                    }
                                )
                            } else {
                                // 单个文件的菜单
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.menu_open)) },
                                    onClick = {
                                        menuOpen = false
                                        onActivate()
                                        if (entry.isDirectory) vm.navigateTo(paneIndex, entry.file) else onOpenFile(entry.file)
                                    }
                                )
                                if (!entry.isDirectory) {
                                    DropdownMenuItem(
                                        text = { Text("打开方式...") },
                                        onClick = {
                                            menuOpen = false
                                            onActivate()
                                            // 显示打开方式选择器
                                            IntentOpen.tryOpenFileWithChooser(context, entry.file)
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("📤 分享") },
                                        onClick = {
                                            menuOpen = false
                                            onActivate()
                                            // 分享文件到外部应用
                                            IntentOpen.shareFile(context, entry.file)
                                        }
                                    )
                                    // APK 文件显示"安装"选项
                                    if (isApkFileName(entry.file.name)) {
                                        DropdownMenuItem(
                                            text = { Text("📦 安装") },
                                            onClick = {
                                                menuOpen = false
                                                onActivate()
                                                // 直接调用安装功能
                                                IntentOpen.tryInstallApkDirect(context, entry.file)
                                            }
                                        )
                                    }
                                }
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.menu_toggle_select)) },
                                    onClick = {
                                        menuOpen = false
                                        vm.toggleSelect(paneIndex, entry.file)
                                    }
                                )
                                if (EditableTextFiles.isProbablyEditable(entry.file)) {
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.menu_edit_inline)) },
                                        onClick = {
                                            menuOpen = false
                                            onActivate()
                                            onEditTextFile(entry.file)
                                        }
                                    )
                                }
                                if (entry.file.extension.lowercase() == "sh" && !entry.isDirectory) {
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.menu_run_script)) },
                                        onClick = {
                                            menuOpen = false
                                            onActivate()
                                            onRequestRunScript(entry.file)
                                        }
                                    )
                                }
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.menu_copy_to_other)) },
                                    onClick = {
                                        menuOpen = false
                                        onTransferToOther(entry.file, true)
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.menu_move_to_other)) },
                                    onClick = {
                                        menuOpen = false
                                        onRequestMove(listOf(entry.file))
                                    }
                                )
                                if (ArchiveUtils.isArchive(entry.file) && !entry.isDirectory) {
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.menu_browse_archive)) },
                                        onClick = {
                                            menuOpen = false
                                            onActivate()
                                            browseZip = entry.file
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.menu_extract)) },
                                        onClick = {
                                            menuOpen = false
                                            onActivate()
                                            onExtractArchive(entry.file)
                                        }
                                    )
                                }
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.menu_compress)) },
                                    onClick = {
                                        menuOpen = false
                                        onActivate()
                                        onCompressFiles(listOf(entry.file))
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.menu_delete)) },
                                    onClick = {
                                        menuOpen = false
                                        // 危险操作：先弹确认框，不在这里直接删
                                        onRequestDelete(listOf(entry.file))
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.rename)) },
                                    onClick = {
                                        menuOpen = false
                                        onRequestRename(entry.file)
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.properties)) },
                                    onClick = {
                                        menuOpen = false
                                        onRequestProps(entry.file)
                                    }
                                )
                            }
                        }
                    }
                    HorizontalDivider(color = rowDivider, thickness = 0.5.dp)
                    } // close Box wrapper
                }
            }
            // 空态：过滤 0 命中 / 真空目录，都给「主文案 + 副文案」两行
            // 主行是功能信息（空/无匹配），副行才是趣味句，绝不倒过来
            if (items.isEmpty() && !listLoading) {
                val title = emptyHint ?: stringResource(R.string.empty_folder_title)
                val sub = emptySubHint ?: if (emptyHint == null) {
                    stringResource(R.string.empty_folder_sub)
                } else {
                    null
                }
                Column(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(Space.x4),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.bodyMedium,
                        color = c.textTertiary
                    )
                    sub?.let {
                        Text(
                            text = it,
                            style = MaterialTheme.typography.labelSmall,
                            color = fgSub,
                            modifier = Modifier.padding(top = 6.dp)
                        )
                    }
                }
            }
            }
        }
    }
}

internal fun pasteTo(context: Context, vm: DualPaneViewModel, pane: Int, onDone: () -> Unit = {}) {
    if (!FileClipboard.hasContent) {
        FeedbackBus.post(context, R.string.clipboard_empty, FeedbackKind.ERROR)
        return
    }
    val dst = vm.dirOf(pane)
    val mode = FileClipboard.mode
    val files = FileClipboard.files
    var ok = true
    for (src in files) {
        ok = when (mode) {
            FileClipboard.Mode.COPY -> RootAwareFileOps.copyRecursive(src, dst)
            FileClipboard.Mode.CUT -> RootAwareFileOps.moveRecursive(src, dst)
            FileClipboard.Mode.NONE -> false
        } && ok
    }
    if (mode == FileClipboard.Mode.CUT && ok) {
        FileClipboard.clear()
    }
    if (ok) {
        FeedbackBus.post(
            context,
            if (mode == FileClipboard.Mode.COPY) R.string.toast_copied else R.string.toast_moved,
            FeedbackKind.SUCCESS,
        )
        onDone()
    } else {
        // 粘到只读分区（/system 等 erofs）时给出具体原因，不要只回「操作失败」
        FeedbackBus.post(
            context,
            readOnlyWriteMessage(context, dst.absolutePath, null)
                ?: context.getString(R.string.error_generic),
            FeedbackKind.ERROR,
        )
    }
}

internal fun handleOpenFile(context: Context, file: File) {
    IntentOpen.tryOpenFile(context, file)
}
