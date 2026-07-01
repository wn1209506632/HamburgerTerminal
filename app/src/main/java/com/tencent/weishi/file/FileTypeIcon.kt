package com.tencent.weishi.file

import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.graphics.painter.Painter
import com.tencent.weishi.R

/**
 * 按扩展名返回类型着色（控制体积：共用矢量，靠 tint 区分大类）。
 */
object FileTypeIcon {

    @Composable
    fun painterFor(entry: ListedItem): Pair<Painter, Color?> {
        if (entry.isDirectory) {
            return painterResource(R.drawable.ic_item_folder) to null
        }
        val ext = entry.file.extension.lowercase()
        val base = painterResource(R.drawable.ic_item_file)
        val tint: Color = when (ext) {
            "apk", "apks", "xapk" -> Color(0xFF66BB6A)
            "zip", "rar", "7z", "tar", "gz", "bz2", "xz" -> Color(0xFFFFB74D)
            "jpg", "jpeg", "png", "gif", "webp", "bmp" -> Color(0xFF42A5F5)
            "mp4", "mkv", "avi", "mov", "webm" -> Color(0xFFAB47BC)
            "mp3", "flac", "wav", "aac", "ogg", "m4a" -> Color(0xFF26A69A)
            "pdf" -> Color(0xFFEF5350)
            "txt", "log", "md", "csv" -> Color(0xFF90A4AE)
            "sh", "bash" -> Color(0xFF4EC9B0)
            "xml", "json", "kt", "java", "c", "cpp", "h", "py", "go", "rs" -> Color(0xFF79C3FF)
            else -> Color(0xFFB0BEC5)
        }
        return base to tint
    }
}
