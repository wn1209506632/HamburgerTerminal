package com.tencent.weishi.core.common

import android.util.Base64

/**
 * Shell 路径/参数转义（POSIX sh）。
 * 用于交互终端一行命令、su -c 脚本片段等。
 */
object ShellEscape {

    /** 单引号包裹：路径中可含空格、( )、&、$ 等，仅不能含单引号本身。 */
    fun shellSingleQuote(value: String): String =
        "'" + value.replace("'", "'\\''") + "'"

    /**
     * 优先单引号赋值（无 busybox 子进程）；含 `'` 时回退 base64。
     */
    fun shellAssignPath(varName: String, absolutePath: String, busyboxPath: String): String {
        if ("'" !in absolutePath) {
            return "$varName=${shellSingleQuote(absolutePath)}"
        }
        return shellAssignPathFromBase64(varName, absolutePath, busyboxPath)
    }

    /**
     * 在 shell 中生成变量赋值：路径可含任意 UTF-8（含单引号、$、括号、空格）。
     * 使用 busybox/base64 解码，避免多层引号嵌套。
     */
    fun shellAssignPathFromBase64(varName: String, absolutePath: String, busyboxPath: String): String {
        val b64 = Base64.encodeToString(absolutePath.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val bb = shellSingleQuote(busyboxPath)
        return buildString {
            append(varName).append("=$(").append(bb).append(" base64 -d <<'WISHI_EOF'\n")
            append(b64)
            append("\nWISHI_EOF\n)")
        }
    }

    /** 引用已赋值的 shell 变量（用于 bash/sh 执行）。 */
    fun shellExpandVar(varName: String): String = "\"\$$varName\""

    /**
     * 将完整 shell 命令写入变量（供 `script -c "$VAR"` 使用，避免 -c 参数内嵌套双引号碎裂）。
     */
    fun shellAssignCommandFromBase64(varName: String, shellCommand: String, busyboxPath: String): String {
        val b64 = Base64.encodeToString(shellCommand.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val bb = shellSingleQuote(busyboxPath)
        return buildString {
            append(varName).append("=$(").append(bb).append(" base64 -d <<'WISHI_CMD_EOF'\n")
            append(b64)
            append("\nWISHI_CMD_EOF\n)")
        }
    }
}
