package com.tencent.weishi.core.terminal

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.ApplicationInfo
import android.util.Log
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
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
import androidx.compose.runtime.rememberCoroutineScope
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
import com.tencent.weishi.core.common.ShellEscape
import com.tencent.weishi.core.prefs.TerminalPrefs
import com.tencent.weishi.core.res.R
import com.tencent.weishi.core.root.RootShell
import com.tencent.weishi.core.termux.EmbeddedTermuxEnv
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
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

/**
 * 单条命令：只负责「用哪个解释器跑这个路径」。
 * [bundledBash] 由上游保证非 null —— 这台设备没有系统 bash，
 * 回退裸 `bash <path>` 必然 exit 127，且与脚本自身报错无法区分。
 */
private fun buildExecShellCommand(
    pendingPath: String,
    kind: PendingExecKind,
    bundledBash: String
): String {
    val q = ShellEscape.shellSingleQuote(pendingPath)
    return when (kind) {
        PendingExecKind.ELF_BINARY -> q
        PendingExecKind.SHELL_BASH -> "${ShellEscape.shellSingleQuote(bundledBash)} $q"
        PendingExecKind.SHELL_POSIX -> "sh $q"
        PendingExecKind.OTHER -> "${ShellEscape.shellSingleQuote(bundledBash)} $q"
    }
}

/** 内置运行时缺失时只发这一条 echo（echo 是 shell 内建，不依赖 busybox）。 */
private fun buildMissingRuntimeHintCommand(
    expectedBash: String,
    expectedBusybox: String,
    bashOk: Boolean,
    busyboxOk: Boolean
): String {
    val missing = buildList {
        if (!bashOk) add("bash")
        if (!busyboxOk) add("busybox")
    }.joinToString(" / ")
    val msg = "内置 shell 未就绪：缺少 $missing（$expectedBash ｜ $expectedBusybox 不存在或不可执行）。" +
        "已尝试自动解压仍未成功，请到「设置 → 重新解压内置 shell」查看原因后重试。"
    return "echo " + ShellEscape.shellSingleQuote(msg)
}

/** 非 root 且文件不可读时，把 mode/owner 一并说清（原来被 2>/dev/null 吞掉了）。 */
private fun buildUnreadableHintCommand(path: String): String {
    val perms = try {
        RootShell.statPermissions(path)
    } catch (_: Exception) {
        null
    }
    val parts = perms?.trim()?.split(Regex("\\s+")).orEmpty()
    val mode = parts.getOrNull(0)?.takeIf { it.isNotBlank() }
    val owner = parts.getOrNull(1)?.takeIf { it.isNotBlank() }
    val meta = listOfNotNull(mode?.let { "mode=$it" }, owner?.let { "owner=$it" }).joinToString(" ")
    val detail = if (meta.isEmpty()) "" else "（$meta）"
    val msg = "文件不可读$detail：$path；需要 root 或 chmod 755 后重试（当前为普通用户，读不到该路径）。"
    return "echo " + ShellEscape.shellSingleQuote(msg)
}

/**
 * 生成交互 shell 执行命令。
 *
 * 两道前置检查，任一不过就只回显一条中文提示、**不发真实执行命令**：
 * 1. 内置 bash/busybox 是否就位（这台设备没有系统 bash，链条第一步又是 busybox）；
 * 2. 非 root 运行时可读性（不可读时 chmod 也必然 Permission denied）。
 */
