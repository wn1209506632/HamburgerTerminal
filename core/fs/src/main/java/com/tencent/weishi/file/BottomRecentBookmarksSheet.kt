package com.tencent.weishi.file

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tencent.weishi.core.res.R
import com.tencent.weishi.core.prefs.AppSettings
import com.tencent.weishi.designsystem.appColors
import java.io.File

/**
 * 底栏上拉面板：**只放最近访问**。
 *
 * 书签已统一收敛到侧栏（长按拖动排序 / 右滑删除），这里不再提供书签页签，
 * 否则又会出现两套书签入口、两套交互的问题。
 */
@Composable
internal fun BottomRecentBookmarksSheetContent(
    settings: AppSettings,
    onOpenPath: (File) -> Unit,
    onDismiss: () -> Unit
) {
    val c = MaterialTheme.appColors
    val paths = settings.recentPaths()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 4.dp)
    ) {
        Text(
            text = stringResource(R.string.sheet_tab_recent),
            style = MaterialTheme.typography.titleSmall,
            color = c.textPrimary,
            modifier = Modifier.padding(start = 16.dp, top = 8.dp, bottom = 8.dp)
        )
        HorizontalDivider()
        if (paths.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = stringResource(R.string.recent_empty_title),
                    style = MaterialTheme.typography.bodyMedium,
                    color = c.textSecondary
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
            ) {
                items(paths, key = { it }) { path ->
                    val f = File(path)
                    val title = f.name.ifEmpty { path }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                if (FileLister.canOpenDir(f)) {
                                    onOpenPath(f)
                                    onDismiss()
                                }
                            }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "▣",
                            modifier = Modifier.size(36.dp),
                            style = MaterialTheme.typography.titleLarge,
                            color = c.accent
                        )
                        Column(Modifier.padding(start = 12.dp).weight(1f)) {
                            Text(
                                title,
                                style = MaterialTheme.typography.bodyLarge,
                                color = c.textPrimary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                path,
                                style = MaterialTheme.typography.bodySmall,
                                color = c.textSecondary,
                                maxLines = 2
                            )
                        }
                    }
                    HorizontalDivider(color = c.divider.copy(alpha = 0.4f))
                }
            }
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp),
            contentAlignment = Alignment.Center
        ) {
            IconButton(onClick = onDismiss) {
                Icon(
                    Icons.Default.KeyboardArrowDown,
                    contentDescription = stringResource(R.string.sheet_collapse),
                    tint = c.textSecondary
                )
            }
        }
    }
}
