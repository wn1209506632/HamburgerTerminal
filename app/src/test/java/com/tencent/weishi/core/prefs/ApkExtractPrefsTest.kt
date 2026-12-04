package com.tencent.weishi.core.prefs

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 安装包提取页三个选择要活过进程重启：新实例重新读盘必须读到旧值。
 *
 * 用两个 AppSettings 实例模拟「杀进程再开」，和 SharedPreferences 的真实路径一致。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ApkExtractPrefsTest {

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    private fun prefs() = ctx.getSharedPreferences("dual_file_settings", Context.MODE_PRIVATE)

    @Before
    fun resetPrefs() {
        prefs().edit().clear().commit()
    }

    @Test
    fun defaults_areUserAppsOnly_newestFirst() {
        val s = AppSettings(ctx)
        assertFalse("默认不显示系统应用", s.apkShowSystem)
        assertEquals("默认按安装时间", 0, s.apkSortKey)
        assertFalse("默认降序（最近装的在前）", s.apkSortAscending)
    }

    @Test
    fun choices_surviveRestart() {
        val first = AppSettings(ctx)
        first.apkShowSystem = true
        first.apkSortKey = 1
        first.apkSortAscending = true

        val afterRestart = AppSettings(ctx)
        assertTrue(afterRestart.apkShowSystem)
        assertEquals(1, afterRestart.apkSortKey)
        assertTrue(afterRestart.apkSortAscending)
    }

    @Test
    fun sortKey_isClampedToKnownRange() {
        val s = AppSettings(ctx)
        s.apkSortKey = 7
        assertEquals(1, s.apkSortKey)
        s.apkSortKey = -3
        assertEquals(0, s.apkSortKey)
    }
}
