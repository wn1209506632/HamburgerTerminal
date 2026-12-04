package com.tencent.weishi.core.terminal.pty

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.tencent.weishi.core.common.AppLog
import com.termux.terminal.TerminalColors
import com.termux.terminal.TerminalSession
import com.termux.terminal.TerminalSessionClient
import com.termux.terminal.TextStyle
import com.termux.view.TerminalView
import java.io.File

/**
 * 真 PTY 会话（P4-1）：Termux [TerminalSession] 的最小封装。
 *
 * 链路：`TerminalSession` → JNI `createSubprocess`（fork + /dev/ptmx + setsid + dup2，等价 forkpty）
 * → `execvp(shellPath, args)`。AAR 自带四 ABI 的 `libtermux.so`，不需要本机 NDK。
 *
 * 以下几条是 spike 真机（Android 17 / SDK 37 / arm64）踩出来的，改之前先看：
 * 1. **不要**依赖 `com.google.guava:listenablefuture:9999.0-empty-to-avoid-conflict-with-guava`。
 *    它是空包，会把 androidx 需要的 `ListenableFuture` 整个抽走，实测启动 6 秒后
 *    `ProfileInstaller` 抛 NoClassDefFoundError，整进程崩。
 * 2. `TerminalSessionClient.onTextChanged()` 必须调 `TerminalView.onScreenUpdated()`，
 *    否则 transcript 有字、屏幕永远黑。
 * 3. `TerminalView.attachSession()` 要在 layout 之后（[start] 由调用方放在 `view.post {}` 里）。
 *    width=0 时 `updateSize()` 直接 return，PTY 不会启动；`TerminalView.onSizeChanged()`
 *    会在真正 layout 后补调一次 `updateSize()`，所以 post 已经是安全下限。
 * 4. `TerminalSession` 没有 `write(byte[])`，只有 `write(String)`（继承自 TerminalOutput，
 *    UTF-8 编码）和 `write(byte[], int, int)`。
 */
class PtySession(private val context: Context) {

    /**
     * 一条 shell 启动方式。su 的方言不统一，必须按「设备上真的有什么」来选：
     *
     * - KernelSU / Magisk 的 su：`su -c "..."`（spike 真机验证，得到 `:/ #`）。
     * - AOSP / toybox 的 su（模拟器就是这套）：`su [WHO [COMMAND...]]`，
     *   传 `-c` 直接报 `su: invalid uid/gid '-c'`，只能 `su root /system/bin/sh -i`。
     * - 没有可用的 su：退回普通 sh（`:/ $`），PTY 本身照样是真 PTY。
     *
     * [asRoot] 只影响 UI 文案与脚本链里的 PATH 处理，不参与选择逻辑。
     */
    data class ShellSpec(
        val path: String,
        val args: Array<String>,
        val asRoot: Boolean,
    ) {
        val label: String get() = if (asRoot) "root · $path" else "普通用户 · $path"
        val command: String get() = (listOf(path) + args).joinToString(" ")
    }

    /**
     * 一次启动尝试（候选链的一级）。
     *
     * 「会话已结束」这种没头没尾的提示，根因往往就藏在这几个字段里：
     * - [hasOutput] = false + 秒退 → 子进程根本没起来（su 不存在 / 未授权 / 不支持 -c）；
     * - [hasOutput] = true + exit != 0 → su 起了但被拒绝，或 shell 自己报错退出；
     * - [exitStatus] = 0 → 用户自己 exit，或脚本把交互 shell 带走了（P0 已用子 shell 隔开）。
     */
    data class Attempt(
        val index: Int,
        val total: Int,
        val label: String,
        val command: String,
        val asRoot: Boolean,
        val startedAtMs: Long,
        var exitStatus: Int? = null,
        var hasOutput: Boolean = false,
        var elapsedMs: Long = 0L,
        var note: String? = null,
        /**
         * **子进程的真实 pid**（在 emulator 初始化后、会话退出前抢下来的）。
         *
         * 为什么必须单独存：Termux 的 `cleanupResources()` 在回调 `onSessionFinished` **之前**
         * 就把 `mShellPid` 改成了 -1（javap 已验证），所以退出回调里读 `session.pid` 永远是 -1。
         * 现场日志里那个 `pid=-1` 就是这么来的 —— 它**不**代表 fork 失败，只代表「读得太晚」。
         * 真正的 fork 失败是 pid<=0（createSubprocess 返回 -1，`mShellPid` 停在 0）。
         */
        var spawnPid: Int = 0,
        /** 剥掉 Termux 挽联后是否真有输出（`hasOutput` 会被挽联污染，见 [PtyOutputTap]）。 */
        var realOutput: Boolean = false,
        /** 失败分类（见 [PtyFailureClassifier]）。 */
        var failureKind: PtyFailureKind = PtyFailureKind.OK,
    ) {
        /** 给用户看的一行：`#1/3 root · /system/bin/su → 退出码 1（有输出，12ms）` */
        fun describe(): String {
            val status = exitStatus?.let { "退出码 $it" } ?: "未结束"
            val out = if (hasOutput) "有输出" else "无输出"
            val pidPart = if (spawnPid > 0) " pid=$spawnPid" else ""
            val tail = note?.let { " · $it" }.orEmpty()
            return "#$index/$total $label → $status（$out，${elapsedMs}ms）$pidPart$tail"
        }
    }

