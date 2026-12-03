package com.tencent.weishi.core.root

import android.util.Base64
import com.tencent.weishi.core.common.AppLog
import com.tencent.weishi.core.common.ShellEscape
import java.io.BufferedReader
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 通过 `su -c` 与 Magisk/root 环境交互；失败时返回空结果，由上层回退普通 java.io.File。
 *
 * 在支持的 su（如 Magisk）上会自动加 `-mm`（全局 mount namespace），避免脚本只在应用私有挂载里改文件、真实 `/` 与系统分区不变。
 * 系统分区只读时仍需脚本内自行 `mount -o rw,remount`；此处不自动 remount 以降低风险。
 */
object RootShell {

    private const val TAG = "RootShell"
    private const val READER_JOIN_MS = 2_000L
    private const val DEFAULT_LIST_TIMEOUT_MS = 60_000L

    /**
     * 单次 su 前缀探针的上限。
     * 旧值是 1500ms，配合 6 个候选 + 全程持锁，最坏 9s；这里压到 1s。
     */
    private const val SU_PROBE_TIMEOUT_MS = 1_000L

    /** 前缀探测总预算：候选再多也只花这么久（要求 ≤2s，别把冷启动拖成多秒）。 */
    private const val SU_PROBE_TOTAL_BUDGET_MS = 2_000L

    /** 剩余预算低于这个值就不再试下一个候选，直接走通用 `su` 兜底。 */
    private const val SU_PROBE_MIN_STEP_MS = 800L

    /** 旁观线程等别人探测结果的上限；超过就先用通用 `su` 前缀返回，不陪着阻塞。 */
    private const val SU_PROBE_WAIT_MS = 2_500L

    /**
     * [isAvailable] 同步探测超时。
     * 旧值是 1500ms，首次启动时 Magisk 授权弹窗都点不完就被判成「没有 root」。
     * 这个值不能太大：部分调用点在主线程。
     */
    private const val AVAILABILITY_PROBE_TIMEOUT_MS = 2_000L

    /**
     * 负结果（不可用）在内存里的存活时间。
     * 一次超时（授权弹窗没点、su 守护进程重启）不等于「这台机器没有 root」，
     * 旧实现把 false 永久缓存，用户只能杀进程。
     */
    private const val NEGATIVE_AVAIL_TTL_MS = 10_000L

    /** Root 解压二进制在设备上的部署路径。 */
    const val ROOT_UNZIP_PATH = "/data/local/tmp/ht_unzip"

    @Volatile
    private var cachedAvailable: Boolean? = null

    /** [cachedAvailable] 的写入时间，用于负结果的短 TTL。 */
    @Volatile
    private var cachedAvailableAt: Long = 0L

    /** Root 类型缓存：magisk / kernelsu / apatch / unknown。 */
    @Volatile
    private var cachedRootType: String? = null

    /** 可用的 unzip 二进制路径缓存（系统 toybox unzip 或部署的内置二进制）。 */
    @Volatile
    private var cachedUnzipBin: String? = null

    /** `su -c` 单次命令用前缀（KSU 上常仅需普通 `su`）。 */
    @Volatile
    private var cachedSuRootArgv: Array<String>? = null

    /** 交互式终端用：优先 mount-master，与文件管理器所见真实路径一致。 */
    @Volatile
    private var cachedSuInteractiveArgv: Array<String>? = null

    /**
     * 前缀探测的并发控制：只做标志位，不做进程 IO。
     * 旧实现是 `synchronized(suArgvLock)` 把「6 个候选 × 1.5s」整段包在锁里，
     * 调用方又都跑在共享的 4 线程 IO 池上（双栏列目录 + 预加载），冷启动时
     * 最坏 9s 四个线程全堵在这一把锁上，表现就是「界面空白、点了没反应」。
     */
    private val suArgvLock = ReentrantLock()
    private val suArgvProbed = suArgvLock.newCondition()
    private var suArgvProbeInFlight = false

    private fun resolveSu(): String {
        SuResolver.ensureInitialized()
        return SuResolver.execSuBinary()
    }

    /**
     * 解析 `su` 的 argv 前缀（不含 `-c`）。
     * 优先探测 `-mm`（Magisk 全局 mount namespace），避免脚本在应用私有命名空间里改「假」根目录。
     */
    fun suRootArgv(): Array<String> {
        cachedSuRootArgv?.let { return it.copyOf() }
        // resolveSu() 会做 su 路径解析（含子进程），必须在拿锁之前完成，
        // 否则探测信号锁会被进程 IO 占住。
        val path = resolveSu()
        cachedSuRootArgv?.let { return it.copyOf() }
        return ensureSuArgvProbed(path)
    }

    /**
     * 供 [ProcessBuilder] 启动的交互式 root shell（无 `-c`）。
     * 与 [suRootArgv] 不同：此处**优先** `-mm` / `--mount-master`，避免脚本在应用私有挂载里
     * 「看得见列目录、rm 却找不到文件」。
     * 实现上两个入口共用同一次探测（候选顺序本来就一致），避免重复起子进程。
     */
    fun suInteractiveArgv(): Array<String> {
        cachedSuInteractiveArgv?.let { return it.copyOf() }
        val path = resolveSu()
        cachedSuInteractiveArgv?.let { return it.copyOf() }
        return ensureSuArgvProbed(path)
    }

