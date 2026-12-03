package com.tencent.weishi

import android.app.Application
import com.tencent.weishi.file.FileLister
import com.tencent.weishi.core.prefs.AppSettings
import com.tencent.weishi.core.root.RootShell
import com.tencent.weishi.core.root.SuResolver
import com.tencent.weishi.core.common.AppExecutors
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
        super.onCreate()
        SuResolver.bind(AppSettings(this), this)
        // 后台预加载 native so 库（不阻塞主线程、不触发 su 探测）
        appScope.launch(Dispatchers.IO) {
            try {
                // 触发 NativeFileScanner 的 static init { System.loadLibrary(...) }
                com.tencent.weishi.file.NativeFileScanner.isAvailable()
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
