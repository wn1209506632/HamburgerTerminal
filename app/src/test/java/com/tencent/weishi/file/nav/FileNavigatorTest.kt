package com.tencent.weishi.file.nav

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * P3-B3：导航管线单测。
 *
 * 这里锁死的是 MT 手册 §3 的三条语义：
 *   1. 后退 = 回上一个**访问过**的路径（历史栈），不是回父目录；
 *   2. 返回上级 = 回**文件系统父目录**，落点与历史栈无关；
 *   3. 任何新导航都清空前进栈，历史栈上限 50 条、溢出丢最旧。
 *
 * 全部用假路径（`/sandbox/...`），不碰真实文件系统 —— 可访问性由注入的 `canOpen` 决定。
 */
class FileNavigatorTest {

    /** 测试夹具：可访问路径白名单 + 回调流水 + 可调上限 */
    private class Fixture(limit: Int = FileNavigator.DEFAULT_HISTORY_LIMIT) {
        val allowed = linkedSetOf<String>()
        val events = mutableListOf<Pair<Int, String>>()
        val nav = FileNavigator(
            canOpen = { path -> path in allowed },
            onPathChanged = { pane, path -> events.add(pane to path) },
            historyLimit = limit
        )

        /** 登记一个「存在且可读」的目录并返回它自己，方便链式写 */
        fun dir(path: String): String {
            allowed.add(path)
            return path
        }

        fun seed(pane: Int, path: String) {
            dir(path)
            nav.seed(pane, path)
        }

        fun go(pane: Int, path: String) = nav.navigateTo(pane, dir(path))
    }

    // ── 1. 后退 / 前进 ───────────────────────────────────────────────────

    @Test
    fun navigateTo_recordsPreviousPath_andBackReturnsToIt() {
        val f = Fixture()
        f.seed(0, "/sandbox/a")
        assertTrue(f.go(0, "/sandbox/a/b"))
        assertTrue(f.go(0, "/sandbox/a/b/c"))

        assertEquals("/sandbox/a/b/c", f.nav.currentPath(0))
        assertTrue(f.nav.canGoBack(0))

        assertTrue(f.nav.goBack(0))
        assertEquals("/sandbox/a/b", f.nav.currentPath(0))
        assertTrue(f.nav.goBack(0))
        assertEquals("/sandbox/a", f.nav.currentPath(0))
        assertFalse(f.nav.canGoBack(0))
        // 退到底再退：返回 false，状态不变
        assertFalse(f.nav.goBack(0))
        assertEquals("/sandbox/a", f.nav.currentPath(0))
    }

    @Test
    fun goForward_returnsToWhereBackCameFrom() {
        val f = Fixture()
        f.seed(0, "/sandbox/a")
        f.go(0, "/sandbox/a/b")
        f.go(0, "/sandbox/a/b/c")

        f.nav.goBack(0) // -> b，前进栈 = [c]
        assertEquals("/sandbox/a/b", f.nav.currentPath(0))
        assertTrue(f.nav.canGoForward(0))

        f.nav.goForward(0) // -> c
        assertEquals("/sandbox/a/b/c", f.nav.currentPath(0))
        assertFalse(f.nav.canGoForward(0))
        // 前进到底再前进：返回 false
        assertFalse(f.nav.goForward(0))
        assertEquals("/sandbox/a/b/c", f.nav.currentPath(0))
    }

    // ── 2. 返回上级 ≠ 后退 ───────────────────────────────────────────────

    @Test
    fun goUp_landsOnFilesystemParent() {
        val f = Fixture()
        f.seed(0, "/sandbox/a")
        f.go(0, "/sandbox/a/b")
        f.go(0, "/sandbox/a/b/c")

        assertTrue(f.nav.goUp(0))
        assertEquals("/sandbox/a/b", f.nav.currentPath(0))
    }

