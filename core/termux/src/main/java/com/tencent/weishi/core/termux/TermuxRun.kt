package com.tencent.weishi.core.termux

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import com.tencent.weishi.core.prefs.TerminalPrefs

/**
 * 通过 Termux 官方 [RUN_COMMAND](https://github.com/termux/termux-app/wiki/RUN_COMMAND-Intent)
 * 在 Termux 的 bash 环境中执行脚本（需已安装 Termux，且用户在 Termux 中开启 `allow-external-apps=true`，
 * 并在系统设置中授予本应用「在 Termux 环境中运行命令」权限）。
 *
 * 包名常量统一在 [TerminalPrefs.TERMUX_PACKAGE]（:core:prefs）：本模块单向依赖 :core:prefs，
 * 常量放这里会让 :core:prefs 反过来依赖 :core:termux，形成环。
 */
object TermuxRun {
    private const val TAG = "TermuxRun"

    private const val RUN_COMMAND_SERVICE = "com.termux.app.RunCommandService"
    private const val ACTION_RUN_COMMAND = "com.termux.RUN_COMMAND"

    private const val EXTRA_COMMAND_PATH = "com.termux.RUN_COMMAND_PATH"
    private const val EXTRA_ARGUMENTS = "com.termux.RUN_COMMAND_ARGUMENTS"
    private const val EXTRA_WORKDIR = "com.termux.RUN_COMMAND_WORKDIR"
    private const val EXTRA_BACKGROUND = "com.termux.RUN_COMMAND_BACKGROUND"
    private const val EXTRA_SESSION_ACTION = "com.termux.RUN_COMMAND_SESSION_ACTION"

    private const val TERMUX_BASH = "/data/data/com.termux/files/usr/bin/bash"

    fun isInstalled(context: Context): Boolean = try {
        @Suppress("DEPRECATION")
        if (Build.VERSION.SDK_INT >= 33) {
            context.packageManager.getPackageInfo(TerminalPrefs.TERMUX_PACKAGE, PackageManager.PackageInfoFlags.of(0))
        } else {
            context.packageManager.getPackageInfo(TerminalPrefs.TERMUX_PACKAGE, 0)
        }
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    /**
     * 使用 Termux 的 bash 执行 [scriptAbsolutePath]，工作目录为 [workDir]。
     * @return 是否已成功把 Intent 交给 Termux（不代表脚本已跑完）。
     */
    fun runScript(context: Context, workDir: String, scriptAbsolutePath: String): Boolean {
        if (!isInstalled(context)) return false
        val intent = Intent().apply {
            component = ComponentName(TerminalPrefs.TERMUX_PACKAGE, RUN_COMMAND_SERVICE)
            action = ACTION_RUN_COMMAND
            putExtra(EXTRA_COMMAND_PATH, TERMUX_BASH)
            putExtra(EXTRA_ARGUMENTS, arrayOf(scriptAbsolutePath))
            putExtra(EXTRA_WORKDIR, workDir)
            putExtra(EXTRA_BACKGROUND, false)
            putExtra(EXTRA_SESSION_ACTION, "0")
        }
        return try {
            ContextCompat.startForegroundService(context.applicationContext, intent)
            true
        } catch (e: Exception) {
            Log.w(TAG, "RUN_COMMAND failed: ${e.message}")
            false
        }
    }
}
