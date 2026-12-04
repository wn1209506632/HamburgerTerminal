package com.tencent.weishi.core.terminal.pty

/**
 * PTY 输出的日志化工具（P0 排查用）。
 *
 * 为什么单独抽一个纯 Kotlin 对象：这里全是**纯函数**，可以在 JVM 单测里钉死格式，
 * 不依赖 Android（`core/terminal` 是 library 模块，单测跑在 app 的 test 源集里）。
 *
 * 背景（这次 P0 的教训）：Termux 的 `TerminalSession` **不暴露**子进程的原始字节流 ——
 * 读线程把字节塞进 package-private 的 `ByteQueue`，主线程 handler 再 `emulator.append()`，
 * 全程没有回调能拿到 byte[]。唯一稳定可读的是 `emulator.screen.transcriptText`（VT 序列
 * 已被 emulator 消费成文本）。所以「PTY 原始输出」在这里的语义是：
 * **子进程写进 PTY、被 emulator 渲染出来的文本**，我们对它做 UTF-8 字节 + 十六进制双格式。
 * 定位 `su: invalid uid/gid`、`Permission denied`、`exec(...) failed` 这类错误，够用。
 *
 * 另一半背景：Termux 在会话退出时**自己**往屏幕里塞一行
 * `\r\n[Process completed (code 255) - press Enter]`，然后才回调 `onSessionFinished`。
 * 于是 `onTextChanged` 一定会被触发一次、看起来「有输出=true」—— 这不是子进程的输出，
 * 是 Termux 的挽联。见 [stripExitBanner]。
 */
object PtyLogFormat {

    /** 现场日志的上限：前 512 字节 / 后 512 字节。 */
    const val LIMIT = 512

    /** Termux 退出时自己追加的那行（`TerminalSession$MainThreadHandler`，MSG_PROCESS_EXITED）。 */
    private val EXIT_BANNER = Regex("""\r?\n?\[Process completed(?: \([^)]*\))? - press Enter]\s*$""")

    /** 去掉 Termux 的挽联，剩下的才是子进程真的吐出来的东西。 */
    fun stripExitBanner(text: String): String = EXIT_BANNER.replace(text, "")

    /**
     * 「子进程真的有输出吗」。
     *
     * 关键：不能拿 `onTextChanged` 有没有被调用当判据 —— 挽联也会触发它。
     * 必须把挽联剥掉再判断。（朋友的机器上日志写着「有输出=true」，实际一个字节都没有，
     * 就是被这行挽联骗的。）
     */
    fun hasRealOutput(transcript: String?): Boolean =
        stripExitBanner(transcript.orEmpty()).any { !it.isWhitespace() }

    /** 取前 [limit] 个字符对应的 UTF-8 字节。 */
    fun headBytes(text: String, limit: Int = LIMIT): ByteArray =
        text.orEmpty().take(limit).toByteArray(Charsets.UTF_8)

    /** 取后 [limit] 个字符对应的 UTF-8 字节。 */
    fun tailBytes(text: String, limit: Int = LIMIT): ByteArray {
        val t = text.orEmpty()
        return t.substring(t.length - minOf(limit, t.length)).toByteArray(Charsets.UTF_8)
    }

    /**
     * 可打印形式：控制字符与高位字节转 `\xNN`，保留 `\n` `\t`，`\r` 显式写出来
     * （PTY 里的换行是 `\r\n` 还是 `\n`，是判断「是不是真 tty」的一条证据）。
     */
    fun printable(bytes: ByteArray, limit: Int = LIMIT): String {
        val sb = StringBuilder(minOf(bytes.size, limit) * 2)
        for (i in 0 until minOf(bytes.size, limit)) {
            val b = bytes[i].toInt() and 0xFF
            when {
                b == '\n'.code -> sb.append("\\n")
                b == '\t'.code -> sb.append("\\t")
                b == '\r'.code -> sb.append("\\r")
                b in 0x20..0x7E -> sb.append(b.toChar())
                else -> sb.append("\\x").append(HEX[b shr 4]).append(HEX[b and 0x0F])
            }
        }
        return sb.toString()
    }

