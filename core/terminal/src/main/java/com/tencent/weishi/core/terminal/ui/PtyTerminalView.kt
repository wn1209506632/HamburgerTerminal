package com.tencent.weishi.core.terminal.ui

import android.content.Context
import android.graphics.Color as AndroidColor
import android.util.TypedValue
import android.view.inputmethod.InputMethodManager
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import com.tencent.weishi.core.common.AppLog
import com.tencent.weishi.core.terminal.pty.PtySession
import com.tencent.weishi.core.terminal.pty.PtyViewClient
import com.termux.view.TerminalView
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.roundToInt

private const val TAG = "PtyTerminalView"

/**
 * Compose ↔ 真 PTY 之间的句柄（P4-2）。
 *
 * [PtyTerminalView] 负责把 [TerminalView] 建出来并接上会话；页面层（`TerminalScreen`）通过本类
 * 写命令、改字号/配色、唤起键盘。分开的理由：AndroidView 的 factory 只跑一次，页面层拿不到
 * 那个 View 实例，只能靠一个稳定对象中转。
 */
class PtyTerminalHandle {

    var view: TerminalView? = null
        internal set

    var client: PtyViewClient? = null
        internal set

    var session: PtySession? = null
        internal set

    /** emulator（= PTY 进程 + 行列）是否已就绪；命令注入必须等它。 */
    var emulatorReady: Boolean = false
        private set

    private var readyCallback: (() -> Unit)? = null

    /**
     * emulator 就绪回调。每次 resize 都会重新回调（TerminalView 的行列变了会重建 emulator），
     * 所以调用方要自己做「只初始化一次」的守卫。
     *
     * 允许在已经就绪之后再赋值：直接补调一次，避免 DisposableEffect 晚于首次 layout 时漏掉信号。
     */
    var onEmulatorReady: (() -> Unit)?
        get() = readyCallback
        set(value) {
            readyCallback = value
            if (value != null && emulatorReady) value.invoke()
        }

    private var restartAction: (() -> Unit)? = null

    /** 修饰键状态变化（键栏高亮用）。[PtyViewClient] 一次性消耗掉 Ctrl/Alt 后会回调。 */
    var onModifierChanged: ((ctrl: Boolean, alt: Boolean) -> Unit)? = null

    internal fun markEmulatorReady() {
        emulatorReady = true
        readyCallback?.invoke()
    }

    internal fun notifyModifiers() {
        onModifierChanged?.invoke(client?.ctrlPressed == true, client?.altPressed == true)
    }

    internal fun bindRestart(action: (() -> Unit)?) {
        restartAction = action
    }

    /** 向 PTY 写原始字符串（控制序列也走这里）。 */
    fun write(text: String) {
        session?.write(text)
    }

    /** 执行一行命令：PTY 里回车是 CR，不是 LF。 */
    fun writeLine(line: String) {
        session?.write("$line\r")
    }

    /** 当前屏幕 + 回滚缓冲的纯文本。 */
    fun transcript(): String = session?.transcript().orEmpty()

    fun requestFocus() {
        view?.requestFocus()
    }

