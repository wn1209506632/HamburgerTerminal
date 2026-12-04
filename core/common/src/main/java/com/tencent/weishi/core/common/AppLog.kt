package com.tencent.weishi.core.common

import android.util.Log

/**
 * 统一日志入口。
 *
 * - logcat：Debug 构建 d/v/i 全开，w/e 原样输出；Release 构建 d/v/i 静默，w/e 先做路径脱敏
 *   （`/data/data/<pkg>/...`、`/sdcard/...` 压成 basename），避免被第三方日志采集器读走目录结构。
 * - **落盘**：[AppLogger] 一律写（debug/release 都写），文件在 `filesDir/logs/`，路径**不脱敏**
 *   —— 那是应用私有目录，排查时就靠它看真实路径。
 *
 * 也就是说 Release 下 `AppLog.i()` 不会出现在 logcat，但一定在日志文件里。这是 P0 的核心诉求：
 * 用户机器上没有 adb，只能靠 ⋮ 菜单里的日志页把现场捞出来。
 */
object AppLog {
    fun d(tag: String, message: String) {
        if (BuildConfig.DEBUG) Log.d(tag, message)
        AppLogger.d(tag, message)
    }

    fun v(tag: String, message: String) {
        if (BuildConfig.DEBUG) Log.v(tag, message)
        AppLogger.v(tag, message)
    }

    fun i(tag: String, message: String) {
        if (BuildConfig.DEBUG) Log.i(tag, message)
        AppLogger.i(tag, message)
    }

    fun w(tag: String, message: String, tr: Throwable? = null) {
        if (tr != null) Log.w(tag, sanitize(message), tr) else Log.w(tag, sanitize(message))
        // 文件里保留原始消息与完整堆栈：脱敏只针对 logcat
        AppLogger.w(tag, message, tr)
    }

    fun e(tag: String, message: String, tr: Throwable? = null) {
        if (tr != null) Log.e(tag, sanitize(message), tr) else Log.e(tag, sanitize(message))
        AppLogger.e(tag, message, tr)
    }

    /**
     * 绝对路径 → basename。仅 Release 生效；Debug 原样返回，保证排查时不丢信息。
     * 只匹配 `/` 开头的连续路径 token，不动 `EACCES` 之类的普通文本。
     */
    private fun sanitize(message: String): String {
        if (BuildConfig.DEBUG) return message
        return ABS_PATH.replace(message) { match -> match.value.substringAfterLast('/') }
    }

    private val ABS_PATH = Regex("""/(?:[^\s/'"():;,]+/)*[^\s/'"():;,]+""")
}
