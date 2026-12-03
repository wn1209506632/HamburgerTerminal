package com.tencent.weishi.file

import java.io.IOException

/**
 * Root 环境下 7z / busybox 7z 二进制不可用时抛出。
 *
 * 典型场景：设备已 root 但未安装 7z 二进制，或 busybox 不含 7z 模块。
 */
class MissingBinaryException(
    message: String = "Required binary not available on device",
    cause: Throwable? = null
) : IOException(message, cause)

/**
 * Root shell 执行命令失败时抛出（exitCode != 0 且输出不含成功标记）。
 *
 * 与 [MissingBinaryException] 区分：二进制存在但执行出错（权限、参数、磁盘满等）。
 */
class RootExecuteException(
    message: String = "Root shell execution failed",
    cause: Throwable? = null
) : IOException(message, cause)

/**
 * 归档文件损坏或格式异常时抛出。
 *
 * 典型场景：Zip Slip 检测命中、commons-compress 解析异常、7z 报告 "Unexpected end of archive"。
 */
class ArchiveCorruptedException(
    message: String = "Archive is corrupted or malformed",
    cause: Throwable? = null
) : IOException(message, cause)
