package com.tencent.weishi.core.root.spi

/**
 * 把「su 执行体路径」递给 native 扫描层的接口（由上层 :app 实现，本模块不认识实现者）。
 *
 * 拆 :core:root 之前，SuResolver 直接 import 了 :app 里的 NativeFileScanner（file 包），
 * 而 NativeFileScanner 又反过来调 SuResolver / RootShell —— 同一个模块内的双向依赖，
 * 谁也没法独立编译/测试。
 *
 * 现在方向改成单向：本接口留在 :core:root，NativeFileScanner 在 :app 侧实现它，
 * 并在 native 库加载成功后调用 [SuPathBridge.sink] 自注册。:core:root 的编译期
 * 依赖里不再出现 file 包的任何符号（含全限定名调用）。
 */
interface SuPathSink {

    /** native 扫描层是否就绪（库已加载）。未就绪时调用 [setCustomSuPath] 没有意义。 */
    fun isAvailable(): Boolean

    /**
     * 设置 native 侧使用的 su 可执行路径。
     * @param suPath 可执行体路径；null 表示回到自动探测。
     */
    fun setCustomSuPath(suPath: String?)
}

/**
 * [SuPathSink] 的注册表。
 *
 * 只做两件事：保存实现、按 `isAvailable()` 过滤后转发。这里的 `isAvailable()`
 * 前置判断不是多余的防御 —— 它保留了原 `SuResolver.syncToNative` / `reset`
 * 的语义：native 库没加载时不去碰 native 状态（旧代码在没有 so 的设备上
 * `setCustomSuPath` 也是直接 return 的，走 JNI 会抛 UnsatisfiedLinkError）。
 */
object SuPathBridge {

    @Volatile
    var sink: SuPathSink? = null

    fun publish(execBinary: String?) {
        val s = sink ?: return
        if (s.isAvailable()) s.setCustomSuPath(execBinary)
    }
}
