package com.tencent.weishi.file

import java.io.File

/**
 * 外部 Intent 路径白名单。
 *
 * 外部 Intent（VIEW/EDIT/SEND 以及自定义 LOCATE_FILE/OPEN_DIRECTORY）只能把界面带到
 * 「用户可见存储」之下——本应用以 root 读取目录，若放任外部指定路径，等于把 root 的
 * 枚举能力借给任意第三方应用（审计 H-1）。
 *
 * 本对象不依赖 Android API，方便单测与复用。
 */
object ExternalPathGuard {

    /** 顶层禁区：整棵子树一律不可由外部 Intent 进入 */
    private val FORBIDDEN_PREFIXES = listOf(
        "/data",        // 含 /data/adb、/data/data、/data/local/tmp
        "/system",
        "/system_ext",
        "/vendor",
        "/product",
        "/odm",
        "/apex",
        "/proc",
        "/sys",
        "/dev",
        "/root",
        "/sbin",
        "/init",        // /init、/init.rc
        "/metadata",
        "/cust"
    )

    /**
     * 规范化路径；失败返回 null（宁可拒绝，不要放行未规范化的路径）。
     *
     * 先 canonicalPath 解析 `..`/符号链接，再把分隔符统一成 `/`：
     * Android 上本就没有 `\`，行为不变；JVM 单测（Windows）也能得到一致判定。
     * 反斜杠只在规范化之后替换，不可能因此绕过父目录限制。
     */
    fun canonical(path: String?): String? {
        if (path.isNullOrBlank()) return null
        return try {
            File(path).canonicalPath.replace('\\', '/')
        } catch (t: Throwable) {
            null
        }
    }

    private fun underPrefix(path: String, prefix: String): Boolean =
        path == prefix || path.startsWith("$prefix/")

    /** 是否落在禁止区（system / data / proc / sys ...） */
    fun isForbidden(path: String?): Boolean {
        val p = canonical(path) ?: return true
        return FORBIDDEN_PREFIXES.any { underPrefix(p, it) }
    }

    /** 是否落在给定根之一（含根本身） */
    fun isUnder(path: String?, roots: List<File>): Boolean {
        val p = canonical(path) ?: return false
        for (root in roots) {
            val r = canonical(root.absolutePath) ?: continue
            if (r == "/" || r.isEmpty()) continue     // 根目录不作为白名单，避免等于全放行
            if (underPrefix(p, r)) return true
        }
        return false
    }

    /**
     * 外部 Intent 的最终判据：不在禁区，且落在某个允许根之下。
     * [allowedRoots] 为空时一律拒绝（调用方没给白名单 = 不信任）。
     */
    fun isAllowed(path: String?, allowedRoots: List<File>): Boolean {
        if (allowedRoots.isEmpty()) return false
        if (isForbidden(path)) return false
        return isUnder(path, allowedRoots)
    }
}
