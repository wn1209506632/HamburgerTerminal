package com.tencent.weishi.file

import org.junit.Assert.assertEquals

import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 「缓存 → SELinux 受限目录」搬运命令的守门测试。
 *
 * 这段 shell 是真机上唯一把文件写进 `/data/adb` 的通道：命令拼错只会得到一句
 * `exitCode=1`，没有栈、没有行号。所以顺序、兜底、收尾这些不变量都在这里钉死。
 */
class RootBridgeCommandTest {

    private fun build(
        parent: String = "'/data/adb/achao'",
        stage: String = "'/data/data/com.tencent.weishi/cache/archive-stage/123_a.zip'",
        tmp: String = "'/data/adb/achao/.a.zip.bridge_1'",
        target: String = "'/data/adb/achao/a.zip'"
    ): String = RootBridgeCommand.build(parent, stage, tmp, target)

    @Test
    fun `mkdir parent before move`() {
        val cmd = build()
        assertTrue(cmd.contains("mkdir -p '/data/adb/achao'"))
        assertTrue(cmd.indexOf("mkdir -p") < cmd.indexOf("mv -f '/data/data"))
    }

    @Test
    fun `move falls back to copy on cross-device`() {
        val cmd = build()
        // 同分区 mv 最快，失败必须用 cp 兜住（跨分区 / SELinux 不许跨类型 rename）
        assertTrue(cmd.contains("( mv -f '/data/data"))
        assertTrue(cmd.contains("|| cp -f '/data/data"))
    }

    @Test
    fun `target name only appears through atomic rename`() {
        val cmd = build()
        // stage → tmp 先落地，再由 mv 换成目标名：目标名上不会出现半成品
        assertTrue(cmd.indexOf("'/data/adb/achao/.a.zip.bridge_1'") < cmd.indexOf("mv -f '/data/adb/achao/.a.zip.bridge_1' '/data/adb/achao/a.zip'"))
        assertTrue(cmd.contains("mv -f '/data/adb/achao/.a.zip.bridge_1' '/data/adb/achao/a.zip'"))
    }

    @Test
    fun `permissions and selinux context are normalized`() {
        val cmd = build()
        assertTrue(cmd.contains("chmod 644 '/data/adb/achao/a.zip'"))
        assertTrue(cmd.contains("restorecon '/data/adb/achao/a.zip'"))
        assertTrue(cmd.contains("chown 0:0 '/data/adb/achao/a.zip'"))
        // restorecon 的 stderr 噪音不能污染判定用的 stdout
        assertTrue(cmd.contains("restorecon '/data/adb/achao/a.zip' >/dev/null 2>&1"))
    }

    @Test
    fun `echoes success marker last`() {
        val cmd = build()
        assertTrue(cmd.trimEnd().endsWith("echo ${RootBridgeCommand.OK_MARKER}"))
        assertEquals("HT_BRIDGE_OK", RootBridgeCommand.OK_MARKER)
    }

    @Test
    fun `failure branches exit non zero`() {
        val cmd = build()
        assertTrue(cmd.contains("HT_BRIDGE_MKDIR_FAILED; exit 1;"))
        assertTrue(cmd.contains("HT_BRIDGE_COPY_FAILED; exit 1;"))
        assertTrue(cmd.contains("HT_BRIDGE_MOVE_FAILED; exit 1;"))
    }

    @Test
    fun `blocked exception carries path and detail`() {
        val e = ArchiveWriteBlockedException(
            "/data/adb/achao/x.zip",
            "root 搬运失败（exit=1）"
        )
        assertEquals("/data/adb/achao/x.zip", e.targetPath)
        assertTrue(e.message!!.contains("/data/adb/achao/x.zip"))
        assertTrue(e.message!!.contains("exit=1"))
    }

    /** 带空格的路径（真实用户目录常见）必须靠调用方的单引号原样传进来。 */
    @Test
    fun `quoted path with spaces stays one token`() {
        val cmd = RootBridgeCommand.build(
            "'/data/adb/achao/a b'",
            "'/data/data/com.tencent.weishi/cache/archive-stage/1_x.zip'",
            "'/data/adb/achao/a b/.x.zip.bridge_1'",
            "'/data/adb/achao/a b/x.zip'"
        )
        assertTrue(cmd.contains("mkdir -p '/data/adb/achao/a b'"))
        assertTrue(cmd.contains("chmod 644 '/data/adb/achao/a b/x.zip'"))
    }
}
