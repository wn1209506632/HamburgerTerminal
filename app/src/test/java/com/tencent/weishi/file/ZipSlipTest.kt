package com.tencent.weishi.file

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * P1-1 Zip Slip 前缀绕过回归测试（纯 JVM，不依赖 Android）。
 *
 * 漏洞形态：`out.canonicalPath.startsWith(targetDir.canonicalPath)` 这种裸前缀比较，
 * 会把 `/tmp/DownloadEvil` 判成 `/tmp/Download` 的子路径；于是归档条目
 * `../DownloadEvil/x.sh` 能写到目标目录之外（JVM 上已复现）。
 *
 * 修复后：必须 `out == root` 或 `out.startsWith(root + File.separator)`。
 */
class ZipSlipTest {

    private val target = File("/tmp/Download")

    /** 与 PureJavaArchiveOperator 内部一致：`File(targetDir, entry.name.replace('\\', '/'))`。 */
    private fun resolve(entryName: String): File = File(target, entryName.replace('\\', '/'))

    @Test
    fun siblingDirWithCommonPrefixIsRejected() {
        val out = resolve("../DownloadEvil/x.sh")
        assertFalse(
            "条目 ${out.path} 落在目标目录外，必须被拒（前缀绕过）",
            PureJavaArchiveOperator.isPathInside(target, out)
        )
    }

    @Test
    fun absolutePathOutsideTargetIsRejected() {
        assertFalse(
            PureJavaArchiveOperator.isPathInside(target, File("/tmp/DownloadEvil/y"))
        )
    }

    @Test
    fun normalEntryUnderTargetIsAccepted() {
        assertTrue(
            "正常条目 a/b.txt 必须通过",
            PureJavaArchiveOperator.isPathInside(target, resolve("a/b.txt"))
        )
    }

    @Test
    fun targetDirItselfIsAccepted() {
        assertTrue(PureJavaArchiveOperator.isPathInside(target, target))
    }
}
