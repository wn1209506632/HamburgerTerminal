package com.tencent.weishi.apk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 安装包提取页的过滤 / 排序 / 日期格式化 —— 纯逻辑，跑在 mockable android.jar 上。
 *
 * 真机上再验一遍（计数、首项、重启记不记得），这里守的是「哪天有人把降序写反了」
 * 这种一改就错、肉眼又看不出来的地方。
 */
class ApkAppListTest {

    private fun app(
        pkg: String,
        label: String = pkg,
        system: Boolean = false,
        installTime: Long = 1_700_000_000_000L,
    ) = ApkAppEntry(
        label = label,
        packageName = pkg,
        sourceApk = "/data/app/$pkg/base.apk",
        isSystem = system,
        firstInstallTime = installTime,
    )

    private val userA = app("com.example.zzz", label = "Zeta", installTime = 300L)
    private val userB = app("com.example.Aaa", label = "Alpha", installTime = 100L)
    private val userC = app("com.other.mmm", label = "Mike", installTime = 200L)
    private val systemApp = app("android", label = "Android System", system = true, installTime = 50L)

    private val all = listOf(userA, userB, userC, systemApp)

    @Test
    fun defaultHidesSystemApps() {
        val visible = filterApkApps(all, showSystem = false, query = "")
        assertEquals(3, visible.size)
        assertFalse(visible.any { it.isSystem })
    }

    @Test
    fun showSystemAddsSystemApps() {
        val visible = filterApkApps(all, showSystem = true, query = "")
        assertEquals(4, visible.size)
        assertTrue(visible.any { it.isSystem })
    }

    @Test
    fun searchMatchesLabelOrPackageIgnoringCase() {
        assertEquals(listOf(userB), filterApkApps(all, showSystem = false, query = "aaa"))
        assertEquals(listOf(userB), filterApkApps(all, showSystem = false, query = "alpha"))
        assertEquals(3, filterApkApps(all, showSystem = false, query = "   ").size)
        assertEquals(0, filterApkApps(all, showSystem = false, query = "nothing").size)
    }

    @Test
    fun searchDoesNotResurrectHiddenSystemApps() {
        val visible = filterApkApps(all, showSystem = false, query = "android")
        assertEquals(0, visible.size)
    }

    @Test
    fun sortByInstallTimeDescendingPutsNewestFirst() {
        // 排序只管顺序，过滤是另一件事：先按默认口径过滤掉系统应用
        val visible = filterApkApps(all, showSystem = false, query = "")
        val sorted = sortApkApps(visible, ApkSortKey.INSTALL_TIME, ascending = false)
        assertEquals(
            listOf("com.example.zzz", "com.other.mmm", "com.example.Aaa"),
            sorted.map { it.packageName }
        )
    }

    @Test
    fun sortByInstallTimeAscendingPutsOldestFirst() {
        val sorted = sortApkApps(all, ApkSortKey.INSTALL_TIME, ascending = true)
        assertEquals("android", sorted.first().packageName)
    }

    @Test
    fun sortByPackageNameIgnoresCase() {
        val ascending = sortApkApps(all, ApkSortKey.PACKAGE_NAME, ascending = true)
        // com.example.Aaa 要排在 com.example.zzz 前面：大小写不能参与比较
        assertEquals(
            listOf("android", "com.example.Aaa", "com.example.zzz", "com.other.mmm"),
            ascending.map { it.packageName }
        )
        assertEquals(
            listOf("com.other.mmm", "com.example.zzz", "com.example.Aaa", "android"),
            sortApkApps(all, ApkSortKey.PACKAGE_NAME, ascending = false).map { it.packageName }
        )
    }

    @Test
    fun sortIsStableForEqualInstallTime() {
        val x = app("com.example.b", installTime = 500L)
        val y = app("com.example.a", installTime = 500L)
        assertEquals(
            listOf("com.example.a", "com.example.b"),
            sortApkApps(listOf(x, y), ApkSortKey.INSTALL_TIME, ascending = false).map { it.packageName }
        )
    }

    @Test
    fun sortKeyRoundTripsThroughStoredInt() {
        assertEquals(ApkSortKey.INSTALL_TIME, ApkSortKey.fromStored(ApkSortKey.INSTALL_TIME.stored))
        assertEquals(ApkSortKey.PACKAGE_NAME, ApkSortKey.fromStored(ApkSortKey.PACKAGE_NAME.stored))
        // 脏数据（旧版本写的奇怪值）回落到默认键，不能崩
        assertEquals(ApkSortKey.INSTALL_TIME, ApkSortKey.fromStored(99))
    }

    @Test
    fun installDateFormatsAsYearMonthDay() {
        val text = formatInstallDate(1_700_000_000_000L)
        assertTrue("实际=$text", Regex("""\d{4}-\d{2}-\d{2}""").matches(text))
    }

    @Test
    fun missingInstallTimeFormatsAsEmpty() {
        assertEquals("", formatInstallDate(0L))
        assertEquals("", formatInstallDate(-1L))
    }

    @Test
    fun systemFlagDetection() {
        assertTrue(isSystemPackage(0x1))   // FLAG_SYSTEM
        assertFalse(isSystemPackage(0x0))
        // 预装后被更新：FLAG_SYSTEM 仍置位 → 仍算系统侧，和 pm list packages -3 口径一致
        assertTrue(isSystemPackage(0x1 or 0x80))
    }
}
