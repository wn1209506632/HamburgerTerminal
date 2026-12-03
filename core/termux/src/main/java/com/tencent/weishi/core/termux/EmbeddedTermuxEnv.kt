package com.tencent.weishi.core.termux

import android.content.Context
import com.tencent.weishi.core.root.RootShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.util.ArrayDeque

/**
 * 应用内置「类 Termux」最小运行时：GNU bash + busybox-ndk（文件名必须为 **busybox** 才能多 applet 调用）。
 * 从 [assets]/embedded_termux 解压到 [Context.getFilesDir]/termux/，不依赖用户安装 Termux。
 *
 * 二进制已随仓库入库（arm64-v8a，GPL：bash / busybox 等，分发须遵守许可证），
 * 构建不再联网下载；仅 -PdownloadEmbeddedTermux 时才重新拉取。
 *
 * 解压是**原子**的：先解到 `termux.new`，成功后整体换名成 `termux`。
 * 旧实现先删正式目录再拷贝 —— 一次拷贝失败（磁盘满、asset 读失败、被 force stop 打断）
 * 就让 App **永久**失去运行时，之后执行任何 .sh 都死在链条第一条命令上。
 */
object EmbeddedTermuxEnv {

    private const val ASSET_ROOT = "embedded_termux"

    /** 解压暂存目录名（与正式目录同级，换名才在同一文件系统内、才是原子的）。 */
    private const val STAGING_DIR_NAME = "termux.new"

    /** 旧运行时备份目录名，仅在换名窗口内短暂存在。 */
    private const val BACKUP_DIR_NAME = "termux.old"

    private val lock = Any()

    /** 与 assets 中 VERSION 及解压标记一致；变更资源时递增。 */
    const val BUNDLE_VERSION: String = "5"

    fun rootDir(context: Context): File = File(context.filesDir, "termux")

    fun prefixDir(context: Context): File = File(rootDir(context), "usr")

    fun binDir(context: Context): File = File(prefixDir(context), "bin")

    fun libDir(context: Context): File = File(prefixDir(context), "lib")

    fun bashFile(context: Context): File = File(binDir(context), "bash")

    fun busyboxFile(context: Context): File = File(binDir(context), "busybox")

    fun bashPath(context: Context): String? {
        val f = bashFile(context)
        return if (f.isFile && f.canExecute() && f.length() > 4096L) f.absolutePath else null
    }

    /**
     * 执行链第一步是 `busybox base64 -d`（工作目录与命令都靠它注入），
     * 所以 busybox 缺失和 bash 缺失等价：整条链一步也走不动。
     */
    fun busyboxPath(context: Context): String? {
        val f = busyboxFile(context)
        return if (f.isFile && f.canExecute() && f.length() > 4096L) f.absolutePath else null
    }

    /** 已解压且 bash + busybox 都可用时 true，避免进终端再次全量解压。 */
    fun isReady(context: Context): Boolean {
        val ctx = context.applicationContext
        val stamp = File(rootDir(ctx), ".embedded_bundle")
        val assetVersion = readAssetVersion(ctx) ?: BUNDLE_VERSION
        return stamp.isFile && stamp.readText().trim() == assetVersion &&
            bashFile(ctx).isFile && bashFile(ctx).canExecute() &&
            busyboxFile(ctx).isFile && busyboxFile(ctx).canExecute()
    }

    suspend fun ensureExtracted(context: Context): String? = withContext(Dispatchers.IO) {
        ensureExtractedBlocking(context)
    }

