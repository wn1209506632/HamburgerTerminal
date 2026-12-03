package com.tencent.weishi.core.prefs

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build

/**
 * 终端字体与配色持久化：纯 SharedPreferences，无 Compose 依赖。
 *
 * 拆自原 :app 的 terminal 包 TerminalPreferences（该类同时含存储与 Compose 糖）。
 * 存储部分落在 :core:prefs，供 :core:terminal / :file 等任意模块使用而不牵连 Compose；
 * Compose 侧扩展（sp / Color）在 :core:terminal 的 TerminalPrefsCompose.kt。
 *
 * SharedPreferences 文件名与 key 保持原样，升级后用户已有设置不丢。
 */
class TerminalPrefs(context: Context) {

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

    fun isTermuxInstalled(): Boolean = try {
        @Suppress("DEPRECATION")
        if (Build.VERSION.SDK_INT >= 33) {
            appCtx.packageManager.getPackageInfo(TERMUX_PACKAGE, PackageManager.PackageInfoFlags.of(0))
        } else {
            appCtx.packageManager.getPackageInfo(TERMUX_PACKAGE, 0)
        }
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    companion object {
        /** Termux 官方包名；:core:termux 的 TermuxRun 反向引用这里，保证依赖单向。 */
        const val TERMUX_PACKAGE = "com.termux"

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
