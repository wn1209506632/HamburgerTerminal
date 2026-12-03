package com.tencent.weishi.file.search

/**
 * MT 风格文件名查询表达式（P3-B1 搜索内核）。
 *
 * 规格（MT 官方手册 §文件搜索）：
 * - `*` = 0..N 个任意字符，`?` = 1 个任意字符；
 * - 输入不含通配符时**首尾自动补 `*`**：搜 `bcd` 能命中 `abcde`；
 * - 后缀快捷：输入 `.apk` 等价于 `*.apk`，且按**后缀**匹配（`*.apk` 不命中 `123.apka`）；
 * - `!` 前缀为否定（与 MT 的过滤语法对齐）；
 * - 匹配大小写不敏感，`matches` 为整名匹配（通配符语义决定范围，不做隐式子串）。
 *
 * 说明：`ab*c` 之所以能命中 `1abc.txt`，是因为非后缀式表达式在**首尾都隐式补 `*`**
 * （等价于 `*ab*c*`）。后缀式表达式（`.apk` / `*.apk`）尾部锚定，所以不会命中 `123.apka`。
 */
data class FileQuery(
    /** 用户原始输入（含 `!` 前缀，未 trim） */
    val raw: String,
    /** 编译后的完整匹配正则；仅 [matchesAll] 为 true 时无意义 */
    val pattern: Regex,
    /** 是否走了 `.后缀` 快捷（`.apk` → `*.apk`） */
    val isSuffixShortcut: Boolean,
    /** 是否 `!` 否定 */
    val isNegated: Boolean = false,
    /** 空输入：不过滤，全部命中 */
    val matchesAll: Boolean = false
) {

    /** 文件名是否命中本查询（大小写不敏感，整名匹配） */
    fun matches(fileName: String): Boolean {
        if (matchesAll) return true
        val hit = pattern.matches(fileName)
        return if (isNegated) !hit else hit
    }

    companion object {

        /** 需要转义的 Java 正则元字符（`*` `?` 由通配符翻译处理，不在此列） */
        private const val REGEX_META = "\\^$.|+()[]{}"

        fun parse(input: String): FileQuery {
            val trimmed = input.trim()
            val negated = trimmed.startsWith("!")
            var body = if (negated) trimmed.substring(1).trim() else trimmed

            // 空输入（含只有 `!`）→ 不过滤
            if (body.isEmpty()) {
                return FileQuery(
                    raw = input,
                    pattern = Regex(".*", RegexOption.DOT_MATCHES_ALL),
                    isSuffixShortcut = false,
                    isNegated = false,
                    matchesAll = true
                )
            }

            // 后缀快捷：`.apk` 等价于 `*.apk`（只对纯后缀生效，`.a?k` 之类仍按通配符处理）
            val suffixShortcut = body.length > 1 && body[0] == '.' && body.none { it == '*' || it == '?' }
            if (suffixShortcut) body = "*$body"

            val core = translate(body)

            // 后缀式（`.apk` / `*.apk` / `*.tar.gz`）尾部锚定：`123.apka` 不能被命中。
            // 其余表达式首尾都补 `*`：`abc` 命中 `1abc.txt`，`ab*c` 命中 `1abc.txt`。
            val suffixAnchored = suffixShortcut || isSingleLeadingStarSuffix(body)
            val regexBody = if (suffixAnchored) "^.*$core$" else "^.*$core.*$"

            return FileQuery(
                raw = input,
                pattern = Regex(
                    regexBody,
                    setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
                ),
                isSuffixShortcut = suffixShortcut,
                isNegated = negated
            )
        }

        /** `*.apk` 形式：只有一个前导 `*`，后面全是字面量（无其他 `*` / `?`） */
        private fun isSingleLeadingStarSuffix(body: String): Boolean {
            if (!body.startsWith("*.") || body.length <= 2) return false
            if (body.indexOf('*', startIndex = 1) >= 0) return false
            if (body.indexOf('?') >= 0) return false
            return true
        }

        /** 通配符 → 正则：`*`→`.*`，`?`→`.`，其余字符按字面量转义 */
        private fun translate(glob: String): String = buildString(glob.length + 8) {
            for (c in glob) {
                when (c) {
                    '*' -> append(".*")
                    '?' -> append('.')
                    else -> {
                        if (REGEX_META.indexOf(c) >= 0) append('\\')
                        append(c)
                    }
                }
            }
        }
    }
}
