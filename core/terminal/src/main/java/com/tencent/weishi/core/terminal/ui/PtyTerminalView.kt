package com.tencent.weishi.core.terminal.ui

import android.graphics.Color as AndroidColor
import android.util.TypedValue
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import com.tencent.weishi.core.terminal.pty.PtySession
import com.tencent.weishi.core.terminal.pty.PtyViewClient
import com.termux.view.TerminalView
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * Compose 里的真 PTY 终端（P4-1）。
 *
 * 只是 [PtySession] + [PtyViewClient] 的宿主 View 包装，**没有**接导航、没有键栏、没有主题，
 * 下一批再由 `TerminalScreen` 切过来。默认 shell 是 `/system/bin/su -c "exec /system/bin/sh -i"`，
 * 首次进入需要 root 管理器授权（未授权 session 会 exit=1，用 [onSessionFinished] 接提示重试）。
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
 * @param shellPath 默认 su。
 * @param args null → `["-c", "exec /system/bin/sh -i"]`；做非 root 验证时可传
 *   `arrayOf("/system/bin/sh", "-i")`。只在首次组合生效（改它需要重建 composable）。
 * @param textSizeSp 字号（sp），内部按 scaledDensity 换成 px 交给 TerminalView。
 * @param applyInsets 宿主已经处理 insets 时置 false，避免双重留白。
 * @param onSessionFinished 会话退出，参数为 exit status（su 未授权通常 1）。
 * @param onSessionReady 会话 attach 完成（PTY 已 spawn 或即将 spawn），下一批接命令菜单用。
 */
@Composable
fun PtyTerminalView(
    modifier: Modifier = Modifier,
    shellPath: String = PtySession.DEFAULT_SHELL_PATH,
    args: Array<String>? = null,
    textSizeSp: Int = PtySession.DEFAULT_TEXT_SIZE_SP,
    applyInsets: Boolean = true,
    onSessionFinished: (exitStatus: Int) -> Unit = {},
    onSessionReady: ((PtySession) -> Unit)? = null,
) {
    val context = LocalContext.current
    val session = remember(context) { PtySession(context) }
    val latestOnFinished by rememberUpdatedState(onSessionFinished)
    val latestOnReady by rememberUpdatedState(onSessionReady)

    // factory 只跑一次；params 变化不重建（换 shell 的场景属于新页面，重建 composable 即可）
    val shellArgs = remember { args?.copyOf() ?: PtySession.defaultShellArgs() }
    val textSizePx = remember(textSizeSp, context) {
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            textSizeSp.toFloat(),
            context.resources.displayMetrics,
        ).roundToInt().coerceIn(PtyViewClient.MIN_TEXT_SIZE_PX, PtyViewClient.MAX_TEXT_SIZE_PX)
    }

    // 快速进出页面时 post 可能还没执行就被 dispose —— 用标记挡掉，否则会漏一个 root shell
    val disposed = remember(session) { AtomicBoolean(false) }

    DisposableEffect(session) {
        session.onSessionFinished = { status -> latestOnFinished(status) }
        onDispose {
            disposed.set(true)
            session.onSessionFinished = null
            session.stop()
        }
    }

    AndroidView(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
            .let { if (applyInsets) it.systemBarsPadding().imePadding() else it },
        factory = { ctx ->
            TerminalView(ctx, null).apply {
                // renderer 画自己的背景，这层只是防止 insets 区域透出下层页面
                setBackgroundColor(AndroidColor.BLACK)
                isFocusable = true
                isFocusableInTouchMode = true
                setTextSize(textSizePx)
                setTerminalViewClient(PtyViewClient(this, textSizePx))

                // 坑 3：等 view 挂到窗口再 attach。此时 width 可能还是 0（attach 早于 measure），
                // 没关系 —— TerminalView.onSizeChanged() 会在 layout 后补 updateSize()，
                // 那一步才真正 initializeEmulator() + JNI.createSubprocess()。
                post {
                    if (disposed.get()) return@post
                    session.start(this, shellPath, shellArgs)
                    requestFocus()
                    latestOnReady?.invoke(session)
                }
            }
        },
    )
}
