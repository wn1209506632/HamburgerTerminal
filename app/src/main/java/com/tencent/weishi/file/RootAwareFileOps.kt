package com.tencent.weishi.file

import com.tencent.weishi.core.root.RootShell
import java.io.File

/**
 * 文件操作工具：先尝试普通 Java API，失败时自动使用 ROOT
 * 不再判断是否需要 ROOT，直接尝试两种方式
 */
object RootAwareFileOps {

    fun mkdir(parent: File, name: String): Boolean {
        return try {
            val f = File(parent, name)
            if (f.exists()) return false
            if (f.mkdirs() || f.mkdir()) return true
            RootShell.mkdir(f.absolutePath)
        } catch (_: Exception) {
            false
        }
    }

    fun rename(from: File, toName: String): Boolean {
        return try {
            val parent = from.parentFile ?: return false
            val dest = File(parent, toName)
            if (from.renameTo(dest)) return true
            val r = RootShell.execSu(
                "mv ${RootShell.shellSingleQuote(from.absolutePath)} ${RootShell.shellSingleQuote(dest.absolutePath)}",
                timeoutMs = 60_000
            )
            r.exitCode == 0
        } catch (_: Exception) {
            false
        }
    }

    fun copyRecursive(src: File, dstParent: File): Boolean {
        return try {
            if (FileIoUtils.copyRecursive(src, dstParent)) return true
            RootShell.copyRecursive(src.absolutePath, dstParent.absolutePath)
        } catch (_: Exception) {
            false
        }
    }

    fun moveRecursive(src: File, dstParent: File): Boolean {
        return try {
            if (FileIoUtils.moveRecursive(src, dstParent)) return true
            RootShell.moveRecursive(src.absolutePath, dstParent.absolutePath)
        } catch (_: Exception) {
            false
        }
    }

    fun deleteRecursive(file: File): Boolean {
        return try {
            if (FileIoUtils.deleteRecursive(file)) return true
            RootShell.deleteRecursive(file.absolutePath)
        } catch (_: Exception) {
            false
        }
    }
}
