package com.tencent.weishi.file

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.tencent.weishi.core.res.R
import com.tencent.weishi.file.ui.LocalFeedback
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 保存前的二次确认（ZIP 写回专用）。
 *
 * MT 规格 §4 第 4 条要求「返回时提示是否重新打包替换」，所以保存不能直接落盘：
 * 先弹「写回压缩包？」→ [confirmRes] 写回 / [discardRes] 丢弃（关闭，不改包）。
 */
internal data class EditorSavePrompt(
    /** 标题文案（如「写回压缩包？」）。 */
    val titleRes: Int,
    /** 说明文案（写什么、影响范围）。 */
    val messageRes: Int,
    /** 确认键文案（如「写回」）。 */
    val confirmRes: Int,
    /** 丢弃键文案（关闭，不改包）。 */
    val discardRes: Int
)

/**
 * 普通文件的就地编辑（行为与改造前一致：读 [FileTextAccess]，保存直写文件）。
 */
@Composable
internal fun InlineTextEditorOverlay(
    file: File,
    onClose: () -> Unit,
    onSaved: () -> Unit
) {
    val context = LocalContext.current
    val feedback = LocalFeedback.current
    val cacheDir = context.cacheDir

    InlineTextEditorScaffold(
        editorKey = file.path,
        title = file.name,
        loadFailedText = stringResource(R.string.editor_load_failed),
        prompt = null,
        load = { withContext(Dispatchers.IO) { FileTextAccess.readUtf8(file) } },
        save = { newText ->
            val ok = withContext(Dispatchers.IO) { FileTextAccess.writeUtf8(file, newText, cacheDir) }
            if (ok) feedback.success(R.string.editor_saved) else feedback.error(R.string.editor_save_failed)
            ok
        },
        onSaved = onSaved,
        onClose = onClose
    )
}

/**
 * ZIP 内文本条目直编（MT 规格 §4 第 4 条）。
 *
 * 内容由调用方在读阶段备好（[initialText]）——二进制 / 超大 / 加密 / 非文本后缀的判定
 * 在打开编辑器之前就做完了，走到这里的必然是 UTF-8 明文。保存时弹「写回压缩包？」：
 * - 写回 → [ArchiveUtils.writeZipEntryText] 只替换这一个条目，其他条目原样搬；
 * - 丢弃 → 关闭编辑器，压缩包一个字节都不动。
 */
@Composable
internal fun ZipEntryTextEditorOverlay(
    zipFile: File,
    entryPath: String,
    initialText: String,
    onClose: () -> Unit,
    onSaved: () -> Unit
) {
    val feedback = LocalFeedback.current
    val displayName = entryPath.trimEnd('/').substringAfterLast('/').ifEmpty { entryPath }

    InlineTextEditorScaffold(
        editorKey = "${zipFile.path}#$entryPath",
        title = displayName,
        loadFailedText = stringResource(R.string.archive_edit_read_failed),
        prompt = EditorSavePrompt(
            titleRes = R.string.archive_edit_writeback_title,
            messageRes = R.string.archive_edit_writeback_msg,
            confirmRes = R.string.archive_edit_writeback_ok,
            discardRes = R.string.archive_edit_writeback_discard
        ),
        load = { initialText },
        save = { newText ->
            val ok = ArchiveUtils.writeZipEntryText(zipFile, entryPath, newText)
            if (ok) feedback.success(R.string.archive_edit_writeback_done)
            else feedback.error(R.string.archive_edit_writeback_failed)
            ok
        },
        onSaved = onSaved,
        onClose = onClose
    )
}

