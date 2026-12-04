package com.tencent.weishi.core.terminal.pty

import android.content.Context
import android.util.Log
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.inputmethod.InputMethodManager
import com.tencent.weishi.core.common.AppLog
import com.termux.terminal.TerminalSession
import com.termux.view.TerminalView
import com.termux.view.TerminalViewClient
import kotlin.math.roundToInt

/**
 * 最小 [TerminalViewClient] 实现（P4-1）。
 *
 * 参考 termux-app 自己的 `TermuxViewClient`，但**刻意不引 termux-shared**：
 * 那个模块的 TermuxViewClient 依赖 TermuxActivity / TermuxProperties / TerminalToolbarViewPager
 * 等一堆 app 级类，拉进来体积大、还得改 targetSdk/命名空间。
 *
 * 输入为什么能进 PTY（别把返回值改错）：
 * - `TerminalView.onKeyDown()` 自己就处理了 Ctrl/Alt 组合（Ctrl-C→0x03、Ctrl-D→0x04）、
 *   方向键/功能键（`KeyHandler`）和 `getUnicodeChar()` 普通字符，之后走 `inputCodePoint()`
 *   → `writeCodePoint()` 写进 PTY。
 * - `TerminalView.onCreateInputConnection()` 内部的 BaseInputConnection 会把 IME 文本拆成
 *   codePoint 交给 `inputCodePoint()`，同样最终写进 PTY。
 * - 所以本类里 `onKeyDown` / `onCodePoint` **返回 false 就是正确行为**（表示「我没消费，交给 View」）；
 *   返回 true 会把这一次输入直接吞掉。这里只兜 View 不管的几件事：Back→ESC、点一下弹 IME、
 *   双指缩放调字号、日志。
 */
