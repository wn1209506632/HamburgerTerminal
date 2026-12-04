package com.tencent.weishi.core.terminal.pty

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.util.Log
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
    }

    companion object {
        private const val TAG = "PtySession"

        /** 默认走 su：libtermux.so 的 forkpty + KernelSU su 已在真机验证（得到 `:/ #`）。 */
        const val DEFAULT_SHELL_PATH = "/system/bin/su"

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
         * 候选链，按优先级排列；[PtyTerminalView] 在「一个字符都没输出就退出」时自动试下一条。
         *
         * [ShellSpec.args] **不含 argv[0]**（语义同 [defaultShellArgs]，从 `-c` / `root` / `-i`
         * 开始）；[start] 会用 [argvWithProgramName] 把 `shellPath` 补成 argv[0]。
         *
         * 注意 [File.canExecute] 是**按本应用 uid** 判断的：模拟器上
         * `/system/xbin/su` 是 `-rwsr-x--- root shell`，app 根本执行不了，这里就会被跳过，
         * 不会白弹一次失败。
         */
        fun shellCandidates(): List<ShellSpec> = buildList {
            val binSu = File("/system/bin/su")
            if (binSu.canExecute()) {
                add(ShellSpec(binSu.absolutePath, arrayOf("-c", "exec /system/bin/sh -i"), asRoot = true))
            }
            val xbinSu = File("/system/xbin/su")
            if (xbinSu.canExecute()) {
                add(ShellSpec(xbinSu.absolutePath, arrayOf("root", "/system/bin/sh", "-i"), asRoot = true))
            }
            val sh = File("/system/bin/sh")
            if (sh.canExecute()) {
                add(ShellSpec(sh.absolutePath, arrayOf("-i"), asRoot = false))
            }
        }
    }

    /** 当前会话；PTY 未启动（view 还没有尺寸）时 [TerminalSession.getEmulator] 仍为 null。 */
    var session: TerminalSession? = null
        private set

    /** attach 过的 View，用于 onTextChanged 里刷新屏幕；detach 后置 null。 */
    private var attachedView: TerminalView? = null

    private val client = SessionClient()

    /** 会话退出（主线程回调），参数为退出码。su 首次未授权通常 exit=1，需要引导用户去 root 管理器授权后重试。 */
    var onSessionFinished: ((exitStatus: Int) -> Unit)? = null

    /** 终端标题变化（OSC 0/2，`vim`/`ssh` 会改），可接 UI 标题栏。 */
    var onTitleChanged: ((title: String) -> Unit)? = null

    /** BEL（`\a`）。 */
    var onBell: (() -> Unit)? = null

    val isRunning: Boolean get() = session?.isRunning == true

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
     */
    fun start(
        view: TerminalView,
        shellPath: String = DEFAULT_SHELL_PATH,
        args: Array<String> = defaultShellArgs(),
        cwd: String = "/",
    ) {
        attachedView = view

        // argv[0] 必须是 shellPath 自己：JNI 是 execvp(cmd, argv)，args 原样进子进程。
        // 少了它，KernelSU 的 ksud multicall 会把 "-c" 当程序名，掉进 clap 顶层 CLI 后 exit 2。
        val argv = argvWithProgramName(shellPath, args)

        val current = session
        val target = if (current != null && current.isRunning) {
            current
        } else {
            // 上一个会话已退出（例如 su 拒绝授权 exit=1）：先收尸，再建新的
            current?.let { runCatching { it.finishIfRunning() } }
            TerminalSession(
                shellPath,
                cwd,
                argv,
                envWithTmp(),
                DEFAULT_TRANSCRIPT_ROWS,
                client,
            ).also {
                session = it
                Log.i(TAG, "session created shell=$shellPath args=${argv.contentToString()}")
            }
        }
        view.attachSession(target)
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
        runCatching { current.finishIfRunning() }
            .onFailure { Log.w(TAG, "finishIfRunning failed: ${it.message}") }
    }

    private inner class SessionClient : TerminalSessionClient {

        /**
         * 坑 2：TerminalSession 只在「有新输出」时回调本方法，它**不会**替你刷新 View。
         * 不调 onScreenUpdated() 的话，attach 时画一次黑屏后永远不重绘。
         */
        override fun onTextChanged(session: TerminalSession?) {
            hasOutput = true
            attachedView?.onScreenUpdated()
        }

        override fun onTitleChanged(session: TerminalSession?) {
            val title = session?.title ?: return
            this@PtySession.onTitleChanged?.invoke(title)
        }

        override fun onSessionFinished(session: TerminalSession?) {
            val exitStatus = session?.exitStatus ?: -1
            Log.i(TAG, "session finished pid=${session?.pid} exit=$exitStatus")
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
