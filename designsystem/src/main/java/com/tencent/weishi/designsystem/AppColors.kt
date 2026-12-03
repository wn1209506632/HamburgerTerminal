package com.tencent.weishi.designsystem

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

/**
 * ─────────────────────────────────────────────────────────────────────────────
 * 语义色层（AppColors）—— 把「深浅两套 Mt* 常量」捏成「当前主题下的语义值」
 *
 * 要解决的问题（审计 §3.2）：
 *   界面里 55 处 `if (isDark) MtX else MtLightY` 手工分支，每加一个组件就多一对；
 *   `MtSideDrawer` 里甚至自建了一套 13 字段的 `SidebarColors` 结构体手抄语义层。
 *
 * 本类的目标：组件只写 `MaterialTheme.appColors.paneBackground`，
 * **组件不再接「是否深色」的布尔参数，也不自己判断深浅**。
 *
 * 三条硬规则：
 *  1. 本文件的字段值**只能引用 [Color] 侧的 Mt* 常量**，一律不写十六进制色字面量 ——
 *     验收命令会 grep 本文件里的十六进制色写法，必须 0 处（否则等于在语义层又开了一个后门）；
 *  2. 深浅切换只发生在 [MiniDualFileTheme] 里（通过 [LocalAppColors] 下发），
 *     组件层拿到的永远是「当前主题的正确值」；不再接受「是否深色」的布尔参数。
 *  3. 本轮只建立层，不迁移调用点 —— 55 处分支的替换留给 P2-b，避免一次改太多。
 * ─────────────────────────────────────────────────────────────────────────────
 */

/**
 * 当前主题的语义色。
 *
 * 字段命名对齐"这块颜色是干什么的"，不是"它长什么样"：
 * 换主题时同名同语义，界面代码零改动。
 *
 * @property paneBackground    文件栏画布底色
 * @property paneSurface       栏内卡片 / 浮层表面（比画布亮一档）
 * @property chrome            顶栏 / 底栏 / 抽屉（最深/最高的一层 chrome）
 * @property surfaceContainer  菜单、对话框、BottomSheet 表面
 * @property divider           分栏线 / 列表分隔线（≥ 3:1，P2-a 已修）
 * @property outline           可见边框 / 描边（≥ 3:1，P2-a 已修）
 * @property outlineVariant    弱描边（卡片描边、输入框静止态）
 * @property textPrimary       正文
 * @property textSecondary     副文字（路径、来源、说明）
 * @property textTertiary      三级文字（时间戳、大小、权限）
 * @property accent            品牌强调 / 目录色
 * @property selectedContainer 选中行容器（实色，P2-a 由透明叠加改为实色）
 * @property selectedIndicator 选中行左侧指示条（accent 2dp 条，状态语义的真正承载者）
 * @property hover             按压 / 悬停表面
 * @property inactivePaneTint  非活动栏微差底色（不承担 3:1 边界职责）
 * @property bookmarkTitle     书签面板标题
 * @property bookmarkSubtitle  书签面板副标题
 * @property error             错误色
 * @property success           成功色
 * @property warning           警告色
 * @property scrim             遮罩（对话框 / BottomSheet 后方）
 * @property fileTypeColors    文件类型着色（按扩展名编码信息，随主题切换）
 */
@Immutable
data class AppColors(
    val paneBackground: Color,
    val paneSurface: Color,
    val chrome: Color,
    val surfaceContainer: Color,
    val divider: Color,
    val outline: Color,
    val outlineVariant: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textTertiary: Color,
    val accent: Color,
    val selectedContainer: Color,
    val selectedIndicator: Color,
    val hover: Color,
    val inactivePaneTint: Color,
    val bookmarkTitle: Color,
    val bookmarkSubtitle: Color,
    val error: Color,
    val success: Color,
    val warning: Color,
    val scrim: Color,
    val fileTypeColors: FileTypeColors,
)

/**
 * 深色（Mocha）语义色。
 *
 * 全部值引用 [Color.kt] 的 `Mt*` 常量 —— 改令牌一处，这里自动跟随；
 * 这里是"命名映射"，不是"第二份色板"。
 */
val darkAppColors = AppColors(
    paneBackground = MtPaneBackground,
    paneSurface = MtPaneSurface,
    chrome = MtTopBar,
    surfaceContainer = MtSurfaceContainer,
    divider = MtDivider,
    outline = MtOutline,
    outlineVariant = MtOutlineVariant,
    textPrimary = MtTextPrimary,
    textSecondary = MtTextSecondary,
    textTertiary = MtTextTertiary,
    accent = MtFolderAccent,
    selectedContainer = MtSelectedOverlay,
    selectedIndicator = MtFolderAccent,
    hover = MtSurfaceHover,
    inactivePaneTint = MtInactivePaneTint,
    bookmarkTitle = MtBookmarkTitle,
    bookmarkSubtitle = MtBookmarkSubtitle,
    error = MtError,
    success = MtSuccess,
    warning = MtWarning,
    scrim = MtScrim,
    fileTypeColors = MtDarkFileTypeColors,
)

/**
 * 浅色（Latte）语义色。
 *
 * 注意 [selectedContainer] 在浅色下是 `#D6E2F9`（实色）而不是旧的 15% 透明叠加：
 * 叠加值 1.25:1 永远到不了 3:1，状态语义交给 [selectedIndicator]（5.21:1）。
 */
val lightAppColors = AppColors(
    paneBackground = MtLightBackground,
    paneSurface = MtLightSurface,
    chrome = MtLightTopBar,
    surfaceContainer = MtLightSurfaceVariant,
    divider = MtLightDivider,
    outline = MtLightOutline,
    outlineVariant = MtLightOutlineVariant,
    textPrimary = MtLightOnSurface,
    textSecondary = MtLightSecondary,
    textTertiary = MtLightTextTertiary,
    accent = MtLightFolderAccent,
    selectedContainer = MtLightSelectedOverlay,
    selectedIndicator = MtLightFolderAccent,
    hover = MtLightSurfaceHover,
    inactivePaneTint = MtLightInactivePaneTint,
    bookmarkTitle = MtLightBookmarkTitle,
    bookmarkSubtitle = MtLightBookmarkSubtitle,
    error = MtLightError,
    success = MtLightSuccess,
    warning = MtLightWarning,
    scrim = MtLightScrim,
    fileTypeColors = MtLightFileTypeColors,
)

/**
 * 语义色下发通道。
 *
 * 用 `staticCompositionLocalOf` 而不是 `compositionLocalOf`：主题切换是低频事件，
 * 而语义色几乎每个组件都读 —— 静态版在切换时整树重组，但读取是 O(1)，
 * 比 dynamic 版每次读取都登记依赖便宜得多（同一理由适用于 LocalFileTypeColors）。
 *
 * 默认值给深色一套（与 [MiniDualFileTheme] 的默认 useDarkTheme = true 一致），
 * 脱离主题读取也不会崩。
 */
val LocalAppColors = staticCompositionLocalOf { darkAppColors }

/**
 * 组件取色入口：
 *
 * ```kotlin
 * val c = MaterialTheme.appColors
 * Text("合同.pdf", color = c.textPrimary)
 * HorizontalDivider(color = c.divider)
 * ```
 *
 * 不要直接读 [LocalAppColors]：绕开 MaterialTheme 会让 lint/评审失去唯一入口。
 */
val MaterialTheme.appColors: AppColors
    @Composable
    @ReadOnlyComposable
    get() = LocalAppColors.current