class PtyViewClient(
    private val view: TerminalView,
    initialTextSizePx: Int = DEFAULT_TEXT_SIZE_PX,
) : TerminalViewClient {

    companion object {
        private const val TAG = "PtyViewClient"

        /** [TerminalView.setTextSize] 收的是 px（TerminalRenderer 直接塞给 Paint），不是 sp。 */
        const val DEFAULT_TEXT_SIZE_PX = 42
        const val MIN_TEXT_SIZE_PX = 16
        const val MAX_TEXT_SIZE_PX = 160
    }

    /** 当前字号（px）。双指缩放会改它，并立即 setTextSize → updateSize → TIOCSWINSZ。 */
    var textSizePx: Int = initialTextSizePx.coerceIn(MIN_TEXT_SIZE_PX, MAX_TEXT_SIZE_PX)
        private set

    /** 预留：以后接扩展键栏（TerminalKeyBar）时由它置位，[readControlKey] 等直接读。 */
    var ctrlPressed: Boolean = false
    var altPressed: Boolean = false
    var shiftPressed: Boolean = false
    var fnPressed: Boolean = false

    /** 修饰键状态变化（键栏高亮用；一次性修饰被消耗后也会回调）。 */
    var onModifierChanged: (() -> Unit)? = null

    fun setCtrl(pressed: Boolean) {
        if (ctrlPressed == pressed) return
        ctrlPressed = pressed
        onModifierChanged?.invoke()
    }

    fun setAlt(pressed: Boolean) {
        if (altPressed == pressed) return
        altPressed = pressed
        onModifierChanged?.invoke()
    }

    fun toggleCtrl() = setCtrl(!ctrlPressed)

    fun toggleAlt() = setAlt(!altPressed)

    /** 返回键是否映射为 ESC。默认 false：先保证系统返回能退出页面，等接了导航再按需打开。 */
    var backButtonAsEscape: Boolean = false

    /** PTY 首次拿到行列（renderer 就绪）回调，可用于「终端已就绪」埋点。 */
    var onEmulatorSet: (() -> Unit)? = null

    // ---------------------------------------------------------------- 手势

    /**
     * 双指缩放。[scale] 是 TerminalView 累计后的倍数（`mScaleFactor *= scale` 再进来），
     * 返回 1.0f 表示「已消费，清零累计」。
     */
    override fun onScale(scale: Float): Float {
        if (scale < 0.9f || scale > 1.1f) {
            val next = (textSizePx * scale).roundToInt()
                .coerceIn(MIN_TEXT_SIZE_PX, MAX_TEXT_SIZE_PX)
            if (next != textSizePx) {
                textSizePx = next
                // setTextSize 内部重建 renderer 并调 updateSize()，PTY 会收到新的 winsize
                view.setTextSize(next)
            }
        }
        return 1.0f
    }

    /** TerminalView 在 onSingleTapUp 里已经 requestFocus()，这里只负责把输入法叫出来。 */
    override fun onSingleTapUp(event: MotionEvent?) {
        view.requestFocus()
        showIme()
    }

    /** 返回 false → TerminalView 自己进入文本选择模式（长按选择/复制）。 */
    override fun onLongPress(event: MotionEvent?): Boolean = false

    override fun copyModeChanged(copyMode: Boolean) = Unit

    // ---------------------------------------------------------------- 按键

    /**
     * 只处理 Back；其余返回 false，交给 TerminalView 原生路径（见类注释）。
     * 注意 Ctrl-C 这种组合**不要**在这里自己写 0x03，否则会和 View 内部路径重复发送。
     */
    override fun onKeyDown(keyCode: Int, event: KeyEvent?, session: TerminalSession?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            if (view.isSelectingText) {
                view.stopTextSelectionMode()
                return true
            }
            if (backButtonAsEscape && session != null) {
                session.write("\u001B")
                return true
            }
        }
        return false
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean = false

    /**
     * 返回 false 是关键：TerminalView 会在 `inputCodePoint()` 里做 Ctrl 转换
     * （a-z → 0x01-0x1A）、Alt 前缀 ESC、以及 `writeCodePoint()`。
     *
     * 一次性修饰键在这里收尾：`inputCodePoint()` 是**先**用 `readControlKey()` 算好本次
     * `controlDown`，**再**调本方法的（见 TerminalView.inputCodePoint），所以此刻清位只影响
     * 下一次按键 —— 正是键栏「按一下 Ctrl，下一个字母带修饰」的语义。
     */
    override fun onCodePoint(codePoint: Int, ctrlDown: Boolean, session: TerminalSession?): Boolean {
        if (ctrlPressed || altPressed || shiftPressed) {
            ctrlPressed = false
            altPressed = false
            shiftPressed = false
            onModifierChanged?.invoke()
        }
        return false
    }

    // ---------------------------------------------------------------- 修饰键状态

    override fun readControlKey(): Boolean = ctrlPressed

    override fun readAltKey(): Boolean = altPressed

    override fun readShiftKey(): Boolean = shiftPressed

    override fun readFnKey(): Boolean = fnPressed

    // ---------------------------------------------------------------- View 配置

    /**
     * true → onCreateInputConnection 用 TYPE_TEXT_VARIATION_VISIBLE_PASSWORD（禁联想）。
     * 终端必须关掉输入法的候选/自动纠错，spike 用 true 验证过。
     */
    override fun shouldEnforceCharBasedInput(): Boolean = true

    /** 某些输入法的 Ctrl+Space 会吞键，Termux 用这个开关兜；先关。 */
    override fun shouldUseCtrlSpaceWorkaround(): Boolean = false

    override fun shouldBackButtonBeMappedToEscape(): Boolean = backButtonAsEscape

    /** 本 View 就是唯一的终端视图（没有 EditText 之类的「备用视图」）。 */
    override fun isTerminalViewSelected(): Boolean = true

    override fun onEmulatorSet() {
        val s = view.currentSession
        val emulator = s?.emulator
        // pid 出现在这里才有意义：此刻 createSubprocess 刚返回，还没被 Termux 抹成 -1。
        // 之后再读只会拿到 -1（cleanupResources 在回调前就改了 mShellPid）。
        val pid = s?.pid ?: 0
        // 落盘日志（用户机器上没有 adb，只能靠 ⋮ → 日志 把现场捞出来）
        AppLog.i(TAG, "onEmulatorSet cols=${emulator?.mColumns} rows=${emulator?.mRows} pid=$pid textSizePx=$textSizePx")
        if (pid <= 0) {
            AppLog.e(TAG, "onEmulatorSet 但 pid=$pid：createSubprocess 没有创建出子进程（PTY 创建失败）")
        }
        onEmulatorSet?.invoke()
    }

    // ---------------------------------------------------------------- 日志

    override fun logError(tag: String?, message: String?) {
        Log.e(TAG, "${tag ?: "-"}: $message")
    }

    override fun logWarn(tag: String?, message: String?) {
        Log.w(TAG, "${tag ?: "-"}: $message")
    }

    override fun logInfo(tag: String?, message: String?) {
        Log.i(TAG, "${tag ?: "-"}: $message")
    }

    // P1-4：debug/verbose 会把终端屏幕内容刷进 logcat，release 一律丢掉。
    override fun logDebug(tag: String?, message: String?) = Unit

    override fun logVerbose(tag: String?, message: String?) = Unit

    override fun logStackTraceWithMessage(tag: String?, message: String?, e: Exception?) {
        Log.e(TAG, "${tag ?: "-"}: $message", e)
    }

    override fun logStackTrace(tag: String?, e: Exception?) {
        Log.e(TAG, tag ?: "-", e)
    }

    // ----------------------------------------------------------------

    private fun showIme() {
        val imm = view.context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInput(view, InputMethodManager.SHOW_IMPLICIT)
    }
}
