package com.tencent.weishi.file

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tencent.weishi.core.res.R
import com.tencent.weishi.core.termux.EmbeddedTermuxEnv
import com.tencent.weishi.core.root.RootShell
import com.tencent.weishi.core.prefs.TerminalPrefs
import com.tencent.weishi.core.termux.TermuxRun
import com.tencent.weishi.file.ui.LocalFeedback
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun needsRootHintForPath(path: String): Boolean {
    val p = path.replace('\\', '/').lowercase()
    if (p == "/" || p.matches(Regex("^/(system|data|vendor|product|odm|oem|apex|proc|sys|dev|config)(/|$)"))) {
        return true
    }
    return p.startsWith("/data/") ||
        p.startsWith("/system/") ||
        p.startsWith("/vendor/") ||
        p.startsWith("/product/") ||
        p.contains("/adb/")
}

/** 脚本所在目录或路径需要 root 才能读写系统分区/根目录。 */
private fun needsRootForScript(file: File): Boolean {
    if (needsRootHintForPath(file.absolutePath)) return true
    val parent = file.parentFile?.absolutePath?.replace('\\', '/') ?: return false
    return needsRootHintForPath(parent)
}

/**
 * 点击 .sh 后的操作对话框：环境、ROOT、编辑、执行（对齐 MT 类管理器交互）。
 */
@Composable
internal fun ScriptRunDialog(
    file: File,
    terminalPrefs: TerminalPrefs,
    onDismiss: () -> Unit,
    onExecute: (cwd: String, scriptPath: String, runAsRoot: Boolean, extensionEnv: Boolean) -> Unit,
    /** 应用内文本编辑器（免跳转外部） */
    onEditBuiltin: (File) -> Unit
) {
    val context = LocalContext.current
    val uiScope = rememberCoroutineScope()
    val feedback = LocalFeedback.current
    /** 纯字符串判断（零子进程）：该路径 app uid 根本读不到，必须 root。 */
    val rootRequired = remember(file.path) { needsRootForScript(file) }
    var useRoot by remember(file.path) {
        mutableStateOf(terminalPrefs.scriptExecUseRoot || rootRequired)
    }
    /** root 可用性：null = 探测中。绝不在主线程同步探测 su（最长 2s）。 */
    var rootAvailable by remember(file.path) { mutableStateOf<Boolean?>(null) }

    androidx.compose.runtime.LaunchedEffect(file.path) {
        val available = withContext(Dispatchers.IO) {
            // 一次解压失败不该让对话框崩掉：原子解压已保证旧运行时还在
            runCatching {
                if (!EmbeddedTermuxEnv.isReady(context)) {
                    EmbeddedTermuxEnv.ensureExtractedBlocking(context)
                }
            }
            RootShell.isAvailable()
        }
        rootAvailable = available
        if (available && (rootRequired || terminalPrefs.scriptExecUseRoot || useRoot)) {
            withContext(Dispatchers.IO) { RootShell.suInteractiveArgv() }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(file.name, maxLines = 2) },
        text = {
            Column(
                Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(top = 4.dp)
            ) {
                Text(
                    stringResource(R.string.script_dialog_prompt),
                    style = MaterialTheme.typography.bodyMedium
                )
                if (useRoot && !rootRequired) {
                    Text(
                        stringResource(R.string.script_dialog_warn_root),
                        color = Color(0xFFD32F2F),
                        fontSize = 13.sp,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
                if (rootRequired) {
                    // /data/adb 是 700 root:root，app uid 连 cd 都进不去；
                    // 这里把「必须 root」写死，不再只给一句可被忽略的橙色提示。
                    Text(
                        if (rootAvailable == false) {
                            "该路径必须 root：当前未取得 root 权限，无法执行。"
                        } else {
                            "该路径必须 root（/data/adb 等目录 app 无法进入），已锁定为 ROOT 执行。"
                        },
                        color = if (rootAvailable == false) Color(0xFFD32F2F) else Color(0xFFFF9800),
                        fontSize = 13.sp,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(
                        checked = useRoot,
                        // 必须 root 的路径禁止取消勾选：取消只会换来一行 Permission denied
                        enabled = !rootRequired,
                        onCheckedChange = { v -> useRoot = v }
                    )
                    Text(
                        stringResource(R.string.script_use_root),
                        modifier = Modifier.padding(start = 4.dp)
                    )
                }
            }
        },
        confirmButton = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    TextButton(
                        onClick = {
                            terminalPrefs.scriptExecUseRoot = useRoot
                            feedback.success(R.string.script_prefs_saved)
                        }
                    ) {
                        Text(stringResource(R.string.script_btn_settings))
                    }
                    TextButton(
                        onClick = {
                            onEditBuiltin(file)
                            onDismiss()
                        }
                    ) {
                        Text(stringResource(R.string.script_btn_edit))
                    }
                    TextButton(
                        onClick = {
                            // 必须 root 的路径：无权时直接拦下，绝不放行到终端里只吐一行 Permission denied
                            if (rootRequired && rootAvailable == false) {
                                toastErrorWithSub(context, context.getString(R.string.script_root_required), R.string.error_root_sub)
                                return@TextButton
                            }
                            uiScope.launch {
                                if (rootRequired || useRoot) {
                                    val ok = rootAvailable
                                        ?: withContext(Dispatchers.IO) { RootShell.isAvailable() }
                                    rootAvailable = ok
                                    if (!ok) {
                                        toastErrorWithSub(
                                            context,
                                            context.getString(
                                                if (rootRequired) R.string.script_root_required
                                                else R.string.script_root_unavailable
                                            ),
                                            R.string.error_root_sub
                                        )
                                        return@launch
                                    }
                                    withContext(Dispatchers.IO) { RootShell.suInteractiveArgv() }
                                }
                                terminalPrefs.scriptExecUseRoot = useRoot
                                val cwd = file.parentFile?.absolutePath ?: "/"
                                val scriptPath = file.absolutePath
                                onExecute(cwd, scriptPath, useRoot, useRoot)
                                onDismiss()
                            }
                        }
                    ) {
                        Text(stringResource(R.string.script_btn_execute))
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        }
    )
}
