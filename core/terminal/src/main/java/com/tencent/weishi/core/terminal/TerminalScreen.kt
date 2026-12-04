package com.tencent.weishi.core.terminal

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.Configuration
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.tencent.weishi.core.common.ShellEscape
import com.tencent.weishi.core.prefs.TerminalPrefs
import com.tencent.weishi.core.res.R
import com.tencent.weishi.core.root.RootShell
import com.tencent.weishi.core.root.SuResolver
import com.tencent.weishi.core.terminal.pty.PtySession
import com.tencent.weishi.core.terminal.ui.PtyTerminalHandle
import com.tencent.weishi.core.terminal.ui.PtyTerminalView
import com.tencent.weishi.core.terminal.ui.TermSeq
import com.tencent.weishi.core.terminal.ui.TerminalKeyBar
import com.tencent.weishi.core.termux.EmbeddedTermuxEnv
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.text.Charsets

private fun shellQuote(p: String): String = ShellEscape.shellSingleQuote(p)

/** 探测字节数：够读到首行 shebang（含 `#!/data/data/.../bash` 这种长路径），也够判 4 字节魔数。 */
private const val HEAD_PROBE_BYTES = 256

/**
 * 经 su 硬读文件头：**不依赖 [RootShell.isAvailable]**。
 *
 * 旧路径 [readFileHead] 的第二段挂在 `RootShell.isAvailable()` 后面，这个布尔值会是
 * 缓存的 false（首启未授权时写过一次），一旦为 false 就整条返回 null，上层只能按扩展名
 * 猜成「脚本」→ `bash <ELF>` → `Exec format error` → code 255。
 */
private fun readFileHeadViaSu(path: String, maxLen: Int): ByteArray? =
    RootShell.readFilePrefixViaSu(path, maxLen)

/**
 * 读取文件头，三级回落：
 * 1. 普通 [File]（应用可读的路径零开销）；
 * 2. su 硬读（[readFileHeadViaSu]，不看任何缓存布尔值）；
 * 3. 旧的 RootShell 缓存判定路径（保底）。
 */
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
    readFileHeadViaSu(path, maxLen)?.let { if (it.isNotEmpty()) return it }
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

/**
 * 一条待执行路径的判定结果。
 *
 * [interpreter] 是 shebang 里写的解释器绝对路径（`#!/x/y/bash` → `/x/y/bash`）：
 * 执行链拿它做 `[ -x ]` 实探，决定「直接 exec」还是「内置 bash fallback」。
 * `#!/usr/bin/env xxx` 这种 PATH 查找形式无法预判，留 null。
 */
private data class PendingExec(
    val kind: PendingExecKind,
    val interpreter: String? = null
)

private fun defaultExecKindForPath(path: String): PendingExecKind =
    if (path.endsWith(".sh", ignoreCase = true)) PendingExecKind.SHELL_BASH else PendingExecKind.OTHER

/** shebang 行 → 解释器绝对路径；`env` 形式或相对名返回 null。 */
private fun shebangInterpreter(firstLine: String): String? {
    val she = firstLine.removePrefix("#!").trim()
    if (she.isEmpty()) return null
    val first = she.split(Regex("\\s+")).firstOrNull().orEmpty()
    if (first.isEmpty() || first == "env" || first.endsWith("/env")) return null
    return first.takeIf { it.startsWith("/") }
}

/** shebang 行 → 执行方式（不碰 IO）。 */
private fun shebangExecKind(line: String): PendingExecKind {
    val she = line.removePrefix("#!").trim().lowercase()
    if (she.contains("python") || she.contains("perl")) return PendingExecKind.OTHER
    if (she.contains("bash") || she.contains("zsh")) return PendingExecKind.SHELL_BASH
    if (she.startsWith("/usr/bin/env ") || she.startsWith("/bin/env ")) {
        val arg = she.substringAfter("env ").trim().split(Regex("\\s+")).firstOrNull().orEmpty()
        if (arg.contains("bash") || arg.contains("zsh")) return PendingExecKind.SHELL_BASH
        if (arg == "sh" || arg.endsWith("/sh") || arg.contains("dash") || arg.contains("ash")) {
            return PendingExecKind.SHELL_POSIX
        }
    }
    if (she.contains("dash") || she.contains("/bin/sh") || she.contains("/system/bin/sh") ||
        she.contains("mksh") || she.contains("/ash")
    ) {
        return if (she.contains("bash")) PendingExecKind.SHELL_BASH else PendingExecKind.SHELL_POSIX
    }
    return PendingExecKind.OTHER
}

