package com.tencent.weishi.file

import com.tencent.weishi.core.common.AppLog
import com.tencent.weishi.core.root.spi.SuPathBridge

/**
 * 原生文件扫描器 - JNI 接口
 * MT 管理器同款实现：
 * - 优先 C++ 原生扫描（最快）
 * - 自动尝试 ROOT（使用 ls -la 一次性输出，比循环 stat 快 3-5 倍）
 * - 不再判断是否需要 ROOT，直接并行尝试两种方式
 * - 支持多种 ROOT 管理器：KernelSU, Magisk, APatch 等
 *
 * 关于 [com.tencent.weishi.core.root.spi.SuPathSink]：:core:root 里的 SuResolver 需要在
 * su 路径确定后把「执行体路径」同步给 native 层。旧实现是 SuResolver 直接 import 本类，
 * 而本类又调 SuResolver —— 双向依赖，两者没法拆模块。现在本类实现 SuPathSink 并在
 * so 加载成功后自注册到 [SuPathBridge]，:core:root 编译期不再认识 file 包。
 * 注意本类的包名与 JNI 符号 `Java_com_tencent_weishi_file_NativeFileScanner_*` 写死绑定，**不能改**。
 */
object NativeFileScanner : com.tencent.weishi.core.root.spi.SuPathSink {
    
    private const val TAG = "NativeFileScanner"
    private var isLibraryLoaded = false
    @Volatile private var suInitialized = false

    init {
        try {
            System.loadLibrary("hamburger_native")
            isLibraryLoaded = true
            // 库加载成功才注册 sink：SuPathBridge.publish() 会先问 isAvailable()，
            // 没注册时 SuResolver 那边就是空操作，不会误触 JNI。
            SuPathBridge.sink = this
            AppLog.d(TAG, "Native library loaded")
            // 不再在此处初始化 su，延迟到首次扫描时执行，加快冷启动
        } catch (e: UnsatisfiedLinkError) {
            AppLog.e(TAG, "Failed to load native library", e)
            isLibraryLoaded = false
        }
    }

    /**
     * 延迟初始化 su（首次扫描前调用一次即可）
     * 不再调用 testSuAvailable()（C++ 独立 popen 探测），改为将 Kotlin 侧
     * SuResolver 已探测的结果通过 JNI 同步给 C++，消除双重探测。
     */
    private fun ensureSuInitialized() {
        if (suInitialized) return
        try {
            suInitialized = true
            com.tencent.weishi.core.root.SuResolver.ensureInitialized()
            // 将 Kotlin 侧探测到的 su 执行路径同步给 C++ 层
            val execBinary = com.tencent.weishi.core.root.SuResolver.execSuBinary()
            if (execBinary != "su") {
                setCustomSuPathNative(execBinary)
            }
            // 同步 mount-master 标志：RootShell 已探测 su 是否支持 -mm，
            // 有 -mm 时必须同步给 C++，否则 C++ 层 su 命令在应用私有 namespace 执行，
            // /data/data 等目录看不到全部条目
            try {
                val argv = com.tencent.weishi.core.root.RootShell.suRootArgv()
                val useMM = argv.any { it == "-mm" || it == "--mount-master" }
                setMountMasterNative(useMM)
                AppLog.i(TAG, "mount-master synced: $useMM (argv=${argv.joinToString(" ")})")
            } catch (e: Exception) {
                AppLog.w(TAG, "Failed to sync mount-master flag", e)
            }
            AppLog.i(TAG, "su synced to native: exec=$execBinary display=${com.tencent.weishi.core.root.SuResolver.displaySuPath()}")
        } catch (e: Exception) {
            AppLog.e(TAG, "Failed to initialize su", e)
        }
    }
    
    /**
     * 检查原生库是否可用
     */
    override fun isAvailable(): Boolean = isLibraryLoaded
    
    /**
     * 扫描目录（原生实现）
     * 内部会自动尝试普通权限和 ROOT，不需要外部判断
     * @param path 目录路径
     * @return 文件条目数组，失败返回 null
     */
    fun scanDirectory(path: String): Array<NativeFileEntry>? {
        if (!isLibraryLoaded) {
            AppLog.w(TAG, "Native library not loaded")
            return null
        }
        ensureSuInitialized()

        return try {
            val entries = scanDirectoryNative(path)
            noteRootEvidenceIfUnreadable(path, entries)
            entries
        } catch (e: Exception) {
            AppLog.e(TAG, "Scan failed: $path", e)
            null
        }
    }

