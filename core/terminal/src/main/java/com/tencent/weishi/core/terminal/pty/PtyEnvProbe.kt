package com.tencent.weishi.core.terminal.pty

import android.util.Log
import com.tencent.weishi.core.common.AppLog
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * PTY 环境自检（P0 排查用，**只在失败时跑**）。
 *
 * 为什么需要它：`JNI.createSubprocess` 的子进程分支是纯 C，出错时只 `exit(-1)`（=255），
 * 不打印任何东西。应用侧能拿到的只有「退出码 255 + 零输出」，光凭这个分不清是
 * SELinux 拒绝 `/dev/pts/N`、`/dev/pts` 在当前命名空间里不可见，还是别的原因。
 *
 * 这里用**同 uid、同 SELinux 域**的 `sh` 子进程跑一小段只读命令，把
 * `/proc/self/attr/current`（SELinux 上下文）、`id`、`/dev/ptmx` 与 `/dev/pts` 的实际权限
 * 抄回来。子进程和 PTY 的 exec 目标走的是同一套权限模型，所以这份快照基本等价于
 * 「PTY 子进程当时看到的世界」。
 *
 * 约束：
 * - 绝不修改任何东西（只 `cat`/`ls`/`id`/`getprop`）；
 * - 单线程 + 1.5s 超时，失败就静默返回，不能影响主流程；
 * - 只在 [PtySession] 判定为 [PtyFailureKind.CHILD_PRE_EXEC] / [PtyFailureKind.CREATE_FAILED] 时调用。
 */
object PtyEnvProbe {

    private const val TAG = "PtyEnvProbe"
    private const val TIMEOUT_MS = 1500L

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "pty-env-probe").apply { isDaemon = true }
    }

    /** 自检脚本：全部只读。`2>&1` 是为了把权限错误也捕回来。 */
    private val SCRIPT = """
        echo "selinux=$(cat /proc/self/attr/current 2>&1)"
        echo "uid=$(id 2>&1)"
        echo "sdk=$(getprop ro.build.version.sdk 2>&1)"
        echo "model=$(getprop ro.product.model 2>&1)"
        echo "ptmx=$(ls -l /dev/ptmx 2>&1)"
        echo "pts=$(ls -ld /dev/pts 2>&1)"
        echo "pts_x=$(test -x /dev/pts && echo yes || echo no)"
        echo "pts_entries=$(ls /dev/pts 2>&1 | tr '\n' ' ')"
        echo "devpts_mount=$(grep ' /dev/pts ' /proc/self/mountinfo 2>&1 | head -1)"
        echo "fd_max=$(ulimit -n 2>&1)"
        echo "sh=$(ls -l /system/bin/sh 2>&1)"
    """.trimIndent()

    /** 同步跑一次自检，返回逐行结果（失败时给一行错误说明，不抛）。 */
    fun snapshot(): List<String> {
        return runCatching {
            val pb = ProcessBuilder("/system/bin/sh", "-c", SCRIPT)
            pb.redirectErrorStream(true)
            val proc = pb.start()
            val out = proc.inputStream.bufferedReader().use { it.readText() }
            val done = proc.waitFor(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            if (!done) {
                proc.destroy()
                return@runCatching listOf("probe: 超时（${TIMEOUT_MS}ms）")
            }
            out.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        }.getOrElse { e ->
            listOf("probe: 自检本身失败 ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /** 后台跑自检并写日志（不阻塞主线程）。 */
    fun probeAsync(tagForLog: String, onLines: (List<String>) -> Unit = {}) {
        runCatching {
            executor.execute {
                val lines = snapshot()
                val body = lines.joinToString("\n")
                AppLog.w(TAG, "PTY 环境自检（$tagForLog）:\n$body")
                Log.w(TAG, "PTY 环境自检（$tagForLog）: $body")
                onLines(lines)
            }
        }.onFailure { Log.w(TAG, "probe 调度失败: ${it.message}") }
    }

    /**
     * 判断自检结果里有没有「/dev/pts 拿不到」的硬证据。
     *
     * 注意一条**不能**当成故障的：`ls /dev/pts` 报 Permission denied。Android 的 devpts 是
     * `mode=600,ptmxmode=000` 挂的，目录本身 `r-x` 给所有人、但列表（read）被 SELinux 挡着 ——
     * 真机上（自测机 RMX5010 / Android 17）就是这样，PTY 却完全正常。真正要命的是
     * **search（x）** 权限没了：那时 C 子进程里的 `open("/dev/pts/N")` 才会 EACCES，
     * 而这恰好就是 exit 255 的唯一来源。
     */
    fun ptsLooksBroken(lines: List<String>): Boolean = lines.any { line ->
        (line.startsWith("ptmx=") && (line.contains("No such file") || line.contains("Permission denied"))) ||
            (line.startsWith("pts=") && line.contains("No such file")) ||
            line.startsWith("pts_x=no") ||
            (line.startsWith("selinux=") && line.contains("denied"))
    }

    /** 应用私有目录是否可写（PTY 的 TMPDIR 依赖它；写不进去会让 busybox script 整条链挂掉）。 */
    fun cacheWritable(dir: File): Boolean = runCatching {
        dir.mkdirs()
        File(dir, ".probe").also { it.writeText("1"); it.delete() }
        true
    }.getOrDefault(false)
}
