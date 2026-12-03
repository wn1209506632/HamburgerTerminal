package com.tencent.weishi.designsystem

import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.Color

/**
 * ─────────────────────────────────────────────────────────────────────────────
 * 设计系统色板（Catppuccin Mocha 深色 / Latte 浅色表面 + 加深强调色）
 *
 * 规则：
 *  1. 所有 Mt* 常量名一律保持不变，只换值 —— 界面层几十个 import 依赖这些名字；
 *  2. 新增 token 统一挂在 Mt 前缀下，语义命名对齐 Material3（surfaceContainer* / outline*）；
 *  3. 注释里的对比度均为「相对本主题背景色」的 WCAG 实测值：
 *     正文 ≥ 4.5:1，次要文字 ≥ 4.5:1，三级文字 4.26:1 起（大字号 / 图标可用）；
 *  4. 分割线（divider）刻意做成低对比的发丝线，需要"看得见"的边框请用 outline。
 * ─────────────────────────────────────────────────────────────────────────────
 */

// ═════════════════════════════ 深色主题（Mocha） ═════════════════════════════

/** 主背景（画布）：#1E1E2E */
val MtPaneBackground = Color(0xFF1E1E2E)

/** 卡片 / 浮层表面：surface1，比背景亮一档 */
val MtPaneSurface = Color(0xFF313244)

/**
 * 分割线 / 分栏线：P2-a 由 `#313244` 提到 outline 级 `#6C7086`。
 *
 * 旧值对 #1E1E2E 只有 1.30:1，叠加 0.5dp 发丝线在多数 dpi 下等于「没有结构线」；
 * WCAG 1.4.11 要求可见边界 ≥ 3:1，新值实测 **3.36:1**（见 ContrastTest divider_dark）。
 */
val MtDivider = Color(0xFF6C7086)

/** 主文字：柔和蓝白，11.34:1 */
val MtTextPrimary = Color(0xFFCDD6F4)

/** 副文字：旧值 #6C7086 只有 3.36:1，已提到 #A6ADC8（7.37:1）—— 本次修对比度的关键一步 */
val MtTextSecondary = Color(0xFFA6ADC8)

/** 三级文字：时间戳 / 大小 / 权限等辅助信息，5.81:1 */
val MtTextTertiary = Color(0xFF9399B2)

/** 品牌强调 / 目录色：柔和蓝，7.79:1 */
val MtFolderAccent = Color(0xFF89B4FA)

/**
 * 选中行容器：P2-a 由「accent 18% 透明叠加」改成实色 `#2C3E5C`（= MtPrimaryContainer 同值）。
 *
 * 透明叠加的合成结果对 #1E1E2E 只有 1.44:1，靠 alpha 永远到不了 3:1；
 * 语义改为「实色容器 + 2dp accent 左侧指示条」，正文对比 7.44:1、指示条 5.11:1。
 * 注：这里写字面量而不是引用 MtPrimaryContainer —— 同文件 top-level val 按声明顺序初始化，
 * 反向引用会拿到未初始化的 0。
 */
val MtSelectedOverlay = Color(0xFF2C3E5C)

/** 悬停 / 按压态表面：与选中层同值，语义独立便于以后微调 */
val MtSurfaceHover = Color(0xFF45475A)

/** 顶栏 / 底栏 / 抽屉：最深的一层 chrome */
val MtTopBar = Color(0xFF181825)

/** 次级表面（菜单、对话框）：surface1 */
val MtSurfaceVariant = Color(0xFF313244)

/** 错误色：柔和红，7.08:1 */
val MtError = Color(0xFFF38BA8)

/** 成功色：柔和绿，11.03:1 */
val MtSuccess = Color(0xFFA6E3A1)

/** 警告色：柔和黄，12.91:1 */
val MtWarning = Color(0xFFF9E2AF)

/** 强调色之上的前景：最深色，保证按钮文字 8.91:1 */
val MtOnPrimary = Color(0xFF11111B)

/** 错误色之上的前景 */
val MtOnError = Color(0xFF11111B)

/** 成功色之上的前景 */
val MtOnSuccess = Color(0xFF11111B)

/** 警告色之上的前景 */
val MtOnWarning = Color(0xFF11111B)

/** 主文字在 surface 上的语义别名（onSurface） */
val MtOnSurface = Color(0xFFCDD6F4)

/**
 * 可见边框 / 描边：P2-a 由 `#585B70`（2.46:1）提到 `#6C7086`，实测 **3.36:1**。
 * 用于「必须看得出边界」的地方（分栏、输入框聚焦前边框、卡片描边）。
 */
val MtOutline = Color(0xFF6C7086)

