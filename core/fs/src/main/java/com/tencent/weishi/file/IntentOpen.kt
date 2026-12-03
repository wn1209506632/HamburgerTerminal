package com.tencent.weishi.file

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.core.content.FileProvider
import com.tencent.weishi.core.res.R
import com.tencent.weishi.core.common.AppLog
import java.io.File
import java.util.Locale

/**
 * 统一的文件打开工具
 * 解决核心问题：
 * 1. 选择器不显示/无响应 - 显式授予 URI 权限给所有可能的应用
 * 2. 文件不存在 - 使用缓存目录确保文件可访问
 * 3. 外部应用文件访问 - 统一的 URI 处理和权限授予
 */
object IntentOpen {

    /**
     * 分享文件到外部应用
     */
    fun shareFile(context: Context, file: File): Boolean {
        return try {
            // 准备文件URI
            val uri = prepareFileUri(context, file)
            if (uri == null) {
                Toast.makeText(context, "无法访问文件", Toast.LENGTH_SHORT).show()
                return false
            }
            
            // 获取 MIME 类型
            val mime = getMimeTypeForFile(file)
            
            // 创建分享 Intent
            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                type = mime
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            
            // 授予权限给所有可能的应用
            grantUriPermissionsToResolversWithDetails(context, shareIntent, uri)
            
            // 创建选择器
            val chooser = Intent.createChooser(shareIntent, "分享文件").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            
            context.startActivity(chooser)
            true
        } catch (e: Exception) {
            Toast.makeText(context, "分享失败: ${e.message}", Toast.LENGTH_SHORT).show()
            false
        }
    }
    
    /**
     * 直接打开文件（不显示选择器）
     */
    fun tryOpenFile(context: Context, file: File): Boolean {
        AppLog.d("IntentOpen", "=== tryOpenFile ===")
        AppLog.d("IntentOpen", "File: ${file.absolutePath}")
        
        val mime = getMimeTypeForFile(file)
        
        // 准备文件URI
        val uri = prepareFileUri(context, file)
        if (uri == null) {
            Toast.makeText(context, "无法访问文件", Toast.LENGTH_SHORT).show()
            return false
        }
        
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        
        // 显式授予权限给所有可能的应用
        grantUriPermissionsToResolversWithDetails(context, intent, uri)
        
        return try {
            context.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            // 如果没有默认应用，显示选择器
            return tryOpenFileWithChooser(context, file)
        } catch (e: Exception) {
            AppLog.e("IntentOpen", "Failed to open file", e)
            Toast.makeText(context, "无法打开文件: ${e.message}", Toast.LENGTH_SHORT).show()
            false
        }
    }
    
    /**
     * 显示"打开方式"选择器
     */
    fun tryOpenFileWithChooser(context: Context, file: File): Boolean {
        try {
            // 获取 MIME 类型
            val mime = getMimeTypeForFile(file)
            
            // 准备可访问的文件 URI（复制到缓存目录）
            val fileUri = prepareFileUri(context, file)
            if (fileUri == null) {
                Toast.makeText(context, "无法访问文件", Toast.LENGTH_SHORT).show()
                return false
            }
            
            // 创建 Intent（P0-3：VIEW 只给 READ，不再带 WRITE）
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(fileUri, mime)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            
            // 查询可以处理的应用
            val activities = queryActivities(context, intent)
            
            if (activities.isEmpty()) {
                // 尝试使用通配符 MIME 类型
                intent.setDataAndType(fileUri, "*/*")
                val activitiesWildcard = queryActivities(context, intent)
                
                if (activitiesWildcard.isEmpty()) {
                    Toast.makeText(
                        context,
                        "没有应用可以打开此文件",
                        Toast.LENGTH_SHORT
                    ).show()
                    return false
                }
            }
            
            // 授予权限给所有可能的应用
            grantUriPermissionsToResolversWithDetails(context, intent, fileUri)
            
            // 创建选择器
            val chooser = Intent.createChooser(intent, "选择打开方式").apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            
            context.startActivity(chooser)
            return true
            
        } catch (e: Exception) {
            Toast.makeText(
                context,
                "打开失败: ${e.message}",
                Toast.LENGTH_SHORT
            ).show()
            return false
        }
    }
    
