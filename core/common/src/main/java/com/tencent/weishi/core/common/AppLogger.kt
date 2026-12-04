package com.tencent.weishi.core.common

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 落盘日志（P0）：`filesDir/logs/app-YYYYMMDD.log`，按天分文件，单文件 2MB 滚动，保留 7 天。
 *
 * 为什么不能只靠 logcat：用户的机器上没有 adb，出了故障只能让用户「复现一下」，而我们既没有
 * 现场也没有权限。上次排查「执行脚本会话就结束」就是这么卡住的 —— 日志在 Release 里被
 * `BuildConfig.DEBUG` 关死，logcat 缓冲区一滚就没了。所以本对象**不看构建类型**，
 * debug/release 一律落盘（文件在应用私有目录，第三方读不到）。
 *
 * 写路径（绝不阻塞 UI）：
 * ```
 * AppLog.x() ──► LinkedBlockingQueue（有界 4096） ──► 单线程协程消费 ──► BufferedWriter
 * ```
 * 队列满时**丢弃新行**并计数（丢日志好过卡 UI）；下一次成功写入时补一行「已丢弃 N 行」。
 *
 * 读路径（日志页）：[snapshot] 取最近 [MAX_READ_LINES] 行 + 文件元信息，调用方负责放到 IO 线程。
 */
object AppLogger {

    /** 日志目录名（`context.filesDir/logs`）。 */
    const val DIR_NAME = "logs"

    /** 单文件上限：超过就滚到 `app-YYYYMMDD.1.log`（只保留一份滚动文件）。 */
    const val MAX_FILE_BYTES: Long = 2L * 1024 * 1024

    /** 保留天数：启动时清掉更早的日志。 */
    const val KEEP_DAYS = 7

    /** 日志页一次最多读多少行（2MB 约 3 万行，全塞进 LazyColumn 会卡）。 */
    const val MAX_READ_LINES = 3000

    private const val TAG = "AppLogger"

    /** 队列容量：4096 行约 1MB 内存，写线程掉队时够顶一阵。 */
    private const val QUEUE_CAPACITY = 4096

    /** 单批最多写多少行（攒批减少 IO 次数）。 */
    private const val BATCH_MAX = 256

    /** init 之前缓存的行数上限（Application 里早期日志不能丢）。 */
    private const val PRE_INIT_MAX = 256

    /** 日志级别；[letter] 就是落盘格式里的那个字母。 */
    enum class Level(val letter: Char) {
        V('V'), D('D'), I('I'), W('W'), E('E')
    }

    /** 日志页要显示的元信息 + 最近若干行（新的在前）。 */
    data class Snapshot(
        val filePath: String,
        val lines: List<String>,
        val totalLines: Int,
        val totalBytes: Long,
    )

    /** 写入线程：单线程调度器，独立于 :core:common 的其它线程池。 */
    private val dispatcher = Executors.newSingleThreadExecutor { r ->
        Thread(r, "weishi-log").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }.asCoroutineDispatcher()

    private val scope = CoroutineScope(SupervisorJob() + dispatcher)

    /**
     * 内存队列。用 [Channel] 而不是 `LinkedBlockingQueue`：消费端是**协程**，
     * `for (line in channel)` 会真正挂起；换成阻塞式 `poll(timeout)` 会把单线程调度器占死，
     * 同一 scope 里的其它任务（清理旧日志）永远排不上（这条是实测踩出来的）。
     */
    private val channel = Channel<String>(capacity = QUEUE_CAPACITY)

    /** init 之前的行先攒着，[init] 后一次性灌进队列。 */
    private val preInit = ArrayList<String>(32)

    private val started = AtomicBoolean(false)

    private val dropped = AtomicLong(0)

    /** 写盘串行化：写线程、[flushBlocking]、[clear] 共用。 */
    private val ioLock = ReentrantLock()

    @Volatile
    private var logDir: File? = null

    // ── 以下字段只在写线程（持 ioLock）里读写 ──
    private var writer: BufferedWriter? = null
    private var openDay: String = ""
    private var openBytes: Long = 0L

    private val tsFormat = object : ThreadLocal<SimpleDateFormat>() {
        override fun initialValue() = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    }

