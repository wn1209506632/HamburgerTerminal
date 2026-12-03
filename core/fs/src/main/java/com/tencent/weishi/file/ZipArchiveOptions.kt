package com.tencent.weishi.file

/**
 * ZIP 压缩级别（MT 规格 §4：最好 / 更好 / 好 / 标准 / 快 / 最快 / 存储，另有 APK 模式）。
 *
 * [deflateLevel] 直接对应 `ZipArchiveOutputStream.setLevel()`：
 * 0 = 存储（不压缩），1 = 最快，3 = 快，5 = 标准，7 = 好，8 = 更好，9 = 最好。
 * [APK_AUTO] 不是一个固定数值：它按条目后缀逐条判定（已压缩格式 0，其余 6）。
 */
enum class ZipCompressLevel(val deflateLevel: Int) {
    BEST(9),
    BETTER(8),
    GOOD(7),
    NORMAL(5),
    FAST(3),
    FASTEST(1),
    STORE(0),
    APK_AUTO(-1);

    /** 该级别下所有条目都按 STORED 写入（不压缩）。 */
    val forceStored: Boolean get() = this == STORE
}

/**
 * 向已有 ZIP 添加文件时的更新方式（MT 规格 §4：全部替换 / 更新替换 / 全部跳过）。
 *
 * 「更新替换」按修改日期比较：新文件更晚才覆盖，旧文件保留旧内容。
 * 日期相同按「不覆盖」处理 —— MT 的手册语义是「新的才覆盖」。
 */
enum class ZipUpdateMode {
    REPLACE_ALL,
    UPDATE_NEWER,
    SKIP_ALL;

    /** 是否用 [incomingMtimeMs] 的源文件覆盖已存在的条目（[existingMtimeMs] 为 null 表示不存在）。 */
    fun shouldWrite(incomingMtimeMs: Long, existingMtimeMs: Long?): Boolean = when (this) {
        REPLACE_ALL -> true
        SKIP_ALL -> existingMtimeMs == null
        UPDATE_NEWER -> existingMtimeMs == null || incomingMtimeMs > existingMtimeMs
    }
}

/** 一次「添加到 ZIP」的结果计数，用于 UI 提示与验收核对。 */
data class ZipAddStats(val added: Int, val replaced: Int, val skipped: Int)

/** ZIP 内重命名的校验结果。 */
sealed class ZipRenameValidation {
    data class Ok(val path: String) : ZipRenameValidation()
    data class Invalid(val reason: ZipRenameError) : ZipRenameValidation()
}

/** 重命名非法原因（UI 层映射成 strings.xml 文案）。 */
enum class ZipRenameError {
    /** 空 / 全是斜杠 */
    EMPTY,

    /** 以 `/` 结尾（目录条目不允许手写尾斜杠） */
    TRAILING_SLASH,

    /** 含 `.` / `..` 段（越界或歧义） */
    PARENT_REF,

    /** 文件名段非法（含 NUL 等控制字符） */
    ILLEGAL_CHAR
}

/**
 * ZIP 条目策略：压缩级别判定 + 内部路径规范化 / 重命名校验。
 *
 * 全部是纯函数（无 Android 依赖），:app 的 JVM 单测直接调用。
 */
object ZipEntryPolicy {

    /** APK 模式下按 STORED 写入的后缀（已压缩格式，再压也小不了多少）。 */
    val STORED_EXTENSIONS: Set<String> = setOf(
        "png", "jpg", "jpeg", "mp4", "mp3", "zip", "apk", "ogg", "webp", "gif"
    )

    /** APK 模式下未命中 [STORED_EXTENSIONS] 的条目使用的 deflate 级别。 */
    const val APK_DEFLATE_LEVEL = 6

    /** 取后缀（小写，不含点）；无后缀返回空串。 */
    fun extensionOf(entryName: String): String {
        val name = entryName.substringAfterLast('/', entryName)
        val dot = name.lastIndexOf('.')
        if (dot <= 0 || dot == name.length - 1) return ""
        return name.substring(dot + 1).lowercase()
    }

    /** 该条目是否应以 STORED（method 0）写入。 */
    fun isStored(level: ZipCompressLevel, entryName: String): Boolean = when (level) {
        ZipCompressLevel.STORE -> true
        ZipCompressLevel.APK_AUTO -> extensionOf(entryName) in STORED_EXTENSIONS
        else -> false
    }

    /** 该条目应使用的 deflate 级别（仅对 method=DEFLATED 有意义）。 */
    fun deflateLevelFor(level: ZipCompressLevel, entryName: String): Int = when (level) {
        ZipCompressLevel.APK_AUTO ->
            if (extensionOf(entryName) in STORED_EXTENSIONS) 0 else APK_DEFLATE_LEVEL
        else -> level.deflateLevel
    }

    /** 去掉首尾 `/`，`\` 统一成 `/`，折叠连续 `/`。 */
    fun normalizeEntryPath(raw: String): String {
        val unified = raw.replace('\\', '/')
        val parts = unified.split('/').filter { it.isNotEmpty() }
        return parts.joinToString("/")
    }

    /** 条目的父目录（内部路径，不含尾斜杠）；根目录返回空串。 */
    fun parentOf(entryPath: String): String {
        val idx = entryPath.lastIndexOf('/')
        return if (idx <= 0) "" else entryPath.substring(0, idx)
    }

    /** 父目录链：`a/b/c.txt` → [`a`, `a/b`]。 */
    fun parentChain(entryPath: String): List<String> {
        val parent = parentOf(entryPath)
        if (parent.isEmpty()) return emptyList()
        val out = ArrayList<String>()
        var acc = ""
        for (seg in parent.split('/')) {
            acc = if (acc.isEmpty()) seg else "$acc/$seg"
            out.add(acc)
        }
        return out
    }

    /**
     * 校验 ZIP 内重命名输入。
     *
     * 规则（MT §4：改的是完整内部路径名，可跨目录）：
     * - 不得为空；
     * - 不得以 `/` 结尾；
     * - 不得出现 `..`（`..` 段一律拒，不做「解析后再判」的宽松处理）；
     * - `.` 段同样拒绝（`a/./b` 与 `a/b` 歧义）。
     */
    fun validateRename(raw: String): ZipRenameValidation {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ZipRenameValidation.Invalid(ZipRenameError.EMPTY)
        val unified = trimmed.replace('\\', '/')
        if (unified.any { it.code < 0x20 }) {
            return ZipRenameValidation.Invalid(ZipRenameError.ILLEGAL_CHAR)
        }
        val segs = unified.split('/').filter { it.isNotEmpty() }
        if (segs.isEmpty()) return ZipRenameValidation.Invalid(ZipRenameError.EMPTY)
        if (unified.endsWith("/")) {
            return ZipRenameValidation.Invalid(ZipRenameError.TRAILING_SLASH)
        }
        if (segs.any { it == ".." || it == "." }) {
            return ZipRenameValidation.Invalid(ZipRenameError.PARENT_REF)
        }
        return ZipRenameValidation.Ok(segs.joinToString("/"))
    }
}
