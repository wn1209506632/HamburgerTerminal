package com.tencent.weishi.ui.theme

import androidx.compose.ui.graphics.Color
import com.tencent.weishi.designsystem.MtBookmarkSubtitle
import com.tencent.weishi.designsystem.MtBookmarkTitle
import com.tencent.weishi.designsystem.MtDarkFileTypeColors
import com.tencent.weishi.designsystem.MtDivider
import com.tencent.weishi.designsystem.MtFolderAccent
import com.tencent.weishi.designsystem.MtInactivePaneTint
import com.tencent.weishi.designsystem.MtLightBackground
import com.tencent.weishi.designsystem.MtLightBookmarkSubtitle
import com.tencent.weishi.designsystem.MtLightBookmarkTitle
import com.tencent.weishi.designsystem.MtLightDivider
import com.tencent.weishi.designsystem.MtLightFileTypeColors
import com.tencent.weishi.designsystem.MtLightFolderAccent
import com.tencent.weishi.designsystem.MtLightInactivePaneTint
import com.tencent.weishi.designsystem.MtLightOnSurface
import com.tencent.weishi.designsystem.MtLightOutline
import com.tencent.weishi.designsystem.MtLightSecondary
import com.tencent.weishi.designsystem.MtLightSurfaceVariant
import com.tencent.weishi.designsystem.MtLightSelectedOverlay
import com.tencent.weishi.designsystem.MtLightTextTertiary
import com.tencent.weishi.designsystem.MtOutline
import com.tencent.weishi.designsystem.MtPaneBackground
import com.tencent.weishi.designsystem.MtSelectedOverlay
import com.tencent.weishi.designsystem.MtSurfaceContainer
import com.tencent.weishi.designsystem.MtTextPrimary
import com.tencent.weishi.designsystem.MtTextSecondary
import com.tencent.weishi.designsystem.MtTextTertiary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.math.pow

/**
 * WCAG 2.2 AA 对比度审计（P0 安全网，对应审计报告 §3.3 / QA-5）。
 *
 * 设计口径（三条，缺一条这套测试就会退化成橡皮章）：
 *
 * 1. **阈值写死常量**：4.5（正文 WCAG 1.4.3）/ 3.0（控件与状态 WCAG 1.4.11）。
 *    绝不从令牌本值反推阈值 —— 否则改色值的时候阈值跟着漂，永远绿。
 * 2. **分两类断言**：
 *    - PASS 条目：必须 ≥ 阈值。低于就红 → 防回归。
 *    - DEBT 条目（当前实测不达标、已知债务）：必须 **仍然 < 阈值**。
 *      哪天有人把它改好了，这条会红，逼着把该条从债务清单升级成 PASS 断言。
 *      这样「修好」和「改坏」都会让 CI 红，债务表不会烂在原地。
 * 3. **审计快照**：每条带一个 auditRatio（来自 audit-h2/evidence/contrast.csv 的实测值），
 *    重算结果与快照差超过 0.05 就红 → 任何人动令牌色值都必须重测并更新快照。
 *
 * 取值来源分两种，注释里标清楚：
 * - 令牌：直接 import Color.kt 的 Mt* 常量（改令牌本值会立刻反映）；
 * - 部署值：FileTypeIcon.kt / MtFilePane.kt / BottomRecentBookmarksSheet.kt 里**仍未接线**的
 *   Color(0x…) 字面量。这些只能按字面量锁定 —— 它们正是 §3.2「令牌被绕过」的实测证据。
 *
 * P2-a 之后的状态：
 * - FileTypeIcon.kt 已接线到 LocalFileTypeColors → 文件类型图标改按**令牌值**断言；
 * - 书签面板仍未接线 → 部署值继续按硬编码断言（DEBT），同时把新令牌单独断言（PASS），
 *   这样「令牌好不好」与「界面用没用上」是两件事，不会互相掩盖。
 *
 * 纯 JVM：只做颜色通道算术，不碰 Android 框架、不落盘（除生成报告）。
 */
