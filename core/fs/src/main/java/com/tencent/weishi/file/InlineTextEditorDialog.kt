package com.tencent.weishi.file

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.tencent.weishi.core.res.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun InlineTextEditorOverlay(
    file: File,
    onClose: () -> Unit,
    onSaved: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val cacheDir = context.cacheDir

    var textFieldValue by remember(file.path) { mutableStateOf(TextFieldValue("")) }
    var loading by remember(file.path) { mutableStateOf(true) }
    var loadError by remember(file.path) { mutableStateOf<String?>(null) }
    var dirty by remember(file.path) { mutableStateOf(false) }
    var discardConfirm by remember { mutableStateOf(false) }
    var showSearch by remember { mutableStateOf(false) }
    var searchQuery by remember { mutableStateOf("") }

    LaunchedEffect(file.path) {
        loading = true
        loadError = null
        val content = withContext(Dispatchers.IO) { FileTextAccess.readUtf8(file) }
        if (content == null) {
            loadError = context.getString(R.string.editor_load_failed)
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
                            text = file.name,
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
                                scope.launch {
                                    val ok = withContext(Dispatchers.IO) {
                                        FileTextAccess.writeUtf8(file, textFieldValue.text, cacheDir)
                                    }
                                    if (ok) {
                                        dirty = false
                                        Toast.makeText(context, R.string.editor_saved, Toast.LENGTH_SHORT).show()
                                        onSaved()
                                        onClose()
                                    } else {
                                        Toast.makeText(context, R.string.editor_save_failed, Toast.LENGTH_LONG).show()
                                    }
                                }
                            },
                            enabled = !loading && loadError == null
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
                                        Toast.makeText(context, R.string.editor_search_not_found, Toast.LENGTH_SHORT).show()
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
}
