package com.tencent.weishi.terminal

import com.tencent.weishi.core.terminal.pty.PtySession
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * P0 回归网：PTY 的 argv 必须自带 `argv[0]`。
 *
 * Termux `TerminalSession` 把构造参数里的 `args` 原样交给 `JNI.createSubprocess`
 * （javap：`aload mArgs` → `invokestatic JNI.createSubprocess`），JNI 里是
 * `execvp(cmd, argv)` —— **没有任何地方补 argv[0]**。
 *
 * 真机 KernelSU 的 `/system/bin/su` 是与 `/data/adb/ksud` 同 inode 的 multicall 二进制，
 * 只按 argv[0] 分派：argv[0] == `-c` 时掉进 clap 顶层 CLI，吐
 * `error: unrecognized subcommand 'exec /system/bin/sh -i'` 后 exit 2，终端 100% 进不去。
 * 模拟器是 toybox su（不看 argv[0]），所以只有真机能暴露 —— 这条测试就是防它再溜过去。
 */
class PtyArgvTest {

    @Test
    fun defaultSuArgvStartsWithSuPath() {
        // start() 对 defaultShellArgs() 做的就是这一步；这里断言拼出来的就是真机上要的 argv
        val argv = PtySession.argvWithProgramName(
            PtySession.DEFAULT_SHELL_PATH,
            PtySession.defaultShellArgs(),
        )
        assertEquals(
            "argv[0] 必须是 su 自己（KernelSU ksud 按 argv[0] 分派）",
            "/system/bin/su",
            argv[0],
        )
        assertArrayEquals(
            arrayOf("/system/bin/su", "-c", "exec /system/bin/sh -i"),
            argv,
        )
    }

    @Test
    fun argvIsPrefixedWithShellPath() {
        assertArrayEquals(
            arrayOf("/system/bin/su", "-c", "exec /system/bin/sh -i"),
            PtySession.argvWithProgramName(
                "/system/bin/su",
                arrayOf("-c", "exec /system/bin/sh -i"),
            ),
        )
    }

    @Test
    fun alreadyPrefixedArgvIsNotDoubled() {
        val once = PtySession.argvWithProgramName("/system/bin/sh", arrayOf("-i"))
        val twice = PtySession.argvWithProgramName("/system/bin/sh", once)
        assertArrayEquals(arrayOf("/system/bin/sh", "-i"), twice)
    }

    @Test
    fun emptyArgsStillCarryProgramName() {
        assertArrayEquals(
            arrayOf("/system/bin/sh"),
            PtySession.argvWithProgramName("/system/bin/sh", emptyArray<String>()),
        )
    }
}
