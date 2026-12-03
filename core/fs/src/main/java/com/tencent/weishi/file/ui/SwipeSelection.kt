package com.tencent.weishi.file.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitTouchSlopOrCancellation
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import kotlin.math.abs

/**
 * ─────────────────────────────────────────────────────────────────────────────
 * 文件行滑选手势（MT 规格 §1）
 *
 * MT 原文：「左右滑动任意一个文件即可选中它，并进入多选状态，然后通过单次点击来选中更多。」
 *
 * 三条硬要求，也就是本文件的全部设计动机：
 *  1. **左右都算**：判据只看 `abs(dx)`，不分正负。旧实现写死 `dx < -threshold`，
 *     右滑直接没反应（真机实测）。
 *  2. **纵向不许误触**：`abs(dx) > touchSlop && abs(dx) > abs(dy)` 才认横向，
 *     其余一律不 consume，把事件让给 LazyColumn 的滚动。
 *  3. **索引按真实可见行算**：落点用 `LazyListState.layoutInfo.visibleItemsInfo`
 *     按 pointer y 反查真实行号。旧实现用 `dy / 60dp` 估算，行高 60~140dp 浮动，
 *     长文件名目录必选错行。
 * ─────────────────────────────────────────────────────────────────────────────
 */

/** 手势轴判定结果。 */
enum class SwipeAxis {
    /** 横向：进多选并跟随手指。 */
    Horizontal,

    /** 纵向：让 `LazyColumn` 滚动接管，绝不 consume。 */
    Vertical,

    /** 位移还没过 touchSlop：什么都不做，继续等下一个事件。 */
    Undecided
}

/**
 * 轴判定（纯函数，可单测）。
 *
 * @param dx 相对按下点的水平位移（px，正负都有意义，判定取绝对值）
 * @param dy 相对按下点的竖直位移（px）
 * @param touchSlop 系统触摸容差（px），一般取 `ViewConfiguration.touchSlop`
 */
fun decideSwipeAxis(dx: Float, dy: Float, touchSlop: Float): SwipeAxis {
    val absDx = abs(dx)
    val absDy = abs(dy)
    return when {
        // 横向优先：左右滑都命中（不分正负），且必须压过纵向分量
        absDx > touchSlop && absDx > absDy -> SwipeAxis.Horizontal
        // 纵向压过横向：交还滚动
        absDy > touchSlop && absDy >= absDx -> SwipeAxis.Vertical
        else -> SwipeAxis.Undecided
    }
}

/** 视口里的一行：`offset` 是相对 `LazyColumn` 视口顶部的 y（px），与 `visibleItemsInfo` 同口径。 */
data class VisibleRow(val index: Int, val top: Int, val height: Int) {
    val bottom: Int get() = top + height
}

/** 手指落点解析结果：行号 + 是否已在列表边缘（边缘只标记，不自动滚动，也不会崩）。 */
data class SwipeRowHit(val rowIndex: Int, val edgeReached: Boolean)

/**
 * 按 pointer y（视口坐标）反查真实行号（纯函数，可单测）。
 *
 * 落在某一行内 → 直接返回该行；落在所有可见行之外 → 收口到首/末行并标 `edgeReached`，
 * 这样「滑到屏幕边缘」只是不再扩展区间，不会越界、不会崩。
 */
fun rowHitAtY(rows: List<VisibleRow>, pointerY: Float): SwipeRowHit? {
    if (rows.isEmpty()) return null
    rows.firstOrNull { pointerY >= it.top && pointerY < it.bottom }?.let {
        return SwipeRowHit(it.index, false)
    }
    val first = rows.first()
    val last = rows.last()
    return when {
        pointerY < first.top -> SwipeRowHit(first.index, true)
        pointerY >= last.bottom -> SwipeRowHit(last.index, true)
        // 行之间有缝隙（分隔线/动画位移）：取下方最近一行
        else -> rows.firstOrNull { it.top > pointerY }?.let { SwipeRowHit(it.index, true) }
    }
}

/**
 * 滑选状态：一次手势一套。
 *
 * [anchorIndex] 是**可选项列表**里的索引（已过滤 ".."），不是 LazyColumn 的 rowIndex ——
 * 这条不变式是 P0 误删父目录的教训，重写时不许丢（见 [MtFilePane] 的
 * `selectableIndexByPath`）。
 */
