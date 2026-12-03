package com.tencent.weishi.uishot

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tencent.weishi.designsystem.AppColors
import com.tencent.weishi.designsystem.MiniDualFileTheme
import com.tencent.weishi.designsystem.appColors
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.io.FileOutputStream
import kotlin.math.pow

/**
 * P2-a 出图验证（Robolectric NATIVE + View.draw，链路来自 spike-screenshot 的结论）。
 *
 * 目的不是"好看"，是**把令牌值画出来**：每块色样旁边直接印上实测 hex 与对背景的对比度，
 * 这样看一眼 PNG 就知道 6 项修复有没有真的生效，而不是靠读代码相信。
 *
 * 出图：app/build/screenshots/p2a-theme-board-{dark,light}.png
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w400dp-h800dp-xhdpi")
class ThemeBoardShotTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val outDir = File("build/screenshots").apply { mkdirs() }

    @Test
    fun themeBoard_p2a_dark() = shoot("p2a-theme-board-dark", dark = true)

    @Test
    fun themeBoard_p2a_light() = shoot("p2a-theme-board-light", dark = false)

    private fun shoot(name: String, dark: Boolean) {
        rule.setContent { MiniDualFileTheme(useDarkTheme = dark) { Board() } }
        rule.waitForIdle()

        val content = rule.activity.findViewById<ViewGroup>(android.R.id.content)
        val view: View = content.getChildAt(0) ?: error("compose view 未挂载")

        val w = if (view.width > 0) view.width else 800
        val h = if (view.height > 0) view.height else 1600
        view.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY)
        )
        view.layout(0, 0, w, h)
        ShadowLooper.idleMainLooper()

        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.density = rule.activity.resources.displayMetrics.densityDpi
        view.draw(Canvas(bmp))

        val f = File(outDir, "$name.png")
        FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        println("[shot] ${f.absolutePath} ${bmp.width}x${bmp.height} bytes=${f.length()}")

        // 空图自检：中心像素全透明说明压根没画上
        check(bmp.getPixel(bmp.width / 2, bmp.height / 2) != 0) { "画布中心像素全透明，疑似没渲染" }
    }

    // ─────────────────────────── 色板 ───────────────────────────

    @Composable
    private fun Board() {
        val c = MaterialTheme.appColors
        val bg = c.paneBackground
        Column(
            Modifier.fillMaxSize().background(bg).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text("MiniDualFile · P2-a 令牌板", fontSize = 20.sp, color = c.textPrimary)
            Text(
                "每块色样下印 hex 与对画布实测对比度；正文要求 4.5:1，结构线/状态要求 3:1",
                fontSize = 11.sp,
                color = c.textSecondary
            )

            Rule(c.divider)
            Text("结构线（P2-a 修复）", fontSize = 13.sp, color = c.textPrimary)

            SwatchRow(bg, "divider", c.divider, need = 3.0)
            SwatchRow(bg, "outline", c.outline, need = 3.0)
            SwatchRow(bg, "outlineVariant", c.outlineVariant, need = null)

            Text("选中行（P2-a：实色容器 + accent 指示条）", fontSize = 13.sp, color = c.textPrimary)
            SelectedSample(c)

            Text("非活动栏（P2-a：微差底色，状态交给 accent 边）", fontSize = 13.sp, color = c.textPrimary)
            SwatchRow(bg, "inactivePaneTint", c.inactivePaneTint, need = 3.0)

            Text("书签面板令牌（P2-a 新增，调用点 P2-b 接线）", fontSize = 13.sp, color = c.textPrimary)
            BookmarkSample(c)

            Text("文件类型色（浅色下已接线到 LocalFileTypeColors）", fontSize = 13.sp, color = c.textPrimary)
            FileTypeGrid(c, bg)

            Rule(c.divider)
            Text("正文三档", fontSize = 13.sp, color = c.textPrimary)
            Text("主文字 textPrimary  ${c.textPrimary.hex()}  ${fmt(ratio(c.textPrimary, bg))}:1", fontSize = 12.sp, color = c.textPrimary)
            Text("副文字 textSecondary  ${c.textSecondary.hex()}  ${fmt(ratio(c.textSecondary, bg))}:1", fontSize = 12.sp, color = c.textSecondary)
            Text("三级文字 textTertiary  ${c.textTertiary.hex()}  ${fmt(ratio(c.textTertiary, bg))}:1", fontSize = 12.sp, color = c.textTertiary)
        }
    }

    @Composable
    private fun Rule(color: Color) {
        HorizontalDivider(thickness = 1.dp, color = color)
    }

    @Composable
    private fun SwatchRow(bg: Color, name: String, color: Color, need: Double?) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(width = 56.dp, height = 14.dp).background(color, RoundedCornerShape(2.dp)))
            Text(
                "  $name  ${color.hex()}  ${fmt(ratio(color, bg))}:1" + (need?.let { "  (需 $it:1)" } ?: ""),
                fontSize = 11.sp,
                color = MaterialTheme.appColors.textSecondary
            )
        }
    }

    @Composable
    private fun SelectedSample(c: AppColors) {
        Row(Modifier.fillMaxWidth()) {
            // 2dp accent 指示条 —— 状态语义的真正承载者
            Box(Modifier.width(2.dp).height(30.dp).background(c.selectedIndicator))
            Box(
                Modifier.height(30.dp).width(230.dp).background(c.selectedContainer),
                contentAlignment = Alignment.CenterStart
            ) {
                Text(
                    "  合同.pdf  ",
                    fontSize = 13.sp,
                    color = c.textPrimary
                )
            }
            Text(
                "  正文 ${fmt(ratio(c.textPrimary, c.selectedContainer))}:1 / 指示条 ${fmt(ratio(c.selectedIndicator, c.selectedContainer))}:1",
                fontSize = 11.sp,
                color = c.textSecondary
            )
        }
    }

    @Composable
    private fun BookmarkSample(c: AppColors) {
        Column(Modifier.fillMaxWidth().background(c.surfaceContainer, RoundedCornerShape(8.dp)).padding(12.dp)) {
            Text("最近书签 · bookmarkTitle", fontSize = 14.sp, color = c.bookmarkTitle)
            Text(
                "/storage/emulated/0/Download  ${c.bookmarkTitle.hex()} ${fmt(ratio(c.bookmarkTitle, c.surfaceContainer))}:1",
                fontSize = 11.sp,
                color = c.bookmarkSubtitle
            )
        }
    }

    @Composable
    private fun FileTypeGrid(c: AppColors, bg: Color) {
        val ft = c.fileTypeColors
        val items = listOf(
            "apk" to ft.apk, "zip" to ft.archive, "png" to ft.image, "mp4" to ft.video,
            "mp3" to ft.audio, "pdf" to ft.pdf, "txt" to ft.text, "kt" to ft.code,
            "sh" to ft.shell, "?" to ft.unknown
        )
        items.chunked(5).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                row.forEach { (n, col) ->
                    Column(Modifier.width(72.dp)) {
                        Box(Modifier.size(width = 72.dp, height = 12.dp).background(col, RoundedCornerShape(2.dp)))
                        Text(
                            "$n ${col.hex()}",
                            fontSize = 9.sp,
                            color = c.textTertiary
                        )
                        Text(
                            "${fmt(ratio(col, bg))}:1",
                            fontSize = 9.sp,
                            color = c.textTertiary
                        )
                    }
                }
            }
        }
    }

    // ─────────────────────────── 颜色数学（与 ContrastTest 同一公式） ───────────────────────────

    private fun luminance(c: Color): Double {
        fun linear(v: Float): Double {
            val d = v.toDouble()
            return if (d <= 0.03928) d / 12.92 else ((d + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * linear(c.red) + 0.7152 * linear(c.green) + 0.0722 * linear(c.blue)
    }

    private fun ratio(fg: Color, bg: Color): Double {
        val a = luminance(fg)
        val b = luminance(bg)
        return (maxOf(a, b) + 0.05) / (minOf(a, b) + 0.05)
    }

    private fun fmt(v: Double): String = String.format(java.util.Locale.ROOT, "%.2f", v)

    private fun Color.hex(): String {
        val r = Math.round(red * 255f).coerceIn(0, 255)
        val g = Math.round(green * 255f).coerceIn(0, 255)
        val b = Math.round(blue * 255f).coerceIn(0, 255)
        return String.format(java.util.Locale.ROOT, "#%02X%02X%02X", r, g, b)
    }
}