/** 弱描边（卡片描边、输入框静止态）：比 outline 更退后 */
val MtOutlineVariant = Color(0xFF45475A)

/** 强调色容器（选中行的淡蓝底） */
val MtPrimaryContainer = Color(0xFF2C3E5C)

/** 强调色容器之上的前景，7.77:1 */
val MtOnPrimaryContainer = Color(0xFFCADCFC)

/** 次要色：正文级灰蓝，9.26:1 */
val MtSecondary = Color(0xFFBAC2DE)

/** 次要色容器 */
val MtSecondaryContainer = Color(0xFF45475A)

/** 次要色容器之上的前景 */
val MtOnSecondaryContainer = Color(0xFFCDD6F4)

/** 第三色：粉紫，用于"新建 / 特殊"类操作，10.74:1 */
val MtTertiary = Color(0xFFF5C2E7)

/** 第三色容器 */
val MtTertiaryContainer = Color(0xFF4A3B5C)

/** 第三色容器之上的前景 */
val MtOnTertiaryContainer = Color(0xFFF5D6F0)

/** 错误容器（错误提示条底色） */
val MtErrorContainer = Color(0xFF4A2230)

/** 错误容器之上的前景，8.59:1 */
val MtOnErrorContainer = Color(0xFFF5C2C7)

/** 成功容器 */
val MtSuccessContainer = Color(0xFF2B3D2E)

/** 成功容器之上的前景，8.30:1 */
val MtOnSuccessContainer = Color(0xFFB8E6B4)

/** 警告容器 */
val MtWarningContainer = Color(0xFF4A3B22)

/** 警告容器之上的前景，7.90:1 */
val MtOnWarningContainer = Color(0xFFF5D9A0)

/** 遮罩（对话框 / BottomSheet 后方） */
val MtScrim = Color(0xFF000000)

/** 反色表面（Snackbar 等） */
val MtInverseSurface = Color(0xFFCDD6F4)

/** 反色表面之上的前景 */
val MtInverseOnSurface = Color(0xFF1E1E2E)

/** 反色表面上的强调色 */
val MtInversePrimary = Color(0xFF1657B8)

/** 容器梯度：lowest（最深）→ highest（最亮） */
val MtSurfaceContainerLowest = Color(0xFF11111B)
val MtSurfaceContainerLow = Color(0xFF181825)
val MtSurfaceContainer = Color(0xFF23233A)      // 派生色：介于背景与 surface1 之间
val MtSurfaceContainerHigh = Color(0xFF313244)
val MtSurfaceContainerHighest = Color(0xFF45475A)

/** 表面明暗极限：用于 tonal elevation 过渡 */
val MtSurfaceDim = Color(0xFF11111B)
val MtSurfaceBright = Color(0xFF45475A)

// ═════════════════════════════ 浅色主题（Latte） ═════════════════════════════

/** 主背景：Latte base */
val MtLightBackground = Color(0xFFEFF1F5)

/** 卡片表面：纯白，卡片浮在浅灰画布上 */
val MtLightSurface = Color(0xFFFFFFFF)

/** 顶栏 / 底栏 / 抽屉：浅灰 chrome */
val MtLightTopBar = Color(0xFFE6E9EF)

/** 主文字：近黑蓝，12.12:1 */
val MtLightOnSurface = Color(0xFF2B2C3E)

/** 副文字：5.73:1 */
val MtLightSecondary = Color(0xFF5A5D72)

/** 三级文字：4.26:1（辅助信息 / 大字号） */
val MtLightTextTertiary = Color(0xFF6E7185)

/**
 * 分割线 / 分栏线：P2-a 由 `#DCE0E8`（1.17:1）提到 `#7E8494`，实测 **3.31:1**。
 *
 * 审计 §7.4 建议的 `#9AA0AE` 按 sRGB 公式重算只有 **2.32:1**（对 #FFFFFF 也只有 2.62:1），
 * 仍不达 WCAG 1.4.11 的 3:1；故在同色相（Latte overcast 灰蓝）上加深一档到 #7E8494：
 * 对画布 3.31:1、对纯白 3.74:1、对 chrome #E6E9EF 3.07:1 —— 三种浅色表面都过线。
 */
val MtLightDivider = Color(0xFF7E8494)

/** 品牌强调 / 目录色：加深蓝，6.01:1（旧值 #0061A4 偏艳且偏浅） */
val MtLightFolderAccent = Color(0xFF1657B8)

/** 次级表面（菜单、对话框） */
val MtLightSurfaceVariant = Color(0xFFE6E9EF)