    /**
     * 核心语义：返回上级的落点由 `parentFile` 算出，**不看历史栈栈顶**。
     * 这里故意让栈顶（/sandbox/a/b）与新父目录（/sandbox/a）不同，
     * 若实现偷懒用「后退一步」，本用例必挂。
     */
    @Test
    fun goUp_ignoresHistoryTop() {
        val f = Fixture()
        f.seed(0, "/sandbox/a")
        f.go(0, "/sandbox/a/b")   // back = [a]
        f.go(0, "/sandbox/a/c")   // back = [a, a/b]，栈顶是 a/b

        assertTrue(f.nav.goUp(0))
        assertEquals("/sandbox/a", f.nav.currentPath(0))
    }

    @Test
    fun goUp_afterwardsBackReturnsToChildWeLeft() {
        val f = Fixture()
        f.seed(0, "/sandbox/a")
        f.go(0, "/sandbox/a/b")
        f.go(0, "/sandbox/a/b/c")

        f.nav.goUp(0) // -> b
        assertEquals("/sandbox/a/b", f.nav.currentPath(0))
        // 返回上级之后按后退：应回到刚才离开的子目录 c，而不是「原地不动」
        assertTrue(f.nav.goBack(0))
        assertEquals("/sandbox/a/b/c", f.nav.currentPath(0))
    }

    @Test
    fun goUp_atRoot_isNoOp() {
        val f = Fixture()
        f.seed(0, "/")
        assertFalse(f.nav.canGoUp(0))
        assertFalse(f.nav.goUp(0))
        assertEquals("/", f.nav.currentPath(0))
        assertEquals(0, f.nav.backDepth(0))
    }

    // ── 3. 历史栈维护 ────────────────────────────────────────────────────

    @Test
    fun newNavigation_clearsForwardStack() {
        val f = Fixture()
        f.seed(0, "/sandbox/a")
        f.go(0, "/sandbox/a/b")
        f.nav.goBack(0) // -> a，forward = [b]
        assertTrue(f.nav.canGoForward(0))

        f.go(0, "/sandbox/a/x") // 新导航：前进栈必须清空
        assertFalse(f.nav.canGoForward(0))
        assertEquals(0, f.nav.forwardDepth(0))
        assertEquals("/sandbox/a/x", f.nav.currentPath(0))
    }

    @Test
    fun history_isCappedAt50_droppingOldest() {
        assertEquals(50, FileNavigator.DEFAULT_HISTORY_LIMIT)
        val f = Fixture()
        f.seed(0, "/sandbox/p0")
        for (i in 1..59) f.go(0, "/sandbox/p$i")

        assertEquals(50, f.nav.backDepth(0))
        // 最旧的 9 条（p0..p8）已被丢：一路后退 50 次落点应是 p9
        repeat(50) { assertTrue(f.nav.goBack(0)) }
        assertEquals("/sandbox/p9", f.nav.currentPath(0))
        assertFalse(f.nav.canGoBack(0))
    }

    @Test
    fun customHistoryLimit_isRespected() {
        val f = Fixture(limit = 3)
        f.seed(0, "/sandbox/p0")
        for (i in 1..5) f.go(0, "/sandbox/p$i")
        assertEquals(3, f.nav.backDepth(0))
        repeat(3) { f.nav.goBack(0) }
        assertEquals("/sandbox/p2", f.nav.currentPath(0))
    }

    // ── 4. 两栏互不影响 ──────────────────────────────────────────────────

    @Test
    fun twoPaneHistories_areIndependent() {
        val f = Fixture()
        f.seed(0, "/sandbox/L0")
        f.seed(1, "/sandbox/R0")
        f.go(0, "/sandbox/L0/L1")
        f.go(0, "/sandbox/L0/L1/L2")
        f.go(1, "/sandbox/R0/R1")

        assertEquals("/sandbox/L0/L1/L2", f.nav.currentPath(0))
        assertEquals("/sandbox/R0/R1", f.nav.currentPath(1))
        assertEquals(2, f.nav.backDepth(0))
        assertEquals(1, f.nav.backDepth(1))

        f.nav.goBack(0) // 只动左栏
        assertEquals("/sandbox/L0/L1", f.nav.currentPath(0))
        assertEquals("/sandbox/R0/R1", f.nav.currentPath(1))
        assertEquals(1, f.nav.backDepth(1))

        f.nav.goBack(1) // 右栏自己的历史
        assertEquals("/sandbox/R0", f.nav.currentPath(1))
        assertEquals("/sandbox/L0/L1", f.nav.currentPath(0))
        assertTrue(f.nav.canGoBack(0))
    }