    companion object {
        private const val TAG = "PtySession"

        /** 默认走 su：libtermux.so 的 forkpty + KernelSU su 已在真机验证（得到 `:/ #`）。 */
        const val DEFAULT_SHELL_PATH = "/system/bin/su"

        /** 兜底 shell：不依赖 root，普通 app uid 一定能执行。 */
        const val FALLBACK_SHELL_PATH = "/system/bin/sh"

        /** 「秒退」阈值：带输出但这么快就死的，基本是方言不支持 / 没授权，不是用户 exit。 */
        const val FAST_EXIT_MS = 1500L

        /** 默认 transcript 行数（回滚历史，Termux 默认 2000，这里给大一点便于翻日志）。 */
        const val DEFAULT_TRANSCRIPT_ROWS = 5000

        /** 默认字号（sp），只在 Compose 层用；本类不关心字号。 */
        const val DEFAULT_TEXT_SIZE_SP = 14

        /**
         * 交互 shell 的**参数**（不含 argv[0]，argv[0] 由 [start] 补，见 [argvWithProgramName]）。
         * 先用 sh 交互（不依赖 bash），su 只负责提权 + exec。
         */
        fun defaultShellArgs(): Array<String> = arrayOf("-c", "exec /system/bin/sh -i")

        /**
         * 补 `argv[0]`：它**必须**是程序自身的路径，不能省。
         *
         * Termux 的 JNI 是 `execvp(cmd, argv)`，`args` 数组原样当作子进程 argv
         * （terminal-emulator 0.118.0 `termux.c: create_subprocess()`，javap 也确认
         * `TerminalSession` 直接把 `mArgs` 丢给 `JNI.createSubprocess`，不插 argv[0]）。
         *
         * 为什么非补不可：KernelSU 的 `/system/bin/su` 是 **ksud multicall 二进制**
         * （与 `/data/adb/ksud` 同一个 inode），只按 argv[0] 分派。argv[0] == `-c` 时它
         * 掉进 clap 顶层 CLI，直接吐
         * `error: unrecognized subcommand 'exec /system/bin/sh -i' / Usage: -c <COMMAND>` 后 exit 2。
         * 模拟器的 su 是 toybox，不看 argv[0]，所以这条在模拟器上永远暴露不出来。
         *
         * 已经带 argv[0] 的数组原样返回，重复调用不会叠前缀。
         */
        fun argvWithProgramName(shellPath: String, args: Array<String>): Array<String> =
            if (args.isNotEmpty() && args[0] == shellPath) args.copyOf() else arrayOf(shellPath) + args

        /** 与 spike 完全一致的 env；PATH 把 KernelSU/Magisk 的 bin 放最前，root 下才能用 su 自带工具。 */
        fun defaultEnv(): Array<String> = arrayOf(
            "TERM=xterm-256color",
            "HOME=/",
            "PATH=/data/adb/ksu/bin:/system/bin:/system/sbin:/system/xbin:/vendor/bin:/product/bin:/apex/com.android.runtime/bin",
            "LANG=en_US.UTF-8",
            "ANDROID_ROOT=/system",
            "ANDROID_DATA=/data",
        )

        /**
         * 候选链，按优先级排列；[PtyTerminalView] 失败时自动试下一条。
         *
         * 顺序（P0 修订）：
         * 1. **用户在设置里手填的 su**（`AppSettings.customSuPath`，经 SuResolver 读 SP，零探测）：
         *    填错的路径也会被真的试一次，失败照常往下走 —— 这就是「模拟非 root」的验证入口；
         * 2. `/system/bin/su`（KernelSU / Magisk overlay 出来的）；
         * 3. `/system/xbin/su`（AOSP / toybox 方言，`su root /system/bin/sh -i`）；
         * 4. **`/system/bin/sh -i` 无条件兜底**。普通 app 起自己的 shell 完全合法，
         *    以前这一级挂在「上一级有没有输出」的判断之后，su 一报错整条链就断，
         *    用户看到的就是光秃秃的「会话已结束」。
         *
         * [ShellSpec.args] **不含 argv[0]**（语义同 [defaultShellArgs]，从 `-c` / `root` / `-i`
         * 开始）；[start] 会用 [argvWithProgramName] 把 `shellPath` 补成 argv[0]。
         *
         * 注意 [File.canExecute] 是**按本应用 uid** 判断的：模拟器上
         * `/system/xbin/su` 是 `-rwsr-x--- root shell`，app 根本执行不了，这里就会被跳过，
         * 不会白弹一次失败。自定义路径例外 —— 用户明确指定，不做过滤。
         */
        fun shellCandidates(customSuPath: String? = null): List<ShellSpec> = buildList {
            val seen = HashSet<String>()

            fun addSpec(spec: ShellSpec) {
                if (seen.add(spec.command)) add(spec)
            }

            // ① 用户自定义 su（带 -i）
            if (!customSuPath.isNullOrBlank()) {
                val p = customSuPath.trim()
                addSpec(ShellSpec(p, arrayOf("-c", "exec /system/bin/sh -i"), asRoot = true))
                // ② 自定义 su（不带 -i）：有些 su 会把 `-i` 当自己的参数吞掉/不认
                addSpec(ShellSpec(p, arrayOf("-c", "exec /system/bin/sh"), asRoot = true))
            }

            // ③ /system/bin/su（KernelSU / Magisk），带 -i
            File(DEFAULT_SHELL_PATH).takeIf { it.canExecute() }?.let {
                addSpec(ShellSpec(it.absolutePath, arrayOf("-c", "exec /system/bin/sh -i"), asRoot = true))
                // ④ 同上但不带 -i
                addSpec(ShellSpec(it.absolutePath, arrayOf("-c", "exec /system/bin/sh"), asRoot = true))
            }

            // ⑤ /system/xbin/su（toybox 方言）：`su root /system/bin/sh -i`
            File("/system/xbin/su").takeIf { it.canExecute() }?.let {
                addSpec(ShellSpec(it.absolutePath, arrayOf("root", FALLBACK_SHELL_PATH, "-i"), asRoot = true))
                // ⑥ 同上但不带 -i
                addSpec(ShellSpec(it.absolutePath, arrayOf("root", FALLBACK_SHELL_PATH), asRoot = true))
            }

            // ⑦ 兜底：普通 sh + -i。**不看 canExecute**，永远留在链尾区。
            addSpec(ShellSpec(FALLBACK_SHELL_PATH, arrayOf("-i"), asRoot = false))

            // ⑧ 最后一级：普通 sh 不带任何参数。
            //
            // 为什么必须有：现场那台机器上 ⑦（`sh -i`）也是 exit=255、70ms。
            // 某些 ROM 的 sh 在拿不到 ctty / 不认 `-i` 时会直接退 255；真 tty 上
            // `sh` 不带参数本来就会自己进交互模式，所以这一级是「不依赖任何参数约定」的兜底。
            addSpec(ShellSpec(FALLBACK_SHELL_PATH, emptyArray(), asRoot = false))
        }

        /** 一行一级，给日志用：`1/8 root · /system/bin/su → /system/bin/su -c "exec /system/bin/sh -i"`。 */
        fun describeChain(candidates: List<ShellSpec>): String =
            candidates.mapIndexed { i, s ->
                "${i + 1}/${candidates.size} ${s.label} → ${argvWithProgramName(s.path, s.args).joinToString(" ")}"
            }.joinToString("\n")

        /**
         * 这一级失败后要不要继续试下一级。
         *
         * 旧条件是「status != 0 && 一个字符都没输出」，于是：su 存在但没授权时会先打印
         * `Permission denied` 再 exit 1 —— 有输出 → 不回落 → 直接把「会话已结束」甩给用户。
         * 这就是「执行任意 sh 就会话已结束」的另一半根因。
         *
         * 现在的规则：
         * - 正常退出（0）不换：用户自己 exit，或脚本正常结束；
         * - **su 候选失败一律往下试**（root 走不通就退回普通用户，这是产品语义）；
         * - 普通 shell 失败：没输出（根本没起来）或秒退（方言不兼容）才继续。
         */
        fun shouldFallback(spec: ShellSpec?, exitStatus: Int, hasOutput: Boolean, elapsedMs: Long): Boolean {
            if (spec == null) return false
            if (exitStatus == 0) return false
            if (spec.asRoot) return true
            // 255 + 秒退 = 子进程 exec 之前就死了（不是「跑完了」）。
            // 这一条保证 `sh -i` 失败后还能落到最后一级「不带参数的 sh」，而不是直接判死。
            if (exitStatus == 255 && elapsedMs in 0..FAST_EXIT_MS) return true
            if (!hasOutput) return true
            return elapsedMs in 0..FAST_EXIT_MS
        }
    }

