package com.tencent.weishi.terminal

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tencent.weishi.R
import com.tencent.weishi.embedded.EmbeddedTermuxEnv
import com.tencent.weishi.root.RootShell
import com.tencent.weishi.util.ShellEscape
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.max
import kotlin.text.Charsets

private fun shellQuote(p: String): String = ShellEscape.shellSingleQuote(p)

/** 读取文件头（应用可读则用 File；否则 su+dd，与 RootShell 一致）。 */
private fun readFileHead(path: String, maxLen: Int): ByteArray? {
    require(maxLen in 1..8192)
    try {
        File(path).inputStream().use { ins ->
            val b = ByteArray(maxLen)
            val n = ins.read(b)
            if (n <= 0) return null
            return b.copyOf(n)
        }
    } catch (_: Exception) {
    }
    if (RootShell.isAvailable()) {
        return RootShell.readFilePrefixAsRoot(path, maxLen)
    }
    return null
}

private fun elfMagic(b: ByteArray): Boolean =
    b.size >= 4 &&
        b[0] == 0x7f.toByte() && b[1] == 0x45.toByte() && b[2] == 0x4c.toByte() && b[3] == 0x46.toByte()

/**
 * 魔改/菜单程序常以 `.sh` 后缀分发，实为 ELF。
 * `/data/adb` 等路径应用 UID 无法 [File] 直读，会误判成「脚本」→ 走 bash → `cannot execute binary file`。
 */
private fun fileMagicIsElf(path: String): Boolean = readFileHead(path, 4)?.let { elfMagic(it) } == true

private fun firstTextLineFromHead(head: ByteArray): String? {
    var end = head.size
    for (i in head.indices) {
        val c = head[i]
        if (c == '\n'.code.toByte() || c == '\r'.code.toByte()) {
            end = i
            break
        }
    }
    if (end <= 0) return null
    return try {
        String(head, 0, end, Charsets.UTF_8).trimStart('\uFEFF').trimEnd('\r')
    } catch (_: Exception) {
        null
    }
}

private enum class PendingExecKind {
    /** 魔改 ELF，扩展名常为 .sh */
    ELF_BINARY,
    /** bash/zsh 或无 shebang 的 .sh（交互菜单多依赖 bash + TTY） */
    SHELL_BASH,
    /** POSIX sh / dash / mksh 等 */
    SHELL_POSIX,
    /** python/perl 等，走原有多路解释器链 */
    OTHER
}

private fun defaultExecKindForPath(path: String): PendingExecKind =
    if (path.endsWith(".sh", ignoreCase = true)) PendingExecKind.SHELL_BASH else PendingExecKind.OTHER

/**
 * 根据魔数 + shebang + 扩展名判断执行方式。
 * `/data/adb` 等路径依赖 [readFileHead] 经 root 读头。
 */
private fun classifyPendingExecPath(path: String): PendingExecKind {
    val head4 = readFileHead(path, 4)
    if (head4 != null && elfMagic(head4)) return PendingExecKind.ELF_BINARY
    if (path.endsWith(".sh", ignoreCase = true) && head4 != null) {
        return PendingExecKind.SHELL_BASH
    }
    val head = readFileHead(path, 128) ?: return defaultExecKindForPath(path)
    if (elfMagic(head)) return PendingExecKind.ELF_BINARY
    val line = firstTextLineFromHead(head) ?: return defaultExecKindForPath(path)
    if (!line.startsWith("#!")) return defaultExecKindForPath(path)
    val she = line.removePrefix("#!").trim().lowercase()
    if (she.contains("python") || she.contains("perl")) return PendingExecKind.OTHER
    if (she.contains("bash") || she.contains("zsh")) return PendingExecKind.SHELL_BASH
    if (she.startsWith("/usr/bin/env ") || she.startsWith("/bin/env ")) {
        val arg = she.substringAfter("env ").trim().split(Regex("\\s+")).firstOrNull()?.lowercase().orEmpty()
        if (arg.contains("bash") || arg.contains("zsh")) return PendingExecKind.SHELL_BASH
        if (arg == "sh" || arg.endsWith("/sh") || arg.contains("dash") || arg.contains("ash")) {
            return PendingExecKind.SHELL_POSIX
        }
    }
    if (she.contains("dash") || she.contains("/bin/sh") || she.contains("/system/bin/sh") ||
        she.contains("mksh") || she.contains("/ash")
    ) {
        if (she.contains("bash")) return PendingExecKind.SHELL_BASH
        return PendingExecKind.SHELL_POSIX
    }
    return defaultExecKindForPath(path)
}