    /** 回调必须带对 pane：状态写错栏的 bug 从这条开始查 */
    @Test
    fun onPathChanged_reportsPaneAndPath() {
        val f = Fixture()
        f.seed(0, "/sandbox/a")
        f.seed(1, "/sandbox/b")
        f.events.clear()

        f.go(1, "/sandbox/b/c")
        assertEquals(listOf(1 to "/sandbox/b/c"), f.events)

        f.events.clear()
        f.nav.goBack(1)
        assertEquals(listOf(1 to "/sandbox/b"), f.events)
    }

    // ── 5. 边界 ──────────────────────────────────────────────────────────

    @Test
    fun navigateTo_samePath_doesNotGrowHistory_butStillRefreshes() {
        val f = Fixture()
        f.seed(0, "/sandbox/a")
        f.go(0, "/sandbox/a/b")
        f.events.clear()

        // 再点一次同一个书签：历史不变，但要重新列一次目录
        assertTrue(f.nav.navigateTo(0, "/sandbox/a/b"))
        assertEquals(1, f.nav.backDepth(0))
        assertEquals(listOf(0 to "/sandbox/a/b"), f.events)
    }

    @Test
    fun navigateTo_unreadablePath_isRejectedAndStateUnchanged() {
        val f = Fixture()
        f.seed(0, "/sandbox/a")
        f.events.clear()

        assertFalse(f.nav.navigateTo(0, "/sandbox/nope"))
        assertEquals("/sandbox/a", f.nav.currentPath(0))
        assertEquals(0, f.nav.backDepth(0))
        assertTrue(f.events.isEmpty())
    }

    @Test
    fun trailingSeparator_isNormalized() {
        val f = Fixture()
        f.seed(0, "/sandbox/a")
        f.dir("/sandbox/a/b")
        assertTrue(f.nav.navigateTo(0, "/sandbox/a/b/"))
        assertEquals("/sandbox/a/b", f.nav.currentPath(0))
        // 归一后再点带斜杠的同一路径：不算新导航
        val depthBefore = f.nav.backDepth(0)
        assertTrue(f.nav.navigateTo(0, "/sandbox/a/b//"))
        assertEquals(depthBefore, f.nav.backDepth(0))
    }

    @Test
    fun resetTo_clearsBothStacks() {
        val f = Fixture()
        f.seed(0, "/sandbox/a")
        f.go(0, "/sandbox/a/b")
        f.go(0, "/sandbox/a/b/c")
        f.nav.goBack(0) // 造出前进栈

        assertTrue(f.nav.resetTo(0, f.dir("/sandbox/x")))
        assertEquals("/sandbox/x", f.nav.currentPath(0))
        assertFalse(f.nav.canGoBack(0))
        assertFalse(f.nav.canGoForward(0))
    }

    @Test
    fun swapPanes_movesPathsAndHistoriesTogether() {
        val f = Fixture()
        f.seed(0, "/sandbox/L0")
        f.seed(1, "/sandbox/R0")
        f.go(0, "/sandbox/L0/L1")
        f.go(1, "/sandbox/R0/R1")

        f.nav.swapPanes()
        assertEquals("/sandbox/R0/R1", f.nav.currentPath(0))
        assertEquals("/sandbox/L0/L1", f.nav.currentPath(1))
        // 历史跟着栏走：左栏现在握着右栏的来路
        f.nav.goBack(0)
        assertEquals("/sandbox/R0", f.nav.currentPath(0))
        assertEquals("/sandbox/L0/L1", f.nav.currentPath(1))
    }

    @Test
    fun seed_doesNotProduceHistoryOrEvents() {
        val f = Fixture()
        f.seed(0, "/sandbox/a")
        assertEquals(0, f.nav.backDepth(0))
        assertTrue(f.events.isEmpty())
        assertEquals("/sandbox/a", f.nav.currentPath(0))
    }
}