/**
 * 选中行容器（浅色）：P2-a 由「accent 15% 透明叠加 (#331657B8)」改成实色 `#D6E2F9`
 * （与 MtLightPrimaryContainer 同值，此处写字面量以避开同文件 top-level 初始化顺序问题）。
 *
 * 叠加值对 #EFF1F5 只有 1.25:1；实色容器对画布 1.15:1 不承担边界职责，
 * 状态由「2dp accent 左条」承担：正文 10.51:1、指示条 5.21:1。
 */
val MtLightSelectedOverlay = Color(0xFFD6E2F9)

/** 悬停 / 按压态表面 */
val MtLightSurfaceHover = Color(0xFFE6E9EF)

/** 错误色：4.97:1 */
val MtLightError = Color(0xFFC62828)

/** 成功色：4.53:1 */
val MtLightSuccess = Color(0xFF2E7D32)

/** 警告色：5.11:1 */
val MtLightWarning = Color(0xFFA64B0A)

/** 强调色之上的前景 */
val MtLightOnPrimary = Color(0xFFFFFFFF)

/**
 * 可见边框 / 描边（浅色）：P2-a 由 `#BCC0CC`（1.61:1）提到 `#7E8494`，实测 **3.31:1**。
 * 与 [MtLightDivider] 同值（同一档结构线），分两个名字保留语义以便以后分开微调。
 */
val MtLightOutline = Color(0xFF7E8494)

/** 弱描边 */
val MtLightOutlineVariant = Color(0xFFDCE0E8)

/** 强调色容器 */
val MtLightPrimaryContainer = Color(0xFFD6E2F9)

/** 强调色容器之上的前景，10.17:1 */
val MtLightOnPrimaryContainer = Color(0xFF0A2E63)

/** 次要色 */
val MtLightSecondaryColor = Color(0xFF44506B)

/** 次要色容器 */
val MtLightSecondaryContainer = Color(0xFFDCE0E8)

/** 次要色容器之上的前景 */
val MtLightOnSecondaryContainer = Color(0xFF2B2C3E)

/** 第三色：紫，6.28:1 */
val MtLightTertiary = Color(0xFF6D28D9)

/** 第三色容器 */
val MtLightTertiaryContainer = Color(0xFFE7DDFB)

/** 第三色容器之上的前景 */
val MtLightOnTertiaryContainer = Color(0xFF3A1A72)

/** 错误容器 */
val MtLightErrorContainer = Color(0xFFFBE0E0)

/** 错误容器之上的前景 */
val MtLightOnErrorContainer = Color(0xFF7F1D1D)

/** 成功容器 */
val MtLightSuccessContainer = Color(0xFFDDEFDD)

/** 成功容器之上的前景 */
val MtLightOnSuccessContainer = Color(0xFF14421A)

/** 警告容器 */
val MtLightWarningContainer = Color(0xFFFBE9D7)

/** 警告容器之上的前景 */
val MtLightOnWarningContainer = Color(0xFF5C2A05)

/** 遮罩 */
val MtLightScrim = Color(0xFF000000)

/** 反色表面（Snackbar 等） */
val MtLightInverseSurface = Color(0xFF2B2C3E)

/** 反色表面之上的前景 */
val MtLightInverseOnSurface = Color(0xFFEFF1F5)

/** 反色表面上的强调色 */
val MtLightInversePrimary = Color(0xFF89B4FA)

/** 容器梯度：lowest（最亮）→ highest（最暗） */
val MtLightSurfaceContainerLowest = Color(0xFFFFFFFF)
val MtLightSurfaceContainerLow = Color(0xFFF7F8FA)   // 派生色：纯白与 base 之间
val MtLightSurfaceContainer = Color(0xFFEFF1F5)
val MtLightSurfaceContainerHigh = Color(0xFFE6E9EF)
val MtLightSurfaceContainerHighest = Color(0xFFDCE0E8)

/** 表面明暗极限 */
val MtLightSurfaceDim = Color(0xFFDCE0E8)
val MtLightSurfaceBright = Color(0xFFFFFFFF)

// ═════════════════════════════ 文件类型色 ═════════════════════════════

/**
 * 文件类型着色集合。
 *
 * 用途：图标 / 类型徽标 / 类型筛选标签统一取色，取代 FileTypeIcon.kt 里的 10 处硬编码
 * Color(0x…)；深色与浅色各一套，由主题通过 LocalFileTypeColors 下发，
 * 界面侧写 `MaterialTheme.fileTypeColors.apk` 即可，不必自己判断深浅色。
 *
 * @property apk     安装包（含 .apk.1 这类浏览器追加序号）
 * @property archive 压缩包 zip / rar / 7z / tar / gz …
 * @property image   图片 jpg / png / gif / webp …
 * @property video   视频 mp4 / mkv / avi …
 * @property audio   音频 mp3 / flac / wav …
 * @property pdf     PDF
 * @property text    纯文本 txt / log / md / csv
 * @property code    代码与结构化文本 xml / json / kt / java / py …
 * @property shell   脚本 sh / bash（与代码色区分，走强调蓝）
 * @property unknown 未知类型兜底
 */
