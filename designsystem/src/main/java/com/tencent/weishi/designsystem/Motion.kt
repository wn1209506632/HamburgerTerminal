package com.tencent.weishi.designsystem

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing

/**
 * ─────────────────────────────────────────────────────────────────────────────
 * 动效令牌
 *
 * 背景（审计 §3.6）：
 *  - 列表项入场用了 `spring(DampingRatioMediumBouncy, StiffnessLow)`，滚动时持续回弹；
 *  - 时长散落在各处，无处可查；
 *  - 无 `Settings.Global.ANIMATOR_DURATION_SCALE` 适配。
 *
 * 规则：
 *  1. 时长只从 [Duration] 取（毫秒 Int，直接喂给 `tween(durationMillis = ...)`）；
 *  2. 曲线只从 [Easing] 取，优先用系统标准曲线，不自造 cubic-bezier；
 *  3. **列表 / 位移一律不弹**（M3 motion 的 expressive 曲线只用于单个元素的强调）；
 *  4. 本文件只定义令牌，不改任何现有调用点 —— 接线留给 P2-b。
 * ─────────────────────────────────────────────────────────────────────────────
 */

/**
 * 时长刻度（毫秒）。
 *
 * 依据 M3 motion：短交互 100–200ms，中等过渡 200–300ms，超过 400ms 会显得迟钝。
 */
object Duration {
    /** 120ms —— 状态切换、涟漪、颜色过渡 */
    const val fast = 120

    /** 180ms —— 面板展开、对话框进出、列表项出现（默认值） */
    const val base = 180

    /** 240ms —— 页面级转场、BottomSheet 拖拽归位 */
    const val slow = 240
}

/**
 * 缓动曲线（Compose 内置，不自造）。
 *
 * - [standard]  两端平滑：绝大多数「元素原地变化」用它（M3 emphasized 的近似）；
 * - [decelerate] 快进慢出：**入场**（元素从屏外进来）；
 * - [accelerate] 慢进快出：**退场**（元素离开屏幕）；
 * - [linear]     匀速：进度条、滚动跟手，不插值加速度。
 */
object Easing {
    /** 标准曲线：FastOutSlowIn（M3 standard easing 的近似）`cubic-bezier(0.4, 0.0, 0.2, 1)` */
    val standard: Easing = FastOutSlowInEasing

    /** 减速曲线（入场）：`cubic-bezier(0.0, 0.0, 0.2, 1)` */
    val decelerate: Easing = LinearOutSlowInEasing

    /** 加速曲线（退场）：`cubic-bezier(0.4, 0.0, 1, 1)` */
    val accelerate: Easing = FastOutLinearInEasing

    /** 匀速：进度、跟手拖拽 */
    val linear: Easing = CubicBezierEasing(0f, 0f, 1f, 1f)
}
