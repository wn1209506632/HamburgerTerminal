package com.tencent.weishi.core.common

import android.os.Handler
import android.os.Looper
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 应用级 IO 线程池与主线程调度；[shutdown] 在进程结束时释放，避免静态池与 Handler 常驻泄漏。
 */
object AppExecutors {

    private const val IO_POOL_SIZE = 4
    private const val SHUTDOWN_AWAIT_SEC = 3L

    private val shutdown = AtomicBoolean(false)

    private val mainHandler: Handler = Handler(Looper.getMainLooper())

    private val ioExecutor: ExecutorService = Executors.newFixedThreadPool(IO_POOL_SIZE) { r ->
        Thread(r, "weishi-io").apply { isDaemon = true }
    }

    fun isShutdown(): Boolean = shutdown.get()

    fun runOnMain(block: () -> Unit) {
        if (shutdown.get()) return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            try {
                block()
            } catch (e: Exception) {
                AppLog.e("AppExecutors", "main runnable failed", e)
            }
        } else {
            mainHandler.post {
                if (!shutdown.get()) {
                    try {
                        block()
                    } catch (e: Exception) {
                        AppLog.e("AppExecutors", "main runnable failed", e)
                    }
                }
            }
        }
    }

    fun executeIo(task: () -> Unit) {
        if (shutdown.get()) return
        try {
            ioExecutor.execute {
                if (shutdown.get()) return@execute
                try {
                    task()
                } catch (e: Exception) {
                    AppLog.e("AppExecutors", "io task failed", e)
                }
            }
        } catch (_: RejectedExecutionException) {
            AppLog.w("AppExecutors", "io task rejected (pool shutting down)")
        }
    }

    /**
     * 应用退出或低内存时调用：取消主线程回调、关闭 IO 池。
     */
    @JvmStatic
    fun shutdown() {
        if (!shutdown.compareAndSet(false, true)) return
        mainHandler.removeCallbacksAndMessages(null)
        ioExecutor.shutdownNow()
        try {
            ioExecutor.awaitTermination(SHUTDOWN_AWAIT_SEC, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        AppLog.d("AppExecutors", "shutdown complete")
    }
}