class ContrastTest {

    // ─────────────────────────── 阈值（写死，不许引用令牌） ───────────────────────────

    private companion object {
        /** WCAG 1.4.3 正文对比度 */
        const val AA_TEXT = 4.5

        /** WCAG 1.4.11 非文本对比度（控件边界、状态指示） */
        const val AA_UI = 3.0

        /** 审计快照的允许误差：CSV 里是两位小数，重算允许 0.05 的舍入差 */
        const val SNAPSHOT_TOLERANCE = 0.05

        /** 债务清单容量：删条目也必须改这个数，防止「删掉不达标的条目让它变绿」 */
        const val PAIR_COUNT = 36
    }

    private enum class Verdict { PASS, DEBT }

    private data class Pair(
        val id: String,
        val fg: Color,
        val bg: Color,
        val minRatio: Double,
        val auditRatio: Double,
        val verdict: Verdict,
        val source: String,
    )

    // ─────────────────────────── 颜色工具 ───────────────────────────

    /** WCAG 相对亮度：sRGB 通道先线性化，再按 Rec.709 权重加权 */
    private fun luminance(c: Color): Double {
        fun linear(v: Float): Double {
            val d = v.toDouble()
            return if (d <= 0.03928) d / 12.92 else ((d + 0.055) / 1.055).pow(2.4)
        }
        return 0.2126 * linear(c.red) + 0.7152 * linear(c.green) + 0.0722 * linear(c.blue)
    }

    /** WCAG 对比度：(L亮 + 0.05) / (L暗 + 0.05) */
    private fun ratio(fg: Color, bg: Color): Double {
        val a = luminance(fg)
        val b = luminance(bg)
        val hi = maxOf(a, b)
        val lo = minOf(a, b)
        return (hi + 0.05) / (lo + 0.05)
    }

    /** alpha 合成：界面里 `accent.copy(alpha = 0.18f)` 铺在背景上的真实结果 */
    private fun overlay(bg: Color, top: Color, alpha: Float): Color = Color(
        red = top.red * alpha + bg.red * (1f - alpha),
        green = top.green * alpha + bg.green * (1f - alpha),
        blue = top.blue * alpha + bg.blue * (1f - alpha),
        alpha = 1f,
    )

    private fun hex(v: Long): Color = Color(v)

    // ─────────────────── 被测色对（36 组 = 审计 §3.3 的 30 组 + P2-a 新增 6 组） ───────────────────
    //
    // P2-a 变更说明（每条都写清"这是部署值还是令牌值"）：
    //  · divider / outline ×4：令牌值已改，界面直接读令牌 → 部署值随之改变，DEBT 升 PASS；
    //  · selected ×2：旧的"accent 18%/15% 透明叠加"从未达标（1.44 / 1.25），
    //    现改为实色容器（#2C3E5C / #D6E2F9）。容器对画布仍只有 1.52 / 1.15 —— 它不再承担
    //    3:1 边界职责，改由「正文可读 4.5:1」+「accent 指示条 3:1」两条断言承担（见下 4 条）；
    //  · 文件类型图标 ×10：FileTypeIcon 已接线到 LocalFileTypeColors，
    //    浅色主题下的部署值就是 MtLightFileTypeColors.*（不再是深色一套），全部 ≥ 4.26:1；
    //  · 书签面板：令牌已新增（MtBookmarkTitle / MtBookmarkSubtitle），调用点仍写死旧值 →
    //    令牌断言 PASS、部署值断言继续 DEBT，P2-b 换掉硬编码时那条会红、逼着升级。