/**
 * 根据魔数 + shebang + 扩展名判断执行方式；读不到头不再硬猜成「脚本」。
 *
 * 判定顺序：
 * 1. 头 4 字节是 `\x7fELF` → ELF（**这一步以前会因为 su 头读失败而漏判**）；
 * 2. 首行有 shebang → 按 shebang 的方言定 kind，并把解释器路径带出去实探；
 * 3. 无 shebang / 完全读不到头 → 按扩展名兜底，但执行链是「先试后 fallback」，
 *    猜错也不会一错到底（旧实现猜错就是 `bash <ELF>` → 255）。
 */
private fun classifyPendingExecPath(path: String): PendingExec {
    val head = readFileHead(path, HEAD_PROBE_BYTES)
    if (head != null && elfMagic(head)) return PendingExec(PendingExecKind.ELF_BINARY)
    val line = head?.let { firstTextLineFromHead(it) }
    if (line != null && line.startsWith("#!")) {
        return PendingExec(shebangExecKind(line), shebangInterpreter(line))
    }
    return PendingExec(defaultExecKindForPath(path))
}

/**
 * 执行收尾。
 *
 * 旧实现（`ProcessBuilder` 管道 + Compose Text）没有 tty，只能靠 `busybox script -q -c` 或系统
 * `script` 伪造一个；P4 起这条命令直接跑在 termux 的**真 PTY** 里（forkpty + `sh -i`），tty 语义
 * 由 PTY 本身提供，再套一层 `script` 反而有害：
 * - busybox 1.36 的 `script -c PROG` **不是** `sh -c`（usage 写的是 "Run PROG, not shell"）：
 *   它按空格切词后直接 exec，遇到 `'…/bash' '…/x.sh'` 这种带引号的路径必然 ENOENT，
 *   实测报 `script: sh: No such file or directory`，整条链死在最后一步；
 * - 真 PTY 里再开一层 pty 会让菜单程序的 winsize / 前台进程组归属错乱。
 *
 * P0 追加（「执行任意 sh 就会话已结束」的主修）：
 * 1. **子 shell 隔离**：`( eval "$WISHI_CMD" )`。魔改菜单脚本结尾基本都是 `exit`，
 *    在交互 shell 里直接 eval 会把**我们自己**的 shell 一起带走 → 终端只剩
 *    「会话已结束（退出码 0）」。放进子 shell 后，脚本 exit 只结束子 shell。
 * 2. **回显退出码与耗时**：`[脚本退出码=N 耗时=Ms]`，用户与日志都能一眼对时序。
 * 3. **同一条结果写进日志文件**：脚本是子进程，Kotlin 侧看不到它的退出码，
 *    所以让 shell 自己在结束时追加一行（`I/ScriptJob`），格式与 [AppLogger] 一致。
 *
 * 其余判定逻辑（ELF/bash/POSIX 分类、内置运行时缺失的中文提示、base64 路径注入）一行没动。
 */
private fun appendExecWithPseudoTty(sb: StringBuilder, pathQuoted: String, logPath: String?) {
    sb.append("WISHI_T0=\$(date +%s); ")
    // 子 shell：脚本里 exit / exec 只影响它自己，交互会话活着
    sb.append("( eval \"\$WISHI_CMD\" 2>&1 ); WISHI_RC=\$?; ")
    sb.append("WISHI_T1=\$(date +%s); WISHI_DUR=\$((WISHI_T1-WISHI_T0)); ")
    sb.append("printf '\\n[脚本退出码=%s 耗时=%ss]\\n' \"\$WISHI_RC\" \"\$WISHI_DUR\"")
    if (!logPath.isNullOrBlank()) {
        // 与 AppLogger.format 同样的行首格式，日志页里排序/对齐不会错乱
        sb.append("; printf '%s I/ScriptJob  退出码=%s 耗时=%ss 路径=%s\\n' ")
            .append("\"\$(date '+%Y-%m-%d %H:%M:%S.000')\" \"\$WISHI_RC\" \"\$WISHI_DUR\" ")
            .append(pathQuoted)
            .append(" >> ")
            .append(ShellEscape.shellSingleQuote(logPath))
            .append(" 2>/dev/null")
    }
}