    /** 当前会话；PTY 未启动（view 还没有尺寸）时 [TerminalSession.getEmulator] 仍为 null。 */
    var session: TerminalSession? = null
        private set

    /** attach 过的 View，用于 onTextChanged 里刷新屏幕；detach 后置 null。 */
    private var attachedView: TerminalView? = null

    private val client = SessionClient()

    /** 本次（进程内）所有启动尝试，按发生顺序。日志页与失败提示都读它。 */
    private val attemptHistory = ArrayList<Attempt>()

    /** 当前这次尝试的输出采样器（每次新建会话换一个）。 */
    private var tap = PtyOutputTap()

    /** 自检只跑一次（同一环境下重复跑没意义）。 */
    private var probed = false

    /** 最近一次尝试（可能还在跑）。 */
    val lastAttempt: Attempt? get() = attemptHistory.lastOrNull()

    /** 候选链的完整尝试记录（只读快照）。 */
    fun attempts(): List<Attempt> = ArrayList(attemptHistory)

    /** 会话退出（主线程回调），参数为退出码。su 首次未授权通常 exit=1，需要引导用户去 root 管理器授权后重试。 */
    var onSessionFinished: ((exitStatus: Int) -> Unit)? = null

    /** 终端标题变化（OSC 0/2，`vim`/`ssh` 会改），可接 UI 标题栏。 */
    var onTitleChanged: ((title: String) -> Unit)? = null

