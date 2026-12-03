package com.tencent.weishi.core.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ShellEscape 的纯 JVM 单测（P0 安全网）。
 *
 * 覆盖口径：只测「不碰 android.util.Base64」的那部分 —— 单引号包裹、无引号路径的赋值、
 * 变量引用，以及「任意恶意路径都不能跳出单引号」这条注入不变量。
 *
 * 为什么 base64 分支只能测结构：`shellAssignPathFromBase64` 用 `android.util.Base64`，
 * 在 JVM 单测里是 not-mocked 抛异常。`app/build.gradle` 已开 `unitTests.returnDefaultValues`，
 * 于是它返回 null，只能断言「确实走了 base64 分支、heredoc 定界符带引号」。
 * 若要断言解码结果，需把生产代码换成 `java.util.Base64`（minSdk 26 已可用）—— 属业务代码改动，
 * 记在 phase-p0 报告的未决项里，不在本轮做。
 */
class ShellEscapeTest {

    // ───────────────── 单引号包裹 ─────────────────

    @Test
    fun plainPathIsWrappedInSingleQuotes() {
        assertEquals("'/sdcard/Download'", ShellEscape.shellSingleQuote("/sdcard/Download"))
    }

    @Test
    fun spacesParenthesesAndDollarStayInsideQuotes() {
        val path = "/sdcard/My Files/报告 (1) \$HOME.txt"
        assertEquals("'$path'", ShellEscape.shellSingleQuote(path))
    }

    @Test
    fun embeddedSingleQuoteIsClosedEscapedAndReopened() {
        // POSIX 里单引号内无法转义，只能「关引号 + \' + 重开引号」：it's → 'it'\''s'
        val expected = "'it'\\''s'"
        assertEquals(expected, ShellEscape.shellSingleQuote("it's"))
        assertEquals(expected.length, ShellEscape.shellSingleQuote("it's").length)
    }

    @Test
    fun everyQuoteIsEscapedExactlyOnce() {
        val path = "'''"
        // 三个单引号 → 每个都变成 '\''，整体仍被一对单引号包住
        assertEquals("''\\'''\\'''\\'''", ShellEscape.shellSingleQuote(path))
    }

    /**
     * 注入不变量：任意文件名交给 shellSingleQuote 后，按 POSIX 规则解析回来必须与原文逐字符相等，
     * 且引号之外不得残留 `$`、反引号、`;`、换行、括号 —— 否则就是命令注入。
     */
    @Test
    fun hostilePathsCannotEscapeQuotes() {
        val hostile = listOf(
            "/sdcard/a b/c.txt",
            "/data/local/tmp/a; rm -rf /sdcard",
            "/x/\$(id)/`whoami`",
            "/x/a\nb",
            "/x/it's here",
            "/x/\"quoted\"/'single'/mixed",
            "/x/&& || | > < &",
            "",
        )
        for (p in hostile) {
            val q = ShellEscape.shellSingleQuote(p)
            assertTrue("必须以单引号开头: [$p] -> [$q]", q.startsWith("'"))
            assertTrue("必须以单引号结尾: [$p] -> [$q]", q.endsWith("'"))
            assertEquals("解析回来必须与原文一致: [$p]", p, posixUnquote(q))
            val residue = unquotedResidue(q)
            for (danger in listOf('$', '`', ';', '\n', '(', ')', '&', '|')) {
                assertFalse(
                    "引号外残留可执行字符 '$danger': [$p] -> [$q] (residue=[$residue])",
                    residue.contains(danger)
                )
            }
        }
    }

    // ───────────────── 变量赋值 / 引用 ─────────────────

    @Test
    fun assignPathWithoutQuoteUsesSingleQuoteForm() {
        assertEquals("P='/sdcard/Download'", ShellEscape.shellAssignPath("P", "/sdcard/Download", "/bb"))
    }

    @Test
    fun assignPathWithQuoteFallsBackToBase64Heredoc() {
        val out = ShellEscape.shellAssignPath("P", "/x/it's", "/data/local/tmp/busybox")
        assertTrue("应走 base64 分支: $out", out.startsWith("P=\$("))
        // 定界符必须带单引号：否则 heredoc 内部仍会做变量展开与命令替换（注入面）
        assertTrue("heredoc 定界符必须被单引号包住: $out", out.contains("base64 -d <<'WISHI_EOF'"))
        assertTrue("必须以收尾定界符加右括号结束: $out", out.endsWith("\nWISHI_EOF\n)"))
        assertTrue("busybox 路径必须被引起来: $out", out.contains("'/data/local/tmp/busybox'"))
    }

    @Test
    fun assignCommandUsesItsOwnHeredocDelimiter() {
        val out = ShellEscape.shellAssignCommandFromBase64("CMD", "echo hi; rm -rf /", "/bb")
        assertTrue(out.startsWith("CMD=\$("))
        assertTrue(out.contains("base64 -d <<'WISHI_CMD_EOF'"))
        assertTrue(out.endsWith("\nWISHI_CMD_EOF\n)"))
    }

    @Test
    fun expandVarKeepsDoubleQuotes() {
        assertEquals("\"\$P\"", ShellEscape.shellExpandVar("P"))
        assertEquals("\"\$SRC\"", ShellEscape.shellExpandVar("SRC"))
    }

    // ───────────────── 迷你 POSIX 词解析器（独立实现，不复用生产代码） ─────────────────

    /** 只处理 `'...'` 与 `\X` 两种结构，足以判定「一个词」的解析结果。 */
    private fun posixUnquote(s: String): String {
        val out = StringBuilder()
        var i = 0
        var inSingle = false
        while (i < s.length) {
            val c = s[i]
            when {
                inSingle && c == '\'' -> { inSingle = false; i++ }
                inSingle -> { out.append(c); i++ }
                c == '\'' -> { inSingle = true; i++ }
                c == '\\' && i + 1 < s.length -> { out.append(s[i + 1]); i += 2 }
                else -> { out.append(c); i++ }
            }
        }
        assertFalse("单引号未闭合: $s", inSingle)
        return out.toString()
    }

    /** 返回引号之外出现过的字符（`\X` 视为已转义，不计入）。 */
    private fun unquotedResidue(s: String): String {
        val out = StringBuilder()
        var i = 0
        var inSingle = false
        while (i < s.length) {
            val c = s[i]
            when {
                inSingle && c == '\'' -> { inSingle = false; i++ }
                inSingle -> i++
                c == '\'' -> { inSingle = true; i++ }
                c == '\\' && i + 1 < s.length -> i += 2
                else -> { out.append(c); i++ }
            }
        }
        return out.toString()
    }
}
