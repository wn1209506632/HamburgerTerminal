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

/**
 * 目标目录对 App 进程不可写，且 root 中转也没成功时抛出。
 *
 * 典型场景：`/data/adb/...` 的 SELinux 类型是 `adb_data_file`，`untrusted_app_34` 域
 * 无论 DAC 权限怎么开都写不进去（chmod 777 也只能报 EACCES）。这类失败必须带上
 * [targetPath]，UI 才能把「哪个路径、为什么、下一步是什么」原样交给用户，
 * 而不是只丢一句「操作失败」。
 */
class ArchiveWriteBlockedException(
    val targetPath: String,
    /** 具体原因（可直接给用户看：失败的命令阶段 / exitCode / 大小不符等）。 */
    val detail: String,
    cause: Throwable? = null
) : IOException("Write blocked for $targetPath: $detail", cause)