    private val pairs: List<Pair> = listOf(
        // —— 深色主题正文 ——
        Pair("body_text_dark", MtTextPrimary, MtPaneBackground, AA_TEXT, 11.34, Verdict.PASS, "Color.kt MtTextPrimary/MtPaneBackground"),
        Pair("secondary_text_dark", MtTextSecondary, MtPaneBackground, AA_TEXT, 7.37, Verdict.PASS, "Color.kt MtTextSecondary"),
        Pair("tertiary_text_dark", MtTextTertiary, MtPaneBackground, AA_TEXT, 5.81, Verdict.PASS, "Color.kt MtTextTertiary"),
        // —— 浅色主题正文 ——
        Pair("body_text_light", MtLightOnSurface, MtLightBackground, AA_TEXT, 12.12, Verdict.PASS, "Color.kt MtLightOnSurface/MtLightBackground"),
        Pair("secondary_text_light", MtLightSecondary, MtLightBackground, AA_TEXT, 5.73, Verdict.PASS, "Color.kt MtLightSecondary"),
        // 11sp 三级文字用它 → 不达标（审计 §3.3 第 4 行）；P2-a 未改，留给 P2-b 调字号或提色
        Pair("tertiary_text_light", MtLightTextTertiary, MtLightBackground, AA_TEXT, 4.26, Verdict.DEBT, "Color.kt MtLightTextTertiary"),
        // —— 强调色 ——
        Pair("accent_dark", MtFolderAccent, MtPaneBackground, AA_TEXT, 7.79, Verdict.PASS, "Color.kt MtFolderAccent"),
        Pair("accent_light", MtLightFolderAccent, MtLightBackground, AA_TEXT, 6.01, Verdict.PASS, "Color.kt MtLightFolderAccent"),
        // —— 结构线（1.4.11 要求 3:1；P2-a 已修） ——
        Pair("divider_dark", MtDivider, MtPaneBackground, AA_UI, 3.36, Verdict.PASS, "Color.kt MtDivider（P2-a #6C7086）"),
        Pair("divider_light", MtLightDivider, MtLightBackground, AA_UI, 3.31, Verdict.PASS, "Color.kt MtLightDivider（P2-a #7E8494）"),
        Pair("outline_dark", MtOutline, MtPaneBackground, AA_UI, 3.36, Verdict.PASS, "Color.kt MtOutline（P2-a #6C7086）"),
        Pair("outline_light", MtLightOutline, MtLightBackground, AA_UI, 3.31, Verdict.PASS, "Color.kt MtLightOutline（P2-a #7E8494）"),
        // —— 选中行：容器可读性 + 状态指示条（P2-a 改为实色方案） ——
        Pair("selected_row_dark", MtTextPrimary, MtSelectedOverlay, AA_TEXT, 7.44, Verdict.PASS, "MtFilePane.kt:155 MtSelectedOverlay（P2-a 实色 #2C3E5C）"),
        Pair("selected_row_light", MtLightOnSurface, MtLightSelectedOverlay, AA_TEXT, 10.51, Verdict.PASS, "MtFilePane.kt:155 MtLightSelectedOverlay（P2-a 实色 #D6E2F9）"),
        Pair("selected_indicator_dark", MtFolderAccent, MtSelectedOverlay, AA_UI, 5.11, Verdict.PASS, "选中行 2dp accent 左条 vs 选中容器"),
        Pair("selected_indicator_light", MtLightFolderAccent, MtLightSelectedOverlay, AA_UI, 5.21, Verdict.PASS, "选中行 2dp accent 左条 vs 选中容器"),
        // —— 按压 / 非活动栏（P2-a 未改调用点，P2-b 用 MtInactivePaneTint 替换） ——
        Pair("pressed_row_dark", hex(0xFF353748), MtPaneBackground, AA_UI, 1.40, Verdict.DEBT, "MtFilePane.kt:311 硬编码按压层"),
        Pair("inactive_pane_dark", hex(0xFF1A1A1A), MtPaneBackground, AA_UI, 1.06, Verdict.DEBT, "MtFilePane.kt:203 硬编码 #1A1A1A"),
        Pair("inactive_pane_light", hex(0xFFD0D0D0), MtLightBackground, AA_UI, 1.36, Verdict.DEBT, "MtFilePane.kt:205 硬编码 #D0D0D0"),
        // —— 书签面板（BottomSheet）：部署值仍是硬编码 ——
        Pair("sheet_title_hardcoded", hex(0xFF1A1A1A), MtSurfaceContainer, AA_TEXT, 1.14, Verdict.DEBT, "BottomRecentBookmarksSheet.kt:114 仍硬编码（P2-b 换 MtBookmarkTitle）"),
        Pair("sheet_subtitle", hex(0xFF5A5D72), MtSurfaceContainer, AA_TEXT, 2.36, Verdict.DEBT, "BottomRecentBookmarksSheet.kt:119 仍硬编码（P2-b 换 MtBookmarkSubtitle）"),
        Pair("sheet_divider", overlay(MtSurfaceContainer, hex(0xFF000000), 0x11 / 255f), MtSurfaceContainer, AA_UI, 1.07, Verdict.DEBT, "BottomRecentBookmarksSheet.kt:159 0x11000000"),
        // —— 书签面板：P2-a 新增的令牌本身（调用点接线留 P2-b） ——
        Pair("bookmark_title_token", MtBookmarkTitle, MtSurfaceContainer, AA_TEXT, 10.58, Verdict.PASS, "Color.kt MtBookmarkTitle（= MtTextPrimary）"),
        Pair("bookmark_subtitle_token", MtBookmarkSubtitle, MtSurfaceContainer, AA_TEXT, 6.87, Verdict.PASS, "Color.kt MtBookmarkSubtitle（= MtTextSecondary）"),
        // 浅色侧必须另有令牌：深色正文色铺浅色 sheet 只有 1.28:1，复用就等于把缺陷搬到另一边
        Pair("bookmark_title_token_light", MtLightBookmarkTitle, MtLightSurfaceVariant, AA_TEXT, 11.27, Verdict.PASS, "Color.kt MtLightBookmarkTitle（= MtLightOnSurface）"),
        Pair("bookmark_subtitle_token_light", MtLightBookmarkSubtitle, MtLightSurfaceVariant, AA_TEXT, 5.32, Verdict.PASS, "Color.kt MtLightBookmarkSubtitle（= MtLightSecondary）"),
        // —— 文件类型图标（浅色主题）：P2-a 已接线，部署值 = MtLightFileTypeColors ——
        Pair("filetype_icon_apk_light", MtLightFileTypeColors.apk, MtLightBackground, AA_UI, 4.53, Verdict.PASS, "FileTypeIcon.kt palette.apk → MtLightFileTypeColors.apk"),
        Pair("filetype_icon_archive_light", MtLightFileTypeColors.archive, MtLightBackground, AA_UI, 5.11, Verdict.PASS, "FileTypeIcon.kt palette.archive"),
        Pair("filetype_icon_image_light", MtLightFileTypeColors.image, MtLightBackground, AA_UI, 5.25, Verdict.PASS, "FileTypeIcon.kt palette.image"),
        Pair("filetype_icon_video_light", MtLightFileTypeColors.video, MtLightBackground, AA_UI, 6.28, Verdict.PASS, "FileTypeIcon.kt palette.video"),
        Pair("filetype_icon_audio_light", MtLightFileTypeColors.audio, MtLightBackground, AA_UI, 4.84, Verdict.PASS, "FileTypeIcon.kt palette.audio"),
        Pair("filetype_icon_pdf_light", MtLightFileTypeColors.pdf, MtLightBackground, AA_UI, 4.97, Verdict.PASS, "FileTypeIcon.kt palette.pdf"),
        Pair("filetype_icon_text_light", MtLightFileTypeColors.text, MtLightBackground, AA_UI, 5.73, Verdict.PASS, "FileTypeIcon.kt palette.text"),
        Pair("filetype_icon_code_light", MtLightFileTypeColors.code, MtLightBackground, AA_UI, 6.01, Verdict.PASS, "FileTypeIcon.kt palette.code"),
        Pair("filetype_icon_shell_light", MtLightFileTypeColors.shell, MtLightBackground, AA_UI, 6.01, Verdict.PASS, "FileTypeIcon.kt palette.shell"),
        Pair("filetype_icon_unknown_light", MtLightFileTypeColors.unknown, MtLightBackground, AA_UI, 4.26, Verdict.PASS, "FileTypeIcon.kt palette.unknown"),
    )

