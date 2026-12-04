package com.tencent.weishi

import android.app.Application
import com.tencent.weishi.file.FileLister
import com.tencent.weishi.core.prefs.AppSettings
import com.tencent.weishi.core.root.RootShell
import com.tencent.weishi.core.root.SelinuxGuard
import com.tencent.weishi.core.root.SuResolver
import com.tencent.weishi.core.common.AppExecutors
import com.tencent.weishi.core.common.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Application：仅绑定 SP 配置 + 后台预加载 native so 库。
 * su 探测完全懒加载：只在首次需要 root 时触发，冷启动零子进程。
 */
class WeishiApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onCreate() {
        // P0：日志系统最先起来（安装未捕获异常处理器 + 打开 filesDir/logs）。
        // 必须在其它任何组件之前，否则 Application 早期日志会丢。
        AppLogger.init(this)
        // P0-2 启动自检：上次进程在 SELinux 宽容窗口内被杀时，这里补恢复。
        // 只做一次 SP 读，真正的 su 恢复在独立线程里跑，不阻塞冷启动。
        SelinuxGuard.recoverIfNeeded(this)
        super.onCreate()
        SuResolver.bind(AppSettings(this), this)
        // 后台预加载 native so 库（不阻塞主线程、不触发 su 探测）
        appScope.launch(Dispatchers.IO) {
            try {
                // 触发 NativeFileScanner 的 static init { System.loadLibrary(...) }
                com.tencent.weishi.file.NativeFileScanner.isAvailable()
            } catch (_: Exception) {
            }
            // 受限目录归档的读取副本：启动清一次，别让上一轮的副本一直占缓存
            try {
                com.tencent.weishi.file.ArchiveReadCache.clearAll()
            } catch (_: Exception) {
            }
        }
    }

    override fun onTerminate() {
        releaseResources()
        super.onTerminate()
    }

    override fun onLowMemory() {
        FileLister.clearCache()
        super.onLowMemory()
    }

    override fun onTrimMemory(level: Int) {
        if (level >= TRIM_MEMORY_BACKGROUND) {
            FileLister.clearCache()
        }
        super.onTrimMemory(level)
    }

    private fun releaseResources() {
        try {
            FileLister.shutdown()
        } catch (_: Exception) {
            AppExecutors.shutdown()
        }
        RootShell.invalidateCache()
    }
}