    /**
     * 用外部编辑器打开文本文件
     */
    fun tryEditTextFile(context: Context, file: File): Boolean {
        AppLog.d("IntentOpen", "=== tryEditTextFile ===")
        AppLog.d("IntentOpen", "File: ${file.absolutePath}")
        
        val uri = prepareFileUri(context, file)
        if (uri == null) {
            Toast.makeText(context, "无法访问文件", Toast.LENGTH_SHORT).show()
            return false
        }
        
        val edit = Intent(Intent.ACTION_EDIT).apply {
            setDataAndType(uri, "text/plain")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            // 外部编辑器要能保存，才保留 WRITE；写的是 cacheDir 里的副本，不会回写原文件。
            addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        
        // 显式授予权限
        grantUriPermissionsToResolversWithDetails(context, edit, uri)
        
        return try {
            context.startActivity(Intent.createChooser(edit, "选择编辑器"))
            true
        } catch (_: ActivityNotFoundException) {
            // 如果没有编辑器，尝试用查看器打开
            val view = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "text/plain")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            grantUriPermissionsToResolversWithDetails(context, view, uri)
            try {
                context.startActivity(view)
                true
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(context, R.string.cannot_open_file, Toast.LENGTH_SHORT).show()
                false
            }
        }
    }
    
    /**
     * 准备文件URI
     * 核心方法：将文件复制到缓存目录，确保所有应用都能访问
     */
    private fun prepareFileUri(context: Context, sourceFile: File): Uri? {
        return try {
            AppLog.d("IntentOpen", "=== prepareFileUri ===")
            AppLog.d("IntentOpen", "Source: ${sourceFile.absolutePath}")
            
            // 检查源文件是否存在
            val exists = sourceFile.exists()
            val canRead = sourceFile.canRead()
            val length = try { sourceFile.length() } catch (e: Exception) { -1L }
            
            AppLog.d("IntentOpen", "exists: $exists, canRead: $canRead, length: $length")
            
            // 如果标准方法显示不可读，尝试其他方法
            if (!exists || !canRead || length < 0) {
                AppLog.w("IntentOpen", "Standard file access failed, trying alternatives...")
                
                // 尝试方法1: 使用 canonicalFile
                val canonicalFile = try {
                    sourceFile.canonicalFile
                } catch (e: Exception) {
                    AppLog.w("IntentOpen", "canonicalFile failed: ${e.message}")
                    null
                }
                
                if (canonicalFile != null && canonicalFile.exists() && canonicalFile.canRead()) {
                    AppLog.d("IntentOpen", "✓ Using canonicalFile: ${canonicalFile.absolutePath}")
                    return prepareFileUriInternal(context, canonicalFile)
                }
                
                // 尝试方法2: 重新创建 File 对象
                val recreatedFile = try {
                    File(sourceFile.absolutePath)
                } catch (e: Exception) {
                    AppLog.w("IntentOpen", "File recreation failed: ${e.message}")
                    null
                }
                
                if (recreatedFile != null && recreatedFile.exists() && recreatedFile.canRead()) {
                    AppLog.d("IntentOpen", "✓ Using recreated File")
                    return prepareFileUriInternal(context, recreatedFile)
                }
                
                // 尝试方法3: 使用 Root 权限复制（如果可用）
                if (tryRootCopy(context, sourceFile)) {
                    AppLog.d("IntentOpen", "✓ Used root to copy file")
                    val cachedFile = File(File(context.cacheDir, "shared_files"), sourceFile.name)
                    if (cachedFile.exists() && cachedFile.canRead()) {
                        return generateFileProviderUri(context, cachedFile)
                    }
                }
                
                // 所有方法都失败
                AppLog.e("IntentOpen", "❌ All file access methods failed")
                Toast.makeText(
                    context, 
                    "❌ 无法读取文件\n" +
                    "路径: ${sourceFile.absolutePath}\n" +
                    "exists: $exists, canRead: $canRead\n" +
                    "可能需要 Root 权限或文件已损坏", 
                    Toast.LENGTH_LONG
                ).show()
                return null
            }
            
            // 标准方法可用
            return prepareFileUriInternal(context, sourceFile)
            
        } catch (e: Exception) {
            AppLog.e("IntentOpen", "❌ Unexpected error in prepareFileUri", e)
            e.printStackTrace()
            Toast.makeText(
                context, 
                "❌ 准备文件失败\n${e.javaClass.simpleName}\n${e.message}", 
                Toast.LENGTH_LONG
            ).show()
            null
        }
    }
    