    // ─────────────────────────── 断言 ───────────────────────────

    @Test
    fun ledgerCoversEveryAuditedPair() {
        assertEquals("色对数量必须与审计 §3.3 一致（删条目会静默降低门槛）", PAIR_COUNT, pairs.size)
        assertEquals("id 不能重复", pairs.size, pairs.map { it.id }.toSet().size)
        // 阈值只允许 4.5 / 3.0 两档，防止有人把某条偷偷放宽到 2.0
        for (p in pairs) {
            assertTrue(
                "${p.id} 的阈值只能是 $AA_TEXT 或 $AA_UI，实际 ${p.minRatio} —— 不许为达标而放宽",
                p.minRatio == AA_TEXT || p.minRatio == AA_UI
            )
        }
    }

    @Test
    fun thresholdsAreHardcodedWcagConstants() {
        // 元断言：这两个数就是 WCAG 2.2 的原文阈值，不能改成从令牌推导
        assertEquals(4.5, AA_TEXT, 0.0)
        assertEquals(3.0, AA_UI, 0.0)
    }

    @Test
    fun wcagFormulaMatchesPublishedReferenceValues() {
        // 公式自检：黑对白必须是 21:1（WCAG 定义的上限），同色必须是 1:1，
        // #767676 对白底是 WCAG 官方举例里「恰好过 AA」的灰（4.54:1）。
        // 这条防的是「公式写错 → 所有断言都在错误的数字上通过」。
        assertEquals(21.0, ratio(hex(0xFFFFFFFF), hex(0xFF000000)), 0.01)
        assertEquals(1.0, ratio(hex(0xFF767676), hex(0xFF767676)), 0.001)
        assertEquals(4.54, ratio(hex(0xFF767676), hex(0xFFFFFFFF)), 0.02)
        assertEquals(4.5, ratio(hex(0xFF777777), hex(0xFFFFFFFF)), 0.05)
    }