    /**
     * 必须在 Application.onCreate 里调用（越早越好，之后才有地方落盘）。
     * 重复调用安全：只有第一次生效。
     */
    @JvmStatic
    fun init(context: Context) {
        if (logDir != null) return
        val dir = File(context.applicationContext.filesDir, DIR_NAME)
        runCatching { dir.mkdirs() }
        if (!dir.isDirectory) {
            Log.w(TAG, "log dir unavailable: ${dir.absolutePath}")
            return
        }
        logDir = dir
        startWriter()
        // init 前的行补进队列（在 startWriter 之后，保证有人消费）
        val buffered = synchronized(preInit) {
            ArrayList(preInit).also { preInit.clear() }
        }
        buffered.forEach { channel.trySend(it) }
        scope.launch {
            runCatching { purgeOld() }
                .onFailure { Log.w(TAG, "purge failed: ${it.message}") }
        }
        installUncaughtHandler()
        i(TAG, "logger ready dir=${dir.absolutePath} keepDays=$KEEP_DAYS maxBytes=$MAX_FILE_BYTES")
    }

    // ================== 写入 ==================

    fun v(tag: String, message: String) = write(Level.V, tag, message, null)

    fun d(tag: String, message: String) = write(Level.D, tag, message, null)

    fun i(tag: String, message: String) = write(Level.I, tag, message, null)

    fun w(tag: String, message: String, tr: Throwable? = null) = write(Level.W, tag, message, tr)

    fun e(tag: String, message: String, tr: Throwable? = null) = write(Level.E, tag, message, tr)

    /**
     * 入队一行。**任何情况下都不抛异常**：日志系统自己挂掉比没有日志更糟。
     * 多行消息拆成多行写，续行前面加四个空格，保证「一行一条记录」的解析前提。
     */
    fun write(level: Level, tag: String, message: String, tr: Throwable? = null) {
        val line = try {
            format(level, tag, message, tr)
        } catch (_: Throwable) {
            return
        }
        if (logDir == null) {
            synchronized(preInit) {
                if (preInit.size < PRE_INIT_MAX) preInit.add(line)
            }
            return
        }
        if (channel.trySend(line).isSuccess) return
        // 队列满：丢新行，计数等下次有机会再报
        val lost = dropped.incrementAndGet()
        if (lost == 1L || lost % 500L == 0L) {
            channel.tryReceive() // 腾一格，把「丢了」这件事本身写进去
            channel.trySend("${timestamp()} W/$TAG   日志队列已满，累计丢弃 $lost 行")
        }
    }

    /** 单行格式化，供写盘与单测共用。多行消息的续行前加四个空格。 */
    fun format(level: Level, tag: String, message: String, tr: Throwable?): String {
        val raw = if (tr == null) message else message + "\n" + Log.getStackTraceString(tr)
        val lines = raw.split('\n')
        val sb = StringBuilder()
        sb.append(timestamp()).append(' ').append(level.letter).append('/').append(tag).append("   ")
        sb.append(lines.firstOrNull().orEmpty())
        for (i in 1 until lines.size) sb.append('\n').append("    ").append(lines[i])
        return sb.toString()
    }

    private fun timestamp(): String = tsFormat.get()!!.format(Date())