/**
 * 终端里回显「实际用了哪种方式」，下次排障一眼看出是直接 exec 还是 fallback。
 * `printf` 是 shell 内建（mksh/bash/busybox sh 都有），不依赖 busybox 在不在 PATH。
 */
private fun execModeTag(label: String): String =
    "printf '%s\\n' " + ShellEscape.shellSingleQuote("[$label]")

/**
 * 单条命令：只负责「用哪个解释器跑这个路径」。
 *
 * 原则：**不猜，改成试**。
 * - ELF：直接 exec（bash 永远跑不了 ELF，这正是 255 的来源）。
 * - 有 shebang 的脚本：运行时 `[ -x 解释器 ]` 实探。解释器在（`/system/bin/sh`）就按 shebang
 *   直接 exec；解释器不在（Termux 的 `/data/data/com.termux/...` 未安装）才走内置 bash。
 * - 无 shebang：直接交给内置 bash。内核会给 ENOEXEC，若让外层 shell 兜，它会按自己的方言
 *   （mksh）解释，菜单脚本里的 bash 专有语法必炸。
 *
 * 为什么不用 `"$q" 2>/dev/null || bash "$q"` 这种「盲试」：Ctrl+C 中断返回 130 也是非零，
 * `||` 会立刻把脚本**再跑一遍** —— 对「21MB 自解压 + 清数据」那种脚本是灾难。
 * 解释器存在性判定是确定性的，不会重复执行。
 *
 * [bundledBash] 由上游保证非 null —— 这台设备没有系统 bash，
 * 回退裸 `bash <path>` 必然 exit 127，且与脚本自身报错无法区分。
 */
private fun buildExecShellCommand(
    pendingPath: String,
    exec: PendingExec,
    bundledBash: String
): String {
    val q = ShellEscape.shellSingleQuote(pendingPath)
    val bashQ = ShellEscape.shellSingleQuote(bundledBash)
    val interpQ = exec.interpreter?.let { ShellEscape.shellSingleQuote(it) }
    return when (exec.kind) {
        // ELF：只能直接 exec。挂在 noexec 分区（/sdcard 是典型）或被 SELinux 拦时
        // 会得到 126/127，这里顺手把原因说清楚，别让用户以为脚本坏了。
        PendingExecKind.ELF_BINARY ->
            "${execModeTag("ELF")}; $q || printf '%s\\n' '[ELF 执行失败：可能位于 noexec 分区（如 /sdcard）或被 SELinux 拦截，可先复制到 /data/local/tmp 再执行]'"
        PendingExecKind.SHELL_BASH -> when {
            interpQ == null -> "${execModeTag("bash")}; $bashQ $q"
            // 解释器存在时**显式调用解释器**而不是依赖 exec 位：
            // /sdcard 是 noexec 挂载（还有 SELinux 对 untrusted_app 的 exec 限制），
            // 直接 `$q` 会 EACCES（126），脚本一行都跑不到。`bash 路径` 只需要读权限。
            else -> "if [ -x $interpQ ]; then ${execModeTag("interp")}; $interpQ $q; " +
                "else ${execModeTag("bash fallback")}; $bashQ $q; fi"
        }
        PendingExecKind.SHELL_POSIX -> when {
            interpQ == null -> "${execModeTag("sh")}; sh $q"
            else -> "if [ -x $interpQ ]; then ${execModeTag("interp")}; $interpQ $q; " +
                "else ${execModeTag("sh fallback")}; sh $q; fi"
        }
        // python/perl 等：只做最后兜底。bash 跑不了这种文件，秒错，重复执行无害。
        PendingExecKind.OTHER ->
            "${execModeTag("exec")}; $q 2>/dev/null || { ${execModeTag("bash fallback")}; $bashQ $q; }"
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
    exec: PendingExec,
    logPath: String? = null,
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

    val busyboxAbs = bundledBusybox
    val cwdAssign = ShellEscape.shellAssignPathFromBase64("WISHI_CWD", workDir, busyboxAbs)
    val cwdRef = ShellEscape.shellExpandVar("WISHI_CWD")
    val pathQuoted = ShellEscape.shellSingleQuote(pendingPath)
    val execCmd = buildExecShellCommand(pendingPath, exec, bundledBash)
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
        // chmod 不再卡死链条：/sdcard（FUSE）上 chmod +x 常常 EPERM，但解释器只要读权限。
        // 真需要 exec 位的是 ELF，那类失败由下面的 exec 分支自己回显原因。
        append("chmod +x ").append(pathQuoted).append(" 2>/dev/null; ")
        appendExecWithPseudoTty(this, pathQuoted, logPath)
    }
}