/**
 * 编辑器骨架：加载 / 编辑 / 搜索 / 保存确认。
 *
 * [load] 返回 null 表示读取失败（显示 [loadFailedText]）；[save] 返回 false 表示写入失败，
 * 编辑器保持打开，用户可以重试或把内容复制出去。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun InlineTextEditorScaffold(
    editorKey: String,
    title: String,
    loadFailedText: String,
    prompt: EditorSavePrompt?,
    load: suspend () -> String?,
    save: suspend (String) -> Boolean,
    onSaved: () -> Unit,
    onClose: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val feedback = LocalFeedback.current

    var textFieldValue by remember(editorKey) { mutableStateOf(TextFieldValue("")) }
    var loading by remember(editorKey) { mutableStateOf(true) }
    var loadError by remember(editorKey) { mutableStateOf<String?>(null) }
    var dirty by remember(editorKey) { mutableStateOf(false) }
    var saving by remember(editorKey) { mutableStateOf(false) }
    var discardConfirm by remember(editorKey) { mutableStateOf(false) }
    var pendingSave by remember(editorKey) { mutableStateOf<String?>(null) }
    var showSearch by remember(editorKey) { mutableStateOf(false) }
    var searchQuery by remember(editorKey) { mutableStateOf("") }

    LaunchedEffect(editorKey) {
        loading = true
        loadError = null
        val content = load()
        if (content == null) {
            loadError = loadFailedText
            textFieldValue = TextFieldValue("")
        } else {
            textFieldValue = TextFieldValue(content)
        }
        loading = false
        dirty = false
    }

    // 计算当前行列
    val currentLine = remember(textFieldValue.selection.start, textFieldValue.text) {
        textFieldValue.text.substring(0, textFieldValue.selection.start.coerceAtMost(textFieldValue.text.length))
            .count { it == '\n' } + 1
    }
    val currentColumn = remember(textFieldValue.selection.start, textFieldValue.text) {
        val textBeforeCursor = textFieldValue.text.substring(0, textFieldValue.selection.start.coerceAtMost(textFieldValue.text.length))
        val lastNewline = textBeforeCursor.lastIndexOf('\n')
        if (lastNewline == -1) textBeforeCursor.length + 1
        else textBeforeCursor.length - lastNewline
    }
    val totalLines = remember(textFieldValue.text) {
        textFieldValue.text.count { it == '\n' } + 1
    }

    fun tryClose() {
        if (dirty) {
            discardConfirm = true
        } else {
            onClose()
        }
    }

    fun commit(newText: String) {
        if (saving) return
        saving = true
        scope.launch {
            val ok = save(newText)
            saving = false
            if (ok) {
                dirty = false
                onSaved()
                onClose()
            } else {
                feedback.error(R.string.error_generic)
            }
        }
    }

    Dialog(
        onDismissRequest = { tryClose() },
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            topBar = {
                TopAppBar(
                    title = {
                        Text(
                            text = title,
                            maxLines = 1,
                            style = MaterialTheme.typography.titleMedium
                        )
                    },
                    navigationIcon = {
                        IconButton(onClick = { tryClose() }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                        }
                    },
                    actions = {
                        IconButton(onClick = { showSearch = !showSearch }) {
                            Icon(Icons.Default.Search, contentDescription = stringResource(R.string.editor_search))
                        }
                        TextButton(
                            onClick = {
                                if (prompt == null) {
                                    commit(textFieldValue.text)
                                } else {
                                    // ZIP：先问「写回压缩包？」，确认后才动包
                                    pendingSave = textFieldValue.text
                                }
                            },
                            enabled = !loading && loadError == null && !saving
                        ) {
                            Text(stringResource(R.string.editor_save))
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors()
                )
            }
        ) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(horizontal = 8.dp)
            ) {
                HorizontalDivider()
                
                // 行列信息栏
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp, horizontal = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = stringResource(R.string.editor_line_col, currentLine, currentColumn),
                        style = MaterialTheme.typography.bodySmall,
                        fontSize = 11.sp
                    )
                    Text(
                        text = stringResource(R.string.editor_total_lines, totalLines),
                        style = MaterialTheme.typography.bodySmall,
                        fontSize = 11.sp
                    )
                }
                
                // 搜索栏
                if (showSearch) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            label = { Text(stringResource(R.string.editor_search_hint)) },
                            modifier = Modifier.weight(1f),
                            singleLine = true
                        )
                        TextButton(
                            onClick = {
                                if (searchQuery.isNotEmpty()) {
                                    val index = textFieldValue.text.indexOf(searchQuery, textFieldValue.selection.start)
                                    if (index != -1) {
                                        textFieldValue = textFieldValue.copy(
                                            selection = TextRange(index, index + searchQuery.length)
                                        )
                                    } else {
                                        feedback.error(R.string.editor_search_not_found)
                                    }
                                }
                            },
                            modifier = Modifier.padding(start = 4.dp)
                        ) {
                            Text(stringResource(R.string.editor_find_next))
                        }
                    }
                    HorizontalDivider()
                }
                
                when {
                    loading -> {
                        Text(
                            stringResource(R.string.editor_loading),
                            modifier = Modifier.padding(16.dp),
                            style = MaterialTheme.typography.bodyLarge
                        )
                    }
                    loadError != null -> {
                        Text(
                            loadError ?: "",
                            modifier = Modifier.padding(16.dp),
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                    else -> {
                        // 简化的文本编辑器（移除行号以提升性能）
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                        ) {
                            val textStyle = TextStyle(
                                fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                                fontSize = 14.sp,
                                lineHeight = 20.sp,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            
                            BasicTextField(
                                value = textFieldValue,
                                onValueChange = {
                                    textFieldValue = it
                                    dirty = true
                                },
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(8.dp),
                                textStyle = textStyle,
                                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary)
                            )
                        }
                    }
                }
            }
        }
    }

    if (discardConfirm) {
        AlertDialog(
            onDismissRequest = { discardConfirm = false },
            title = { Text(stringResource(R.string.editor_discard_title)) },
            text = { Text(stringResource(R.string.editor_discard_msg)) },
            confirmButton = {
                TextButton(onClick = {
                    discardConfirm = false
                    onClose()
                }) {
                    Text(stringResource(R.string.editor_discard_ok))
                }
            },
            dismissButton = {
                TextButton(onClick = { discardConfirm = false }) {
                    Text(stringResource(R.string.cancel))
                }
            }
        )
    }

    // ZIP 写回确认：「写回压缩包？」[写回 / 丢弃]
    val savePrompt = prompt
    val pendingText = pendingSave
    if (savePrompt != null && pendingText != null) {
        AlertDialog(
            onDismissRequest = { pendingSave = null },
            title = { Text(stringResource(savePrompt.titleRes)) },
            text = { Text(stringResource(savePrompt.messageRes)) },
            confirmButton = {
                TextButton(onClick = {
                    pendingSave = null
                    commit(pendingText)
                }) {
                    Text(stringResource(savePrompt.confirmRes))
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    // 丢弃：关闭编辑器，压缩包不动
                    pendingSave = null
                    onClose()
                }) {
                    Text(stringResource(savePrompt.discardRes))
                }
            }
        )
    }
}