    @Test
    fun everyPassingPairMeetsAa() {
        val failures = pairs.filter { it.verdict == Verdict.PASS }.mapNotNull { p ->
            val r = ratio(p.fg, p.bg)
            if (r + 1e-9 < p.minRatio) "${p.id}: ${fmt(r)}:1 < ${p.minRatio}:1（${p.source}）" else null
        }
        assertTrue(
            "以下色对跌破 AA 门槛（改色值前先看审计 §3.3）：\n" + failures.joinToString("\n"),
            failures.isEmpty()
        )
    }

    @Test
    fun knownDebtIsStillDebtAndMustBePromotedWhenFixed() {
        val silentlyFixed = pairs.filter { it.verdict == Verdict.DEBT }.mapNotNull { p ->
            val r = ratio(p.fg, p.bg)
            if (r + 1e-9 >= p.minRatio) {
                "${p.id}: 实测 ${fmt(r)}:1 已达 ${p.minRatio}:1（${p.source}）"
            } else null
        }
        assertTrue(
            "以下债务项已经达标 —— 请把它从 DEBT 改成 PASS（这是好消息，但必须让门槛继续生效）：\n" +
                silentlyFixed.joinToString("\n"),
            silentlyFixed.isEmpty()
        )
    }

    @Test
    fun everyPairStillMatchesAuditSnapshot() {
        // 色值一改，这条就红：说明有人动了令牌或硬编码，必须重测并更新快照
        val drifted = pairs.mapNotNull { p ->
            val r = ratio(p.fg, p.bg)
            if (abs(r - p.auditRatio) > SNAPSHOT_TOLERANCE) {
                "${p.id}: 重算 ${fmt(r)}:1 vs 审计快照 ${p.auditRatio}:1（${p.source}）"
            } else null
        }
        assertTrue(
            "以下色对与 audit-h2/evidence/contrast.csv 的实测值不一致 —— 令牌 / 硬编码被改过，请重测：\n" +
                drifted.joinToString("\n"),
            drifted.isEmpty()
        )
    }

