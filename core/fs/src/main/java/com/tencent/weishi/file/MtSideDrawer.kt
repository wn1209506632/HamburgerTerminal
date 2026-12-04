package com.tencent.weishi.file

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SwipeToDismissBox
import androidx.compose.material3.SwipeToDismissBoxValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberSwipeToDismissBoxState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.tencent.weishi.core.res.R
import com.tencent.weishi.core.prefs.AppSettings
import com.tencent.weishi.designsystem.Radius
import com.tencent.weishi.designsystem.RowHeight
import com.tencent.weishi.designsystem.appColors
import com.tencent.weishi.file.ui.LocalFeedback
import androidx.core.graphics.drawable.toBitmap
import java.io.File
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// ── 主组件 ──────────────────────────────────────────────────────

/**
 * MT 管理器风格侧栏内容（由 [ModalNavigationDrawer] 承载，此处不再嵌套 Sheet）。
 */
@Composable
internal fun MtSideDrawerContent(
    settings: AppSettings,
    drawerOpen: Boolean,
    /** 底栏书签按钮的「聚焦书签分组」信号：每次自增就展开并滚到书签区 */
    focusBookmarksSignal: Int = 0,
    onDarkThemeChange: (Boolean) -> Unit,
    onOpenBookmark: (String) -> Unit,
    onNavigateInternal: () -> Unit,
    onNavigateRoot: () -> Unit,
    onSetHome: () -> Unit,
    onApkExtract: () -> Unit,
    onTerminal: () -> Unit,
    onStoragePermission: () -> Unit,
    onSettings: () -> Unit,
    onExitApp: () -> Unit,
    onNavigateToDfm: () -> Unit,
    modifier: Modifier = Modifier
) {
    // P2-b：深浅切换在 MiniDualFileTheme 里完成，侧栏只读语义令牌
    val c = MaterialTheme.appColors
    // 抽屉整体略透（0.88）保留原观感；色值由语义层按主题下发
    val drawerBg = c.paneBackground.copy(alpha = 0.88f)
    val headerBg = c.chrome.copy(alpha = 0.88f)
    var localOpen by remember { mutableStateOf(true) }
    var toolsOpen by remember { mutableStateOf(true) }
    var bookmarksOpen by remember { mutableStateOf(true) }
    var menuOpen by remember { mutableStateOf(false) }
    val drawerScroll = rememberScrollState()
    var drawerTopY by remember { mutableStateOf(0f) }
    var bookmarkHeaderY by remember { mutableStateOf(0) }

    // 书签是 prefs 里的普通列表，不是 Compose 状态：每次抽屉打开时重新读一次，
    // 这样别处（菜单「添加书签」/ 底部面板）改过之后，再拉开抽屉看到的就是最新的。
    var bookmarks by remember { mutableStateOf(settings.bookmarks()) }
    LaunchedEffect(drawerOpen) {
        if (drawerOpen) bookmarks = settings.bookmarks()
    }
    // 底栏书签按钮：展开书签分组并滚到它（等一帧布局落定，别滚到折叠时测的旧坐标）
    LaunchedEffect(drawerOpen, focusBookmarksSignal) {
        if (!drawerOpen || focusBookmarksSignal == 0) return@LaunchedEffect
        bookmarks = settings.bookmarks()
        bookmarksOpen = true
        delay(60L)
        if (bookmarks.isNotEmpty() && bookmarkHeaderY > 0) {
            drawerScroll.animateScrollTo(bookmarkHeaderY)
        }
    }
    // 右滑删除的轻确认：确认前不动数据，取消时那一行本来就已弹回原位（confirmValueChange 返回 false）
    var pendingDeleteBookmark by remember { mutableStateOf<String?>(null) }

    val internalVol = remember { StorageStats.internalVolume() }
    val rootVol = remember { StorageStats.rootVolume() }
    val context = LocalContext.current
    val feedback = LocalFeedback.current
    val appIcon = remember(context.packageName) {
        try {
            context.packageManager.getApplicationIcon(context.packageName).toBitmap(128, 128).asImageBitmap()
        } catch (_: Exception) {
            null
        }
    }

    Column(
        modifier = modifier
            .fillMaxHeight()
            .widthIn(max = 420.dp)
            .fillMaxWidth()
            .background(drawerBg)
            .onGloballyPositioned { drawerTopY = it.positionInRoot().y }
            .verticalScroll(drawerScroll)
    ) {
        // ── Header ──
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(headerBg)
                .padding(horizontal = 12.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (appIcon != null) {
                Image(
                    bitmap = appIcon,
                    contentDescription = null,
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(10.dp)),
                    contentScale = ContentScale.Crop
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(c.accent.copy(alpha = 0.15f)),
                    contentAlignment = Alignment.Center
                ) {
                    Text("App", color = c.accent, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold)
                }
            }
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text(
                    stringResource(R.string.app_name),
                    color = c.textPrimary,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Medium
                )
            }
            IconButton(onClick = {
                // 先读出目标值再写：两处都写同一个 pref，直接内联两次取反会互相踩
                val next = !settings.useDarkTheme
                settings.useDarkTheme = next
                onDarkThemeChange(next)
            }) {
                Text("\u263E", color = c.textPrimary, style = MaterialTheme.typography.titleMedium)
            }
            Box {
                IconButton(onClick = { menuOpen = true }) {
                    Icon(Icons.Default.MoreVert, contentDescription = null, tint = c.textPrimary)
                }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.action_storage)) },
                        onClick = {
                            menuOpen = false
                            onStoragePermission()
                        }
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.menu_settings)) },
                        onClick = {
                            menuOpen = false
                            onSettings()
                        }
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.menu_exit)) },
                        onClick = {
                            menuOpen = false
                            onExitApp()
                        }
                    )
                }
            }
        }

        // Header 与 body 之间的分割线
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(c.divider.copy(alpha = 0.3f))
        )

        // ── Body ──
        Column(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {

            // ── 本地 ──
            SectionHeader(
                title = stringResource(R.string.drawer_section_local),
                subtitle = stringResource(R.string.drawer_storage_group),
                expanded = localOpen,
                onToggle = { localOpen = !localOpen },
            )
            if (localOpen) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(c.paneSurface)
                ) {
                    MtStorageRow(
                        title = stringResource(R.string.drawer_root),
                        subtitle = rootVol?.let {
                            StorageStats.formatUsedAvail(it.used, it.avail)
                        } ?: "\u2014",
                        ratio = rootVol?.ratio ?: 0f,
                        circleLabel = "R",
                        onClick = onNavigateRoot,
                    )
                    MtStorageRow(
                        title = stringResource(R.string.drawer_internal_storage),
                        subtitle = internalVol?.let {
                            StorageStats.formatUsedAvail(it.used, it.avail)
                        } ?: "\u2014",
                        ratio = internalVol?.ratio ?: 0f,
                        circleLabel = "I",
                        onClick = onNavigateInternal,
                    )
                }
            }

            Spacer(Modifier.height(8.dp))

            // ── 书签（MT §3：只有添加过才显示这个分组；§6：长按拖动排序 / 右滑删除）──
            if (bookmarks.isNotEmpty()) {
                SectionHeader(
                    title = stringResource(R.string.menu_bookmarks),
                    subtitle = stringResource(R.string.drawer_bookmarks_group),
                    expanded = bookmarksOpen,
                    onToggle = { bookmarksOpen = !bookmarksOpen },
                    // 记录书签区在侧栏滚动内容里的位置：底栏书签按钮要直接滚到这里
                    modifier = Modifier.onGloballyPositioned {
                        // 屏幕坐标 + 当前滚动量 - 抽屉顶 = 滚动内容坐标（随滚动保持不变）
                        bookmarkHeaderY =
                            (drawerScroll.value + it.positionInRoot().y - drawerTopY).toInt()
                    },
                )
                if (bookmarksOpen) {
                    Text(
                        text = stringResource(R.string.bookmark_gesture_hint),
                        style = MaterialTheme.typography.labelSmall,
                        color = c.textTertiary,
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 4.dp)
                    )
                    BookmarkSection(
                        bookmarks = bookmarks,
                        onOpen = onOpenBookmark,
                        onReorder = { from, to ->
                            settings.moveBookmark(from, to)
                            bookmarks = settings.bookmarks()
                        },
                        onRequestDelete = { path -> pendingDeleteBookmark = path }
                    )
                }
                Spacer(Modifier.height(8.dp))
            }

            // ── 工具 ──
            SectionHeader(
                title = stringResource(R.string.drawer_section_tools),
                expanded = toolsOpen,
                onToggle = { toolsOpen = !toolsOpen },
            )
            if (toolsOpen) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(c.paneSurface)
                ) {
                    MtToolRow(
                        title = stringResource(R.string.drawer_apk_extract),
                        glyph = "\u25A3",
                        onClick = onApkExtract,
                    )
                    MtToolRow(
                        title = stringResource(R.string.drawer_terminal),
                        glyph = ">",
                        onClick = onTerminal,
                    )
                    MtToolRow(
                        title = "dfm\u4E0B\u53D1",
                        glyph = "D",
                        onClick = onNavigateToDfm,
                    )
                    MtToolRow(
                        title = "\u6700\u65B0\u53D1\u5E03\u5730\u5740",
                        glyph = "\uD83D\uDD17",
                        onClick = {
                            val intent = android.content.Intent(
                                android.content.Intent.ACTION_VIEW,
                                android.net.Uri.parse("https://github.com/wn1209506632/HamburgerTerminal")
                            )
                            try {
                                context.startActivity(intent)
                            } catch (e: Exception) {
                                feedback.error("\u65E0\u6CD5\u6253\u5F00\u94FE\u63A5")
                            }
                        },
                    )
                    MtToolRow(
                        title = "\u52A0\u5165QQ\u7FA4\u804A",
                        glyph = "\uD83D\uDCAC",
                        onClick = {
                            val intent = android.content.Intent(
                                android.content.Intent.ACTION_VIEW,
                                android.net.Uri.parse("https://qun.qq.com/universal-share/share?ac=1&authKey=T9UJtDnspq6p44MX1MlmwU0qpUD4bU3RKHCiJkTnbGhDX0KtMvU57uz3Rp41yExy&busi_data=eyJncm91cENvZGUiOiIxMDcyMTc5MTAzIiwidG9rZW4iOiJmb2QwSEwwbHBEaitVa3BTM2RqbTRneVoxeUMxSzJRd0M2VkREcElWMUJ3MWIxUHFPaHBlYW01ejV6anRaMlNOIiwidWluIjoiMTIwOTUwNjYzMiJ9&data=4jpd0xV_AcBstVSA-GHhFSnjjFL1HqC9-oE1RaBPfLbikEvNBWFdIEO580jxemIihn3XFuG_gnGzSms-8KqdtQ&svctype=4&tempid=h5_group_info")
                            )
                            try {
                                context.startActivity(intent)
                            } catch (e: Exception) {
                                feedback.error("\u65E0\u6CD5\u6253\u5F00\u94FE\u63A5")
                            }
                        },
                    )
                }
            }

            // 底部说明
            Spacer(Modifier.weight(1f))
            Text(
                text = "by zukiol",
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 16.dp),
                color = c.textSecondary,
                style = MaterialTheme.typography.bodySmall,
                textAlign = TextAlign.Center
            )
        }
    }

    // 右滑删除的轻确认：确认才真的移出；取消时那一行已由 confirmValueChange=false 弹回原位
    pendingDeleteBookmark?.let { path ->
        AlertDialog(
            onDismissRequest = { pendingDeleteBookmark = null },
            title = { Text(stringResource(R.string.bookmark_delete_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = File(path).name.ifEmpty { path },
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(
                        text = path,
                        style = MaterialTheme.typography.labelSmall,
                        color = c.textSecondary
                    )
                    Text(
                        text = stringResource(R.string.bookmark_delete_sub),
                        style = MaterialTheme.typography.labelSmall,
                        color = c.textTertiary
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    settings.removeBookmark(path)
                    bookmarks = settings.bookmarks()
                    pendingDeleteBookmark = null
                }) { Text(stringResource(R.string.bookmark_delete_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteBookmark = null }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }
}

// ── 书签列表：长按拖动排序 + 右滑删除 ─────────────────────────────

/**
 * 书签列表（P3-B4，MT §6）。
 *
 * 排序是**手写的**，没有引第三方库：
 *  - `detectDragGesturesAfterLongPress` 拿到手指位移；
 *  - 拖动中的槽位跟着手指走（本地列表先换位），行不会被 LazyColumn 回收；
 *  - 被拖的行用 `graphicsLayer.translationY` 补行内零头（轻微放大 1.02 + 阴影）；
 *  - 其余行由 `Modifier.animateItem()` 过渡到新位置；
 *  - 手指进入可视区上下 15% 时每帧自动滚 12dp，长列表也能拖到底；
 *  - 松手才提交一次 [onReorder]，拖动过程中不写盘。
 *
 * 行高必须是固定值（[RowHeight]）：视口坐标 ↔ 列表内容坐标的换算靠
 * `firstVisibleItemIndex * rowHeight - firstVisibleItemScrollOffset`，行高一浮动就落错格。
 */
@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun BookmarkSection(
    bookmarks: List<String>,
    onOpen: (String) -> Unit,
    onReorder: (from: Int, to: Int) -> Unit,
    onRequestDelete: (String) -> Unit
) {
    val c = MaterialTheme.appColors
    val density = LocalDensity.current
    val rowHeightPx = with(density) { RowHeight.toPx() }
    // 每帧 12dp ≈ 750dp/s，56dp 行高约 13 行/秒：够快，又不会一帧飞出边界
    val edgeScrollStepPx = with(density) { 12.dp.toPx() }
    val listState = rememberLazyListState()

    // 拖动中的本地副本：落点变了先在本地换位，松手才写盘。
    // 为什么不能只靠 translationY：长列表里原槽位滚出视口后会被 LazyColumn 回收，
    // 手势节点随之销毁，拖动直接取消。让槽位跟着手指走，行一直在组合里，
    // 才能从第 1 项一路拖到第 12 项。
    var working by remember { mutableStateOf(bookmarks) }
    var originIndex by remember { mutableStateOf(-1) }
    var draggingIndex by remember { mutableStateOf<Int?>(null) }
    var dragY by remember { mutableStateOf(0f) }   // 手指在列表视口内的 y
    var grabOffsetY by remember { mutableStateOf(0f) } // 按下点相对被拖行顶部的偏移（避免起手时行跳半格）
    var edgeDir by remember { mutableStateOf(0) }  // -1 上滚 / +1 下滚 / 0 不动
    var viewportHeightPx by remember { mutableStateOf(0) }

    val latestBookmarks by rememberUpdatedState(bookmarks)
    val latestReorder by rememberUpdatedState(onReorder)

    LaunchedEffect(bookmarks) {
        if (draggingIndex == null) working = bookmarks
    }

    fun contentTopPx(): Float =
        listState.firstVisibleItemIndex * rowHeightPx - listState.firstVisibleItemScrollOffset

    /** 手指下的行号；与拖动槽位不同就本地换位，让槽位跟着手指走。 */
    fun syncSlotToFinger() {
        val from = draggingIndex ?: return
        if (working.isEmpty()) return
        // 用「被拖行的中心」判落点，而不是指尖：指尖按在行首/行尾时不会偏一格
        val rowCenter = contentTopPx() + dragY - grabOffsetY + rowHeightPx / 2f
        val target = (rowCenter / rowHeightPx).toInt()
            .coerceIn(0, working.lastIndex)
        if (target == from) return
        val next = working.toMutableList()
        val item = next.removeAt(from)
        next.add(target, item)
        working = next
        draggingIndex = target
    }

    // 边缘自动滚屏：手指停在上下 15% 区域时每帧滚 12dp，并持续重算落点。
    // 只靠 onDrag 里的 scrollBy 不够——手指按住不动就没有新的拖动事件，列表会停住。
    LaunchedEffect(draggingIndex, edgeDir) {
        if (draggingIndex == null || edgeDir == 0) return@LaunchedEffect
        while (true) {
            listState.scrollBy(edgeDir * edgeScrollStepPx)
            syncSlotToFinger()
            if (edgeDir < 0 && !listState.canScrollBackward) break
            if (edgeDir > 0 && !listState.canScrollForward) break
            delay(16L)
        }
    }

    LazyColumn(
        state = listState,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .heightIn(max = RowHeight * 5)
            .onGloballyPositioned { viewportHeightPx = it.size.height }
    ) {
        itemsIndexed(working, key = { _, path -> path }) { index, path ->
            val isDragging = draggingIndex == index
            val dismissState = rememberSwipeToDismissBoxState(
                confirmValueChange = { value ->
                    // 右滑只负责「请求删除」：返回 false 让行弹回，确认框点「移出」才真删
                    if (value == SwipeToDismissBoxValue.StartToEnd) onRequestDelete(path)
                    false
                }
            )

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .zIndex(if (isDragging) 1f else 0f)
                    // 被拖的行位置由手指决定，不能再让 animateItem 抢着做位移动画
                    .then(if (isDragging) Modifier else Modifier.animateItem())
                    .graphicsLayer {
                        translationY = if (isDragging) {
                            // 槽位已经跟到手指所在行，这里只补行内零头（保持按下点不跳）
                            dragY - grabOffsetY -
                                (index * rowHeightPx - contentTopPx())
                        } else {
                            0f
                        }
                        val s = if (isDragging) 1.02f else 1f
                        scaleX = s
                        scaleY = s
                    }
                    // 不能用 index 当 key：本地换位后 index 会变，pointerInput 会重启，
                    // 正在进行的拖动手势会被直接取消。path 是稳定键。
                    .pointerInput(path) {
                        detectDragGesturesAfterLongPress(
                            onDragStart = { offset ->
                                val idx = working.indexOf(path)
                                if (idx < 0) return@detectDragGesturesAfterLongPress
                                originIndex = idx
                                draggingIndex = idx
                                grabOffsetY = offset.y
                                dragY = idx * rowHeightPx - contentTopPx() + offset.y
                                edgeDir = 0
                            },
                            onDrag = { change, amount ->
                                change.consume()
                                dragY += amount.y
                                syncSlotToFinger()
                                val h = viewportHeightPx
                                edgeDir = when {
                                    h <= 0 -> 0
                                    dragY < h * 0.15f && listState.canScrollBackward -> -1
                                    dragY > h * 0.85f && listState.canScrollForward -> 1
                                    else -> 0
                                }
                            },
                            onDragEnd = {
                                val fromIdx = originIndex
                                val toIdx = draggingIndex ?: fromIdx
                                if (fromIdx >= 0 && toIdx >= 0 && fromIdx != toIdx) {
                                    latestReorder(fromIdx, toIdx)
                                }
                                draggingIndex = null
                                originIndex = -1
                                edgeDir = 0
                            },
                            onDragCancel = {
                                // 取消 = 不写盘，列表回到外部 bookmarks 的原序
                                working = latestBookmarks
                                draggingIndex = null
                                originIndex = -1
                                edgeDir = 0
                            }
                        )
                    }
            ) {
                SwipeToDismissBox(
                    state = dismissState,
                    enableDismissFromEndToStart = false,
                    modifier = Modifier.shadow(
                        elevation = if (isDragging) 6.dp else 0.dp,
                        shape = RoundedCornerShape(Radius.md)
                    ),
                    backgroundContent = {
                        Row(
                            modifier = Modifier
                                .fillMaxSize()
                                .clip(RoundedCornerShape(Radius.md))
                                .background(c.error.copy(alpha = 0.15f))
                                .padding(horizontal = 16.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Default.Delete,
                                contentDescription = null,
                                tint = c.error,
                                modifier = Modifier.size(18.dp)
                            )
                            Text(
                                text = stringResource(R.string.bookmark_delete_confirm),
                                style = MaterialTheme.typography.labelLarge,
                                color = c.error,
                                modifier = Modifier.padding(start = 8.dp)
                            )
                        }
                    }
                ) {
                    BookmarkRow(path = path, dragging = isDragging, onClick = { onOpen(path) })
                }
            }
        }
    }
}

@Composable
private fun BookmarkRow(path: String, dragging: Boolean, onClick: () -> Unit) {
    val c = MaterialTheme.appColors
    val title = File(path).name.ifEmpty { path }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(RowHeight)
            .clip(RoundedCornerShape(Radius.md))
            .background(if (dragging) c.surfaceContainer else c.paneSurface)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text("▣", color = c.accent, style = MaterialTheme.typography.titleSmall)
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(
                text = title,
                color = c.textPrimary,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = path,
                color = c.textSecondary,
                style = MaterialTheme.typography.labelSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

// ── 分区标题 ────────────────────────────────────────────────────

@Composable
private fun SectionHeader(
    title: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    subtitle: String? = null,
    modifier: Modifier = Modifier
) {
    val c = MaterialTheme.appColors
    val rotation by animateFloatAsState(if (expanded) 90f else 0f, label = "sectionChevron")
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onToggle)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // accent 竖条
        Box(
            modifier = Modifier
                .width(4.dp)
                .height(18.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(if (expanded) c.accent else Color.Transparent)
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                color = c.textPrimary,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold
            )
            // 分组副标题：原词仍作主标题，这里只是小一号的次要说明
            subtitle?.let {
                Text(
                    text = it,
                    color = c.textTertiary,
                    style = MaterialTheme.typography.labelSmall
                )
            }
        }
        Icon(
            imageVector = Icons.Default.KeyboardArrowDown,
            contentDescription = null,
            tint = c.textSecondary,
            modifier = Modifier
                .size(18.dp)
                .rotate(rotation - 90f)
        )
    }
}

// ── 存储行 ──────────────────────────────────────────────────────

@Composable
private fun MtStorageRow(
    title: String,
    subtitle: String,
    ratio: Float,
    circleLabel: String,
    onClick: () -> Unit
) {
    val c = MaterialTheme.appColors
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(if (isPressed) c.hover else Color.Transparent)
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(c.surfaceContainer),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = circleLabel,
                color = c.accent,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
        }
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(title, color = c.textPrimary, style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(6.dp))
            SidebarProgressBar(fraction = ratio.coerceIn(0f, 1f))
            Spacer(Modifier.height(4.dp))
            Text(subtitle, color = c.textSecondary, style = MaterialTheme.typography.labelSmall)
        }
    }
}

// ── 工具行 ──────────────────────────────────────────────────────

@Composable
private fun MtToolRow(
    title: String,
    glyph: String,
    onClick: () -> Unit
) {
    val c = MaterialTheme.appColors
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(if (isPressed) c.hover else Color.Transparent)
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(c.surfaceContainer),
            contentAlignment = Alignment.Center
        ) {
            Text(text = glyph, color = c.accent, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold)
        }
        Text(
            title,
            modifier = Modifier.padding(start = 12.dp),
            color = c.textPrimary,
            style = MaterialTheme.typography.titleSmall
        )
    }
}

// ── 自定义进度条 ────────────────────────────────────────────────

@Composable
private fun SidebarProgressBar(
    fraction: Float,
    modifier: Modifier = Modifier
) {
    val c = MaterialTheme.appColors
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(4.dp)
            .clip(RoundedCornerShape(2.dp))
            .background(c.surfaceContainer)
    ) {
        Box(
            modifier = Modifier
                .fillMaxHeight()
                .fillMaxWidth(fraction)
                .clip(RoundedCornerShape(2.dp))
                .background(c.accent)
        )
    }
}
