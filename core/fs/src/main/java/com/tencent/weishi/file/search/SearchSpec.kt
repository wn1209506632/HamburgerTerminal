package com.tencent.weishi.file.search

import java.util.Locale

/**
 * ─────────────────────────────────────────────────────────────────────────────
 * 搜索规格（P3-B2b）—— 名字、子目录、大小、内容四维过滤的唯一数据源。
 *
 * 四条语义直接对应 MT 手册 §2：
 *  1. 文件名走 [FileQuery]（`*` / `?` / 首尾隐式补 `*` / `.后缀` / `!` 否定），内核只有这一份；
 *  2. [recursive] 为 false 时只看当前目录一层（MT 默认）；
 *  3. [sizeRange] 非空 → **不返回文件夹**（MT：「指定范围后不返回文件夹」）；
 *  4. [contentKeyword] 非空 → **不返回文件夹**，且只返回内容命中关键字的文件，
 *     [caseSensitive] 决定是否区分大小写。
 *
 * 本类不做 IO：判据在 [hidesDirectories] 与 [accepts] 里，纯函数，可 JVM 单测。
 * ─────────────────────────────────────────────────────────────────────────────
 */
data class SearchSpec(
    /** 文件名表达式（原样交给 [FileQuery.parse]） */
    val pattern: String = "",
    /** 是否递归子目录；MT 默认关闭 */
    val recursive: Boolean = false,
    /** 大小范围；null = 不按大小过滤 */
    val sizeRange: SizeRange? = null,
    /** 内容关键字；空白 = 不按内容过滤 */
    val contentKeyword: String = "",
    /** 内容匹配是否区分大小写 */
    val caseSensitive: Boolean = false,
    /**
     * 是否走 root 通道遍历。
     * 只在「Java 读不到该目录」时才该为 true —— 普通存储走 walkTopDown 快得多。
     */
    val useRoot: Boolean = false
) {

    /** 归一化后的内容关键字（空白视为未指定） */
    val contentFilter: String?
        get() = contentKeyword.trim().ifEmpty { null }

    /** 是否排除了文件夹：大小或内容任一维度生效即排除（MT 规格） */
    val hidesDirectories: Boolean
        get() = (sizeRange != null && !sizeRange.isEmpty) || contentFilter != null

    /**
     * 判据（不含内容读取 —— 那一步要 IO，由引擎做）。
     *
     * @param name 文件名（不含路径）
     * @param isDirectory 是否文件夹
     * @param sizeBytes 文件大小（文件夹传 0）
     */
    fun accepts(name: String, isDirectory: Boolean, sizeBytes: Long, query: FileQuery = FileQuery.parse(pattern)): Boolean {
        if (!query.matches(name)) return false
        if (isDirectory) return !hidesDirectories
        val range = sizeRange
        if (range != null && !range.contains(sizeBytes)) return false
        return true
    }
}

/**
 * 字节区间（闭区间，null = 该侧不限）。
 *
 * 文本语法（面板里可以直接敲，也可以拆成两个数字框）：
 * - `>10M` / `>=10M` / `<1K` / `<=4G`
 * - `1K-10M`
 * - `10M`（单值 = 至少 10M）
 * - 纯数字 = 字节
 *
 * 单位按 1024 进制：B / K(KB) / M(MB) / G(GB)。
 */
data class SizeRange(val minBytes: Long? = null, val maxBytes: Long? = null) {

    val isEmpty: Boolean get() = minBytes == null && maxBytes == null

    fun contains(size: Long): Boolean {
        if (minBytes != null && size < minBytes) return false
        if (maxBytes != null && size > maxBytes) return false
        return true
    }