/**
 * 终端页（P4-2）：**真 PTY**（[PtyTerminalView] → termux TerminalView/TerminalSession），
 * 不再是 `StringBuilder + Text` 的伪终端。
 *
 * 与旧实现的对应关系（改的时候别丢东西）：
 * - 伪终端渲染（StringBuilder / Text / ScrollState / 隐藏 BasicTextField / `0 1 y n` 快捷键）
 *   → 全部删除，键盘输入由 TerminalView 自己的 InputConnection 直接写进 PTY。
 * - 命令注入（`cd`、脚本执行）→ 改成 PTY 就绪后 `write` 进去，**脚本链一行没重写**：
 *   [classifyPendingExecPath] / [buildRunPendingPathCommand] / 内置运行时缺失的中文提示都原样保留。
 * - 字号/配色设置 → `TerminalView.setTextSize` + emulator 调色板（0.118.0 没有 setColor）。
 * - 新增底部 MT 风格两行快捷键栏（[TerminalKeyBar]）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TerminalScreen(
    prefs: TerminalPrefs,
    initialCwd: String,
    pendingScriptPath: String = "",
    runScriptAsRoot: Boolean = false,
    scriptExtensionEnv: Boolean = false,
    handle: PtyTerminalHandle? = null,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val sysClipboard = remember {
        context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    }
    val internalPty = remember(context) { PtyTerminalHandle() }
    /** 外部传入句柄（自动化探针/测试用）；默认自建。 */
    val pty = handle ?: internalPty
    val snackbar = remember { SnackbarHostState() }
    val uiScope = rememberCoroutineScope()

    var showSettings by remember { mutableStateOf(false) }
    var showMore by remember { mutableStateOf(false) }
    var fullscreen by remember { mutableStateOf(false) }
    var fontSp by remember { mutableFloatStateOf(prefs.fontSizeSp) }
    var fgArgb by remember { mutableLongStateOf(prefs.foregroundColorArgb) }
    var bgArgb by remember { mutableLongStateOf(prefs.backgroundColorArgb) }
    var ctrlActive by remember { mutableStateOf(false) }
    var altActive by remember { mutableStateOf(false) }

    var reextractBusy by remember { mutableStateOf(false) }
    var reextractMsg by remember { mutableStateOf("") }
    // 运行时是否真的解压好了：设置页副标题必须反映真实状态，
    // 不能拿 error_shell_sub（错误文案）当静态说明用。
    // null = 还没探测完，true = bash+busybox 都在，false = 缺文件。
    var runtimeReady by remember { mutableStateOf<Boolean?>(null) }

    val embeddedBin = remember(context) { File(context.filesDir, "termux/usr/bin").absolutePath }
    val cfg = LocalConfiguration.current
    val density = LocalDensity.current
    // 横屏 + 键盘弹出时可用高度只剩几十 dp：收起顶栏和快捷键栏，把空间全留给 PTY。
    // 不这么做 weight(1f) 会被压成 0，点按/回车落到顶栏按钮上，表现就是「回车退回文件列表」。
    val compactForIme = cfg.orientation == Configuration.ORIENTATION_LANDSCAPE &&
        WindowInsets.ime.getBottom(density) > 0
    val fallbackCols = remember(cfg) { max(40, cfg.screenWidthDp / 6).coerceAtMost(200) }
    val fallbackRows = remember(cfg) { max(20, cfg.screenHeightDp / 14).coerceAtMost(120) }

    // 候选链在页面级算一次：su 方言按设备探测，失败自动回落（见 PtySession.shellCandidates）。
    // 自定义 su 路径（设置里手填的）优先入链：填错的路径也会被真的试一次，
    // 失败照常回落到 /system/bin/sh —— 这也是「模拟非 root」的验证入口。
    val shellCandidates = remember {
        val custom = SuResolver.persistedCustomPath().takeIf { SuResolver.hasPersistedCustomPath() }
        PtySession.shellCandidates(custom).also { list ->
            com.tencent.weishi.core.common.AppLog.i(
                "WeishiTerminal",
                "shell 候选链(${list.size} 级): " + list.joinToString(" | ") { it.command } +
                    " · 自定义su=${custom ?: "无"}"
            )
        }
    }

    // 候选链全挂时的横幅（替代过去那句没头没尾的「会话已结束」）
    var sessionFailure by remember { mutableStateOf<Pair<List<String>, Int>?>(null) }

    val fgColor = Color(fgArgb or (0xFFL shl 24))
    val bgColor = Color(bgArgb or (0xFFL shl 24))
    val keyBarColor = lerp(bgColor, Color.White, 0.06f)

    // emulator 就绪信号。resize 也会触发，但初始化只做一次（initOnce）。
    var ptyReady by remember { mutableIntStateOf(0) }
    val initOnce = remember { AtomicBoolean(false) }

    DisposableEffect(pty) {
        pty.onEmulatorReady = { ptyReady++ }
        pty.onModifierChanged = { ctrl, alt ->
            ctrlActive = ctrl
            altActive = alt
        }
        onDispose {
            pty.onEmulatorReady = null
            pty.onModifierChanged = null
        }
    }

    /**
     * PTY 就绪后的初始化：解压运行时 → 可选 root 预探 → 注入脚本命令 / cd。
     *
     * 必须等 emulator：`TerminalSession.write` 在 `mTerminalFileDescriptor < 0` 时是空操作，
     * 而 fd 是在 `TerminalView.updateSize() → session.updateSize() → initializeEmulator()`
     * 里才建的 —— 所以 onSessionReady（post 里）太早，onEmulatorSet 才是对的时机。
     */
    LaunchedEffect(ptyReady) {
        if (ptyReady == 0) return@LaunchedEffect
        if (!initOnce.compareAndSet(false, true)) return@LaunchedEffect

        // 解压失败不该把终端整块打崩：原子解压已保证旧运行时还在，
        // 真失败就由下面的执行命令回显中文提示。
        runCatching { if (!EmbeddedTermuxEnv.isReady(context)) EmbeddedTermuxEnv.ensureExtracted(context) }
        withContext(Dispatchers.IO) {
            if (runScriptAsRoot && RootShell.isAvailable()) {
                RootShell.suInteractiveArgv()
            }
        }
        // 给 sh -i 一点时间把首个提示符打出来，避免注入的命令飘到 PS1 前面
        delay(150)

        if (scriptExtensionEnv || runScriptAsRoot) {
            pty.writeLine(
                "export PATH=/sbin:/sbin/su:/su/bin:/su/xbin:/system/sbin:/system/bin:/system/xbin:/vendor/bin:/product/bin:\$PATH"
            )
            delay(60)
        }

        if (pendingScriptPath.isNotBlank()) {
            // 解析运行时 + 判类型 + 拼命令全部放 IO：其中任何一步都可能走 su（最长十几秒），
            // 绝不能落在主线程。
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
                val exec = classifyPendingExecPath(pendingScriptPath)
                val logPath = com.tencent.weishi.core.common.AppLogger.currentFile()?.absolutePath
                val cmd = buildRunPendingPathCommand(
                    pendingPath = pendingScriptPath,
                    workDir = initialCwd,
                    bundledBash = bash,
                    bundledBusybox = busybox,
                    embeddedUsrBin = embeddedBin,
                    runAsRoot = runScriptAsRoot,
                    // 用 PTY 真实行列（stty size），拿不到才退回 dp 估算
                    termColumns = pty.session?.columns?.takeIf { it > 0 } ?: fallbackCols,
                    termRows = pty.session?.rows?.takeIf { it > 0 } ?: fallbackRows,
                    exec = exec,
                    logPath = logPath,
                )
                // 关键路径埋点：判定类型 / 解释器 / 完整执行命令 / 运行时 / 日志落点。
                // release 也写（AppLog → AppLogger），出事时直接翻 ⋮ → 日志。
                com.tencent.weishi.core.common.AppLog.i(
                    "WeishiTerminal",
                    "runScript path=$pendingScriptPath kind=${exec.kind} " +
                        "interp=${exec.interpreter ?: "none"} root=$runScriptAsRoot extEnv=$scriptExtensionEnv " +
                        "cwd=$initialCwd bash=${bash ?: "null"} busybox=${busybox ?: "null"} " +
                        "cmd=$cmd log=$logPath"
                )
                cmd
            }
            pty.writeLine(runCmd)
        } else {
            pty.writeLine("cd ${shellQuote(initialCwd)}")
        }
    }

    fun copyTranscript() {
        val text = pty.transcript()
        if (text.isEmpty()) return
        sysClipboard.setPrimaryClip(ClipData.newPlainText("term", text))
    }

    fun pasteIntoPty() {
        val t = sysClipboard.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
        if (t.isEmpty()) return
        // 终端里换行按回车（\r）算；LF 会被当成行编辑而不是执行
        pty.write(t.replace("\r\n", "\r").replace('\n', '\r'))
        pty.requestFocus()
    }

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .imePadding(),
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            if (!fullscreen && !compactForIme) {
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
                        TextButton(onClick = { copyTranscript() }) {
                            Text(stringResource(R.string.terminal_copy_out))
                        }
                        TextButton(onClick = { pasteIntoPty() }) {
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
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
                .background(bgColor)
        ) {
            // 候选链全挂 / 会话非正常退出：把逐级原因摆在终端上方，别再只说「会话已结束」
            sessionFailure?.let { (reasons, status) ->
                SessionFailureBanner(
                    reasons = reasons,
                    exitStatus = status,
                    onRestart = {
                        sessionFailure = null
                        pty.restart()
                    },
                    onDismiss = { sessionFailure = null },
                )
            }
            PtyTerminalView(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
                handle = pty,
                shellCandidates = shellCandidates,
                textSizeSp = fontSp.roundToIntForTextSize(),
                foregroundArgb = fgArgb,
                backgroundArgb = bgArgb,
                // insets 由 Scaffold / 顶部栏处理，这里再来一次会双重留白
                applyInsets = fullscreen,
                onSessionFinished = { status ->
                    uiScope.launch {
                        val result = snackbar.showSnackbar(
                            message = context.getString(R.string.terminal_session_exited, status),
                            actionLabel = context.getString(R.string.terminal_session_restart),
                            withDismissAction = true,
                            duration = SnackbarDuration.Long,
                        )
                        if (result == SnackbarResult.ActionPerformed) pty.restart()
                    }
                },
                onSessionFailure = { reasons, status ->
                    // 不再用「会话已结束（退出码 N）」一言带过：横幅里逐级列出失败原因
                    sessionFailure = reasons to status
                },
            )
            if (!compactForIme) {
                TerminalKeyBar(
                    foreground = fgColor,
                    background = keyBarColor,
                    ctrlActive = ctrlActive,
                    altActive = altActive,
                    onKey = { seq ->
                        pty.write(seq)
                        // 按键栏是 Compose 控件，点完把焦点还给 TerminalView，键盘输入才能继续进 PTY
                        pty.requestFocus()
                    },
                    onCtrlToggle = {
                        pty.client?.toggleCtrl()
                        ctrlActive = pty.client?.ctrlPressed ?: !ctrlActive
                    },
                    onAltToggle = {
                        pty.client?.toggleAlt()
                        altActive = pty.client?.altPressed ?: !altActive
                    },
                    onMore = { showMore = true },
                    onFullscreenToggle = { fullscreen = !fullscreen },
                )
            }
        }
    }

    if (showMore) {
        ModalBottomSheet(onDismissRequest = { showMore = false }) {
            Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                TextButton(onClick = {
                    showMore = false
                    pasteIntoPty()
                }) { Text(stringResource(R.string.terminal_paste_clip)) }
                TextButton(onClick = {
                    showMore = false
                    copyTranscript()
                }) { Text(stringResource(R.string.terminal_copy_out)) }
                TextButton(onClick = {
                    showMore = false
                    // Ctrl-L：清屏但保留当前命令行
                    pty.write(TermSeq.CTRL_L)
                    pty.requestFocus()
                }) { Text(stringResource(R.string.terminal_key_clear)) }
                TextButton(onClick = {
                    showMore = false
                    showSettings = true
                }) { Text(stringResource(R.string.terminal_settings)) }
            }
        }
    }

    // 每次打开设置页重新探一次：运行时可能刚解压完，也可能被外部删掉。
    LaunchedEffect(showSettings) {
        if (!showSettings) return@LaunchedEffect
        runtimeReady = withContext(Dispatchers.IO) {
            EmbeddedTermuxEnv.bashPath(context) != null &&
                EmbeddedTermuxEnv.busyboxPath(context) != null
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
                            fgArgb = 0xFF58A6FFL
                            bgArgb = 0xFF0D1117L
                            prefs.foregroundColorArgb = fgArgb
                            prefs.backgroundColorArgb = bgArgb
                        }) { Text("GitHub") }
                        TextButton(onClick = {
                            fgArgb = 0xFFD4D4D4L
                            bgArgb = 0xFF1E1E1EL
                            prefs.foregroundColorArgb = fgArgb
                            prefs.backgroundColorArgb = bgArgb
                        }) { Text("VS") }
                        TextButton(onClick = {
                            fgArgb = 0xFF4EC9B0L
                            bgArgb = 0xFF2B2B2BL
                            prefs.foregroundColorArgb = fgArgb
                            prefs.backgroundColorArgb = bgArgb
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
                    // 副行反映运行时**真实**状态：
                    //   ready   → 中性描述（已就绪：bash + busybox）
                    //   missing → 才用 error_shell_sub 的错误文案
                    //   探测中  → 「正在读取…」，避免先谎报一次就绪
                    // 真正的操作入口还是下面这个「重新解压」按钮
                    Text(
                        stringResource(
                            when (runtimeReady) {
                                true -> R.string.terminal_runtime_ready
                                false -> R.string.error_shell_sub
                                null -> R.string.terminal_runtime_checking
                            }
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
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
                                    runtimeReady = withContext(Dispatchers.IO) {
                                        EmbeddedTermuxEnv.bashPath(context) != null &&
                                            EmbeddedTermuxEnv.busyboxPath(context) != null
                                    }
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

/** 8–24sp 直接取整进位（12.7sp → 13sp），避免四舍五入把 12.sp 的默认字号压回 12 以下的观感。 */
private fun Float.roundToIntForTextSize(): Int = kotlin.math.round(this).toInt().coerceIn(8, 24)

/**
 * 会话失败横幅：候选链全挂时贴在终端上方。
 *
 * 以前这种情况只有一句 Snackbar「会话已结束（退出码 1）」，用户和开发者都拿不到信息。
 * 现在把 [reasons]（每级一行：谁、退出码、有没有输出、耗时）直接摆出来，并给一个明确的
 * 「重启终端」按钮 —— 用户刚在 root 管理器里点了授权后，一按就能重走完整候选链。
 */
@Composable
private fun SessionFailureBanner(
    reasons: List<String>,
    exitStatus: Int,
    onRestart: () -> Unit,
    onDismiss: () -> Unit,
) {
    val bg = Color(0xFF3A1414)
    val fg = Color(0xFFFFB4AB)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(bg)
            .padding(horizontal = 12.dp, vertical = 8.dp)
    ) {
        Text(
            text = "终端启动失败（退出码 $exitStatus）",
            color = fg,
            style = MaterialTheme.typography.titleSmall
        )
        reasons.forEach { line ->
            Text(
                text = "· $line",
                color = fg,
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.padding(top = 2.dp)
            )
        }
        Row(
            modifier = Modifier.padding(top = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            TextButton(onClick = onRestart) {
                Text(stringResource(R.string.terminal_session_restart), color = fg)
            }
            TextButton(onClick = onDismiss) {
                Text("收起", color = fg)
            }
        }
    }
}
