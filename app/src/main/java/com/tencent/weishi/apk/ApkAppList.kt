package com.tencent.weishi.apk

import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * 安装包提取页的一行数据。
 *
 * 只放「取一次就够」的纯数据，图标不进 data class —— 图标按需在行内取，
 * 三百多个包一次性解 Bitmap 会直接把内存打上去。
 */
data class ApkAppEntry(
    val label: String,
    val packageName: String,
    val sourceApk: String,
    /** true = 预装（含「预装后被更新」）；false = 用户自己装的 */
    val isSystem: Boolean,
    /** PackageInfo.firstInstallTime；0 表示系统没给 */
    val firstInstallTime: Long,
)

/** 安装包提取页的排序键。数值落盘，改动顺序等于改语义，别乱调。 */
enum class ApkSortKey(val stored: Int) {
    INSTALL_TIME(0),
    PACKAGE_NAME(1),
    ;

    companion object {
        fun fromStored(value: Int): ApkSortKey =
            entries.firstOrNull { it.stored == value } ?: INSTALL_TIME
    }
}

/**
 * 是否算「系统应用」。
 *
 * 只看 FLAG_SYSTEM：预装后被应用商店更新过的包（FLAG_SYSTEM + FLAG_UPDATED_SYSTEM_APP）
 * 仍然带 FLAG_SYSTEM，所以归到系统那一侧 —— 与 `pm list packages -3` 的口径一致，
 * 用户 app 数量可以直接和 adb 数出来的对账。要翻这类包，勾上「显示系统应用」即可。
 */
fun isSystemPackage(applicationFlags: Int): Boolean =
    (applicationFlags and ApplicationInfo.FLAG_SYSTEM) != 0

/**
 * 过滤：系统应用开关 + 搜索词（名称或包名，忽略大小写）。
 *
 * 搜索词为空时只按开关过滤，不做任何裁剪 —— 冷启后列表必须是全量。
 */
fun filterApkApps(
    apps: List<ApkAppEntry>,
    showSystem: Boolean,
    query: String,
): List<ApkAppEntry> {
    val q = query.trim().lowercase()
    if (q.isEmpty() && showSystem) return apps
    return apps.filter { app ->
        (showSystem || !app.isSystem) && (q.isEmpty() || app.matches(q))
    }
}

private fun ApkAppEntry.matches(lowerQuery: String): Boolean =
    label.lowercase().contains(lowerQuery) || packageName.lowercase().contains(lowerQuery)

/**
 * 排序：主键按 [key]，同值时用包名升序兜底，保证同一份输入永远得到同一个顺序
 * （列表用包名做 key，顺序飘了会看到行内容错位）。
 */
fun sortApkApps(
    apps: List<ApkAppEntry>,
    key: ApkSortKey,
    ascending: Boolean,
): List<ApkAppEntry> {
    val byPackage = compareBy<ApkAppEntry> { it.packageName.lowercase() }
    val primary: Comparator<ApkAppEntry> = when (key) {
        ApkSortKey.INSTALL_TIME -> compareBy { it.firstInstallTime }
        ApkSortKey.PACKAGE_NAME -> byPackage
    }
    val effective = if (ascending) {
        primary.then(byPackage)
    } else {
        primary.reversed().then(byPackage)
    }
    return apps.sortedWith(effective)
}

/** 列表项里显示的安装日期：yyyy-MM-dd，设备时区。时间缺失（<=0）返回空串，由调用方决定怎么留白。 */
private val INSTALL_DATE_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd")

fun formatInstallDate(millis: Long): String =
    if (millis <= 0L) {
        ""
    } else {
        Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()).toLocalDate()
            .format(INSTALL_DATE_FORMAT)
    }

/**
 * 读全量已安装包（含系统应用），过滤交给 [filterApkApps] 在内存里做 ——
 * 这样勾「显示系统应用」是纯状态切换，不用重扫一遍 PackageManager。
 */
fun loadApkApps(pm: PackageManager): List<ApkAppEntry> {
    val packages = try {
        @Suppress("DEPRECATION")
        if (Build.VERSION.SDK_INT >= 33) {
            pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(PackageManager.GET_META_DATA.toLong()))
        } else {
            pm.getInstalledPackages(PackageManager.GET_META_DATA)
        }
    } catch (_: Exception) {
        emptyList()
    }

    val out = ArrayList<ApkAppEntry>(packages.size)
    for (pkg in packages) {
        val ai = pkg.applicationInfo ?: continue
        val sourceDir = ai.sourceDir
        if (sourceDir.isNullOrEmpty()) continue

        // 基线 APK 读不到就提不出包，直接不列
        val srcFile = java.io.File(sourceDir)
        if (!srcFile.exists() || !srcFile.canRead()) continue

        val label = try {
            pm.getApplicationLabel(ai).toString()
        } catch (_: Exception) {
            ai.packageName
        }
        out.add(
            ApkAppEntry(
                label = label,
                packageName = ai.packageName,
                sourceApk = sourceDir,
                isSystem = isSystemPackage(ai.flags),
                firstInstallTime = pkg.firstInstallTime,
            )
        )
    }
    return out
}