    companion object {

        /** 单个数字 + 单位 → 字节；非法返回 null */
        fun parseSize(token: String): Long? {
            val t = token.trim().uppercase(Locale.ROOT).replace(" ", "")
            if (t.isEmpty()) return null
            val m = UNIT_PATTERN.find(t) ?: return null
            val number = m.groupValues[1].toDoubleOrNull() ?: return null
            val unit = m.groupValues[2]
            val multiplier = when (unit) {
                "", "B" -> 1L
                "K", "KB" -> 1024L
                "M", "MB" -> 1024L * 1024L
                "G", "GB" -> 1024L * 1024L * 1024L
                else -> return null
            }
            if (number < 0) return null
            val value = number * multiplier
            if (value > Long.MAX_VALUE.toDouble()) return null
            return value.toLong()
        }

        /**
         * 解析一段范围文本。
         * 空串 → 空范围（不过滤）；语法非法 → null（调用方显示错误、不发起搜索）。
         */
        fun parse(text: String): SizeRange? {
            val t = text.trim()
            if (t.isEmpty()) return SizeRange()

            // 范围式：1K-10M
            if (t.contains('-')) {
                val parts = t.split('-', limit = 2)
                val lo = parseSize(parts[0]) ?: return null
                val hi = parseSize(parts.getOrElse(1) { "" }) ?: return null
                if (lo > hi) return SizeRange(hi, lo)
                return SizeRange(lo, hi)
            }

            return when {
                t.startsWith(">=") -> parseSize(t.substring(2))?.let { SizeRange(minBytes = it) }
                t.startsWith(">") -> parseSize(t.substring(1))?.let { SizeRange(minBytes = it + 1) }
                t.startsWith("<=") -> parseSize(t.substring(2))?.let { SizeRange(maxBytes = it) }
                t.startsWith("<") -> parseSize(t.substring(1))?.let { SizeRange(maxBytes = (it - 1).coerceAtLeast(0L)) }
                else -> parseSize(t)?.let { SizeRange(minBytes = it) }
            }
        }

        /**
         * 两个数字框合成一个范围（MT 面板的另一种输入形态）。
         * 任一框填了非法值 → null；两框都空 → 空范围。
         * 单框里也可以直接写 `>10M` / `1K-10M`（用户从别处粘过来）。
         */
        fun parseRange(minText: String, maxText: String): SizeRange? {
            val minT = minText.trim()
            val maxT = maxText.trim()
            if (minT.isEmpty() && maxT.isEmpty()) return SizeRange()

            // 任一框本身就是一个完整范围表达式 → 直接采用
            val composite = when {
                minT.contains('-') || minT.startsWith(">") || minT.startsWith("<") -> minT
                maxT.contains('-') || maxT.startsWith(">") || maxT.startsWith("<") -> maxT
                else -> null
            }
            if (composite != null) {
                val r = parse(composite) ?: return null
                return r
            }

            val lo = if (minT.isEmpty()) null else parseSize(minT) ?: return null
            val hi = if (maxT.isEmpty()) null else parseSize(maxT) ?: return null
            if (lo != null && hi != null && lo > hi) return SizeRange(hi, lo)
            return SizeRange(lo, hi)
        }

        private val UNIT_PATTERN = Regex("^(\\d+(?:\\.\\d+)?)([BKMG]?B?)$")
    }
}

/** 一条命中结果：结果页列表直接用这三样（名字 / 完整路径 / 大小）。 */
data class SearchResult(
    val name: String,
    val path: String,
    val sizeBytes: Long,
    val isDirectory: Boolean,
    val modifiedMs: Long = 0L
)

/**
 * 搜索流事件。
 *
 * 设计要点：**每命中一条就发一条 [Found]**，不攒到最后 —— 大目录下用户能立刻看到结果增长，
 * 也能在看到想要的东西后直接取消。[Scanned] 只为「搜索中」的进度文案服务，节流发送。
 */
sealed interface SearchProgress {

    /** 命中一条 */
    data class Found(val result: SearchResult) : SearchProgress

    /** 进度心跳：已检查 [scanned] 项、累计命中 [found] 条 */
    data class Scanned(val scanned: Int, val found: Int) : SearchProgress

    /** 正常结束（含被取消 —— 取消由协程抛出 CancellationException，不会走到这里） */
    data class Finished(val found: Int) : SearchProgress
}
