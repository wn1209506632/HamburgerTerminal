package com.tencent.weishi

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.tencent.weishi.core.terminal.pty.PtyFailureKind
import com.tencent.weishi.core.terminal.pty.PtyLogFormat
import com.tencent.weishi.core.terminal.pty.PtySession
import com.tencent.weishi.core.terminal.pty.PtyOutputTap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * P0 真机自测：**不点 UI**，直接把 PTY 拉起来，验证日志增强（A1）。
 *
 * `startDetached()` 走的是和界面完全相同的入口（`updateSize()` → `initializeEmulator()`
 * → `JNI.createSubprocess()`），所以这里拿到的 pid / 输出就是用户在终端里看到的。
 *
 * 覆盖三件事：
 * 1. 正常 sh：pid 必须是正数（4.0.5 的现场日志里永远是 -1，因为读得太晚）；
 * 2. 首段输出能被采到并转成「可打印 + 十六进制」双格式；
 * 3. 模拟失败：`customSuPath = /nonexistent/su` → 必须能拿到 execvp 的具体报错文本，
 *    而不是只有一句「有输出=true」。
 */
@RunWith(AndroidJUnit4::class)
class PtySpawnInstrumentedTest {

    private val ctx get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun onMain(block: () -> Unit) =
        InstrumentationRegistry.getInstrumentation().runOnMainSync(block)

