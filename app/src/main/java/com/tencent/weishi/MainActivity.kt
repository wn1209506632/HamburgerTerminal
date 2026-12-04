package com.tencent.weishi

import android.Manifest
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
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
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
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
import com.tencent.weishi.file.ExternalPathGuard
import com.tencent.weishi.core.prefs.AppSettings
import com.tencent.weishi.core.prefs.TerminalPrefs
import com.tencent.weishi.core.terminal.TerminalScreen
import com.tencent.weishi.designsystem.MiniDualFileTheme
import com.tencent.weishi.core.common.AppLog
import com.tencent.weishi.file.search.FileSearchEngine
import com.tencent.weishi.file.search.SearchProgress
import com.tencent.weishi.file.search.SearchSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

private const val TAG = "MainActivity"
private const val IPC_PERMISSION = "com.tencent.weishi.permission.IPC"
private const val ACTION_LOCATE_FILE = "com.tencent.weishi.action.LOCATE_FILE"
private const val ACTION_OPEN_DIRECTORY = "com.tencent.weishi.action.OPEN_DIRECTORY"

/**
 * 单 Activity：文件双栏 + 终端路由（cwd / 可选脚本路径）。
 */
class MainActivity : ComponentActivity() {
    
    // 用于触发外部Intent处理的状态
    private val externalPathState = mutableStateOf<Pair<String?, Boolean>?>(null)

    /** 全局 UI 偏好；状态栏图标明暗要读它，不能读系统的 uiMode */
    private lateinit var appSettings: AppSettings