    /** BEL（`\a`）。 */
    var onBell: (() -> Unit)? = null

    val isRunning: Boolean get() = session?.isRunning == true

    /**
     * 会话是否**真的**还活着。
     *
     * `TerminalSession.isRunning()` 只看 `mShellPid != -1`，而 createSubprocess 失败时
     * `mShellPid` 停在 **0**（termux.c 里 fork 失败会把 processIdArray[0] 写成 0）→ 它认为
     * 「还在跑」，`start()` 就会一直复用这个死会话，用户再怎么重试也进不去 shell。
     * 所以这里补一条：emulator 已经建好（说明 pid 已写入）却还是 <=0 的，判死。
     */
    val isAlive: Boolean
        get() {
            val s = session ?: return false
            if (!s.isRunning) return false
            return !(s.emulator != null && s.pid <= 0)
        }

    val pid: Int get() = session?.pid ?: -1

    /** PTY 真实行列（emulator 未就绪时为 0）。脚本链的 COLUMNS/LINES 用它，比 dp 估算准。 */
    val columns: Int get() = session?.emulator?.mColumns ?: 0
    val rows: Int get() = session?.emulator?.mRows ?: 0

    /** 是否收到过任何输出。用于判断「su 一启动就 exit=1」这种连提示符都没出的失败。 */
    var hasOutput: Boolean = false
        private set

    /**
     * 主题：Termux 0.118.0 的 [TerminalView] **没有** `setColor()`（AAR 里根本没有这个 API），
     * 颜色来自 `TerminalEmulator.mColors`。所以这里直接写调色板：
     * - `mCurrentColors` 立即生效；
     * - `COLOR_SCHEME.mDefaultColors` 一起改，否则 shell 里一次 `reset`/OSC 重置就弹回 Termux 黑白。
     * 写完刷一次屏幕，等价于 setColor 的重绘。
     */
    fun setColors(foregroundArgb: Int, backgroundArgb: Int) {
        val colors = session?.emulator?.mColors ?: return
        val defaults = TerminalColors.COLOR_SCHEME.mDefaultColors
        for (palette in arrayOf(colors.mCurrentColors, defaults)) {
            palette[TextStyle.COLOR_INDEX_FOREGROUND] = foregroundArgb
            palette[TextStyle.COLOR_INDEX_BACKGROUND] = backgroundArgb
            palette[TextStyle.COLOR_INDEX_CURSOR] = foregroundArgb
        }
        attachedView?.onScreenUpdated()
    }

    /**
     * 子进程 env：默认 env + `TMPDIR`。
     *
     * 为什么必须有 TMPDIR：脚本链最后一步是 `busybox script -q -c "$WISHI_CMD"`，busybox 的
     * `script` 在 Android 上找不到 TMPDIR 时会去 `/data/local` 建临时文件 —— app uid 写不进去，
     * 直接 `can't create temporary file /data/local/xxx.tmp: Permission denied`，整条脚本链在最后
     * 一步挂掉。旧的管道版 [ShellSession] 是把 `context.cacheDir` 当 TMPDIR 传给子进程的，
     * PTY 这里必须补回来。
     */
    private fun envWithTmp(): Array<String> {
        val tmp = File(context.cacheDir, "pty-tmp")
        runCatching { tmp.mkdirs() }
        return defaultEnv() + "TMPDIR=${tmp.absolutePath}"
    }

    /**
     * 创建（首次）并 attach 会话。重复调用复用同一个运行中的会话，不会重复 spawn root shell。
     *
     * 调用方必须在 [TerminalView] 已经 add 到窗口后调用（一般放 `view.post {}` 里），
     * 见类注释第 3 条。
     *
     * @param attemptNo 这是候选链里的第几条（1 起），只用于日志与失败提示。
     * @param attemptTotal 候选链总条数。
     */
    fun start(
        view: TerminalView,
        shellPath: String = DEFAULT_SHELL_PATH,
        args: Array<String> = defaultShellArgs(),
        cwd: String = "/",
        attemptNo: Int = attemptHistory.size + 1,
        attemptTotal: Int = attemptNo,
        asRoot: Boolean = shellPath.contains("su"),
    ) {
        attachedView = view
        view.attachSession(ensureSession(shellPath, args, cwd, attemptNo, attemptTotal, asRoot))
    }