    /**
     * 解压内置运行时（阻塞，调用方须在 IO 线程）。
     *
     * 原子性约定：
     * 1. 全部内容先解到 [STAGING_DIR_NAME]；
     * 2. 旧目录 rename 成 [BACKUP_DIR_NAME]，暂存目录 rename 成正式目录；
     * 3. 任一步失败都回滚，**旧运行时保持可用**，绝不出现「旧的没了、新的没成」。
     *
     * @param force true 时忽略版本戳强制重解（设置页「重新解压内置 shell」用）。
     * @return 解压完成后 bash 的绝对路径；解压成功但 bash 仍不可用时 null。
     * @throws IOException 解压或换名失败（此时旧运行时原样保留）。
     */
    fun ensureExtractedBlocking(context: Context, force: Boolean = false): String? {
        synchronized(lock) {
            val ctx = context.applicationContext
            val root = rootDir(ctx)
            val stamp = File(root, ".embedded_bundle")
            val assetVersion = readAssetVersion(ctx) ?: BUNDLE_VERSION
            if (!force) {
                val stampOk = stamp.isFile && stamp.readText().trim() == assetVersion &&
                    bashFile(ctx).isFile && bashFile(ctx).canExecute() &&
                    busyboxFile(ctx).isFile && busyboxFile(ctx).canExecute()
                if (stampOk) return bashPath(ctx)
            }

            val abi = pickAbiFolder()
            val staging = File(ctx.filesDir, STAGING_DIR_NAME)
            val backup = File(ctx.filesDir, BACKUP_DIR_NAME)
            // 只清理本对象自建的暂存/备份目录（名字固定、都在 filesDir 下）；
            // 正式目录不删，等换名成功才被替换。
            if (staging.exists()) deleteTree(staging)
            if (backup.exists()) deleteTree(backup)
            if (!staging.mkdirs()) throw IOException("无法创建解压目录: ${staging.absolutePath}")

            val binOut = File(File(staging, "usr"), "bin")
            val libOut = File(File(staging, "usr"), "lib")
            if (!binOut.mkdirs()) throw IOException("无法创建 bin 目录: ${binOut.absolutePath}")
            if (!libOut.mkdirs()) throw IOException("无法创建 lib 目录: ${libOut.absolutePath}")

            // 两个二进制都是必需的：bash 跑脚本，busybox 解 base64 注入的路径/命令。
            copyAssetOrThrow(ctx, "$ASSET_ROOT/$abi/usr/bin/bash", File(binOut, "bash"))
            copyAssetOrThrow(ctx, "$ASSET_ROOT/$abi/usr/bin/busybox", File(binOut, "busybox"))

            chmodExec(binOut)
            linkShToBash(binOut)
            // 版本戳写在新目录里，随换名一起生效；失败时随暂存目录一起丢弃。
            File(staging, ".embedded_bundle").writeText(assetVersion.trim())

            val hadOld = root.exists()
            if (hadOld && !root.renameTo(backup)) {
                deleteTree(staging)
                throw IOException("旧运行时无法移开（可能有进程占用）: ${root.absolutePath}")
            }
            if (!staging.renameTo(root)) {
                if (hadOld) backup.renameTo(root)
                deleteTree(staging)
                throw IOException("新运行时无法就位: ${staging.absolutePath} -> ${root.absolutePath}")
            }
            if (backup.exists()) deleteTree(backup)

            // chmod 只能对最终路径做：旧实现改的可能是换名前的位置。
            if (RootShell.isAvailable()) {
                RootShell.chmod(root.absolutePath, "755")
            }
            return bashPath(ctx)
        }
    }

    private fun readAssetVersion(ctx: Context): String? = try {
        ctx.assets.open("$ASSET_ROOT/VERSION").bufferedReader().use { it.readText().trim() }
    } catch (_: IOException) {
        null
    }

    private fun pickAbiFolder(): String {
        // 仓库只入库 arm64-v8a 一套 bash/busybox（app/build.gradle 的 abiFilters 也只打 arm64-v8a），
        // 其它 ABI 需先 -PallEmbeddedAbis -PdownloadEmbeddedTermux 自行拉取，故固定返回 arm64-v8a，
        // 免得 Build.SUPPORTED_ABIS 指向不存在的 asset 目录后一路抛 IOException。
        return "arm64-v8a"
    }

    private fun copyAssetOrThrow(ctx: Context, assetPath: String, out: File) {
        ctx.assets.open(assetPath).use { input ->
            FileOutputStream(out).use { output -> input.copyTo(output) }
        }
        out.setExecutable(true, false)
    }

    private fun chmodExec(dir: File) {
        dir.listFiles()?.forEach { f ->
            if (f.isFile) {
                f.setExecutable(true, false)
            }
        }
    }

    private fun linkShToBash(binOut: File) {
        val sh = File(binOut, "sh")
        if (sh.exists()) sh.delete()
        try {
            Files.createSymbolicLink(sh.toPath(), File("bash").toPath())
        } catch (_: Exception) {
            val bash = File(binOut, "bash")
            if (bash.isFile) {
                bash.inputStream().use { inp ->
                    FileOutputStream(sh).use { out -> inp.copyTo(out) }
                }
                sh.setExecutable(true, false)
            }
        }
    }

    /**
     * 递归删除，仅用于本对象自建的暂存/备份目录。
     * 不用框架自带的递归删除：那条路对「删到一半失败」不吭声，
     * 而这里需要把成败明确交给调用方决定。
     */
    private fun deleteTree(target: File) {
        if (!target.exists()) return
        val stack = ArrayDeque<File>()
        val all = ArrayList<File>(32)
        stack.addLast(target)
        while (stack.isNotEmpty()) {
            val cur = stack.removeLast()
            all.add(cur)
            cur.listFiles()?.forEach { stack.addLast(it) }
        }
        // all 是前序；倒序遍历保证子项先于父目录删除
        for (i in all.indices.reversed()) {
            all[i].delete()
        }
    }
}