    override fun onCreate(savedInstanceState: Bundle?) {
        // 官方 SplashScreen API：必须在 super.onCreate 之前调用
        val splashScreen = installSplashScreen()
        val splashReady = mutableStateOf(false)
        splashScreen.setKeepOnScreenCondition { !splashReady.value }

        super.onCreate(savedInstanceState)
        appSettings = AppSettings(this)
        applySystemBarTheme(isDark = appSettings.useDarkTheme)
        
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
            var useDarkTheme by remember { mutableStateOf(appSettings.useDarkTheme) }
            MiniDualFileTheme(useDarkTheme = useDarkTheme) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    val navController = rememberNavController()
                    val vm: DualPaneViewModel = viewModel()
                    val terminalPrefs = remember { TerminalPrefs(applicationContext) }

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
                                        // 外部 Intent 来源：强制走白名单，越界保持默认目录
                                        vm.forceJumpTo(
                                            vm.activePane,
                                            parentDir,
                                            allowedRoots = externalAllowedRoots()
                                        )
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
                                // 处理返回键：返回上级目录。canGoUp 只判层级、不做 IO，
                                // 原来的 parent.canRead() 在 root 目录上会误判成「没有上级」
                                if (vm.canGoUp(vm.activePane)) {
                                    vm.goUp(vm.activePane)
                                } else {
                                    finishAffinity()
                                }
                            }
                            DualPaneFileScreen(
                                vm = vm,
                                settings = appSettings,
                                terminalPrefs = terminalPrefs,
                                onDarkThemeChange = {
                                    appSettings.useDarkTheme = it
                                    useDarkTheme = it
                                    // 设置里切深浅不重建 Activity：立即同步系统栏图标，避免等下一次冷启
                                    applySystemBarTheme(isDark = it)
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
     * 状态栏 / 导航栏样式：图标明暗只认 **App 自己的深浅主题**。
     *
     * `SystemBarStyle.auto(lightScrim, darkScrim) { detectDarkMode }` 的语义容易写反：
     *   - lambda 返回 **true** → 视为深色背景，用 darkScrim，配 **浅色图标**；
     *   - lambda 返回 **false** → 浅色背景，用 lightScrim，配 **深色图标**。
     * 所以这里直接返回 `isDark`，不要取反。
     *
     * 为什么不能沿用无参 [enableEdgeToEdge]：它的默认 detectDarkMode 读的是
     * `resources.configuration.uiMode`，即「系统深色模式」，而本 App 的深浅由
     * AppSettings.useDarkTheme 独立控制。两者不一致时（系统浅色 + App 深色，或反之）
     * 图标与背景同色，状态栏整条看不见。
     *
     * 背景两个 scrim 都取 TRANSPARENT：状态栏交给 Compose 的 Surface 上色，
     * 深浅两套都自然贴合。旧 ROM（API 26-28）上导航栏透明可能对比度不足，
     * 但 DualPaneFileScreen 已用 navigationBars padding 抬升底栏，可接受。
     */
    private fun applySystemBarTheme(isDark: Boolean) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) { isDark },
            navigationBarStyle = SystemBarStyle.auto(Color.TRANSPARENT, Color.TRANSPARENT) { isDark }
        )
        // 双保险：部分 ROM（实测 Realme ColorOS）在运行中改 scrim 后不重发图标外观，
        // 直接写 InsetsController，设置页切深浅立刻跟上，不需要重建 Activity。
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = !isDark
            isAppearanceLightNavigationBars = !isDark
        }
    }

    /**
     * 处理外部Intent。
     *
     * 三条硬约束（审计 H-1）：
     * 1. 只接受 content://，file:// 一律拒绝（含 SEND 的 EXTRA_STREAM）；
     * 2. 自定义 action（LOCATE_FILE / OPEN_DIRECTORY）要求调用方持有
     *    [IPC_PERMISSION]（signature 级），无调用方包名 / 第三方应用一律拒绝；
     * 3. 解析出的路径必须落在 [externalAllowedRoots] 内，否则不跳转、停在默认目录。
     *
     * 桌面图标（ACTION_MAIN）与用户在本应用内的跳转不走这里，不受影响。
     */
    private fun handleExternalIntent(intent: Intent?) {
        val action = intent?.action ?: return
        if (action == Intent.ACTION_MAIN) return

        val customAction = action == ACTION_OPEN_DIRECTORY || action == ACTION_LOCATE_FILE
        if (customAction && !isTrustedIpcCaller(action)) {
            AppLog.w(TAG, "Rejected $action from untrusted caller: ${launchedFromPackageCompat()}")
            return
        }

        val shouldLocateFile = action != ACTION_OPEN_DIRECTORY
        val uri: Uri = when (action) {
            Intent.ACTION_VIEW, Intent.ACTION_EDIT, ACTION_LOCATE_FILE, ACTION_OPEN_DIRECTORY -> intent.data
            Intent.ACTION_SEND -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, android.net.Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra<android.net.Uri>(Intent.EXTRA_STREAM)
            }
            else -> null
        } ?: return

        // file:// 直接拒绝：跨应用 file URI 自 Android 7 起就不该被接受
        if (uri.scheme != "content") {
            AppLog.w(TAG, "Rejected external intent with scheme=${uri.scheme}")
            return
        }

        // 路径解析要读盘（兜底还会按文件名扫存储），一律扔到 IO：
        // 旧实现在 onCreate 主线程串行跑 14 个目录的 `su find`，最坏 140s 直接 ANR。
        lifecycleScope.launch {
            val path = withContext(Dispatchers.IO) { getPathFromUri(uri) } ?: return@launch
            val roots = externalAllowedRoots()
            if (!ExternalPathGuard.isAllowed(path, roots)) {
                AppLog.w(TAG, "Rejected external path outside allowed roots: $path")
                return@launch
            }
            externalPathState.value = Pair(path, shouldLocateFile)
        }
    }

    /** 启动方包名；取不到（shell/adb、系统内部）返回 null */
    private fun launchedFromPackageCompat(): String? = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) launchedFromPackage else null
    } catch (t: Throwable) {
        null
    }

    /**
     * 调用方是否可信：本应用自身、系统（android），或持有 signature 级 IPC 权限的应用。
     * 无包名（shell/adb 或无记录）一律不可信——自定义 action 不是给命令行用的。
     */
    private fun isTrustedIpcCaller(action: String): Boolean {
        val pkg = launchedFromPackageCompat()
        if (pkg.isNullOrBlank()) {
            AppLog.w(TAG, "$action: caller package unknown, denied")
            return false
        }
        if (pkg == packageName) return true
        if (pkg == "android") return true
        val granted = try {
            packageManager.checkPermission(IPC_PERMISSION, pkg) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        } catch (t: Throwable) {
            false
        }
        if (!granted) AppLog.w(TAG, "$action: caller $pkg lacks $IPC_PERMISSION")
        return granted
    }

    /** 外部 Intent 允许进入的存储根：主存储 + 各外置存储卡（不含应用私有目录与系统分区） */
    private fun externalAllowedRoots(): List<File> {
        val roots = LinkedHashSet<File>()
        @Suppress("DEPRECATION")
        Environment.getExternalStorageDirectory()?.let { roots.add(it) }
        try {
            getExternalFilesDirs(null).forEach { dir ->
                val abs = dir?.absolutePath ?: return@forEach
                // .../Android/data/<pkg>/files → 取该存储的根
                val idx = abs.indexOf("/Android/")
                roots.add(if (idx > 0) File(abs.substring(0, idx)) else dir)
            }
        } catch (t: Throwable) {
            AppLog.w(TAG, "externalFilesDirs unavailable", t)
        }
        return roots.toList()
    }
    
    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        // 处理应用已启动时收到的新Intent
        intent?.let {
            setIntent(it)
            handleExternalIntent(it)
        }
    }
    
    /**
     * 回到前台时补一次 root 重探。
     *
     * 典型场景：用户第一次点 .sh 触发 KernelSU 授权弹窗 → 切到授权页点「允许」→
     * 切回 App，进程还活着、RootShell 内存里或 SP 里还挂着 false。这里只做
     * 「没确认 root 就后台探一次」，已确认（true）时零开销，也绝不阻塞 UI 线程。
     */
    override fun onResume() {
        super.onResume()
        try {
            com.tencent.weishi.core.root.RootShell.refreshAvailabilityAsync()
        } catch (e: Exception) {
            AppLog.w(TAG, "onResume root refresh failed", e)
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
     * 从 content:// Uri 解析真实路径。
     *
     * 只处理 content://，file:// 与其它 scheme 直接返回 null（含 root 探测在内的
     * 旧逻辑已删除——那正是外部 Intent 借 root 枚举 /data 的入口）。
     * 任何候选路径都必须通过 [ExternalPathGuard] 白名单才可能返回。
     */
    private suspend fun getPathFromUri(uri: android.net.Uri): String? {
        AppLog.d(TAG, "Processing URI (scheme: ${uri.scheme})")
        if (uri.scheme != "content") {
            AppLog.w(TAG, "Rejected URI scheme: ${uri.scheme}")
            return null
        }

        val roots = externalAllowedRoots()
        // 白名单兜底：provider 的 _data 列同样可能指向 /data/adb
        fun accept(candidate: String?): String? {
            if (candidate.isNullOrBlank()) return null
            if (!ExternalPathGuard.isAllowed(candidate, roots)) {
                AppLog.w(TAG, "Path outside allowed roots, dropped")
                return null
            }
            return candidate
        }

        return try {
            // 方法1: 尝试从 MediaStore 获取真实路径
            val cursor = contentResolver.query(uri, null, null, null, null)
            cursor?.use {
                if (it.moveToFirst()) {
                    val dataIndex = it.getColumnIndex(android.provider.MediaStore.MediaColumns.DATA)
                    if (dataIndex != -1) {
                        accept(it.getString(dataIndex))?.let { found -> return found }
                    }

                    val nameIndex = it.getColumnIndex(android.provider.MediaStore.MediaColumns.DISPLAY_NAME)
                    if (nameIndex != -1) {
                        val fileName = it.getString(nameIndex)
                        if (!fileName.isNullOrBlank()) {
                            accept(findFileByName(fileName))?.let { found -> return found }
                        }
                    }
                }
            }

            // 方法2: 从 URI 路径提取
            uri.path?.let { rawPath ->
                val cleanPath = cleanUriPath(rawPath)
                accept(cleanPath)?.let { found -> return found }
                if (!java.io.File(cleanPath).exists()) {
                    // 方法3: 用文件名在存储根下搜索
                    accept(findFileByName(java.io.File(cleanPath).name))?.let { found -> return found }
                }
            }

            // 方法4: 尝试从 URI 的最后一段获取文件名
            uri.lastPathSegment?.takeIf { it.contains(".") }?.let { segment ->
                accept(findFileByName(segment))?.let { found -> return found }
            }

            null
        } catch (e: Exception) {
            AppLog.e(TAG, "Error processing content URI", e)
            null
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
     * 按文件名在允许的存储根下定位文件（外部 Intent 的兜底路径）。
     *
     * 旧实现是「14 个目录 × 10s 串行 `su find`、在 onCreate 主线程跑」，最坏 140s；
     * 现在改成 [FileSearchEngine] 的 Flow：
     *  - 遍历 `flowOn(Dispatchers.IO)`，主线程只等结果；
     *  - 命中即停（`take` + `first` 语义），不用跑满整棵树；
     *  - 每个存储根 [SEARCH_TIMEOUT_MS] 超时，最坏耗时有上界；
     *  - 目录 Java 读得到就走 walkTopDown，读不到才走 RootShell。
     *
     * 调用方必须是协程（见 [handleExternalIntent]），且已经在 IO 上。
     */
    private suspend fun findFileByName(fileName: String): String? {
        if (fileName.isBlank()) return null
        val spec = SearchSpec(pattern = fileName, recursive = true)
        for (root in externalAllowedRoots()) {
            val effective = if (root.canRead()) spec else spec.copy(useRoot = true)
            val candidates = withTimeoutOrNull(SEARCH_TIMEOUT_MS) {
                FileSearchEngine.search(root.absolutePath, effective)
                    .filterIsInstance<SearchProgress.Found>()
                    .map { it.result }
                    .take(SEARCH_CANDIDATE_LIMIT)
                    .toList()
            }.orEmpty()
            candidates.firstOrNull { it.name.equals(fileName, ignoreCase = true) }?.let {
                AppLog.d(TAG, "Located by name: ${it.path}")
                return it.path
            }
            candidates.firstOrNull()?.let {
                AppLog.d(TAG, "Located by fuzzy name: ${it.path}")
                return it.path
            }
        }
        AppLog.w(TAG, "File not found by name: $fileName")
        return null
    }

    companion object {
        private const val ROUTE_FILES = "files"
        private const val ROUTE_APK = "apk_extract"

        /** 单个存储根按名定位的上限（毫秒）；外部 Intent 不能无限等 */
        private const val SEARCH_TIMEOUT_MS = 8_000L

        /** 一次最多看多少条候选（够判断「有没有同名文件」，不用扫完全树） */
        private const val SEARCH_CANDIDATE_LIMIT = 20
    }
}
