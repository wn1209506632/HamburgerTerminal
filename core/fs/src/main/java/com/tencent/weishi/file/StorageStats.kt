package com.tencent.weishi.file

import android.os.Environment
import android.os.StatFs
import java.util.Locale

object StorageStats {

    data class VolumeSpace(val used: Long, val total: Long, val avail: Long) {
        val ratio: Float
            get() = if (total <= 0L) 0f else (used.toFloat() / total.toFloat()).coerceIn(0f, 1f)
    }

    fun internalVolume(): VolumeSpace? = volumeForPath(Environment.getExternalStorageDirectory()?.path)

    fun rootVolume(): VolumeSpace? = volumeForPath("/")

    private fun volumeForPath(path: String?): VolumeSpace? {
        if (path.isNullOrEmpty()) return null
        return try {
            val stat = StatFs(path)
            val blockSize = stat.blockSizeLong
            val total = stat.blockCountLong * blockSize
            val avail = stat.availableBlocksLong * blockSize
            val used = (total - avail).coerceAtLeast(0L)
            VolumeSpace(used = used, total = total, avail = avail.coerceAtLeast(0L))
        } catch (_: Exception) {
            null
        }
    }

    /** 与 MT 侧栏一致：「已用，可用」 */
    fun formatUsedAvail(used: Long, avail: Long): String =
        "${formatBytes(used)}已用，${formatBytes(avail)}可用"

    fun formatUsedTotal(): String {
        return try {
            val dir = Environment.getExternalStorageDirectory() ?: return ""
            val stat = StatFs(dir.path)
            val blockSize = stat.blockSizeLong
            val total = stat.blockCountLong * blockSize
            val avail = stat.availableBlocksLong * blockSize
            val used = total - avail
            "${formatBytes(used)}/${formatBytes(total)}"
        } catch (_: Exception) {
            ""
        }
    }

    fun formatBytes(bytes: Long): String {
        if (bytes <= 0) return "0"
        val kb = 1024.0
        val mb = kb * 1024
        val gb = mb * 1024
        return when {
            bytes >= gb -> String.format(Locale.getDefault(), "%.2f GB", bytes / gb)
            bytes >= mb -> String.format(Locale.getDefault(), "%.2f MB", bytes / mb)
            bytes >= kb -> String.format(Locale.getDefault(), "%.1f KB", bytes / kb)
            else -> "$bytes B"
        }
    }
}
