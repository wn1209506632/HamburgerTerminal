package com.tencent.weishi.designsystem

import android.os.Build
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.platform.LocalContext

/**
 * ─────────────────────────────────────────────────────────────────────────────
 * Material3 主题装配层
 *
 * 要点：
 *  1. 36 个 colorScheme 槽位全部显式赋值，不留 Material3 模板默认色 ——
 *     未赋值的槽位会落回 M3 baseline 紫（#6750A4 一系），在深色画布上突兀且对比度不可控；
 *  2. dynamicColor 显式关闭：品牌色（目录蓝）与文件类型色是一套语义编码，
 *     被壁纸取色覆盖后会失去"目录=蓝 / 压缩=橙"的信息，也无法保证 4.5:1 基线；
 *  3. 对外只暴露 MiniDualFileTheme(useDarkTheme, content) 一个入口，签名保持不变；
 *  4. 文件类型色通过 LocalFileTypeColors 下发，界面用 MaterialTheme.fileTypeColors 取。
 * ─────────────────────────────────────────────────────────────────────────────
 */

// ═════════════════════════════ 深色方案 ═════════════════════════════

private val MtDarkScheme = darkColorScheme(
    // ── primary 系 ──
    primary = MtFolderAccent,
    onPrimary = MtOnPrimary,
    primaryContainer = MtPrimaryContainer,
    onPrimaryContainer = MtOnPrimaryContainer,
    inversePrimary = MtInversePrimary,
    // ── secondary 系（正文级灰蓝：次级按钮 / 未选中标签）──
    secondary = MtSecondary,
    onSecondary = MtOnPrimary,                 // 与 onPrimary 同值 #11111B
    secondaryContainer = MtSecondaryContainer,
    onSecondaryContainer = MtOnSecondaryContainer,
    // ── tertiary 系（粉紫：新建 / 特殊操作）──
    tertiary = MtTertiary,
    onTertiary = MtOnPrimary,                  // 同值 #11111B
    tertiaryContainer = MtTertiaryContainer,
    onTertiaryContainer = MtOnTertiaryContainer,
    // ── 背景 / 表面 ──
    background = MtPaneBackground,
    onBackground = MtTextPrimary,
    surface = MtPaneBackground,                // 根 Surface 与画布同色，避免顶部多一条色带
    onSurface = MtOnSurface,
    surfaceVariant = MtSurfaceVariant,
    onSurfaceVariant = MtTextSecondary,
    surfaceTint = MtFolderAccent,
    inverseSurface = MtInverseSurface,
    inverseOnSurface = MtInverseOnSurface,
    // ── 语义状态色 ──
    error = MtError,
    onError = MtOnError,
    errorContainer = MtErrorContainer,
    onErrorContainer = MtOnErrorContainer,
    // ── 描边 / 遮罩 ──
    outline = MtOutline,
    outlineVariant = MtOutlineVariant,
    scrim = MtScrim,
    // ── 表面明暗与容器梯度（tonal elevation 全靠这 7 个）──
    surfaceBright = MtSurfaceBright,
    surfaceDim = MtSurfaceDim,
    surfaceContainer = MtSurfaceContainer,
    surfaceContainerHigh = MtSurfaceContainerHigh,
    surfaceContainerHighest = MtSurfaceContainerHighest,
    surfaceContainerLow = MtSurfaceContainerLow,
    surfaceContainerLowest = MtSurfaceContainerLowest
)

// ═════════════════════════════ 浅色方案 ═════════════════════════════

