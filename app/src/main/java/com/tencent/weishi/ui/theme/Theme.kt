package com.tencent.weishi.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable

private val MtDarkScheme = darkColorScheme(
    primary = MtFolderAccent,
    onPrimary = MtPaneBackground,
    background = MtPaneBackground,
    surface = MtPaneSurface,
    onBackground = MtTextPrimary,
    onSurface = MtTextPrimary,
    outline = MtDivider,
    surfaceVariant = MtSurfaceVariant,
    onSurfaceVariant = MtTextSecondary,
    error = MtError,
    surfaceContainerHigh = MtTopBar,
    surfaceContainerLow = MtPaneBackground
)

private val MtLightScheme = lightColorScheme(
    primary = MtLightFolderAccent,
    onPrimary = MtLightSurface,
    background = MtLightBackground,
    surface = MtLightSurface,
    onBackground = MtLightOnSurface,
    onSurface = MtLightOnSurface,
    outline = MtLightDivider,
    surfaceVariant = MtLightTopBar,
    onSurfaceVariant = MtLightSecondary,
    surfaceContainerHigh = MtLightTopBar,
    surfaceContainerLow = MtLightBackground
)

@Composable
fun MiniDualFileTheme(
    useDarkTheme: Boolean = true,
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = if (useDarkTheme) MtDarkScheme else MtLightScheme,
        typography = AppTypography,
        content = content
    )
}