    /** 点终端区域 / 键栏按键后把输入法叫出来。 */
    fun focusAndShowIme() {
        val v = view ?: return
        v.requestFocus()
        (v.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
            ?.showSoftInput(v, InputMethodManager.SHOW_IMPLICIT)
    }

    fun setTextSizePx(px: Int) {
        view?.setTextSize(px)
    }

    /** 主题下发：Termux 0.118.0 没有 setColor，只能写 emulator 调色板（见 [PtySession.setColors]）。 */
    fun applyTheme(foregroundArgb: Int, backgroundArgb: Int) {
        session?.setColors(foregroundArgb, backgroundArgb)
    }

    /** 会话退出后由页面层点「重启」调用；复用同一条 shell 候选。 */
    fun restart() {
        restartAction?.invoke()
    }
}

/**
 * Compose 里的真 PTY 终端（P4-1 / P4-2）。
 *
 * 只是 [PtySession] + [PtyViewClient] 的宿主 View 包装。默认 shell 走 [PtySession.shellCandidates]：
 * KernelSU/Magisk 的 `su -c` 优先，其次 AOSP/toybox 的 `su root /system/bin/sh -i`，
 * 最后退回普通 `/system/bin/sh -i`。「起来就退出且一个字符都没输出」会自动试下一条候选，
 * 所以同一个 APK 在真机（root）和模拟器（无可用 su）都能进到真 shell。
 *
 * 四个 spike 坑（照做，不要"优化"）：
 * 1. **不要加 `com.google.guava:listenablefuture:9999.0-empty-to-avoid-conflict-with-guava`**
 *    （见 core/terminal/build.gradle 注释）：空包会抽走 androidx 的 ListenableFuture，
 *    实测启动 6 秒后 ProfileInstaller NoClassDefFoundError 整进程崩，和本文件无关但同批引入。
 * 2. `TerminalSessionClient.onTextChanged()` 必须调 `TerminalView.onScreenUpdated()`（在
 *    [PtySession] 的 SessionClient 里做了）。少了它：transcript 有字、屏幕永远黑。
 * 3. `attachSession()` 必须在 `view.post {}` 里（下面 factory 内）。`updateSize()` 在 width=0 时
 *    直接 return，PTY 根本不启动；`TerminalView.onSizeChanged()` 之后会补一次 `updateSize()`，
 *    所以 post 是安全下限，别再往前提。
 * 4. targetSdk 36 在 Android 15+ 强制 edge-to-edge：不加 insets padding 第一行会被状态栏盖住。
 *    这里用 `systemBarsPadding().imePadding()`（Compose 会消费 insets，两者叠加不会重复留白）。
 *
 * @param modifier 外部约束；insets/背景已经内建，外层不要再重复 pad（除非 [applyInsets] = false）。
 * @param shellPath 单条 shell 兜底（[shellCandidates] 为 null 时才用）。
 * @param args null → `["-c", "exec /system/bin/sh -i"]`；只在首次组合生效。
 * @param shellCandidates 启动候选链，见 [PtySession.shellCandidates]。
 * @param textSizeSp 字号（sp），内部按 scaledDensity 换成 px 交给 TerminalView；变化时热更新。
 * @param foregroundArgb / backgroundArgb 主题色；null = 用 Termux 默认。
 * @param applyInsets 宿主已经处理 insets 时置 false，避免双重留白。
 * @param handle 页面层用来写命令/改字号/唤起键盘的句柄；不传则内部自建（外部拿不到）。
 * @param onSessionFinished 会话正常退出（退出码 0 / 用户 exit），参数为 exit status。
 * @param onSessionFailure 候选链**全部**失败：参数是逐级失败原因（每级一行）+ 最后退出码。
 *        页面据此显示醒目横幅并提供「重启」，替代过去那句没头没尾的「会话已结束」。
 * @param onSessionReady 会话 attach 完成（PTY 已 spawn 或即将 spawn）。
 */
@Composable
fun PtyTerminalView(
    modifier: Modifier = Modifier,
    shellPath: String = PtySession.DEFAULT_SHELL_PATH,
    args: Array<String>? = null,
    shellCandidates: List<PtySession.ShellSpec>? = null,
    textSizeSp: Int = PtySession.DEFAULT_TEXT_SIZE_SP,
    foregroundArgb: Long? = null,
    backgroundArgb: Long? = null,
    applyInsets: Boolean = true,
    handle: PtyTerminalHandle? = null,
    onSessionFinished: (exitStatus: Int) -> Unit = {},
    onSessionFailure: (reasons: List<String>, exitStatus: Int) -> Unit = { _, _ -> },
    onSessionReady: ((PtySession) -> Unit)? = null,
) {
    val context = LocalContext.current
    val session = remember(context) { PtySession(context) }
    val internalHandle = remember { PtyTerminalHandle() }
    val h = handle ?: internalHandle

    val latestOnFinished by rememberUpdatedState(onSessionFinished)
    val latestOnFailure by rememberUpdatedState(onSessionFailure)
    val latestOnReady by rememberUpdatedState(onSessionReady)

    // 候选链：调用方不传就按 shellPath/args 造一条，旧签名照常可用
    val candidates = remember {
        shellCandidates?.takeIf { it.isNotEmpty() }
            ?: listOf(
                PtySession.ShellSpec(
                    shellPath,
                    args?.copyOf() ?: PtySession.defaultShellArgs(),
                    shellPath.contains("su"),
                )
            )
    }
    val candidateIndex = remember { AtomicInteger(0) }

    // 候选链一次性打全量（几级、每级命令）—— 现场排查第一眼要看的就是这个。
    LaunchedEffect(candidates) {
        AppLog.i(TAG, "PTY 候选链共 ${candidates.size} 级:\n" + PtySession.describeChain(candidates))
    }

    val textSizePx = remember(textSizeSp, context) {
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            textSizeSp.toFloat(),
            context.resources.displayMetrics,
        ).roundToInt().coerceIn(PtyViewClient.MIN_TEXT_SIZE_PX, PtyViewClient.MAX_TEXT_SIZE_PX)
    }

    var terminalView by remember { mutableStateOf<TerminalView?>(null) }
    var emulatorVersion by remember { mutableIntStateOf(0) }

    // 快速进出页面时 post 可能还没执行就被 dispose —— 用标记挡掉，否则会漏一个 root shell
    val disposed = remember(session) { AtomicBoolean(false) }

