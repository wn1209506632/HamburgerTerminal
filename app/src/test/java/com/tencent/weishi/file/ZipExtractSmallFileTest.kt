package com.tencent.weishi.file

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * 解压「小文件」的守门测试。
 *
 * 回归点：`BufferedOutputStream` 默认 8KB 缓冲，若输出流不 `close`，
 * 小于 8KB 的条目解出来就是一个 0 字节空文件（真机上表现为「解压出来是空的」）。
 * 临时目录取 `java.io.tmpdir`（测试源码禁止写盘符字面量，见 tools/verify.sh 守卫）。
 */
class ZipExtractSmallFileTest {

    private val op = PureJavaArchiveOperator()

    private fun sandbox(): File {
        val dir = File(System.getProperty("java.io.tmpdir"), "zip-extract-${System.nanoTime()}")
        assertTrue("临时目录创建失败: $dir", dir.mkdirs())
        return dir
    }

    private fun fixture(dir: File, name: String, entries: Map<String, ByteArray>): File {
        val zip = File(dir, name)
        ZipOutputStream(zip.outputStream().buffered()).use { zos ->
            for ((path, bytes) in entries) {
                zos.putNextEntry(ZipEntry(path))
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return zip
    }

    @Test
    fun `extractAll keeps full bytes of entry smaller than 8KB`() = runBlocking {
        val dir = sandbox()
        val payload = "中文小文件内容，必须一字节不少。".repeat(10).toByteArray(Charsets.UTF_8)
        assertTrue("样本必须小于 8KB 才能覆盖回归", payload.size < 8 * 1024)
        val zip = fixture(dir, "small.zip", mapOf("small.txt" to payload))
        val out = File(dir, "out-all")
        assertTrue(out.mkdirs())

        val result = op.extractAll(zip, out, ArchiveFormat.ZIP, null)
        assertTrue("解压应成功: ${result.exceptionOrNull()?.message}", result.isSuccess)
        val extracted = File(out, "small.txt")
        assertEquals("小文件不能是 0 字节", payload.size.toLong(), extracted.length())
        assertArrayEquals(payload, extracted.readBytes())
    }

    @Test
    fun `extractEntries keeps full bytes of selected small entry`() = runBlocking {
        val dir = sandbox()
        val payload = "selected small entry".repeat(20).toByteArray(Charsets.UTF_8)
        val zip = fixture(
            dir, "selected.zip",
            mapOf("a.txt" to payload, "skip.bin" to ByteArray(4096) { 7 })
        )
        val out = File(dir, "out-sel")
        assertTrue(out.mkdirs())

        val result = op.extractEntries(zip, out, listOf("a.txt"), ArchiveFormat.ZIP, null)
        assertTrue("解压应成功: ${result.exceptionOrNull()?.message}", result.isSuccess)
        val extracted = File(out, "a.txt")
        assertEquals(payload.size.toLong(), extracted.length())
        assertArrayEquals(payload, extracted.readBytes())
    }
}
