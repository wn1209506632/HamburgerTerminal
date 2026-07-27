package com.tencent.weishi.file

import androidx.collection.LruCache
import com.tencent.weishi.prefs.AppSettings
import com.tencent.weishi.root.RootShell
import com.tencent.weishi.root.SuResolver
import com.tencent.weishi.util.AppExecutors
import com.tencent.weishi.util.AppLog
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import java.util.Locale

/**
 * 极速目录枚举：MT 管理器顶级实现
 * - C++ 原生扫描（最快）
 * - 自动 ROOT（ls -la 一次性输出，比循环 stat 快 3-5 倍）
 * - 异步加载 + 智能缓存（30s 时效）
 * - 预加载相邻目录（零等待切换）
 * - 增量变更检测（超大目录极速刷新）
 */
object FileLister {

    private const val TAG = "FileLister"

    // 缓存条目：文件列表 + 时间戳 + mtime 哈希（用于增量检测）
    private data class CacheEntry(
        val items: List<ListedItem>,
        val timestamp: Long,
        val mtimeHash: Long  // 目录 mtime 哈希，用于快速检测变更
    )
    
    // LruCache 限制缓存大小（30个目录）- 避免内存溢出
    private val dirCache = LruCache<String, CacheEntry>(30)
    
    // 缓存时效：30 秒（MT 管理器标准）
    private const val CACHE_TTL_MS = 30_000L

    /** 需 root 才能完整列出的系统路径（优先 Java root，避免 native popen 无 PATH）。 */
    private val SYSTEM_ROOT_PATHS = setOf("/", "/data", "/system", "/vendor", "/proc", "/sys")

    // 预加载队列（避免重复预加载）
    private val preloadingDirs = mutableSetOf<String>()

    /** 与 [AppExecutors.shutdown] 一并调用，释放后台任务与缓存。 */
    fun shutdown() {
        clearCache()
        AppExecutors.shutdown()
    }

    fun canOpenDir(dir: File): Boolean {
        val path = dir.absolutePath
        if (path.isEmpty()) return false

        SuResolver.ensureInitialized()

        if (path == "/") {
            return try {
                NativeFileScanner.canAccessDirectory(path) || RootShell.isAvailable()
            } catch (_: Exception) {
                RootShell.isAvailable()
            }
        }

        return try {
            NativeFileScanner.canAccessDirectory(path)
        } catch (e: Exception) {
            AppLog.w(TAG, "canOpenDir failed: $path", e)
            false
        }
    }
    
    /**
     * 清空缓存
     */
    fun clearCache() {
        dirCache.evictAll()
        preloadingDirs.clear()
    }
    
    /**
     * 清空指定目录的缓存
     */
    fun clearCacheForDir(dir: File) {
        dirCache.remove(dir.absolutePath)
    }
    
    /**
     * 检查缓存是否有效（未过期）
     */
    private fun isCacheValid(entry: CacheEntry?): Boolean {
        if (entry == null) return false
        val age = System.currentTimeMillis() - entry.timestamp
        return age < CACHE_TTL_MS
    }
    
    /**
     * 获取目录的 mtime 哈希（用于增量检测）
     */
    private fun getDirMtimeHash(path: String): Long {
        return try {
            val dir = File(path)
            if (dir.exists()) {
                dir.lastModified()
            } else {
                0L
            }
        } catch (e: Exception) {
            0L
        }
    }

    /**
     * 异步加载目录（推荐使用）- MT 管理器风格
     * @param onCached 缓存回调（立即返回，毫秒级）
     * @param onComplete 完整数据回调（后台加载完成）
     */
    fun listSortedAsync(
        dir: File,
        settings: AppSettings,
        onCached: ((List<ListedItem>) -> Unit)? = null,
        onComplete: (List<ListedItem>) -> Unit
    ) {
        val path = dir.absolutePath
        
        // 1. 先查缓存，立即返回（< 50ms）
        val cached = dirCache.get(path)
        if (cached != null && isCacheValid(cached) && onCached != null) {
            AppExecutors.runOnMain {
                onCached(applyFiltersAndSort(cached.items, settings))
            }
        }

        AppExecutors.executeIo {
            try {
                val currentMtime = getDirMtimeHash(path)

                if (cached != null && isCacheValid(cached) && cached.mtimeHash == currentMtime) {
                    val sorted = applyFiltersAndSort(cached.items, settings)
                    AppExecutors.runOnMain { onComplete(sorted) }
                    preloadAdjacentDirs(dir, settings)
                    return@executeIo
                }

                val list = loadDirectoryFast(dir, settings)
                val rawList = loadDirectoryFast(dir)
                val entry = CacheEntry(rawList, System.currentTimeMillis(), currentMtime)
                dirCache.put(path, entry)

                AppExecutors.runOnMain { onComplete(list) }
                preloadAdjacentDirs(dir, settings)
            } catch (e: Exception) {
                AppLog.e(TAG, "Load failed: $path", e)
                AppExecutors.runOnMain { onComplete(emptyList()) }
            }
        }
    }
    
