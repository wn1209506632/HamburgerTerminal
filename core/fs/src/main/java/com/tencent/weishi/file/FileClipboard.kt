package com.tencent.weishi.file

import java.io.File

/**
 * 跨栏复制 / 剪切暂存：轻量内存单例，无后台服务。
 */
object FileClipboard {
    enum class Mode { NONE, COPY, CUT }

    var mode: Mode = Mode.NONE
        private set

    var files: List<File> = emptyList()
        private set

    fun setCopy(files: List<File>) {
        mode = Mode.COPY
        this.files = files.toList()
    }

    fun setCut(files: List<File>) {
        mode = Mode.CUT
        this.files = files.toList()
    }

    fun clear() {
        mode = Mode.NONE
        files = emptyList()
    }

    val hasContent: Boolean
        get() = mode != Mode.NONE && files.isNotEmpty()
}
