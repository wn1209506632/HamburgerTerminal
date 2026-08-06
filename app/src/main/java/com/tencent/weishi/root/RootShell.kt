package com.tencent.weishi.root

import android.util.Base64
import com.tencent.weishi.util.AppLog
import com.tencent.weishi.util.ShellEscape
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit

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
    private const val SU_PROBE_TIMEOUT_MS = 1_500L

    private var cachedAvailable: Boolean? = null

    /** `su -c` 单次命令用前缀（KSU 上常仅需普通 `su`）。 */
    @Volatile
    private var cachedSuRootArgv: Array<String>? = null

    /** 交互式终端用：优先 mount-master，与文件管理器所见真实路径一致。 */
    @Volatile
    private var cachedSuInteractiveArgv: Array<String>? = null

    private val suArgvLock = Any()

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
        synchronized(suArgvLock) {
            cachedSuRootArgv?.let { return it.copyOf() }
            val path = resolveSu()
            val computed = computeSuRootArgvNoCache(path)
            cachedSuRootArgv = computed
            return computed.copyOf()
        }
    }

    /**
     * 供 [ProcessBuilder] 启动的交互式 root shell（无 `-c`）。
     * 与 [suRootArgv] 不同：此处**优先** `-mm` / `--mount-master`，避免脚本在应用私有挂载里
     * 「看得见列目录、rm 却找不到文件」。
     */
    fun suInteractiveArgv(): Array<String> {
        cachedSuInteractiveArgv?.let { return it.copyOf() }
        synchronized(suArgvLock) {
            cachedSuInteractiveArgv?.let { return it.copyOf() }
            val path = resolveSu()
            val computed = computeSuArgvPreferMountMaster(path)
            cachedSuInteractiveArgv = computed
            AppLog.i(TAG, "su interactive argv: ${computed.joinToString(" ")}")
            return computed.copyOf()
        }
    }

    /** 兼容旧调用：仅返回 su 可执行文件路径（[suRootArgv] 的首个元素）。 */
    fun suExecutablePath(): String = suRootArgv()[0]

    /**
     * `su -c` 与交互式 shell 均优先 mount-master（-mm），否则 root 仍在应用私有挂载里，
     * 脚本/列目录无法访问真实 `/`、`/system` 等（KSU/Magisk 常见）。
     */
    private fun computeSuRootArgvNoCache(path: String): Array<String> =
        computeSuArgvProbeOrder(path, suArgvCandidatesPreferMountMaster(path))

    private fun computeSuArgvPreferMountMaster(path: String): Array<String> =
        computeSuArgvProbeOrder(path, suArgvCandidatesPreferMountMaster(path))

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

    private fun computeSuArgvProbeOrder(path: String, order: List<List<String>>): Array<String> {
        for (prefix in order) {
            val full = ArrayList<String>(prefix.size + 2)
            full.addAll(prefix)
            full.add("-c")
            full.add("id")
            val r = execArgvProcess(full, timeoutMs = SU_PROBE_TIMEOUT_MS)
            if (r.exitCode == 0 && r.stdout.contains("uid=0")) {
                return prefix.toTypedArray()
            }
        }
        return arrayOf(path)
    }

    fun shellSingleQuote(path: String): String = ShellEscape.shellSingleQuote(path)

    fun isAvailable(): Boolean {
        cachedAvailable?.let { return it }
        // SP 缓存快速路径：非 root 设备直接返回 false，不产生任何子进程
        val cached = SuResolver.isRootedCached()
        if (cached != null) {
            cachedAvailable = cached
            return cached
        }
        SuResolver.ensureInitialized()
        val ok = try {
            val r = execSuRaw("id", timeoutMs = 1_500)
            r.exitCode == 0 && r.stdout.contains("uid=0")
        } catch (_: Exception) {
            false
        }
        cachedAvailable = ok
        return ok
    }

    fun invalidateCache() {
        cachedAvailable = null
        cachedSuRootArgv = null
        cachedSuInteractiveArgv = null
    }

    /** 后台预热交互式 su 前缀，缩短首次打开终端的等待。 */
    fun warmInteractiveSuCache() {
        com.tencent.weishi.util.AppExecutors.executeIo {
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
            val outBuf = StringBuilder()
            val errBuf = StringBuilder()
            tOut = Thread(
                {
                    try {
                        BufferedReader(InputStreamReader(process.inputStream, StandardCharsets.UTF_8)).use { br ->
                            var line: String?
                            while (br.readLine().also { line = it } != null) {
                                if (Thread.currentThread().isInterrupted) break
                                outBuf.append(line).append('\n')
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
                                errBuf.append(line).append('\n')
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
                process.destroyForcibly()
                tOut.interrupt()
                tErr.interrupt()
                tOut.join(READER_JOIN_MS)
                tErr.join(READER_JOIN_MS)
                ExecResult("", "timeout", -1)
            } else {
                tOut.join(READER_JOIN_MS)
                tErr.join(READER_JOIN_MS)
                ExecResult(outBuf.toString(), errBuf.toString(), process.exitValue())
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
