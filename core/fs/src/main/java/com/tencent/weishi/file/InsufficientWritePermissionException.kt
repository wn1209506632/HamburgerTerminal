package com.tencent.weishi.file

import java.io.IOException

/**
 * 当解压目标目录受系统保护、应用进程无权写入时抛出。
 *
 * 典型场景：Android 11+ 的 `/storage/emulated/0/Android/data/` 等目录，
 * `File.mkdirs()` 返回 false、`FileOutputStream` 抛出 `FileNotFoundException("Permission denied")`。
 *
 * 继承 [IOException]：Kotlin 中无需 throws 声明，协程边界自然传播。
 * [ArchiveUtils] 捕获此异常后路由到 root 兜底；root 不可用时重新抛出，UI 层显示针对性提示。
 *
 * @param targetPath 无法创建或写入的目标目录绝对路径
 */
class InsufficientWritePermissionException(
    val targetPath: String,
    cause: Throwable? = null
) : IOException("Cannot write to protected directory: $targetPath", cause)
