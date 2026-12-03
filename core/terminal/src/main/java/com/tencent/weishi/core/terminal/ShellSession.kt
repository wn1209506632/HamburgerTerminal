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

    fun start() {
        if (running.getAndSet(true)) return
        try {
            val useSu = useRootInteractiveShell && RootShell.isAvailable()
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
