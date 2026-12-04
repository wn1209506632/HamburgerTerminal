package com.tencent.weishi.apk

import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import androidx.compose.foundation.Image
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
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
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
import com.tencent.weishi.file.ui.FeedbackHost
import com.tencent.weishi.file.ui.FeedbackSnackbarHost
import com.tencent.weishi.file.ui.LocalFeedback
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private data class LaunchableApp(
    val label: String,
    val packageName: String,
    val sourceApk: String
)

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
    var apps by remember { mutableStateOf<List<LaunchableApp>>(emptyList()) }
    var searchQuery by remember { mutableStateOf("") }
    
    LaunchedEffect(Unit) {
        apps = withContext(Dispatchers.Default) { loadLaunchableApps(context.packageManager) }
    }
    
    val filteredApps = remember(apps, searchQuery) {
        if (searchQuery.isBlank()) {
            apps
        } else {
            val query = searchQuery.lowercase()
            apps.filter { 
                it.label.lowercase().contains(query) || 
                it.packageName.lowercase().contains(query)
            }
        }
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
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .padding(padding)
                .fillMaxSize()
        ) {
            androidx.compose.material3.OutlinedTextField(
                value = searchQuery,
                onValueChange = { searchQuery = it },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                placeholder = { Text(stringResource(R.string.apk_search_hint)) },
                singleLine = true,
                leadingIcon = {
                    Icon(
                        imageVector = androidx.compose.material.icons.Icons.Default.Search,
                        contentDescription = null
                    )
                },
                trailingIcon = {
                    if (searchQuery.isNotEmpty()) {
                        IconButton(onClick = { searchQuery = "" }) {
                            Icon(
                                imageVector = androidx.compose.material.icons.Icons.Default.Clear,
                                contentDescription = null
                            )
                        }
                    }
                }
            )
            LazyColumn(
                modifier = Modifier.fillMaxSize()
            ) {
                items(filteredApps, key = { it.packageName }) { app ->
                val pm = context.packageManager
                val bmp = remember(app.packageName) {
                    try {
                        pm.getApplicationIcon(app.packageName).toBitmap(48, 48).asImageBitmap()
                    } catch (_: Exception) {
                        null
                    }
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
                        Text(app.label, style = MaterialTheme.typography.titleSmall)
                        Text(
                            app.packageName,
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

private fun loadLaunchableApps(pm: PackageManager): List<LaunchableApp> {
    val packages = try {
        @Suppress("DEPRECATION")
        if (Build.VERSION.SDK_INT >= 33) {
            pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(PackageManager.GET_META_DATA.toLong()))
        } else {
            pm.getInstalledPackages(PackageManager.GET_META_DATA)
        }
    } catch (_: Exception) {
        emptyList()
    }
    
    val out = ArrayList<LaunchableApp>(packages.size)
    for (pkg in packages) {
        val ai = pkg.applicationInfo ?: continue
        // 尝试获取所有可能的APK路径
        val sourceDir = ai.sourceDir
        if (sourceDir.isNullOrEmpty()) continue
        
        // 验证文件是否可读
        val srcFile = java.io.File(sourceDir)
        if (!srcFile.exists() || !srcFile.canRead()) continue
        
        val label = try {
            pm.getApplicationLabel(ai).toString()
        } catch (_: Exception) {
            ai.packageName
        }
        out.add(LaunchableApp(label, ai.packageName, sourceDir))
    }
    return out.sortedBy { it.label.lowercase() }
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
