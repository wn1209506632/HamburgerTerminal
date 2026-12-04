package com.tencent.weishi.file

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * MT 规格 §4 第 4 条：ZIP 内文本文件直接编辑 + 单条目写回。
 *
 * 全部是纯 JVM 用例：真建 ZIP、真读回内容、真比 MD5，不用 mock。
 * 临时目录取 `java.io.tmpdir`（测试源码禁止写盘符字面量，见 tools/verify.sh 守卫）。
 */
class ZipEntryTextEditTest {

    private val op = PureJavaArchiveOperator()

    // ======================== 工具 ========================

    private fun sandbox(): File {
        val dir = File(System.getProperty("java.io.tmpdir"), "zip-edit-${System.nanoTime()}")
        assertTrue("临时目录创建失败: $dir", dir.mkdirs())
        return dir
    }

    /** 用 JDK 自带 ZipOutputStream 造基线 ZIP（method 固定 DEFLATED，不依赖被测实现）。 */
    private fun fixture(dir: File, name: String, files: Map<String, String>): File {
        val zip = File(dir, name)
        ZipOutputStream(zip.outputStream().buffered()).use { zos ->
            for ((path, content) in files) {
                zos.putNextEntry(ZipEntry(path))
                zos.write(content.toByteArray())
                zos.closeEntry()
            }
        }
        return zip
    }

    /** 造一个指定压缩方法的 ZIP（用于验证写回沿用原条目的 STORED / DEFLATED）。 */
    private fun fixtureWithMethod(
        dir: File, name: String, files: Map<String, ByteArray>, stored: Boolean
    ): File {
        val zip = File(dir, name)
        ZipOutputStream(zip.outputStream().buffered()).use { zos ->
            for ((path, bytes) in files) {
                val e = ZipEntry(path)
                if (stored) {
                    val crc = java.util.zip.CRC32()
                    crc.update(bytes)
                    e.method = ZipEntry.STORED
                    e.size = bytes.size.toLong()
                    e.compressedSize = bytes.size.toLong()
                    e.crc = crc.value
                } else {
                    e.method = ZipEntry.DEFLATED
                }
                zos.putNextEntry(e)
                zos.write(bytes)
                zos.closeEntry()
            }
        }
        return zip
    }

    private fun readBytes(zip: File, entry: String): ByteArray? = ZipFile(zip).use { zf ->
        val e = zf.getEntry(entry) ?: return null
        zf.getInputStream(e).use { it.readBytes() }
    }

    private fun readText(zip: File, entry: String): String? =
        readBytes(zip, entry)?.toString(Charsets.UTF_8)

    private fun methods(zip: File): Map<String, Int> = ZipFile(zip).use { zf ->
        val out = LinkedHashMap<String, Int>()
        val en = zf.entries()
        while (en.hasMoreElements()) {
            val e = en.nextElement()
            if (!e.isDirectory) out[e.name] = e.method
        }
        out
    }

    private fun names(zip: File): Set<String> = ZipFile(zip).use { zf ->
        val out = LinkedHashSet<String>()
        val en = zf.entries()
        while (en.hasMoreElements()) out.add(en.nextElement().name)
        out
    }

    private fun md5(bytes: ByteArray): String =
        MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun md5(file: File): String = md5(file.readBytes())

    /** 逐条目元数据：name → (method, size, compressedSize, crc)。 */
    private fun infos(zip: File): Map<String, List<Long>> =
        org.apache.commons.compress.archivers.zip.ZipFile.builder().setFile(zip).get().use { zf ->
            val out = LinkedHashMap<String, List<Long>>()
            val en = zf.entries
            while (en.hasMoreElements()) {
                val e = en.nextElement()
                if (e.isDirectory) continue
                out[e.name] = listOf(
                    e.method.toLong(), e.size, e.compressedSize, e.crc
                )
            }
            out
        }

