package com.tencent.weishi.file

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * FileIoUtils.checkCopyTarget 的纯 JVM 单测（P0 安全网，QA-4）。
 *
 * 这条守卫是项目里唯一挡住「复制到自己子目录 → 无限嵌套」的地方，而审计发现它只接在
 * DualPaneFileScreen 一条路径上，MtFilePane 的批量菜单绕过了它。把行为锁死，后面合并成
 * 唯一入口时才有对照。
 *
 * 安全：全部用**假路径**。checkCopyTarget 只做 canonicalPath 字符串比较，不读不写磁盘，
 * 所以没有任何删除/写入风险（本测试不碰 D:/Hermes/.../phase-p0 之外的任何路径，也不删任何东西）。
 */
class CopyTargetGuardTest {

    // 假根：故意用绝对路径但不存在，canonicalPath 仍能解析（不要求存在）
    private val root = File("/sandbox/p0")

    private fun f(vararg parts: String): File = File(root, parts.joinToString("/"))

    @Test
    fun copyingIntoOwnDirectSubdirectoryIsRejected() {
        val src = f("Download")
        val reason = FileIoUtils.checkCopyTarget(src, File(src, "sub"))
        assertNotNull("复制到自己的一级子目录必须被拒绝", reason)
        assertTrue("拒绝原因应说明不能复制到自身子目录: $reason", reason!!.contains("子目录"))
        assertTrue("拒绝原因应带上源名字: $reason", reason.contains(src.name))
    }

    @Test
    fun copyingIntoDeepDescendantIsRejected() {
        val src = f("Download")
        val reason = FileIoUtils.checkCopyTarget(src, File(File(File(src, "a"), "b"), "c"))
        assertNotNull("深层后代目录同样必须拒绝", reason)
    }

    @Test
    fun copyingOntoItselfIsRejected() {
        val src = f("Download/note.txt")
        // 目标父目录就是源所在的目录 → 目标路径 == 源路径
        val reason = FileIoUtils.checkCopyTarget(src, src.parentFile!!)
        assertNotNull("复制到原地必须被拒绝（否则会把源文件截断成 0 字节）", reason)
        assertTrue("应指出是同一路径: $reason", reason!!.contains("同一路径"))
    }

    @Test
    fun copyingIntoSourceItselfIsRejected() {
        // dstParent == src（把目录复制进它自己）
        val src = f("Download")
        val reason = FileIoUtils.checkCopyTarget(src, src)
        assertNotNull("目标父目录等于源目录时必须拒绝", reason)
    }

    @Test
    fun siblingWithSharedNamePrefixIsAllowed() {
        // /sandbox/p0/src 与 /sandbox/p0/srcSibling：裸 startsWith 会误判成子目录
        val src = f("src")
        val sibling = f("srcSibling")
        assertNull("前缀相同但不是子目录，必须放行（分隔符边界比较）", FileIoUtils.checkCopyTarget(src, sibling))
    }

    @Test
    fun unrelatedDirectoryIsAllowed() {
        val src = f("Download/report.pdf")
        assertNull("普通目标必须放行", FileIoUtils.checkCopyTarget(src, f("Documents")))
        assertNull("同一目录下的兄弟目录也必须放行", FileIoUtils.checkCopyTarget(src, f("Download/Archive")))
    }

    @Test
    fun trailingSeparatorDoesNotBypassTheGuard() {
        val src = f("Download")
        // 用字符串拼一个带尾分隔符的子目录
        val sneaky = File(src.absolutePath + File.separator + "sub" + File.separator)
        assertNotNull("尾分隔符不能绕过 canonical 比较", FileIoUtils.checkCopyTarget(src, sneaky))
    }

    @Test
    fun dotDotSegmentsAreCanonicalised() {
        val src = f("Download")
        // /sandbox/p0/Download/../Download/sub  → 真的落在 Download 里
        val sneaky = File(src.absolutePath + File.separator + ".." + File.separator + "Download" + File.separator + "sub")
        assertNotNull(".. 绕路必须被 canonicalPath 归一后拦下", FileIoUtils.checkCopyTarget(src, sneaky))
    }

    @Test
    fun messageIsUserFacingAndNamesBothSides() {
        val src = f("Download")
        val dst = File(src, "sub")
        val reason = FileIoUtils.checkCopyTarget(src, dst)!!
        assertTrue("原因应包含源名 'Download': $reason", reason.contains("Download"))
        assertTrue("原因应包含目标路径: $reason", reason.contains("sub"))
        assertTrue("原因不能是空串或纯英文异常名", reason.length > 8)
        assertEquals("拒绝原因是给用户看的中文文案，不应带异常栈前缀", false, reason.startsWith("Exception"))
    }
}
