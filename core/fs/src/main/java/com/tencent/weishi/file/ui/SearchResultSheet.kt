package com.tencent.weishi.file.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tencent.weishi.core.res.R
import com.tencent.weishi.designsystem.Space
import com.tencent.weishi.designsystem.TouchMin
import com.tencent.weishi.designsystem.appColors
import com.tencent.weishi.file.FileIoUtils
import com.tencent.weishi.file.search.SearchResult

/**
 * ─────────────────────────────────────────────────────────────────────────────
 * 搜索结果页（P3-B2b）—— BottomSheet 形态，对齐 MT 的「搜索结果」列表。
 *
 * 每行三样：文件名 / 完整路径 / 大小；点击回调 [onOpen]，由调用方负责
 * 「跳到所在目录并选中该文件」。
 *
 * 底栏左侧固定显示「N 个结果」，搜索中额外显示已检查项数 + 进度条，
 * 右侧按钮在搜索中是「取消」、结束后变「关闭」—— 取消必须立刻停住遍历，
 * 真正的取消由调用方打断 Flow 收集（[FileSearchEngine] 的 `ensureActive` 会响应）。
 * ─────────────────────────────────────────────────────────────────────────────
 *
 * @param rootPath 搜索起点，标题下面显示，避免用户忘了在哪儿搜的
 * @param results  已命中的结果（随搜索增量增长）
 * @param running  搜索是否仍在进行
 * @param scanned  已检查项数（进度文案用）
 * @param onOpen   点击某条结果
 * @param onCancel 搜索中按下取消
 * @param onDismiss 关闭结果页
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SearchResultSheet(
    rootPath: String,
    results: List<SearchResult>,
    running: Boolean,
    scanned: Int,
    onOpen: (SearchResult) -> Unit,
    onCancel: () -> Unit,
    onDismiss: () -> Unit
) {
    val c = MaterialTheme.appColors
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = c.surfaceContainer
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(0.86f)
                .padding(horizontal = Space.x4)
        ) {
            Text(
                text = stringResource(R.string.search_results_title),
                style = MaterialTheme.typography.titleMedium,
                color = c.textPrimary
            )
            Text(
                text = rootPath,
                style = MaterialTheme.typography.labelMedium,
                color = c.textSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = Space.x1)
            )

            if (running) {
                LinearProgressIndicator(
                    color = c.accent,
                    trackColor = c.outlineVariant,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = Space.x2)
                )
                // 进度区副行：趣味句只做第二行，进度条与已检查数才是功能信息
                Text(
                    text = stringResource(R.string.search_running_sub),
                    style = MaterialTheme.typography.labelSmall,
                    color = c.textTertiary,
                    modifier = Modifier.padding(top = Space.x1)
                )
            }

            Box(modifier = Modifier.weight(1f).fillMaxWidth().padding(top = Space.x2)) {
                if (results.isEmpty()) {
                    Column(
                        modifier = Modifier.align(Alignment.Center).padding(horizontal = Space.x4),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = stringResource(
                                if (running) R.string.search_scanning else R.string.search_empty_title
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (running) c.textTertiary else c.textSecondary
                        )
                        if (!running) {
                            Text(
                                text = stringResource(R.string.search_empty_sub),
                                style = MaterialTheme.typography.labelSmall,
                                color = c.textTertiary,
                                modifier = Modifier.padding(top = 6.dp)
                            )
                        }
                    }
                } else {
                    LazyColumn(modifier = Modifier.fillMaxSize()) {
                        items(results, key = { it.path }) { item ->
                            SearchResultRow(item = item, onClick = { onOpen(item) })
                        }
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = Space.x2),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Space.x2)
            ) {
                Text(
                    text = stringResource(R.string.search_results_count, results.size),
                    style = MaterialTheme.typography.labelMedium,
                    color = c.textSecondary
                )
                if (running) {
                    Text(
                        text = stringResource(R.string.search_scanning, scanned),
                        style = MaterialTheme.typography.labelSmall,
                        color = c.textTertiary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Box(modifier = Modifier.weight(1f))
                TextButton(
                    onClick = { if (running) onCancel() else onDismiss() }
                ) {
                    Text(
                        text = stringResource(
                            if (running) R.string.search_cancel else R.string.search_close
                        ),
                        style = MaterialTheme.typography.labelLarge,
                        color = if (running) c.warning else c.accent
                    )
                }
            }
        }
    }
}

/** 单行结果：文件名（主）+ 完整路径（次）+ 大小（尾） */
@Composable
private fun SearchResultRow(item: SearchResult, onClick: () -> Unit) {
    val c = MaterialTheme.appColors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(TouchMin)
            .clickable(onClick = onClick)
            .padding(horizontal = Space.x1, vertical = Space.x1),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.x2)
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = item.name,
                style = MaterialTheme.typography.bodyLarge,
                color = c.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = item.path,
                style = MaterialTheme.typography.labelSmall,
                color = c.textTertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Text(
            text = if (item.isDirectory) {
                stringResource(R.string.search_dir_tag)
            } else {
                FileIoUtils.formatListSize(item.sizeBytes, false)
            },
            style = MaterialTheme.typography.labelMedium,
            color = c.textSecondary
        )
    }
}
