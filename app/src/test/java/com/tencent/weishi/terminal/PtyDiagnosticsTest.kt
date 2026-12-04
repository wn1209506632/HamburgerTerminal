package com.tencent.weishi.terminal

import com.tencent.weishi.core.terminal.pty.PtyFailureClassifier
import com.tencent.weishi.core.terminal.pty.PtyFailureKind
import com.tencent.weishi.core.terminal.pty.PtyLogFormat
import com.tencent.weishi.core.terminal.pty.PtyOutputTap
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P0 回归网：PTY 输出的日志化与失败分类。
 *
 * 这组用例钉死两件被现场日志骗过的事：
 *
 * 1. `[Process completed (code 255) - press Enter]` 是 **Termux 自己**在
 *    `TerminalSession$MainThreadHandler`（MSG_PROCESS_EXITED）里塞进屏幕的，不是子进程输出。
 *    它一定会触发一次 `onTextChanged`，所以「有输出=true」在 4.0.5 的日志里等于没信息。
 * 2. `pid=-1` 是 `cleanupResources()` 在回调 `onSessionFinished` **之前**把 `mShellPid`
 *    改掉的结果（javap 已验证），同样不代表 fork 失败。真正的创建失败是 pid<=0。
 *
 * 分类规则一旦错了，用户看到的横幅（`Attempt.describe()`）就会把
 * 「/dev/pts 打不开」说成「su 拒绝授权」，下一个人又要从头查一遍。
 */
class PtyDiagnosticsTest {

    private val banner = "\r\n[Process completed (code 255) - press Enter]"

    // ---------------------------------------------------------------- 挽联

    @Test
    fun exitBannerAloneIsNotRealOutput() {
        assertFalse(
            "只有 Termux 挽联时必须判成「无输出」",
            PtyLogFormat.hasRealOutput(banner),
        )
    }

    @Test
    fun trailingExitBannerIsStripped() {
        val raw = "su: permission denied$banner"
        assertEquals("su: permission denied", PtyLogFormat.stripExitBanner(raw))
        assertTrue(PtyLogFormat.hasRealOutput(raw))
    }

    @Test
    fun bannerWithoutCodeIsStrippedToo() {
        // 被信号杀掉时 Termux 打的是 "[Process completed (signal 9) - press Enter]"，无码时没有括号
        val signal = "\r\n[Process completed (signal 9) - press Enter]"
        val noCode = "\r\n[Process completed - press Enter]"
        assertEquals("", PtyLogFormat.stripExitBanner(signal))
        assertEquals("", PtyLogFormat.stripExitBanner(noCode))
    }

    @Test
    fun blankScreenIsNotRealOutput() {
        assertFalse(PtyLogFormat.hasRealOutput(null))
        assertFalse(PtyLogFormat.hasRealOutput("   \r\n  \n"))
    }

    // ---------------------------------------------------------------- 采样器

    @Test
    fun tapIgnoresBannerOnlyUpdate() {
        val tap = PtyOutputTap()
        tap.onText(banner)
        assertTrue("只有挽联时不能算采到 head", tap.needsHead)
        assertNull(tap.head)
        assertFalse(tap.hasRealOutput)
    }

    @Test
    fun tapCapturesHeadOnceAndTailOnFinish() {
        val tap = PtyOutputTap(limit = 16)
        tap.onText("first chunk\r\n")
        assertNotNull(tap.head)
        assertEquals("first chunk\r\n", String(tap.head!!, Charsets.UTF_8))
        assertFalse("采到之后不再重复读 transcript", tap.needsHead)

        tap.onFinish("first chunk\r\nsecond chunk$banner")
        assertTrue(tap.hasRealOutput)
        assertTrue("尾部采样必须落在最后一段内容上", tap.tail!!.toString(Charsets.UTF_8).endsWith("second chunk"))
    }

    @Test
    fun tapPicksUpSessionThatOnlyProducedOutputBeforeExit() {
        // createSubprocess 失败 / 极快退出：onTextChanged 可能一次都没来，只能靠退出时补采
        val tap = PtyOutputTap()
        tap.onFinish("exec(\"/nonexistent/su\") failed: No such file or directory$banner")
        assertNotNull(tap.head)
        assertTrue(tap.hasRealOutput)
        assertTrue(tap.headText.startsWith("exec("))
    }

    // ---------------------------------------------------------------- 格式

    @Test
    fun headBytesRespectsLimitInCharacters() {
        // 512 个字符，UTF-8 下可能超过 512 字节 —— 上限按字符算，内容是完整的
        val head = PtyLogFormat.headBytes("a".repeat(1000), limit = 512)
        assertEquals(512, head.size)
    }

    @Test
    fun printableEscapesControlAndHighBytes() {
        // \x1b[31m 这类 ANSI 一定要看得见，否则日志里是空白
        val bytes = byteArrayOf(0x1B, '['.code.toByte(), '3'.code.toByte(), '1'.code.toByte(),
            'm'.code.toByte(), 'A'.code.toByte(), 0x00, 0x7F)
        assertEquals("\\x1b[31mA\\x00\\x7f", PtyLogFormat.printable(bytes))
    }

