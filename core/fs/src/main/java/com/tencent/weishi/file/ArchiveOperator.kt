package com.tencent.weishi.file

import java.io.File

/**
 * 归档操作统一抽象接口。
 *
 * 两个实现：
 * - [PureJavaArchiveOperator]：commons-compress 纯 Java，非 root 设备默认路径
 * - [RootBinaryArchiveOperator]：root 下调用 7z 二进制，处理 RAR / 加密 7z / 创建 7z
 */
interface ArchiveOperator {

    /**
     * 列出归档内指定前缀下的直接子项（用于浏览）。
     * @param prefix 目录前缀，空字符串表示根目录；目录以 `/` 结尾。
     */
    suspend fun listChildren(
        archive: File,
        prefix: String = "",
        format: ArchiveFormat
    ): List<ArchiveEntryMeta>

    /**
     * 解压归档内指定条目（文件或目录树）。
     * @param selectionPaths 归档内路径集合，目录以 `/` 结尾。
     * @return [Result.success] 成功；[Result.failure] 携带结构化异常
     *   （[InsufficientWritePermissionException] / [ArchiveCorruptedException] 等）。
     */
    suspend fun extractEntries(
        archive: File,
        targetDir: File,
        selectionPaths: Collection<String>,
        format: ArchiveFormat,
        onProgress: ((Long, Long) -> Unit)? = null
    ): Result<Unit>

    /**
     * 全量解压归档。
     * @return [Result.success] 成功；[Result.failure] 携带结构化异常。
     */
    suspend fun extractAll(
        archive: File,
        targetDir: File,
        format: ArchiveFormat,
        onProgress: ((Long, Long) -> Unit)? = null
    ): Result<Unit>

    /**
     * 创建归档（压缩）。
     * @param format 目标格式；目前纯 Java 支持 ZIP / TAR / TAR_GZ 等。
     * @param level  ZIP 压缩级别（7 档 + APK 模式）；TAR 家族忽略该参数。
     * @return [Result.success] 成功；[Result.failure] 携带结构化异常。
     */
    suspend fun createArchive(
        targetArchive: File,
        sources: List<File>,
        format: ArchiveFormat,
        onProgress: ((Long, Long) -> Unit)? = null,
        level: ZipCompressLevel = ZipCompressLevel.NORMAL
    ): Result<Unit>

    /**
     * 从归档中删除指定条目（仅 ZIP 支持纯 Java；其他格式需 Root 兜底）。
     * @return [Result.success] 成功；[Result.failure] 携带结构化异常。
     */
    suspend fun removeEntries(
        archive: File,
        selectionPaths: Collection<String>,
        format: ArchiveFormat
    ): Result<Unit>
}
