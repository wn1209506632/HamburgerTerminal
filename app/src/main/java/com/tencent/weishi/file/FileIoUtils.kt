package com.tencent.weishi.file

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object FileIoUtils {

    private val sizeUnits = arrayOf("B", "KB", "MB", "GB", "TB")
    private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
    private val mtListTimeFormat = SimpleDateFormat("yy-MM-dd HH:mm", Locale.getDefault())

    /**
     * 目录优先、不区分大小写按名称排序。
     */
    fun listSorted(dir: File): List<File> {
        val list = dir.listFiles() ?: return emptyList()
        return list.sortedWith(
            compareBy<File> { !it.isDirectory }
                .thenBy { it.name.lowercase(Locale.getDefault()) }
        )
    }

    fun formatSize(length: Long): String {
        if (length <= 0) return if (length == 0L) "0 B" else ""
        var value = length.toDouble()
        var unit = 0
        while (value >= 1024 && unit < sizeUnits.lastIndex) {
            value /= 1024
            unit++
        }
        return if (unit == 0) "${length.toInt()} ${sizeUnits[unit]}"
        else String.format(Locale.getDefault(), "%.2f %s", value, sizeUnits[unit])
    }

    /** 列表用：MB 及以上保留两位小数，如 213.14 MB */
    fun formatListSize(bytes: Long, isDirectory: Boolean): String {
        if (isDirectory) return ""
        if (bytes <= 0L) return if (bytes == 0L) "0 B" else ""
        var value = bytes.toDouble()
        var unit = 0
        while (value >= 1024 && unit < sizeUnits.lastIndex) {
            value /= 1024
            unit++
        }
        return if (unit == 0) "${bytes} B"
        else String.format(Locale.getDefault(), "%.2f %s", value, sizeUnits[unit])
    }

    fun formatDisplayTime(epochMs: Long): String {
        if (epochMs <= 0L) return "--"
        return mtListTimeFormat.format(Date(epochMs))
    }

    fun formatTime(file: File): String {
        val t = if (file.isFile) file.lastModified() else file.lastModified()
        return timeFormat.format(Date(t))
    }

    /**
     * 递归复制文件或目录。
     */
    fun copyRecursive(src: File, dstParent: File): Boolean {
        return try {
            val target = File(dstParent, src.name)
            if (src.isDirectory) {
                if (!target.mkdirs() && !target.isDirectory) return false
                val children = src.listFiles() ?: return true
                for (child in children) {
                    if (!copyRecursive(child, target)) return false
                }
            } else {
                if (!dstParent.exists() && !dstParent.mkdirs()) return false
                FileInputStream(src).use { input ->
                    FileOutputStream(target).use { output ->
                        input.copyTo(output)
                    }
                }
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * 递归删除目录。
     */
    fun deleteRecursive(file: File): Boolean {
        return try {
            if (file.isDirectory) {
                file.listFiles()?.forEach { deleteRecursive(it) }
            }
            file.delete()
        } catch (_: Exception) {
            false
        }
    }

    /**
     * 剪切：复制到目标后删除源（同源分区上仍为复制+删除）。
     */
    fun moveRecursive(src: File, dstParent: File): Boolean {
        val ok = copyRecursive(src, dstParent)
        if (!ok) return false
        return deleteRecursive(src)
    }
}