    @Test
    fun lightFileTypeTokensAreAaSafeAndNowWired() {
        // P2-a：FileTypeIcon.painterFor 已改为读 LocalFileTypeColors，
        // 所以这里的令牌值就是浅色主题下的实际渲染色（接线本身由 FileTypeIconWiringTest 验证）。
        val light = MtLightFileTypeColors
        val entries = listOf(
            "apk" to light.apk, "archive" to light.archive, "image" to light.image,
            "video" to light.video, "audio" to light.audio, "pdf" to light.pdf,
            "text" to light.text, "code" to light.code, "shell" to light.shell,
            "unknown" to light.unknown,
        )
        val bad = entries.mapNotNull { (name, c) ->
            val r = ratio(c, MtLightBackground)
            if (r + 1e-9 < AA_UI) "$name: ${fmt(r)}:1" else null
        }
        assertTrue(
            "MtLightFileTypeColors 的令牌本身必须 ≥ ${AA_UI}:1（不达标就该改 Color.kt，不是改断言）：\n" +
                bad.joinToString("\n"),
            bad.isEmpty()
        )
    }

    @Test
    fun darkFileTypeTokensKeepTheirDocumentedReadability() {
        // Color.kt 注释承诺：深色文件类型色落在 #1E1E2E 上均 ≥ 4.5:1
        val dark = MtDarkFileTypeColors
        val entries = listOf(
            "apk" to dark.apk, "archive" to dark.archive, "image" to dark.image,
            "video" to dark.video, "audio" to dark.audio, "pdf" to dark.pdf,
            "text" to dark.text, "code" to dark.code, "shell" to dark.shell,
            "unknown" to dark.unknown,
        )
        val bad = entries.mapNotNull { (name, c) ->
            val r = ratio(c, MtPaneBackground)
            if (r + 1e-9 < AA_TEXT) "$name: ${fmt(r)}:1" else null
        }
        assertTrue("深色文件类型色必须 ≥ $AA_TEXT:1：\n" + bad.joinToString("\n"), bad.isEmpty())
    }

    @Test
    fun inactivePaneTintIsSubtleByDesignNotABoundary() {
        // P2-a 新增 MtInactivePaneTint / MtLightInactivePaneTint 是「微差底色」，不是结构线：
        // 审计 §7.4 明确删掉「整栏压暗」方案（1.06:1 的变暗在视觉上等于抖动），
        // 非活动状态改由「活动栏 2dp accent 顶边 + 栏头加重」表达。
        // 因此这两色**不该**被当成 3:1 边界来验收 —— 如果哪天有人把它调到 3:1，
        // 那说明有人又想把「变暗」当状态指示用，这条会红，逼着回来改设计。
        val dark = ratio(MtInactivePaneTint, MtPaneBackground)
        val light = ratio(MtLightInactivePaneTint, MtLightBackground)
        assertTrue(
            "非活动栏底色必须保持微差（< ${AA_UI}:1），状态指示交给 accent 边条；" +
                "实测 dark=${fmt(dark)}:1 light=${fmt(light)}:1",
            dark + 1e-9 < AA_UI && light + 1e-9 < AA_UI
        )
    }