private fun buildRunPendingPathCommand(
    pendingPath: String,
    workDir: String,
    bundledBash: String?,
    bundledBusybox: String?,
    embeddedUsrBin: String,
    runAsRoot: Boolean,
    termColumns: Int,
    termRows: Int,
    execKind: PendingExecKind
): String {
    val expectedBash = File(embeddedUsrBin, "bash").absolutePath
    val expectedBusybox = File(embeddedUsrBin, "busybox").absolutePath
    if (bundledBash == null || bundledBusybox == null) {
        com.tencent.weishi.core.common.AppLog.w(
            "WeishiTerminal",
            "bashPath=${bundledBash ?: "null"} busybox=${bundledBusybox ?: "null"}，" +
                "拒绝执行并回显提示: $pendingPath"
        )
        return buildMissingRuntimeHintCommand(
            expectedBash = expectedBash,
            expectedBusybox = expectedBusybox,
            bashOk = bundledBash != null,
            busyboxOk = bundledBusybox != null
        )
    }
    if (!runAsRoot && !File(pendingPath).canRead()) {
        return buildUnreadableHintCommand(pendingPath)
    }

    val kind = execKind
    val busyboxAbs = bundledBusybox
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
            append("export PATH=").append(shellQuote(com.tencent.weishi.core.root.SuResolver.rootPathEnv()))
                .append(":\$PATH; ")
        }
        append("export TERM=xterm-256color COLUMNS=").append(termColumns.coerceIn(40, 200))
            .append(" LINES=").append(termRows.coerceIn(20, 120)).append("; ")
        append(cwdAssign).append("; ")
        append(cmdAssign).append("; ")
        append("cd ").append(cwdRef).append(" && ")
        // 不再 2>/dev/null：chmod 真出错就让它在终端里说出来
        append("chmod +x ").append(pathQuoted).append(" && ")
        appendExecWithPseudoTty(this, busyboxQuoted)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TerminalScreen(
    prefs: TerminalPrefs,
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
    // P2：内置运行时缺失时，用户唯一能自救的入口就是这一行
    val uiScope = rememberCoroutineScope()
    var reextractBusy by remember { mutableStateOf(false) }
    var reextractMsg by remember { mutableStateOf("") }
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
            // 解压失败不该把终端整块打崩：原子解压已保证旧运行时还在，
            // 真失败就由下面的执行命令回显中文提示。
            runCatching { EmbeddedTermuxEnv.ensureExtracted(context) }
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
            // 解析运行时 + 判类型 + 拼命令全部放 IO：
            // 其中任何一步都可能走 su（最长十几秒），绝不能落在主线程。
            val runCmd = withContext(Dispatchers.IO) {
                var bash = EmbeddedTermuxEnv.bashPath(context)
                var busybox = EmbeddedTermuxEnv.busyboxPath(context)
                if (bash == null || busybox == null) {
                    // 运行时缺失（清数据 / 解压中断）时同步重试一次；
                    // 仍缺就由 buildRunPendingPathCommand 回显中文提示，绝不发裸 bash。
                    runCatching { EmbeddedTermuxEnv.ensureExtractedBlocking(context) }
                    bash = EmbeddedTermuxEnv.bashPath(context)
                    busybox = EmbeddedTermuxEnv.busyboxPath(context)
                }
                val execKind = classifyPendingExecPath(pendingScriptPath)
                val cmd = buildRunPendingPathCommand(
                    pendingPath = pendingScriptPath,
                    workDir = initialCwd,
                    bundledBash = bash,
                    bundledBusybox = busybox,
                    embeddedUsrBin = embeddedBin,
                    runAsRoot = runScriptAsRoot,
                    termColumns = termCols,
                    termRows = termRows,
                    execKind = execKind
                )
                com.tencent.weishi.core.common.AppLog.d(
                    "WeishiTerminal",
                    "runScript cwd=${shellQuote(initialCwd)} root=$runScriptAsRoot extEnv=$scriptExtensionEnv " +
                        "execKind=$execKind bash=${bash ?: "null"} busybox=${busybox ?: "null"} " +
                        "cmdLen=${cmd.length}"
                )
                cmd
            }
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

    // 输入变化时也自动滚动到底部，确保实时输入行始终可见
    LaunchedEffect(input) {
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
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .clickable {
                        inputFocus.requestFocus()
                        keyboard?.show()
                    }
            ) {
                // 首屏欢迎语：纯 Compose 展示层，不写进 shell 初始化（避免再把 1/y 脏行送进 pty）
                if (outputVersion == 0 && output.isEmpty()) {
                    Column(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = stringResource(R.string.terminal_welcome_title),
                            color = prefs.foregroundColor(),
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            text = stringResource(R.string.terminal_welcome_sub),
                            color = prefs.foregroundColor().copy(alpha = 0.6f),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(top = 6.dp)
                        )
                    }
                }
                Text(
                    text = output.toString() + if (input.isNotEmpty()) "$ $input" else "",
                    color = prefs.foregroundColor(),
                    fontSize = fontSp.sp,
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(scroll)
                        .padding(8.dp)
                )
            }

            // 隐藏输入框：不可见但可聚焦，用于捕获键盘输入
            BasicTextField(
                value = input,
                onValueChange = { input = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 1.dp)
                    .focusRequester(inputFocus),
                textStyle = androidx.compose.ui.text.TextStyle(
                    color = Color.Transparent,
                    fontSize = 1.sp
                ),
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(
                    onSend = {
                        if (input.isNotBlank()) {
                            submitCommand(input)
                        }
                    }
                )
            )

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
                    Text(
                        stringResource(R.string.terminal_runtime_title),
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.padding(top = 12.dp)
                    )
                    // 副行只补充说明，真正的操作入口还是下面这个「重新解压」按钮
                    Text(
                        stringResource(R.string.error_shell_sub),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TextButton(
                            enabled = !reextractBusy,
                            onClick = {
                                reextractBusy = true
                                reextractMsg = context.getString(R.string.terminal_reextract_running)
                                uiScope.launch {
                                    val result = withContext(Dispatchers.IO) {
                                        runCatching {
                                            val bash = EmbeddedTermuxEnv.ensureExtractedBlocking(
                                                context,
                                                force = true
                                            )
                                            val busybox = EmbeddedTermuxEnv.busyboxPath(context)
                                            if (bash != null && busybox != null) {
                                                "成功：\nbash=$bash\nbusybox=$busybox"
                                            } else {
                                                "失败：解压后仍缺可执行文件\n" +
                                                    "bash=${bash ?: "缺失"}\n" +
                                                    "busybox=${busybox ?: "缺失"}"
                                            }
                                        }.getOrElse { e ->
                                            "失败：${e.message ?: e::class.java.simpleName}\n" +
                                                "旧运行时已保留（原子解压，不会越修越坏）"
                                        }
                                    }
                                    reextractMsg = result
                                    reextractBusy = false
                                }
                            }
                        ) {
                            Text(stringResource(R.string.terminal_reextract_shell))
                        }
                    }
                    if (reextractMsg.isNotEmpty()) {
                        Text(
                            reextractMsg,
                            // 字号只走 bodySmall（12sp），不再叠一层裸 sp
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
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
