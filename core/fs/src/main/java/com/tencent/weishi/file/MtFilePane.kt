package com.tencent.weishi.file

import android.content.Context
import android.widget.Toast
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.Spring
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.style.TextOverflow
import com.tencent.weishi.core.res.R
import com.tencent.weishi.core.root.RootShell
import com.tencent.weishi.designsystem.MtDivider
import com.tencent.weishi.designsystem.MtFolderAccent
import com.tencent.weishi.designsystem.MtLightBackground
import com.tencent.weishi.designsystem.MtLightDivider
import com.tencent.weishi.designsystem.MtLightFolderAccent
import com.tencent.weishi.designsystem.MtLightOnSurface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.tencent.weishi.designsystem.MtLightSecondary
import com.tencent.weishi.designsystem.MtPaneBackground
import com.tencent.weishi.designsystem.MtSelectedOverlay
import com.tencent.weishi.designsystem.MtTextPrimary
import com.tencent.weishi.designsystem.MtTextSecondary
import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt

/** 父目录占位行的展示名。 */
internal const val PARENT_ENTRY_LABEL = ".."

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
internal fun List<ListedItem>.selectableForSelection(): List<ListedItem> {
    if (none { it.displayName == PARENT_ENTRY_LABEL }) return this
    return filterNot { it.displayName == PARENT_ENTRY_LABEL }
}

/** 该条目是否允许参与多选与批量操作：父目录占位行永远不允许。 */
internal fun ListedItem.isSelectableEntry(): Boolean = displayName != PARENT_ENTRY_LABEL

/**
 * 左滑选中手势配置
 *
 * 阈值设计思路：
 * - [SWIPE_THRESHOLD_PX] 远大于系统 touchSlop（~8dp），防止纵向滚动时微小水平抖动误触发
 * - [ANGLE_THRESHOLD_COS] 要求手势方向与纯水平夹角 < ~25°，纵向滚动中的斜向漂移不会触发
 */
private object SwipeToSelectConfig {
    /** 左滑触发选中的最小水平距离 (dp) — 约为系统 touchSlop 的 4 倍 */
    const val SWIPE_THRESHOLD_DP = 48f

    /** 选中锁定偏移量 (dp) — 行左滑到此位置后保持 */
    const val SELECTED_OFFSET_DP = 80f

