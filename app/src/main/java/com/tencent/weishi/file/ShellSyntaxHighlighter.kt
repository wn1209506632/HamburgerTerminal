package com.tencent.weishi.file

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString

/**
 * Shell 脚本语法高亮
 */
object ShellSyntaxHighlighter {

    private val keywordColor = Color(0xFF569CD6) // 蓝色 - 关键字
    private val stringColor = Color(0xFFCE9178) // 橙色 - 字符串
    private val commentColor = Color(0xFF6A9955) // 绿色 - 注释
    private val variableColor = Color(0xFF9CDCFE) // 浅蓝 - 变量
    private val commandColor = Color(0xFFDCDCAA) // 黄色 - 命令

    private val keywords = setOf(
        "if", "then", "else", "elif", "fi",
        "case", "esac", "for", "while", "until", "do", "done",
        "function", "return", "exit", "break", "continue",
        "in", "select", "time", "coproc"
    )

    private val builtinCommands = setOf(
        "echo", "cd", "pwd", "ls", "cat", "grep", "sed", "awk",
        "chmod", "chown", "mkdir", "rm", "cp", "mv", "touch",
        "export", "source", "alias", "unalias", "read", "printf"
    )

    /**
     * 对 Shell 脚本进行语法高亮
     */
    fun highlight(code: String): AnnotatedString = buildAnnotatedString {
        append(code)
        
        var i = 0
        while (i < code.length) {
            when {
                // 注释
                code[i] == '#' -> {
                    val end = code.indexOf('\n', i).let { if (it == -1) code.length else it }
                    addStyle(SpanStyle(color = commentColor), i, end)
                    i = end
                }
                // 双引号字符串
                code[i] == '"' -> {
                    val start = i
                    i++
                    while (i < code.length && code[i] != '"') {
                        if (code[i] == '\\' && i + 1 < code.length) i++
                        i++
                    }
                    if (i < code.length) i++
                    addStyle(SpanStyle(color = stringColor), start, i)
                }
                // 单引号字符串
                code[i] == '\'' -> {
                    val start = i
                    i++
                    while (i < code.length && code[i] != '\'') {
                        i++
                    }
                    if (i < code.length) i++
                    addStyle(SpanStyle(color = stringColor), start, i)
                }
                // 变量 $VAR 或 ${VAR}
                code[i] == '$' -> {
                    val start = i
                    i++
                    if (i < code.length && code[i] == '{') {
                        i++
                        while (i < code.length && code[i] != '}') i++
                        if (i < code.length) i++
                    } else {
                        while (i < code.length && (code[i].isLetterOrDigit() || code[i] == '_')) {
                            i++
                        }
                    }
                    addStyle(SpanStyle(color = variableColor), start, i)
                }
                // 单词（关键字或命令）
                code[i].isLetter() || code[i] == '_' -> {
                    val start = i
                    while (i < code.length && (code[i].isLetterOrDigit() || code[i] == '_' || code[i] == '-')) {
                        i++
                    }
                    val word = code.substring(start, i)
                    when {
                        word in keywords -> addStyle(SpanStyle(color = keywordColor), start, i)
                        word in builtinCommands -> addStyle(SpanStyle(color = commandColor), start, i)
                    }
                }
                else -> i++
            }
        }
    }

    /**
     * 判断文件是否为 Shell 脚本
     */
    fun isShellScript(file: java.io.File): Boolean {
        return file.extension.equals("sh", ignoreCase = true) ||
               file.name.equals("bashrc", ignoreCase = true) ||
               file.name.equals("bash_profile", ignoreCase = true) ||
               file.name.equals("profile", ignoreCase = true)
    }
}