    /**
     * 一行式转义：可打印字符原样，其余（控制字符 / 换行 / 高位字节）转 `\xNN`。
     *
     * 换行也转义，好处：一条日志一行、可直接 grep，还能一眼看出 PTY 的换行是
     * `\x0d\x0a` 还是 `\x0a`（判断「是不是真 tty」的一条证据）。
     */
    fun oneLine(bytes: ByteArray, limit: Int = LIMIT): String {
        val n = minOf(bytes.size, limit)
        val sb = StringBuilder(n * 2)
        for (i in 0 until n) {
            val b = bytes[i].toInt() and 0xFF
            if (b in 0x20..0x7E) sb.append(b.toChar())
            else sb.append("\\x").append(HEX[b shr 4]).append(HEX[b and 0x0F])
        }
        return sb.toString()
    }

    /** 十六进制转储：每行 16 字节，偏移 + 字节 + ASCII 列。 */
    fun hexDump(bytes: ByteArray, limit: Int = LIMIT): String {
        val n = minOf(bytes.size, limit)
        if (n == 0) return "(空)"
        val sb = StringBuilder(n * 4)
        var off = 0
        while (off < n) {
            sb.append(off.toString(16).padStart(4, '0')).append(": ")
            val end = minOf(off + 16, n)
            for (i in off until off + 16) {
                if (i < end) {
                    val b = bytes[i].toInt() and 0xFF
                    sb.append(HEX[b shr 4]).append(HEX[b and 0x0F]).append(' ')
                } else {
                    sb.append("   ")
                }
            }
            sb.append(' ')
            for (i in off until end) {
                val b = bytes[i].toInt() and 0xFF
                sb.append(if (b in 0x20..0x7E) b.toChar() else '.')
            }
            if (end < n) sb.append('\n')
            off = end
        }
        return sb.toString()
    }

    /** 日志里的完整一段：可打印 + 十六进制双格式。 */
    fun describe(label: String, bytes: ByteArray): String = buildString {
        append(label)
        append(" 字节=").append(bytes.size)
        append("\n  可打印: ").append(printable(bytes))
        append("\n  hex:\n").append(hexDump(bytes).prependIndent("    "))
    }

    private val HEX = "0123456789abcdef".toCharArray()
}

/**
 * 一次会话的输出采样器：抓「首 [limit] 字节」和「退出前最后 [limit] 字节」。
 *
 * 只在**需要**的时候读 transcript（读它要拼一整屏字符串，很贵）：
 * - [needsHead] 为 true 时才采第一次，采到就不再读；
 * - 退出时由 [onFinish] 采一次尾部。
 */
class PtyOutputTap(private val limit: Int = PtyLogFormat.LIMIT) {

    /** 第一段真实输出（UTF-8 字节，已剥掉 Termux 挽联）。 */
    var head: ByteArray? = null
        private set

    /** 退出前的最后一段输出。 */
    var tail: ByteArray? = null
        private set

    /** 子进程是否真的产出过东西（挽联不算）。 */
    var hasRealOutput: Boolean = false
        private set

    /** 第一段可打印文本，给「失败一句话总结」用（判断 exec( 之类的关键字）。 */
    var headText: String = ""
        private set

    val needsHead: Boolean get() = head == null

    /** 主线程每次 onTextChanged 调；内部只在还没采到 head 时真正干活。 */
    fun onText(transcript: String?) {
        if (head != null) return
        val real = PtyLogFormat.stripExitBanner(transcript.orEmpty())
        if (real.isBlank()) return // 只有挽联 / 空屏：不是真输出
        headText = real
        head = PtyLogFormat.headBytes(real, limit)
        hasRealOutput = head?.isNotEmpty() == true
    }

    /** 退出时调一次，采尾部并给出最终判定。 */
    fun onFinish(transcript: String?) {
        val real = PtyLogFormat.stripExitBanner(transcript.orEmpty())
        if (head == null && real.isNotBlank()) {
            headText = real
            head = PtyLogFormat.headBytes(real, limit)
        }
        tail = PtyLogFormat.tailBytes(real, limit)
        hasRealOutput = real.any { !it.isWhitespace() }
    }
}

