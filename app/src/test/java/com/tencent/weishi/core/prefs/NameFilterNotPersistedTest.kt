package com.tencent.weishi.core.prefs

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * P3-B1 验收 4：**冷启不裁剪**。
 *
 * 旧实现把搜索词写进 SharedPreferences（key=`name_filter`），进程重启后列表被静默裁剪，
 * 用户看到「文件少了」却没有搜索框提示。这里用两个新实例模拟两次冷启：
 *  1. 本次会话设置 nameFilter → 新实例必须读不到；
 *  2. 历史遗留的 `name_filter` → 新实例启动时一次性清掉。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NameFilterNotPersistedTest {

    private val ctx: Context get() = ApplicationProvider.getApplicationContext()

    private fun prefs() = ctx.getSharedPreferences("dual_file_settings", Context.MODE_PRIVATE)

    @Before
    fun resetPrefs() {
        prefs().edit().clear().commit()
    }

    @Test
    fun nameFilter_livesOnlyInMemory() {
        val first = AppSettings(ctx)
        first.nameFilter = "*.apk"
        assertEquals("*.apk", first.nameFilter)

        // 设置的当下也不许落盘
        assertFalse(prefs().contains("name_filter"))

        // 冷启（新实例重新读盘）→ 必须为空，列表保持全量
        val afterRestart = AppSettings(ctx)
        assertEquals("", afterRestart.nameFilter)
    }

    @Test
    fun legacyPersistedFilter_isPurgedOnStartup() {
        prefs().edit().putString("name_filter", "apk").commit()

        val settings = AppSettings(ctx)

        assertEquals("", settings.nameFilter)
        assertFalse("历史 name_filter 必须被清掉", prefs().contains("name_filter"))
    }
}