@Immutable
data class FileTypeColors(
    val apk: Color,
    val archive: Color,
    val image: Color,
    val video: Color,
    val audio: Color,
    val pdf: Color,
    val text: Color,
    val code: Color,
    val shell: Color,
    val unknown: Color
)

/** 深色文件类型色（Mocha 调色板，落在 #1E1E2E 上均 ≥ 4.5:1） */
val MtDarkFileTypeColors = FileTypeColors(
    apk = Color(0xFFA6E3A1),
    archive = Color(0xFFFAB387),
    image = Color(0xFF89DCEB),
    video = Color(0xFFCBA6F7),
    audio = Color(0xFF94E2D5),
    pdf = Color(0xFFF38BA8),
    text = Color(0xFFA6ADC8),
    code = Color(0xFF74C7EC),
    shell = Color(0xFF89B4FA),
    unknown = Color(0xFF9399B2)
)

/** 浅色文件类型色（Latte 表面 + 加深色相，保证白底 / 浅灰底可读） */
val MtLightFileTypeColors = FileTypeColors(
    apk = Color(0xFF2E7D32),
    archive = Color(0xFFA64B0A),
    image = Color(0xFF0369A1),
    video = Color(0xFF6D28D9),
    audio = Color(0xFF0F766E),
    pdf = Color(0xFFC62828),
    text = Color(0xFF5A5D72),
    code = Color(0xFF1657B8),
    shell = Color(0xFF1657B8),
    unknown = Color(0xFF6E7185)
)

// ═════════════════════════════ P2-a 新增语义令牌 ═════════════════════════════
//
// 说明：以下常量本轮**只定义、不接线**（消费点在界面上，P2-b 统一改）。
// 全部声明在文件末尾 —— 同文件 top-level val 按声明顺序初始化，
// 早于被引用常量声明会拿到未初始化的 0（Color(0) = 全透明），这不是玩法。

/**
 * 非活动栏微差底色（深色）：`#241F31`，对画布 #1E1E2E 只有 1.03:1。
 *
 * 审计 §7.4：旧的「整栏压暗到 #1A1A1A」是 1.06:1，视觉上等于抖动，还跳过了令牌。
 * 这里刻意**不**去凑 3:1 —— 非活动状态改由「活动栏 2dp accent 顶边 + 栏头加重」表达，
 * 底色只做 1 档微差，避免深色界面出现一块突兀的黑区。
 */
val MtInactivePaneTint = Color(0xFF241F31)

/**
 * 非活动栏微差底色（浅色）：`#E9ECF2`，对画布 #EFF1F5 1.05:1。
 *
 * 替换旧的硬编码 `#D0D0D0`（1.36:1 且是裸灰，与 Latte 冷灰体系不搭）。
 * 同样只做微差，状态由 accent 边条承担。
 */
val MtLightInactivePaneTint = Color(0xFFE9ECF2)

/**
 * 书签面板标题色。
 *
 * 旧实现写死 `Color(0xFF1A1A1A)` 铺在 `#23233A` 的 sheet 上 —— 1.14:1，深色下基本不可见，
 * 是本次审计最严重的可读性缺陷。令牌直接引用正文主色（10.58:1），不写字面量。
 */
val MtBookmarkTitle = MtTextPrimary

/**
 * 书签面板副标题色（路径 / 来源）。
 *
 * 旧实现写死 `Color(0xFF5A5D72)` —— 2.36:1。令牌引用副文字色（6.87:1）。
 */
val MtBookmarkSubtitle = MtTextSecondary

/**
 * 书签面板标题色（浅色）：`MtLightOnSurface`，对浅色 sheet 表面 #E6E9EF 实测 11.27:1。
 *
 * 为什么还要一对浅色令牌：`MtBookmarkTitle` 是深色正文色（#CDD6F4），铺在浅色 sheet 上
 * 只有 1.28:1 —— 如果浅色主题直接复用深色令牌，就等于把审计里那个 1.14:1 的缺陷
 * 原样搬到另一侧。语义层按主题各给一套，才是 CompositionLocal 的正确用法。
 */
val MtLightBookmarkTitle = MtLightOnSurface

/** 书签面板副标题色（浅色）：`MtLightSecondary`，对 #E6E9EF 实测 5.32:1 */
val MtLightBookmarkSubtitle = MtLightSecondary

