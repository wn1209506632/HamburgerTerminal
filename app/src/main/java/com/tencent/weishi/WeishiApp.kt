package com.tencent.weishi

import android.app.Application
import com.tencent.weishi.embedded.EmbeddedTermuxEnv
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
 * 启动时在后台解压内置 bash / busybox，缩短首次进终端的等待。
 */
class WeishiApp : Application() {

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    override fun onCreate() {
        super.onCreate()
        SuResolver.bind(AppSettings(this))
        appScope.launch(Dispatchers.IO) {
            try {
                SuResolver.ensureInitialized()
                EmbeddedTermuxEnv.ensureExtractedBlocking(this@WeishiApp)
                RootShell.warmInteractiveSuCache()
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
