package com.tencent.weishi.file

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.graphics.painter.Painter
import com.tencent.weishi.R

/**
 * 判断文件名是否为 APK（含浏览器下载追加序号后缀，如 .apk.1）。
 */
fun isApkFileName(name: String): Boolean {
    val lower = name.lowercase()
    return lower.endsWith(".apk") ||
        Regex("""\.apk\.\d+$""").containsMatchIn(lower)
}

/**
 * 按扩展名返回类型着色（Catppuccin 风格配色）。
 */
object FileTypeIcon {

    @Composable
    fun painterFor(entry: ListedItem): Pair<Painter, Color?> {
        if (entry.isDirectory) {
            return painterResource(R.drawable.ic_item_folder) to null
        }
        val ext = entry.file.extension.lowercase()
        val name = entry.file.name
        val base = painterResource(R.drawable.ic_item_file)
        val tint: Color = when {
            // 安装包 — 绿色（含 .apk.1 等后缀）
            isApkFileName(name) -> Color(0xFFA6E3A1)
            else -> when (ext) {
                // 压缩包 — 橙色
                "zip", "rar", "7z", "tar", "gz", "bz2", "xz" -> Color(0xFFFAB387)
                // 图片 — 天蓝
                "jpg", "jpeg", "png", "gif", "webp", "bmp" -> Color(0xFF89DCEB)
                // 视频 — 紫红
                "mp4", "mkv", "avi", "mov", "webm" -> Color(0xFFCBA6F7)
                // 音频 — 青绿
                "mp3", "flac", "wav", "aac", "ogg", "m4a" -> Color(0xFF94E2D5)
                // PDF — 红
                "pdf" -> Color(0xFFF38BA8)
                // 文本 — 灰蓝
                "txt", "log", "md", "csv" -> Color(0xFFA6ADC8)
                // Shell — 强调蓝
                "sh", "bash" -> Color(0xFF89B4FA)
                // 代码 — 亮蓝
                "xml", "json", "kt", "java", "c", "cpp", "h", "py", "go", "rs" -> Color(0xFF74C7EC)
                // 默认 — 暗灰
                else -> Color(0xFF6C7086)
            }
        }
        return base to tint
    }
}
