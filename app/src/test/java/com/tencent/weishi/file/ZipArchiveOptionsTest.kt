package com.tencent.weishi.file

import kotlinx.coroutines.runBlocking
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
 * P3-B7 归档细化：压缩级别 7 档 + APK 模式 + 更新方式 3 种 + ZIP 内完整路径重命名。
 *
 * 全部是纯 JVM 用例：真建 ZIP、真读 method / size / 内容，不用 mock。
 * 临时目录取 `java.io.tmpdir`（测试源码禁止写盘符字面量，见 tools/verify.sh 守卫）。
 */
class ZipArchiveOptionsTest {

    private val op = PureJavaArchiveOperator()

    // ======================== 工具 ========================

    private fun sandbox(): File {
        val dir = File(System.getProperty("java.io.tmpdir"), "b7-zip-${System.nanoTime()}")
        assertTrue("临时目录创建失败: $dir", dir.mkdirs())
        return dir
    }

    /** 用 JDK 自带 ZipOutputStream 造一个基线 ZIP（method 固定 DEFLATED，不依赖被测实现）。 */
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

    private fun source(dir: File, name: String, content: String, modifiedMs: Long? = null): File {
        val f = File(dir, name)
        f.writeText(content)
        if (modifiedMs != null) f.setLastModified(modifiedMs)
        return f
    }

    private fun readText(zip: File, entry: String): String? = ZipFile(zip).use { zf ->
        val e = zf.getEntry(entry) ?: return null
        zf.getInputStream(e).bufferedReader().readText()
    }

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