    /** 兼容旧调用：仅返回 su 可执行文件路径（[suRootArgv] 的首个元素）。 */
    fun suExecutablePath(): String = suRootArgv()[0]

    /**
     * 单飞（single-flight）：只有抢到探测权的线程做进程 IO，总预算 ≤ [SU_PROBE_TOTAL_BUDGET_MS]；
     * 其余线程最多等 [SU_PROBE_WAIT_MS]，等不到就先用通用 `su` 前缀返回
     * （和探测整体失败时的兜底完全一致），绝不陪着把 IO 池耗干。
     */
    private fun ensureSuArgvProbed(path: String): Array<String> {
        var owner = false
        suArgvLock.withLock {
            cachedSuRootArgv?.let { return it.copyOf() }
            if (!suArgvProbeInFlight) {
                suArgvProbeInFlight = true
                owner = true
            }
        }

        if (owner) {
            var computed = arrayOf(path)
            try {
                computed = computeSuArgvProbeOrder(path, suArgvCandidatesPreferMountMaster(path))
            } finally {
                suArgvLock.withLock {
                    cachedSuRootArgv = computed.copyOf()
                    cachedSuInteractiveArgv = computed.copyOf()
                    suArgvProbeInFlight = false
                    suArgvProbed.signalAll()
                }
                AppLog.i(TAG, "su argv probed: ${computed.joinToString(" ")}")
            }
            return computed.copyOf()
        }

        var left = SU_PROBE_WAIT_MS
        suArgvLock.withLock {
            try {
                while (cachedSuRootArgv == null && left > 0L) {
                    val start = System.nanoTime()
                    suArgvProbed.await(left, TimeUnit.MILLISECONDS)
                    val spent = (System.nanoTime() - start) / 1_000_000L
                    left -= if (spent > 0L) spent else 1L
                }
                cachedSuRootArgv?.let { return it.copyOf() }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        AppLog.w(TAG, "su argv probe still running, using generic prefix: $path")
        return arrayOf(path)
    }

    private fun suArgvCandidatesPreferMountMaster(path: String): List<List<String>> {
        val candidates = mutableListOf<List<String>>()
        fun add(prefix: List<String>) {
            if (prefix !in candidates) candidates.add(prefix)
        }
        add(listOf("su", "-mm"))
        add(listOf("su", "--mount-master"))
        if (path != "su") {
            add(listOf(path, "-mm"))
            add(listOf(path, "--mount-master"))
            add(listOf(path))
        }
        add(listOf("su"))
        return candidates
    }

    /**
     * 在总预算内逐个试候选前缀。
     * 旧实现每个候选 1.5s、最多 6 个，也就是说一次冷启动最多 9s 才返回；
     * 现在共享 [SU_PROBE_TOTAL_BUDGET_MS] 预算，预算耗尽立刻用通用 `su` 兜底返回，
     * 让调用方（双栏列目录）先跑起来 —— 前缀不完美顶多让某条命令失败回退普通 File API，
     * 比整块 UI 卡住好得多。
     */
    private fun computeSuArgvProbeOrder(path: String, order: List<List<String>>): Array<String> {
        val deadline = System.nanoTime() + SU_PROBE_TOTAL_BUDGET_MS * 1_000_000L
        for (prefix in order) {
            val left = (deadline - System.nanoTime()) / 1_000_000L
            if (left < SU_PROBE_MIN_STEP_MS) break
            val step = if (left < SU_PROBE_TIMEOUT_MS) left else SU_PROBE_TIMEOUT_MS
            val full = ArrayList<String>(prefix.size + 2)
            full.addAll(prefix)
            full.add("-c")
            full.add("id")
            val r = execArgvProcess(full, timeoutMs = step)
            if (r.exitCode == 0 && r.stdout.contains("uid=0")) {
                return prefix.toTypedArray()
            }
        }
        return arrayOf(path)
    }

    fun shellSingleQuote(path: String): String = ShellEscape.shellSingleQuote(path)

    fun isAvailable(): Boolean {
        val memCached = cachedAvailable
        if (memCached != null) {
            // 正结果常驻；负结果只保留 NEGATIVE_AVAIL_TTL_MS。
            // 旧实现连 false 都永久驻留：首次启动时 Magisk 授权弹窗还没点、
            // 探测超时判成 false，之后整个进程生命周期再也不会尝试 su，
            // 并且这个 false 还会被写进 SP 长期缓存，重启 App 也翻不了身。
            if (memCached) return true
            if (System.currentTimeMillis() - cachedAvailableAt < NEGATIVE_AVAIL_TTL_MS) return false
        }
        // SP 缓存快速路径：非 root 设备直接返回 false，不产生任何子进程。
        // 负结果由 SuResolver 侧按 10 分钟短 TTL 判定（过期返回 null → 这里会重探），
        // 并且每次 App 启动都会用长超时显式重探一次，所以它不会变成「永久没 root」。
        val spCached = SuResolver.isRootedCached()
        if (spCached != null) {
            cachedAvailable = spCached
            cachedAvailableAt = System.currentTimeMillis()
            return spCached
        }
        SuResolver.ensureInitialized()
        val ok = try {
            val r = execSuRaw("id", timeoutMs = AVAILABILITY_PROBE_TIMEOUT_MS)
            r.exitCode == 0 && r.stdout.contains("uid=0")
        } catch (_: Exception) {
            false
        }
        cachedAvailable = ok
        cachedAvailableAt = System.currentTimeMillis()
        return ok
    }

    fun invalidateCache() {
        cachedAvailable = null
        cachedAvailableAt = 0L
        cachedSuRootArgv = null
        cachedSuInteractiveArgv = null
    }

    /** 后台预热交互式 su 前缀，缩短首次打开终端的等待。 */
    fun warmInteractiveSuCache() {
        com.tencent.weishi.core.common.AppExecutors.executeIo {
            try {
                SuResolver.ensureInitialized()
                if (isAvailable()) {
                    suInteractiveArgv()
                }
            } catch (e: Exception) {
                AppLog.w(TAG, "warmInteractiveSuCache failed", e)
            }
        }
    }

    data class ExecResult(
        val stdout: String,
        val stderr: String,
        val exitCode: Int
    )

    fun execSu(command: String, timeoutMs: Long = 120_000): ExecResult =
        execSuRaw(command, timeoutMs)

    /**
     * 列目录（含隐藏项用 ls -1A）；路径不存在或失败返回空列表。
     */
    fun listNamesInDir(absoluteDir: String): List<String> {
        if (!isAvailable()) return emptyList()
        val path = shellSingleQuote(absoluteDir)
        val r = execSuRaw(
            "( cd $path 2>/dev/null && ls -1A ) 2>/dev/null || ls -1A $path 2>/dev/null || ls -1 $path 2>/dev/null",
            timeoutMs = 60_000
        )
        val lines = r.stdout.lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && it != "." && it != ".." }
        if (lines.isNotEmpty()) return lines
        if (r.exitCode == 0) return emptyList()
        return emptyList()
    }

    /** Java 无法判断时，用 root 检测是否为可读目录 */
    fun isDirectoryAsRoot(absolutePath: String): Boolean {
        if (!isAvailable()) return false
        val q = shellSingleQuote(absolutePath)
        val r = execSuRaw("[ -d $q ] && echo 1", timeoutMs = 8000)
        return r.stdout.trim() == "1"
    }

    fun copyRecursive(src: String, dstParent: String): Boolean {
        if (!isAvailable()) return false
        val s = shellSingleQuote(src)
        val d = shellSingleQuote(dstParent)
        val r = execSuRaw("cp -a $s $d/", timeoutMs = 300_000)
        return r.exitCode == 0
    }

    fun moveRecursive(src: String, dstParent: String): Boolean {
        if (!isAvailable()) return false
        val s = shellSingleQuote(src)
        val d = shellSingleQuote(dstParent)
        val r = execSuRaw("mv $s $d/", timeoutMs = 300_000)
        return r.exitCode == 0
    }

    fun deleteRecursive(path: String): Boolean {
        if (!isAvailable()) return false
        val p = shellSingleQuote(path)
        val r = execSuRaw("rm -rf $p", timeoutMs = 300_000)
        return r.exitCode == 0
    }

    fun chmod(path: String, octal: String): Boolean {
        if (!isAvailable()) return false
        val p = shellSingleQuote(path)
        val r = execSuRaw("chmod $octal $p", timeoutMs = 30_000)
        return r.exitCode == 0
    }

    /**
     * 在 root 上下文中读取文件前 [maxLen] 字节（应用进程无法读 /data/adb 等路径时用）。
     */
    fun readFilePrefixAsRoot(path: String, maxLen: Int = 4): ByteArray? {
        if (!isAvailable() || maxLen <= 0 || maxLen > 4096) return null
        val q = shellSingleQuote(path)
        val r = execSuRaw(
            "dd if=$q bs=1 count=$maxLen 2>/dev/null | base64 | tr -d '\r\n'",
            timeoutMs = 15_000
        )
        if (r.exitCode != 0 || r.stdout.isBlank()) return null
        return try {
            Base64.decode(r.stdout.trim(), Base64.DEFAULT)
        } catch (_: Exception) {
            null
        }
    }

    fun chown(path: String, userGroup: String): Boolean {
        if (!isAvailable()) return false
        val p = shellSingleQuote(path)
        val r = execSuRaw("chown $userGroup $p", timeoutMs = 30_000)
        return r.exitCode == 0
    }

    fun mkdir(path: String): Boolean {
        if (!isAvailable()) return false
        val p = shellSingleQuote(path)
        val r = execSuRaw("mkdir -p $p", timeoutMs = 30_000)
        return r.exitCode == 0
    }

    // ======================== Root 解压二进制管理 ========================

    /**
     * 检测 Root 方案类型：magisk / kernelsu / apatch / unknown。
     * 用于决定 SELinux 策略注入使用 magiskpolicy 还是 supolicy。
     */
    fun detectRootType(): String {
        cachedRootType?.let { return it }
        val r1 = execSuRaw("[ -f /data/adb/magisk/magiskpolicy ] && echo magisk", 3_000)
        if (r1.stdout.trim() == "magisk") { cachedRootType = "magisk"; return "magisk" }
        val r2 = execSuRaw("[ -f /data/adb/ksu/bin/supolicy ] && echo kernelsu", 3_000)
        if (r2.stdout.trim() == "kernelsu") { cachedRootType = "kernelsu"; return "kernelsu" }
        val r3 = execSuRaw("[ -f /data/adb/apatch/supolicy ] && echo apatch", 3_000)
        if (r3.stdout.trim() == "apatch") { cachedRootType = "apatch"; return "apatch" }
        cachedRootType = "unknown"
        return "unknown"
    }

    /**
     * 查找可用的 unzip 二进制路径。
     * 优先使用已部署的内置二进制（/data/local/tmp/ht_unzip），
     * 其次检测系统 toybox unzip（Android 8+ 基本都有）。
     */
    fun findUnzipBinary(): String? {
        cachedUnzipBin?.let { return it }
        // 1) 已部署的内置二进制
        val r1 = execSuRaw("[ -x $ROOT_UNZIP_PATH ] && echo ok", 3_000)
        if (r1.stdout.trim() == "ok") { cachedUnzipBin = ROOT_UNZIP_PATH; return ROOT_UNZIP_PATH }
        // 2) 系统 unzip（toybox/mksh）
        val r2 = execSuRaw("command -v unzip 2>/dev/null", 3_000)
        val sysUnzip = r2.stdout.trim()
        if (sysUnzip.isNotEmpty()) {
            // 验证能实际运行
            val r3 = execSuRaw("$sysUnzip -v 2>&1 | head -1", 5_000)
            if (r3.exitCode == 0) {
                cachedUnzipBin = sysUnzip
                AppLog.i(TAG, "Found system unzip: $sysUnzip")
                return sysUnzip
            }
        }
        AppLog.w(TAG, "No unzip binary found (neither bundled nor system)")
        return null
    }

    /**
     * 从 APK assets 复制解压二进制到 /data/local/tmp/ 并 chmod 755。
     * assets 中需存在 root_binaries/unzip（静态编译的 arm64/x86_64 二进制）。
     * @return true 表示部署成功或已有可用二进制。
     */
    fun prepareRootBin(context: android.content.Context): Boolean {
        if (!isAvailable()) return false
        // 已部署且可用？
        val check = execSuRaw("[ -x $ROOT_UNZIP_PATH ] && $ROOT_UNZIP_PATH -v 2>&1 | head -1", 5_000)
        if (check.exitCode == 0) return true
        // /data/local/tmp 可写？
        val tmpCheck = execSuRaw("test -w /data/local/tmp && echo ok", 3_000)
        if (tmpCheck.stdout.trim() != "ok") {
            AppLog.w(TAG, "prepareRootBin: /data/local/tmp not writable")
            return false
        }
        // 从 assets 复制到 app cache，再 su cp 到 /data/local/tmp
        return try {
            val assetStream = context.assets.open("root_binaries/unzip")
            val cacheBin = File(context.cacheDir, "ht_unzip_bin")
            cacheBin.outputStream().use { out -> assetStream.use { it.copyTo(out) } }
            val srcQ = shellSingleQuote(cacheBin.absolutePath)
            val cpR = execSuRaw("cp $srcQ $ROOT_UNZIP_PATH && chmod 755 $ROOT_UNZIP_PATH", 10_000)
            runCatching { cacheBin.delete() }
            if (cpR.exitCode == 0) {
                cachedUnzipBin = ROOT_UNZIP_PATH
                AppLog.i(TAG, "Deployed bundled unzip to $ROOT_UNZIP_PATH")
                true
            } else {
                AppLog.w(TAG, "prepareRootBin: deploy failed: ${cpR.stdout}")
                false
            }
        } catch (e: IOException) {
            AppLog.d(TAG, "prepareRootBin: no bundled unzip in assets (expected on first run)")
            false
        }
    }

    /**
     * 清理部署的临时二进制文件。App 退出时调用。
     */
    fun cleanupRootBin() {
        if (!isAvailable()) return
        execSuRaw("rm -f $ROOT_UNZIP_PATH", 5_000)
        cachedUnzipBin = null
    }

    /**
     * 通过管道将 InputStream 数据传递给 su 进程的标准输入。
     * 用于 Tier4 管道流式解压：Java 读压缩包 → pipe → su 进程内 unzip 从 stdin 读取解压。
     *
     * @param command su -c 执行的命令（从 stdin 读取数据）
     * @param stdin 提供给 su 进程标准输入的数据流
     * @param timeoutMs 超时毫秒
     */
    fun execPipeSu(command: String, stdin: InputStream, timeoutMs: Long = 120_000): ExecResult {
        val prefix = suRootArgv()
        val argv = ArrayList<String>(prefix.size + 2)
        prefix.forEach { argv.add(it) }
        argv.add("-c")
        argv.add(command)
        var proc: Process? = null
        var tOut: Thread? = null
        var tErr: Thread? = null
        var tIn: Thread? = null
        return try {
            val safeTimeout = timeoutMs.coerceIn(1_000L, 600_000L)
            val pb = ProcessBuilder(argv)
            pb.redirectErrorStream(false)
            pb.environment()["PATH"] = SuResolver.rootPathEnv()
            proc = pb.start()
            val process = proc
            val outBuf = OutBuf()
            val errBuf = OutBuf()
            // stdin 写入线程
            tIn = Thread({
                try {
                    process.outputStream.use { os -> stdin.copyTo(os) }
                } catch (_: Exception) {}
            }, "rootshell-pipe-in").apply { isDaemon = true }
            tOut = Thread({
                try {
                    BufferedReader(InputStreamReader(process.inputStream, StandardCharsets.UTF_8)).use { br ->
                        var line: String?
                        while (br.readLine().also { line = it } != null) {
                            if (Thread.currentThread().isInterrupted) break
                            line?.let { outBuf.appendLine(it) }
                        }
                    }
                } catch (_: Exception) {}
            }, "rootshell-pipe-out").apply { isDaemon = true }
            tErr = Thread({
                try {
                    BufferedReader(InputStreamReader(process.errorStream, StandardCharsets.UTF_8)).use { br ->
                        var line: String?
                        while (br.readLine().also { line = it } != null) {
                            if (Thread.currentThread().isInterrupted) break
                            line?.let { errBuf.appendLine(it) }
                        }
                    }
                } catch (_: Exception) {}
            }, "rootshell-pipe-err").apply { isDaemon = true }
            tIn.start()
            tOut.start()
            tErr.start()
            val finished = process.waitFor(safeTimeout, TimeUnit.MILLISECONDS)
            if (!finished) {
                AppLog.w(TAG, "execPipeSu timeout (${safeTimeout}ms)")
                // 超时语义：reader 线程可能还没退出，缓冲随时会被追加写。
                // 先销毁进程，再把缓冲标记为「已丢弃」（之后的 append 全部无效），
                // 最后用 READER_JOIN_MS 做二次超时等 reader 退出 —— 绝不让调用方
                // 读到一个仍在被写的数据，也绝不返回半截输出。
                process.destroyForcibly()
                outBuf.discard()
                errBuf.discard()
                tIn?.interrupt(); tOut?.interrupt(); tErr?.interrupt()
                tOut?.join(READER_JOIN_MS); tErr?.join(READER_JOIN_MS)
                ExecResult("", "timeout", -1)
            } else {
                tIn?.join(READER_JOIN_MS)
                tOut?.join(READER_JOIN_MS)
                tErr?.join(READER_JOIN_MS)
                ExecResult(outBuf.text(), errBuf.text(), process.exitValue())
            }
        } catch (e: Exception) {
            AppLog.e(TAG, "execPipeSu failed", e)
            proc?.destroyForcibly()
            tIn?.interrupt(); tOut?.interrupt(); tErr?.interrupt()
            ExecResult("", e.message ?: "error", -1)
        }
    }

    /**
     * SELinux 临时策略注入：允许 su/magisk 域写入 adb_data_file。
     * 利用 magiskpolicy --live / supolicy --live 实时注入内存临时规则，
     * 无需重启、不修改系统永久策略、重启后自动失效。
     *
     * @return true 表示注入成功（后续 su 操作可写入 /data/adb/）
     */
    fun injectAdbDataAllowRule(): Boolean {
        if (!isAvailable()) return false
        val rootType = detectRootType()
        val policyTool = when (rootType) {
            "magisk" -> "/data/adb/magisk/magiskpolicy"
            "kernelsu" -> "/data/adb/ksu/bin/supolicy"
            "apatch" -> "/data/adb/apatch/supolicy"
            else -> {
                // 未知 root 类型，尝试两个路径
                val r1 = execSuRaw("[ -f /data/adb/magisk/magiskpolicy ] && echo magisk", 3_000)
                if (r1.stdout.trim() == "magisk") "/data/adb/magisk/magiskpolicy"
                else {
                    val r2 = execSuRaw("[ -f /data/adb/ksu/bin/supolicy ] && echo ksu", 3_000)
                    if (r2.stdout.trim() == "ksu") "/data/adb/ksu/bin/supolicy" else null
                }
            }
        }
        if (policyTool == null) {
            AppLog.w(TAG, "injectAdbDataAllowRule: no policy tool found (rootType=$rootType)")
            return false
        }
        val rules = "allow su adb_data_file dir { write add_name create remove_name }; " +
            "allow su adb_data_file file { write create unlink }; " +
            "allow magisk adb_data_file dir { write add_name create remove_name }; " +
            "allow magisk adb_data_file file { write create unlink }"
        val q = shellSingleQuote(rules)
        val cmd = "$policyTool --live $q 2>&1"
        AppLog.i(TAG, "injectAdbDataAllowRule: executing via $policyTool")
        val r = execSuRaw(cmd, 15_000)
        if (r.exitCode == 0) {
            AppLog.i(TAG, "injectAdbDataAllowRule: succeeded via $policyTool")
            return true
        }
        AppLog.w(TAG, "injectAdbDataAllowRule: failed (exitCode=${r.exitCode}): ${r.stdout}")
        return false
    }

    data class StatResult(
        val size: Long,
        /** Java epoch millis */
        val mtimeMs: Long,
        val isDirectory: Boolean,
        val permissionOctal: String?
    )

    /** 单次 su 下列出一层目录的元数据（避免对每个文件单独 stat）。 */
    data class RootedDirEntry(
        val name: String,
        val sizeBytes: Long,
        val mtimeMs: Long,
        val isDirectory: Boolean,
        val permissionOctal: String?
    )

    /**
     * 读取文件元数据（一次 stat：大小|秒|类型|权限，避免二次 su）。
     */
    fun statFile(path: String): StatResult? {
        if (!isAvailable()) return null
        val q = shellSingleQuote(path)
        val r = execSuRaw(
            "stat -c '%s|%Y|%F|%a' $q 2>/dev/null || " +
                "busybox stat -c '%s|%Y|%F|%a' $q 2>/dev/null || " +
                "toybox stat -c '%s|%Y|%F|%a' $q 2>/dev/null",
            timeoutMs = 20_000
        )
        if (r.exitCode != 0 || r.stdout.isBlank()) return null
        val line = r.stdout.trim().lines().firstOrNull() ?: return null
        return parseStatLine(line)
    }

    /**
     * 在单个 root shell 内枚举一层目录：优先 `cd` + `ls`（比 find 快、对部分挂载点更稳），失败再回退 find。
     */
    fun listDirEntriesAsRoot(absoluteDir: String): List<RootedDirEntry> {
        if (!isAvailable()) return emptyList()
        val q = shellSingleQuote(absoluteDir)

        // 禁止 ls | while：管道右侧常在非 root 子 shell，KSU 下列 `/` 会得到空列表
        val lsAp = execSuRaw("ls -1Ap $q 2>/dev/null", timeoutMs = DEFAULT_LIST_TIMEOUT_MS)
        if (lsAp.stdout.isNotBlank()) {
            val quick = parseLs1ApLines(lsAp.stdout)
            if (quick.isNotEmpty()) return enrichEntriesBatchStat(absoluteDir, quick)
        }
        val lsA = execSuRaw("ls -1A $q 2>/dev/null", timeoutMs = DEFAULT_LIST_TIMEOUT_MS)
        if (lsA.stdout.isNotBlank()) {
            val quick = parseLs1ALines(lsA.stdout)
            if (quick.isNotEmpty()) return enrichEntriesBatchStat(absoluteDir, quick)
        }

        // stat 失败时不再丢弃条目：用 -d/-L 回退，避免 /data/adb 等路径因 stat 异常从列表消失
        val statTry =
            "__line=\$(stat -c '%s|%Y|%F|%a' \"\$__bn\" 2>/dev/null) || " +
                "__line=\$(busybox stat -c '%s|%Y|%F|%a' \"\$__bn\" 2>/dev/null) || " +
                "__line=\$(toybox stat -c '%s|%Y|%F|%a' \"\$__bn\" 2>/dev/null); "
        val statFallback =
            "if [ -z \"\$__line\" ]; then " +
                "if [ -d \"\$__bn\" ]; then __line='0|0|directory|'; " +
                "elif [ -L \"\$__bn\" ] || [ -e \"\$__bn\" ]; then __line='0|0|regular file|'; " +
                "else __line='0|0|regular file|'; fi; fi; "
        // 管道右侧 while 常在子 shell 中且 cwd 不是目标目录，必须先 cd $q，否则相对名的 stat/-d 会判成普通文件（灰色点不进）
        val innerLoopCd =
            "[ -z \"\$__bn\" ] && continue; " +
                "cd $q 2>/dev/null || continue; " +
                statTry +
                statFallback +
                "printf '%s\\037%s\\n' \"\$__bn\" \"\$__line\"; "

        val statTryAbs =
            "__line=\$(stat -c '%s|%Y|%F|%a' \"\$__p\" 2>/dev/null) || " +
                "__line=\$(busybox stat -c '%s|%Y|%F|%a' \"\$__p\" 2>/dev/null) || " +
                "__line=\$(toybox stat -c '%s|%Y|%F|%a' \"\$__p\" 2>/dev/null); "
        val statFallbackAbs =
            "if [ -z \"\$__line\" ]; then " +
                "if [ -d \"\$__p\" ]; then __line='0|0|directory|'; " +
                "elif [ -L \"\$__p\" ] || [ -e \"\$__p\" ]; then __line='0|0|regular file|'; " +
                "else __line='0|0|regular file|'; fi; fi; "
        val innerLoopFind =
            "[ -z \"\$__p\" ] && continue; " +
                statTryAbs +
                statFallbackAbs +
                "__bn=\$(basename \"\$__p\"); " +
                "printf '%s\\037%s\\n' \"\$__bn\" \"\$__line\"; "

        val viaCdLs =
            "ls -1A $q 2>/dev/null | while IFS= read -r __bn; do $innerLoopCd done"
        var r = execSuRaw(viaCdLs, timeoutMs = DEFAULT_LIST_TIMEOUT_MS)
        if (r.stdout.isBlank()) {
            val viaFind =
                "find $q -mindepth 1 -maxdepth 1 2>/dev/null | while IFS= read -r __p; do $innerLoopFind done"
            r = execSuRaw(viaFind, timeoutMs = DEFAULT_LIST_TIMEOUT_MS)
        }
        if (r.exitCode == -1 && r.stderr == "timeout") {
            AppLog.w(TAG, "listDirEntriesAsRoot timeout: $absoluteDir")
            return emptyList()
        }
        if (r.stdout.isBlank()) return emptyList()
        val sep = '\u001f'
        val out = ArrayList<RootedDirEntry>(128)
        for (line in r.stdout.lineSequence()) {
            val t = line.trimEnd()
            if (t.isEmpty()) continue
            val u = t.indexOf(sep)
            if (u <= 0 || u >= t.lastIndex) continue
            val name = t.substring(0, u)
            val statLine = t.substring(u + 1)
            val st = parseStatLine(statLine)
                ?: StatResult(
                    size = 0L,
                    mtimeMs = 0L,
                    isDirectory = true,
                    permissionOctal = null
                )
            out.add(
                RootedDirEntry(
                    name = name,
                    sizeBytes = if (st.isDirectory) 0L else st.size,
                    mtimeMs = st.mtimeMs,
                    isDirectory = st.isDirectory,
                    permissionOctal = st.permissionOctal
                )
            )
        }
        return out
    }

    /** `ls -1Ap`：目录名以 `/` 结尾，无管道、单次 su。 */
    private fun parseLs1ApLines(stdout: String): List<RootedDirEntry> {
        val out = ArrayList<RootedDirEntry>(64)
        for (raw in stdout.lineSequence()) {
            var t = raw.trim()
            if (t.isEmpty() || t == "." || t == ".." || t == "./" || t == "../") continue
            val isDir = t.endsWith("/")
            if (isDir) t = t.dropLast(1)
            if (t.isEmpty()) continue
            out.add(
                RootedDirEntry(
                    name = t,
                    sizeBytes = 0L,
                    mtimeMs = 0L,
                    isDirectory = isDir,
                    permissionOctal = null
                )
            )
        }
        return out
    }

    /** `ls -1A` 仅收集文件名；类型/时间/大小由 [enrichEntriesBatchStat] 一次 stat 补齐。 */
    private fun parseLs1ALines(stdout: String): List<RootedDirEntry> {
        val out = ArrayList<RootedDirEntry>(64)
        for (raw in stdout.lineSequence()) {
            val name = raw.trim()
            if (name.isEmpty() || name == "." || name == "..") continue
            out.add(
                RootedDirEntry(
                    name = name,
                    sizeBytes = 0L,
                    mtimeMs = 0L,
                    isDirectory = false,
                    permissionOctal = null
                )
            )
        }
        return out
    }

    /**
     * 单次 su + 批量 stat（避免 ls|while，也避免每项一次 su）。
     * 根目录条目少，对列表速度影响可忽略。
     */
    private fun enrichEntriesBatchStat(
        absoluteDir: String,
        entries: List<RootedDirEntry>
    ): List<RootedDirEntry> {
        if (entries.isEmpty()) return entries
        val q = shellSingleQuote(absoluteDir)
        val statArgs = entries.joinToString(" ") { shellSingleQuote(it.name) }
        val r = execSuRaw(
            "cd $q 2>/dev/null && stat -c '%n|%s|%Y|%F|%a' $statArgs 2>/dev/null",
            timeoutMs = 20_000
        )
        if (r.stdout.isBlank()) return entries

        val meta = HashMap<String, StatResult>(entries.size)
        for (line in r.stdout.lineSequence()) {
            val t = line.trim()
            if (t.isEmpty()) continue
            val pipe = t.indexOf('|')
            if (pipe <= 0) continue
            val name = t.substring(0, pipe)
            val st = parseStatLine(t.substring(pipe + 1)) ?: continue
            meta[name] = st
        }
        if (meta.isEmpty()) return entries

        return entries.map { e ->
            val st = meta[e.name]
            if (st == null) {
                e
            } else {
                RootedDirEntry(
                    name = e.name,
                    sizeBytes = if (st.isDirectory) 0L else st.size,
                    mtimeMs = st.mtimeMs,
                    isDirectory = e.isDirectory || st.isDirectory,
                    permissionOctal = st.permissionOctal
                )
            }
        }
    }

    private fun parseStatLine(line: String): StatResult? {
        val parts = line.split('|')
        if (parts.size < 3) return null
        return try {
            val size = parts[0].trim().toLong()
            var sec = parts[1].trim().toLong()
            // 秒级时间戳合理范围（1970–2100），异常值多为解析/实现差异，避免列表显示成 2070 年等
            if (sec < 0L || sec > 4102444800L) sec = 0L
            val typeStr = parts[2].trim().lowercase()
            // 符号链接常指向目录（如 /data/adb），按可进入目录处理以便双栏进入子路径
            val isDir = typeStr.contains("directory") || typeStr == "dir" ||
                typeStr.contains("symbolic link") || typeStr.contains("symlink")
            val perm = parts.getOrNull(3)?.trim()?.ifEmpty { null }
            StatResult(
                size = size,
                mtimeMs = sec * 1000L,
                isDirectory = isDir,
                permissionOctal = perm
            )
        } catch (_: Exception) {
            null
        }
    }

    fun statPermissions(path: String): String? {
        if (!isAvailable()) return null
        val p = shellSingleQuote(path)
        val r = execSuRaw("stat -c '%a %U:%G' $p 2>/dev/null || busybox stat -c '%a %U:%G' $p 2>/dev/null", timeoutMs = 15_000)
        return if (r.exitCode == 0) r.stdout.trim().lines().firstOrNull() else null
    }

    private fun execSuRaw(command: String, timeoutMs: Long): ExecResult {
        val prefix = suRootArgv()
        val argv = ArrayList<String>(prefix.size + 2)
        prefix.forEach { argv.add(it) }
        argv.add("-c")
        argv.add(command)
        return execArgvProcess(argv, timeoutMs)
    }

    /**
     * 线程安全的输出缓冲。
     *
     * 旧实现是 reader 线程往裸 StringBuilder 里 append、主线程 `join(2s)` 之后直接
     * toString()：join 是带超时的，reader 完全可能还活着没退出，于是两边并发读写
     * 同一个 StringBuilder —— 读到半截行、字符串错位，极端情况下 StringBuilder
     * 扩容与读取交错还会抛 StringIndexOutOfBounds（表现为列表里出现乱码文件名）。
     * 现在写侧统一进锁；超时路径直接 discard()，此后所有 append 被丢弃，
     * 读侧拿到空串 + 明确的 "timeout" 错误，而不是半截数据。
     */
    private class OutBuf {
        private val sb = StringBuilder()
        private var discarded = false

        @Synchronized
        fun appendLine(line: String) {
            if (!discarded) sb.append(line).append('\n')
        }

        @Synchronized
        fun discard() {
            discarded = true
            sb.setLength(0)
        }

        @Synchronized
        fun text(): String = if (discarded) "" else sb.toString()
    }

    /** 直接执行已拼好的 argv（用于解析 su 前缀时避免递归 [suRootArgv]）。 */
    private fun execArgvProcess(argv: List<String>, timeoutMs: Long): ExecResult {
        var proc: Process? = null
        var tOut: Thread? = null
        var tErr: Thread? = null
        return try {
            val safeTimeout = timeoutMs.coerceIn(1_000L, 300_000L)
            val pb = ProcessBuilder(argv)
            pb.redirectErrorStream(false)
            pb.environment()["PATH"] = SuResolver.rootPathEnv()
            proc = pb.start()
            val process = proc
            val outBuf = OutBuf()
            val errBuf = OutBuf()
            tOut = Thread(
                {
                    try {
                        BufferedReader(InputStreamReader(process.inputStream, StandardCharsets.UTF_8)).use { br ->
                            var line: String?
                            while (br.readLine().also { line = it } != null) {
                                if (Thread.currentThread().isInterrupted) break
                                line?.let { outBuf.appendLine(it) }
                            }
                        }
                    } catch (_: Exception) {
                    }
                },
                "rootshell-out"
            ).apply { isDaemon = true }
            tErr = Thread(
                {
                    try {
                        BufferedReader(InputStreamReader(process.errorStream, StandardCharsets.UTF_8)).use { br ->
                            var line: String?
                            while (br.readLine().also { line = it } != null) {
                                if (Thread.currentThread().isInterrupted) break
                                line?.let { errBuf.appendLine(it) }
                            }
                        }
                    } catch (_: Exception) {
                    }
                },
                "rootshell-err"
            ).apply { isDaemon = true }
            tOut.start()
            tErr.start()
            val finished = process.waitFor(safeTimeout, TimeUnit.MILLISECONDS)
            if (!finished) {
                AppLog.w(TAG, "su command timeout (${safeTimeout}ms): ${argv.joinToString(" ")}")
                // 顺序很关键：先销毁进程 → 再丢弃缓冲（挡住后续 append）→ 最后才 join。
                // 旧实现在 join 之后仍然读 StringBuilder，reader 没退出时就是数据竞争。
                process.destroyForcibly()
                outBuf.discard()
                errBuf.discard()
                tOut.interrupt()
                tErr.interrupt()
                tOut.join(READER_JOIN_MS)
                tErr.join(READER_JOIN_MS)
                ExecResult("", "timeout", -1)
            } else {
                tOut.join(READER_JOIN_MS)
                tErr.join(READER_JOIN_MS)
                // 进程已退出 → reader 很快会 EOF；即便 join 超时，text() 也是一致的快照
                ExecResult(outBuf.text(), errBuf.text(), process.exitValue())
            }
        } catch (e: Exception) {
            AppLog.e(TAG, "execArgvProcess failed", e)
            proc?.destroyForcibly()
            tOut?.interrupt()
            tErr?.interrupt()
            ExecResult("", e.message ?: "error", -1)
        }
    }
}