    /**
     * 内部方法：实际的文件准备逻辑
     */
    private fun prepareFileUriInternal(context: Context, sourceFile: File): Uri? {
        try {
            val sourceSize = sourceFile.length()
            AppLog.d("IntentOpen", "Source file size: $sourceSize bytes")
            
            if (sourceSize == 0L) {
                AppLog.w("IntentOpen", "⚠ Source file is empty")
                Toast.makeText(context, "⚠ 警告: 文件大小为 0", Toast.LENGTH_SHORT).show()
            }
            
            // 创建缓存目录
            val cacheDir = File(context.cacheDir, "shared_files")
            if (!cacheDir.exists()) {
                val created = cacheDir.mkdirs()
                AppLog.d("IntentOpen", "Created cache directory: $created")
                if (!created) {
                    AppLog.e("IntentOpen", "❌ Failed to create cache directory")
                    Toast.makeText(context, "❌ 无法创建缓存目录", Toast.LENGTH_LONG).show()
                    return null
                }
            }
            
            AppLog.d("IntentOpen", "Cache dir: ${cacheDir.absolutePath}")
            
            // 清理旧的缓存文件
            cleanOldCacheFiles(cacheDir)
            
            // 复制文件到缓存目录
            val cachedFile = File(cacheDir, sourceFile.name)
            AppLog.d("IntentOpen", "Target: ${cachedFile.absolutePath}")
            
            // 如果目标文件已存在且大小相同，直接使用
            if (cachedFile.exists() && cachedFile.length() == sourceSize) {
                AppLog.d("IntentOpen", "✓ Using existing cached file")
            } else {
                // 复制文件
                AppLog.d("IntentOpen", "Copying file...")
                
                try {
                    sourceFile.inputStream().use { input ->
                        cachedFile.outputStream().use { output ->
                            input.copyTo(output, bufferSize = 8192)
                        }
                    }
                } catch (e: Exception) {
                    AppLog.e("IntentOpen", "❌ Copy failed", e)
                    Toast.makeText(
                        context, 
                        "❌ 文件复制失败\n${e.javaClass.simpleName}: ${e.message}", 
                        Toast.LENGTH_LONG
                    ).show()
                    return null
                }
                
                val cachedSize = cachedFile.length()
                
                AppLog.d("IntentOpen", "✓ Copy successful")
                AppLog.d("IntentOpen", "Cached file size: $cachedSize bytes")
                
                // 验证复制是否成功
                if (cachedSize != sourceSize) {
                    AppLog.e("IntentOpen", "❌ File size mismatch! Source: $sourceSize, Cached: $cachedSize")
                    Toast.makeText(
                        context, 
                        "❌ 文件复制不完整\n源: $sourceSize bytes\n缓存: $cachedSize bytes", 
                        Toast.LENGTH_LONG
                    ).show()
                    cachedFile.delete()
                    return null
                }
            }
            
            return generateFileProviderUri(context, cachedFile)
            
        } catch (e: Exception) {
            AppLog.e("IntentOpen", "❌ Error in prepareFileUriInternal", e)
            Toast.makeText(
                context, 
                "❌ 文件准备失败\n${e.javaClass.simpleName}: ${e.message}", 
                Toast.LENGTH_LONG
            ).show()
            return null
        }
    }
    
