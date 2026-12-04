package com.tencent.weishi.terminal

import com.tencent.weishi.core.common.AppLogger
import com.tencent.weishi.core.terminal.pty.PtySession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P0 回归网：PTY 启动候选链的兜底判定。
 *
 * 现场：朋友的机器上「从文件管理器点任意 .sh」→ 直接「会话已结束」。原有判定是
 * `status != 0 && !hasOutput`，于是「su 存在但没授权」（先打印 Permission denied 再 exit 1）
 * 因为**有输出**而永远不回落 —— 明明 /system/bin/sh 一定起得来，用户却只能看到一句
 * 「会话已结束」。这组用例把新的判定规则钉死。
 */
class PtyFallbackTest {

    private val suSpec = PtySession.ShellSpec("/system/bin/su", arrayOf("-c", "x"), asRoot = true)
    private val shSpec = PtySession.ShellSpec("/system/bin/sh", arrayOf("-i"), asRoot = false)

    @Test
    fun suFailureWithOutputStillFallsBack() {
        // 关键用例：su 打印了 Permission denied（hasOutput=true）也必须回落
        assertTrue(
            PtySession.shouldFallback(suSpec, exitStatus = 1, hasOutput = true, elapsedMs = 120L)
        )
    }

    @Test
    fun suFailureWithOutputAfterLongTimeStillFallsBack() {
        // su 弹授权框、用户点了拒绝：耗时可能好几秒，但 root 走不通就该退回普通用户
        assertTrue(
            PtySession.shouldFallback(suSpec, exitStatus = 1, hasOutput = true, elapsedMs = 12_000L)
        )
    }

    @Test
    fun cleanExitNeverFallsBack() {
        // 用户自己 exit / 脚本正常结束：不能莫名其妙重开一个 shell
        assertFalse(PtySession.shouldFallback(suSpec, exitStatus = 0, hasOutput = true, elapsedMs = 500L))
        assertFalse(PtySession.shouldFallback(shSpec, exitStatus = 0, hasOutput = true, elapsedMs = 500L))
    }

    @Test
    fun nonRootShellWithoutOutputFallsBack() {
        assertTrue(PtySession.shouldFallback(shSpec, exitStatus = 1, hasOutput = false, elapsedMs = 5L))
    }

    @Test
    fun nonRootShellFastExitFallsBack() {
        // sh -i 立刻带错退出（方言不兼容）：还可以再试后面的候选
        assertTrue(
            PtySession.shouldFallback(shSpec, exitStatus = 2, hasOutput = true, elapsedMs = 800L)
        )
    }

    @Test
    fun nonRootShellLateFailureDoesNotLoop() {
        // 跑了一阵才失败：不是启动问题，别重开（否则会无限换 shell）
        assertFalse(
            PtySession.shouldFallback(shSpec, exitStatus = 3, hasOutput = true, elapsedMs = 60_000L)
        )
    }

    @Test
    fun chainEndsWithPlainShWithoutArgs() {
        // 现场：`sh -i` 也 exit 255。最后一级必须是不带任何参数的 sh（真 tty 上它自己进交互）
        val chain = PtySession.shellCandidates()
        val last = chain.last()
        assertEquals(PtySession.FALLBACK_SHELL_PATH, last.path)
        assertFalse(last.asRoot)
        assertEquals("最后一级不能带参数", 0, last.args.size)
    }

    @Test
    fun chainHasSuVariantsWithAndWithoutI() {
        // su 也要有「不带 -i」的备选：有些 su 把 -i 当自己的参数吞掉
        val chain = PtySession.shellCandidates("/system/bin/su")
        assertTrue(
            "候选链里要有 su -c 'exec /system/bin/sh'（不带 -i）",
            chain.any { it.asRoot && it.command == "/system/bin/su -c exec /system/bin/sh" },
        )
        assertTrue(
            "候选链里要有 sh -i 兜底",
            chain.any { !it.asRoot && it.args.contentEquals(arrayOf("-i")) },
        )
        assertEquals("至少 4 级（su -i / su / sh -i / sh）", 4, chain.size)
    }

    @Test
    fun exit255FastAlwaysFallsBackEvenWithOutput() {
        // ④ sh -i 失败（255、70ms、有输出）必须继续试 ⑤，不能判死
        assertTrue(
            PtySession.shouldFallback(shSpec, exitStatus = 255, hasOutput = true, elapsedMs = 70L),
        )
    }

    @Test
    fun describeChainListsEveryLevel() {
        val text = PtySession.describeChain(PtySession.shellCandidates("/x/su"))
        assertTrue(text.contains("1/"))
        assertTrue("每一级都要带完整命令", text.contains("/x/su -c exec /system/bin/sh -i"))
        assertEquals("行数 = 级数", PtySession.shellCandidates("/x/su").size, text.lines().size)
    }

    @Test
    fun nullSpecDoesNotFallBack() {
        assertFalse(PtySession.shouldFallback(null, exitStatus = 1, hasOutput = false, elapsedMs = 1L))
    }

    @Test
    fun candidatesAlwaysEndWithPlainSh() {
        // 兜底必须是「绝对能起来」的普通 sh，而且永远在链尾
        val list = PtySession.shellCandidates()
        assertEquals(PtySession.FALLBACK_SHELL_PATH, list.last().path)
        assertFalse("最后一级不能是 root 候选", list.last().asRoot)
        assertTrue("候选链不能为空", list.isNotEmpty())
    }

    @Test
    fun customSuPathIsTriedFirstAndDeduped() {
        val list = PtySession.shellCandidates("/nonexistent/su")
        assertEquals("/nonexistent/su", list.first().path)
        assertTrue(list.first().asRoot)
        // 同一个路径+参数不会重复入链
        assertEquals(list.map { it.command }.distinct().size, list.size)
    }

    @Test
    fun blankCustomSuPathIsIgnored() {
        val list = PtySession.shellCandidates("   ")
        assertFalse(list.any { it.path.isBlank() })
    }

    @Test
    fun logLineFormatHasMillisAndLevel() {
        // 日志页要按行对齐，格式必须是 `yyyy-MM-dd HH:mm:ss.SSS L/TAG   msg`
        val line = AppLogger.format(AppLogger.Level.E, "PtySession", "hello world", null)
        assertTrue(
            "缺少毫秒时间戳: $line",
            Regex("""^\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3} E/PtySession\s{3}hello world$""")
                .matches(line)
        )
    }

    @Test
    fun multiLineMessageContinuationIsIndented() {
        val line = AppLogger.format(AppLogger.Level.W, "T", "第一行\n第二行", null)
        val parts = line.split('\n')
        assertEquals(2, parts.size)
        assertTrue("续行必须有缩进: ${parts[1]}", parts[1].startsWith("    "))
    }
}
