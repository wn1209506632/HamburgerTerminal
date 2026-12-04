package com.tencent.weishi.file

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.tencent.weishi.core.common.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 日志页的动作（抽成普通函数，便于自动化探针在**没有 UI 点击**的情况下验证同一段逻辑）。
 *
 * 会话内不持任何状态：每次都重新读文件，保证「刚发生的事」一定在结果里。
 */
object LogViewerActions {

    /** 复制全部日志（新的在前）。返回复制的行数。IO 操作，调用方负责切线程。 */
    fun copyAll(context: Context): Int {
        val lines = AppLogger.fullTextNewestFirst()
        if (lines.isEmpty()) return 0
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return 0
        cm.setPrimaryClip(ClipData.newPlainText("app-log", lines.joinToString("\n")))
        return lines.size
    }

    /** 清空日志文件（会留下「已清空」标记行）。 */
    fun clear() = AppLogger.clear()

    /** 分享最近 2000 行（纯文本）。整份 2MB 直接塞 EXTRA_TEXT 会被部分接收方截断。 */
    fun share(context: Context): Boolean {
        val lines = AppLogger.fullTextNewestFirst().take(2000)
        if (lines.isEmpty()) return false
        val text = lines.joinToString("\n")
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "应用日志")
            putExtra(Intent.EXTRA_TEXT, text)
        }
        val chooser = Intent.createChooser(intent, "分享日志").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(chooser)
        return true
    }

    /** `12.3 KB` 这种人类可读大小。 */
    fun humanSize(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> String.format("%.1f MB", bytes / 1024.0 / 1024.0)
        bytes >= 1024 -> String.format("%.1f KB", bytes / 1024.0)
        else -> "$bytes B"
    }
}

/**
 * 全屏日志页（⋮ → 日志）。
 *
 * 需求来自「出问题只能靠用户复述」：正文倒序（最新在最上）、等宽字体、可滚动，
 * 顶部给文件路径 / 行数 / 大小，操作只有四个按钮：刷新、复制全部、清空、分享。
 *
 * 复制后走 Snackbar 确认「已复制 N 行」——用户需要明确知道剪贴板里现在有多少东西，
 * 否则会把上次复制的内容发过来。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppLogDialog(onDismiss: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val listState = rememberLazyListState()

    var snapshot by remember { mutableStateOf(AppLogger.Snapshot("", emptyList(), 0, 0L)) }
    var loading by remember { mutableStateOf(true) }
    var reloadKey by remember { mutableIntStateOf(0) }

    LaunchedEffect(reloadKey) {
        loading = true
        snapshot = withContext(Dispatchers.IO) { AppLogger.snapshot() }
        loading = false
        if (snapshot.lines.isNotEmpty()) listState.scrollToItem(0)
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            snackbarHost = { SnackbarHost(snackbar) },
            topBar = {
                // 不用 TopAppBar：5 个操作按钮会把标题槽挤成一条竖线（实测「日志」被折成两行）。
                // 这里自己排两行：第一行标题 + 关闭，第二行操作按钮。
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                        .statusBarsPadding()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(onClick = onDismiss) { Text("关闭") }
                        Text(
                            text = "日志",
                            style = MaterialTheme.typography.titleMedium,
                            modifier = Modifier.padding(start = 8.dp)
                        )
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(onClick = { reloadKey++ }) { Text("刷新") }
                        TextButton(onClick = {
                            scope.launch {
                                val n = withContext(Dispatchers.IO) { LogViewerActions.copyAll(context) }
                                snackbar.showSnackbar(if (n > 0) "已复制 $n 行" else "暂无日志可复制")
                            }
                        }) { Text("复制全部") }
                        TextButton(onClick = {
                            scope.launch {
                                withContext(Dispatchers.IO) { LogViewerActions.clear() }
                                reloadKey++
                                snackbar.showSnackbar("已清空")
                            }
                        }) { Text("清空") }
                        TextButton(onClick = {
                            scope.launch {
                                val ok = runCatching { LogViewerActions.share(context) }.getOrDefault(false)
                                if (!ok) snackbar.showSnackbar("暂无日志可分享")
                            }
                        }) { Text("分享") }
                    }
                }
            }
        ) { padding ->
            Column(
                modifier = Modifier
                    .padding(padding)
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.surface)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    // 文件路径单行省略：用户要能一眼确认「日志到底存在哪」
                    Text(
                        text = snapshot.filePath.ifBlank { "（日志目录不可用）" },
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "共 ${snapshot.totalLines} 行 · ${LogViewerActions.humanSize(snapshot.totalBytes)}" +
                                if (snapshot.lines.size < snapshot.totalLines) {
                                    "（显示最近 ${snapshot.lines.size} 行）"
                                } else "",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            text = if (loading) "读取中…" else "最新在上",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
                HorizontalDivider()
                LazyColumn(state = listState, modifier = Modifier.fillMaxSize()) {
                    items(snapshot.lines) { line ->
                        Text(
                            text = line,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 15.sp,
                            softWrap = true,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 1.dp)
                        )
                    }
                }
            }
        }
    }
}
