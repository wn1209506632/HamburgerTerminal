package com.tencent.weishi.file

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tencent.weishi.core.common.AppLog
import com.tencent.weishi.core.res.R
import kotlinx.coroutines.launch
import java.io.File

/**
 * 向已有压缩包添加文件（B7 / MT §4「往 ZIP 里添加/替换」）。
 *
 * 候选来源是另一栏当前目录（双窗口逻辑）；确认时按「更新方式」三选一写入，
 * 压缩级别与压缩对话框共用同一列（7 档 + APK 模式）。
 *
 * 结果通过 [onCompleted] 抛回调用方 —— 计数写进归档浏览页的提示行，不弹 Toast。
 */
@Composable
fun AddToZipDialog(
    zipFile: File,
    sourceDir: File,
    onDismiss: () -> Unit,
    onCompleted: (ZipAddStats) -> Unit
) {
    val scope = rememberCoroutineScope()
    val failedText = stringResource(R.string.archive_add_failed)
    val candidates = remember(sourceDir.absolutePath, zipFile.absolutePath) {
        sourceDir.listFiles()
            ?.filter { it.absolutePath != zipFile.absolutePath }
            ?.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() }))
            ?: emptyList()
    }
    var selected by remember(sourceDir.absolutePath) {
        mutableStateOf(candidates.map { it.absolutePath }.toSet())
    }
    var updateMode by remember { mutableStateOf(ZipUpdateMode.REPLACE_ALL) }
    var level by remember { mutableStateOf(ZipCompressLevel.NORMAL) }
    var processing by remember { mutableStateOf(false) }
    var errorText by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current

    val chosen = candidates.filter { it.absolutePath in selected }

    AlertDialog(
        onDismissRequest = { if (!processing) onDismiss() },
        title = { Text(stringResource(R.string.archive_add_title)) },
        text = {
            Column {
                Text(
                    text = stringResource(R.string.archive_add_source, sourceDir.absolutePath),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (candidates.isEmpty()) {
                    Text(
                        text = stringResource(R.string.archive_add_empty),
                        modifier = Modifier.padding(top = 8.dp)
                    )
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 180.dp)
                            .verticalScroll(rememberScrollState())
                    ) {
                        for (file in candidates) {
                            val checked = file.absolutePath in selected
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable(enabled = !processing) {
                                        selected = if (checked) {
                                            selected - file.absolutePath
                                        } else {
                                            selected + file.absolutePath
                                        }
                                    }
                            ) {
                                Checkbox(
                                    checked = checked,
                                    onCheckedChange = { on ->
                                        selected = if (on) selected + file.absolutePath
                                        else selected - file.absolutePath
                                    },
                                    enabled = !processing
                                )
                                Text(
                                    text = if (file.isDirectory) "${file.name}/" else file.name,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                    Text(
                        text = stringResource(R.string.archive_add_selected, chosen.size),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

                Text(
                    text = stringResource(R.string.archive_update_mode),
                    style = MaterialTheme.typography.bodyMedium
                )
                for (mode in ZipUpdateMode.entries) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = !processing) { updateMode = mode }
                    ) {
                        RadioButton(
                            selected = updateMode == mode,
                            onClick = { updateMode = mode },
                            enabled = !processing
                        )
                        Text(stringResource(mode.labelRes()))
                    }
                }

                CompressLevelRow(
                    selected = level,
                    enabled = !processing,
                    onSelect = { level = it }
                )

                errorText?.let {
                    Text(
                        text = it,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
                if (processing) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (chosen.isEmpty() || processing) return@TextButton
                    processing = true
                    errorText = null
                    scope.launch {
                        var blockedPath: String? = null
                        val stats = try {
                            ArchiveUtils.addFilesToZip(zipFile, chosen, level, updateMode)
                        } catch (e: ArchiveWriteBlockedException) {
                            blockedPath = e.targetPath
                            AppLog.w("ArchiveDialog", "add to zip blocked: ${e.message}")
                            null
                        } catch (e: Exception) {
                            AppLog.e("ArchiveDialog", "add to zip failed", e)
                            null
                        }
                        processing = false
                        if (stats != null) {
                            onCompleted(stats)
                            onDismiss()
                        } else {
                            val path = blockedPath
                            errorText = if (path != null) {
                                context.getString(R.string.error_selinux_root_bridge, path)
                            } else {
                                failedText
                            }
                        }
                    }
                },
                enabled = !processing && chosen.isNotEmpty()
            ) {
                Text(stringResource(R.string.archive_add_apply))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !processing) {
                Text(stringResource(R.string.cancel))
            }
        }
    )
}

/**
 * ZIP 内重命名（B7 / MT §4：改的是**完整内部路径名**）。
 *
 * 输入框预填条目完整内部路径（如 `dir/file.txt`）；改成 `dir2/file.txt` 即跨目录移动，
 * 目标父目录不存在会自动创建。校验：不得为空 / 不得以 `/` 结尾 / 不得含 `..`。
 */
@Composable
fun RenameZipEntryDialog(
    zipFile: File,
    entry: ArchiveEntryMeta,
    onDismiss: () -> Unit,
    onRenamed: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val failedText = stringResource(R.string.archive_rename_failed)
    val initial = remember(entry.zipPath) { entry.zipPath.trimEnd('/') }
    var value by remember(entry.zipPath) {
        mutableStateOf(TextFieldValue(initial, selection = TextRange(initial.length)))
    }
    var processing by remember { mutableStateOf(false) }
    var errorRes by remember { mutableStateOf<Int?>(null) }
    var genericError by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current

    val validation = ZipEntryPolicy.validateRename(value.text)

    AlertDialog(
        onDismissRequest = { if (!processing) onDismiss() },
        title = { Text(stringResource(R.string.archive_rename_title)) },
        text = {
            Column {
                OutlinedTextField(
                    value = value,
                    onValueChange = {
                        value = it
                        errorRes = null
                        genericError = null
                    },
                    singleLine = true,
                    enabled = !processing,
                    isError = validation is ZipRenameValidation.Invalid || errorRes != null || genericError != null,
                    supportingText = {
                        val message = when {
                            errorRes != null -> stringResource(errorRes!!)
                            genericError != null -> genericError!!
                            else -> stringResource(R.string.archive_rename_hint)
                        }
                        Text(message, style = MaterialTheme.typography.labelSmall)
                    },
                    modifier = Modifier.fillMaxWidth()
                )
                if (processing) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val v = ZipEntryPolicy.validateRename(value.text)
                    if (v !is ZipRenameValidation.Ok) {
                        errorRes = (v as ZipRenameValidation.Invalid).reason.labelRes()
                        return@TextButton
                    }
                    processing = true
                    scope.launch {
                        var blocked = false
                        val ok = try {
                            ArchiveUtils.renameZipEntry(zipFile, entry.zipPath, v.path)
                        } catch (e: ArchiveWriteBlockedException) {
                            blocked = true
                            AppLog.w("ArchiveDialog", "rename entry blocked: ${e.message}")
                            false
                        } catch (e: Exception) {
                            AppLog.e("ArchiveDialog", "rename entry failed", e)
                            false
                        }
                        processing = false
                        if (!ok && blocked) {
                            genericError = context.getString(
                                R.string.error_selinux_root_bridge, zipFile.absolutePath
                            )
                        }
                        if (ok) {
                            onRenamed()
                            onDismiss()
                        } else {
                            genericError = failedText
                        }
                    }
                },
                enabled = !processing && value.text.isNotBlank()
            ) {
                Text(stringResource(R.string.ok))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !processing) {
                Text(stringResource(R.string.cancel))
            }
        }
    )
}