    DisposableEffect(session) {
        session.onSessionFinished = { status ->
            val idx = candidateIndex.get()
            val spec = candidates.getOrNull(idx)
            val attempt = session.lastAttempt
            val next = idx + 1
            // 是否还有下一条 / 该不该换：判定规则集中在 PtySession.shouldFallback
            // （su 失败一律回落；普通 shell 只在「没输出 / 秒退」时回落）。
            val canRetry = next < candidates.size &&
                PtySession.shouldFallback(spec, status, session.hasOutput, attempt?.elapsedMs ?: 0L)
            val tv = terminalView
            if (canRetry && tv != null) {
                val reason = attempt?.describe() ?: "#${idx + 1} exit=$status"
                val nextSpec = candidates[next]
                AppLog.w(TAG, "PTY 候选 #${idx + 1} 失败（$reason），回落到 ${nextSpec.label}")
                candidateIndex.set(next)
                tv.post {
                    if (disposed.get()) return@post
                    session.start(
                        tv,
                        nextSpec.path,
                        nextSpec.args,
                        attemptNo = next + 1,
                        attemptTotal = candidates.size,
                        asRoot = nextSpec.asRoot,
                    )
                    tv.requestFocus()
                    latestOnReady?.invoke(session)
                    // 在终端里说明「为什么换了 shell」：写屏幕缓冲区，不产生命令行回显
                    tv.postDelayed({
                        if (!disposed.get()) {
                            session.appendNotice(
                                "⚠ 上一个启动方式失败：$reason\n" +
                                    "→ 已改用 ${nextSpec.label}" +
                                    (if (nextSpec.asRoot) "" else "（提示符是 \$ 表示普通用户权限）")
                            )
                        }
                    }, 400L)
                }
            } else {
                // 没有下一条可试：把每一级的失败原因逐行贴进终端，别再只甩一句「会话已结束」
                val report = session.failureReport()
                val text = buildString {
                    append("[进程已退出，退出码=$status]\n")
                    if (report.size > 1 || status != 0) {
                        append("启动方式逐条结果：\n")
                        report.forEach { append("  $it\n") }
                        append("点右上角「重启终端」重试；详细日志见 ⋮ → 日志")
                    }
                }
                AppLog.e(TAG, "PTY 会话结束且无候选可回落：\n$text")
                tv?.post {
                    if (!disposed.get()) session.appendNotice(text, error = status != 0)
                }
                if (status != 0) {
                    latestOnFailure(report, status)
                } else {
                    latestOnFinished(status)
                }
            }
        }
        h.bindRestart {
            val tv = terminalView ?: return@bindRestart
            // 重启 = 从头再走一遍完整候选链（用户可能刚在 root 管理器里点了授权）
            candidateIndex.set(0)
            val spec = candidates.first()
            AppLog.i(TAG, "PTY 重启：${spec.label}")
            session.start(tv, spec.path, spec.args, attemptNo = 1, attemptTotal = candidates.size, asRoot = spec.asRoot)
            tv.requestFocus()
        }
        onDispose {
            disposed.set(true)
            session.onSessionFinished = null
            h.bindRestart(null)
            h.onEmulatorReady = null
            session.stop()
        }
    }

    // 字号热更新：setTextSize 内部会重建 renderer 并 updateSize()，PTY 收到新的 winsize
    LaunchedEffect(textSizePx) {
        h.setTextSizePx(textSizePx)
    }

    // 主题热更新：等 emulator 起来才能写调色板；resize 重建 emulator 后要重刷一次
    LaunchedEffect(foregroundArgb, backgroundArgb, emulatorVersion) {
        val fg = foregroundArgb?.toInt() ?: return@LaunchedEffect
        val bg = backgroundArgb?.toInt() ?: return@LaunchedEffect
        if (emulatorVersion == 0) return@LaunchedEffect
        session.setColors(fg, bg)
    }

    AndroidView(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
            .let { if (applyInsets) it.systemBarsPadding().imePadding() else it },
        factory = { ctx ->
            val tv = TerminalView(ctx, null)
            val viewClient = PtyViewClient(tv, textSizePx).apply {
                onEmulatorSet = {
                    // 这里是全流程中唯一能读到真实 pid 的时机（见 PtySession.onEmulatorReady）。
                    // 返回 false = createSubprocess 失败，Termux 不会回调 onSessionFinished，
                    // 必须由我们主动收尾，否则界面永远空屏、候选链也停在这里。
                    val ok = session.onEmulatorReady()
                    emulatorVersion++
                    if (ok) {
                        h.markEmulatorReady()
                    } else {
                        tv.post { if (!disposed.get()) session.abandonDeadSession() }
                    }
                }
                onModifierChanged = { h.notifyModifiers() }
            }
            tv.apply {
                // renderer 画自己的背景，这层只是防止 insets 区域透出下层页面
                setBackgroundColor(AndroidColor.BLACK)
                isFocusable = true
                isFocusableInTouchMode = true
                setTextSize(textSizePx)
                setTerminalViewClient(viewClient)

                h.view = this
                h.client = viewClient
                h.session = session

                // 坑 3：等 view 挂到窗口再 attach。此时 width 可能还是 0（attach 早于 measure），
                // 没关系 —— TerminalView.onSizeChanged() 会在 layout 后补 updateSize()，
                // 那一步才真正 initializeEmulator() + JNI.createSubprocess()。
                post {
                    if (disposed.get()) return@post
                    val idx = candidateIndex.get().coerceIn(0, candidates.lastIndex)
                    val spec = candidates[idx]
                    session.start(
                        this,
                        spec.path,
                        spec.args,
                        attemptNo = idx + 1,
                        attemptTotal = candidates.size,
                        asRoot = spec.asRoot,
                    )
                    requestFocus()
                    latestOnReady?.invoke(session)
                }
            }
            terminalView = tv
            tv
        },
    )
}
