package com.tencent.weishi.debug

import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.lifecycle.lifecycleScope
import com.tencent.weishi.core.common.AppLog
import com.tencent.weishi.core.common.AppLogger
import com.tencent.weishi.core.prefs.AppSettings
import com.tencent.weishi.core.prefs.TerminalPrefs
import com.tencent.weishi.core.terminal.TerminalScreen
import com.tencent.weishi.core.terminal.ui.PtyTerminalHandle
import com.tencent.weishi.file.AppLogDialog
import com.tencent.weishi.file.LogViewerActions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * **仅 debug 构建**的自动化探针入口（`app/src/debug`，不进 release 包）。
 *
 * 为什么需要它：真机验证要求「不要用截图 + 看坐标 + 点击」，但终端/日志页都是纯 UI。
 * 这个 Activity 用 `am start` 直接把真实页面组合起来，跑完把结果（PTY transcript、日志行、
 * 剪贴板内容）打进 logcat 与 `filesDir/probe-*.txt`，主控用 `adb shell cat` 读结果即可。
 *
 * 用法：
 * ```
 * # 1) 非 root 模拟：自定义一个不存在的 su → 必须回落到 /system/bin/sh（提示符 $）
 * adb shell am start -n com.tencent.weishi/.debug.TerminalProbeActivity \
 *   --es probe terminal --es su /nonexistent/su --es cwd /sdcard --el dumpMs 6000
 *
 * # 2) 从文件管理器路径执行脚本（等价于点 .sh 执行）
 * adb shell am start -n com.tencent.weishi/.debug.TerminalProbeActivity \
 *   --es probe terminal --es script /sdcard/ht_single.sh --es cwd /sdcard --el dumpMs 8000
 *
 * # 3) 日志页「复制全部」+ 读回剪贴板
 * adb shell am start -n com.tencent.weishi/.debug.TerminalProbeActivity --es probe copylog
 *
 * # 4) 日志页 UI（用于截图核对）
 * adb shell am start -n com.tencent.weishi/.debug.TerminalProbeActivity --es probe logui
 * ```
 * 每条探针结束都会打 `PROBE_DUMP_BEGIN/END`，方便 grep。
 */
class TerminalProbeActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val probe = intent.getStringExtra("probe") ?: "terminal"
        val settings = AppSettings(this)

        // su 覆盖：填一个不存在的路径 = 模拟「有 root 管理器但 su 不可用」的设备
        val suExtra = intent.getStringExtra("su")
        when {
            !suExtra.isNullOrBlank() -> settings.customSuPath = suExtra
            intent.getBooleanExtra("clearSu", false) -> settings.clearCustomSuPath()
        }
        AppLog.i(
            "Probe",
            "probe=$probe su=${settings.customSuPath ?: "自动"} useCustom=${settings.useCustomSuPath}"
        )

        val dumpMs = intent.getLongExtra("dumpMs", 6000L)

        when (probe) {
            "copylog" -> runCopyLogProbe()
            "logui" -> setContent { MaterialTheme { AppLogDialog(onDismiss = { finish() }) } }
            // 「只有一条坏 su + 普通 sh」的候选链：模拟朋友那台
            // 「有 root 管理器但 su 不可用 / 未授权」的设备（本机有真 root，直接测不到这种形态）
            "chain" -> runChainProbe(dumpMs)
            else -> runTerminalProbe(dumpMs)
        }
    }

    /**
     * 只跑 [com.tencent.weishi.core.terminal.ui.PtyTerminalView] + 指定候选链，
     * 验证「su 失败 → 回落 /system/bin/sh（提示符 $）→ 会话不死」。
     *
     * 走的是生产同一条代码：PtySession.start + shouldFallback + appendNotice。
     */
    private fun runChainProbe(dumpMs: Long) {
        val bogusSu = intent.getStringExtra("su") ?: "/nonexistent/su"
        // 允许把兜底 sh 也换成不存在的路径 → 验证「所有候选都失败」时的错误提示
        val shPath = intent.getStringExtra("shPath") ?: "/system/bin/sh"
        val candidates = listOf(
            com.tencent.weishi.core.terminal.pty.PtySession.ShellSpec(
                bogusSu, arrayOf("-c", "exec /system/bin/sh -i"), asRoot = true
            ),
            com.tencent.weishi.core.terminal.pty.PtySession.ShellSpec(
                shPath, arrayOf("-i"), asRoot = false
            ),
        )
        val handle = PtyTerminalHandle()
        AppLog.i("Probe", "chain 候选: " + candidates.joinToString(" | ") { it.command })

        setContent {
            MaterialTheme {
                com.tencent.weishi.core.terminal.ui.PtyTerminalView(
                    modifier = androidx.compose.ui.Modifier.fillMaxSize(),
                    shellCandidates = candidates,
                    handle = handle,
                    onSessionFailure = { reasons, status ->
                        AppLog.e("Probe", "CHAIN_FAILURE status=$status reasons=$reasons")
                    },
                )
            }
        }

        lifecycleScope.launch {
            delay(dumpMs)
            val transcript = runCatching { handle.transcript() }.getOrDefault("")
            val attempts = handle.session?.attempts()?.map { it.describe() }.orEmpty()
            val head = buildString {
                append("probe=chain bogusSu=$bogusSu\n")
                attempts.forEach { append("  ").append(it).append('\n') }
                append("---- transcript ----\n")
            }
            AppLog.i("Probe", "PROBE_DUMP_BEGIN\n$head$transcript\nPROBE_DUMP_END")
            dump(head + transcript)
        }
    }

    /** 日志页「复制全部」同一段逻辑 + 读回剪贴板（证明真的进了剪贴板）。 */
    private fun runCopyLogProbe() {
        lifecycleScope.launch {
            val lines = withContext(Dispatchers.IO) { LogViewerActions.copyAll(this@TerminalProbeActivity) }
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val readBack = cm.primaryClip?.takeIf { it.itemCount > 0 }
                ?.getItemAt(0)?.coerceToText(this@TerminalProbeActivity)?.toString().orEmpty()
            AppLog.i("Probe", "COPY_RESULT lines=$lines clipboardChars=${readBack.length}")
            dump("COPY_RESULT lines=$lines clipboardChars=${readBack.length}\n---\n" + readBack.take(1500))
            delay(400)
            finish()
        }
    }

    /** 真 PTY + 真 TerminalScreen（含脚本执行链），dump 完之后留在前台便于截图。 */
    private fun runTerminalProbe(dumpMs: Long) {
        val prefs = TerminalPrefs(this)
        val handle = PtyTerminalHandle()
        val script = intent.getStringExtra("script").orEmpty()
        val cwd = intent.getStringExtra("cwd") ?: "/sdcard"
        val asRoot = intent.getBooleanExtra("root", false)
        val stay = intent.getBooleanExtra("stay", false)

        setContent {
            MaterialTheme {
                TerminalScreen(
                    prefs = prefs,
                    initialCwd = cwd,
                    pendingScriptPath = script,
                    runScriptAsRoot = asRoot,
                    scriptExtensionEnv = false,
                    handle = handle,
                    onBack = {},
                )
            }
        }

        lifecycleScope.launch {
            delay(dumpMs)
            val transcript = runCatching { handle.transcript() }.getOrDefault("")
            val attempts = handle.session?.attempts()?.map { it.describe() }.orEmpty()
            val header = buildString {
                append("probe=terminal script=${script.ifBlank { "-" }} cwd=$cwd root=$asRoot\n")
                append("attempts=${attempts.size}\n")
                attempts.forEach { append("  ").append(it).append('\n') }
                append("---- transcript ----\n")
            }
            AppLog.i("Probe", "PROBE_DUMP_BEGIN\n$header$transcript\nPROBE_DUMP_END")
            dump(header + transcript)
            if (!stay) finish()
        }
    }

    /** 结果同时落三处：logcat（分段）、App 日志文件、filesDir/probe-last.txt。 */
    private fun dump(text: String) {
        Log.i("Probe", "PROBE_DUMP_BEGIN")
        text.chunked(3000).forEach { Log.i("Probe", it) }
        Log.i("Probe", "PROBE_DUMP_END")
        runCatching {
            File(filesDir, "probe-last.txt").writeText(text, Charsets.UTF_8)
        }
        runCatching { AppLogger.flushBlocking(500L) }
    }
}
