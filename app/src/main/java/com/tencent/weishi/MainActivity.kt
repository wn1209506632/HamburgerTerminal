package com.tencent.weishi

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.tencent.weishi.apk.ApkExtractScreen
import com.tencent.weishi.file.DualPaneFileScreen
import com.tencent.weishi.file.FileLister
import com.tencent.weishi.file.DualPaneViewModel
import com.tencent.weishi.file.EditableTextFiles
import com.tencent.weishi.core.prefs.AppSettings
import com.tencent.weishi.terminal.TerminalPreferences
import com.tencent.weishi.terminal.TerminalScreen
import com.tencent.weishi.designsystem.MiniDualFileTheme
import com.tencent.weishi.core.common.AppLog

/**
 * 单 Activity：文件双栏 + 终端路由（cwd / 可选脚本路径）。
 */
class MainActivity : ComponentActivity() {
    
    // 用于触发外部Intent处理的状态
    private val externalPathState = mutableStateOf<Pair<String?, Boolean>?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        // 官方 SplashScreen API：必须在 super.onCreate 之前调用
        val splashScreen = installSplashScreen()
        val splashReady = mutableStateOf(false)
        splashScreen.setKeepOnScreenCondition { !splashReady.value }

        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        
        // 启用高刷新率（120Hz/90Hz）
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            val display = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                display
            } else {
                @Suppress("DEPRECATION")
                windowManager.defaultDisplay
            }
            display?.supportedModes?.maxByOrNull { it.refreshRate }?.let { mode ->
                window.attributes = window.attributes.apply {
                    preferredDisplayModeId = mode.modeId
                }
            }
        }
        
        // 处理外部Intent
        handleExternalIntent(intent)
        
        setContent {
            val appSettings = remember { AppSettings(applicationContext) }
            var darkTheme by remember { mutableStateOf(appSettings.useDarkTheme) }
            MiniDualFileTheme(useDarkTheme = darkTheme) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    val navController = rememberNavController()
                    val vm: DualPaneViewModel = viewModel()
                    val terminalPrefs = remember { TerminalPreferences(applicationContext) }

                    // 首帧渲染完成 → 关闭 splash
                    var firstFrameDone by remember { mutableStateOf(false) }
                    LaunchedEffect(Unit) {
                        firstFrameDone = true
                        splashReady.value = true
                    }

                    val legacyPermLauncher = rememberLauncherForActivityResult(
                        ActivityResultContracts.RequestMultiplePermissions()
                    ) { }

                    val manageLauncher = rememberLauncherForActivityResult(
                        ActivityResultContracts.StartActivityForResult()
                    ) { }

                    // 权限请求延迟到首帧渲染完成后，避免 splash 期间跳设置页导致 App 切后台
                    LaunchedEffect(firstFrameDone) {
                        if (!firstFrameDone) return@LaunchedEffect
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            // API 30+: 检查并自动引导用户授予全部文件访问权限
                            if (!android.os.Environment.isExternalStorageManager()) {
                                val intent = Intent(
                                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                    Uri.parse("package:$packageName")
                                )
                                manageLauncher.launch(intent)
                            }
                        } else {
                            legacyPermLauncher.launch(buildLegacyPermissionArray())
                        }
                    }
                    
                    // 用于存储需要打开的文件路径
                    val externalPath by externalPathState
                    
                    // 用于存储需要高亮的文件
                    val highlightFile = remember { mutableStateOf<java.io.File?>(null) }
                    
                    LaunchedEffect(externalPath) {
                        externalPath?.let { (path, shouldLocate) ->
                            vm.markExternalIntent()
                            
                            path?.let { p ->
                                val file = java.io.File(p)
                                val parentDir = if (file.isDirectory) file else file.parentFile
                                
                                if (parentDir != null) {
                                    try {
                                        vm.forceJumpTo(vm.activePane, parentDir)
                                    } catch (e: Exception) {
                                        // 静默失败
                                    }
                                }
                            }
                            externalPathState.value = null
                        }
                    }

                    fun requestStorageAccess() {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            val intent = Intent(
                                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                Uri.parse("package:$packageName")
                            )
                            manageLauncher.launch(intent)
                        } else {
                            legacyPermLauncher.launch(buildLegacyPermissionArray())
                        }
                    }

                    NavHost(navController = navController, startDestination = ROUTE_FILES) {
                        composable(ROUTE_FILES) {
                            BackHandler {
                                // 处理返回键：返回上级目录
                                val currentDir = vm.currentDir(vm.activePane)
                                val parent = currentDir.parentFile
                                if (parent != null && parent.canRead()) {
                                    vm.goUp(vm.activePane)
                                } else {
                                    finishAffinity()
                                }
                            }
                            DualPaneFileScreen(
                                vm = vm,
                                settings = appSettings,
                                terminalPrefs = terminalPrefs,
                                darkTheme = darkTheme,
                                onDarkThemeChange = {
                                    appSettings.useDarkTheme = it
                                    darkTheme = it
                                },
                                onOpenTerminal = { cwd, script, runAsRoot, extensionEnv ->
                                    val s = script ?: ""
                                    val r = if (runAsRoot) 1 else 0
                                    val e = if (extensionEnv) 1 else 0
                                    navController.currentBackStackEntry?.savedStateHandle?.set(
                                        "pending_script_path",
                                        s
                                    )
                                    val cwdEnc = Uri.encode(cwd)
                                    val scriptEnc = Uri.encode(s)
                                    navController.navigate(
                                        "terminal?cwd=$cwdEnc&script=$scriptEnc&root=$r&ext=$e"
                                    )
                                },
                                onRequestStorageAccess = { requestStorageAccess() },
                                onExitApp = { finishAffinity() },
                                onOpenApkExtract = { navController.navigate(ROUTE_APK) }
                            )
                        }
                        composable(ROUTE_APK) {
                            ApkExtractScreen(onBack = { navController.popBackStack() })
                        }
                        composable(
                            route = "terminal?cwd={cwd}&script={script}&root={root}&ext={ext}",
                            arguments = listOf(
                                navArgument("cwd") {
                                    type = NavType.StringType
                                    defaultValue = "/"
                                },
                                navArgument("script") {
                                    type = NavType.StringType
                                    defaultValue = ""
                                },
                                navArgument("root") {
                                    type = NavType.IntType
                                    defaultValue = 0
                                },
                                navArgument("ext") {
                                    type = NavType.IntType
                                    defaultValue = 0
                                }
                            )
                        ) { entry ->
                            val cwd = entry.arguments?.getString("cwd") ?: "/"
                            val scriptArg = entry.arguments?.getString("script").orEmpty()
                            val scriptFromState = navController.previousBackStackEntry
                                ?.savedStateHandle
                                ?.get<String>("pending_script_path")
                            val script = scriptFromState?.takeIf { it.isNotBlank() }
                                ?: Uri.decode(scriptArg)
                            val root = entry.arguments?.getInt("root") ?: 0
                            val ext = entry.arguments?.getInt("ext") ?: 0
                            TerminalScreen(
                                prefs = terminalPrefs,
                                initialCwd = Uri.decode(cwd),
                                pendingScriptPath = script,
                                runScriptAsRoot = root != 0,
                                scriptExtensionEnv = ext != 0,
                                onBack = { navController.popBackStack() }
                            )
                        }
                    }
                }
            }
        }
    }

    
    /**
     * 处理外部Intent
     */
    private fun handleExternalIntent(intent: Intent?) {
        var initialPath: String? = null
        var shouldLocateFile = false
        
        when (intent?.action) {
            Intent.ACTION_VIEW, Intent.ACTION_EDIT -> {
                intent.data?.let { uri ->
                    initialPath = getPathFromUri(uri)
                    shouldLocateFile = true
                }
            }
            Intent.ACTION_SEND -> {
                val uri = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, android.net.Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra<android.net.Uri>(Intent.EXTRA_STREAM)
                }
                uri?.let {
                    initialPath = getPathFromUri(it)
                    shouldLocateFile = true
                }
            }
            "com.tencent.weishi.action.LOCATE_FILE" -> {
                intent.data?.let { uri ->
                    initialPath = getPathFromUri(uri)
                    shouldLocateFile = true
                }
            }
            "com.tencent.weishi.action.OPEN_DIRECTORY" -> {
                intent.data?.let { uri ->
                    initialPath = getPathFromUri(uri)
                    shouldLocateFile = false
                }
            }
        }
        
        if (initialPath != null) {
            externalPathState.value = Pair(initialPath, shouldLocateFile)
        }
    }
    
    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        // 处理应用已启动时收到的新Intent
        intent?.let {
            setIntent(it)
            handleExternalIntent(it)
        }
    }
    
    override fun onDestroy() {
        super.onDestroy()
    }
    
    private fun buildLegacyPermissionArray(): Array<String> {
        val list = mutableListOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.P) {
            list.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        return list.toTypedArray()
    }
    
    /**
     * 从Uri获取文件路径（支持 Root 权限访问）
     */
    private fun getPathFromUri(uri: android.net.Uri): String? {
        AppLog.d("MainActivity", "Processing URI: $uri (scheme: ${uri.scheme})")
        
        return when (uri.scheme) {
            "file" -> {
                val path = uri.path
                if (path != null) {
                    val file = java.io.File(path)
                    if (file.exists() && file.canRead()) {
                        AppLog.d("MainActivity", "✓ File URI accessible: $path")
                        return path
                    }
                    if (com.tencent.weishi.core.root.RootShell.isAvailable()) {
                        val quoted = com.tencent.weishi.core.root.RootShell.shellSingleQuote(path)
                        val result = com.tencent.weishi.core.root.RootShell.execSu("[ -e $quoted ] && echo 1", 5000L)
                        if (result.stdout.trim() == "1") {
                            AppLog.d("MainActivity", "✓ File URI verified with root: $path")
                            return path
                        }
                    }
                }
                path
            }
            "content" -> {
                try {
                    // 方法1: 尝试从 MediaStore 获取真实路径
                    val cursor = contentResolver.query(uri, null, null, null, null)
                    cursor?.use {
                        if (it.moveToFirst()) {
                            // 尝试 _data 列
                            val dataIndex = it.getColumnIndex(android.provider.MediaStore.MediaColumns.DATA)
                            if (dataIndex != -1) {
                                val path = it.getString(dataIndex)
                                if (!path.isNullOrEmpty()) {
                                    AppLog.d("MainActivity", "Found path from _data column: $path")
                                    val file = java.io.File(path)
                                    if (file.exists() || verifyPathWithRoot(path)) {
                                        return path
                                    }
                                }
                            }
                            
                            // 尝试 _display_name 列（获取文件名）
                            val nameIndex = it.getColumnIndex(android.provider.MediaStore.MediaColumns.DISPLAY_NAME)
                            if (nameIndex != -1) {
                                val fileName = it.getString(nameIndex)
                                if (!fileName.isNullOrEmpty()) {
                                    AppLog.d("MainActivity", "Found display name: $fileName")
                                    // 使用文件名搜索
                                    val searchResult = searchFileWithRoot(fileName)
                                    if (searchResult != null) {
                                        return searchResult
                                    }
                                }
                            }
                        }
                    }
                    
                    // 方法2: 从 URI 路径提取
                    val path = uri.path
                    AppLog.d("MainActivity", "URI path: $path")
                    if (path != null) {
                        val cleanPath = cleanUriPath(path)
                        AppLog.d("MainActivity", "Cleaned path: $cleanPath")
                        val file = java.io.File(cleanPath)
                        if (file.exists() || verifyPathWithRoot(cleanPath)) {
                            return cleanPath
                        }
                        
                        // 方法3: 使用文件名搜索
                        val fileName = java.io.File(cleanPath).name
                        AppLog.d("MainActivity", "Searching for file: $fileName")
                        val searchResult = searchFileWithRoot(fileName)
                        if (searchResult != null) {
                            return searchResult
                        }
                        return cleanPath
                    }
                    
                    // 方法4: 尝试从 URI 的最后一段获取文件名
                    val lastSegment = uri.lastPathSegment
                    if (lastSegment != null && lastSegment.contains(".")) {
                        AppLog.d("MainActivity", "Trying last segment as filename: $lastSegment")
                        val searchResult = searchFileWithRoot(lastSegment)
                        if (searchResult != null) {
                            return searchResult
                        }
                    }
                    
                    null
                } catch (e: Exception) {
                    AppLog.e("MainActivity", "Error processing content URI", e)
                    uri.path
                }
            }
            else -> {
                AppLog.w("MainActivity", "Unknown URI scheme: ${uri.scheme}")
                uri.path
            }
        }
    }
    
    /**
     * 清理 URI 路径，只提取真实路径，不添加前缀
     */
    private fun cleanUriPath(path: String): String {
        val storagePrefix = "/storage/emulated/0/"
        
        // 直接包含完整路径
        if (path.contains(storagePrefix)) {
            val lastIndex = path.lastIndexOf(storagePrefix)
            return path.substring(lastIndex)
        }
        
        if (path.contains("/sdcard/")) {
            return path.replace("/sdcard/", storagePrefix)
        }
        
        // Android/data 目录
        if (path.contains("Android/data")) {
            val index = path.indexOf("Android/data")
            return storagePrefix + path.substring(index)
        }
        
        // 微信相关目录
        if (path.contains("MicroMsg") || path.contains("tencent")) {
            // 尝试提取微信路径
            if (path.contains("/MicroMsg/")) {
                val index = path.indexOf("/MicroMsg/")
                val beforeMicroMsg = path.substring(0, index)
                if (beforeMicroMsg.contains("tencent")) {
                    val tencentIndex = beforeMicroMsg.lastIndexOf("tencent")
                    return storagePrefix + path.substring(tencentIndex)
                }
            }
            if (path.contains("/tencent/")) {
                val index = path.indexOf("/tencent/")
                return storagePrefix + path.substring(index + 1)
            }
        }
        
        // 常见目录
        val commonDirs = listOf("Download", "Documents", "DCIM", "Pictures", "Movies", "Music")
        for (dir in commonDirs) {
            if (path.contains("/$dir/")) {
                val index = path.indexOf("/$dir/")
                return storagePrefix + path.substring(index + 1)
            }
        }
        
        return path
    }
    
    /**
     * 使用 Root 权限验证路径是否存在
     */
    private fun verifyPathWithRoot(path: String): Boolean {
        if (!com.tencent.weishi.core.root.RootShell.isAvailable()) {
            return false
        }
        
        try {
            val quoted = com.tencent.weishi.core.root.RootShell.shellSingleQuote(path)
            val result = com.tencent.weishi.core.root.RootShell.execSu("[ -e $quoted ] && echo 1", 5000L)
            val exists = result.stdout.trim() == "1"
            if (exists) {
                AppLog.d("MainActivity", "✓ Path verified with root: $path")
            }
            return exists
        } catch (e: Exception) {
            AppLog.e("MainActivity", "Error verifying path with root", e)
            return false
        }
    }
    
    /**
     * 使用 Root 权限搜索文件
     * 在常见目录中搜索指定文件名
     */
    private fun searchFileWithRoot(fileName: String): String? {
        if (!com.tencent.weishi.core.root.RootShell.isAvailable()) {
            return null
        }
        
        try {
            // 搜索常见目录（包括微信目录）
            val searchDirs = listOf(
                // 微信下载目录（优先搜索）
                "/storage/emulated/0/Android/data/com.tencent.mm/MicroMsg/Download",
                "/storage/emulated/0/tencent/MicroMsg/Download",
                "/storage/emulated/0/tencent/MicroMsg/WeiXin",
                // 常规下载目录
                "/storage/emulated/0/Download",
                "/storage/emulated/0/Documents",
                "/storage/emulated/0/DCIM",
                "/storage/emulated/0/Pictures",
                "/storage/emulated/0/Movies",
                "/storage/emulated/0/Music",
                // 其他微信可能的位置
                "/storage/emulated/0/tencent",
                "/storage/emulated/0/Android/data/com.tencent.mm",
                // 根目录（最后搜索）
                "/storage/emulated/0",
                "/sdcard/Download",
                "/sdcard"
            )
            
            val quotedName = com.tencent.weishi.core.root.RootShell.shellSingleQuote(fileName)
            
            for (dir in searchDirs) {
                val quotedDir = com.tencent.weishi.core.root.RootShell.shellSingleQuote(dir)
                // 微信目录搜索深度更大
                val maxDepth = if (dir.contains("tencent") || dir.contains("MicroMsg")) 5 else 3
                val cmd = "find $quotedDir -maxdepth $maxDepth -name $quotedName -type f 2>/dev/null | head -1"
                val result = com.tencent.weishi.core.root.RootShell.execSu(cmd, 10000L)
                
                val foundPath = result.stdout.trim()
                if (foundPath.isNotEmpty() && !foundPath.startsWith("find:")) {
                    AppLog.d("MainActivity", "✓ Found file: $foundPath")
                    return foundPath
                }
            }
            
            AppLog.w("MainActivity", "File not found: $fileName")
            return null
        } catch (e: Exception) {
            AppLog.e("MainActivity", "Error searching file with root", e)
            return null
        }
    }

    companion object {
        private const val ROUTE_FILES = "files"
        private const val ROUTE_APK = "apk_extract"
    }
}
