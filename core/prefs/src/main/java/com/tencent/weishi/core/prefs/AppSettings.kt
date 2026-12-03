package com.tencent.weishi.core.prefs

import android.content.Context
import org.json.JSONArray

/**
 * 全局 UI 与列表偏好（SharedPreferences），无网络、无后台。
 */
class AppSettings(context: Context) {

    private val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    var showHidden: Boolean
        get() = p.getBoolean(KEY_HIDDEN, true)
        set(v) {
            p.edit().putBoolean(KEY_HIDDEN, v).apply()
        }

    /** 0=名称 1=大小 2=修改时间 */
    var sortMode: Int
        get() = p.getInt(KEY_SORT_MODE, 0)
        set(v) {
            p.edit().putInt(KEY_SORT_MODE, v.coerceIn(0, 2)).apply()
        }

    var sortAscending: Boolean
        get() = p.getBoolean(KEY_SORT_ASC, true)
        set(v) {
            p.edit().putBoolean(KEY_SORT_ASC, v).apply()
        }

    /** 简单扩展名过滤，如 ".apk" 或 "" 表示不过滤 */
    var nameFilter: String
        get() = p.getString(KEY_FILTER, "") ?: ""
        set(v) {
            p.edit().putString(KEY_FILTER, v).apply()
        }

    var homeLeftPath: String?
        get() = p.getString(KEY_HOME_L, null)
        set(v) {
            p.edit().putString(KEY_HOME_L, v).apply()
        }

    var homeRightPath: String?
        get() = p.getString(KEY_HOME_R, null)
        set(v) {
            p.edit().putString(KEY_HOME_R, v).apply()
        }

    /** 默认浅色主题 */
    var useDarkTheme: Boolean
        get() = p.getBoolean(KEY_DARK, false)
        set(v) {
            p.edit().putBoolean(KEY_DARK, v).apply()
        }

    /** 目录排列方式：true=双栏，false=单栏 */
    var useDualPane: Boolean
        get() = p.getBoolean(KEY_DUAL_PANE, true)
        set(v) {
            p.edit().putBoolean(KEY_DUAL_PANE, v).apply()
        }

