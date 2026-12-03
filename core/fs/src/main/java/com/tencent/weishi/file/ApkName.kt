package com.tencent.weishi.file

/**
 * APK 文件名判定（含浏览器下载追加序号，如 `x.apk.1`：下载器遇到同名文件会补 `.1`）。
 *
 * 唯一实现，位于 ApkName.kt。历史上 `FileTypeIcon.kt` 里还有一份逐字等价的
 * `isApkFileName`；B4b 把 FileTypeIcon 迁进 :core:fs 后两份同名会 redeclaration，
 * 所以此处一度改用了 `isApk` + `LikeName` 的别名。P1 收尾删掉 FileTypeIcon 那份后
 * 已改回 `isApkFileName`，全仓库只剩这一个定义，改判定请只改这里。
 *
 * 判定：小写后 `.apk` 结尾，或 `.apk.<数字>` 结尾。
 */
internal fun isApkFileName(name: String): Boolean {
    val lower = name.lowercase()
    return lower.endsWith(".apk") || Regex("""\.apk\.\d+$""").containsMatchIn(lower)
}