/** 剥离 CSI/OSC，便于 Compose Text 显示 TUI 中的可读文本（非完整 VT 仿真）。 */
private val ansiCsiPattern = Regex("""\u001B\[[\d;?]*[A-Za-z]""")
private val ansiOscPattern = Regex("""\u001B\][^\u0007]*\u0007""")

private fun sanitizeTerminalOutputForText(chunk: String, keepAnsi: Boolean = false): String {
    if (chunk.isEmpty()) return chunk
    var t = chunk.replace("\r\n", "\n").replace('\r', '\n')
    if (!keepAnsi) {
        t = ansiCsiPattern.replace(t, "")
    }
    t = ansiOscPattern.replace(t, "")
    return t
}

/**
 * 交互菜单依赖 `script -q -c`；PROG 用 [WISHI_CMD]（base64 注入），避免 `-c "bash "$V""` 被 shell 截断。
 */
private fun appendExecWithPseudoTty(sb: StringBuilder, busyboxQuoted: String) {
    sb.append("if [ -x ").append(busyboxQuoted).append(" ]; then ")
    sb.append(busyboxQuoted).append(" script -q -c \"\$WISHI_CMD\" /dev/null 2>&1")
    sb.append("; elif command -v script >/dev/null 2>&1; then ")
    sb.append("script -q -c \"\$WISHI_CMD\" /dev/null 2>&1")
    sb.append("; else eval \"\$WISHI_CMD\" 2>&1; fi")
}

private fun buildExecShellCommand(
    pendingPath: String,
    kind: PendingExecKind,
    bundledBash: String?
): String {
    val q = ShellEscape.shellSingleQuote(pendingPath)
    return when (kind) {
        PendingExecKind.ELF_BINARY -> q
        PendingExecKind.SHELL_BASH ->
            if (bundledBash != null) "${ShellEscape.shellSingleQuote(bundledBash)} $q" else "bash $q"
        PendingExecKind.SHELL_POSIX -> "sh $q"
        PendingExecKind.OTHER ->
            if (bundledBash != null) "${ShellEscape.shellSingleQuote(bundledBash)} $q" else "bash $q"
    }
}

/**
 * 生成交互 shell 执行命令。
 */
