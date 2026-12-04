package com.tencent.weishi.file

/**
 * ZIP 内文本条目直编策略（MT 规格 §4 第 4 条：ZIP 内直接编辑文件，返回时提示是否重新打包替换）。
 *
 * 全部是纯函数（无 Android 依赖），:app 的 JVM 单测直接调用：白名单 / 体积 / NUL 判定
 * 不需要真 ZIP 也能验证。
 */
object ZipTextEditPolicy {

    /**
     * 可编辑上限：512KB。
     *
     * 超过就拒绝——Compose 输入框对超大文本的按键延迟会肉眼可见，而且用户真要在包里改
     * 这么大的文件，多半是先解出来用别的工具改。这里宁可拒编，也不让编辑器卡死。
     */
    const val MAX_EDIT_BYTES: Int = 512 * 1024

    /** 判定二进制时扫描的前若干字节（NUL 通常出现在头部；整文件扫没有意义）。 */
    const val BINARY_SCAN_BYTES: Int = 8 * 1024

    /**
     * 可编辑后缀白名单（小写，不含点）。
     *
     * 只收「纯文本 + 配置文件 + 源码」这一类；图片 / 音视频 / 可执行 / 压缩包
     * 一律不在表内，双击直接提示无法编辑，不进编辑器。
     */
    val TEXT_EXTENSIONS: Set<String> = setOf(
        "txt", "text", "md", "markdown", "rst", "log",
        "json", "xml", "yml", "yaml", "toml", "ini", "conf", "cfg", "properties", "prop",
        "csv", "tsv", "lst", "diff", "patch",
        "sh", "bash", "zsh", "bat", "cmd", "ps1", "rc", "env",
        "html", "htm", "css", "js", "ts", "jsx", "tsx", "vue", "sql",
        "gradle", "kts", "kt", "java", "smali", "aidl", "proto", "bnf",
        "py", "rb", "pl", "lua", "go", "rs", "c", "h", "cpp", "hpp", "cc", "hh",
        "gitignore", "gitattributes", "editorconfig"
    )

    /** 后缀是否在白名单内（后缀解析复用 [ZipEntryPolicy.extensionOf]，与压缩级别判定同一口径）。 */
    fun isTextName(entryName: String): Boolean = ZipEntryPolicy.extensionOf(entryName) in TEXT_EXTENSIONS

    /**
     * 是否允许打开编辑器：后缀在白名单内，且体积不超过 [MAX_EDIT_BYTES]。
     *
     * @param sizeBytes 条目在包内的原始（未压缩）大小；未知时传 0 或 -1，真正的上限由读取阶段把关。
     */
    fun isEditable(entryName: String, sizeBytes: Long): Boolean =
        isTextName(entryName) && (sizeBytes <= 0L || sizeBytes <= MAX_EDIT_BYTES.toLong())

    /**
     * 前 [scanBytes] 字节里出现 NUL（0x00）即判定为二进制。
     *
     * UTF-16 文本会带 NUL，同样被拒——本应用的编辑器只认 UTF-8，宁可拒编也不写出半截乱码。
     */
    fun looksBinary(bytes: ByteArray, scanBytes: Int = BINARY_SCAN_BYTES): Boolean {
        val limit = minOf(bytes.size, scanBytes)
        for (i in 0 until limit) {
            if (bytes[i] == 0.toByte()) return true
        }
        return false
    }
}

/**
 * 读取 ZIP 内单个文本条目的结果。
 *
 * 每种失败都对应 UI 上一句不同的话，所以不用 `null` 一把梭：
 * - [NotText] 后缀不在白名单（png / apk / so …）
 * - [BinaryOrTooLarge] 超过 512KB 或内容含 NUL
 * - [Encrypted] 条目加密，拿不到明文
 * - [NotFound] 条目不存在（包被外部改动过）
 * - [Failed] 打开/解压失败（包损坏、格式不支持等）
 */
sealed class ZipTextRead {
    class Ok(val text: String, val sizeBytes: Long) : ZipTextRead()
    object NotText : ZipTextRead()
    object BinaryOrTooLarge : ZipTextRead()
    object Encrypted : ZipTextRead()
    object NotFound : ZipTextRead()
    object Failed : ZipTextRead()
}