    /** 原始压缩字节的 MD5（不解压，直接取包内存储的字节）。 */
    private fun rawMd5(zip: File): Map<String, String> =
        org.apache.commons.compress.archivers.zip.ZipFile.builder().setFile(zip).get().use { zf ->
            val out = LinkedHashMap<String, String>()
            val en = zf.entries
            while (en.hasMoreElements()) {
                val e = en.nextElement()
                if (e.isDirectory) continue
                out[e.name] = zf.getRawInputStream(e).use { md5(it.readBytes()) }
            }
            out
        }

    /** 造一段真实二进制（png 头 + 随机字节 + NUL）。 */
    private fun binaryPayload(size: Int = 2048): ByteArray {
        val out = ByteArray(size)
        val pngHeader = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        for (i in pngHeader.indices) if (i < size) out[i] = pngHeader[i]
        for (i in pngHeader.size until size) out[i] = ((i * 31) and 0xFF).toByte()
        out[size - 1] = 0
        return out
    }

    // ======================== 1. 策略：白名单 / 体积 / NUL ========================

    @Test
    fun textWhitelistAcceptsPlainTextAndRejectsBinaries() {
        for (name in listOf(
            "hello.txt", "README.md", "config.json", "a/b/c.xml", "app.ini",
            "server.conf", "run.log", "deploy.sh", "build.properties", "ci.yml", "x.yaml"
        )) {
            assertTrue("$name 应可编辑", ZipTextEditPolicy.isTextName(name))
        }
        for (name in listOf(
            "photo.png", "app.apk", "lib.so", "movie.mp4", "data.bin", "bundle.zip", "noext"
        )) {
            assertFalse("$name 不该可编辑", ZipTextEditPolicy.isTextName(name))
        }
    }

    @Test
    fun sizeLimitIs512Kb() {
        assertEquals(512 * 1024, ZipTextEditPolicy.MAX_EDIT_BYTES)
        assertTrue(ZipTextEditPolicy.isEditable("a.txt", 0L))
        assertTrue(ZipTextEditPolicy.isEditable("a.txt", 512L * 1024))
        assertFalse("超过 512KB 必须拒编", ZipTextEditPolicy.isEditable("a.txt", 512L * 1024 + 1))
        assertFalse("后缀不在白名单也不编", ZipTextEditPolicy.isEditable("a.png", 10L))
    }

    @Test
    fun looksBinaryDetectsNulByte() {
        assertFalse(ZipTextEditPolicy.looksBinary("plain utf-8 text\n第二行".toByteArray()))
        assertTrue(ZipTextEditPolicy.looksBinary(byteArrayOf('a'.code.toByte(), 0, 'b'.code.toByte())))
        // 只看前 8KB：NUL 在很后面不算（大文本尾部偶发回车的极端情况不误伤）
        val late = ByteArray(16 * 1024) { 'x'.code.toByte() }
        late[late.size - 1] = 0
        assertFalse(ZipTextEditPolicy.looksBinary(late))
    }

    // ======================== 2. 读通路 ========================

    @Test
    fun readReturnsExistingTextForWhitelistedEntry() {
        val dir = sandbox()
        val zip = fixture(dir, "t.zip", mapOf("hello.txt" to "OLD", "dir/a.json" to "{\"k\":1}"))

        val top = op.readZipEntryText(zip, "hello.txt")
        assertTrue("顶层读取失败: $top", top is ZipTextRead.Ok)
        assertEquals("OLD", (top as ZipTextRead.Ok).text)
        assertEquals(3L, top.sizeBytes)

        val nested = op.readZipEntryText(zip, "dir/a.json")
        assertEquals("{\"k\":1}", (nested as ZipTextRead.Ok).text)
    }

    @Test
    fun readRejectsBinaryByExtension() {
        val dir = sandbox()
        val zip = fixtureWithMethod(dir, "t.zip", mapOf("photo.png" to binaryPayload()), stored = true)
        assertTrue(op.readZipEntryText(zip, "photo.png") is ZipTextRead.NotText)
    }