    /**
     * 无 View 启动：自己给 PTY 一个行列，直接把子进程拉起来（排查 / 仪器化自测用）。
     *
     * 为什么要有：正常路径必须等 `TerminalView` layout（`width>0` 才会 `initializeEmulator()`），
     * 真机上不点 UI 就没法验证「pid 是不是正数、首段输出长什么样」。这里手动
     * `updateSize()` 走的是 Termux 同一个入口（`initializeEmulator()` → `createSubprocess()`），
     * 所以拿到的 pid / 输出与界面里完全一致。
     *
     * 注意：没有 [TerminalView] 时 `onTextChanged` 不会有人刷屏，输出要靠
     * [transcript] 读；也不会有 attach 之后的 `updateSize`。
     */
    fun startDetached(
        shellPath: String,
        args: Array<String>,
        cwd: String = "/",
        cols: Int = 80,
        rows: Int = 24,
        attemptNo: Int = attemptHistory.size + 1,
        attemptTotal: Int = attemptNo,
        asRoot: Boolean = shellPath.contains("su"),
    ) {
        val s = ensureSession(shellPath, args, cwd, attemptNo, attemptTotal, asRoot)
        s.updateSize(cols, rows)
        onEmulatorReady()
    }

    /** 建（或复用）会话的唯一入口：`start()` 与 `startDetached()` 共用，避免两条路径漂移。 */
    private fun ensureSession(
        shellPath: String,
        args: Array<String>,
        cwd: String,
        attemptNo: Int,
        attemptTotal: Int,
        asRoot: Boolean,
    ): TerminalSession {
        // argv[0] 必须是 shellPath 自己：JNI 是 execvp(cmd, argv)，args 原样进子进程。
        // 少了它，KernelSU 的 ksud multicall 会把 "-c" 当程序名，掉进 clap 顶层 CLI 后 exit 2。
        val argv = argvWithProgramName(shellPath, args)

        val current = session
        if (current != null && isAlive) return current

        val env = envWithTmp()
        // 上一个会话已退出（例如 su 拒绝授权 exit=1）：先收尸，再建新的
        current?.let { killQuietly(it) }
        hasOutput = false
        tap = PtyOutputTap()
        attemptHistory.add(
            Attempt(
                index = attemptNo,
                total = attemptTotal.coerceAtLeast(attemptNo),
                label = if (asRoot) "root · $shellPath" else "普通用户 · $shellPath",
                command = argv.joinToString(" "),
                asRoot = asRoot,
                startedAtMs = SystemClock.elapsedRealtime(),
            )
        )
        return TerminalSession(
            shellPath,
            cwd,
            argv,
            env,
            DEFAULT_TRANSCRIPT_ROWS,
            client,
        ).also {
            session = it
            val msg = "PTY 启动 #$attemptNo/$attemptTotal: ${argv.joinToString(" ")} cwd=$cwd"
            Log.i(TAG, msg)
            AppLog.i(TAG, msg)
            // pid 还没写（emulator 未建），这里先把「交给 JNI 的全部参数」留档：
            // 万一 createSubprocess 直接失败（pid<=0），现场需要的就是这一份。
            AppLog.i(TAG, "PTY 启动参数 #$attemptNo/$attemptTotal:\n" + describeSpawnParams(argv, env, cwd))
        }
    }

    /**
     * 一次性把交给 `JNI.createSubprocess` 的入参全打出来（A1 要求）。
     *
     * 注意 Termux 的 native 侧不接受「ctty 开关」：`libtermux.so` 的
     * `createSubprocess` 在子进程里固定做 `close(ptm) → setsid() → open(ptsname)`，
     * 没有 `ioctl(TIOCSCTTY)`，也没有参数能关掉它（llvm-objdump 逐条看过）。所以这里
     * 能记录的只有 shell/argv/env/cwd/尺寸，ctty 一栏如实写「native 固定行为」。
     */
    private fun describeSpawnParams(argv: Array<String>, env: Array<String>, cwd: String): String =
        buildString {
            append("  shell=").append(argv.firstOrNull().orEmpty())
            append("\n  argv=").append(argv.joinToString(" ") { "[$it]" })
            append("\n  cwd=").append(cwd)
            append("\n  env=").append(env.size).append(" 项: ").append(env.joinToString(" "))
            append("\n  winsize=").append(columns).append("x").append(rows)
                .append("（emulator 未建时为 0x0，native 会先 ioctl(TIOCSWINSZ) 再 fork）")
            append("\n  ctty=").append("native 固定 setsid()+open(slave)，无开关；本进程 pid=")
                .append(android.os.Process.myPid()).append(" uid=").append(android.os.Process.myUid())
            append("\n  selinux=").append(runCatching {
                File("/proc/self/attr/current").readText().trim()
            }.getOrDefault("?"))
        }

