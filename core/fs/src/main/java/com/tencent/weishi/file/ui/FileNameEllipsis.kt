package com.tencent.weishi.file.ui

/**
 * 文件名中段省略。
 *
 * 固定行高（56dp / 单行）之后，尾部省略会把扩展名吃掉 —— `2026年第二季度财务…` 这种名字
 * 看上去全一样，用户分不清是 .txt 还是 .apk。所以保留「开头 + … + 结尾（含扩展名）」，
 * 例如 `很长很长的文件名…dingzhi.txt`。
 *
 * 宽度按「全角 2 / 半角 1」估，不依赖字体度量：单测可跑、双栏窄屏也不会溢出太多。
 * 返回值永远比输入短（或原样返回），且不会以省略号结尾（扩展名要在尾部）。
 */
fun ellipsizeMiddleFileName(name: String, maxWidthUnits: Int = DEFAULT_NAME_UNITS): String {
    if (name.isEmpty() || widthUnits(name) <= maxWidthUnits) return name
    val budget = maxWidthUnits.coerceAtLeast(MIN_UNITS)

    // 扩展名：最后一个点之后、长度 ≤ 12（`.tar.gz` 这类复合扩展名按最后一个点算）
    val dot = name.lastIndexOf('.')
    val ext = if (dot > 0 && dot < name.length - 1) name.substring(dot) else ""
    val stem = if (ext.isEmpty()) name else name.substring(0, dot)
    val extUnits = widthUnits(ext)

    // 尾部：扩展名 + 末尾若干字符，至少要留一点点名字本体，否则只剩后缀没法认
    val tailUnits = (budget / 3).coerceAtLeast(extUnits)
    val tailStem = takeTailByUnits(stem, (tailUnits - extUnits).coerceAtLeast(0))
    val headBudget = budget - ELLIPSIS_UNITS - extUnits - widthUnits(tailStem)
    val head = takeHeadByUnits(name, headBudget.coerceAtLeast(MIN_HEAD_UNITS))

    val candidate = head + ELLIPSIS + tailStem + ext
    // 极端窄预算下也可能拼不出更短的串，那就原样返回，交给 Text 的 overflow 兜底
    return if (widthUnits(candidate) < widthUnits(name)) candidate else name
}

/** 默认预算：约 17 个汉字或 34 个半角字符，双栏窄屏也放得下。 */
const val DEFAULT_NAME_UNITS: Int = 34

private const val MIN_UNITS = 12
private const val MIN_HEAD_UNITS = 6
private const val ELLIPSIS = "…"
private const val ELLIPSIS_UNITS = 2

/** 估算显示宽度：CJK / 全角标点按 2 计，其余按 1 计。 */
fun widthUnits(text: String): Int {
    var used = 0
    for (c in text) used += if (isWideChar(c)) 2 else 1
    return used
}

private fun isWideChar(c: Char): Boolean {
    val code = c.code
    return code in 0x1100..0x115F ||   // 谚文字母
        code in 0x2E80..0x303E ||      // CJK 部首 / 标点
        code in 0x3041..0x33FF ||      // 假名 / CJK 兼容
        code in 0x3400..0x4DBF ||      // CJK 扩展 A
        code in 0x4E00..0x9FFF ||      // CJK 基本区
        code in 0xA000..0xA4CF ||
        code in 0xAC00..0xD7A3 ||      // 谚文音节
        code in 0xF900..0xFAFF ||      // CJK 兼容表意
        code in 0xFE30..0xFE4F ||
        code in 0xFF00..0xFF60 ||      // 全角
        code in 0xFFE0..0xFFE6
}

/** 取开头不超过 [budget] 宽度的字符。 */
private fun takeHeadByUnits(text: String, budget: Int): String {
    val out = StringBuilder()
    var used = 0
    for (c in text) {
        val w = if (isWideChar(c)) 2 else 1
        if (used + w > budget) break
        out.append(c)
        used += w
    }
    return out.toString()
}

/** 取结尾不超过 [budget] 宽度的字符。 */
private fun takeTailByUnits(text: String, budget: Int): String {
    if (budget <= 0) return ""
    val out = StringBuilder()
    var used = 0
    for (i in text.indices.reversed()) {
        val c = text[i]
        val w = if (isWideChar(c)) 2 else 1
        if (used + w > budget) break
        out.append(c)
        used += w
    }
    return out.reverse().toString()
}