    @Test
    fun readRejectsOversizeEntry() {
        val dir = sandbox()
        val big = "x".repeat(ZipTextEditPolicy.MAX_EDIT_BYTES + 1)
        val zip = fixture(dir, "t.zip", mapOf("big.txt" to big))
        assertTrue(
            "超 512KB 必须是 BinaryOrTooLarge",
            op.readZipEntryText(zip, "big.txt") is ZipTextRead.BinaryOrTooLarge
        )
    }

    @Test
    fun readRejectsNulContentEvenWithTextSuffix() {
        val dir = sandbox()
        val zip = fixtureWithMethod(
            dir, "t.zip",
            mapOf("fake.txt" to byteArrayOf(0x41, 0x00, 0x42)), stored = false
        )
        assertTrue(
            "含 NUL 的 .txt 也必须按二进制拒绝",
            op.readZipEntryText(zip, "fake.txt") is ZipTextRead.BinaryOrTooLarge
        )
    }

    @Test
    fun readReportsMissingEntry() {
        val dir = sandbox()
        val zip = fixture(dir, "t.zip", mapOf("a.txt" to "A"))
        assertTrue(op.readZipEntryText(zip, "ghost.txt") is ZipTextRead.NotFound)
    }

    // ======================== 3. 写回通路（单条目替换） ========================

    /** 核心验收：只换目标条目，其他条目内容 MD5 不变、条目集合不变。 */
    @Test
    fun replaceChangesOnlyTargetEntryAndKeepsOthersByteIdentical() {
        val dir = sandbox()
        val other = binaryPayload()
        val zip = fixtureWithMethod(
            dir, "t.zip",
            mapOf(
                "hello.txt" to "OLD".toByteArray(),
                "photo.png" to other,
                "dir/note.md" to "# keep me\n".toByteArray()
            ),
            stored = false
        )
        val namesBefore = names(zip)
        val infosBefore = infos(zip)
        val rawBefore = rawMd5(zip)
        val pngBefore = md5(readBytes(zip, "photo.png")!!)
        val mdBefore = md5(readBytes(zip, "dir/note.md")!!)

        val result = op.replaceZipEntryText(zip, "hello.txt", "NEW")
        assertTrue("写回失败: ${result.exceptionOrNull()}", result.isSuccess)

        assertEquals("NEW", readText(zip, "hello.txt"))
        assertEquals("条目集合必须不变", namesBefore, names(zip))
        assertEquals("同包内 .png 内容字节必须不变", pngBefore, md5(readBytes(zip, "photo.png")!!))
        assertEquals("同包内 .md 内容字节必须不变", mdBefore, md5(readBytes(zip, "dir/note.md")!!))
        assertEquals("png 内容本身也要完全一致", other.toList(), readBytes(zip, "photo.png")!!.toList())

        // 更强的一层：未改动的条目连「压缩后的字节」都不许变（method/size/csize/crc 逐项比对）
        val infosAfter = infos(zip)
        for (n in listOf("photo.png", "dir/note.md")) {
            assertEquals("$n 的压缩元数据必须原样", infosBefore[n], infosAfter[n])
        }
        val rawAfter = rawMd5(zip)
        for (n in listOf("photo.png", "dir/note.md")) {
            assertEquals("$n 的原始压缩字节必须原样", rawBefore[n], rawAfter[n])
        }
        println(
            "[evidence] hello.txt=NEW  png_raw_md5=${rawAfter["photo.png"]}  " +
                "note_raw_md5=${rawAfter["dir/note.md"]}  names=$namesBefore"
        )
    }