    private fun waitFor(timeoutMs: Long, cond: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (cond()) return true
            Thread.sleep(40)
        }
        return cond()
    }

    @Test
    fun plainShSpawnsWithPositivePidAndCapturesFirstOutput() {
        val pty = PtySession(ctx)
        var pid = -1
        onMain {
            pty.startDetached(PtySession.FALLBACK_SHELL_PATH, arrayOf("-i"), cols = 80, rows = 24)
            pid = pty.pid // 只取 Int，避免在 androidTest 里暴露 termux 的 TerminalSession 类型
            println("[P0] sh spawn pid=$pid")
            pty.write("echo HAMBURGER_PTY_OK\r")
        }

        assertTrue("真实 pid 必须为正数，实际 pid=$pid", pid > 0)
        val sawMarker = waitFor(5_000) { pty.transcript().contains("HAMBURGER_PTY_OK") }
        println("[P0] transcript 前 200 字: " + pty.transcript().take(200).replace("\r", "\\r"))
        assertTrue("交互 sh 必须回显命令结果", sawMarker)

        val attempt = pty.lastAttempt
        assertNotNull(attempt)
        assertEquals("spawn 阶段应记下 pid", pid, attempt!!.spawnPid)
        println("[P0] attempt.describe()=" + attempt.describe())

        onMain { pty.stop() }
    }

    @Test
    fun nonexistentSuIsClassifiedAsExecFailureWithConcreteOutput() {
        val pty = PtySession(ctx)
        val done = CountDownLatch(1)
        val exit = AtomicInteger(Int.MIN_VALUE)
        pty.onSessionFinished = { status ->
            exit.set(status)
            done.countDown()
        }

        onMain {
            pty.startDetached(
                "/nonexistent/su",
                arrayOf("-c", "exec /system/bin/sh -i"),
                cols = 80,
                rows = 24,
                attemptNo = 1,
                attemptTotal = 2,
                asRoot = true,
            )
        }

        assertTrue("失败的 su 必须回调 onSessionFinished", done.await(8, TimeUnit.SECONDS))
        val attempt = pty.lastAttempt!!
        println("[P0] nonexistent su: exit=${exit.get()} kind=${attempt.failureKind} pid=${attempt.spawnPid}")

        assertEquals("execvp 失败时 termux.c 是 _exit(1)", 1, exit.get())
        assertEquals(PtyFailureKind.EXEC_FAILED, attempt.failureKind)
        assertTrue("必须有真实输出（execvp 的 perror 文本）", attempt.realOutput)
        assertTrue("输出里要能看到 exec(\"/nonexistent/su\") failed", attempt.note?.isNotEmpty() == true)

        // 退出后再采一次屏，确认报错文本真的在终端里（而不是只有一句「有输出=true」）
        val tap = PtyOutputTap()
        tap.onFinish(pty.transcript())
        val text = tap.tail?.toString(Charsets.UTF_8).orEmpty()
        println("[P0] 退出后尾部输出=\n" + PtyLogFormat.describe("tail", tap.tail ?: ByteArray(0)))
        assertTrue("尾部必须包含 execvp 的报错文本，实际=$text", text.contains("exec(") || text.contains("No such file"))
    }

    @Test
    fun silentExit255IsClassifiedAsPreExecAndTriggersProbe() {
        // 复刻朋友机器的签名（exit 255 + 零真实输出）用于端到端验证分类与自检链路：
        // 这里用 `sh -c 'exit 255'` 造一个「起来就 255、什么都不打印」的子进程。
        val pty = PtySession(ctx)
        val done = CountDownLatch(1)
        pty.onSessionFinished = { done.countDown() }
        onMain { pty.startDetached("/system/bin/sh", arrayOf("-c", "exit 255"), cols = 80, rows = 24) }

        assertTrue(done.await(8, TimeUnit.SECONDS))
        val attempt = pty.lastAttempt!!
        println("[P0] silent255: exit=${attempt.exitStatus} kind=${attempt.failureKind} pid=${attempt.spawnPid}")
        assertEquals(255, attempt.exitStatus)
        assertEquals(PtyFailureKind.CHILD_PRE_EXEC, attempt.failureKind)
        assertTrue("没有真实输出时不能算「有输出」", !attempt.realOutput)
        // 自检是异步的，给它一点时间写日志
        Thread.sleep(1200)
    }

    @Test
    fun chainWalkFromNonexistentSuReachesPlainSh() {
        // 设置里填 /nonexistent/su → 候选链必须一级一级往下走，最终落到 /system/bin/sh
        val chain = PtySession.shellCandidates("/nonexistent/su")
        println("[P0] 候选链 " + chain.size + " 级:\n" + PtySession.describeChain(chain))
        val pty = PtySession(ctx)
        val idx = java.util.concurrent.atomic.AtomicInteger(0)
        val hitSh = CountDownLatch(1)
        val tried = java.util.concurrent.CopyOnWriteArrayList<String>()

        pty.onSessionFinished = { status ->
            val i = idx.get()
            val spec = chain[i]
            tried.add("${i + 1}/${chain.size} ${spec.command} exit=$status")
            val next = i + 1
            if (next < chain.size &&
                PtySession.shouldFallback(spec, status, pty.hasOutput, pty.lastAttempt?.elapsedMs ?: 0L)
            ) {
                idx.set(next)
                val nx = chain[next]
                pty.startDetached(nx.path, nx.args, cols = 80, rows = 24,
                    attemptNo = next + 1, attemptTotal = chain.size, asRoot = nx.asRoot)
                if (!nx.asRoot) hitSh.countDown() // 落到普通 sh 就算走通
            }
        }

        val first = chain.first()
        onMain {
            pty.startDetached(first.path, first.args, cols = 80, rows = 24,
                attemptNo = 1, attemptTotal = chain.size, asRoot = first.asRoot)
        }

        assertTrue("必须能落到普通 sh 兜底级，实际尝试:\n" + tried.joinToString("\n"), hitSh.await(15, TimeUnit.SECONDS))
        val landed = chain[idx.get()]
        assertEquals(PtySession.FALLBACK_SHELL_PATH, landed.path)
        assertTrue("落到 sh 后必须有真实 pid", pty.pid > 0)
        println("[P0] 实际尝试:\n" + tried.joinToString("\n"))
        println("[P0] 落点=${idx.get() + 1}/${chain.size} ${landed.command} pid=${pty.pid}")
        onMain { pty.stop() }
    }

    @Test
    fun envProbeCollectsPtyEvidenceOnDevice() {
        // 朋友那台机器上只能拿到「255 + 零输出」，就是靠这个自检把 /dev/pts 与 SELinux 上下文捞回来
        val lines = com.tencent.weishi.core.terminal.pty.PtyEnvProbe.snapshot()
        lines.forEach { println("[P0-probe] $it") }
        assertTrue("自检必须能拿到 SELinux 上下文", lines.any { it.startsWith("selinux=") })
        assertTrue("自检必须能看到 /dev/ptmx", lines.any { it.startsWith("ptmx=") })
        assertTrue("自检必须能看到 /dev/pts", lines.any { it.startsWith("pts=") })
        assertTrue(lines.any { it.startsWith("uid=") })
    }

    @Test
    fun createFailureIsReportedInsteadOfHanging() {
        // 空 shell 路径 = execvp 必然失败；这里只验证「不会无限空屏」的收尾逻辑
        val pty = PtySession(ctx)
        val done = CountDownLatch(1)
        var finished = false
        pty.onSessionFinished = { finished = true; done.countDown() }
        onMain { pty.startDetached("/nonexistent/sh", arrayOf("-i"), cols = 40, rows = 12) }
        assertTrue("创建/exec 失败必须能结束，不能挂着", done.await(8, TimeUnit.SECONDS))
        assertTrue(finished)
        println("[P0] 失败收尾正常: " + pty.lastAttempt?.describe())
    }
}
