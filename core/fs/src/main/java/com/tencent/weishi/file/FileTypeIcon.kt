package com.tencent.weishi.file

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.graphics.painter.Painter
import com.tencent.weishi.core.res.R
import com.tencent.weishi.designsystem.LocalFileTypeColors

/**
 * 按扩展名返回类型着色。
 *
 * ─────────────────────────────────────────────────────────────────────────────
 * P2-a 接线：取色源从「硬编码 10 个十六进制」换成 `LocalFileTypeColors`。
 *
 * 修改前：本文件无条件返回深色（Mocha）一套 —— 浅色主题下 10 个类型里 9 个不达
 * WCAG 1.4.11 的 3:1（apk 1.31:1、audio 1.32:1 …，见审计 §3.3）。
 * `MtLightFileTypeColors` / `LocalFileTypeColors` 早就写好了，但调用点 0 个。
 *
 * 修改后：色值来自主题下发的 [LocalFileTypeColors]，
 * `MiniDualFileTheme(useDarkTheme = false)` 下自动拿到浅色一套（全部 ≥ 4.26:1）。
 *
 * 未包在主题里时也不会崩：[LocalFileTypeColors] 的 `staticCompositionLocalOf` 默认值
 * 本身就是 `MtDarkFileTypeColors` —— 即原来的硬编码深色一套，行为等价
 * （唯一差异：unknown 由 `#6C7086` 变为令牌值 `#9399B2`，对深色画布 5.81:1，更清楚）。
 *
 * 本文件只换了取色源：图标形状 / 尺寸 / 间距 / 调用签名一律未动。
 * ─────────────────────────────────────────────────────────────────────────────
 */
object FileTypeIcon {

    @Composable
    fun painterFor(entry: ListedItem): Pair<Painter, Color?> {
        if (entry.isDirectory) {
            return painterResource(R.drawable.ic_item_folder) to null
        }
        // 当前主题下的文件类型色板；未提供 Local 时默认值 = 深色一套（原有行为）
        val palette = LocalFileTypeColors.current
        val ext = entry.file.extension.lowercase()
        val name = entry.file.name
        val base = painterResource(R.drawable.ic_item_file)
        val tint: Color = when {
            // 安装包 — 绿色（含 .apk.1 等后缀）
            isApkFileName(name) -> palette.apk
            else -> when (ext) {
                // 压缩包 — 橙色
                "zip", "rar", "7z", "tar", "gz", "bz2", "xz" -> palette.archive
                // 图片 — 天蓝
                "jpg", "jpeg", "png", "gif", "webp", "bmp" -> palette.image
                // 视频 — 紫红
                "mp4", "mkv", "avi", "mov", "webm" -> palette.video
                // 音频 — 青绿
                "mp3", "flac", "wav", "aac", "ogg", "m4a" -> palette.audio
                // PDF — 红
                "pdf" -> palette.pdf
                // 文本 — 灰蓝
                "txt", "log", "md", "csv" -> palette.text
                // Shell — 强调蓝
                "sh", "bash" -> palette.shell
                // 代码 — 亮蓝
                "xml", "json", "kt", "java", "c", "cpp", "h", "py", "go", "rs" -> palette.code
                // 默认 — 暗灰
                else -> palette.unknown
            }
        }
        return base to tint
    }
}
