package com.tencent.weishi.file.search

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P3-B2b：大小范围文本解析（MT 面板里 `>10M` / `1K-10M` / 两个数字框 三种输入形态）。
 */
class SizeRangeTest {

    @Test
    fun singleValue_isLowerBound() {
        assertEquals(SizeRange(minBytes = 10L * 1024 * 1024), SizeRange.parse("10M"))
        assertEquals(SizeRange(minBytes = 1024L), SizeRange.parse("1k"))
        assertEquals(SizeRange(minBytes = 512L), SizeRange.parse("512"))
    }

    @Test
    fun comparisonOperators() {
        assertEquals(SizeRange(minBytes = 10L * 1024 * 1024 + 1), SizeRange.parse(">10M"))
        assertEquals(SizeRange(minBytes = 10L * 1024 * 1024), SizeRange.parse(">=10M"))
        assertEquals(SizeRange(maxBytes = 1024L - 1), SizeRange.parse("<1K"))
        assertEquals(SizeRange(maxBytes = 1024L), SizeRange.parse("<=1K"))
    }

    @Test
    fun dashRange() {
        assertEquals(
            SizeRange(minBytes = 1024L, maxBytes = 10L * 1024 * 1024),
            SizeRange.parse("1K-10M")
        )
        // 写反了也接受（自动交换）
        assertEquals(
            SizeRange(minBytes = 1024L, maxBytes = 10L * 1024 * 1024),
            SizeRange.parse("10M-1K")
        )
    }

    @Test
    fun invalid_returnsNull() {
        assertNull(SizeRange.parse("abc"))
        assertNull(SizeRange.parse("10MB-"))
        assertNull(SizeRange.parse(">"))
        assertNull(SizeRange.parse("1K-x"))
    }

    @Test
    fun blank_isEmptyRange() {
        val r = SizeRange.parse("")!!
        assertTrue(r.isEmpty)
        assertTrue(SizeRange.parseRange("", "")!!.isEmpty)
    }

    @Test
    fun twoBoxes_combineIntoRange() {
        assertEquals(
            SizeRange(minBytes = 2048L, maxBytes = 3L * 1024 * 1024),
            SizeRange.parseRange("2K", "3M")
        )
        assertEquals(SizeRange(minBytes = 2048L), SizeRange.parseRange("2K", ""))
        assertEquals(SizeRange(maxBytes = 3L * 1024 * 1024), SizeRange.parseRange("", "3M"))
    }

    @Test
    fun compositeTypedInOneBox_wins() {
        assertEquals(
            SizeRange(minBytes = 1024L, maxBytes = 10L * 1024 * 1024),
            SizeRange.parseRange("1K-10M", "")
        )
        assertEquals(SizeRange(minBytes = 10L * 1024 * 1024 + 1), SizeRange.parseRange("", ">10M"))
        assertNull(SizeRange.parseRange("oops", "3M"))
    }

    @Test
    fun contains_isInclusive() {
        val r = SizeRange(minBytes = 100, maxBytes = 200)
        assertTrue(r.contains(100))
        assertTrue(r.contains(200))
        assertTrue(!r.contains(99))
        assertTrue(!r.contains(201))
    }
}
