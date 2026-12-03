package com.tencent.weishi.core.common

import android.util.Log

/**
 * 统一日志。
 *
 * - Debug 构建：d/v/i 全开，w/e 原样输出（调试不受影响）。
 * - Release 构建：d/v/i 静默；w/e 保留但先做路径脱敏——`/data/data/<pkg>/...`、
 *   `/sdcard/...` 这类绝对路径压缩成 basename，避免 logcat 被第三方日志采集器读走时泄露目录结构。
 */
object AppLog {
    fun d(tag: String, message: String) {
        if (BuildConfig.DEBUG) Log.d(tag, message)
    }

    fun v(tag: String, message: String) {
        if (BuildConfig.DEBUG) Log.v(tag, message)
    }

    fun i(tag: String, message: String) {
        if (BuildConfig.DEBUG) Log.i(tag, message)
    }

    fun w(tag: String, message: String, tr: Throwable? = null) {
        val msg = sanitize(message)
        if (tr != null) Log.w(tag, msg, tr) else Log.w(tag, msg)
    }

    fun e(tag: String, message: String, tr: Throwable? = null) {
        val msg = sanitize(message)
        if (tr != null) Log.e(tag, msg, tr) else Log.e(tag, msg)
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