    /**
     * 流式加载目录（推荐用于 Compose）
     *
     * 发射策略：
     * 1. 若缓存有效，立即发射缓存数据（< 1ms，UI 瞬间有内容）
     * 2. 若缓存过期或 mtime 变化，后台加载后发射最新数据
     * 3. Flow 被取消时（如用户快速切走目录），自动中断后台扫描
     *
     * @return 发射 1~2 次的 Flow：第一次为缓存（可能过期），第二次为最新数据
     */
    fun listSortedFlow(dir: File, settings: AppSettings): Flow<List<ListedItem>> = flow {
        val path = dir.absolutePath
        val cached = dirCache.get(path)

        // 1. 缓存有效 → 立即发射（UI 瞬间有内容）
        if (cached != null && isCacheValid(cached)) {
            emit(applyFiltersAndSort(cached.items, settings))

            // mtime 未变 → 缓存就是最新的，无需再加载
            if (cached.mtimeHash == getDirMtimeHash(path)) {
                preloadAdjacentDirs(dir, settings)
                return@flow
            }
        }

        // 2. 挂起等待后台加载完成（支持协程取消 → 用户快速切走时自动中断）
        val list = suspendCancellableCoroutine<List<ListedItem>> { cont ->
            listSortedAsync(
                dir = dir,
                settings = settings,
                onCached = { /* 缓存已在上方发射，此处忽略 */ },
                onComplete = { result ->
                    if (cont.isActive) cont.resume(result) { }
                }
            )
        }

        emit(list)
        preloadAdjacentDirs(dir, settings)
    }

    /**
     * 预加载相邻目录（MT 高端玩法）
     * - 上一级目录
     * - 常用子目录（前 3 个文件夹）
     */
    private fun preloadAdjacentDirs(currentDir: File, settings: AppSettings) {
        AppExecutors.executeIo {
            try {
                // 1. 预加载上一级
                val parent = currentDir.parentFile
                if (parent != null && parent.exists()) {
                    preloadDirInBackground(parent, settings)
                }
                
                // 2. 预加载前 3 个子目录
                val cached = dirCache.get(currentDir.absolutePath)
                if (cached != null) {
                    val subDirs = cached.items
                        .filter { it.isDirectory }
                        .take(3)
                    
                    subDirs.forEach { item ->
                        preloadDirInBackground(item.file, settings)
                    }
                }
            } catch (e: Exception) {
                AppLog.w(TAG, "Preload adjacent failed", e)
            }
        }
    }
    
    /**
     * 后台预加载单个目录
     */
    private fun preloadDirInBackground(dir: File, settings: AppSettings) {
        val path = dir.absolutePath
        
        // 避免重复预加载
        synchronized(preloadingDirs) {
            if (preloadingDirs.contains(path)) return
            preloadingDirs.add(path)
        }
        
        try {
            val cached = dirCache.get(path)
            val currentMtime = getDirMtimeHash(path)
            
            // 如果缓存有效且未变更，跳过
            if (cached != null && isCacheValid(cached) && cached.mtimeHash == currentMtime) {
                return
            }
            
            val list = loadDirectoryFast(dir)
            val entry = CacheEntry(list, System.currentTimeMillis(), currentMtime)
            dirCache.put(path, entry)
        } catch (e: Exception) {
            AppLog.w(TAG, "Preload failed: $path", e)
        } finally {
            synchronized(preloadingDirs) {
                preloadingDirs.remove(path)
            }
        }
    }

    /**
     * 同步加载（兼容旧代码）
     */
    fun listSorted(dir: File, settings: AppSettings): List<ListedItem> {
        return try {
            val path = dir.absolutePath
            val cached = dirCache.get(path)
            val currentMtime = getDirMtimeHash(path)

            if (cached != null && isCacheValid(cached) && cached.mtimeHash == currentMtime) {
                return applyFiltersAndSort(cached.items, settings)
            }

            val list = loadDirectoryFast(dir)
            val entry = CacheEntry(list, System.currentTimeMillis(), currentMtime)
            dirCache.put(path, entry)
            applyFiltersAndSort(list, settings)
        } catch (e: Exception) {
            AppLog.e(TAG, "listSorted failed: ${dir.absolutePath}", e)
            emptyList()
        }
    }
    