    /**
     * Native 层成功列出了 app uid 自己读不到的目录 → 铁证：su 真的在跑。
     *
     * 把这份证据回写给 [com.tencent.weishi.core.root.RootShell]，纠正可能被误标成
     * false 的缓存：否则会出现「列表能进 /data/adb（C++ 用 su），点 .sh 却说没 root
     * （Kotlin 读 SP 的 false）」这种自相矛盾。
     */
    private fun noteRootEvidenceIfUnreadable(path: String, entries: Array<NativeFileEntry>?) {
        if (entries.isNullOrEmpty()) return
        // app 自己就能读的目录说明不了 root，别乱写结论。
        if (runCatching { java.io.File(path).canRead() }.getOrDefault(true)) return
        com.tencent.weishi.core.root.RootShell.noteExternalRootEvidence("native-scan")
    }
    
    /**
     * 扫描目录并排序（只枚举 + 隐藏文件过滤 + 排序，**不做名称过滤**）。
     *
     * P3-B1：名称过滤规则收敛到 Kotlin 侧 `FileQuery` / `InMemoryFilter`，
     * 这里固定给 C++ 传空串关闭它自己的过滤分支 —— 保证全局只有一套匹配规则。
     * @param path 目录路径
     * @param showHidden 是否显示隐藏文件
     * @param sortMode 排序模式：0=名称, 1=大小, 2=时间
     * @param sortAscending 是否升序
     * @return 已排序的文件条目数组，失败返回 null
     */
    fun scanDirectorySorted(
        path: String,
        showHidden: Boolean,
        sortMode: Int,
        sortAscending: Boolean
    ): Array<NativeFileEntry>? {
        if (!isLibraryLoaded) {
            AppLog.w(TAG, "Native library not loaded")
            return null
        }
        ensureSuInitialized()

        return try {
            val entries = scanDirectoryFilteredNative(path, showHidden, "", sortMode, sortAscending)
            noteRootEvidenceIfUnreadable(path, entries)
            entries
        } catch (e: Exception) {
            AppLog.e(TAG, "Filtered scan failed: $path", e)
            null
        }
    }
    
    /**
     * 检查目录是否可访问（原生实现）
     * 内部会自动尝试普通权限和 ROOT，不需要外部判断
     */
    fun canAccessDirectory(path: String): Boolean {
        if (!isLibraryLoaded) return false
        // 不调用 ensureSuInitialized()：canAccessDirectory 频繁调用（导航、返回等），
        // 不应触发昂贵的 su 探测。C++ 层在 opendir 失败时才会按需调用 su。

        return try {
            canAccessDirectoryNative(path)
        } catch (e: Exception) {
            AppLog.e(TAG, "Access check failed: $path", e)
            false
        }
    }
    
    /**
     * 获取文件数量（原生实现，只计数）
     * 内部会自动尝试普通权限和 ROOT，不需要外部判断
     */
    fun getFileCount(path: String): Int {
        if (!isLibraryLoaded) return 0
        
        return try {
            getFileCountNative(path)
        } catch (e: Exception) {
            AppLog.e(TAG, "Count failed: $path", e)
            0
        }
    }
    
    /**
     * 设置自定义 su 路径
     * @param suPath su 可执行文件的完整路径，null 表示自动探测
     */
    override fun setCustomSuPath(suPath: String?) {
        if (!isLibraryLoaded) return
        
        try {
            setCustomSuPathNative(suPath)
            AppLog.d(TAG, "Custom su path set: $suPath")
        } catch (e: Exception) {
            AppLog.e(TAG, "Failed to set custom su path", e)
        }
    }
    
    /**
     * 获取当前使用的 su 路径
     */
    fun getCurrentSuPath(): String? {
        if (!isLibraryLoaded) return null
        
        return try {
            getCurrentSuPathNative()
        } catch (e: Exception) {
            AppLog.e(TAG, "Failed to get current su path", e)
            null
        }
    }
    
    /**
     * 测试 su 是否可用
     */
    fun testSuAvailable(): Boolean {
        if (!isLibraryLoaded) return false
        
        return try {
            testSuAvailableNative()
        } catch (e: Exception) {
            AppLog.e(TAG, "Failed to test su availability", e)
            false
        }
    }
    
    // JNI 原生方法声明
    private external fun scanDirectoryNative(path: String): Array<NativeFileEntry>?
    private external fun scanDirectoryFilteredNative(
        path: String,
        showHidden: Boolean,
        // 恒为空串：C++ 的过滤分支已停用，规则只在 Kotlin 侧（P3-B1）
        unusedFilter: String,
        sortMode: Int,
        sortAscending: Boolean
    ): Array<NativeFileEntry>?
    private external fun canAccessDirectoryNative(path: String): Boolean
    private external fun getFileCountNative(path: String): Int
    private external fun setCustomSuPathNative(suPath: String?)
    private external fun getCurrentSuPathNative(): String?
    private external fun testSuAvailableNative(): Boolean
    private external fun setMountMasterNative(useMountMaster: Boolean)
}
