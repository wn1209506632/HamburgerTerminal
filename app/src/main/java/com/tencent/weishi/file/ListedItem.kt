package com.tencent.weishi.file

import java.io.File

/**
 * 列表展示用条目：统一携带路径、大小、时间与权限展示，便于 Root 与普通目录共用。
 */
data class ListedItem(
    val file: File,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val modifiedMs: Long,
    /** 三位八进制权限或简要描述，可为空 */
    val permissionDisplay: String?,
    /** 若为「返回上级」等虚拟项，覆盖展示名（如 `..`） */
    val displayName: String? = null
)
