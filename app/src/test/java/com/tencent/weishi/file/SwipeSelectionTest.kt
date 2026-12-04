package com.tencent.weishi.file

import com.tencent.weishi.file.ui.DEFAULT_NAME_UNITS
import com.tencent.weishi.file.ui.SwipeAxis
import com.tencent.weishi.file.ui.VisibleRow
import com.tencent.weishi.file.ui.decideSwipeAxis
import com.tencent.weishi.file.ui.ellipsizeMiddleFileName
import com.tencent.weishi.file.ui.lockAxis
import com.tencent.weishi.file.ui.rowHitAtY
import com.tencent.weishi.file.ui.widthUnits
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P3-B6 滑选重构单测（纯 JVM）。
 *
 * 锁三条在模拟器上很难稳定复现、但错了就选错行的规则：
 *  1. 左右滑都判横向（旧实现写死 `dx < -阈值`，右滑永远不命中）；
 *  2. 纵向压过横向时判纵向，事件交还列表滚动，绝不进多选；
 *  3. 落点按真实可见行（offset + height）反查，不是 `dy / 60dp` 估算。
 *
 * 真机「上下滑经常误触」后又补三组：轴比 1.5、最小横向位移 24dp、方向锁定。
 */
class SwipeSelectionTest {

    private val slop = 8f

    /** 生产阈值 swipeSelectThreshold = 24dp；单测按 px 同口径取 24。 */
    private val minSwipe = 24f

    @Test
    fun axis_leftSwipe_isHorizontal() {
        assertEquals(SwipeAxis.Horizontal, decideSwipeAxis(-40f, 2f, slop, minSwipe))
    }

    @Test
    fun axis_rightSwipe_isHorizontalToo() {
        assertEquals(SwipeAxis.Horizontal, decideSwipeAxis(40f, 2f, slop, minSwipe))
    }

    @Test
    fun axis_verticalDrag_isVertical() {
        assertEquals(SwipeAxis.Vertical, decideSwipeAxis(3f, -60f, slop, minSwipe))
    }

    @Test
    fun axis_diagonalSteep_isVertical() {
        // 斜向但纵向分量更大：必须让滚动接管，否则长列表斜着划会误选
        assertEquals(SwipeAxis.Vertical, decideSwipeAxis(30f, 40f, slop, minSwipe))
    }

    @Test
    fun axis_diagonalBelowRatio_abandonsToScroll() {
        // 40 : 30 = 1.33 < 1.5：斜向直接放弃，哪怕横向位移已经过 24dp
        assertEquals(SwipeAxis.Vertical, decideSwipeAxis(40f, 30f, slop, minSwipe))
    }

    @Test
    fun axis_ratioExactlyOneAndHalf_isNotHorizontal() {
        // 恰好 1.5 不算过线（判据是严格大于），45 : 30 必须放弃
        assertEquals(SwipeAxis.Vertical, decideSwipeAxis(45f, 30f, slop, minSwipe))
    }

    @Test
    fun axis_belowMinHorizontal_isNotHorizontal() {
        // 23px < 24px：快速短滑不选中，也不能被误判成横向
        assertEquals(SwipeAxis.Undecided, decideSwipeAxis(23f, 1f, slop, minSwipe))
    }

    @Test
    fun axis_exactMinHorizontal_isHorizontal() {
        assertEquals(SwipeAxis.Horizontal, decideSwipeAxis(minSwipe, 1f, slop, minSwipe))
    }

    @Test
    fun axis_withinSlop_isUndecided() {
        assertEquals(SwipeAxis.Undecided, decideSwipeAxis(3f, 2f, slop, minSwipe))
    }

    @Test
    fun axis_exactSlop_isNotHorizontal() {
        // 必须严格大于 touchSlop：等于 slop 时还在系统抖动范围内
        assertEquals(SwipeAxis.Undecided, decideSwipeAxis(slop, 0f, slop, minSwipe))
    }

    // ── 方向锁定：一次手势只认第一次判定 ────────────────────────────────────

    @Test
    fun lock_undecidedKeepsLockEmpty() {
        assertNull(lockAxis(null, SwipeAxis.Undecided))
    }