    fun bookmarks(): MutableList<String> {
        val raw = p.getString(KEY_BOOKMARKS, "[]") ?: "[]"
        return try {
            val arr = JSONArray(raw)
            buildList {
                for (i in 0 until arr.length()) {
                    add(arr.getString(i))
                }
            }.toMutableList()
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    fun saveBookmarks(list: List<String>) {
        val arr = JSONArray()
        list.forEach { arr.put(it) }
        p.edit().putString(KEY_BOOKMARKS, arr.toString()).apply()
    }

    fun addBookmark(path: String) {
        val b = bookmarks()
        if (!b.contains(path)) {
            b.add(path)
            saveBookmarks(b)
        }
    }
    
    fun removeBookmark(path: String) {
        val b = bookmarks()
        if (b.remove(path)) {
            saveBookmarks(b)
        }
    }
    
    fun moveBookmarkUp(path: String) {
        val b = bookmarks()
        val index = b.indexOf(path)
        if (index > 0) {
            b.removeAt(index)
            b.add(index - 1, path)
            saveBookmarks(b)
        }
    }
    
    fun moveBookmarkDown(path: String) {
        val b = bookmarks()
        val index = b.indexOf(path)
        if (index >= 0 && index < b.size - 1) {
            b.removeAt(index)
            b.add(index + 1, path)
            saveBookmarks(b)
        }
    }

    /** 最近打开的目录路径（当前栏切换时写入），最多保留 30 条 */
    fun recentPaths(): List<String> {
        val raw = p.getString(KEY_RECENT, "") ?: ""
        return raw.split(RECENT_SEP).filter { it.isNotBlank() }.take(30)
    }

    fun noteRecentOpened(path: String) {
        val norm = path.trim().trimEnd('/')
        if (norm.isEmpty()) return
        val cur = recentPaths().toMutableList()
        cur.remove(norm)
        cur.remove(path)
        cur.add(0, norm)
        while (cur.size > 30) cur.removeAt(cur.lastIndex)
        p.edit().putString(KEY_RECENT, cur.joinToString(RECENT_SEP)).apply()
    }

    /** 用户保存的 su 可执行文件路径；null 表示使用自动探测。 */
    var customSuPath: String?
        get() = p.getString(KEY_CUSTOM_SU, null)?.trim()?.takeIf { it.isNotEmpty() }
        set(value) {
            val e = p.edit()
            val trimmed = value?.trim().orEmpty()
            if (trimmed.isEmpty()) {
                e.remove(KEY_CUSTOM_SU).putBoolean(KEY_CUSTOM_SU_ENABLED, false)
            } else {
                e.putString(KEY_CUSTOM_SU, trimmed).putBoolean(KEY_CUSTOM_SU_ENABLED, true)
            }
            e.apply()
        }

    /** 是否优先使用 [customSuPath]（设置页保存后为 true）。 */
    val useCustomSuPath: Boolean
        get() = p.getBoolean(KEY_CUSTOM_SU_ENABLED, false) && customSuPath != null

    fun clearCustomSuPath() {
        customSuPath = null
    }

    // ── su 自动探测结果缓存（避免非 root 设备每次冷启动都跑子进程探测） ──

    /** 自动探测到的 su 展示路径（null = 无缓存） */
    var suCachePath: String?
        get() = p.getString(KEY_SU_CACHE_PATH, null)
        set(v) { p.edit().putString(KEY_SU_CACHE_PATH, v).apply() }

    /** 自动探测到的 su 执行体 */
    var suCacheExec: String?
        get() = p.getString(KEY_SU_CACHE_EXEC, null)
        set(v) { p.edit().putString(KEY_SU_CACHE_EXEC, v).apply() }

    /** 上次探测是否找到可用 root */
    var suCacheRooted: Boolean
        get() = p.getBoolean(KEY_SU_CACHE_ROOTED, false)
        set(v) { p.edit().putBoolean(KEY_SU_CACHE_ROOTED, v).apply() }

    /** 探测完成时间戳 (ms) */
    var suCacheTime: Long
        get() = p.getLong(KEY_SU_CACHE_TIME, 0L)
        set(v) { p.edit().putLong(KEY_SU_CACHE_TIME, v).apply() }

    /** 探测时的 app versionCode（用于版本升级后使缓存失效） */
    var suCacheVersion: Int
        get() = p.getInt(KEY_SU_CACHE_VERSION, 0)
        set(v) { p.edit().putInt(KEY_SU_CACHE_VERSION, v).apply() }

    fun clearSuCache() {
        p.edit()
            .remove(KEY_SU_CACHE_PATH)
            .remove(KEY_SU_CACHE_EXEC)
            .remove(KEY_SU_CACHE_ROOTED)
            .remove(KEY_SU_CACHE_TIME)
            .remove(KEY_SU_CACHE_VERSION)
            .apply()
    }

    companion object {
        private const val PREFS = "dual_file_settings"
        private const val KEY_HIDDEN = "show_hidden"
        private const val KEY_SORT_MODE = "sort_mode"
        private const val KEY_SORT_ASC = "sort_asc"
        private const val KEY_FILTER = "name_filter"
        private const val KEY_HOME_L = "home_left"
        private const val KEY_HOME_R = "home_right"
        private const val KEY_BOOKMARKS = "bookmarks"
        private const val KEY_DARK = "dark_theme"
        private const val KEY_DUAL_PANE = "dual_pane"
        private const val KEY_RECENT = "recent_paths"
        private const val KEY_CUSTOM_SU = "custom_su_path"
        private const val KEY_CUSTOM_SU_ENABLED = "custom_su_enabled"
        private const val KEY_SU_CACHE_PATH = "su_cache_path"
        private const val KEY_SU_CACHE_EXEC = "su_cache_exec"
        private const val KEY_SU_CACHE_ROOTED = "su_cache_rooted"
        private const val KEY_SU_CACHE_TIME = "su_cache_time"
        private const val KEY_SU_CACHE_VERSION = "su_cache_version"
        private const val RECENT_SEP = "\u001e"
    }
}