    /**
     * 角度阈值的 cos 值：手势方向与纯水平方向的夹角必须小于 arccos(此值) ≈ 25°
     * 即 |dy/dx| < tan(25°) ≈ 0.47，确保纵向滚动不被误判为左滑
     */
    const val ANGLE_THRESHOLD_COS = 0.906f  // cos(25°)
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun FilePane(
    paneIndex: Int,
    vm: DualPaneViewModel,
    currentDir: File,
    items: List<ListedItem>,
    listLoading: Boolean = false,
    listState: LazyListState,
    darkTheme: Boolean,
    paneDivider: Color,
    onActivate: () -> Unit,
    onChangeDir: (File) -> Unit,
    onOpenFile: (File) -> Unit,
    onEditTextFile: (File) -> Unit,
    onRequestRename: (File) -> Unit,
    onRequestProps: (File) -> Unit,
    onRefresh: () -> Unit,
    onCompressFiles: (List<File>) -> Unit,
    onExtractArchive: (File) -> Unit,
    onTransferToOther: (File, Boolean) -> Unit,
    onRequestRunScript: (File) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val selection = vm.selection(paneIndex)
    val isActive = vm.activePane == paneIndex
    val titleColor = if (darkTheme) MtTextPrimary else MtLightOnSurface
    val fgSub = if (darkTheme) MtTextSecondary else MtLightSecondary
    val paneCol = if (darkTheme) MtPaneBackground else MtLightBackground
    val accentCol = if (darkTheme) MtFolderAccent else MtLightFolderAccent
    val selectedOverlay = if (darkTheme) MtSelectedOverlay else MtLightFolderAccent.copy(alpha = 0.25f)
    val rowDivider = if (darkTheme) MtDivider.copy(alpha = 0.35f) else MtLightDivider.copy(alpha = 0.6f)

    val displayedItems = remember(currentDir, items) {
        val p = currentDir.parentFile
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

    var browseZip by remember { mutableStateOf<File?>(null) }

    LaunchedEffect(currentDir.absolutePath) {
        browseZip = null
    }

    val paneBackdrop = remember(isActive, darkTheme, paneCol) {
        if (isActive) {
            // 活动栏：正常亮度
            paneCol
        } else {
            // 非活动栏：变暗
            if (darkTheme) {
                Color(0xFF1A1A1A) // 深色主题下更暗
            } else {
                Color(0xFFD0D0D0) // 浅色主题下变灰
            }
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
                    extractToDir = currentDir,
                    darkTheme = darkTheme,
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
                    var isPressed by remember(entry.file.path, entry.displayName) { mutableStateOf(false) }
                    
                    // 按压缩放动画
                    val animatedScale by animateFloatAsState(
                        targetValue = if (isPressed) 0.97f else 1f,
                        animationSpec = spring(
                            dampingRatio = Spring.DampingRatioMediumBouncy,
                            stiffness = Spring.StiffnessHigh
                        ),
                        label = "itemScale"
                    )
                    
                    val selected = selection.contains(entry.file)
                    // 该行在「可选项列表」中的索引；null 表示这是 ".." 占位行（不参与多选）
                    val selectableIndex = selectableIndexByPath[entry.file.absolutePath]
                    val (painter, typeTint) = FileTypeIcon.painterFor(entry)
                    val nameLine = entry.displayName ?: entry.file.name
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
                    
                    // 计算背景色：按压态 > 选中态 > 透明
                    val backgroundColor = when {
                        isPressed -> selectedOverlay.copy(alpha = if (darkTheme) 0.6f else 0.3f)
                        selected -> accentCol.copy(alpha = if (darkTheme) 0.18f else 0.15f)
                        else -> Color.Transparent
                    }

                    // 左滑跟手动画
                    var dragOffsetX by remember { mutableStateOf(0f) }
                    var swipeTarget by remember { mutableStateOf(0f) }
                    var isDragging by remember { mutableStateOf(false) }
                    val swipeThresholdPx = with(LocalDensity.current) { SwipeToSelectConfig.SWIPE_THRESHOLD_DP.dp.toPx() }
                    val selectedOffsetPx = with(LocalDensity.current) { SwipeToSelectConfig.SELECTED_OFFSET_DP.dp.toPx() }
                    val fallbackRowStridePx = with(LocalDensity.current) { 60.dp.toPx() }

                    // 释放后由 Compose 驱动的弹性动画
                    val animatedSwipe by animateFloatAsState(
                        targetValue = swipeTarget,
                        animationSpec = spring(
                            dampingRatio = Spring.DampingRatioMediumBouncy,
                            stiffness = Spring.StiffnessLow
                        ),
                        label = "swipeOffset"
                    )
                    // 拖拽时直接跟手，释放后用动画值
                    val offsetX = if (isDragging) dragOffsetX else animatedSwipe

                    // 选中指示器透明度
                    val indicatorAlpha = remember(offsetX) {
                        (abs(offsetX) / swipeThresholdPx).coerceIn(0f, 1f) * 0.6f
                    }

                    // 选中状态变化时强制归位（防止残留偏移）
                    LaunchedEffect(selected) {
                        swipeTarget = 0f
                        dragOffsetX = 0f
                    }

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .animateItem(
                                fadeInSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium),
                                fadeOutSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium),
                                placementSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMedium)
                            )
                            .background(
                                color = if (selected) accentCol.copy(alpha = if (darkTheme) 0.18f else 0.15f) else Color.Transparent,
                                shape = RoundedCornerShape(8.dp)
                            )
                    ) {
                        // 选中指示器：左滑时在右侧露出
                        if (offsetX < -4f) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.CenterEnd)
                                    .padding(end = 16.dp)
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
                            .pointerInput(paneIndex, rowIndex, selectableIndex) {
                                val slop = viewConfiguration.touchSlop
                                awaitEachGesture {
                                    val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                                    isPressed = true
                                    isDragging = false
                                    var committed = false
                                    var released = false
                                    // 锚点必须是「可选项索引」而不是 rowIndex：displayedItems
                                    // 头部多了 ".." 占位行，两者会差一位，直接拿 rowIndex 会
                                    // 选中相邻的错误条目。null 表示本行是 ".."，禁止滑选。
                                    val anchorIndex = selectableIndex

                                    // 估算行高（用于连续多选时计算手指所在行）
                                    val rowStride = run {
                                        val vis = listState.layoutInfo.visibleItemsInfo
                                        if (vis.size >= 2) {
                                            (vis.last().offset - vis.first().offset).toFloat() / (vis.size - 1)
                                        } else {
                                            fallbackRowStridePx
                                        }
                                    }

                                    while (true) {
                                        val event = awaitPointerEvent(pass = PointerEventPass.Initial)
                                        val change = event.changes.firstOrNull() ?: break
                                        if (!change.pressed) { released = true; break }

                                        val dx = change.position.x - down.position.x
                                        val dy = change.position.y - down.position.y
                                        val absDx = abs(dx)
                                        val absDy = abs(dy)
                                        val distance = sqrt(dx * dx + dy * dy)

                                        if (!committed && distance > slop * 2f) {
                                            val cosAngle = if (distance > 0f) absDx / distance else 0f
                                            if (cosAngle >= SwipeToSelectConfig.ANGLE_THRESHOLD_COS && dx < -swipeThresholdPx) {
                                                // P0 防御：父目录占位行不参与滑选，整段手势直接作废
                                                // （".." 的 file 指向父目录，被选中后批量删除会误删父目录）。
                                                if (anchorIndex == null) break
                                                committed = true
                                                isDragging = true
                                                onActivate()
                                                vm.toggleSelect(paneIndex, entry.file)
                                                dragOffsetX = dx
                                                change.consume()
                                                continue
                                            } else if (cosAngle < SwipeToSelectConfig.ANGLE_THRESHOLD_COS && absDy > slop) {
                                                break
                                            }
                                        }

                                        if (committed) {
                                            isDragging = true
                                            dragOffsetX = dx
                                            change.consume()

                                            // ── 连续滑动多选：上下滑动选中路径范围内全部条目 ──
                                            // 范围必须落在「可选项列表」上：列表与索引都换成过滤后的
                                            // 版本，".." 才不会因为行号偏移被选中（P0 误删根因）。
                                            val anchor = anchorIndex
                                            if (anchor != null && absDy > slop && rowStride > 0f) {
                                                val rowsMoved = (dy / rowStride).toInt()
                                                val targetIndex = (anchor + rowsMoved)
                                                    .coerceIn(0, selectableItems.size - 1)
                                                vm.selectRange(paneIndex, selectableItems, anchor, targetIndex)
                                            }
                                        }
                                    }

                                    isPressed = false
                                    isDragging = false
                                    swipeTarget = 0f
                                }
                            }
                            .combinedClickable(
                                onClick = {
                                    onActivate()
                                    // P0 防御：父目录占位行（".."）只负责「进入上级」，
                                    // 永远不进选择逻辑——否则批量删除/移动/压缩会作用到父目录整棵树。
                                    if (!entry.isSelectableEntry()) {
                                        onChangeDir(entry.file)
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
                                                    Toast.makeText(context, context.getString(R.string.error_generic), Toast.LENGTH_SHORT).show()
                                                }
                                            }
                                            !entry.isDirectory &&
                                                entry.file.extension.equals("sh", ignoreCase = true) -> {
                                                onRequestRunScript(entry.file)
                                            }
                                            entry.isDirectory -> onChangeDir(entry.file)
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
                            .padding(horizontal = 8.dp, vertical = 10.dp),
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
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .padding(end = 4.dp)
                        ) {
                            Text(
                                text = nameLine,
                                color = titleColor,
                                fontSize = 15.sp,
                                lineHeight = 19.sp,
                                maxLines = 6,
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
                        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                            // 如果有选中的文件，显示批量操作菜单
                            if (selection.isNotEmpty()) {
                                Text(
                                    text = "已选中 ${selection.size} 项",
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
                                        val dst = vm.currentDir(otherPane)
                                        var allSuccess = true
                                        for (file in selection) {
                                            val ok = RootAwareFileOps.copyRecursive(file, dst)
                                            if (!ok) allSuccess = false
                                        }
                                        Toast.makeText(
                                            context,
                                            if (allSuccess) R.string.done else R.string.error_generic,
                                            Toast.LENGTH_SHORT
                                        ).show()
                                        if (allSuccess) vm.clearSelection(paneIndex)
                                        onRefresh()
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.menu_move_to_other)) },
                                    onClick = {
                                        menuOpen = false
                                        // 批量移动选中的文件
                                        val otherPane = if (paneIndex == 0) 1 else 0
                                        val dst = vm.currentDir(otherPane)
                                        var allSuccess = true
                                        for (file in selection) {
                                            val ok = RootAwareFileOps.moveRecursive(file, dst)
                                            if (!ok) allSuccess = false
                                        }
                                        Toast.makeText(
                                            context,
                                            if (allSuccess) R.string.done else R.string.error_generic,
                                            Toast.LENGTH_SHORT
                                        ).show()
                                        if (allSuccess) vm.clearSelection(paneIndex)
                                        onRefresh()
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
                                        val filesToDelete = selection.toList()
                                        val fileCount = filesToDelete.size
                                        Toast.makeText(context, "正在删除 $fileCount 个文件...", Toast.LENGTH_SHORT).show()
                                        
                                        // 异步删除，避免阻塞主线程
                                        coroutineScope.launch(Dispatchers.IO) {
                                            var successCount = 0
                                            var failCount = 0
                                            for (file in filesToDelete) {
                                                val ok = RootAwareFileOps.deleteRecursive(file)
                                                if (ok) successCount++ else failCount++
                                            }
                                            withContext(Dispatchers.Main) {
                                                vm.clearSelection(paneIndex)
                                                onRefresh()
                                                val msg = if (failCount == 0) {
                                                    "已删除 $successCount 个文件"
                                                } else {
                                                    "成功: $successCount, 失败: $failCount"
                                                }
                                                Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                                            }
                                        }
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text("取消选择") },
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
                                        if (entry.isDirectory) onChangeDir(entry.file) else onOpenFile(entry.file)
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
                                        onTransferToOther(entry.file, false)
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
                                        val fileToDelete = entry.file
                                        Toast.makeText(context, "正在删除...", Toast.LENGTH_SHORT).show()
                                        
                                        // 异步删除
                                        coroutineScope.launch(Dispatchers.IO) {
                                            val ok = RootAwareFileOps.deleteRecursive(fileToDelete)
                                            withContext(Dispatchers.Main) {
                                                vm.clearSelection(paneIndex)
                                                onRefresh()
                                                Toast.makeText(
                                                    context,
                                                    if (ok) R.string.done else R.string.error_generic,
                                                    Toast.LENGTH_SHORT
                                                ).show()
                                            }
                                        }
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
            }
        }
    }
}

internal fun pasteTo(context: Context, vm: DualPaneViewModel, pane: Int, onDone: () -> Unit = {}) {
    if (!FileClipboard.hasContent) {
        Toast.makeText(context, R.string.clipboard_empty, Toast.LENGTH_SHORT).show()
        return
    }
    val dst = vm.currentDir(pane)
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
        Toast.makeText(context, R.string.done, Toast.LENGTH_SHORT).show()
        onDone()
    } else {
        Toast.makeText(context, R.string.error_generic, Toast.LENGTH_SHORT).show()
    }
}

internal fun handleOpenFile(context: Context, file: File) {
    IntentOpen.tryOpenFile(context, file)
}
