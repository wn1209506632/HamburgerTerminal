package com.tencent.weishi.file

/**
 * APK 文件名判定（含浏览器下载追加序号，如 `x.apk.1`：下载器遇到同名文件会补 `.1`）。
 *
 * 为什么单独放一个文件、而不是继续用 :app 里的 `isApkFileName`：
 * 那个顶层函数住在 `FileTypeIcon.kt`（Compose UI 那半，B4a 不搬它）。同名顶层函数
 * 若在两个模块的同一个 package 里各有一份，:app 编译时会直接
 * 「overload resolution ambiguity」。所以 :core:fs 这份用了不同的名字，
 * :app 的 FileTypeIcon.kt 保持原样、一行没动。
 *
 * 等 B4b 把 FileTypeIcon 迁进 :core:fs 时：删掉它那份 `isApkFileName`，
 * 两个调用点改到本文件的 [isApkLikeName]，这个别名即可收编为唯一实现。
 *
 * 判定与 FileTypeIcon.kt 里的原实现逐字等价（小写后 `.apk` 结尾，或 `.apk.<数字>` 结尾）。
 */
internal fun isApkLikeName(name: String): Boolean {
    val lower = name.lowercase()
    return lower.endsWith(".apk") || Regex("""\.apk\.\d+$""").containsMatchIn(lower)
}