    /** 压缩级别沿用原条目：原本 STORED 的写回还是 STORED，原本 DEFLATED 的仍是 DEFLATED。 */
    @Test
    fun replaceKeepsOriginalCompressionMethod() {
        val dir = sandbox()
        val storeZip = fixtureWithMethod(
            dir, "store.zip", mapOf("a.txt" to "OLD".toByteArray()), stored = true
        )
        assertEquals(ZipEntry.STORED, methods(storeZip)["a.txt"])
        assertTrue(op.replaceZipEntryText(storeZip, "a.txt", "NEW-CONTENT-LONGER").isSuccess)
        assertEquals("STORED 条目写回后必须仍是 STORED", ZipEntry.STORED, methods(storeZip)["a.txt"])
        assertEquals("NEW-CONTENT-LONGER", readText(storeZip, "a.txt"))

        val deflateZip = fixture(dir, "deflate.zip", mapOf("b.txt" to "OLD"))
        assertEquals(ZipEntry.DEFLATED, methods(deflateZip)["b.txt"])
        assertTrue(op.replaceZipEntryText(deflateZip, "b.txt", "NEW").isSuccess)
        assertEquals(ZipEntry.DEFLATED, methods(deflateZip)["b.txt"])
        assertEquals("NEW", readText(deflateZip, "b.txt"))
    }

    /** 多级目录条目 + 空文本也不能写坏，且目录条目原样保留。 */
    @Test
    fun replaceHandlesNestedEntryAndEmptyContent() {
        val dir = sandbox()
        val zip = fixture(
            dir, "t.zip",
            mapOf("dir/" to "", "dir/a.txt" to "OLD", "top.txt" to "T")
        )
        assertTrue(op.replaceZipEntryText(zip, "dir/a.txt", "").isSuccess)
        assertEquals("", readText(zip, "dir/a.txt"))
        assertTrue("目录条目必须保留", names(zip).contains("dir/"))
        assertEquals("T", readText(zip, "top.txt"))
    }

    /** 写回 UTF-8 中文不能乱码（编辑器写的是 UTF-8，包内也必须按 UTF-8 落）。 */
    @Test
    fun replaceWritesUtf8WithoutMangling() {
        val dir = sandbox()
        val zip = fixture(dir, "t.zip", mapOf("cn.txt" to "旧内容"))
        assertTrue(op.replaceZipEntryText(zip, "cn.txt", "新内容：写回成功 ✓").isSuccess)
        assertEquals("新内容：写回成功 ✓", readText(zip, "cn.txt"))
        assertEquals(
            "字节必须是 UTF-8",
            "新内容：写回成功 ✓".toByteArray(Charsets.UTF_8).toList(),
            readBytes(zip, "cn.txt")!!.toList()
        )
    }

    /** 条目不存在：失败且原包一个字节都不动。 */
    @Test
    fun replaceFailsForMissingEntryAndLeavesArchiveUntouched() {
        val dir = sandbox()
        val zip = fixture(dir, "t.zip", mapOf("a.txt" to "A"))
        val before = md5(zip)
        val result = op.replaceZipEntryText(zip, "ghost.txt", "X")
        assertTrue("不存在的条目必须失败", result.isFailure)
        assertEquals("失败时不能动原包", before, md5(zip))
        assertEquals("A", readText(zip, "a.txt"))
    }

    /** 读 → 改 → 写回 → 再读：闭环，且第二次读到的就是新内容。 */
    @Test
    fun readReplaceReadRoundTrip() {
        val dir = sandbox()
        val zip = fixtureWithMethod(
            dir, "round.zip",
            mapOf("hello.txt" to "OLD".toByteArray(), "keep.bin" to binaryPayload(512)),
            stored = false
        )
        val keepMd5 = md5(readBytes(zip, "keep.bin")!!)

        val read = op.readZipEntryText(zip, "hello.txt")
        assertNotNull(read)
        assertEquals("OLD", (read as ZipTextRead.Ok).text)

        assertTrue(op.replaceZipEntryText(zip, "hello.txt", "NEW").isSuccess)

        val again = op.readZipEntryText(zip, "hello.txt")
        assertEquals("NEW", (again as ZipTextRead.Ok).text)
        assertEquals(keepMd5, md5(readBytes(zip, "keep.bin")!!))
    }
}
