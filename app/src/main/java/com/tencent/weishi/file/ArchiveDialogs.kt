package com.tencent.weishi.file

import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.tencent.weishi.R
import kotlinx.coroutines.launch
import java.io.File

/**
 * 压缩对话框
 */
@Composable
fun CompressDialog(
    files: List<File>,
    targetDir: File,
    onDismiss: () -> Unit,
    onSuccess: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var zipName by remember {
        mutableStateOf(
            if (files.size == 1) "${files[0].nameWithoutExtension}.zip"
            else "archive.zip"
        )
    }
    var processing by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = { if (!processing) onDismiss() },
        title = { Text(stringResource(R.string.compress_title)) },
        text = {
            Column {
                OutlinedTextField(
                    value = zipName,
                    onValueChange = { zipName = it },
                    label = { Text(stringResource(R.string.compress_name)) },
                    enabled = !processing,
                    modifier = Modifier.fillMaxWidth()
                )
                if (processing) {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 16.dp)
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (zipName.isBlank()) {
                        Toast.makeText(context, R.string.compress_name_empty, Toast.LENGTH_SHORT).show()
                        return@TextButton
                    }
                    processing = true
                    scope.launch {
                        val targetZip = File(targetDir, zipName)
                        val success = ArchiveUtils.compressToZip(files, targetZip)
                        processing = false
                        if (success) {
                            Toast.makeText(context, R.string.compress_success, Toast.LENGTH_SHORT).show()
                            onSuccess()
                            onDismiss()
                        } else {
                            Toast.makeText(context, R.string.compress_failed, Toast.LENGTH_LONG).show()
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
 * 解压对话框
 */
@Composable
fun ExtractDialog(
    zipFile: File,
    currentDir: File,
    onDismiss: () -> Unit,
    onSuccess: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var targetName by remember {
        mutableStateOf(zipFile.nameWithoutExtension)
    }
    var processing by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = { if (!processing) onDismiss() },
        title = { Text(stringResource(R.string.extract_title)) },
        text = {
            Column {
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
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    if (targetName.isBlank()) {
                        Toast.makeText(context, R.string.extract_name_empty, Toast.LENGTH_SHORT).show()
                        return@TextButton
                    }
                    processing = true
                    scope.launch {
                        val targetDir = File(currentDir, targetName)
                        val success = ArchiveUtils.extractZip(zipFile, targetDir)
                        processing = false
                        if (success) {
                            Toast.makeText(context, R.string.extract_success, Toast.LENGTH_SHORT).show()
                            onSuccess()
                            onDismiss()
                        } else {
                            Toast.makeText(context, R.string.extract_failed, Toast.LENGTH_LONG).show()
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