private val MtLightScheme = lightColorScheme(
    primary = MtLightFolderAccent,
    onPrimary = MtLightOnPrimary,
    primaryContainer = MtLightPrimaryContainer,
    onPrimaryContainer = MtLightOnPrimaryContainer,
    inversePrimary = MtLightInversePrimary,
    secondary = MtLightSecondaryColor,
    onSecondary = MtLightOnPrimary,
    secondaryContainer = MtLightSecondaryContainer,
    onSecondaryContainer = MtLightOnSecondaryContainer,
    tertiary = MtLightTertiary,
    onTertiary = MtLightOnPrimary,
    tertiaryContainer = MtLightTertiaryContainer,
    onTertiaryContainer = MtLightOnTertiaryContainer,
    background = MtLightBackground,
    onBackground = MtLightOnSurface,
    surface = MtLightBackground,               // 与画布同色；卡片走 surfaceContainerLowest（纯白）
    onSurface = MtLightOnSurface,
    surfaceVariant = MtLightSurfaceVariant,
    onSurfaceVariant = MtLightSecondary,
    surfaceTint = MtLightFolderAccent,
    inverseSurface = MtLightInverseSurface,
    inverseOnSurface = MtLightInverseOnSurface,
    error = MtLightError,
    onError = MtLightOnPrimary,
    errorContainer = MtLightErrorContainer,
    onErrorContainer = MtLightOnErrorContainer,
    outline = MtLightOutline,
    outlineVariant = MtLightOutlineVariant,
    scrim = MtLightScrim,
    surfaceBright = MtLightSurfaceBright,
    surfaceDim = MtLightSurfaceDim,
    surfaceContainer = MtLightSurfaceContainer,
    surfaceContainerHigh = MtLightSurfaceContainerHigh,
    surfaceContainerHighest = MtLightSurfaceContainerHighest,
    surfaceContainerLow = MtLightSurfaceContainerLow,
    surfaceContainerLowest = MtLightSurfaceContainerLowest
)

// ═════════════════════════════ 文件类型色下发 ═════════════════════════════

/**
 * 当前主题下的文件类型色；默认给深色一套，脱离主题读取也不会崩。
 * 界面请用 [MaterialTheme.fileTypeColors]，不要直接读这个 Local。
 */
val LocalFileTypeColors = staticCompositionLocalOf<FileTypeColors> { MtDarkFileTypeColors }

/**
 * 界面取色入口（下一轮替换 FileTypeIcon.kt 硬编码色时用）：
 *
 * ```kotlin
 * val ft = MaterialTheme.fileTypeColors
 * val tint = when { isApkFileName(name) -> ft.apk; ext == "pdf" -> ft.pdf; else -> ft.unknown }
 * ```
 */
val MaterialTheme.fileTypeColors: FileTypeColors
    @Composable
    @ReadOnlyComposable
    get() = LocalFileTypeColors.current

// ═════════════════════════════ 主题入口 ═════════════════════════════

/**
 * 应用唯一主题入口。签名保持不变，调用方无需改动。
 *
 * @param useDarkTheme true = Mocha 深色（默认），false = Latte 浅色
 */
@Composable
fun MiniDualFileTheme(
    useDarkTheme: Boolean = true,
    content: @Composable () -> Unit
) {
    // dynamicColor 显式关闭（写死 false）：品牌色 + 文件类型色是信息编码的一部分，
    // 壁纸取色会打乱"目录蓝 / 压缩橙"的语义，也无法保证 4.5:1 对比度基线。
    // 保留分支只为以后需要时一键打开（打开时同时要补 onPrimary 等自定义槽位的取舍）。
    val dynamicColor = false
    val context = LocalContext.current
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
            if (useDarkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)

        useDarkTheme -> MtDarkScheme
        else -> MtLightScheme
    }

    CompositionLocalProvider(
        LocalFileTypeColors provides if (useDarkTheme) MtDarkFileTypeColors else MtLightFileTypeColors,
        // 语义色层（P2-a）：与文件类型色同一个 CompositionLocalProvider 下发，
        // 组件侧统一写 MaterialTheme.appColors.xxx，不再接「是否深色」布尔。
        LocalAppColors provides if (useDarkTheme) darkAppColors else lightAppColors
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = AppTypography,
            content = content
        )
    }
}
