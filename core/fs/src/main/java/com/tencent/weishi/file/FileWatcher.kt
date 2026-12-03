package com.tencent.weishi.file

import com.tencent.weishi.core.root.RootShell
import com.tencent.weishi.core.common.AppLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * 目录文件变化监听器（双栏共用一套实例）
 *
 * - 普通路径：使用 Android [android.os.FileObserver] 监听当前目录 + 一级子目录（每个目录最多 50 个观察者）
 * - Root 路径：使用轮询模式，每 3 秒检测目录 mtime / 文件数 / 总大小变化
 * - 检测到变化后通过 [FileChangeBus] 统一分发
 * - 多路监听：每栏各调一次 [addWatch]，[stopAllWatching] 统一释放
 *
 * 为什么改成 Map 维护：旧实现 startWatching() 第一行就是 stopWatching()，
 * 双栏先后调用两次时，第二次会把第一栏的 observer 全停掉 → 只有后一栏能收到变化。
 * 现在观察者按「被监听的绝对路径」为 key 存进 Map：
 * - 双栏停在同一目录时，同一个 key 只会有一个 observer（不重复占 inotify 配额）；
 * - 某一栏换目录时整体 stopAll 再重建，另一栏由上层一并重建。
 *
 * @param scope 协程作用域，用于轮询协程的生命周期管理（通常传入 rememberCoroutineScope()）
 */
class FileWatcher(private val scope: CoroutineScope) {

    companion object {
        private const val TAG = "FileWatcher"
        private const val MAX_OBSERVERS_PER_DIR = 50
        private const val POLL_INTERVAL_MS = 3000L
    }

    /**
     * key = 被监听的目录绝对路径。
     * 用 ConcurrentHashMap：写入在主线程（Compose LaunchedEffect），读取在 FileObserver 回调线程。
     */
    private val observers = ConcurrentHashMap<String, android.os.FileObserver>()

    /** key = 轮询目录的绝对路径，每路一个独立 Job（旧实现共用一个字段，第二路会覆盖第一路） */
    private val pollingJobs = ConcurrentHashMap<String, Job>()

    /** Root 轮询状态缓存 */
    private data class PollState(val mtime: Long, val fileCount: Int, val totalSize: Long)
    private val pollStates = ConcurrentHashMap<String, PollState>()

    /**
     * 增加一路监听。已监听同一路径时直接复用，不会创建第二个 observer。
     */
    fun addWatch(dir: File, isRootPath: Boolean = false) {
        val path = dir.absolutePath
        if (path.isEmpty()) return

        if (isRootPath) {
            if (pollingJobs.containsKey(path)) return
            startPolling(dir)
        } else {
            if (observers.containsKey(path)) return
            startFileObserver(dir)
        }
    }

    /**
     * 停止全部监听并释放资源（换目录、界面销毁时调用）。
     */
    fun stopAllWatching() {
        // 先 stop 再 clear：clear 之后 observer 回调里的 `observers[path] === this` 不再成立，
        // 迟到的 onEvent 不会触发多余的刷新
        observers.values.forEach {
            try {
                it.stopWatching()
            } catch (_: Exception) {
            }
        }
        observers.clear()

        pollingJobs.values.forEach { it.cancel() }
        pollingJobs.clear()
        pollStates.clear()
    }

    // ─── FileObserver 模式（普通路径） ───

    private fun startFileObserver(dir: File) {
        val path = dir.absolutePath
        if (!dir.exists() || !dir.canRead()) return

        // 监听当前目录
        createObserver(path)

        // 监听一级子目录（每个目录最多 MAX_OBSERVERS_PER_DIR - 1 个）
        try {
            dir.listFiles()
                ?.filter { it.isDirectory && !it.name.startsWith(".") }
                ?.take(MAX_OBSERVERS_PER_DIR - 1)
                ?.forEach { sub ->
                    createObserver(sub.absolutePath)
                }
        } catch (e: SecurityException) {
            AppLog.w(TAG, "Cannot list subdirs: $path", e)
        }
    }

    /**
     * 为单个路径创建 observer；同路径已存在则直接复用（去重的唯一入口）。
     */
    private fun createObserver(watchPath: String) {
        if (observers.containsKey(watchPath)) return
        try {
            val mask = android.os.FileObserver.CREATE or android.os.FileObserver.DELETE or
                android.os.FileObserver.MODIFY or
                android.os.FileObserver.MOVED_FROM or android.os.FileObserver.MOVED_TO

            val observer = object : android.os.FileObserver(watchPath, mask) {
                override fun onEvent(event: Int, filePath: String?) {
                    // 只在这条路径仍然注册着「当前这个实例」时才上报：
                    // stopAllWatching 之后 observer 已从 Map 移除，迟到的回调直接丢弃。
                    if (observers[watchPath] === this) {
                        FileChangeBus.notifyChanged(watchPath)
                    }
                }
            }
            // 先入 Map 再 startWatching：保证第一次回调触发时就能在上面命中
            observers[watchPath] = observer
            observer.startWatching()
        } catch (e: Exception) {
            observers.remove(watchPath)
            AppLog.w(TAG, "Failed to create observer: $watchPath", e)
        }
    }

    // ─── 轮询模式（Root 路径） ───

    private fun startPolling(dir: File) {
        val path = dir.absolutePath
        if (pollingJobs.containsKey(path)) return
        pollStates[path] = capturePollState(dir)

        // 每路监听一个独立协程：旧实现共用一个 pollingJob 字段，第二路会把第一路覆盖掉
        val job = scope.launch(Dispatchers.IO) {
            while (isActive) {
                try {
                    delay(POLL_INTERVAL_MS)
                    if (!isActive) break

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
        pollingJobs[path] = job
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