    /**
     * 生成 FileProvider URI
     */
    private fun generateFileProviderUri(context: Context, file: File): Uri? {
        return try {
            val authority = "${context.packageName}.fileprovider"
            AppLog.d("IntentOpen", "FileProvider authority: $authority")

            // P0-3 断言：file_paths.xml 只剩 cache-path，任何不在 cacheDir 内的文件都不许进
            // FileProvider。这里先失败（fail-closed），而不是把路径丢给 FileProvider 去猜——
            // 一旦哪天 root-path 被加回来，这条断言仍然拦得住 /data、/system 之类的路径。
            val cacheRoot = context.cacheDir.canonicalFile
            val target = file.canonicalFile
            val insideCache = target == cacheRoot ||
                target.path.startsWith(cacheRoot.path + File.separator)
            if (!insideCache) {
                throw IllegalArgumentException(
                    "FileProvider path outside cacheDir: ${target.name}"
                )
            }

            val uri = FileProvider.getUriForFile(context, authority, target)
            AppLog.d("IntentOpen", "✓ Generated URI: $uri")
            uri
        } catch (e: IllegalArgumentException) {
            AppLog.e("IntentOpen", "❌ FileProvider IllegalArgumentException", e)
            Toast.makeText(
                context, 
                "❌ FileProvider 配置错误\n文件路径不在允许范围内\n${file.absolutePath}", 
                Toast.LENGTH_LONG
            ).show()
            null
        } catch (e: Exception) {
            AppLog.e("IntentOpen", "❌ FileProvider error", e)
            Toast.makeText(
                context, 
                "❌ 生成 URI 失败\n${e.javaClass.simpleName}: ${e.message}", 
                Toast.LENGTH_LONG
            ).show()
            null
        }
    }
    
    /**
     * 尝试使用 Root 权限复制文件
     */
    private fun tryRootCopy(context: Context, sourceFile: File): Boolean {
        return try {
            // 直接使用 RootShell
            if (!com.tencent.weishi.core.root.RootShell.isAvailable()) {
                return false
            }
            
            // 创建缓存目录
            val cacheDir = File(context.cacheDir, "shared_files")
            if (!cacheDir.exists()) {
                cacheDir.mkdirs()
            }
            
            val targetFile = File(cacheDir, sourceFile.name)
            
            // 使用 Root 复制文件
            // 安全（P0）：路径必须经 RootShell.shellSingleQuote 转义后再拼命令。
            // 原来用字符串插值把路径直接塞进 cp 的单引号里，文件名里只要有一个
            // 单引号就能闭合引号边界，把后面的内容变成以 root 执行的任意命令（命令注入）。
            // shellSingleQuote 走 util/ShellEscape，把 ' 换成 '\''，是项目内统一做法。
            val srcQuoted = com.tencent.weishi.core.root.RootShell.shellSingleQuote(sourceFile.absolutePath)
            val dstQuoted = com.tencent.weishi.core.root.RootShell.shellSingleQuote(targetFile.absolutePath)
            val copyCommand = "cp $srcQuoted $dstQuoted && chmod 644 $dstQuoted"
            val result = com.tencent.weishi.core.root.RootShell.execSu(copyCommand, 30000L)
            
            // 检查复制是否成功
            result.exitCode == 0 && targetFile.exists() && targetFile.canRead() && targetFile.length() > 0
        } catch (e: Exception) {
            false
        }
    }
    
    /**
     * 权限授予结果
     */
    private data class GrantResult(
        val granted: Int,
        val failed: Int,
        val failedApps: List<String>
    )
    
