package com.tencent.weishi.file

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tencent.weishi.core.res.R
import com.tencent.weishi.core.prefs.AppSettings
import com.tencent.weishi.designsystem.MtFolderAccent
import com.tencent.weishi.designsystem.MtLightSecondary
import java.io.File

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun BottomRecentBookmarksSheetContent(
    settings: AppSettings,
    onOpenPath: (File) -> Unit,
    onDismiss: () -> Unit
) {
    var tab by remember { mutableIntStateOf(0) }
    val paths = if (tab == 0) settings.recentPaths() else settings.bookmarks()
    
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 4.dp)
    ) {
        TabRow(selectedTabIndex = tab) {
            Tab(
                selected = tab == 0,
                onClick = { tab = 0 },
                text = { Text(stringResource(R.string.sheet_tab_recent)) }
            )
            Tab(
                selected = tab == 1,
                onClick = { tab = 1 },
                text = { Text(stringResource(R.string.sheet_tab_bookmarks)) }
            )
        }
        HorizontalDivider()
        // 书签分组副标题：主标题还是「书签」页签，这里只补一句
        if (tab == 1) {
            Text(
                text = stringResource(R.string.drawer_bookmarks_group),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 16.dp, top = 6.dp)
            )
        }
        if (paths.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    text = stringResource(
                        if (tab == 1) R.string.bookmarks_empty_title else R.string.recent_empty_title
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (tab == 1) {
                    Text(
                        text = stringResource(R.string.bookmarks_empty_sub),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 6.dp)
                    )
                }
            }
        } else {
        LazyColumn(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 420.dp)
        ) {
            items(paths, key = { it }) { path ->
                var menuOpen by remember { mutableStateOf(false) }
                val f = File(path)
                val title = f.name.ifEmpty { path }
                val isBookmarkTab = tab == 1
                
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .combinedClickable(
                            onClick = {
                                if (FileLister.canOpenDir(f)) {
                                    onOpenPath(f)
                                    onDismiss()
                                }
                            },
                            onLongClick = {
                                if (isBookmarkTab) {
                                    menuOpen = true
                                }
                            }
                        )
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "▣",
                        modifier = Modifier.size(36.dp),
                        fontSize = 22.sp,
                        color = MtFolderAccent
                    )
                    Column(Modifier.padding(start = 12.dp).weight(1f)) {
                        Text(
                            title,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Medium,
                            color = Color(0xFF1A1A1A)
                        )
                        Text(
                            path,
                            fontSize = 12.sp,
                            color = MtLightSecondary,
                            maxLines = 2
                        )
                    }
                    
                    // 书签长按菜单
                    if (isBookmarkTab) {
                        DropdownMenu(
                            expanded = menuOpen,
                            onDismissRequest = { menuOpen = false }
                        ) {
                            DropdownMenuItem(
                                text = { Text("删除书签") },
                                onClick = {
                                    menuOpen = false
                                    settings.removeBookmark(path)
                                }
                            )
                            val currentIndex = paths.indexOf(path)
                            if (currentIndex > 0) {
                                DropdownMenuItem(
                                    text = { Text("上移") },
                                    onClick = {
                                        menuOpen = false
                                        settings.moveBookmarkUp(path)
                                    }
                                )
                            }
                            if (currentIndex < paths.size - 1) {
                                DropdownMenuItem(
                                    text = { Text("下移") },
                                    onClick = {
                                        menuOpen = false
                                        settings.moveBookmarkDown(path)
                                    }
                                )
                            }
                        }
                    }
                }
                HorizontalDivider(color = Color(0x11000000))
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
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}