private fun buildRunPendingPathCommand(
    pendingPath: String,
    workDir: String,
    bundledBash: String?,
    embeddedUsrBin: String,
    runAsRoot: Boolean,
    termColumns: Int,
    termRows: Int
): String {
    val kind = classifyPendingExecPath(pendingPath)
    val busyboxAbs = File(embeddedUsrBin, "busybox").absolutePath
    val busyboxQuoted = shellQuote(busyboxAbs)
    val cwdAssign = ShellEscape.shellAssignPathFromBase64("WISHI_CWD", workDir, busyboxAbs)
    val cwdRef = ShellEscape.shellExpandVar("WISHI_CWD")
    val pathQuoted = ShellEscape.shellSingleQuote(pendingPath)
    val execCmd = buildExecShellCommand(pendingPath, kind, bundledBash)
    val cmdAssign = ShellEscape.shellAssignCommandFromBase64("WISHI_CMD", execCmd, busyboxAbs)
    val binDir = shellQuote(embeddedUsrBin)
    return buildString {
        append("export PATH=").append(binDir).append(":\$PATH; ")
        if (runAsRoot) {
            append("export PATH=").append(shellQuote(com.tencent.weishi.root.SuResolver.rootPathEnv()))
                .append(":\$PATH; ")
        }
        append("export TERM=xterm-256color COLUMNS=").append(termColumns.coerceIn(40, 200))
            .append(" LINES=").append(termRows.coerceIn(20, 120)).append("; ")
        append(cwdAssign).append("; ")
        append(cmdAssign).append("; ")
        append("cd ").append(cwdRef).append(" && ")
        append("chmod +x ").append(pathQuoted).append(" 2>/dev/null && ")
        appendExecWithPseudoTty(this, busyboxQuoted)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TerminalScreen(
    prefs: TerminalPreferences,
    initialCwd: String,
    pendingScriptPath: String = "",
    runScriptAsRoot: Boolean = false,
    scriptExtensionEnv: Boolean = false,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val sysClipboard = remember {
        context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    }

    val output = remember { StringBuilder() }
    val scroll = rememberScrollState()
    var outputVersion by remember { mutableStateOf(0) }
    var input by remember { mutableStateOf("") }
    var draftInput by remember { mutableStateOf("") }
    var scriptExecuted by remember { mutableStateOf(false) }

    val history = remember { mutableStateListOf<String>() }
    var historyIndex by remember { mutableStateOf(-1) }

    var showSettings by remember { mutableStateOf(false) }
    var fontSp by remember { mutableStateOf(prefs.fontSizeSp) }
    val inputFocus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current

    val embeddedBin = remember(context) { File(context.filesDir, "termux/usr/bin").absolutePath }
    val embeddedPrefix = remember(context) { File(context.filesDir, "termux/usr").absolutePath }
    val embeddedTmp = remember(context) { context.cacheDir.absolutePath }
    val cfg = LocalConfiguration.current
    val termCols = remember(cfg) { max(40, cfg.screenWidthDp / 6).coerceAtMost(200) }
    val termRows = remember(cfg) { max(20, cfg.screenHeightDp / 14).coerceAtMost(120) }
    val scriptMenuMode = pendingScriptPath.isNotBlank()

    val shell = remember(runScriptAsRoot, embeddedBin, termCols, termRows, scriptMenuMode) {
        ShellSession(
            useRootInteractiveShell = runScriptAsRoot,
            pathLeading = embeddedBin,
            embeddedPrefix = embeddedPrefix,
            embeddedTmp = embeddedTmp,
            termColumns = termCols,
            termRows = termRows,
            onOutput = { chunk ->
                output.append(sanitizeTerminalOutputForText(chunk, keepAnsi = scriptMenuMode))
                outputVersion++
            },
            onExit = { code ->
                output.append("\n[进程结束 退出码=$code]\n")
                outputVersion++
            }
        )
    }

    DisposableEffect(shell) {
        onDispose { shell.destroy() }
    }

    LaunchedEffect(shell, initialCwd, scriptExtensionEnv, pendingScriptPath, runScriptAsRoot) {
        if (!EmbeddedTermuxEnv.isReady(context)) {
            EmbeddedTermuxEnv.ensureExtracted(context)
        }
        withContext(Dispatchers.IO) {
            if (runScriptAsRoot && RootShell.isAvailable()) {
                RootShell.suInteractiveArgv()
            }
        }
        shell.start()
        delay(40)
        if (scriptExtensionEnv || runScriptAsRoot) {
            shell.send(
                "export PATH=/sbin:/sbin/su:/su/bin:/su/xbin:/system/sbin:/system/bin:/system/xbin:/vendor/bin:/product/bin:$" + "PATH"
            )
        }
        if (pendingScriptPath.isNotBlank() && !scriptExecuted) {
            scriptExecuted = true
            val bundledBashPath = EmbeddedTermuxEnv.bashPath(context)
            val execKind = classifyPendingExecPath(pendingScriptPath)
            val runCmd = buildRunPendingPathCommand(
                pendingPath = pendingScriptPath,
                workDir = initialCwd,
                bundledBash = bundledBashPath,
                embeddedUsrBin = embeddedBin,
                runAsRoot = runScriptAsRoot,
                termColumns = termCols,
                termRows = termRows
            )
            com.tencent.weishi.util.AppLog.d(
                "WeishiTerminal",
                "runScript cwd=${shellQuote(initialCwd)} root=$runScriptAsRoot extEnv=$scriptExtensionEnv " +
                    "execKind=$execKind cmdLen=${runCmd.length}"
            )
            shell.send(runCmd)
        } else {
            shell.send("cd ${shellQuote(initialCwd)}")
            shell.send("export PS1='\u0024 '")
        }
    }

    LaunchedEffect(outputVersion) {
        delay(16)
        scroll.scrollTo(scroll.maxValue)
    }

    fun submitCommand(raw: String) {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return
        history.remove(trimmed)
        history.add(trimmed)
        if (history.size > 200) history.removeAt(0)
        historyIndex = history.size
        shell.send(trimmed)
        // 不需要手动添加到输出，shell 会自己回显
        outputVersion++
        input = ""
        draftInput = ""
    }

    LaunchedEffect(input) {
        if (historyIndex >= history.size) {
            draftInput = input
        }
    }

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .imePadding(),
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(stringResource(R.string.terminal_title))
                        Text(
                            stringResource(R.string.terminal_subtitle_path, initialCwd),
                            style = MaterialTheme.typography.labelSmall,
                            maxLines = 2
                        )
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                    }
                },
                actions = {
                    TextButton(onClick = {
                        val clip = ClipData.newPlainText("term", output.toString())
                        sysClipboard.setPrimaryClip(clip)
                    }) {
                        Text(stringResource(R.string.terminal_copy_out))
                    }
                    TextButton(onClick = {
                        val t = sysClipboard.primaryClip?.getItemAt(0)?.coerceToText(context).toString()
                        if (t.isNotBlank()) {
                            input = input + t
                        }
                    }) {
                        Text(stringResource(R.string.terminal_paste_clip))
                    }
                    TextButton(onClick = { showSettings = true }) {
                        Text(stringResource(R.string.terminal_settings))
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surfaceVariant
                )
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .background(prefs.backgroundColor())
        ) {
            Text(
                text = output.toString(),
                color = prefs.foregroundColor(),
                fontSize = fontSp.sp,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(scroll)
                    .padding(8.dp)
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    stringResource(R.string.terminal_prompt),
                    color = prefs.foregroundColor(),
                    fontSize = fontSp.sp
                )
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp, max = 120.dp)
                        .focusRequester(inputFocus),
                    textStyle = androidx.compose.ui.text.TextStyle(
                        color = prefs.foregroundColor(),
                        fontSize = fontSp.sp
                    ),
                    singleLine = false,
                    maxLines = 5,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(
                        onSend = {
                            if (input.isNotBlank()) {
                                submitCommand(input)
                            }
                            keyboard?.hide()
                        }
                    ),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = prefs.foregroundColor(),
                        unfocusedTextColor = prefs.foregroundColor(),
                        focusedBorderColor = prefs.foregroundColor().copy(alpha = 0.85f),
                        unfocusedBorderColor = prefs.foregroundColor().copy(alpha = 0.45f),
                        cursorColor = prefs.foregroundColor(),
                        focusedContainerColor = Color.Transparent,
                        unfocusedContainerColor = Color.Transparent
                    )
                )
                Button(onClick = {
                    submitCommand(input)
                    keyboard?.hide()
                }) {
                    Text(stringResource(R.string.terminal_run))
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 4.dp, vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                val fg = prefs.foregroundColor()
                val quick = listOf("0", "1", "y", "n", "Y", "N", " ")
                quick.forEach { key ->
                    TextButton(
                        onClick = {
                            shell.send(key)
                            inputFocus.requestFocus()
                            keyboard?.show()
                        },
                        modifier = Modifier.padding(horizontal = 2.dp)
                    ) {
                        Text(
                            if (key == " ") stringResource(R.string.terminal_key_space) else key,
                            color = fg,
                            fontSize = 14.sp
                        )
                    }
                }
                TextButton(
                    onClick = {
                        shell.sendNewline()
                        inputFocus.requestFocus()
                    }
                ) {
                    Text(stringResource(R.string.terminal_key_enter), color = fg, fontSize = 14.sp)
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                TextButton(
                    onClick = {
                        if (history.isEmpty()) return@TextButton
                        if (historyIndex >= history.size) historyIndex = history.lastIndex
                        else historyIndex = (historyIndex - 1).coerceAtLeast(0)
                        val s = history[historyIndex]
                        input = s
                    }
                ) {
                    Text(stringResource(R.string.terminal_hist_up))
                }
                TextButton(
                    onClick = {
                        if (history.isEmpty()) return@TextButton
                        if (historyIndex < history.lastIndex) {
                            historyIndex++
                            val s = history[historyIndex]
                            input = s
                        } else {
                            historyIndex = history.size
                            input = draftInput
                        }
                    }
                ) {
                    Text(stringResource(R.string.terminal_hist_down))
                }
            }
        }
    }

    if (showSettings) {
        AlertDialog(
            onDismissRequest = { showSettings = false },
            title = { Text(stringResource(R.string.terminal_settings)) },
            text = {
                Column {
                    Text(stringResource(R.string.terminal_font_size))
                    Slider(
                        value = fontSp,
                        onValueChange = {
                            fontSp = it
                            prefs.fontSizeSp = it
                        },
                        valueRange = 8f..24f,
                        steps = 15
                    )
                    Text(stringResource(R.string.terminal_colors))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = {
                            prefs.backgroundColorArgb = 0xFF0D1117L
                            prefs.foregroundColorArgb = 0xFF58A6FFL
                        }) { Text("GitHub") }
                        TextButton(onClick = {
                            prefs.backgroundColorArgb = 0xFF1E1E1EL
                            prefs.foregroundColorArgb = 0xFFD4D4D4L
                        }) { Text("VS") }
                        TextButton(onClick = {
                            prefs.backgroundColorArgb = 0xFF2B2B2BL
                            prefs.foregroundColorArgb = 0xFF4EC9B0L
                        }) { Text("MT") }
                    }
                    Text(
                        stringResource(R.string.terminal_note_colors),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showSettings = false }) {
                    Text(stringResource(R.string.ok))
                }
            }
        )
    }
}