    @Test
    fun printableKeepsCrVisible() {
        // PTY 里换行是 \r\n 还是 \n，能区分「真 tty」和「管道」：必须显式打出来
        assertEquals("ab\\r\\n", PtyLogFormat.printable("ab\r\n".toByteArray()))
    }

    @Test
    fun hexDumpHasOffsetAndAsciiColumn() {
        val dump = PtyLogFormat.hexDump("OK!".toByteArray())
        assertTrue(dump.startsWith("0000: "))
        assertTrue(dump.contains("4f 4b 21"))
        assertTrue(dump.endsWith("OK!"))
    }

    @Test
    fun hexDumpEmptyIsExplicit() {
        assertEquals("(空)", PtyLogFormat.hexDump(ByteArray(0)))
    }

    @Test
    fun describeCarriesBothFormats() {
        val text = PtyLogFormat.describe("前 512 字节", "su: den".toByteArray())
        assertTrue(text.contains("字节=7"))
        assertTrue(text.contains("可打印: su: den"))
        assertTrue(text.contains("hex:"))
    }

    // ---------------------------------------------------------------- 分类

    @Test
    fun pidZeroMeansCreateFailed() {
        // createSubprocess 返回 -1 时 mShellPid 停在 0，Termux 的 isRunning 仍为 true
        assertEquals(
            PtyFailureKind.CREATE_FAILED,
            PtyFailureClassifier.classify(
                spawnPid = 0, exitStatus = 255, elapsedMs = 70, realOutput = false,
                headText = "", fastExitMs = 1500,
            ),
        )
    }

    @Test
    fun exit255WithoutOutputIsChildPreExec() {
        // 现场签名：su 与 sh 都在 67/70ms exit=255、零真实输出
        assertEquals(
            PtyFailureKind.CHILD_PRE_EXEC,
            PtyFailureClassifier.classify(
                spawnPid = 12345, exitStatus = 255, elapsedMs = 67, realOutput = false,
                headText = "", fastExitMs = 1500,
            ),
        )
    }

    @Test
    fun exit255WithOutputIsShellExitNotPreExec() {
        // su 自己拒绝授权也常是 255，但它会先打印 → 不能判成 /dev/pts 故障
        assertEquals(
            PtyFailureKind.SHELL_EXIT,
            PtyFailureClassifier.classify(
                spawnPid = 12345, exitStatus = 255, elapsedMs = 67, realOutput = true,
                headText = "su: permission denied", fastExitMs = 1500,
            ),
        )
    }

    @Test
    fun execvpFailureIsDetectedByChildMessage() {
        assertEquals(
            PtyFailureKind.EXEC_FAILED,
            PtyFailureClassifier.classify(
                spawnPid = 12345, exitStatus = 1, elapsedMs = 40, realOutput = true,
                headText = "exec(\"/nonexistent/su\") failed: No such file or directory",
                fastExitMs = 1500,
            ),
        )
    }

    @Test
    fun slowFailureIsShellExit() {
        // 跑了一阵才失败：不是启动链路的问题
        assertEquals(
            PtyFailureKind.SHELL_EXIT,
            PtyFailureClassifier.classify(
                spawnPid = 12345, exitStatus = 2, elapsedMs = 60_000, realOutput = true,
                headText = "exec( something", fastExitMs = 1500,
            ),
        )
    }

    @Test
    fun cleanExitIsOk() {
        assertEquals(
            PtyFailureKind.OK,
            PtyFailureClassifier.classify(
                spawnPid = 12345, exitStatus = 0, elapsedMs = 60_000, realOutput = true,
                headText = "", fastExitMs = 1500,
            ),
        )
    }

    @Test
    fun signalExitIsKilledNotFailure() {
        // 主动 stop()/离开页面 → Termux 回调 exit=-9；这是正常收尾，不能当故障报给用户
        assertEquals(
            PtyFailureKind.KILLED,
            PtyFailureClassifier.classify(
                spawnPid = 12345, exitStatus = -9, elapsedMs = 58, realOutput = true,
                headText = "", fastExitMs = 1500,
            ),
        )
        assertTrue(PtyFailureClassifier.explain(PtyFailureKind.KILLED).contains("stop()"))
    }

    @Test
    fun explanationsMentionTermuxSourceLocation() {
        // 分类的用途就是「让下一个人不用再反编译一次」，说明文本必须指向 C 代码里的那一行
        assertTrue(
            PtyFailureClassifier.explain(PtyFailureKind.CHILD_PRE_EXEC).contains("exit(-1)")
        )
        assertTrue(
            PtyFailureClassifier.explain(PtyFailureKind.CREATE_FAILED).contains("/dev/ptmx")
        )
        assertTrue(
            PtyFailureClassifier.explain(PtyFailureKind.EXEC_FAILED).contains("execvp")
        )
        assertTrue(PtyFailureClassifier.shortLabel(PtyFailureKind.CHILD_PRE_EXEC).isNotEmpty())
    }

    // ---------------------------------------------------------------- 编解码自检

    @Test
    fun headAndTailRoundTripUtf8() {
        val text = "中文提示 🔧 ok"
        val bytes = PtyLogFormat.headBytes(text, limit = 64)
        assertArrayEquals(text.toByteArray(Charsets.UTF_8), bytes)
        assertEquals(text, String(PtyLogFormat.tailBytes(text, limit = 64), Charsets.UTF_8))
    }
}
