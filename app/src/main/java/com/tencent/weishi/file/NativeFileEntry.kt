package com.tencent.weishi.file

/**
 * 原生文件条目（从 C++ 返回）
 */
data class NativeFileEntry(
    val name: String,
    val isDirectory: Boolean,
    val size: Long,
    val modifiedTime: Long,
    val permissions: Int
)