    @Test
    fun lock_firstDecisionSticks() {
        assertEquals(SwipeAxis.Vertical, lockAxis(null, SwipeAxis.Vertical))
        assertEquals(SwipeAxis.Horizontal, lockAxis(null, SwipeAxis.Horizontal))
    }

    @Test
    fun lock_verticalNeverFlipsToHorizontal() {
        // 先纵向（滚动）后横向：整次手势仍是纵向，绝不进多选
        assertEquals(SwipeAxis.Vertical, lockAxis(SwipeAxis.Vertical, SwipeAxis.Horizontal))
    }

    @Test
    fun lock_horizontalNeverFlipsToVertical() {
        // 先横向（滑选）后纵向：保持横向，纵向移动只扩展选区
        assertEquals(SwipeAxis.Horizontal, lockAxis(SwipeAxis.Horizontal, SwipeAxis.Vertical))
    }

    // ── 落点：真实行（可变行高也能算对） ────────────────────────────────────

    private fun rows(vararg heights: Int): List<VisibleRow> {
        var top = 0
        return heights.mapIndexed { index, h ->
            VisibleRow(index = index + 1, top = top, height = h).also { top += h }
        }
    }

    @Test
    fun hit_insideRow_returnsThatRow() {
        val r = rows(56, 140, 56)
        assertEquals(1, rowHitAtY(r, 10f)?.rowIndex)
        assertEquals(2, rowHitAtY(r, 100f)?.rowIndex)
        assertEquals(3, rowHitAtY(r, 210f)?.rowIndex)
        assertFalse(rowHitAtY(r, 210f)!!.edgeReached)
    }

    @Test
    fun hit_aboveFirstRow_clampsToFirstAndFlagsEdge() {
        val hit = rowHitAtY(rows(56, 56), -20f)
        assertNotNull(hit)
        assertEquals(1, hit!!.rowIndex)
        assertTrue(hit.edgeReached)
    }

    @Test
    fun hit_belowLastRow_clampsToLastAndFlagsEdge() {
        val hit = rowHitAtY(rows(56, 56), 10_000f)
        assertEquals(2, hit!!.rowIndex)
        assertTrue(hit.edgeReached)
    }

    @Test
    fun hit_emptyList_returnsNull() {
        assertEquals(null, rowHitAtY(emptyList(), 10f))
    }

    // ── 长文件名：中段省略，保留扩展名 ──────────────────────────────────────

    @Test
    fun ellipsis_shortName_untouched() {
        assertEquals("a.txt", ellipsizeMiddleFileName("a.txt"))
    }

    @Test
    fun ellipsis_longChineseName_keepsHeadAndExtension() {
        val name = "很长的中文文件名字".repeat(4) + "dingzhi.txt"  // 40 个汉字 + 扩展名
        val out = ellipsizeMiddleFileName(name)
        assertTrue("应含中段省略号：$out", out.contains("…"))
        assertTrue("应保留开头：$out", out.startsWith("很长的"))
        assertTrue("应保留扩展名：$out", out.endsWith(".txt"))
        assertTrue("宽度应收敛：$out", widthUnits(out) <= DEFAULT_NAME_UNITS)
        assertTrue("必须比原名短：$out", widthUnits(out) < widthUnits(name))
    }

    @Test
    fun ellipsis_keepsTailOfStem() {
        val out = ellipsizeMiddleFileName("abcdefghijklmnopqrstuvwxyz0123456789.tar.gz")
        assertTrue(out, out.endsWith(".gz"))
        assertTrue(out, out.contains("…"))
        assertTrue("尾部要有名字本体的残段：$out", out.substringBeforeLast('.').length > 4)
    }

    @Test
    fun ellipsis_limitTinyBudget_stillReturnsShorterString() {
        val name = "很长的中文文件名字".repeat(4) + ".txt"
        val out = ellipsizeMiddleFileName(name, maxWidthUnits = 14)
        assertTrue("不能比原名长：$out", widthUnits(out) <= widthUnits(name))
        assertTrue("预算太小时宁可原样返回，也不能拼出空串：$out", out.isNotEmpty())
    }
}