    /**
     * 会话结束时记账（由 [PtyTerminalView] 在 onSessionFinished 里调用）。
     * @return 本次失败的描述；没有对应尝试记录时返回 null。
     */
    fun recordFinish(exitStatus: Int, terminalSession: TerminalSession? = session): Attempt? {
        val attempt = attemptHistory.lastOrNull() ?: return null
        if (attempt.exitStatus != null) return attempt // 同一次会话只记一次
        // 退出回调带进来的 session 才是权威引用：`stop()` 会先把字段置 null 再 SIGKILL，
        // 那时从 `session` 读 transcript 只会拿到空字符串（日志里就成了「无输出」）。
        val s = terminalSession ?: session
        // 退出瞬间再读一次 pid：正常情况下前面 onEmulatorSet 已经抓到了，
        // 这里只是补上「emulator 根本没建起来」的场景（此时读到的是 0）。
        if (attempt.spawnPid <= 0) attempt.spawnPid = s?.pid ?: 0
        // 尾部输出在 snapshot 之后采：emulator 与屏幕缓冲都还在，
        // 唯一被改掉的是 mShellPid（= -1），这也正是 pid 要提前抓的原因。
        tap.onFinish(s?.emulator?.screen?.transcriptText)
        attempt.exitStatus = exitStatus
        attempt.elapsedMs = (SystemClock.elapsedRealtime() - attempt.startedAtMs).coerceAtLeast(0L)
        attempt.hasOutput = tap.hasRealOutput
        attempt.realOutput = tap.hasRealOutput
        attempt.failureKind = PtyFailureClassifier.classify(
            spawnPid = attempt.spawnPid,
            exitStatus = exitStatus,
            elapsedMs = attempt.elapsedMs,
            realOutput = tap.hasRealOutput,
            headText = tap.headText,
            fastExitMs = FAST_EXIT_MS,
        )
        if (attempt.failureKind != PtyFailureKind.OK) {
            attempt.note = PtyFailureClassifier.shortLabel(attempt.failureKind)
        }
        val winCols = s?.emulator?.mColumns ?: 0
        val winRows = s?.emulator?.mRows ?: 0
        AppLog.i(
            TAG,
            "PTY 结束 #${attempt.index}/${attempt.total} exit=$exitStatus " +
                "pid=${attempt.spawnPid}（spawn 时抓的；退出回调里读只会拿到 -1） " +
                "真实输出=${tap.hasRealOutput} 耗时=${attempt.elapsedMs}ms " +
                "winsize=${winCols}x$winRows cmd=${attempt.command}",
        )
        // 现场要的就是这一行：具体输出内容，而不是「有输出=true」。
        val head = tap.head ?: ByteArray(0)
        val tail = tap.tail ?: ByteArray(0)
        AppLog.i(
            TAG,
            "PTY 输出 #${attempt.index}/${attempt.total} (${head.size}B): " +
                (if (head.isEmpty()) "(无输出)" else PtyLogFormat.oneLine(head)),
        )
        AppLog.i(
            TAG,
            "PTY 尾部输出 #${attempt.index}/${attempt.total} (${tail.size}B): " +
                (if (tail.isEmpty()) "(无输出)" else PtyLogFormat.oneLine(tail)),
        )
        if (attempt.failureKind != PtyFailureKind.OK) {
            AppLog.w(
                TAG,
                "PTY 失败原因 #${attempt.index}/${attempt.total}: ${PtyFailureClassifier.explain(attempt.failureKind)}",
            )
        }
        maybeProbe(attempt)
        return attempt
    }

    /**
     * `pid<=0` / 255 零输出这两种「C 层静默死亡」才跑环境自检（只跑一次）。
     *
     * 这两种情况从 Java 侧看不到任何原因 —— native 只 `exit(-1)`，一个字节都不打。
     * 自检把 SELinux 上下文、/dev/ptmx 与 /dev/pts 的权限抄回日志，下一次现场就能定论。
     */
    private fun maybeProbe(attempt: Attempt) {
        val kind = attempt.failureKind
        if (kind != PtyFailureKind.CHILD_PRE_EXEC && kind != PtyFailureKind.CREATE_FAILED) return
        if (probed) return
        probed = true
        val label = "#${attempt.index}/${attempt.total} ${attempt.label} exit=${attempt.exitStatus}"
        AppLog.w(TAG, "PTY 判定为 ${kind}：开始环境自检（$label）")
        PtyEnvProbe.probeAsync(label) { lines ->
            val bad = PtyEnvProbe.ptsLooksBroken(lines)
            AppLog.w(
                TAG,
                if (bad) "自检结论：当前环境下 /dev/pts 不可用（SELinux 或命名空间限制），forkpty 链路无法工作"
                else "自检结论：/dev/pts 表面正常，需看 native 的 exit 时机（可能是 fork 后立即失败）",
            )
        }
        AppLog.w(TAG, "TMPDIR 可写=" + PtyEnvProbe.cacheWritable(File(context.cacheDir, "pty-tmp")))
    }

