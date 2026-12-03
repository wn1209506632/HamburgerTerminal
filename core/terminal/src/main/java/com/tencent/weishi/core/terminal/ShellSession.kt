package com.tencent.weishi.core.terminal

import android.os.Environment
import com.tencent.weishi.core.root.RootShell
import com.tencent.weishi.core.root.SuResolver
import java.io.File
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 通过 `/system/bin/sh` 或交互式 `su` 子进程执行命令，支持 cd 等在同一 shell 内保持状态。
 * 输出在后台线程读取，避免阻塞 UI。
 */
class ShellSession(
    private val useRootInteractiveShell: Boolean = false,
    /** 置于 PATH 最前，便于子进程找到内置 bash/busybox（目录，非可执行文件路径）。 */
    private val pathLeading: String? = null,
    /** 类 Termux 的 PREFIX（一般为 …/files/termux/usr）。 */
    private val embeddedPrefix: String? = null,
    private val embeddedTmp: String? = null,
    /** 伪终端/菜单程序常用，管道环境也设一份避免 curses/dialog 行列异常 */
    private val termColumns: Int? = null,
    private val termRows: Int? = null,
    private val onOutput: (String) -> Unit,
    private val onExit: (Int) -> Unit
) {
    private var process: Process? = null
    private val running = AtomicBoolean(false)
    private var readerThread: Thread? = null

    private var stdin: OutputStream? = null

    private companion object {
        /** 强制重探的最小间隔：避免每次开终端都为一个已否定的结论再花 2s。 */
        const val REPROBE_COOLDOWN_MS = 15_000L

        @Volatile
        var lastForcedReprobeAt: Long = 0L
    }

    fun start() {
        if (running.getAndSet(true)) return
        try {
            val wantsRoot = useRootInteractiveShell
            var useSu = wantsRoot && RootShell.isAvailable()
            if (wantsRoot && !useSu) {
                // 用户明确要求 root，就不能静默换成 /system/bin/sh：
                // RootShell 的负缓存只有 10s，首次授权弹窗刚点完时第一次探测
                // 很可能已经超时判死。先作废缓存重探一次，再把结论写进终端首行。
                val canReprobe = System.currentTimeMillis() - lastForcedReprobeAt > REPROBE_COOLDOWN_MS
                if (canReprobe) {
                    lastForcedReprobeAt = System.currentTimeMillis()
                    onOutput("警告：已请求 ROOT，但 su 探测失败；正在重新探测一次…\n")
                    try {
                        SuResolver.invalidateSuCache()
                    } catch (_: Exception) {
                    }
                    useSu = RootShell.isAvailable()
                }
                onOutput(
                    if (useSu) "提示：重新探测成功，本次以 root 运行。\n"
                    else "警告：未能取得 root 权限，已降级为普通用户（app uid）执行：\n" +
                        "        /data/adb、/data/data 等目录不可读，需要 root 的脚本会失败。\n" +
                        "        请在 root 管理器里授予本应用权限后重开终端。\n"
                )
            }
            val pb = if (useSu) {
                ProcessBuilder(*RootShell.suInteractiveArgv())
            } else {
                ProcessBuilder("/system/bin/sh")
            }
            pb.redirectErrorStream(true)
            val env = pb.environment()
            val home = Environment.getExternalStorageDirectory()?.absolutePath ?: "/"
            env["HOME"] = home
            val basePath =
                "/sbin:/sbin/su:/su/bin:/su/xbin:/system/sbin:/system/bin:/system/xbin:/vendor/bin:/product/bin:/apex/com.android.runtime/bin:/data/local/tmp"
            val rootPath = SuResolver.rootPathEnv()
            env["PATH"] = when {
                useSu -> buildString {
                    pathLeading?.trim()?.takeIf { it.isNotEmpty() }?.let { append(it).append(':') }
                    append(rootPath).append(':').append(basePath)
                }
                pathLeading?.trim()?.takeIf { it.isNotEmpty() } != null -> "$pathLeading:$basePath"
                else -> basePath
            }
            embeddedPrefix?.trim()?.takeIf { it.isNotEmpty() }?.let { p ->
                env["PREFIX"] = p
                val lib = File(p, "lib")
                if (lib.isDirectory) {
                    val libs = lib.listFiles()?.filter { it.isFile }?.takeIf { it.isNotEmpty() }
                    if (libs != null) {
                        env["LD_LIBRARY_PATH"] = lib.absolutePath
                    }
                }
            }
            embeddedTmp?.trim()?.takeIf { it.isNotEmpty() }?.let { env["TMPDIR"] = it }
            termColumns?.takeIf { it > 0 }?.let { env["COLUMNS"] = it.toString() }
            termRows?.takeIf { it > 0 }?.let { env["LINES"] = it.toString() }
            env["TERM"] = "xterm-256color"
            env["PS1"] = "# "
            process = pb.start()
            stdin = process?.outputStream

            readerThread = Thread({
                val reader = BufferedReader(
                    InputStreamReader(process!!.inputStream, StandardCharsets.UTF_8),
                    8192
                )
                val buf = CharArray(512)
                try {
                    while (running.get()) {
                        val n = reader.read(buf, 0, buf.size)
                        if (n < 0) break
                        if (n > 0) {
                            onOutput(String(buf, 0, n))
                        }
                    }
                } catch (_: Exception) {
                    // 进程结束或中断
                } finally {
                    try {
                        reader.close()
                    } catch (_: Exception) {
                    }
                }
            }, "shell-reader").also { it.start() }

            Thread({
                try {
                    val code = process?.waitFor() ?: -1
                    if (running.get()) {
                        onExit(code)
                    }
                } catch (_: InterruptedException) {
                }
            }, "shell-wait").start()
        } catch (e: Exception) {
            running.set(false)
            onOutput("无法启动 shell: ${e.message}\n")
            onExit(-1)
        }
    }

    /** 发送一行（末尾自动补换行，等同回车）。 */
    fun send(text: String) {
        val stream = stdin ?: return
        try {
            val line = if (text.endsWith("\n")) text else "$text\n"
            stream.write(line.toByteArray(StandardCharsets.UTF_8))
            stream.flush()
        } catch (e: Exception) {
            onOutput("写入失败: ${e.message}\n")
        }
    }

    /** 发送原始字节（不自动补换行），用于菜单单键；回车请用 [sendNewline]。 */
    fun sendRaw(text: String) {
        if (text.isEmpty()) return
        val stream = stdin ?: return
        try {
            stream.write(text.toByteArray(StandardCharsets.UTF_8))
            stream.flush()
        } catch (e: Exception) {
            onOutput("写入失败: ${e.message}\n")
        }
    }

    fun sendNewline() = send("\n")

    fun destroy() {
        running.set(false)
        try {
            stdin?.close()
        } catch (_: Exception) {
        }
        try {
            process?.destroy()
        } catch (_: Exception) {
        }
        process = null
        stdin = null
        readerThread = null
    }
}
