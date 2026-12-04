package com.tencent.weishi.file

import android.os.Build
import android.os.Environment
import com.tencent.weishi.core.common.AppLog
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.unit.dp
import com.tencent.weishi.core.res.R
import com.tencent.weishi.file.ui.LocalFeedback
import kotlinx.coroutines.launch
import java.io.File

/** 可创建的压缩格式列表（纯 Java 可写的格式）。 */
private val CREATABLE_FORMATS = listOf(
    ArchiveFormat.ZIP,
    ArchiveFormat.TAR,
    ArchiveFormat.TAR_GZ,
    ArchiveFormat.TAR_BZ2,
    ArchiveFormat.TAR_XZ,
    ArchiveFormat.TAR_ZST
)

/** 格式显示名称。 */
private fun ArchiveFormat.displayName(): String = when (this) {
    ArchiveFormat.ZIP -> "ZIP"
    ArchiveFormat.TAR -> "TAR"
    ArchiveFormat.TAR_GZ -> "TAR.GZ"
    ArchiveFormat.TAR_BZ2 -> "TAR.BZ2"
    ArchiveFormat.TAR_XZ -> "TAR.XZ"
    ArchiveFormat.TAR_ZST -> "TAR.ZST"
    ArchiveFormat.SEVEN_Z -> "7Z"
    ArchiveFormat.RAR -> "RAR"
    ArchiveFormat.GZ -> "GZ"
    ArchiveFormat.BZ2 -> "BZ2"
    ArchiveFormat.XZ -> "XZ"
    ArchiveFormat.ZST -> "ZST"
    ArchiveFormat.UNKNOWN -> ""
}

/**
 * 根据格式修正文件名后缀。
 */
private fun adjustExtension(baseName: String, format: ArchiveFormat): String {
    val nameWithoutOld = baseName
        .removeSuffix(".zip").removeSuffix(".tar").removeSuffix(".tar.gz")
        .removeSuffix(".tgz").removeSuffix(".tar.bz2").removeSuffix(".tbz2")
        .removeSuffix(".tar.xz").removeSuffix(".txz").removeSuffix(".tar.zst")
        .removeSuffix(".tzst").removeSuffix(".7z").removeSuffix(".rar")
        .removeSuffix(".gz").removeSuffix(".bz2").removeSuffix(".xz").removeSuffix(".zst")
    val clean = if (nameWithoutOld.isEmpty()) baseName else nameWithoutOld
    val ext = format.defaultExtension().removePrefix(".")
    return "$clean.$ext"
}

/** 压缩级别显示名（B7：最好 / 更好 / 好 / 标准 / 快 / 最快 / 存储 / APK 模式）。 */
internal fun ZipCompressLevel.labelRes(): Int = when (this) {
    ZipCompressLevel.BEST -> R.string.compress_level_best
    ZipCompressLevel.BETTER -> R.string.compress_level_better
    ZipCompressLevel.GOOD -> R.string.compress_level_good
    ZipCompressLevel.NORMAL -> R.string.compress_level_normal
    ZipCompressLevel.FAST -> R.string.compress_level_fast
    ZipCompressLevel.FASTEST -> R.string.compress_level_fastest
    ZipCompressLevel.STORE -> R.string.compress_level_store
    ZipCompressLevel.APK_AUTO -> R.string.compress_level_apk
}

/** 更新方式显示名（B7：全部替换 / 更新替换 / 全部跳过）。 */
internal fun ZipUpdateMode.labelRes(): Int = when (this) {
    ZipUpdateMode.REPLACE_ALL -> R.string.archive_update_replace_all
    ZipUpdateMode.UPDATE_NEWER -> R.string.archive_update_newer
    ZipUpdateMode.SKIP_ALL -> R.string.archive_update_skip_all
}

/** 重命名校验失败原因 → 文案。 */
internal fun ZipRenameError.labelRes(): Int = when (this) {
    ZipRenameError.EMPTY -> R.string.archive_rename_empty
    ZipRenameError.TRAILING_SLASH -> R.string.archive_rename_trailing_slash
    ZipRenameError.PARENT_REF -> R.string.archive_rename_parent_ref
    ZipRenameError.ILLEGAL_CHAR -> R.string.archive_rename_illegal
}

/** 压缩级别下拉（压缩对话框与「添加到压缩包」共用一列）。 */
@Composable
internal fun CompressLevelRow(
    selected: ZipCompressLevel,
    enabled: Boolean,
    onSelect: (ZipCompressLevel) -> Unit
) {
    var menuOpen by remember { mutableStateOf(false) }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 8.dp)
    ) {
        Text(
            text = stringResource(R.string.compress_level),
            modifier = Modifier.padding(end = 8.dp)
        )
        TextButton(onClick = { menuOpen = true }, enabled = enabled) {
            Text(stringResource(selected.labelRes()))
        }
        DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            for (level in ZipCompressLevel.entries) {
                DropdownMenuItem(
                    text = { Text(stringResource(level.labelRes())) },
                    onClick = {
                        menuOpen = false
                        onSelect(level)
                    }
                )
            }
        }
    }
}

