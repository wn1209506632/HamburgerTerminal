package com.tencent.weishi.file

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 受限目录归档「读取副本」缓存的纯逻辑守门测试。
 *
 * 真机上的失败模式是「副本没命中 → 每次打开都重拷」或「淘汰把刚拷的那份删了」，
 * 两者都不报错、只变慢/变空。这里把键与淘汰规则钉死。
 * 临时目录取 `java.io.tmpdir`（测试源码禁止写盘符字面量，见 tools/verify.sh 守卫）。
 */
class ArchiveReadCacheTest {

    private fun sandbox(): File {
        val dir = File(System.getProperty("java.io.tmpdir"), "read-cache-${System.nanoTime()}")
        assertTrue("临时目录创建失败: $dir", dir.mkdirs())
        return dir
    }

    private fun fixture(dir: File, name: String, size: Int, mtime: Long): File {
        val file = File(dir, name)
        file.writeBytes(ByteArray(size))
        file.setLastModified(mtime)
        return file
    }

    @Test
    fun `key is stable per path and never collides across paths`() {
        val a = ArchiveReadCache.keyOf("/data/adb/achao/测试包.zip")
        val b = ArchiveReadCache.keyOf("/data/adb/achao/测试包.zip")
        val c = ArchiveReadCache.keyOf("/data/adb/achao/另一个.zip")
        assertEquals("同一路径必须得到同一个键（命中靠它）", a, b)
        assertNotEquals("不同路径不能共用副本", a, c)
        assertEquals(16, a.length)
        assertTrue("键只允许小写十六进制", a.all { it in "0123456789abcdef" })
    }

    @Test
    fun `key survives chinese and spaces`() {
        val k = ArchiveReadCache.keyOf("/sdcard/下载/我的 压缩 包.zip")
        assertEquals(16, k.length)
        assertTrue(k.all { it in "0123456789abcdef" })
    }

    @Test
    fun `no eviction while total stays under limit`() {
        val dir = sandbox()
        val a = fixture(dir, "a.zip", 10, 1_000)
        val b = fixture(dir, "b.zip", 10, 2_000)
        val evicted = ArchiveReadCache.pickEvictions(listOf(a, b), keep = b, maxTotal = 100)
        assertTrue("没超限不该淘汰任何副本", evicted.isEmpty())
    }

    @Test
    fun `evicts oldest first until under limit`() {
        val dir = sandbox()
        val old = fixture(dir, "old.zip", 40, 1_000)
        val mid = fixture(dir, "mid.zip", 40, 2_000)
        val fresh = fixture(dir, "fresh.zip", 40, 3_000)
        // 120 > 80：淘汰最旧的 old 后正好 80
        val evicted = ArchiveReadCache.pickEvictions(
            listOf(fresh, old, mid), keep = fresh, maxTotal = 80
        )
        assertEquals(listOf(old), evicted)
    }

    @Test
    fun `fresh copy is never evicted even when it alone exceeds limit`() {
        val dir = sandbox()
        val mid = fixture(dir, "mid.zip", 40, 1_000)
        val fresh = fixture(dir, "fresh.zip", 40, 2_000)
        val evicted = ArchiveReadCache.pickEvictions(
            listOf(mid, fresh), keep = fresh, maxTotal = 10
        )
        assertTrue("刚拷进来的副本必须留着（否则读完立刻失效）", fresh !in evicted)
        assertEquals(listOf(mid), evicted)
    }

    @Test
    fun `evicts multiple oldest copies when far over limit`() {
        val dir = sandbox()
        val a = fixture(dir, "a.zip", 30, 1_000)
        val b = fixture(dir, "b.zip", 30, 2_000)
        val c = fixture(dir, "c.zip", 30, 3_000)
        val keep = fixture(dir, "k.zip", 10, 4_000)
        // 100 > 40：淘汰 a、b 后剩 40
        val evicted = ArchiveReadCache.pickEvictions(
            listOf(c, b, a, keep), keep = keep, maxTotal = 40
        )
        assertEquals(listOf(a, b), evicted)
    }
}