    /**
     * 显式授予 URI 权限给所有可能处理该 Intent 的应用
     * 这是解决"选择器显示但点击无响应"问题的关键
     * @return 权限授予结果
     */
    private fun grantUriPermissionsToResolversWithDetails(context: Context, intent: Intent, uri: Uri): GrantResult {
        var grantedCount = 0
        var failedCount = 0
        val failedApps = mutableListOf<String>()
        
        try {
            val resolvers = queryActivities(context, intent)
            AppLog.d("IntentOpen", "=== Granting URI permissions ===")
            AppLog.d("IntentOpen", "URI: $uri")
            AppLog.d("IntentOpen", "Total resolvers: ${resolvers.size}")
            
            resolvers.forEach { resolveInfo ->
                val packageName = resolveInfo.activityInfo?.packageName
                val appName = try {
                    resolveInfo.loadLabel(context.packageManager).toString()
                } catch (e: Exception) {
                    packageName ?: "Unknown"
                }
                
                if (packageName != null) {
                    try {
                        // 先撤销之前的权限（如果有）
                        try {
                            context.revokeUriPermission(
                                uri,
                                Intent.FLAG_GRANT_READ_URI_PERMISSION
                            )
                        } catch (e: Exception) {
                            // 忽略撤销失败
                        }
                        
                        // 授予新权限：P0-3 只给 READ —— 分享出去的是 cacheDir 里的只读副本，
                        // 第三方应用没有任何理由写回，也不允许把授权持久化。
                        context.grantUriPermission(
                            packageName,
                            uri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION
                        )
                        grantedCount++
                        AppLog.d("IntentOpen", "✓ Granted to: $packageName ($appName)")
                    } catch (e: SecurityException) {
                        failedCount++
                        failedApps.add(appName)
                        AppLog.w("IntentOpen", "✗ SecurityException for $packageName ($appName): ${e.message}")
                    } catch (e: Exception) {
                        failedCount++
                        failedApps.add(appName)
                        AppLog.w("IntentOpen", "✗ Failed for $packageName ($appName): ${e.javaClass.simpleName} - ${e.message}")
                    }
                }
            }
            
            AppLog.d("IntentOpen", "=== Permission grant summary ===")
            AppLog.d("IntentOpen", "Granted: $grantedCount/${resolvers.size}")
            AppLog.d("IntentOpen", "Failed: $failedCount/${resolvers.size}")
            
            if (failedCount > 0) {
                AppLog.w("IntentOpen", "Failed apps: ${failedApps.joinToString(", ")}")
            }
            
        } catch (e: Exception) {
            AppLog.e("IntentOpen", "Failed to grant URI permissions", e)
        }
        
        return GrantResult(grantedCount, failedCount, failedApps)
    }
    
    /**
     * 清理旧的缓存文件
     */
    private fun cleanOldCacheFiles(cacheDir: File) {
        try {
            val now = System.currentTimeMillis()
            val oneHour = 3600000L // 1小时
            
            var cleanedCount = 0
            cacheDir.listFiles()?.forEach { file ->
                if (now - file.lastModified() > oneHour) {
                    val deleted = file.delete()
                    if (deleted) cleanedCount++
                }
            }
            
            if (cleanedCount > 0) {
                AppLog.d("IntentOpen", "Cleaned $cleanedCount old cache files")
            }
        } catch (e: Exception) {
            AppLog.e("IntentOpen", "Failed to clean cache", e)
        }
    }
    
