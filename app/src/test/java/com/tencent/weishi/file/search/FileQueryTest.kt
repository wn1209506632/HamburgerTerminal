package com.tencent.weishi.file.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P3-B1：MT 文件名表达式内核。
 *
 * 前四个用例直接来自 MT 官方手册的教学示例，是硬断言，不许改：
 *   `abc`   → 命中 `1abc.txt`
 *   `ab*c`  → 命中 `1abc.txt` 和 `1abxxxc.txt`
 *   `ab?c`  → 命中 `1abxc.txt`，不命中 `1abc.txt` / `1abxxxc.txt`
 *   `*.apk` → 命中 `123.apk`，不命中 `123.apka`
 */
class FileQueryTest {

    private fun q(input: String) = FileQuery.parse(input)

    // ── 教材示例（四个硬断言）──────────────────────────────────────────────

    @Test
    fun plainWord_isAutoWrappedBothEnds() {
        assertTrue(q("abc").matches("1abc.txt"))
        // 「搜 bcd 能匹配 abcde」
        assertTrue(q("bcd").matches("abcde"))
        assertFalse(q("abc").matches("1abd.txt"))
    }

    @Test
    fun star_matchesZeroToManyChars() {
        assertTrue(q("ab*c").matches("1abc.txt"))
        assertTrue(q("ab*c").matches("1abxxxc.txt"))
        assertFalse(q("ab*c").matches("1abx.txt"))
    }

    @Test
    fun questionMark_matchesExactlyOneChar() {
        assertTrue(q("ab?c").matches("1abxc.txt"))
        assertFalse(q("ab?c").matches("1abc.txt"))
        assertFalse(q("ab?c").matches("1abxxxc.txt"))
    }

    @Test
    fun starApk_matchesExtensionButNotLongerExtension() {
        assertTrue(q("*.apk").matches("123.apk"))
        assertFalse(q("*.apk").matches("123.apka"))
    }

    // ── 后缀快捷 ──────────────────────────────────────────────────────────

    @Test
    fun suffixShortcut_dotApk_equalsStarDotApk() {
        assertTrue(q(".apk").isSuffixShortcut)
        assertTrue(q(".apk").matches("123.apk"))
        assertFalse(q(".apk").matches("123.apka"))
        assertTrue(q(".apk").matches("a.b.apk"))
        assertEquals(q("*.apk").pattern.pattern, q(".apk").pattern.pattern)
    }

    @Test
    fun suffixShortcut_keepsLiteralDots() {
        // `1.txt` 中间的 `.` 必须按字面量匹配，不能当通配符
        assertTrue(q("1.txt").matches("1.txt"))
        assertFalse(q("1.txt").matches("1xtxt"))
    }

    // ── 否定 ──────────────────────────────────────────────────────────────

    @Test
    fun negation_excludesMatchingNames() {
        assertFalse(q("!*.apk").matches("123.apk"))
        assertTrue(q("!*.apk").matches("123.txt"))
        assertFalse(q("!abc").matches("1abc.txt"))
        assertTrue(q("!abc").matches("1abd.txt"))
        assertTrue(q("!abc").isNegated)
    }

    // ── 空输入 ────────────────────────────────────────────────────────────

    @Test
    fun emptyInput_matchesEverything() {
        assertTrue(q("").matchesAll)
        assertTrue(q("").matches("任意名字.txt"))
        assertTrue(q("   ").matchesAll)
        // 只有 `!` 没有内容 → 不裁剪
        assertTrue(q("!").matchesAll)
    }

    // ── 特殊字符转义 ──────────────────────────────────────────────────────

    @Test
    fun specialChar_bracketIsLiteral() {
        assertTrue(q("a[b.txt").matches("a[b.txt"))
        assertFalse(q("a[b.txt").matches("ab.txt"))
    }

    @Test
    fun specialChar_parenthesisIsLiteral() {
        assertTrue(q("(1).txt").matches("(1).txt"))
        assertFalse(q("(1).txt").matches("1.txt"))
    }

    @Test
    fun specialChar_dotAndPlusAreLiteral() {
        assertTrue(q("a+b.txt").matches("a+b.txt"))
        assertFalse(q("a+b.txt").matches("aab.txt"))
        assertTrue(q("v1.2").matches("app-v1.2-release"))
    }

    @Test
    fun specialChar_dollarAndBackslashAreLiteral() {
        assertTrue(q("\$abc").matches("price\$abc.txt"))
        assertTrue(q("a\\b").matches("a\\b.txt"))
    }

    // ── 中文与大小写 ──────────────────────────────────────────────────────

    @Test
    fun chineseFileName_matches() {
        assertTrue(q("报告").matches("月度报告.docx"))
        assertTrue(q("?报告").matches("月报告.docx"))
        assertFalse(q("?报告").matches("报告.docx"))
        assertTrue(q("*.报告").matches("年度.报告"))
    }

    @Test
    fun matching_isCaseInsensitive() {
        assertTrue(q("ABC").matches("1abc.txt"))
        assertTrue(q("abc").matches("1ABC.TXT"))
        assertTrue(q(".APK").matches("123.apk"))
    }

    // ── 结构 ──────────────────────────────────────────────────────────────

    @Test
    fun raw_isPreservedForDisplay() {
        assertEquals(" ab*c ", q(" ab*c ").raw)
        assertEquals("!*.apk", q("!*.apk").raw)
        assertFalse(q("abc").isNegated)
        assertFalse(q("abc").isSuffixShortcut)
    }
}