    /**
     * emulator 建好时调（`TerminalView.updateSize()` → `initializeEmulator()` → `createSubprocess()` 之后）。
     *
     * 这里是**唯一**能稳定拿到真实 pid 的时机：再晚一点会话就退出、pid 被 Termux 抹成 -1。
     * 同时顺手判定 `createSubprocess` 有没有失败（pid<=0）——
     * 失败了 Termux 不会回调 `onSessionFinished`（它的 waiter 线程拿着 pid=0 去 waitpid，
     * 等于等任意子进程），界面会静默空屏，必须由我们主动报错。
     *
     * @return true = PTY 正常起来了；false = 创建失败（调用方应把它当失败处理）。
     */
    fun onEmulatorReady(): Boolean {
        val s = session ?: return false
        val pid = s.pid
        val attempt = attemptHistory.lastOrNull()
        if (attempt != null && pid > 0 && attempt.spawnPid <= 0) {
            attempt.spawnPid = pid
            AppLog.i(TAG, "PTY spawn 成功 pid=$pid #${attempt.index}/${attempt.total} cmd=${attempt.command}")
            return true
        }
        if (pid <= 0) {
            AppLog.e(
                TAG,
                "PTY 创建失败：createSubprocess 没给出 pid（pid=$pid）—— " +
                    "/dev/ptmx 打不开 / grantpt-unlockpt-ptsname 失败 / fork 失败。参数见上一条「PTY 启动参数」。",
            )
            attempt?.failureKind = PtyFailureKind.CREATE_FAILED
            attempt?.spawnPid = 0
            maybeProbe(attempt ?: return false)
            return false
        }
        return true
    }

    /**
     * `createSubprocess` 失败后的收尾（由 [onEmulatorReady] 返回 false 的调用方触发）。
     *
     * 为什么不能交给 Termux 自己收：它此时 `mShellPid == 0`，`isRunning()` 仍返回 true，
     * waiter 线程 `waitpid(0)` 等于「等任意子进程」—— 会话永远不会结束，界面就是一块空屏。
     * 更糟的是 [stop]/`finishIfRunning` 会执行 `Os.kill(0, SIGKILL)`：**0 是进程组**，
     * 一按就把本应用自己连带子进程全杀了。所以这里既不 kill 也不等，直接把死会话丢掉，
     * 主动回调一次失败，让候选链照常往下走。
     */
    fun abandonDeadSession() {
        val current = session ?: return
        if (current.pid > 0) return // 正常会话不该走这里
        appendNotice(
            "PTY 创建失败：内核没给出子进程（/dev/ptmx 或 fork 失败），详见 ⋮ → 日志",
            error = true,
        )
        session = null
        val view = attachedView
        attachedView = null
        view?.let { if (it.currentSession === current) it.attachSession(null) }
        onSessionFinished?.invoke(-1)
    }

    /** 只在真的有 pid 时才 kill —— `Os.kill(0)` 会打整个进程组（见 [abandonDeadSession]）。 */
    private fun killQuietly(target: TerminalSession) {
        if (target.pid <= 0) return
        runCatching { target.finishIfRunning() }
            .onFailure { Log.w(TAG, "finishIfRunning failed: ${it.message}") }
    }

    /**
     * 往**屏幕缓冲**追加一行提示（不走 PTY、不产生回显）。
     *
     * 会话已经退出时 [TerminalSession.write] 是空操作，但 `emulator.append()` 仍然能画 ——
     * 这就是「在终端里说清楚为什么退出」的落点，不会像注入命令那样把命令行也打成回显。
     */
    fun appendNotice(text: String, error: Boolean = false) {
        val emulator = session?.emulator ?: return
        val payload = buildString {
            append("\r\n")
            if (error) append("\u001b[31m")
            text.split('\n').forEachIndexed { i, line ->
                if (i > 0) append("\r\n")
                append(line)
            }
            if (error) append("\u001b[0m")
            append("\r\n")
        }
        val bytes = payload.toByteArray(Charsets.UTF_8)
        runCatching { emulator.append(bytes, bytes.size) }
            .onFailure { AppLog.w(TAG, "appendNotice failed: ${it.message}") }
        attachedView?.onScreenUpdated()
    }

    /** 逐级失败原因（每级一行），失败时贴到终端与日志里。 */
    fun failureReport(): List<String> {
        if (attemptHistory.isEmpty()) return listOf("没有可用的 shell 候选（/system/bin/sh 也不存在？）")
        return attemptHistory.map { it.describe() }
    }

    /** 向 PTY 写字符串（UTF-8）。注意 `TerminalSession` 没有 `write(byte[])`。 */
    fun write(text: String) {
        if (text.isEmpty()) return
        session?.write(text)
    }

    /** 直接改 PTY 行列（正常路径由 TerminalView 的 onSizeChanged 自动做，这里留手动口子）。 */
    fun resize(cols: Int, rows: Int) {
        if (cols <= 0 || rows <= 0) return
        session?.updateSize(cols, rows)
    }

