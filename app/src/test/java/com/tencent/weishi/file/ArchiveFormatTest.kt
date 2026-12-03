package com.tencent.weishi.file

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * ArchiveFormat.detect 的纯 JVM 单测（P0 安全网）。
 *
 * 为什么这条最该先测：`detect` 决定一次「打开压缩包」走哪条链路（纯 Java / root 二进制 /
 * 直接拒绝）。扩展名判错 → 选错 Operator → 轻则打不开，重则把 rar 当 zip 解出垃圾。
 *
 * `detect` 只读 [File.getName]，不做任何 IO，所以用假路径即可，不落盘、不碰沙箱。
 */
class ArchiveFormatTest {

    private fun detect(name: String): ArchiveFormat = ArchiveFormat.detect(File("/sandbox/p0/$name"))

    @Test
    fun zipFamilyMapsToZip() {
        assertEquals(ArchiveFormat.ZIP, detect("a.zip"))
        assertEquals(ArchiveFormat.ZIP, detect("a.jar"))
        assertEquals(ArchiveFormat.ZIP, detect("a.apk"))
        // 浏览器下载追加序号：x.apk.1 仍是安装包
        assertEquals(ArchiveFormat.ZIP, detect("x.apk.1"))
        assertEquals(ArchiveFormat.ZIP, detect("x.apk.12"))
    }

    @Test
    fun tarCompositesWinOverInnerCompression() {
        // 顺序不能错：.tar.gz 必须先判成 TAR_GZ，否则会被 .gz 吞掉变成单文件 GZ
        assertEquals(ArchiveFormat.TAR_GZ, detect("a.tar.gz"))
        assertEquals(ArchiveFormat.TAR_GZ, detect("a.tgz"))
        assertEquals(ArchiveFormat.TAR_BZ2, detect("a.tar.bz2"))
        assertEquals(ArchiveFormat.TAR_BZ2, detect("a.tbz2"))
        assertEquals(ArchiveFormat.TAR_XZ, detect("a.tar.xz"))
        assertEquals(ArchiveFormat.TAR_XZ, detect("a.txz"))
        assertEquals(ArchiveFormat.TAR_ZST, detect("a.tar.zst"))
        assertEquals(ArchiveFormat.TAR_ZST, detect("a.tzst"))
        assertEquals(ArchiveFormat.TAR, detect("a.tar"))
    }

    @Test
    fun singleFileCompressionMapsToTheirOwnFormats() {
        assertEquals(ArchiveFormat.GZ, detect("a.gz"))
        assertEquals(ArchiveFormat.BZ2, detect("a.bz2"))
        assertEquals(ArchiveFormat.XZ, detect("a.xz"))
        assertEquals(ArchiveFormat.ZST, detect("a.zst"))
        assertEquals(ArchiveFormat.SEVEN_Z, detect("a.7z"))
        assertEquals(ArchiveFormat.RAR, detect("a.rar"))
    }

    @Test
    fun detectionIsCaseInsensitive() {
        assertEquals(ArchiveFormat.ZIP, detect("A.ZIP"))
        assertEquals(ArchiveFormat.TAR_GZ, detect("BACKUP.TAR.GZ"))
        assertEquals(ArchiveFormat.SEVEN_Z, detect("X.7Z"))
        assertEquals(ArchiveFormat.RAR, detect("X.Rar"))
    }

    @Test
    fun unknownOrLookalikeNamesAreNotArchives() {
        assertEquals(ArchiveFormat.UNKNOWN, detect("a.txt"))
        assertEquals(ArchiveFormat.UNKNOWN, detect("noext"))
        assertEquals(ArchiveFormat.UNKNOWN, detect("a.zip.bak"))
        assertEquals(ArchiveFormat.UNKNOWN, detect("a.gz.tmp"))
        // 前缀相似但不是后缀，不能命中
        assertEquals(ArchiveFormat.UNKNOWN, detect("zip"))
        assertEquals(ArchiveFormat.UNKNOWN, detect("a.targz"))
    }

    @Test
    fun everyFormatReportsConsistentCapabilities() {
        for (f in ArchiveFormat.values()) {
            // isKnown 与 UNKNOWN 严格互斥
            assertEquals(f != ArchiveFormat.UNKNOWN, f.isKnown())
            // Java 能读的绝不要求 root 二进制；要求 root 的 Java 一定读不了
            if (f.isJavaReadable()) assertFalse("$f 可 Java 读，不应要求 root", f.requiresRootBinary())
            if (f.requiresRootBinary()) assertFalse("$f 需要 root，不应标记为 Java 可读", f.isJavaReadable())
            // TAR 组合格式必须 Java 可读，且 defaultExtension 能被自己 detect 回同一格式
            if (f.isTarComposite()) assertTrue("$f 应可由 Java 读取", f.isJavaReadable())
            if (f != ArchiveFormat.UNKNOWN) {
                assertEquals(
                    "$f 的 defaultExtension 必须能被 detect 认回自己",
                    f,
                    detect("sample" + f.defaultExtension())
                )
            }
        }
    }

    @Test
    fun sevenZipIsReadableButNotWritable() {
        // 这条是产品口径：7z 只读（加密 7z 需 root），创建 7z 不支持
        assertTrue(ArchiveFormat.SEVEN_Z.isJavaReadable())
        assertFalse(ArchiveFormat.SEVEN_Z.isJavaWritable())
        assertFalse(ArchiveFormat.SEVEN_Z.requiresRootBinary())
    }

    @Test
    fun rarNeedsRootBinary() {
        assertTrue(ArchiveFormat.RAR.requiresRootBinary())
        assertFalse(ArchiveFormat.RAR.isJavaReadable())
        assertFalse(ArchiveFormat.RAR.isJavaWritable())
    }

    @Test
    fun zipAndTarAreJavaWritable() {
        for (f in listOf(ArchiveFormat.ZIP, ArchiveFormat.TAR, ArchiveFormat.TAR_GZ, ArchiveFormat.GZ)) {
            assertTrue("$f 应支持纯 Java 写入", f.isJavaWritable())
        }
        assertFalse(ArchiveFormat.UNKNOWN.isJavaWritable())
        assertEquals("", ArchiveFormat.UNKNOWN.defaultExtension())
    }
}
