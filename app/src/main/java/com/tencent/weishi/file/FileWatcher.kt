package com.tencent.weishi.file

import com.tencent.weishi.root.RootShell
import com.tencent.weishi.util.AppLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

/**
 * 目录文件变化监听器
 *
 * - 普通路径：使用 Android [android.os.FileObserver] 监听当前目录 + 一级子目录（最多 50 个观察者）
 * - Root 路径：使用轮询模式，每 3 秒检测目录 mtime / 文件数 / 总大小变化
 * - 检测到变化后通过 [FileChangeBus] 统一分发
 * - 支持 start/stop 生命周期管理
 *
 * @param scope 协程作用域，用于轮询协程的生命周期管理（通常传入 rememberCoroutineScope()）
 */
class FileWatcher(private val scope: CoroutineScope) {

    companion object {
        private const val TAG = "FileWatcher"
        private const val MAX_OBSERVERS = 50
        private const val POLL_INTERVAL_MS = 3000L
    }

    private val observers = mutableListOf<android.os.FileObserver>()
    @Volatile
    private var running = false

    @Volatile
    private var pollingJob: Job? = null

    /** Root 轮询状态缓存 */
    private data class PollState(val mtime: Long, val fileCount: Int, val totalSize: Long)
    private val pollStates = mutableMapOf<String, PollState>()

    /**
     * 开始监听指定目录
     */
    fun startWatching(dir: File, isRootPath: Boolean = false) {
        stopWatching()
        running = true

        if (isRootPath) {
            startPolling(dir)
        } else {
            startFileObserver(dir)
        }
    }

    /**
     * 停止监听，释放所有资源
     */
    fun stopWatching() {
        running = false
        observers.forEach {
            try { it.stopWatching() } catch (_: Exception) {}
        }
        observers.clear()
        pollingJob?.cancel()
        pollingJob = null
        pollStates.clear()
    }

    // ─── FileObserver 模式（普通路径） ───

    private fun startFileObserver(dir: File) {
        val path = dir.absolutePath
        if (!dir.exists() || !dir.canRead()) return

        // 监听当前目录
        createObserver(path)?.let { observers.add(it) }

        // 监听一级子目录（最多 MAX_OBSERVERS - 1 个）
        try {
            dir.listFiles()
                ?.filter { it.isDirectory && !it.name.startsWith(".") }
                ?.take(MAX_OBSERVERS - 1)
                ?.forEach { sub ->
                    createObserver(sub.absolutePath)?.let { observers.add(it) }
                }
        } catch (e: SecurityException) {
            AppLog.w(TAG, "Cannot list subdirs: $path", e)
        }
    }

    private fun createObserver(watchPath: String): android.os.FileObserver? {
        return try {
            val mask = android.os.FileObserver.CREATE or android.os.FileObserver.DELETE or
                    android.os.FileObserver.MODIFY or
                    android.os.FileObserver.MOVED_FROM or android.os.FileObserver.MOVED_TO

            val observer = object : android.os.FileObserver(watchPath, mask) {
                override fun onEvent(event: Int, filePath: String?) {
                    if (running) {
                        FileChangeBus.notifyChanged(watchPath)
                    }
                }
            }
            observer.startWatching()
            observer
        } catch (e: Exception) {
            AppLog.w(TAG, "Failed to create observer: $watchPath", e)
            null
        }
    }

    // ─── 轮询模式（Root 路径） ───

    private fun startPolling(dir: File) {
        val path = dir.absolutePath
        pollStates[path] = capturePollState(dir)

        pollingJob = scope.launch(Dispatchers.IO) {
            while (isActive && running) {
                try {
                    delay(POLL_INTERVAL_MS)
                    if (!running) break

                    val newState = capturePollState(dir)
                    val oldState = pollStates[path]

                    if (oldState != null && hasStateChanged(oldState, newState)) {
                        FileChangeBus.notifyChanged(path)
                    }
                    pollStates[path] = newState
                } catch (_: kotlinx.coroutines.CancellationException) {
                    break
                } catch (e: Exception) {
                    AppLog.w(TAG, "Polling error: $path", e)
                }
            }
        }
    }

    /**
     * 轻量级状态快照：mtime + 文件数 + 总大小
     */
    private fun capturePollState(dir: File): PollState {
        return try {
            val files = dir.listFiles()
            PollState(
                mtime = dir.lastModified(),
                fileCount = files?.size ?: 0,
                totalSize = files?.sumOf { if (it.isFile) it.length() else 0L } ?: 0L
            )
        } catch (_: Exception) {
            // Root 路径可能无法通过 Java File API 列出，尝试 RootShell
            try {
                if (RootShell.isAvailable()) {
                    val entries = RootShell.listDirEntriesAsRoot(dir.absolutePath)
                    PollState(
                        mtime = dir.lastModified(),
                        fileCount = entries.size,
                        totalSize = entries.sumOf { it.sizeBytes }
                    )
                } else {
                    PollState(0L, 0, 0L)
                }
            } catch (_: Exception) {
                PollState(0L, 0, 0L)
            }
        }
    }

    private fun hasStateChanged(old: PollState, new: PollState): Boolean =
        old.mtime != new.mtime || old.fileCount != new.fileCount || old.totalSize != new.totalSize
}
