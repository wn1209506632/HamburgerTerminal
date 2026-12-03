package com.tencent.weishi.file

import java.io.File
import java.io.RandomAccessFile

/**
 * 支持的归档格式枚举。
 *
 * 纯 Java 路径：ZIP / TAR / GZ / BZ2 / XZ / ZST / SEVEN_Z（只读解压）
 * 需要 Root 兜底：RAR、加密 7z、创建 7z
 */
enum class ArchiveFormat {
    ZIP,        // .zip .jar .apk
    SEVEN_Z,    // .7z（纯 Java 只读，不支持加密/创建）
    RAR,        // .rar（仅 Root 二进制）
    TAR,        // .tar
    TAR_GZ,     // .tar.gz .tgz
    TAR_BZ2,    // .tar.bz2 .tbz2
    TAR_XZ,     // .tar.xz .txz
    TAR_ZST,    // .tar.zst .tzst
    GZ,         // .gz（单文件压缩）
    BZ2,        // .bz2
    XZ,         // .xz
    ZST,        // .zst
    UNKNOWN;

    /** 是否为可识别的归档格式。 */
    fun isKnown(): Boolean = this != UNKNOWN

    /** 纯 Java（commons-compress）是否支持读取/浏览。 */
    fun isJavaReadable(): Boolean = when (this) {
        ZIP, TAR, TAR_GZ, TAR_BZ2, TAR_XZ, TAR_ZST, SEVEN_Z,
        GZ, BZ2, XZ, ZST -> true
        RAR, UNKNOWN -> false
    }

    /** 是否为 TAR 组合归档（tar.gz / tar.bz2 等）。 */
    fun isTarComposite(): Boolean = when (this) {
        TAR, TAR_GZ, TAR_BZ2, TAR_XZ, TAR_ZST -> true
        else -> false
    }

    /** 纯 Java 是否支持写入/创建。 */
    fun isJavaWritable(): Boolean = when (this) {
        ZIP, TAR, TAR_GZ, TAR_BZ2, TAR_XZ, TAR_ZST, GZ, BZ2, XZ, ZST -> true
        SEVEN_Z, RAR, UNKNOWN -> false
    }

    /** 是否必须走 Root 二进制路径。 */
    fun requiresRootBinary(): Boolean = when (this) {
        RAR, UNKNOWN -> true
        else -> false
    }

    /** 默认文件扩展名。 */
    fun defaultExtension(): String = when (this) {
        ZIP -> ".zip"
        SEVEN_Z -> ".7z"
        RAR -> ".rar"
        TAR -> ".tar"
        TAR_GZ -> ".tar.gz"
        TAR_BZ2 -> ".tar.bz2"
        TAR_XZ -> ".tar.xz"
        TAR_ZST -> ".tar.zst"
        GZ -> ".gz"
        BZ2 -> ".bz2"
        XZ -> ".xz"
        ZST -> ".zst"
        UNKNOWN -> ""
    }

    companion object {
        /**
         * 根据文件扩展名检测归档格式。
         * 对于 .7z 格式，会进一步读取文件头判断是否为加密 7z。
         */
        fun detect(file: File): ArchiveFormat {
            val name = file.name.lowercase()
            return when {
                name.endsWith(".tar.gz") || name.endsWith(".tgz") -> TAR_GZ
                name.endsWith(".tar.bz2") || name.endsWith(".tbz2") -> TAR_BZ2
                name.endsWith(".tar.xz") || name.endsWith(".txz") -> TAR_XZ
                name.endsWith(".tar.zst") || name.endsWith(".tzst") -> TAR_ZST
                name.endsWith(".tar") -> TAR
                name.endsWith(".zip") || name.endsWith(".jar") || name.endsWith(".apk") ||
                    isApkFileName(name) -> ZIP
                name.endsWith(".7z") -> SEVEN_Z
                name.endsWith(".rar") -> RAR
                name.endsWith(".gz") -> GZ
                name.endsWith(".bz2") -> BZ2
                name.endsWith(".xz") -> XZ
                name.endsWith(".zst") -> ZST
                else -> UNKNOWN
            }
        }

        /**
         * 读取文件头魔数判断是否为加密 7z。
         * 7z 文件头：37 7A BC AF 27 1C，随后 2 字节为版本号，
         * 再后 4 字节为 CRC，接着是 nextHeaderOffset / nextHeaderSize / nextHeaderCRC。
         * 简化判断：若 nextHeaderSize == 0 则通常表示加密（头部无额外元数据）。
         */
        fun isEncrypted7z(file: File): Boolean {
            if (detect(file) != SEVEN_Z) return false
            return try {
                RandomAccessFile(file, "r").use { raf ->
                    if (raf.length() < 32) return false
                    val sig = ByteArray(6)
                    raf.readFully(sig)
                    // 7z signature: 37 7A BC AF 27 1C
                    if (sig[0] != 0x37.toByte() || sig[1] != 0x7A.toByte() ||
                        sig[2] != 0xBC.toByte() || sig[3] != 0xAF.toByte() ||
                        sig[4] != 0x27.toByte() || sig[5] != 0x1C.toByte()
                    ) return false
                    // skip version(2) + startHeaderCRC(4) = 6 bytes
                    raf.skipBytes(6)
                    // StartHeader: nextHeaderOffset(8) + nextHeaderSize(8) + nextHeaderCRC(4)
                    raf.skipBytes(8) // skip nextHeaderOffset
                    val sizeBuf = ByteArray(8)
                    raf.readFully(sizeBuf)
                    val nextHeaderSize = bytesToLong(sizeBuf)
                    nextHeaderSize == 0L
                }
            } catch (_: Exception) {
                false
            }
        }

        private fun bytesToLong(b: ByteArray): Long {
            var v = 0L
            for (i in 0 until 8) {
                v = v or ((b[i].toLong() and 0xFF) shl (i * 8))
            }
            return v
        }
    }
}