/** 失败分类：比「退出码 X」多一句话，日志里直接写明是哪一段代码挂的。 */
enum class PtyFailureKind {
    /** 还没结束 / 正常。 */
    OK,

    /** `JNI.createSubprocess` 没起来进程（pid 无效）：/dev/ptmx 打不开、fork 失败。 */
    CREATE_FAILED,

    /** 子进程 exec 之前就死了（exit 255 = termux.c 里 `exit(-1)`：打开 /dev/pts/N 失败）。 */
    CHILD_PRE_EXEC,

    /** execvp 失败（路径不存在 / 不可执行）：termux.c 里 perror 后 `_exit(1)`。 */
    EXEC_FAILED,

    /** 程序自己退出（su 拒绝、sh 报错退出等）：有真实输出但语义是「跑起来了」。 */
    SHELL_EXIT,

    /** 被信号结束（负退出码）。主动 `stop()` 就是这个（-9），不算故障。 */
    KILLED,
}

/** 分类器（纯函数，单测覆盖）。 */
object PtyFailureClassifier {

    /** execvp 失败时 termux.c 打的文本前缀。 */
    private const val EXEC_MARK = "exec("

    fun classify(
        spawnPid: Int,
        exitStatus: Int,
        elapsedMs: Long,
        realOutput: Boolean,
        headText: String,
        fastExitMs: Long,
    ): PtyFailureKind {
        if (spawnPid <= 0 && exitStatus != 0) return PtyFailureKind.CREATE_FAILED
        if (exitStatus < 0) return PtyFailureKind.KILLED
        if (exitStatus == 255 && !realOutput) return PtyFailureKind.CHILD_PRE_EXEC
        if (headText.contains(EXEC_MARK) && elapsedMs <= fastExitMs) return PtyFailureKind.EXEC_FAILED
        if (exitStatus != 0) return PtyFailureKind.SHELL_EXIT
        return PtyFailureKind.OK
    }

    fun explain(kind: PtyFailureKind): String = when (kind) {
        PtyFailureKind.OK -> "正常结束"
        PtyFailureKind.CREATE_FAILED ->
            "createSubprocess 没创建出进程（pid<=0）：/dev/ptmx 打不开、grantpt/unlockpt/ptsname 失败，" +
                "或 fork 失败 —— 见 termux.c 里 \"Cannot open /dev/ptmx\" / \"Fork failed\""
        PtyFailureKind.CHILD_PRE_EXEC ->
            "子进程在 exec 之前就以 255 退出，且没有任何真实输出。" +
                "termux.c 的子进程分支里只有一处 exit(-1)：open(ptsname, O_RDWR) 打开 /dev/pts/N 失败 —— " +
                "即 forkpty 的从设备拿不到（SELinux 拒绝 devpts 或 /dev/pts 在应用命名空间里不可见）"
        PtyFailureKind.EXEC_FAILED ->
            "execvp 失败（termux.c: perror(\"exec(\\\"%s\\\")\") 后 _exit(1)）：shell 路径不存在或不可执行"
        PtyFailureKind.SHELL_EXIT ->
            "子进程起来了也 exec 成功，是程序自身退出（su 拒绝授权 / shell 语法或方言问题）"
        PtyFailureKind.KILLED ->
            "子进程被信号结束（负退出码）。主动 stop()/离开页面就是 -9，属正常；-" +
                "11(SIGSEGV) 之类才是崩溃"
    }

    /** 给终端横幅和 `Attempt.describe()` 用的短标签。 */
    fun shortLabel(kind: PtyFailureKind): String = when (kind) {
        PtyFailureKind.OK -> "正常"
        PtyFailureKind.CREATE_FAILED -> "PTY 创建失败（pid<=0，/dev/ptmx 或 fork）"
        PtyFailureKind.CHILD_PRE_EXEC -> "子进程 exec 前退出 255（/dev/pts 从设备打不开）"
        PtyFailureKind.EXEC_FAILED -> "execvp 失败（路径不存在或不可执行）"
        PtyFailureKind.SHELL_EXIT -> "程序自身退出"
        PtyFailureKind.KILLED -> "被信号结束"
    }
}
