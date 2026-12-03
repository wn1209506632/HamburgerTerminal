package com.tencent.weishi.file

import com.tencent.weishi.core.root.RootShell
import java.io.File
import java.io.FileInputStream
import kotlin.math.min

/** 文本可读扩展名与体量判断（应用内编辑）。 */
object EditableTextFiles {
    private val extensions = setOf(
        "txt", "log", "md", "markdown", "json", "xml", "csv", "cfg", "ini", "conf",
        "properties", "prop", "gitignore", "htm", "html", "css", "kt", "java", "c", "h",
        "cpp", "hpp", "py", "sh", "bash", "rc", "env", "yml", "yaml", "gradle", "kts",
        "toml", "lst", "smali", "aidl", "proto", "bnf", "lex", "gitattributes"
    )

    const val MAX_EDIT_BYTES: Int = 10_000_000 // 增加到 10MB

    fun isProbablyEditable(file: File): Boolean {
        if (!file.isFile) return false
        val len = try {
            file.length()
        } catch (_: Exception) {
            return false
        }
        if (len > MAX_EDIT_BYTES) return false
        val e = file.extension.lowercase()
        if (e in extensions) return true
        return e.isEmpty() && len < 512_000L
    }
}

/**
 * 读取/写入 UTF-8 文本；不可读路径在具备 Root 时用 `head`/`cp`。
 */
object FileTextAccess {

    fun readUtf8(file: File, maxBytes: Int = EditableTextFiles.MAX_EDIT_BYTES): String? {
        val cap = min(maxBytes, EditableTextFiles.MAX_EDIT_BYTES)
        try {
            if (file.isFile && file.canRead()) {
                FileInputStream(file).use { ins ->
                    val buf = ByteArray(cap + 1)
                    var total = 0
                    while (total < buf.size) {
                        val n = ins.read(buf, total, buf.size - total)
                        if (n <= -1) break
                        total += n
                    }
                    if (total > cap) return null
                    return buf.copyOf(total).toString(Charsets.UTF_8)
                }
            }
        } catch (_: Exception) {
        }
        // 普通 API 失败，尝试 ROOT（不判断，直接尝试）
        val q = RootShell.shellSingleQuote(file.absolutePath)
        val r = RootShell.execSu("head -c $cap $q 2>/dev/null", timeoutMs = 30_000)
        if (r.exitCode != 0) return null
        val out = r.stdout
        if (out.toByteArray(Charsets.UTF_8).size >= cap) return null
        return out
    }

    fun writeUtf8(file: File, text: String, cacheDir: File): Boolean {
        try {
            file.parentFile?.mkdirs()
            file.writeText(text, Charsets.UTF_8)
            return true
        } catch (_: Exception) {
        }
        // 普通 API 失败，尝试 ROOT（不判断，直接尝试）
        val tmp = File(cacheDir, ".txt_edit_${System.currentTimeMillis()}.tmp")
        return try {
            tmp.parentFile?.mkdirs()
            tmp.writeText(text, Charsets.UTF_8)
            val src = RootShell.shellSingleQuote(tmp.absolutePath)
            val dst = RootShell.shellSingleQuote(file.absolutePath)
            val r = RootShell.execSu("cp $src $dst && chmod 0644 $dst 2>/dev/null", timeoutMs = 60_000)
            r.exitCode == 0
        } catch (_: Exception) {
            false
        } finally {
            tmp.delete()
        }
    }
}