@Stable
class SwipeSelectionState(
    private val listState: LazyListState,
    /** rowIndex（displayedItems 下标）→ 可选项索引；返回 null 表示该行不参与多选（".." 行）。 */
    private val selectableIndexByRow: (Int) -> Int?
) {
    /** 本次滑选的锚点（可选项索引）；-1 表示没有。 */
    var anchorIndex by mutableIntStateOf(-1)
        private set

    /** 是否处于滑选手势中（只有为 true 时手势才拦截事件）。 */
    var isSelecting by mutableStateOf(false)
        private set

    /** 手指是否已滑出可见列表范围（滑到屏幕边缘）。 */
    var edgeReached by mutableStateOf(false)
        private set

    /** 跟手水平位移（px），供行做 `graphicsLayer` 用；非拖拽行不要消费它。 */
    var dragOffsetX by mutableFloatStateOf(0f)
        private set

    /** 当前正在拖拽的 rowIndex；-1 表示没有。 */
    var draggingRow by mutableIntStateOf(-1)
        private set

    /** 拖拽起始行在视口里的 y 偏移：pointer y 是行内坐标，加它才换算成视口坐标。 */
    private var rowTopInViewport: Int = 0

    /** 可见行快照（每次读都取最新的 layoutInfo，不做缓存，避免滚动后过期）。 */
    fun visibleRows(): List<VisibleRow> =
        listState.layoutInfo.visibleItemsInfo.map { VisibleRow(it.index, it.offset, it.size) }

    /** 该行是否可参与滑选；".." 行（映射返回 null）永远不参与。 */
    fun canBeginAt(rowIndex: Int): Boolean = selectableIndexByRow(rowIndex) != null

    /** 手势确认：记住锚点。返回 false 表示该行不参与多选（".." 行），整段手势作废。 */
    fun beginAt(rowIndex: Int): Boolean {
        val selectable = selectableIndexByRow(rowIndex) ?: return false
        anchorIndex = selectable
        isSelecting = true
        edgeReached = false
        dragOffsetX = 0f
        draggingRow = rowIndex
        rowTopInViewport = listState.layoutInfo.visibleItemsInfo
            .firstOrNull { it.index == rowIndex }?.offset ?: 0
        return true
    }

    /** 行内 pointer y → 可选项索引。行被过滤（".."）时向上下就近找一条可选项。 */
    fun selectableIndexAt(localY: Float): Int? {
        val rows = visibleRows()
        val hit = rowHitAtY(rows, rowTopInViewport + localY) ?: return null
        edgeReached = hit.edgeReached
        selectableIndexByRow(hit.rowIndex)?.let { return it }
        // 命中的是 ".." 行：就近取一条可选行，避免区间在占位行上断掉
        val at = rows.indexOfFirst { it.index == hit.rowIndex }
        if (at < 0) return null
        for (step in 0 until rows.size) {
            rows.getOrNull(at + step)?.let { r -> selectableIndexByRow(r.index)?.let { return it } }
            rows.getOrNull(at - step)?.let { r -> selectableIndexByRow(r.index)?.let { return it } }
        }
        return null
    }

    fun onDrag(offsetX: Float) {
        dragOffsetX = offsetX
    }

    /** 手势结束：收起拦截，位移归零。 */
    fun end() {
        isSelecting = false
        draggingRow = -1
        dragOffsetX = 0f
        anchorIndex = -1
        edgeReached = false
    }

    /** 换目录 / 列表重建时清干净，防止残留锚点跨目录生效。 */
    fun reset() = end()
}

/**
 * 文件行滑选 Modifier。
 *
 * 事件仲裁：本节点挂在行内容上，比 `LazyColumn` 的滚动检测更靠内 ——
 * `PointerEventPass.Main` 是「内 → 外」派发，所以在列表滚动之前就能拿到事件；
 * 只有横向手势被确认后我们才 `consume()`，纵向一律放行。
 *
 * @param state 每栏一个，跨行共享（同一时刻只可能有一行在拖）
 * @param index 本行的 LazyColumn 下标（displayedItems 下标）
 * @param onSwipeStart 横向确认时回调，参数是锚点的**可选项索引**（进多选 + 选中本行）
 * @param onSelect 落点变化时回调 `(anchor, target)`，两端都是可选项索引
 */
fun Modifier.fileRowSwipe(
    state: SwipeSelectionState,
    index: Int,
    onSwipeStart: (Int) -> Unit = {},
    onSelect: (Int, Int) -> Unit = { _, _ -> }
): Modifier = this.pointerInput(state, index) {
    awaitEachGesture {
        // ".." 行不参与滑选：只等一个 down 就退出，不消费任何事件，
        // 这样在占位行上开始的纵向滚动不会被手势层吃掉。
        if (!state.canBeginAt(index)) {
            awaitFirstDown(requireUnconsumed = false)
            return@awaitEachGesture
        }
        val down = awaitFirstDown(requireUnconsumed = false)

        // 第一步只做轴判定：横向才 consume（=确认进入滑选），纵向放着不管交给列表滚动。
        val slopChange = awaitTouchSlopOrCancellation(down.id) { change, _ ->
            val dx = change.position.x - down.position.x
            val dy = change.position.y - down.position.y
            if (decideSwipeAxis(dx, dy, viewConfiguration.touchSlop) == SwipeAxis.Horizontal) {
                change.consume()
            }
        } ?: return@awaitEachGesture

        // 锚点行是 ".." 时整段作废：事件不再拦，点击/滚动照旧（P0 防御）
        if (!state.beginAt(index)) return@awaitEachGesture
        val anchor = state.anchorIndex
        onSwipeStart(anchor)
        state.onDrag(slopChange.position.x - down.position.x)

        var lastTarget = anchor
        var change: PointerInputChange = slopChange
        while (change.pressed) {
            val event = awaitPointerEvent(PointerEventPass.Main)
            change = event.changes.firstOrNull { it.id == down.id } ?: break
            if (!change.pressed) break
            change.consume()
            state.onDrag(change.position.x - down.position.x)
            val target = state.selectableIndexAt(change.position.y) ?: continue
            if (target != lastTarget) {
                lastTarget = target
                onSelect(anchor, target)
            }
        }
        state.end()
    }
}