    private fun today(): String = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())

    // ================== 写线程 ==================

    private fun startWriter() {
        if (!started.compareAndSet(false, true)) return
        scope.launch {
            // for 循环挂在 Channel 上：没有日志时协程真的挂起，不占线程
            for (line in channel) {
                val batch = ArrayList<String>(64)
                batch.add(line)
                while (batch.size < BATCH_MAX) {
                    val next = channel.tryReceive().getOrNull() ?: break
                    batch.add(next)
                }
                ioLock.withLock {
                    runCatching { writeBatchLocked(batch) }
                        .onFailure { Log.w(TAG, "write failed: ${it.message}") }
                }
            }
        }
    }

    private fun writeBatchLocked(lines: List<String>) {
        val dir = logDir ?: return
        val day = today()
        if (writer == null || day != openDay) {
            closeLocked()
            openLocked(dir, day)
        }
        val w = writer ?: return
        for (line in lines) {
            w.write(line)
            w.newLine()
            openBytes += line.toByteArray(Charsets.UTF_8).size + 1
        }
        w.flush()
        if (openBytes >= MAX_FILE_BYTES) {
            // 先关，下一批 open 时滚动（避免写到一半改名）
            closeLocked()
        }
    }

    private fun openLocked(dir: File, day: String) {
        val file = File(dir, "app-$day.log")
        if (file.isFile && file.length() >= MAX_FILE_BYTES) rotateLocked(file)
        writer = BufferedWriter(OutputStreamWriter(FileOutputStream(file, true), Charsets.UTF_8))
        openDay = day
        openBytes = file.length()
    }

    /** 当前文件滚成 `.1`：只保留一份滚动文件，旧的直接覆盖。 */
    private fun rotateLocked(file: File) {
        val rolled = File(file.parentFile, "${file.nameWithoutExtension}.1.log")
        runCatching {
            if (rolled.exists()) rolled.delete()
            file.renameTo(rolled)
        }.onFailure { Log.w(TAG, "rotate failed: ${it.message}") }
    }

    private fun closeLocked() {
        runCatching { writer?.flush() }
        runCatching { writer?.close() }
        writer = null
        openBytes = 0L
    }

    private fun flushQuietlyLocked() {
        runCatching { writer?.flush() }
    }

    /**
     * 同步刷盘（未捕获异常处理器 / 进程退出前用）。
     * 直接抢写锁把队列里剩下的行写完，最多等 [timeoutMs]。
     */
    @JvmStatic
    fun flushBlocking(timeoutMs: Long = 800L) {
        if (logDir == null) return
        if (!ioLock.tryLock(timeoutMs, TimeUnit.MILLISECONDS)) return
        try {
            val rest = ArrayList<String>()
            var drained = 0
            while (drained < 2048) {
                val next = channel.tryReceive().getOrNull() ?: break
                rest.add(next)
                drained++
            }
            if (rest.isNotEmpty()) writeBatchLocked(rest)
            flushQuietlyLocked()
        } catch (_: Throwable) {
            // 崩溃路径上不允许再抛
        } finally {
            ioLock.unlock()
        }
    }

    private val handlerInstalled = AtomicBoolean(false)

    /** 未捕获异常：写堆栈 → 刷盘 → 转发给原 handler（不能吞掉，否则系统认为已处理）。 */
    private fun installUncaughtHandler() {
        if (!handlerInstalled.compareAndSet(false, true)) return
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching {
                e(
                    "CRASH",
                    "未捕获异常 thread=${thread.name} type=${error.javaClass.name}",
                    error,
                )
                flushBlocking(800L)
            }
            previous?.uncaughtException(thread, error)
        }
    }

    // ================== 读取（日志页） ==================

    /** 当前日志文件（今天的）。 */
    fun currentFile(): File? {
        val dir = logDir ?: return null
        return File(dir, "app-${today()}.log")
    }

    fun logDirectory(): File? = logDir

    /**
     * 取最近日志。会先把缓冲区刷下去，保证「刚发生的事」一定在结果里。
     * **调用方负责放到 IO 线程**（一次最多读 2MB）。
     */
    fun snapshot(maxLines: Int = MAX_READ_LINES): Snapshot {
        flushBlocking(500L)
        val file = currentFile()
        if (file == null || !file.isFile) {
            return Snapshot(file?.absolutePath ?: "", emptyList(), 0, 0L)
        }
        val all = runCatching { file.readLines(Charsets.UTF_8) }.getOrDefault(emptyList())
        val tail = if (all.size > maxLines) all.subList(all.size - maxLines, all.size) else all
        return Snapshot(
            filePath = file.absolutePath,
            lines = tail.asReversed(),
            totalLines = all.size,
            totalBytes = file.length(),
        )
    }

    /** 整份当前日志（复制全部用），新的在前。 */
    fun fullTextNewestFirst(): List<String> {
        flushBlocking(500L)
        val file = currentFile() ?: return emptyList()
        if (!file.isFile) return emptyList()
        return runCatching {
            BufferedReader(file.reader(Charsets.UTF_8)).use { it.readLines() }.asReversed()
        }.getOrDefault(emptyList())
    }

    /** 清空：删掉所有 app-*.log，再写一行「已清空」作为新文件第一行。 */
    fun clear() {
        val dir = logDir ?: return
        ioLock.withLock {
            closeLocked()
            runCatching {
                dir.listFiles { f -> f.name.startsWith("app-") && f.name.endsWith(".log") }
                    ?.forEach { it.delete() }
            }
        }
        i(TAG, "日志已清空（用户操作）")
        flushBlocking(500L)
    }

    /** 启动时清旧：超过 [KEEP_DAYS] 天的文件直接删。 */
    private fun purgeOld() {
        val dir = logDir ?: return
        val cutoff = System.currentTimeMillis() - KEEP_DAYS * 24L * 60L * 60L * 1000L
        val files = dir.listFiles { f -> f.name.startsWith("app-") && f.name.endsWith(".log") } ?: return
        var removed = 0
        files.forEach { f ->
            if (f.isFile && f.lastModified() < cutoff) {
                if (runCatching { f.delete() }.getOrDefault(false)) removed++
            }
        }
        if (removed > 0) i(TAG, "清理过期日志 $removed 个（保留 $KEEP_DAYS 天）")
    }
}