    /** 当前屏幕 + 回滚缓冲的纯文本，用于日志/复制整屏。 */
    fun transcript(): String {
        val emulator = session?.emulator ?: return ""
        return emulator.screen?.transcriptText ?: ""
    }

    /**
     * detach + SIGKILL 子进程。只应调用一次；调用后 [session] 置 null，可再 [start] 新会话。
     * reader/writer 线程在 fd 关闭后自行退出。
     */
    fun stop() {
        val current = session ?: return
        session = null
        val view = attachedView
        attachedView = null
        // 先 detach 再 kill：避免 onSessionFinished 回调到已废弃的 View
        view?.let { if (it.currentSession === current) it.attachSession(null) }
        killQuietly(current)
    }

    private inner class SessionClient : TerminalSessionClient {

        /**
         * 坑 2：TerminalSession 只在「有新输出」时回调本方法，它**不会**替你刷新 View。
         * 不调 onScreenUpdated() 的话，attach 时画一次黑屏后永远不重绘。
         *
         * P0：这里同时采样「首批 PTY 输出」。注意 Termux 在退出时也会调一次本方法
         * （它自己往屏幕塞了 `[Process completed ...]`），所以不能直接把
         * 「本方法被调用」当成「子进程有输出」—— 见 [PtyLogFormat.hasRealOutput]。
         */
        override fun onTextChanged(session: TerminalSession?) {
            val s = session ?: return
            if (tap.needsHead) {
                val transcript = s.emulator?.screen?.transcriptText
                tap.onText(transcript)
                if (tap.hasRealOutput) {
                    hasOutput = true
                    val head = tap.head ?: ByteArray(0)
                    AppLog.i(
                        TAG,
                        "PTY 首段输出 (${head.size}B): " + PtyLogFormat.oneLine(head),
                    )
                }
            }
            attachedView?.onScreenUpdated()
        }

        override fun onTitleChanged(session: TerminalSession?) {
            val title = session?.title ?: return
            this@PtySession.onTitleChanged?.invoke(title)
        }

        override fun onSessionFinished(session: TerminalSession?) {
            val exitStatus = session?.exitStatus ?: -1
            val attempt = recordFinish(exitStatus, session)
            val detail = attempt?.describe() ?: "无尝试记录"
            val realPid = attempt?.spawnPid ?: 0
            Log.i(TAG, "session finished pid=$realPid exit=$exitStatus")
            // 注意：这里**不能**打 session?.pid —— Termux 已经把 mShellPid 抹成 -1，
            // 打出来只会误导下一次排查（现场日志里的「pid=-1」就是这么来的）。
            AppLog.i(TAG, "PTY 进程退出 pid=$realPid exit=$exitStatus 明细=$detail")
            this@PtySession.onSessionFinished?.invoke(exitStatus)
        }

        override fun onCopyTextToClipboard(session: TerminalSession?, text: String?) {
            if (text.isNullOrEmpty()) return
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
            runCatching { cm.setPrimaryClip(ClipData.newPlainText("terminal", text)) }
                .onFailure { Log.w(TAG, "setPrimaryClip failed: ${it.message}") }
        }

        override fun onPasteTextFromClipboard(session: TerminalSession?) {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
            val clip = if (cm.hasPrimaryClip()) cm.primaryClip else null
            val item = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0) ?: return
            val text = item.coerceToText(context)?.toString() ?: return
            if (text.isEmpty()) return
            // 终端里换行按回车（\r）算；粘贴多行脚本时 LF 会被当成行编辑而不是执行
            session?.write(text.replace("\r\n", "\r").replace('\n', '\r'))
        }

        override fun onBell(session: TerminalSession?) {
            this@PtySession.onBell?.invoke()
        }

        override fun onColorsChanged(session: TerminalSession?) {
            // TerminalView 每次重绘都从 emulator 取色，这里不需要主动做什么
            attachedView?.onScreenUpdated()
        }

        override fun onTerminalCursorStateChange(state: Boolean) = Unit

        override fun getTerminalCursorStyle(): Int? = null

        override fun logError(tag: String?, message: String?) {
            Log.e(TAG, "${tag ?: "-"}: $message")
        }

        override fun logWarn(tag: String?, message: String?) {
            Log.w(TAG, "${tag ?: "-"}: $message")
        }

        override fun logInfo(tag: String?, message: String?) {
            Log.i(TAG, "${tag ?: "-"}: $message")
        }

        // P1-4：Termux 的 debug/verbose 会把屏幕内容（含命令、路径、可能的口令）刷进 logcat，
        // release 一律丢掉；需要排查时在 debug 构建里临时打开。
        override fun logDebug(tag: String?, message: String?) = Unit

        override fun logVerbose(tag: String?, message: String?) = Unit

        override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) {
            Log.e(TAG, "${tag ?: "-"}: $message", e)
        }

        override fun logStackTrace(tag: String?, e: Exception?) {
            Log.e(TAG, tag ?: "-", e)
        }
    }
}
