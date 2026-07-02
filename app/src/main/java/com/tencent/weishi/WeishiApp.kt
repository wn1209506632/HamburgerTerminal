package com.tencent.weishi

import android.app.Application
import com.tencent.weishi.file.FileLister
import com.tencent.weishi.prefs.AppSettings
import com.tencent.weishi.root.RootShell
import com.tencent.weishi.root.SuResolver
import com.tencent.weishi.util.AppExecutors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Application：轻量初始化 su 路径探测。
 * Termux 解压和 Root Shell 预热延迟到首次使用时执行，加快冷启动。
 */
class WeishiApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onCreate() {
        super.onCreate()
        SuResolver.bind(AppSettings(this))
        // 延迟重初始化：只在后台做轻量 su 路径探测，
        // termux 解压和 root shell 预热推迟到首次打开终端时执行，显著加快冷启动
        appScope.launch(Dispatchers.IO) {
            try {
                SuResolver.ensureInitialized()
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
