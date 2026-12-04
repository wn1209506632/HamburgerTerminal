package com.tencent.weishi.core.prefs

import android.content.Context
import org.json.JSONArray

/**
 * 全局 UI 与列表偏好（SharedPreferences），无网络、无后台。
 */
class AppSettings(context: Context) {

    private val p = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 会话内的名称过滤（临时，不落盘）。冷启后必须为空，列表才能保持全量。 */
    @Volatile
    private var sessionNameFilter: String = ""

    init {
        // P3-B1 迁移（一次性）：旧版本把搜索词持久化在 KEY_FILTER，冷启后静默裁剪整个列表，
        // 用户看到「文件不见了」却没有任何提示。这里启动时清掉历史值；此后 nameFilter 只存内存。
        if (p.contains(KEY_FILTER)) {
            p.edit().remove(KEY_FILTER).apply()
        }
    }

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

    // ── 安装包提取页：过滤与排序（三项都落盘，重启后保持） ──

    /**
     * 是否把系统应用也列进安装包提取页。
     *
     * 默认 false：只显示用户自己装的 app —— 系统应用动辄两百多个，混在一起根本翻不到目标。
     */
    var apkShowSystem: Boolean
        get() = p.getBoolean(KEY_APK_SHOW_SYSTEM, false)
        set(v) {
            p.edit().putBoolean(KEY_APK_SHOW_SYSTEM, v).apply()
        }

    /** 安装包提取页排序键：0=安装时间 1=包名 */
    var apkSortKey: Int
        get() = p.getInt(KEY_APK_SORT_KEY, 0)
        set(v) {
            p.edit().putInt(KEY_APK_SORT_KEY, v.coerceIn(0, 1)).apply()
        }

    /** 安装包提取页排序方向：true=升序，false=降序（默认降序，最近装的在前） */
    var apkSortAscending: Boolean
        get() = p.getBoolean(KEY_APK_SORT_ASC, false)
        set(v) {
            p.edit().putBoolean(KEY_APK_SORT_ASC, v).apply()
        }

    /**
     * 名称过滤 —— **仅内存，不持久化**（P3-B1）。
     *
     * 旧实现写 SharedPreferences，导致冷启后列表被静默裁剪（用户以为文件丢了）。
     * 现在只在当前会话内生效，进程重启即失效；搜索语义由
     * `com.tencent.weishi.file.search.FileQuery` 统一裁决，B2 的内联搜索条会替换掉这个开关。
     */
    var nameFilter: String
        get() = sessionNameFilter
        set(v) {
            sessionNameFilter = v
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

    /**
     * 拖拽排序的落点提交：把 [fromIndex] 的项移到 [toIndex]。
     *
     * 与「上移 / 下移」的区别是跨多格一次到位 —— 手指拖过 3 行就只写一次盘，
     * 不会在中途每一格各存一次导致抖动。越界索引直接丢弃，不抛异常。
     */
    fun moveBookmark(fromIndex: Int, toIndex: Int) {
        val b = bookmarks()
        if (fromIndex !in b.indices) return
        val to = toIndex.coerceIn(0, b.lastIndex)
        if (fromIndex == to) return
        val item = b.removeAt(fromIndex)
        b.add(to, item)
        saveBookmarks(b)
    }

    /**
     * 路径跳转历史（最近 [JUMP_HISTORY_LIMIT] 条，最新的在前）。
     *
     * 与 [recentPaths] 分开存：那个是「浏览过」的全量足迹（30 条），
     * 这个只记「手动输过 / 长按跳转过」的路径，弹窗里才不会被日常翻目录的记录淹掉。
     */
    fun jumpHistory(): List<String> {
        val raw = p.getString(KEY_JUMP_HISTORY, "") ?: ""
        return raw.split(RECENT_SEP).filter { it.isNotBlank() }.take(JUMP_HISTORY_LIMIT)
    }

    /** 记一条跳转历史；重复路径提到最前，超限丢最旧。 */
    fun noteJumpPath(path: String) {
        val norm = path.trim().replace('\\', '/').trimEnd('/').ifEmpty { "/" }
        val cur = jumpHistory().toMutableList()
        cur.remove(norm)
        cur.add(0, norm)
        while (cur.size > JUMP_HISTORY_LIMIT) cur.removeAt(cur.lastIndex)
        p.edit().putString(KEY_JUMP_HISTORY, cur.joinToString(RECENT_SEP)).apply()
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
        private const val KEY_APK_SHOW_SYSTEM = "apk_show_system"
        private const val KEY_APK_SORT_KEY = "apk_sort_key"
        private const val KEY_APK_SORT_ASC = "apk_sort_asc"
        private const val KEY_FILTER = "name_filter"
        private const val KEY_HOME_L = "home_left"
        private const val KEY_HOME_R = "home_right"
        private const val KEY_BOOKMARKS = "bookmarks"
        private const val KEY_DARK = "dark_theme"
        private const val KEY_DUAL_PANE = "dual_pane"
        private const val KEY_RECENT = "recent_paths"
        private const val KEY_JUMP_HISTORY = "jump_history"
        private const val JUMP_HISTORY_LIMIT = 10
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