    private fun md5(file: File): String {
        val md = MessageDigest.getInstance("MD5")
        file.inputStream().use { ins ->
            val buf = ByteArray(64 * 1024)
            var n: Int
            while (ins.read(buf).also { n = it } != -1) md.update(buf, 0, n)
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** 可压缩内容（重复文本），保证「存储」明显大于「最好」。 */
    private fun compressible(tag: String): String = buildString {
        repeat(400) { append("$tag-line-$it-0123456789abcdef\n") }
    }

    // ======================== 1. 压缩级别 7 档 ========================

    @Test
    fun sevenLevelsMapToExpectedDeflateLevels() {
        assertEquals(9, ZipCompressLevel.BEST.deflateLevel)
        assertEquals(8, ZipCompressLevel.BETTER.deflateLevel)
        assertEquals(7, ZipCompressLevel.GOOD.deflateLevel)
        assertEquals(5, ZipCompressLevel.NORMAL.deflateLevel)
        assertEquals(3, ZipCompressLevel.FAST.deflateLevel)
        assertEquals(1, ZipCompressLevel.FASTEST.deflateLevel)
        assertEquals(0, ZipCompressLevel.STORE.deflateLevel)
        assertEquals(-1, ZipCompressLevel.APK_AUTO.deflateLevel)

        for (level in listOf(
            ZipCompressLevel.BEST, ZipCompressLevel.BETTER, ZipCompressLevel.GOOD,
            ZipCompressLevel.NORMAL, ZipCompressLevel.FAST, ZipCompressLevel.FASTEST
        )) {
            assertEquals(level.deflateLevel, ZipEntryPolicy.deflateLevelFor(level, "a.txt"))
            assertFalse("$level 不该把 txt 写成 STORED", ZipEntryPolicy.isStored(level, "a.txt"))
        }
    }

    @Test
    fun storeLevelStoresEveryEntry() {
        assertTrue(ZipEntryPolicy.isStored(ZipCompressLevel.STORE, "a.txt"))
        assertTrue(ZipEntryPolicy.isStored(ZipCompressLevel.STORE, "deep/dir/b.bin"))
        assertEquals(0, ZipEntryPolicy.deflateLevelFor(ZipCompressLevel.STORE, "a.txt"))
    }

    @Test
    fun apkModeStoresAlreadyCompressedExtensions() {
        val compressed = listOf(
            "a.png", "b.JPG", "c.jpeg", "d.mp4", "e.mp3", "f.zip",
            "g.apk", "h.ogg", "i.webp", "j.gif", "dir/k.png"
        )
        for (name in compressed) {
            assertTrue("APK 模式应把 $name 写成 STORED", ZipEntryPolicy.isStored(ZipCompressLevel.APK_AUTO, name))
            assertEquals(0, ZipEntryPolicy.deflateLevelFor(ZipCompressLevel.APK_AUTO, name))
        }
    }

    @Test
    fun apkModeDeflatesEverythingElseAtLevel6() {
        for (name in listOf("a.txt", "b.md", "c.json", "d.so", "e.bin", "noext")) {
            assertFalse("APK 模式不该存储 $name", ZipEntryPolicy.isStored(ZipCompressLevel.APK_AUTO, name))
            assertEquals(6, ZipEntryPolicy.deflateLevelFor(ZipCompressLevel.APK_AUTO, name))
        }
        assertEquals("", ZipEntryPolicy.extensionOf("noext"))
        assertEquals("png", ZipEntryPolicy.extensionOf("dir/a.PNG"))
        // 点开头的隐藏文件没有后缀
        assertEquals("", ZipEntryPolicy.extensionOf(".nomedia"))
    }

    /** 同一批文件：「存储」生成的 zip 必须明显大于「最好」，且 method 分别是 0 / 8。 */
    @Test
    fun storeZipIsBiggerThanBestZipAndUsesStoredMethod() = runBlocking {
        val dir = sandbox()
        val payload = File(dir, "payload").apply { mkdirs() }
        source(payload, "a.txt", compressible("alpha"))
        source(payload, "b.txt", compressible("beta"))

        val storeZip = File(dir, "store.zip")
        val bestZip = File(dir, "best.zip")
        assertTrue(op.createArchive(storeZip, listOf(payload), ArchiveFormat.ZIP, null, ZipCompressLevel.STORE).isSuccess)
        assertTrue(op.createArchive(bestZip, listOf(payload), ArchiveFormat.ZIP, null, ZipCompressLevel.BEST).isSuccess)

        val storeMethods = methods(storeZip)
        val bestMethods = methods(bestZip)
        assertEquals(ZipEntry.STORED, storeMethods["payload/a.txt"])
        assertEquals(ZipEntry.STORED, storeMethods["payload/b.txt"])
        assertEquals(ZipEntry.DEFLATED, bestMethods["payload/a.txt"])
        assertEquals(ZipEntry.DEFLATED, bestMethods["payload/b.txt"])
        assertTrue(
            "存储 ${storeZip.length()} 应明显大于最好 ${bestZip.length()}",
            storeZip.length() > bestZip.length() * 2
        )
        // 内容不丢
        assertEquals(readText(storeZip, "payload/a.txt"), readText(bestZip, "payload/a.txt"))
    }

    /** APK 模式：png 必须是 STORED（method 0），txt 仍走 DEFLATED。 */
    @Test
    fun apkModeWritesPngAsStoredAndTxtAsDeflated() = runBlocking {
        val dir = sandbox()
        val payload = File(dir, "payload").apply { mkdirs() }
        source(payload, "photo.png", compressible("png")) // 假 png：内容可压缩，method 才是关键
        source(payload, "note.txt", compressible("txt"))

        val zip = File(dir, "apk.zip")
        assertTrue(op.createArchive(zip, listOf(payload), ArchiveFormat.ZIP, null, ZipCompressLevel.APK_AUTO).isSuccess)

        val m = methods(zip)
        assertEquals(ZipEntry.STORED, m["payload/photo.png"])
        assertEquals(ZipEntry.DEFLATED, m["payload/note.txt"])
    }

    // ======================== 2. 更新方式 3 种 ========================

    @Test
    fun replaceAllAlwaysWrites() {
        assertTrue(ZipUpdateMode.REPLACE_ALL.shouldWrite(1_000L, null))
        assertTrue(ZipUpdateMode.REPLACE_ALL.shouldWrite(1_000L, 2_000L))
        assertTrue(ZipUpdateMode.REPLACE_ALL.shouldWrite(1_000L, 500L))
    }

    @Test
    fun skipAllOnlyWritesWhenTargetMissing() {
        assertTrue(ZipUpdateMode.SKIP_ALL.shouldWrite(1_000L, null))
        assertFalse(ZipUpdateMode.SKIP_ALL.shouldWrite(3_000L, 1_000L))
    }

    @Test
    fun updateNewerWritesOnlyWhenIncomingIsNewer() {
        assertTrue("目标不存在 → 写入", ZipUpdateMode.UPDATE_NEWER.shouldWrite(1_000L, null))
        assertTrue("源更新 → 覆盖", ZipUpdateMode.UPDATE_NEWER.shouldWrite(2_000L, 1_000L))
        assertFalse("源更旧 → 保留旧内容", ZipUpdateMode.UPDATE_NEWER.shouldWrite(1_000L, 2_000L))
        assertFalse("时间相同 → 不覆盖", ZipUpdateMode.UPDATE_NEWER.shouldWrite(1_000L, 1_000L))
    }

    /** 「全部跳过」：已有条目内容不变，且压缩包字节完全不变（不重写）。 */
    @Test
    fun skipAllLeavesExistingArchiveBytesUntouched() {
        val dir = sandbox()
        val zip = fixture(dir, "t.zip", mapOf("a.txt" to "OLD-A", "b.txt" to "OLD-B"))
        val before = md5(zip)
        val srcA = source(dir, "a.txt", "NEW-A")
        val srcB = source(dir, "b.txt", "NEW-B")

        val result = op.addEntriesToZip(zip, listOf(srcA, srcB), ZipCompressLevel.NORMAL, ZipUpdateMode.SKIP_ALL)
        val stats = result.getOrNull()
        assertNotNull("skipAll 应成功: ${result.exceptionOrNull()}", stats)
        assertEquals(2, stats!!.skipped)
        assertEquals(0, stats.added)
        assertEquals(0, stats.replaced)
        assertEquals("全部跳过时压缩包字节必须不变", before, md5(zip))
        assertEquals("OLD-A", readText(zip, "a.txt"))
        assertEquals("OLD-B", readText(zip, "b.txt"))
    }

    /** 「更新替换」：源文件更旧 → 旧内容保留；新文件仍然追加。 */
    @Test
    fun updateNewerKeepsOldContentWhenSourceIsOlder() {
        val dir = sandbox()
        val zip = fixture(dir, "t.zip", mapOf("keep.txt" to "OLD"))
        val now = System.currentTimeMillis()
        val older = source(dir, "keep.txt", "SHOULD-NOT-WIN", now - 120_000L)
        val fresh = source(dir, "fresh.txt", "FRESH-CONTENT", now + 120_000L)

        val stats = op.addEntriesToZip(
            zip, listOf(older, fresh), ZipCompressLevel.NORMAL, ZipUpdateMode.UPDATE_NEWER
        ).getOrNull()
        assertNotNull(stats)
        assertEquals(1, stats!!.skipped)
        assertEquals(1, stats.added)
        assertEquals("旧文件必须保留旧内容", "OLD", readText(zip, "keep.txt"))
        assertEquals("FRESH-CONTENT", readText(zip, "fresh.txt"))
    }

    /** 「全部替换」：同路径直接覆盖成新内容。 */
    @Test
    fun replaceAllOverwritesOldContent() {
        val dir = sandbox()
        val zip = fixture(dir, "t.zip", mapOf("a.txt" to "OLD"))
        val src = source(dir, "a.txt", "NEW")
        src.setLastModified(System.currentTimeMillis() - 120_000L) // 更旧也必须覆盖

        val stats = op.addEntriesToZip(
            zip, listOf(src), ZipCompressLevel.NORMAL, ZipUpdateMode.REPLACE_ALL
        ).getOrNull()
        assertNotNull(stats)
        assertEquals(1, stats!!.replaced)
        assertEquals(0, stats.skipped)
        assertEquals("NEW", readText(zip, "a.txt"))
    }

    /** 根目录下替换文件不能顺手写出一个 `/` 空目录条目（真机实测踩到过）。 */
    @Test
    fun replacingRootLevelFileDoesNotCreateBogusRootEntry() {
        val dir = sandbox()
        val zip = fixture(dir, "t.zip", mapOf("a.txt" to "OLD"))
        val src = source(dir, "a.txt", "NEW")
        src.setLastModified(System.currentTimeMillis() + 120_000L)

        assertNotNull(
            op.addEntriesToZip(zip, listOf(src), ZipCompressLevel.NORMAL, ZipUpdateMode.REPLACE_ALL).getOrNull()
        )
        val all = names(zip)
        assertFalse("不该出现根目录条目，实际=$all", all.contains("/"))
        assertEquals(setOf("a.txt"), all)
    }

    // ======================== 3. ZIP 内重命名改完整路径 ========================

    @Test
    fun renameMovesEntryIntoNewDirectoryAndCreatesParent() {
        val dir = sandbox()
        val zip = fixture(dir, "t.zip", mapOf("a.txt" to "hello", "other.txt" to "x"))

        val result = op.renameZipEntry(zip, "a.txt", "sub/a.txt")
        assertTrue("重命名失败: ${result.exceptionOrNull()}", result.isSuccess)

        val all = names(zip)
        assertTrue("必须出现新路径 sub/a.txt，实际=$all", all.contains("sub/a.txt"))
        assertTrue("父目录条目 sub/ 必须被自动创建，实际=$all", all.contains("sub/"))
        assertFalse("旧路径必须消失", all.contains("a.txt"))
        assertTrue("其余条目不受影响", all.contains("other.txt"))
        assertEquals("hello", readText(zip, "sub/a.txt"))
    }

    @Test
    fun renameDirectoryMovesWholeSubtree() {
        val dir = sandbox()
        val zip = fixture(dir, "t.zip", mapOf("dir/" to "", "dir/x.txt" to "X", "dir/y.txt" to "Y"))

        assertTrue(op.renameZipEntry(zip, "dir", "moved").isSuccess)

        val all = names(zip)
        assertTrue("子项应跟着搬: $all", all.contains("moved/x.txt") && all.contains("moved/y.txt"))
        assertFalse("旧目录下不该还有条目: $all", all.any { it.startsWith("dir/") })
        assertEquals("X", readText(zip, "moved/x.txt"))
    }

    @Test
    fun renameFailsWhenTargetAlreadyExists() {
        val dir = sandbox()
        val zip = fixture(dir, "t.zip", mapOf("a.txt" to "A", "b.txt" to "B"))
        val before = md5(zip)

        val result = op.renameZipEntry(zip, "a.txt", "b.txt")
        assertTrue("目标已存在必须失败", result.isFailure)
        assertEquals("失败时不能动原包", before, md5(zip))
        assertEquals("A", readText(zip, "a.txt"))
    }

    @Test
    fun renameFailsWhenSourceMissing() {
        val dir = sandbox()
        val zip = fixture(dir, "t.zip", mapOf("a.txt" to "A"))
        assertTrue(op.renameZipEntry(zip, "ghost.txt", "sub/ghost.txt").isFailure)
    }

    /** 校验规则：不得为空 / 不得以 `/` 结尾 / 不得出现 `..`。 */
    @Test
    fun renameValidationRejectsEmptyTrailingSlashAndParentRef() {
        assertEquals(ZipRenameError.EMPTY, (ZipEntryPolicy.validateRename("   ") as ZipRenameValidation.Invalid).reason)
        assertEquals(ZipRenameError.EMPTY, (ZipEntryPolicy.validateRename("/") as ZipRenameValidation.Invalid).reason)
        assertEquals(
            ZipRenameError.TRAILING_SLASH,
            (ZipEntryPolicy.validateRename("dir/") as ZipRenameValidation.Invalid).reason
        )
        assertEquals(
            ZipRenameError.PARENT_REF,
            (ZipEntryPolicy.validateRename("../evil.txt") as ZipRenameValidation.Invalid).reason
        )
        assertEquals(
            ZipRenameError.PARENT_REF,
            (ZipEntryPolicy.validateRename("a/../b.txt") as ZipRenameValidation.Invalid).reason
        )

        val ok = ZipEntryPolicy.validateRename(" dir2/sub/file.txt ")
        assertTrue(ok is ZipRenameValidation.Ok)
        assertEquals("dir2/sub/file.txt", (ok as ZipRenameValidation.Ok).path)
    }

    @Test
    fun parentChainIsBuiltLevelByLevel() {
        assertEquals(listOf("a", "a/b", "a/b/c"), ZipEntryPolicy.parentChain("a/b/c/d.txt"))
        assertEquals(emptyList<String>(), ZipEntryPolicy.parentChain("top.txt"))
        assertEquals("a/b", ZipEntryPolicy.parentOf("a/b/c.txt"))
        assertEquals("", ZipEntryPolicy.parentOf("top.txt"))
    }
}
