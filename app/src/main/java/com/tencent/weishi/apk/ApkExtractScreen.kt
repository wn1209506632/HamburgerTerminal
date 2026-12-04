package com.tencent.weishi.apk

import android.os.Environment
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import com.tencent.weishi.R
import com.tencent.weishi.core.prefs.AppSettings
import com.tencent.weishi.file.ui.FeedbackHost
import com.tencent.weishi.file.ui.FeedbackSnackbarHost
import com.tencent.weishi.file.ui.LocalFeedback
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ApkExtractScreen(onBack: () -> Unit) {
    // B8 漏网页：这里也挂统一反馈宿主，页面内所有结果走 Snackbar，不再弹 Toast
    FeedbackHost { feedbackHost ->
        ApkExtractContent(onBack = onBack, feedbackHost = feedbackHost)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ApkExtractContent(
    onBack: () -> Unit,
    feedbackHost: com.tencent.weishi.file.ui.FeedbackHostState,
) {
    val context = LocalContext.current
    val feedback = LocalFeedback.current
    val scope = rememberCoroutineScope()
    val settings = remember(context) { AppSettings(context) }

    var allApps by remember { mutableStateOf<List<ApkAppEntry>>(emptyList()) }
    var searchQuery by remember { mutableStateOf("") }
    var menuOpen by remember { mutableStateOf(false) }

    // 三个选择都以落盘值为初值：重启 App 后菜单上的勾还停在用户上次选的那一格
    var showSystem by remember { mutableStateOf(settings.apkShowSystem) }
    var sortKey by remember { mutableStateOf(ApkSortKey.fromStored(settings.apkSortKey)) }
    var sortAscending by remember { mutableStateOf(settings.apkSortAscending) }

    // 全量（含系统应用）只扫一次，开关/排序全在内存里重算
    LaunchedEffect(Unit) {
        allApps = withContext(Dispatchers.Default) { loadApkApps(context.packageManager) }
    }

    val visibleApps = remember(allApps, searchQuery, showSystem, sortKey, sortAscending) {
        sortApkApps(
            filterApkApps(allApps, showSystem = showSystem, query = searchQuery),
            key = sortKey,
            ascending = sortAscending,
        )
    }

    Scaffold(
        snackbarHost = { FeedbackSnackbarHost(feedbackHost) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.drawer_apk_extract)) },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                    }
                },
                actions = {
                    Box {
                        IconButton(onClick = { menuOpen = true }) {
                            Icon(
                                imageVector = Icons.Default.MoreVert,
                                contentDescription = stringResource(R.string.apk_menu_more)
                            )
                        }
                        // 菜单项点完不关：这几项一般是连着调两三个，关一次烦一次
                        DropdownMenu(
                            expanded = menuOpen,
                            onDismissRequest = { menuOpen = false }
                        ) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.apk_menu_show_system)) },
                                trailingIcon = if (showSystem) checkIcon() else null,
                                onClick = {
                                    showSystem = !showSystem
                                    settings.apkShowSystem = showSystem
                                }
                            )
                            HorizontalDivider()
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.apk_menu_sort_time)) },
                                trailingIcon = if (sortKey == ApkSortKey.INSTALL_TIME) checkIcon() else null,
                                onClick = {
                                    sortKey = ApkSortKey.INSTALL_TIME
                                    settings.apkSortKey = sortKey.stored
                                }
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.apk_menu_sort_package)) },
                                trailingIcon = if (sortKey == ApkSortKey.PACKAGE_NAME) checkIcon() else null,
                                onClick = {
                                    sortKey = ApkSortKey.PACKAGE_NAME
                                    settings.apkSortKey = sortKey.stored
                                }
                            )
                            HorizontalDivider()
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.apk_menu_order_asc)) },
                                trailingIcon = if (sortAscending) checkIcon() else null,
                                onClick = {
                                    sortAscending = true
                                    settings.apkSortAscending = true
                                }
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.apk_menu_order_desc)) },
                                trailingIcon = if (!sortAscending) checkIcon() else null,
                                onClick = {
                                    sortAscending = false
                                    settings.apkSortAscending = false
                                }
                            )
                        }
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
        ) {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                placeholder = { Text(stringResource(R.string.apk_search_hint)) },
                singleLine = true,
                leadingIcon = {
                    Icon(imageVector = Icons.Default.Search, contentDescription = null)
                },
                trailingIcon = {
                    if (searchQuery.isNotEmpty()) {
                        IconButton(onClick = { searchQuery = "" }) {
                            Icon(imageVector = Icons.Default.Clear, contentDescription = null)
                        }
                    }
                }
            )
            // 计数跟过滤结果走：勾了系统应用立刻能看出总数变了，也方便和 adb 对账
            Text(
                text = stringResource(R.string.apk_count, visibleApps.size),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp)
            )
            LazyColumn(
                modifier = Modifier.fillMaxSize()
            ) {
                items(visibleApps, key = { it.packageName }) { app ->
                    val pm = context.packageManager
                    val bmp = remember(app.packageName) {
                        try {
                            pm.getApplicationIcon(app.packageName).toBitmap(48, 48).asImageBitmap()
                        } catch (_: Exception) {
                            null
                        }
                    }
                    val installDate = remember(app.firstInstallTime) {
                        formatInstallDate(app.firstInstallTime)
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (bmp != null) {
                            Image(bitmap = bmp, contentDescription = null, modifier = Modifier.size(40.dp))
                        } else {
                            Text("📦", modifier = Modifier.size(40.dp), fontSize = 28.sp)
                        }
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .padding(horizontal = 10.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(app.label, style = MaterialTheme.typography.titleSmall)
                                if (app.isSystem) {
                                    Text(
                                        text = stringResource(R.string.apk_badge_system),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.tertiary,
                                        modifier = Modifier.padding(start = 6.dp)
                                    )
                                }
                            }
                            // 安装时间 + 包名：排序对不对，肉眼扫一下就看得出来
                            Text(
                                text = stringResource(
                                    R.string.apk_item_meta,
                                    installDate.ifEmpty { stringResource(R.string.apk_install_date_unknown) },
                                    app.packageName
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        TextButton(
                            onClick = {
                                scope.launch {
                                    val path = withContext(Dispatchers.IO) {
                                        extractApkToAppDownload(context, app.sourceApk, app.label)
                                    }
                                    if (path != null) {
                                        feedback.success(context.getString(R.string.apk_saved_path, path))
                                    } else {
                                        feedback.error(context.getString(R.string.error_generic))
                                    }
                                }
                            }
                        ) {
                            Text(stringResource(R.string.apk_extract_action))
                        }
                    }
                }
            }
        }
    }
}

/** 菜单里「当前选中」的勾。四个菜单项共用一处，省得每个 onclick 里各写一遍。 */
@Composable
private fun checkIcon(): (@Composable () -> Unit) = {
    Icon(imageVector = Icons.Default.Check, contentDescription = null)
}

private fun extractApkToAppDownload(context: android.content.Context, sourceApk: String, label: String): String? {
    return try {
        val src = File(sourceApk)
        if (!src.exists() || !src.isFile) return null

        // 使用公共 Download 文件夹
        val download = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!download.exists()) download.mkdirs()

        val safe = label.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(80)
        val dst = File(download, "$safe.apk")

        FileInputStream(src).use { inp ->
            FileOutputStream(dst).use { out -> inp.copyTo(out) }
        }
        dst.absolutePath
    } catch (_: Exception) {
        null
    }
}
