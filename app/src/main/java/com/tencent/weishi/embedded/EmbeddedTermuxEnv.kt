package com.tencent.weishi.embedded

import android.content.Context
import android.os.Build
import com.tencent.weishi.root.RootShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files

/**
 * 应用内置「类 Termux」最小运行时：GNU bash + busybox-ndk（文件名必须为 **busybox** 才能多 applet 调用）。
 * 从 [assets]/embedded_termux 解压到 [Context.getFilesDir]/termux/，不依赖用户安装 Termux。
 *
 * 二进制在构建时由 Gradle 拉取（GPL：bash / busybox 等，分发须遵守许可证）。
 */
object EmbeddedTermuxEnv {

    private const val ASSET_ROOT = "embedded_termux"
    private val lock = Any()

    /** 与 assets 中 VERSION 及解压标记一致；变更资源时递增。 */
    const val BUNDLE_VERSION: String = "4"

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

    /** 已解压且 bash 可用时 true，避免进终端再次全量解压。 */
    fun isReady(context: Context): Boolean {
        val ctx = context.applicationContext
        val stamp = File(rootDir(ctx), ".embedded_bundle")
        val assetVersion = readAssetVersion(ctx) ?: BUNDLE_VERSION
        return stamp.isFile && stamp.readText().trim() == assetVersion &&
            bashFile(ctx).isFile && bashFile(ctx).canExecute()
    }

    suspend fun ensureExtracted(context: Context) = withContext(Dispatchers.IO) {
        ensureExtractedBlocking(context)
    }

    fun ensureExtractedBlocking(context: Context) {
        synchronized(lock) {
            val ctx = context.applicationContext
            val stamp = File(rootDir(ctx), ".embedded_bundle")
            val assetVersion = readAssetVersion(ctx) ?: BUNDLE_VERSION
            val stampOk = stamp.isFile && stamp.readText().trim() == assetVersion &&
                bashFile(ctx).isFile && bashFile(ctx).canExecute()
            if (stampOk) return

            val abi = pickAbiFolder()
            val binOut = binDir(ctx)
            val libOut = libDir(ctx)
            rootDir(ctx).deleteRecursively()
            binOut.mkdirs()
            libOut.mkdirs()

            copyAssetOrThrow(ctx, "$ASSET_ROOT/$abi/usr/bin/bash", File(binOut, "bash"))
            copyAssetOptional(ctx, "$ASSET_ROOT/$abi/usr/bin/busybox", File(binOut, "busybox"))

            chmodExec(binOut)
            if (RootShell.isAvailable()) {
                RootShell.chmod(rootDir(ctx).absolutePath, "755")
            }

            linkShToBash(binOut)

            stamp.parentFile?.mkdirs()
            stamp.writeText(assetVersion.trim())
        }
    }

    private fun readAssetVersion(ctx: Context): String? = try {
        ctx.assets.open("$ASSET_ROOT/VERSION").bufferedReader().use { it.readText().trim() }
    } catch (_: IOException) {
        null
    }

    private fun pickAbiFolder(): String {
        for (abi in Build.SUPPORTED_ABIS) {
            when (abi) {
                "arm64-v8a" -> return "arm64-v8a"
                "armeabi-v7a" -> return "armeabi-v7a"
                "x86_64" -> return "x86_64"
                "x86", "i686" -> return "x86"
            }
        }
        return "arm64-v8a"
    }

    private fun copyAssetOrThrow(ctx: Context, assetPath: String, out: File) {
        ctx.assets.open(assetPath).use { input ->
            FileOutputStream(out).use { output -> input.copyTo(output) }
        }
        out.setExecutable(true, false)
    }

    private fun copyAssetOptional(ctx: Context, assetPath: String, out: File) {
        try {
            copyAssetOrThrow(ctx, assetPath, out)
        } catch (_: IOException) {
            if (out.exists()) out.delete()
        }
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
}