    /**
     * 快速加载目录 - 使用 C++ 原生扫描（自动尝试 ROOT）
     * 顶级优化：直接使用 C++ 层的过滤和排序，减少 Kotlin 层开销
     */
    private fun loadDirectoryFast(dir: File, settings: AppSettings): List<ListedItem> {
        SuResolver.ensureInitialized()
        val path = dir.absolutePath
        return try {
            if (path in SYSTEM_ROOT_PATHS && RootShell.isAvailable()) {
                val fromRoot = mapRootEntries(dir, RootShell.listDirEntriesAsRoot(path))
                if (fromRoot.isNotEmpty()) {
                    return applyFiltersAndSort(fromRoot, settings)
                }
            }

            val nativeEntries = NativeFileScanner.scanDirectoryFiltered(
                path = path,
                showHidden = settings.showHidden,
                nameFilter = settings.nameFilter.trim(),
                sortMode = settings.sortMode,
                sortAscending = settings.sortAscending
            )

            if (!nativeEntries.isNullOrEmpty()) {
                return nativeEntries.map { e ->
                    ListedItem(
                        file = File(dir, e.name),
                        isDirectory = e.isDirectory,
                        sizeBytes = e.size,
                        modifiedMs = e.modifiedTime,
                        permissionDisplay = String.format(Locale.US, "%03o", e.permissions)
                    )
                }
            }

            val rootEntries = com.tencent.weishi.root.RootShell.listDirEntriesAsRoot(path)
            if (rootEntries.isNotEmpty()) {
                val items = rootEntries.map { e ->
                    ListedItem(
                        file = File(dir, e.name),
                        isDirectory = e.isDirectory,
                        sizeBytes = e.sizeBytes,
                        modifiedMs = e.mtimeMs,
                        permissionDisplay = e.permissionOctal
                    )
                }
                return applyFiltersAndSort(items, settings)
            }
            emptyList()
        } catch (e: Exception) {
            AppLog.e(TAG, "loadDirectoryFast failed: $path", e)
            emptyList()
        }
    }
    
    /**
     * 快速加载目录（无过滤排序）- 用于缓存
     */
    private fun loadDirectoryFast(dir: File): List<ListedItem> {
        SuResolver.ensureInitialized()
        val path = dir.absolutePath
        return try {
            if (path in SYSTEM_ROOT_PATHS && RootShell.isAvailable()) {
                val fromRoot = mapRootEntries(dir, RootShell.listDirEntriesAsRoot(path))
                if (fromRoot.isNotEmpty()) return fromRoot
            }

            val nativeEntries = NativeFileScanner.scanDirectory(path)
            if (!nativeEntries.isNullOrEmpty()) {
                return nativeEntries.map { e ->
                    ListedItem(
                        file = File(dir, e.name),
                        isDirectory = e.isDirectory,
                        sizeBytes = e.size,
                        modifiedMs = e.modifiedTime,
                        permissionDisplay = String.format(Locale.US, "%03o", e.permissions)
                    )
                }
            }

            val rootEntries = com.tencent.weishi.root.RootShell.listDirEntriesAsRoot(path)
            if (rootEntries.isNotEmpty()) {
                return rootEntries.map { e ->
                    ListedItem(
                        file = File(dir, e.name),
                        isDirectory = e.isDirectory,
                        sizeBytes = e.sizeBytes,
                        modifiedMs = e.mtimeMs,
                        permissionDisplay = e.permissionOctal
                    )
                }
            }
            emptyList()
        } catch (e: Exception) {
            AppLog.e(TAG, "loadDirectoryFast(raw) failed: $path", e)
            emptyList()
        }
    }
    
    private fun mapRootEntries(
        dir: File,
        rootEntries: List<RootShell.RootedDirEntry>
    ): List<ListedItem> =
        rootEntries.map { e ->
            ListedItem(
                file = File(dir, e.name),
                isDirectory = e.isDirectory,
                sizeBytes = e.sizeBytes,
                modifiedMs = e.mtimeMs,
                permissionDisplay = e.permissionOctal
            )
        }

    /**
     * 应用过滤和排序
     */
    private fun applyFiltersAndSort(list: List<ListedItem>, settings: AppSettings): List<ListedItem> {
        if (list.isEmpty()) return list
        
        var filtered = list
        
        // 隐藏文件过滤
        if (!settings.showHidden) {
            filtered = filtered.filter { !it.file.name.startsWith(".") }
        }
        
        // 名称过滤
        val q = settings.nameFilter.trim()
        if (q.isNotEmpty()) {
            val lowerQ = q.lowercase()
            val extQ = q.removePrefix(".").lowercase()
            
            filtered = filtered.filter { f ->
                val name = f.file.name.lowercase()
                name.contains(lowerQ) || f.file.extension.lowercase() == extQ
            }
        }
        
        return sortListed(filtered, settings)
    }

    private fun sortListed(files: List<ListedItem>, settings: AppSettings): List<ListedItem> {
        if (files.size <= 1) return files
        
        val primary: Comparator<ListedItem> = when (settings.sortMode) {
            0 -> compareBy({ !it.isDirectory }, { it.file.name.lowercase(Locale.getDefault()) })
            1 -> compareBy({ !it.isDirectory }, { it.sizeBytes })
            2 -> compareBy({ !it.isDirectory }, { it.modifiedMs })
            else -> compareBy({ !it.isDirectory }, { it.file.name.lowercase(Locale.getDefault()) })
        }
        
        val sorted = files.sortedWith(primary)
        return if (settings.sortAscending) sorted else sorted.asReversed()
    }
}
