package com.tencent.weishi.file

import com.tencent.weishi.core.common.AppLog
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tencent.weishi.core.res.R
import com.tencent.weishi.designsystem.appColors
import com.tencent.weishi.file.ui.LocalFeedback
import kotlinx.coroutines.launch
import java.io.File

/** 在文件栏内浏览 ZIP 内容（非全屏），支持多选与跨栏复制/移动。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ArchiveBrowserPane(
    zipFile: File,
    paneIndex: Int,
    vm: DualPaneViewModel,
    extractToDir: File,
    paneDivider: Color,
    onDismiss: () -> Unit,
    onTransferred: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val feedback = LocalFeedback.current
    var currentPrefix by remember(zipFile) { mutableStateOf("") }
    var children by remember { mutableStateOf<List<ZipChildEntry>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var listReloadKey by remember { mutableIntStateOf(0) }
    var selection by remember { mutableStateOf<Set<String>>(emptySet()) }
    var addDialogOpen by remember { mutableStateOf(false) }
    var renameTarget by remember { mutableStateOf<ArchiveEntryMeta?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    // ZIP 内直编（MT §4 第 4 条）：非空时弹出编辑器；内容已在读阶段备好
    var editorTarget by remember { mutableStateOf<ZipEditTarget?>(null) }

    // 受限目录（/data/adb 等）：原路径 App 进程读不动（SELinux adb_data_file），
    // 列表改读 su 拷进 cacheDir/archive-read/ 的副本；写操作仍回原路径
    // （ArchiveUtils.removeArchiveEntries / renameZipEntry / writeZipEntryText）。
    var readSource by remember(zipFile) { mutableStateOf<File?>(null) }
    var readGeneration by remember(zipFile) { mutableIntStateOf(0) }
    var copyMode by remember(zipFile) { mutableStateOf(false) }
    var readError by remember(zipFile) { mutableStateOf<String?>(null) }
    var staging by remember(zipFile) { mutableStateOf(false) }
    var stagingLarge by remember(zipFile) { mutableStateOf(false) }

    val c = MaterialTheme.appColors
    val titleColor = c.textPrimary
    val subColor = c.textSecondary
    val otherPane = if (paneIndex == 0) 1 else 0
    val otherDir = vm.dirOf(otherPane)

    // 第一步：决定「读哪个文件」——能直读就用原文件（原路径不变），读不动才拷副本。
    // 只在打开归档 / 写操作后重算；换内部目录不重拷。
    LaunchedEffect(zipFile, listReloadKey) {
        loading = true
        readError = null
        when (val probe = ArchiveReadCache.probe(zipFile)) {
            is ArchiveReadCache.Probe.Direct -> {
                readSource = probe.file
                copyMode = false
            }
            is ArchiveReadCache.Probe.NeedsCopy -> {
                staging = true
                stagingLarge = probe.sizeBytes >= ArchiveReadCache.LARGE_COPY_BYTES
                when (val outcome = ArchiveReadCache.materialize(zipFile)) {
                    is ArchiveReadCache.Outcome.Ready -> {
                        readSource = outcome.file
                        copyMode = outcome.isCopy
                    }
                    is ArchiveReadCache.Outcome.Failed -> {
                        readSource = null
                        copyMode = false
                        readError = context.getString(
                            R.string.archive_copy_failed, outcome.path, outcome.reason
                        )
                    }
                }
                staging = false
                stagingLarge = false
            }
            is ArchiveReadCache.Probe.Blocked -> {
                readSource = null
                copyMode = false
                readError = context.getString(
                    R.string.archive_copy_failed, probe.path, probe.reason
                )
            }
        }
        // File.equals 只比路径：同路径换了副本实例不会触发列目录 effect，用代数显式催一次
        readGeneration++
        if (readSource == null) {
            children = emptyList()
            loading = false
        }
    }

    // 第二步：列目录（换前缀只重读同一个源，不再碰 su）。
    LaunchedEffect(readGeneration, currentPrefix) {
        val source = readSource ?: return@LaunchedEffect
        loading = true
        children = ArchiveUtils.listZipChildren(source, currentPrefix)
        loading = false
    }

    LaunchedEffect(currentPrefix) {
        selection = emptySet()
        notice = null
    }

    fun navigateUp(): Boolean {
        if (currentPrefix.isEmpty()) return false
        val norm = currentPrefix.replace('\\', '/').trimEnd('/')
        val idx = norm.lastIndexOf('/')
        currentPrefix = if (idx < 0) "" else norm.substring(0, idx + 1)
        return true
    }

    fun toggleSelect(entry: ZipChildEntry) {
        val key = ArchiveUtils.selectorForEntry(entry)
        if (key.isEmpty()) return
        selection = if (selection.contains(key)) selection - key else selection + key
    }

    fun selectorsForMenu(contextEntries: List<ZipChildEntry>): List<String> {
        val fromSelection = selection.toList()
        if (fromSelection.isNotEmpty()) return fromSelection
        return contextEntries.map { ArchiveUtils.selectorForEntry(it) }.filter { it.isNotEmpty() }
    }

    fun runTransfer(removeFromZip: Boolean, paths: List<String>) {
        if (paths.isEmpty()) return
        busy = true
        scope.launch {
            try {
                val ok = ArchiveUtils.transferZipEntries(zipFile, otherDir, paths, removeFromZip)
                busy = false
                selection = emptySet()
                if (ok) {
                    listReloadKey++
                    feedback.success(if (removeFromZip) R.string.archive_move_from_zip_ok else R.string.done)
                    onTransferred()
                } else {
                    feedback.error(R.string.error_generic)
                }
            } catch (e: InsufficientWritePermissionException) {
                busy = false
                selection = emptySet()
                toastErrorWithSub(context, context.getString(R.string.extract_failed_permission), R.string.error_permission_sub)
            } catch (e: MissingBinaryException) {
                busy = false
                selection = emptySet()
                feedback.error(R.string.error_binary_missing)
            } catch (e: RootExecuteException) {
                busy = false
                selection = emptySet()
                toastErrorWithSub(context, context.getString(R.string.error_root_failed), R.string.error_root_sub)
            } catch (e: Exception) {
                busy = false
                selection = emptySet()
                AppLog.e("ArchiveBrowser", "Unexpected error", e)
                feedback.error(R.string.error_generic)
            }
        }
    }

    fun runExtractToCurrent(paths: List<String>) {
        if (paths.isEmpty()) return
        busy = true
        scope.launch {
            try {
                val ok = ArchiveUtils.extractZipEntries(zipFile, extractToDir, paths)
                busy = false
                selection = emptySet()
                if (ok) {
                    feedback.success(R.string.extract_success)
                    onTransferred()
                } else {
                    feedback.error(R.string.extract_failed)
                }
            } catch (e: InsufficientWritePermissionException) {
                busy = false
                selection = emptySet()
                toastErrorWithSub(context, context.getString(R.string.extract_failed_permission), R.string.error_permission_sub)
            } catch (e: MissingBinaryException) {
                busy = false
                selection = emptySet()
                feedback.error(R.string.error_binary_missing)
            } catch (e: RootExecuteException) {
                busy = false
                selection = emptySet()
                toastErrorWithSub(context, context.getString(R.string.error_root_failed), R.string.error_root_sub)
            } catch (e: Exception) {
                busy = false
                selection = emptySet()
                AppLog.e("ArchiveBrowser", "Unexpected error", e)
                feedback.error(R.string.error_generic)
            }
        }
    }

    /**
     * 点击包内文本文件 → 直接进编辑器（MT 规格 §4 第 4 条）。
     *
     * 三道闸，任何一道不过都只提示、不打开编辑器：
     * 1. 格式：只有 ZIP 走纯 Java 单条目替换；RAR / 7z / TAR 家族只读，直接拒；
     * 2. 后缀白名单 + 声明体积（> 512KB 的文本也不编）；
     * 3. 读出来的内容含 NUL（真二进制）也拒。
     */
    fun openEntryEditor(entry: ZipChildEntry) {
        if (busy) return
        val path = ArchiveUtils.normalizeSelector(entry.zipPath)
        if (path.isEmpty()) return
        if (ArchiveUtils.detectFormat(zipFile) != ArchiveFormat.ZIP) {
            feedback.error(R.string.archive_edit_readonly_format)
            return
        }
        if (!ZipTextEditPolicy.isEditable(path, entry.sizeBytes)) {
            feedback.error(R.string.archive_edit_not_editable)
            return
        }
        busy = true
        scope.launch {
            val read = ArchiveUtils.readZipEntryText(zipFile, path)
            busy = false
            when (read) {
                is ZipTextRead.Ok -> editorTarget = ZipEditTarget(zipFile, path, read.text)
                ZipTextRead.NotText, ZipTextRead.BinaryOrTooLarge ->
                    feedback.error(R.string.archive_edit_not_editable)
                ZipTextRead.Encrypted -> feedback.error(R.string.archive_edit_encrypted)
                ZipTextRead.NotFound, ZipTextRead.Failed ->
                    feedback.error(R.string.archive_edit_read_failed)
            }
        }
    }

    val titleText = if (currentPrefix.isEmpty()) {
        zipFile.name
    } else {
        currentPrefix.trimEnd('/').substringAfterLast('/').ifEmpty { zipFile.name }
    }

    val displayed = buildList {
        if (currentPrefix.isNotEmpty()) {
            add(ZipChildEntry("..", "", isDirectory = true, sizeBytes = 0L, modifiedMs = 0L))
        }
        addAll(children)
    }

    val hintText = when {
        staging && stagingLarge -> stringResource(R.string.archive_copy_extracting)
        notice != null -> notice!!
        selection.isNotEmpty() -> stringResource(R.string.archive_selection_count, selection.size)
        else -> stringResource(R.string.archive_long_press_hint)
    }

    Column(modifier = modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 2.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = { if (!navigateUp()) onDismiss() },
                modifier = Modifier.size(40.dp)
            ) {
                Icon(
                    Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = stringResource(R.string.bar_back),
                    tint = titleColor,
                    modifier = Modifier.size(22.dp)
                )
            }
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = titleText,
                        color = c.accent,
                        fontSize = 14.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    // 副本模式轻量标记：让人知道读的是缓存副本，写仍回原包
                    if (copyMode) {
                        Box(
                            modifier = Modifier
                                .padding(start = 6.dp)
                                .background(c.selectedContainer, RoundedCornerShape(3.dp))
                                .padding(horizontal = 4.dp, vertical = 1.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.archive_copy_badge),
                                color = subColor,
                                fontSize = 9.sp,
                                maxLines = 1
                            )
                        }
                    }
                }
                if (currentPrefix.isNotEmpty()) {
                    Text(
                        text = zipFile.name,
                        color = subColor,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            if (selection.isNotEmpty()) {
                TextButton(onClick = { selection = emptySet() }) {
                    Text(stringResource(R.string.archive_clear_selection), fontSize = 12.sp)
                }
            }
            // B7：往当前压缩包添加文件（来源＝另一栏当前目录）
            TextButton(
                onClick = { addDialogOpen = true },
                enabled = !busy
            ) {
                Text(stringResource(R.string.archive_add_files))
            }
        }
        HorizontalDivider(color = paneDivider, thickness = 0.5.dp)
        Text(
            text = hintText,
            color = if (selection.isNotEmpty()) c.accent else subColor,
            fontSize = 11.sp,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            maxLines = 2
        )
        if (busy) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
        ) {
            when {
                loading -> {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(28.dp))
                    }
                }
                readError != null -> {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 16.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = readError!!,
                            color = c.error,
                            fontSize = 12.sp,
                            lineHeight = 17.sp
                        )
                    }
                }
                children.isEmpty() && currentPrefix.isEmpty() -> {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(stringResource(R.string.archive_empty), color = subColor, fontSize = 13.sp)
                    }
                }
                else -> {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(horizontal = 4.dp)
                    ) {
                        itemsIndexed(
                            items = displayed,
                            key = { _, it -> it.zipPath + it.displayName }
                        ) { _, entry ->
                            val isParent = entry.displayName == ".." && entry.zipPath.isEmpty()
                            val selector = ArchiveUtils.selectorForEntry(entry)
                            val selected = selector.isNotEmpty() && selection.contains(selector)
                            var menuOpen by remember(entry.zipPath, entry.displayName) { mutableStateOf(false) }

                            val (painter, tint) = FileTypeIcon.painterFor(
                                ListedItem(
                                    file = File(entry.displayName),
                                    isDirectory = entry.isDirectory || isParent,
                                    sizeBytes = entry.sizeBytes,
                                    modifiedMs = entry.modifiedMs,
                                    permissionDisplay = null,
                                    displayName = if (isParent) ".." else null
                                )
                            )
                            val bg = when {
                                selected -> c.selectedContainer
                                else -> Color.Transparent
                            }
                            Box {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .combinedClickable(
                                            onClick = {
                                                when {
                                                    isParent -> {
                                                        if (selection.isEmpty()) navigateUp()
                                                    }
                                                    selection.isNotEmpty() && !isParent -> toggleSelect(entry)
                                                    entry.isDirectory -> currentPrefix = entry.zipPath
                                                    // 文本文件：直接进编辑器，保存时再确认是否写回
                                                    else -> openEntryEditor(entry)
                                                }
                                            },
                                            onLongClick = {
                                                if (isParent || busy) return@combinedClickable
                                                if (selection.isEmpty()) {
                                                    toggleSelect(entry)
                                                }
                                                menuOpen = true
                                            }
                                        )
                                        .background(bg)
                                        .padding(horizontal = 8.dp, vertical = 9.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        painter = painter,
                                        contentDescription = null,
                                        modifier = Modifier.size(26.dp),
                                        tint = tint ?: Color.Unspecified
                                    )
                                    Column(modifier = Modifier.padding(start = 10.dp).weight(1f)) {
                                        Text(
                                            text = if (isParent) ".." else entry.displayName,
                                            color = if (entry.isDirectory || isParent) c.accent else titleColor,
                                            fontSize = 14.sp,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        if (!entry.isDirectory && !isParent) {
                                            Text(
                                                text = FileIoUtils.formatListSize(entry.sizeBytes, false),
                                                color = subColor,
                                                fontSize = 11.sp
                                            )
                                        }
                                    }
                                }
                                HorizontalDivider(
                                    modifier = Modifier
                                        .align(Alignment.BottomCenter)
                                        .padding(start = 44.dp),
                                    color = paneDivider.copy(alpha = 0.5f),
                                    thickness = 0.5.dp
                                )
                                DropdownMenu(
                                    expanded = menuOpen,
                                    onDismissRequest = { menuOpen = false }
                                ) {
                                    val menuPaths = selectorsForMenu(
                                        if (selection.isNotEmpty()) {
                                            displayed.filter {
                                                val s = ArchiveUtils.selectorForEntry(it)
                                                s.isNotEmpty() && selection.contains(s)
                                            }
                                        } else {
                                            listOf(entry)
                                        }
                                    )
                                    if (selection.isNotEmpty()) {
                                        Text(
                                            text = stringResource(R.string.archive_selection_count, selection.size),
                                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                                            fontSize = 12.sp,
                                            color = c.accent
                                        )
                                    }
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.menu_copy_to_other)) },
                                        onClick = {
                                            menuOpen = false
                                            runTransfer(removeFromZip = false, menuPaths)
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.menu_move_to_other)) },
                                        onClick = {
                                            menuOpen = false
                                            runTransfer(removeFromZip = true, menuPaths)
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.menu_extract)) },
                                        onClick = {
                                            menuOpen = false
                                            runExtractToCurrent(menuPaths)
                                        }
                                    )
                                    // B7：ZIP 内重命名改完整内部路径（可跨目录）；仅单项操作
                                    if (!isParent && selection.size <= 1) {
                                        DropdownMenuItem(
                                            text = { Text(stringResource(R.string.menu_rename_entry)) },
                                            onClick = {
                                                menuOpen = false
                                                renameTarget = entry
                                            }
                                        )
                                    }
                                    if (selection.isNotEmpty()) {
                                        DropdownMenuItem(
                                            text = { Text(stringResource(R.string.archive_clear_selection)) },
                                            onClick = {
                                                menuOpen = false
                                                selection = emptySet()
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (addDialogOpen) {
        AddToZipDialog(
            zipFile = zipFile,
            sourceDir = otherDir,
            onDismiss = { addDialogOpen = false },
            onCompleted = { stats ->
                notice = context.getString(
                    R.string.archive_add_result, stats.added, stats.replaced, stats.skipped
                )
                listReloadKey++
                onTransferred()
            }
        )
    }

    renameTarget?.let { target ->
        RenameZipEntryDialog(
            zipFile = zipFile,
            entry = target,
            onDismiss = { renameTarget = null },
            onRenamed = {
                notice = context.getString(R.string.archive_rename_ok)
                selection = emptySet()
                listReloadKey++
                onTransferred()
            }
        )
    }

    // ZIP 内直编：内容已读好，保存时会弹「写回压缩包？」
    editorTarget?.let { target ->
        ZipEntryTextEditorOverlay(
            zipFile = target.archive,
            entryPath = target.entryPath,
            initialText = target.text,
            onClose = { editorTarget = null },
            onSaved = {
                // 条目大小/CRC 会变，列表重读一次（文件内容与大小显示随之更新）
                listReloadKey++
                onTransferred()
            }
        )
    }
}

/** 一次「ZIP 内直编」的目标：包 + 内部路径 + 已读出的明文。 */
private data class ZipEditTarget(
    val archive: File,
    val entryPath: String,
    val text: String
)