    @Test
    fun auditReportIsWrittenForCiArtifacts() {
        val outDir = File(System.getProperty("contrast.outDir") ?: "build/reports").apply { mkdirs() }
        val md = File(outDir, "contrast-report.md")
        val csv = File(outDir, "contrast-report.csv")

        val rows = pairs.map { p ->
            Row(p, ratio(p.fg, p.bg))
        }
        md.writeText(buildMarkdown(rows), Charsets.UTF_8)
        csv.writeText(buildCsv(rows), Charsets.UTF_8)

        assertTrue("报告必须落盘: ${md.absolutePath}", md.isFile && md.length() > 0)
        assertTrue("CSV 必须落盘: ${csv.absolutePath}", csv.isFile && csv.length() > 0)
        val text = md.readText(Charsets.UTF_8)
        assertTrue("报告必须含表头", text.contains("| 色对 |"))
        assertTrue("报告必须含总结行", text.contains("PASS"))
        assertFalse("报告不能是空模板", text.contains("TODO"))
        println("[contrast] report: ${md.absolutePath}")
        println("[contrast] csv:    ${csv.absolutePath}")
        println("[contrast] ${summary(rows)}")
    }

    // ─────────────────────────── 报告生成 ───────────────────────────

    private data class Row(val p: Pair, val r: Double)

    private fun fmt(v: Double): String = String.format(java.util.Locale.ROOT, "%.2f", v)

    private fun summary(rows: List<Row>): String {
        val pass = rows.count { it.r + 1e-9 >= it.p.minRatio }
        return "PASS=$pass DEBT=${rows.size - pass} TOTAL=${rows.size}"
    }

    private fun buildMarkdown(rows: List<Row>): String = buildString {
        val pass = rows.count { it.r + 1e-9 >= it.p.minRatio }
        appendLine("# WCAG 2.2 AA 对比度审计（自动生成，勿手改）")
        appendLine()
        appendLine("- 生成者：`ContrastTest`（`./gradlew :app:testDebugUnitTest`）")
        appendLine("- 阈值：正文 ${AA_TEXT}:1（WCAG 1.4.3）/ 控件与状态 ${AA_UI}:1（WCAG 1.4.11）")
        appendLine("- 结果：**PASS=$pass / DEBT=${rows.size - pass} / TOTAL=${rows.size}**")
        appendLine("- DEBT = 已实测不达标、登记在债务清单里；修好后 `knownDebtIsStillDebtAndMustBePromotedWhenFixed` 会红，逼着升级断言")
        appendLine()
        appendLine("| 色对 | 前景 | 背景 | 实测 | 阈值 | 判决 | 取值来源 |")
        appendLine("|---|---|---|---:|---:|---|---|")
        for (row in rows) {
            val p = row.p
            val verdict = if (row.r + 1e-9 >= p.minRatio) (if (p.verdict == Verdict.DEBT) "✅ 已修好（待升级）" else "✅ PASS") else "❌ DEBT"
            appendLine("| ${p.id} | ${hexOf(p.fg)} | ${hexOf(p.bg)} | ${fmt(row.r)}:1 | ${p.minRatio}:1 | $verdict | ${p.source} |")
        }
    }

    private fun buildCsv(rows: List<Row>): String = buildString {
        appendLine("element,foreground,background,measured_ratio,required_ratio,audit_ratio,verdict,source")
        for (row in rows) {
            val p = row.p
            val v = if (row.r + 1e-9 >= p.minRatio) "PASS" else "FAIL"
            appendLine("${p.id},${hexOf(p.fg)},${hexOf(p.bg)},${fmt(row.r)},${p.minRatio},${p.auditRatio},$v,${p.source}")
        }
    }

    private fun hexOf(c: Color): String {
        val r = Math.round(c.red * 255f).coerceIn(0, 255)
        val g = Math.round(c.green * 255f).coerceIn(0, 255)
        val b = Math.round(c.blue * 255f).coerceIn(0, 255)
        return String.format(java.util.Locale.ROOT, "#%02X%02X%02X", r, g, b)
    }
}
