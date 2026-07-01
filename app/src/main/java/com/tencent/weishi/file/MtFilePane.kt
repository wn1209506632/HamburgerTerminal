package com.tencent.weishi.file

import android.content.Context
import android.widget.Toast
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.Spring
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tencent.weishi.R
import com.tencent.weishi.root.RootShell
import com.tencent.weishi.ui.theme.MtDivider
import com.tencent.weishi.ui.theme.MtFolderAccent
import com.tencent.weishi.ui.theme.MtLightBackground
import com.tencent.weishi.ui.theme.MtLightDivider
import com.tencent.weishi.ui.theme.MtLightOnSurface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.tencent.weishi.ui.theme.MtLightSecondary
import com.tencent.weishi.ui.theme.MtPaneBackground
import com.tencent.weishi.ui.theme.MtSelectedOverlay
import com.tencent.weishi.ui.theme.MtTextPrimary
import com.tencent.weishi.ui.theme.MtTextSecondary
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.abs
import kotlin.math.roundToInt

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun FilePane(
    paneIndex: Int,
    vm: DualPaneViewModel,
    currentDir: File,
    items: List<ListedItem>,
    listLoading: Boolean = false,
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
    val density = LocalDensity.current
    val selection = vm.selection(paneIndex)
    val isActive = vm.activePane == paneIndex
    val titleColor = if (darkTheme) MtTextPrimary else MtLightOnSurface
    val fgSub = if (darkTheme) MtTextSecondary else MtLightSecondary
    val paneCol = if (darkTheme) MtPaneBackground else MtLightBackground
    val rowDivider = if (darkTheme) MtDivider.copy(alpha = 0.35f) else MtLightDivider.copy(alpha = 0.6f)

    val swipePx = remember(density) { with(density) { 52.dp.toPx() } }
    val rowStridePx = remember(density) { with(density) { 56.dp.toPx() }.coerceAtLeast(40f) }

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
                    displayName = ".."
                )
            ) + items
        } else {
            items
        }
    }

    val listState = rememberLazyListState()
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
                color = MtFolderAccent,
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
                    
                    val interactionSource = remember(entry.file.path, entry.displayName) {
                        MutableInteractionSource()
                    }
                    val selected = selection.contains(entry.file)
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
                        isPressed -> MtSelectedOverlay.copy(alpha = if (darkTheme) 0.6f else 0.3f)
                        selected -> Color(0xFF4EC9B0).copy(alpha = if (darkTheme) 0.4f else 0.3f) // 蓝绿色选中高亮
                        else -> Color.Transparent
                    }
                    
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .alpha(animatedAlpha)
                            .scale(animatedScale)
                            .animateItem(
                                fadeInSpec = spring(
                                    dampingRatio = Spring.DampingRatioMediumBouncy,
                                    stiffness = Spring.StiffnessMedium
                                ),
                                fadeOutSpec = spring(
                                    dampingRatio = Spring.DampingRatioMediumBouncy,
                                    stiffness = Spring.StiffnessMedium
                                ),
                                placementSpec = spring(
                                    dampingRatio = Spring.DampingRatioMediumBouncy,
                                    stiffness = Spring.StiffnessMedium
                                )
                            )
                            .background(backgroundColor)
                            .pointerInput(entry.file.path) {
                                detectTapGestures(
                                    onPress = {
                                        isPressed = true
                                        val released = tryAwaitRelease()
                                        isPressed = false
                                        if (released) {
                                            // 正常点击
                                        }
                                    }
                                )
                            }
                            .combinedClickable(
                                interactionSource = interactionSource,
                                indication = LocalIndication.current,
                                onClick = {
                                    onActivate()
                                    if (selection.isNotEmpty()) {
                                        vm.toggleSelect(paneIndex, entry.file)
                                    } else {
                                        when {
                                            !entry.isDirectory &&
                                                entry.file.extension.equals("apk", ignoreCase = true) -> {
                                                try {
                                                    IntentOpen.tryInstallApkDirect(context, entry.file)
                                                } catch (e: Exception) {
                                                    Toast.makeText(
                                                        context,
                                                        context.getString(R.string.error_generic),
                                                        Toast.LENGTH_SHORT
                                                    ).show()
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
                                    menuOpen = true
                                }
                            )
                            .pointerInput(rowIndex, displayedItems.size, swipePx, rowStridePx) {
                                var accX = 0f
                                var startY = 0f
                                var committed = false
                                var totalYAfterSwipe = 0f

                                detectHorizontalDragGestures(
                                    onDragStart = { start ->
                                        accX = 0f
                                        startY = start.y
                                        committed = false
                                        totalYAfterSwipe = 0f
                                    },
                                    onHorizontalDrag = { change, dragAmount ->
                                        // 只关心“水平左滑接管”，纵向拖动用于扩展范围。
                                        // detectHorizontalDragGestures 的 dragAmount 是 Float（水平增量）。
                                        accX += dragAmount
                                        totalYAfterSwipe = change.position.y - startY

                                        if (!committed) {
                                            if (accX < -swipePx) {
                                                committed = true
                                                onActivate()
                                                vm.selectIndexRangeInclusive(
                                                    paneIndex,
                                                    displayedItems,
                                                    rowIndex,
                                                    rowIndex
                                                )
                                                totalYAfterSwipe = 0f
                                                change.consume()
                                            }
                                        } else {
                                            change.consume()
                                            // 行高在不同文件名/字体下会波动：用更敏感的分母让“轻微上下拖动”也能触发范围更新。
                                            val denom = rowStridePx * 0.7f
                                            val deltaRows = (totalYAfterSwipe / denom).roundToInt()
                                            val endIdx = (rowIndex + deltaRows).coerceIn(displayedItems.indices)
                                            vm.selectIndexRangeInclusive(paneIndex, displayedItems, rowIndex, endIdx)
                                        }
                                    }
                                )
                            }
                            .padding(horizontal = 6.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            painter = painter,
                            contentDescription = null,
                            tint = typeTint ?: MtFolderAccent,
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
                                maxLines = 3,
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
                                    color = MtFolderAccent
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
                                    if (entry.file.extension.lowercase() == "apk") {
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