/**
 * 压缩对话框 — 支持多格式选择。
 */
@Composable
fun CompressDialog(
    files: List<File>,
    targetDir: File,
    onDismiss: () -> Unit,
    onSuccess: () -> Unit,
    onRequestStorageAccess: () -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val feedback = LocalFeedback.current
    var selectedFormat by remember { mutableStateOf(ArchiveFormat.ZIP) }
    var formatMenuOpen by remember { mutableStateOf(false) }
    var selectedLevel by remember { mutableStateOf(ZipCompressLevel.NORMAL) }

    val defaultName = if (files.size == 1) {
        "${files[0].nameWithoutExtension}.zip"
    } else {
        "archive.zip"
    }
    var archiveName by remember { mutableStateOf(defaultName) }
    var processing by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = { if (!processing) onDismiss() },
        title = { Text(stringResource(R.string.compress_title)) },
        text = {
            Column {
                // 格式选择行
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 8.dp)
                ) {
                    Text(
                        text = stringResource(R.string.compress_format),
                        modifier = Modifier.padding(end = 8.dp)
                    )
                    TextButton(
                        onClick = { formatMenuOpen = true },
                        enabled = !processing
                    ) {
                        Text(selectedFormat.displayName())
                    }
                    DropdownMenu(
                        expanded = formatMenuOpen,
                        onDismissRequest = { formatMenuOpen = false }
                    ) {
                        for (fmt in CREATABLE_FORMATS) {
                            DropdownMenuItem(
                                text = { Text(fmt.displayName()) },
                                onClick = {
                                    formatMenuOpen = false
                                    if (fmt != selectedFormat) {
                                        selectedFormat = fmt
                                        archiveName = adjustExtension(archiveName, fmt)
                                    }
                                }
                            )
                        }
                    }
                }
                OutlinedTextField(
                    value = archiveName,
                    onValueChange = { archiveName = it },
                    label = { Text(stringResource(R.string.compress_name)) },
                    enabled = !processing,
                    modifier = Modifier.fillMaxWidth()
                )
                // 压缩级别：7 档 + APK 模式（MT §4）；TAR 家族没有级别概念，只在 ZIP 下显示
                if (selectedFormat == ArchiveFormat.ZIP) {
                    CompressLevelRow(
                        selected = selectedLevel,
                        enabled = !processing,
                        onSelect = { selectedLevel = it }
                    )
                    if (selectedLevel == ZipCompressLevel.APK_AUTO) {
                        Text(
                            text = stringResource(R.string.compress_level_apk_hint),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                if (processing) {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 16.dp)
                    )
                    // 进度副行：进度条继续说「在打包」，这里只补一句
                    Text(
                        text = stringResource(R.string.archive_packing_sub),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 6.dp)
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (archiveName.isBlank()) {
                        feedback.error(R.string.compress_name_empty)
                        return@TextButton
                    }
                    // Android 11+ 预检查：未获授"所有文件访问权限"时直接引导用户去设置页
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                        && !Environment.isExternalStorageManager()) {
                        toastErrorWithSub(context, context.getString(R.string.storage_permission_required), R.string.error_permission_sub)
                        onRequestStorageAccess()
                        return@TextButton
                    }
                    processing = true
                    scope.launch {
                        val target = File(targetDir, archiveName)
                        try {
                            val success = ArchiveUtils.compressArchive(files, target, selectedFormat, selectedLevel)
                            processing = false
                            if (success) {
                                feedback.success(R.string.compress_success)
                                onSuccess()
                                onDismiss()
                            } else {
                                feedback.error(R.string.compress_failed)
                            }
                        } catch (e: MissingBinaryException) {
                            processing = false
                            feedback.error(R.string.error_binary_missing)
                        } catch (e: ArchiveWriteBlockedException) {
                            // 路径 + 原因原样给用户：受限目录的失败必须能拿去搜
                            processing = false
                            toastErrorWithSub(
                                context,
                                context.getString(R.string.error_selinux_root_bridge, e.targetPath),
                                R.string.error_root_sub
                            )
                            AppLog.w("ArchiveDialog", "compress blocked: ${e.message}")
                        } catch (e: RootExecuteException) {
                            processing = false
                            toastErrorWithSub(context, context.getString(R.string.error_root_failed), R.string.error_root_sub)
                        } catch (e: Exception) {
                            processing = false
                            AppLog.e("ArchiveDialog", "Unexpected error", e)
                            feedback.error(R.string.error_generic)
                        }
                    }
                },
                enabled = !processing
            ) {
                Text(stringResource(R.string.ok))
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !processing
            ) {
                Text(stringResource(R.string.cancel))
            }
        }
    )
}

