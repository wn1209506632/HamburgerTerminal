package com.tencent.weishi.core.terminal

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import com.tencent.weishi.core.prefs.TerminalPrefs

/**
 * [TerminalPrefs] 的 Compose 糖。
 *
 * 存储本体在 :core:prefs（纯 SharedPreferences，不引 Compose），
 * 这里以扩展函数形式把 sp / Color 转换补回来，签名与旧
 * `TerminalPreferences` 的三个方法完全一致，调用点不用改。
 */
fun TerminalPrefs.fontSizeTextUnit(): TextUnit = fontSizeSp.sp

fun TerminalPrefs.backgroundColor(): Color = Color(backgroundColorArgb or (0xFFL shl 24))

fun TerminalPrefs.foregroundColor(): Color = Color(foregroundColorArgb or (0xFFL shl 24))