    /**
     * 查询可以处理Intent的Activity
     */
    private fun queryActivities(context: Context, intent: Intent): List<android.content.pm.ResolveInfo> {
        val packageManager = context.packageManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.queryIntentActivities(
                intent,
                PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong())
            )
        } else {
            @Suppress("DEPRECATION")
            packageManager.queryIntentActivities(
                intent,
                PackageManager.MATCH_DEFAULT_ONLY
            )
        }
    }
    
    /**
     * 直接安装 APK（供菜单和点击调用）
     */
    fun tryInstallApkDirect(context: Context, file: File): Boolean {
        return tryInstallApk(context, file)
    }
    
    /**
     * 安装 APK 文件（优先 Root 静默安装，失败回退到系统安装器）
     */
    private fun tryInstallApk(context: Context, file: File): Boolean {
        // 优先尝试 Root 静默安装
        if (com.tencent.weishi.core.root.RootShell.isAvailable()) {
            if (tryRootInstallApk(context, file)) {
                return true
            }
        }
        // Root 不可用或安装失败 → 回退到系统安装器
        return trySystemInstallApk(context, file)
    }

    /**
     * 系统安装器回退：通过 FileProvider + ACTION_VIEW 触发系统包安装界面
     * 解决非内部存储（SD 卡、OTG）上 APK 无法安装的问题
     */
    private fun trySystemInstallApk(context: Context, file: File): Boolean {
        return try {
            val uri = prepareFileUri(context, file)
            if (uri == null) {
                Toast.makeText(context, "无法访问 APK 文件", Toast.LENGTH_SHORT).show()
                return false
            }

            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }

            grantUriPermissionsToResolversWithDetails(context, intent, uri)
            context.startActivity(intent)
            true
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(context, "未找到安装程序", Toast.LENGTH_SHORT).show()
            false
        } catch (e: Exception) {
            Toast.makeText(context, "安装失败: ${e.message}", Toast.LENGTH_SHORT).show()
            false
        }
    }
    
    /**
     * 使用 Root 权限静默安装 APK
     */
    private fun tryRootInstallApk(context: Context, file: File): Boolean {
        return try {
            // 检查文件
            if (!file.exists() && !verifyFileWithRoot(file.absolutePath)) {
                toastErrorWithSub(
                    context,
                    context.getString(R.string.error_missing_title, file.absolutePath),
                    R.string.error_missing_sub
                )
                return false
            }
            
            // 检查 Root 权限
            if (!com.tencent.weishi.core.root.RootShell.isAvailable()) {
                Toast.makeText(context, "需要 Root 权限", Toast.LENGTH_SHORT).show()
                return false
            }
            
            Toast.makeText(context, "正在安装...", Toast.LENGTH_SHORT).show()
            
            // 使用 Root 权限读取文件大小
            val apkPath = com.tencent.weishi.core.root.RootShell.shellSingleQuote(file.absolutePath)
            val sizeCheck = com.tencent.weishi.core.root.RootShell.execSu("stat -c '%s' $apkPath 2>/dev/null || ls -l $apkPath 2>/dev/null | awk '{print \$5}'", 10000L)
            val fileSize = sizeCheck.stdout.trim().toLongOrNull() ?: 0L
            
            if (fileSize == 0L) {
                Toast.makeText(context, "文件无效或无法访问", Toast.LENGTH_SHORT).show()
                return false
            }
            
            // 生成临时文件名
            val tmpFileName = "temp_install_${System.currentTimeMillis()}.apk"
            val tmpPath = "/data/local/tmp/$tmpFileName"
            val tmpPathQuoted = com.tencent.weishi.core.root.RootShell.shellSingleQuote(tmpPath)
            
            // 复制文件到临时目录
            val copyCommand = "cp $apkPath $tmpPathQuoted && chmod 644 $tmpPathQuoted"
            val copyResult = com.tencent.weishi.core.root.RootShell.execSu(copyCommand, 60000L)
            
            if (copyResult.exitCode != 0) {
                Toast.makeText(context, "复制文件失败: ${copyResult.stderr.take(50)}", Toast.LENGTH_LONG).show()
                return false
            }
            
            // 验证复制后的文件大小
            val copiedSizeCheck = com.tencent.weishi.core.root.RootShell.execSu("stat -c '%s' $tmpPathQuoted", 5000L)
            val copiedSize = copiedSizeCheck.stdout.trim().toLongOrNull() ?: 0L
            
            if (copiedSize != fileSize) {
                com.tencent.weishi.core.root.RootShell.execSu("rm -f $tmpPathQuoted", 5000L)
                Toast.makeText(context, "文件复制不完整", Toast.LENGTH_SHORT).show()
                return false
            }
            
            // P1-2：只保留 -r（覆盖安装）。-g 会自动授予运行时权限，-d 允许降级，
            // -t 允许 test-only 包——静默安装没有理由替用户做这些决定。
            val installCommand = "pm install -r $tmpPathQuoted"
            val installResult = com.tencent.weishi.core.root.RootShell.execSu(installCommand, 120000L)
            
            // 清理临时文件
            try {
                com.tencent.weishi.core.root.RootShell.execSu("rm -f $tmpPathQuoted", 5000L)
            } catch (_: Exception) {}
            
            // 检查安装结果
            val output = installResult.stdout + installResult.stderr
            val success = installResult.exitCode == 0 && output.lowercase().contains("success")
            
            if (success) {
                Toast.makeText(context, "✅ 安装成功", Toast.LENGTH_SHORT).show()
                return true
            } else {
                val errorMsg = when {
                    output.contains("INSTALL_FAILED_ALREADY_EXISTS") -> "应用已存在，请先卸载"
                    output.contains("INSTALL_FAILED_INVALID_APK") -> "APK 文件无效"
                    output.contains("INSTALL_FAILED_INSUFFICIENT_STORAGE") -> "存储空间不足"
                    output.contains("INSTALL_PARSE_FAILED") -> "APK 解析失败"
                    else -> output.take(100)
                }
                Toast.makeText(context, "安装失败\n$errorMsg", Toast.LENGTH_LONG).show()
                return false
            }
            
        } catch (e: Exception) {
            Toast.makeText(context, "安装出错: ${e.message}", Toast.LENGTH_SHORT).show()
            return false
        }
    }
    
    /**
     * 使用 Root 权限验证文件是否存在
     */
    private fun verifyFileWithRoot(path: String): Boolean {
        return try {
            if (!com.tencent.weishi.core.root.RootShell.isAvailable()) return false
            val quoted = com.tencent.weishi.core.root.RootShell.shellSingleQuote(path)
            val result = com.tencent.weishi.core.root.RootShell.execSu("[ -f $quoted ] && echo 1", 5000L)
            result.stdout.trim() == "1"
        } catch (e: Exception) {
            false
        }
    }
    
    /**
     * 根据文件获取 MIME 类型（含 APK 后缀识别，如 .apk.1）。
     */
    private fun getMimeTypeForFile(file: File): String {
        if (isApkFileName(file.name)) return "application/vnd.android.package-archive"
        val ext = file.extension.lowercase(Locale.getDefault())
        return getMimeType(ext)
    }

    /**
     * 根据文件扩展名获取 MIME 类型
     */
    private fun getMimeType(ext: String): String {
        return when (ext) {
            // 文本文件
            "txt", "log", "md", "markdown" -> "text/plain"
            "json" -> "application/json"
            "xml" -> "text/xml"
            "html", "htm" -> "text/html"
            "css" -> "text/css"
            "js" -> "text/javascript"
            "java", "kt", "kts", "c", "cpp", "h", "hpp", "py", "sh", "bash" -> "text/plain"
            
            // 图片文件
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "bmp" -> "image/bmp"
            "webp" -> "image/webp"
            "svg" -> "image/svg+xml"
            
            // 视频文件
            "mp4" -> "video/mp4"
            "avi" -> "video/x-msvideo"
            "mkv" -> "video/x-matroska"
            "mov" -> "video/quicktime"
            "wmv" -> "video/x-ms-wmv"
            "flv" -> "video/x-flv"
            "webm" -> "video/webm"
            "3gp" -> "video/3gpp"
            
            // 音频文件
            "mp3" -> "audio/mpeg"
            "wav" -> "audio/wav"
            "ogg" -> "audio/ogg"
            "m4a" -> "audio/mp4"
            "flac" -> "audio/flac"
            "aac" -> "audio/aac"
            "wma" -> "audio/x-ms-wma"
            
            // 文档文件
            "pdf" -> "application/pdf"
            "doc" -> "application/msword"
            "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            "xls" -> "application/vnd.ms-excel"
            "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
            "ppt" -> "application/vnd.ms-powerpoint"
            "pptx" -> "application/vnd.openxmlformats-officedocument.presentationml.presentation"
            
            // 压缩文件
            "zip" -> "application/zip"
            "rar" -> "application/x-rar-compressed"
            "7z" -> "application/x-7z-compressed"
            "tar" -> "application/x-tar"
            "gz" -> "application/gzip"
            
            // APK 文件
            "apk" -> "application/vnd.android.package-archive"
            
            // 其他
            else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "*/*"
        }
    }
}