/**
 * 解压对话框 — 自动检测格式，支持所有归档类型。
 */
@Composable
fun ExtractDialog(
    zipFile: File,
    /** 解压目标父目录（调用方传当前栏目录） */
    baseDir: File,
    onDismiss: () -> Unit,
    onSuccess: () -> Unit,
    onRequestStorageAccess: () -> Unit = {}
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val feedback = LocalFeedback.current
    val detectedFormat = remember(zipFile) { ArchiveUtils.detectFormat(zipFile) }
    val needsRoot = remember(zipFile) { ArchiveUtils.needsRootForFormat(zipFile) }

    // 对于多后缀格式如 .tar.gz，nameWithoutExtension 只去掉 .gz，需要手动处理
    val defaultFolderName = remember(zipFile) {
        val name = zipFile.name
        val lower = name.lowercase()
        val base = when {
            lower.endsWith(".tar.gz") -> name.dropLast(7)
            lower.endsWith(".tar.bz2") -> name.dropLast(8)
            lower.endsWith(".tar.xz") -> name.dropLast(7)
            lower.endsWith(".tar.zst") -> name.dropLast(8)
            lower.endsWith(".tgz") -> name.dropLast(4)
            lower.endsWith(".tbz2") -> name.dropLast(5)
            lower.endsWith(".txz") -> name.dropLast(4)
            lower.endsWith(".tzst") -> name.dropLast(5)
            else -> zipFile.nameWithoutExtension
        }
        base.ifEmpty { zipFile.nameWithoutExtension }
    }

    var targetName by remember { mutableStateOf(defaultFolderName) }
    var processing by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = { if (!processing) onDismiss() },
        title = { Text(stringResource(R.string.extract_title)) },
        text = {
            Column {
                // 显示检测到的格式
                Text(
                    text = stringResource(R.string.extract_format_label, detectedFormat.displayName()),
                    modifier = Modifier.padding(bottom = 4.dp)
                )
                if (needsRoot) {
                    Text(
                        text = stringResource(R.string.extract_root_required),
                        modifier = Modifier.padding(bottom = 4.dp),
                        color = MaterialTheme.colorScheme.error
                    )
                }
                Text(
                    text = stringResource(R.string.extract_hint),
                    modifier = Modifier.padding(bottom = 8.dp)
                )
                OutlinedTextField(
                    value = targetName,
                    onValueChange = { targetName = it },
                    label = { Text(stringResource(R.string.extract_folder_name)) },
                    enabled = !processing,
                    modifier = Modifier.fillMaxWidth()
                )
                if (processing) {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 16.dp)
                    )
                    // 进度副行：进度条上说「在解包」，这里只补一句
                    Text(
                        text = stringResource(R.string.archive_unpacking_sub),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 6.dp)
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (targetName.isBlank()) {
                        feedback.error(R.string.extract_name_empty)
                        return@TextButton
                    }
                    // Android 11+ 预检查：未获授"所有文件访问权限"时直接引导用户去设置页
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
                        && !Environment.isExternalStorageManager()) {
                        toastErrorWithSub(context, context.getString(R.string.storage_permission_required), R.string.error_permission_sub)
                        onRequestStorageAccess()
                        return@TextButton
                    }
                    processing = true
                    scope.launch {
                        val targetDir = File(baseDir, targetName)
                        try {
                            val success = ArchiveUtils.extractArchive(zipFile, targetDir)
                            processing = false
                            if (success) {
                                feedback.success(R.string.extract_success)
                                onSuccess()
                                onDismiss()
                            } else {
                                feedback.error(R.string.extract_failed)
                            }
                        } catch (e: InsufficientWritePermissionException) {
                            processing = false
                            toastErrorWithSub(context, context.getString(R.string.extract_failed_permission), R.string.error_permission_sub)
                        } catch (e: MissingBinaryException) {
                            processing = false
                            feedback.error(R.string.error_binary_missing)
                        } catch (e: RootExecuteException) {
                            processing = false
                            toastErrorWithSub(context, context.getString(R.string.error_root_failed), R.string.error_root_sub)
                        } catch (e: Exception) {
                            processing = false
                            AppLog.e("ArchiveDialog", "Unexpected error", e)
                            feedback.error(R.string.error_generic)
                        }
                    }
                },
                enabled = !processing
            ) {
                Text(stringResource(R.string.ok))
            }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !processing
            ) {
                Text(stringResource(R.string.cancel))
            }
        }
    )
}
