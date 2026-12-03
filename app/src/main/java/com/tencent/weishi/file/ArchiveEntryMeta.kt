package com.tencent.weishi.file

/**
 * 归档内条目的元数据，适用于所有格式（ZIP / TAR / 7z 等）。
 *
 * 替代原 ZipChildEntry，统一用于 ArchiveBrowserPane 浏览。
 */
data class ArchiveEntryMeta(
    val displayName: String,
    /** 归档内完整路径，目录以 `/` 结尾。保留旧名 zipPath 以兼容 UI 层。 */
    val zipPath: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val modifiedMs: Long
)
