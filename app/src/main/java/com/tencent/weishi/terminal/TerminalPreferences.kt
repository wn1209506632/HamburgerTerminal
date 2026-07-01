package com.tencent.weishi.terminal

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.compose.ui.graphics.Color
import com.tencent.weishi.termux.TermuxRun
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp

/**
 * 终端字体与配色持久化，纯 SharedPreferences，无额外依赖。
 */
class TerminalPreferences(context: Context) {

    private val appCtx = context.applicationContext
    private val prefs = appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    var fontSizeSp: Float
        get() = prefs.getFloat(KEY_FONT_SP, 12f)
        set(value) {
            prefs.edit().putFloat(KEY_FONT_SP, value.coerceIn(8f, 24f)).apply()
        }

    var backgroundColorArgb: Long
        get() = prefs.getLong(KEY_BG, DEFAULT_BG)
        set(value) {
            prefs.edit().putLong(KEY_BG, value).apply()
        }

    var foregroundColorArgb: Long
        get() = prefs.getLong(KEY_FG, DEFAULT_FG)
        set(value) {
            prefs.edit().putLong(KEY_FG, value).apply()
        }

    fun fontSizeTextUnit(): TextUnit = fontSizeSp.sp

    fun backgroundColor(): Color = Color(backgroundColorArgb or (0xFFL shl 24))

    fun foregroundColor(): Color = Color(foregroundColorArgb or (0xFFL shl 24))

    /** 上次是否勾选 ROOT 执行脚本 */
    var scriptExecUseRoot: Boolean
        get() = prefs.getBoolean(KEY_SCRIPT_ROOT, false)
        set(value) {
            prefs.edit().putBoolean(KEY_SCRIPT_ROOT, value).apply()
        }

    /**
     * 是否优先用 Termux 执行 .sh。
     * 若用户从未设置过 [KEY_SCRIPT_TERMUX_SET]，且本机已安装 Termux，则默认 true（自动走 Termux）。
     */
    fun getScriptPreferTermux(): Boolean {
        if (!prefs.getBoolean(KEY_SCRIPT_TERMUX_SET, false)) {
            return isTermuxInstalled()
        }
        return prefs.getBoolean(KEY_SCRIPT_TERMUX, false)
    }

    fun setScriptPreferTermux(value: Boolean) {
        prefs.edit()
            .putBoolean(KEY_SCRIPT_TERMUX_SET, true)
            .putBoolean(KEY_SCRIPT_TERMUX, value)
            .apply()
    }

    private fun isTermuxInstalled(): Boolean = try {
        @Suppress("DEPRECATION")
        if (Build.VERSION.SDK_INT >= 33) {
            appCtx.packageManager.getPackageInfo(TermuxRun.TERMUX_PACKAGE, PackageManager.PackageInfoFlags.of(0))
        } else {
            appCtx.packageManager.getPackageInfo(TermuxRun.TERMUX_PACKAGE, 0)
        }
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    companion object {
        private const val PREFS = "terminal_prefs"
        private const val KEY_FONT_SP = "font_sp"
        private const val KEY_BG = "bg_argb"
        private const val KEY_FG = "fg_argb"
        private const val KEY_SCRIPT_ROOT = "script_use_root"
        private const val KEY_SCRIPT_TERMUX = "script_prefer_termux"
        private const val KEY_SCRIPT_TERMUX_SET = "script_prefer_termux_explicit"
        /** 默认：深灰底（与文件页一致） */
        private const val DEFAULT_BG = 0xFF2B2B2BL
        /** 默认：青色字 */
        private const val DEFAULT_FG = 0xFF4EC9B0L
    }
}
