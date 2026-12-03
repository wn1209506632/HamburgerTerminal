package com.tencent.weishi.file

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tencent.weishi.core.res.R
import com.tencent.weishi.core.prefs.AppSettings
import com.tencent.weishi.core.root.RootShell
import com.tencent.weishi.designsystem.appColors
import java.io.File

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun MtDialogs(
    vm: DualPaneViewModel,
    settings: AppSettings,
    context: Context,
    dialogPickCreate: Int?,
    setPick: (Int?) -> Unit,
    dialogCreateName: Pair<Int, CreateKind>?,
    setCreate: (Pair<Int, CreateKind>?) -> Unit,
    dialogRename: File?,
    setRename: (File?) -> Unit,
    dialogProps: File?,
    setProps: (File?) -> Unit,
    dialogSort: Boolean,
    setSort: (Boolean) -> Unit,
    dialogBookmarks: Boolean,
    setBookmarks: (Boolean) -> Unit,
    dialogSettings: Boolean,
    setSettings: (Boolean) -> Unit,
    dialogEditPath: Boolean,
    setEditPath: (Boolean) -> Unit,
    pendingDelete: List<File>? = null,
    setPendingDelete: (List<File>?) -> Unit = {},
    onConfirmDelete: (List<File>) -> Unit = {},
    pendingMove: List<File>? = null,
    setPendingMove: (List<File>?) -> Unit = {},
    onConfirmMove: (List<File>) -> Unit = {},
    refresh: () -> Unit,
    propsRefreshTick: Int = 0,
    onDarkThemeChange: (Boolean) -> Unit
) {
    // P2-b：组件不再接「是否深色」，取色统一走语义令牌；开关状态读设置本身
    val c = MaterialTheme.appColors
    val accentCol = c.accent

    dialogPickCreate?.let { pane ->
        AlertDialog(
            onDismissRequest = { setPick(null) },
            title = { Text(stringResource(R.string.dialog_new_title)) },
            text = {
                Column {
                    TextButton(onClick = {
                        setPick(null)
                        setCreate(pane to CreateKind.FOLDER)
                    }) { Text(stringResource(R.string.new_folder)) }
                    TextButton(onClick = {
                        setPick(null)
                        setCreate(pane to CreateKind.FILE)
                    }) { Text(stringResource(R.string.new_file)) }
                }
            },
            confirmButton = {
                TextButton(onClick = { setPick(null) }) { Text(stringResource(R.string.cancel)) }
            }
        )
    }

    // ── 删除确认 ──
    // 铁律：主行必须是硬件信息（删几个、删哪些），玩笑只能待在副行。
    pendingDelete?.let { files ->
        AlertDialog(
            onDismissRequest = { setPendingDelete(null) },
            title = { Text(stringResource(R.string.confirm_delete_title, files.size)) },
            text = {
                Column {
                    files.take(5).forEach { f ->
                        Text(
                            text = f.name.ifBlank { f.absolutePath },
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (files.size > 5) {
                        Text("…", style = MaterialTheme.typography.bodySmall, color = c.textSecondary)
                    }
                    Text(
                        text = stringResource(R.string.confirm_delete_sub),
                        style = MaterialTheme.typography.labelSmall,
                        color = c.textSecondary,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
            },
            confirmButton = {
                Button(onClick = { onConfirmDelete(files) }) { Text(stringResource(R.string.ok)) }
            },
            dismissButton = {
                TextButton(onClick = { setPendingDelete(null) }) { Text(stringResource(R.string.cancel)) }
            }
        )
    }

    // ── 移动确认：移动会删源文件，同样先讲清楚再动手 ──
    pendingMove?.let { files ->
        AlertDialog(
            onDismissRequest = { setPendingMove(null) },
            title = { Text(stringResource(R.string.confirm_move_title, files.size)) },
            text = {
                Column {
                    files.take(5).forEach { f ->
                        Text(
                            text = f.name.ifBlank { f.absolutePath },
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (files.size > 5) {
                        Text("…", style = MaterialTheme.typography.bodySmall, color = c.textSecondary)
                    }
                    Text(
                        text = stringResource(R.string.confirm_move_sub),
                        style = MaterialTheme.typography.labelSmall,
                        color = c.textSecondary,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
            },
            confirmButton = {
                Button(onClick = { onConfirmMove(files) }) { Text(stringResource(R.string.ok)) }
            },
            dismissButton = {
                TextButton(onClick = { setPendingMove(null) }) { Text(stringResource(R.string.cancel)) }
            }
        )
    }

    dialogCreateName?.let { (pane, kind) ->
        var name by remember(pane, kind) {
            mutableStateOf(if (kind == CreateKind.FOLDER) nameSuggest(vm.currentDir(pane)) else "新建.txt")
        }
        AlertDialog(
            onDismissRequest = { setCreate(null) },
            title = {
                Text(if (kind == CreateKind.FOLDER) stringResource(R.string.dialog_new_folder) else stringResource(R.string.new_file))
            },
            text = {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = {
                        Text(if (kind == CreateKind.FOLDER) stringResource(R.string.folder_name) else stringResource(R.string.file_name))
                    },
                    singleLine = true
                )
            },
            confirmButton = {
                Button(onClick = {
                    val parent = vm.currentDir(pane)
                    when (kind) {
                        CreateKind.FOLDER -> createFolder(context, parent, name.trim()) { refresh() }
                        CreateKind.FILE -> createEmptyFile(context, parent, name.trim()) { refresh() }
                    }
                    setCreate(null)
                }) { Text(stringResource(R.string.ok)) }
            },
            dismissButton = {
                TextButton(onClick = { setCreate(null) }) { Text(stringResource(R.string.cancel)) }
            }
        )
    }

    if (dialogSort) {
        AlertDialog(
            onDismissRequest = { setSort(false) },
            title = { Text(stringResource(R.string.menu_sort)) },
            text = {
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = settings.sortMode == 0, onClick = { settings.sortMode = 0 })
                        Text(stringResource(R.string.sort_by_name))
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = settings.sortMode == 1, onClick = { settings.sortMode = 1 })
                        Text(stringResource(R.string.sort_by_size))
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = settings.sortMode == 2, onClick = { settings.sortMode = 2 })
                        Text(stringResource(R.string.sort_by_time))
                    }
                    HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = settings.sortAscending, onClick = { settings.sortAscending = true })
                        Text(stringResource(R.string.sort_asc))
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected = !settings.sortAscending, onClick = { settings.sortAscending = false })
                        Text(stringResource(R.string.sort_desc))
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { setSort(false); refresh() }) { Text(stringResource(R.string.ok)) }
            }
        )
    }

    if (dialogBookmarks) {
        val marks = settings.bookmarks()
        AlertDialog(
            onDismissRequest = { setBookmarks(false) },
            title = { Text(stringResource(R.string.menu_bookmarks)) },
            text = {
                Column(modifier = Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                    marks.forEach { path ->
                        TextButton(onClick = {
                            val f = File(path)
                            if (FileLister.canOpenDir(f)) {
                                vm.jumpTo(vm.activePane, f)
                                refresh()
                            }
                            setBookmarks(false)
                        }) {
                            Text(path, color = accentCol, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    if (marks.isEmpty()) {
                        Column {
                            Text(
                                text = stringResource(R.string.bookmarks_empty_title),
                                style = MaterialTheme.typography.bodyMedium,
                                color = c.textSecondary
                            )
                            Text(
                                text = stringResource(R.string.bookmarks_empty_sub),
                                style = MaterialTheme.typography.labelSmall,
                                color = c.textTertiary,
                                modifier = Modifier.padding(top = 6.dp)
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { setBookmarks(false) }) { Text(stringResource(R.string.ok)) }
            }
        )
    }

    if (dialogSettings) {
        var localUseDualPane by remember { mutableStateOf(settings.useDualPane) }
        var rootProbeKey by remember { mutableIntStateOf(0) }
        var rootAvailable by remember { mutableStateOf(false) }
        val versionName = remember(context) {
            runCatching {
                context.packageManager.getPackageInfo(context.packageName, 0).versionName
            }.getOrNull() ?: "—"
        }

        AlertDialog(
            onDismissRequest = { setSettings(false) },
            title = { 
                Text(
                    stringResource(R.string.menu_settings),
                    style = MaterialTheme.typography.headlineSmall
                ) 
            },
            text = {
                Column(
                    modifier = Modifier
                        .verticalScroll(rememberScrollState())
                        .padding(vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    // Root 状态卡片
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp)
                    ) {
                        SettingsGroupHeader(R.string.settings_group_general_title, R.string.settings_group_general)
                        LaunchedEffect(rootProbeKey) {
                            com.tencent.weishi.core.root.SuResolver.ensureInitialized()
                            com.tencent.weishi.core.root.RootShell.invalidateCache()
                            rootAvailable = com.tencent.weishi.core.root.RootShell.isAvailable()
                        }
                        Text(
                            stringResource(
                                R.string.settings_root_status,
                                if (rootAvailable) stringResource(R.string.root_available) else stringResource(R.string.root_unavailable)
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    }
                    
                    HorizontalDivider()
                    
                    // 主题切换
                    Column(modifier = Modifier.fillMaxWidth()) {
                        SettingsGroupHeader(R.string.settings_group_appearance_title, R.string.settings_group_appearance)
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 8.dp)
                        ) {
                            Text(
                                stringResource(R.string.theme_dark_label),
                                style = MaterialTheme.typography.bodyLarge
                            )
                            Switch(
                                checked = settings.useDarkTheme,
                                onCheckedChange = {
                                    onDarkThemeChange(it)
                                    settings.useDarkTheme = it
                                }
                            )
                        }
                    }
                    
                    HorizontalDivider()
                    
                    // 布局模式
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Text(
                            "布局模式",
                            style = MaterialTheme.typography.labelLarge,
                            color = accentCol,
                            modifier = Modifier.padding(bottom = 8.dp)
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp)
                        ) {
                            RadioButton(
                                selected = localUseDualPane,
                                onClick = { 
                                    localUseDualPane = true
                                    settings.useDualPane = true
                                    refresh()
                                }
                            )
                            Column(modifier = Modifier.padding(start = 12.dp)) {
                                Text(
                                    stringResource(R.string.settings_dual_pane),
                                    style = MaterialTheme.typography.bodyLarge
                                )
                                Text(
                                    "左右双栏显示，方便文件对比和传输",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = c.textSecondary
                                )
                            }
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp)
                        ) {
                            RadioButton(
                                selected = !localUseDualPane,
                                onClick = { 
                                    localUseDualPane = false
                                    settings.useDualPane = false
                                    refresh()
                                }
                            )
                            Column(modifier = Modifier.padding(start = 12.dp)) {
                                Text(
                                    stringResource(R.string.settings_single_pane),
                                    style = MaterialTheme.typography.bodyLarge
                                )
                                Text(
                                    "单栏全屏显示，更大的浏览空间",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = c.textSecondary
                                )
                            }
                        }
                    }
                    
                    HorizontalDivider()
                    
                    // ROOT 管理器设置
                    Column(modifier = Modifier.fillMaxWidth()) {
                        SettingsGroupHeader(R.string.settings_group_terminal_title, R.string.settings_group_terminal)
                        
                        var currentSuPath by remember { mutableStateOf("…") }
                        var suAvailable by remember { mutableStateOf(false) }
                        LaunchedEffect(rootProbeKey) {
                            com.tencent.weishi.core.root.SuResolver.ensureInitialized()
                            com.tencent.weishi.core.root.RootShell.invalidateCache()
                            currentSuPath = com.tencent.weishi.core.root.SuResolver.displaySuPath()
                            suAvailable = com.tencent.weishi.core.root.RootShell.isAvailable()
                        }

                        Text(
                            "当前 su 路径: $currentSuPath（执行: ${com.tencent.weishi.core.root.SuResolver.execSuBinary()}）",
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(vertical = 4.dp)
                        )
                        if (settings.useCustomSuPath) {
                            Text(
                                "已保存为默认: ${settings.customSuPath}",
                                style = MaterialTheme.typography.bodySmall,
                                color = accentCol,
                                modifier = Modifier.padding(bottom = 4.dp)
                            )
                        }
                        Text(
                            "状态: ${if (suAvailable) "✓ 可用" else "✗ 不可用"}",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (suAvailable) Color(0xFF4CAF50) else Color(0xFFF44336),
                            modifier = Modifier.padding(bottom = 8.dp)
                        )
                        
                        var showSuPathDialog by remember { mutableStateOf(false) }
                        
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            TextButton(
                                onClick = { showSuPathDialog = true },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("设置 su 路径")
                            }
                            
                            TextButton(
                                onClick = {
                                    com.tencent.weishi.core.root.SuResolver.reset {
                                        rootProbeKey++
                                        refresh()
                                    }
                                },
                                modifier = Modifier.weight(1f)
                            ) {
                                Text("重置为自动")
                            }
                        }
                        
                        if (showSuPathDialog) {
                            val initialSu = settings.customSuPath
                                ?: com.tencent.weishi.core.root.SuResolver.displaySuPath()
                                    .takeIf { it != "自动探测" }
                                .orEmpty()
                            var suPathInput by remember(showSuPathDialog) { mutableStateOf(initialSu) }

                            AlertDialog(
                                onDismissRequest = { showSuPathDialog = false },
                                title = { Text("自定义 su 路径") },
                                text = {
                                    Column {
                                        Text(
                                            "常见路径：",
                                            style = MaterialTheme.typography.bodySmall,
                                            modifier = Modifier.padding(bottom = 8.dp)
                                        )
                                        Text(
                                            "• KernelSU: /data/adb/ksu/bin/su\n" +
                                            "• Magisk: /data/adb/magisk/magisk\n" +
                                            "• APatch: /data/adb/ap/bin/su",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = c.textSecondary,
                                            modifier = Modifier.padding(bottom = 12.dp)
                                        )
                                        OutlinedTextField(
                                            value = suPathInput,
                                            onValueChange = { suPathInput = it },
                                            label = { Text("su 完整路径") },
                                            placeholder = { Text("/data/adb/ksu/bin/su") },
                                            modifier = Modifier.fillMaxWidth()
                                        )
                                    }
                                },
                                confirmButton = {
                                    TextButton(
                                        onClick = {
                                            if (suPathInput.isNotBlank()) {
                                                settings.customSuPath = suPathInput.trim()
                                                com.tencent.weishi.core.root.SuResolver.applyCustomSuPath(suPathInput) {
                                                    Toast.makeText(
                                                        context,
                                                        "已保存为默认 su 路径",
                                                        Toast.LENGTH_SHORT
                                                    ).show()
                                                    rootProbeKey++
                                                    refresh()
                                                }
                                            }
                                            showSuPathDialog = false
                                        }
                                    ) {
                                        Text("确定")
                                    }
                                },
                                dismissButton = {
                                    TextButton(onClick = { showSuPathDialog = false }) {
                                        Text("取消")
                                    }
                                }
                            )
                        }
                    }
                    
                    HorizontalDivider()
                    
                    // 刷新按钮
                    TextButton(
                        onClick = {
                            com.tencent.weishi.core.root.RootShell.invalidateCache()
                            rootProbeKey++
                            refresh()
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            stringResource(R.string.menu_refresh),
                            style = MaterialTheme.typography.bodyLarge
                        )
                    }

                    HorizontalDivider()

                    // 关于：配料表（版本信息是功能信息，放主行）
                    Column(modifier = Modifier.fillMaxWidth()) {
                        SettingsGroupHeader(R.string.settings_group_about_title, R.string.settings_group_about)
                        Text(
                            text = stringResource(R.string.settings_version_line, versionName),
                            style = MaterialTheme.typography.bodyMedium,
                            color = c.textSecondary,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { setSettings(false) }) { 
                    Text(stringResource(R.string.ok)) 
                }
            }
        )
    }

    dialogRename?.let { target ->
        var nameValue by remember(target) { 
            mutableStateOf(
                TextFieldValue(
                    text = target.name,
                    selection = TextRange(target.name.length)
                )
            )
        }
        
        AlertDialog(
            onDismissRequest = { setRename(null) },
            title = { Text(stringResource(R.string.rename)) },
            text = {
                OutlinedTextField(
                    value = nameValue,
                    onValueChange = { nameValue = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(onClick = {
                    if (RootAwareFileOps.rename(target, nameValue.text.trim())) {
                        Toast.makeText(context, R.string.done, Toast.LENGTH_SHORT).show()
                        refresh()
                    } else {
                        Toast.makeText(context, R.string.error_generic, Toast.LENGTH_SHORT).show()
                    }
                    setRename(null)
                }) { Text(stringResource(R.string.ok)) }
            },
            dismissButton = {
                TextButton(onClick = { setRename(null) }) { Text(stringResource(R.string.cancel)) }
            }
        )
    }

    dialogProps?.let { file ->
        var chmodTxt by remember(file) { mutableStateOf("755") }
        var chownTxt by remember(file) { mutableStateOf("") }
        var statLine by remember(file) { mutableStateOf<String?>(null) }
        LaunchedEffect(file, propsRefreshTick) {
            statLine = RootShell.statPermissions(file.absolutePath)
                ?: "${if (file.canRead()) "r" else "-"}${if (file.canWrite()) "w" else "-"} (app)"
        }
        AlertDialog(
            onDismissRequest = { setProps(null) },
            title = { Text(stringResource(R.string.properties)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    // 路径 - 长按复制
                    Text(
                        text = stringResource(R.string.prop_path, file.absolutePath),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.combinedClickable(
                            onClick = { /* 单击无操作 */ },
                            onLongClick = {
                                // 复制路径到剪贴板
                                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                val clip = ClipData.newPlainText("文件路径", file.absolutePath)
                                clipboard.setPrimaryClip(clip)
                                Toast.makeText(context, R.string.toast_path_copied, Toast.LENGTH_SHORT).show()
                            }
                        )
                    )
                    Text(
                        stringResource(
                            R.string.prop_type,
                            if (file.isDirectory) stringResource(R.string.type_folder) else stringResource(R.string.type_file)
                        )
                    )
                    if (file.isFile && file.exists()) {
                        Text(
                            stringResource(
                                R.string.prop_size,
                                FileIoUtils.formatSize(file.length())
                            )
                        )
                    }
                    Text(
                        stringResource(
                            R.string.prop_time,
                            FileIoUtils.formatDisplayTime(file.lastModified())
                        )
                    )
                    statLine?.let { Text(it, color = c.textSecondary, style = MaterialTheme.typography.bodySmall) }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = chmodTxt,
                            onValueChange = { chmodTxt = it },
                            label = { Text(stringResource(R.string.permission_chmod)) },
                            singleLine = true,
                            modifier = Modifier.weight(1f)
                        )
                        Button(
                            onClick = { chmodTxt = "777" },
                            modifier = Modifier.padding(top = 8.dp)
                        ) {
                            Text("777")
                        }
                    }
                    OutlinedTextField(
                        value = chownTxt,
                        onValueChange = { chownTxt = it },
                        label = { Text(stringResource(R.string.permission_chown)) },
                        singleLine = true
                    )
                    TextButton(onClick = {
                        val ok = RootShell.chmod(file.absolutePath, chmodTxt.trim())
                        if (chownTxt.isNotBlank()) {
                            RootShell.chown(file.absolutePath, chownTxt.trim())
                        }
                        Toast.makeText(context, if (ok) R.string.done else R.string.error_generic, Toast.LENGTH_SHORT).show()
                        refresh()
                    }) { Text(stringResource(R.string.apply_perm)) }
                }
            },
            confirmButton = {
                TextButton(onClick = { setProps(null) }) { Text(stringResource(R.string.ok)) }
            }
        )
    }
    
    // 路径编辑对话框
    if (dialogEditPath) {
        var pathText by remember { mutableStateOf(vm.currentDir(vm.activePane).absolutePath) }
        AlertDialog(
            onDismissRequest = { setEditPath(false) },
            title = { Text("编辑路径") },
            text = {
                OutlinedTextField(
                    value = pathText,
                    onValueChange = { pathText = it },
                    label = { Text("输入路径") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                Button(onClick = {
                    val targetPath = pathText.trim()
                    val targetFile = File(targetPath)
                    
                    // FileLister.canOpenDir 内部会自动尝试 ROOT，不需要额外判断
                    if (FileLister.canOpenDir(targetFile)) {
                        vm.jumpTo(vm.activePane, targetFile)
                        refresh()
                        setEditPath(false)
                    } else {
                        Toast.makeText(context, "路径无效或无法访问", Toast.LENGTH_SHORT).show()
                    }
                }) { Text(stringResource(R.string.ok)) }
            },
            dismissButton = {
                TextButton(onClick = { setEditPath(false) }) { Text(stringResource(R.string.cancel)) }
            }
        )
    }
}

internal enum class CreateKind { FOLDER, FILE }

/**
 * 设置分组标题：「常规 / 厨房规矩」这种两行。
 * 主标题保留原词（功能导航），副标题才是趣味句：小一号、次要色，绝不顶掉主标题。
 */
@Composable
private fun SettingsGroupHeader(titleRes: Int, subRes: Int) {
    val c = MaterialTheme.appColors
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
        verticalAlignment = Alignment.Bottom
    ) {
        Text(
            text = stringResource(titleRes),
            style = MaterialTheme.typography.labelLarge,
            color = c.accent
        )
        Text(
            text = stringResource(subRes),
            style = MaterialTheme.typography.labelSmall,
            color = c.textTertiary,
            modifier = Modifier.padding(start = 8.dp, bottom = 1.dp)
        )
    }
}

internal fun nameSuggest(dir: File): String {
    var i = 1
    while (true) {
        val name = "新建文件夹($i)"
        if (!File(dir, name).exists()) return name
        i++
    }
}

internal fun createFolder(context: Context, parent: File, name: String, onDone: () -> Unit = {}) {
    if (name.isBlank()) return
    if (RootAwareFileOps.mkdir(parent, name)) {
        Toast.makeText(context, R.string.done, Toast.LENGTH_SHORT).show()
        onDone()
    } else {
        Toast.makeText(context, R.string.error_generic, Toast.LENGTH_SHORT).show()
    }
}

internal fun createEmptyFile(context: Context, parent: File, name: String, onDone: () -> Unit = {}) {
    if (name.isBlank()) return
    val f = File(parent, name)
    if (f.exists()) {
        Toast.makeText(context, R.string.exists, Toast.LENGTH_SHORT).show()
        return
    }
    val ok = try {
        if (f.createNewFile()) true else RootShell.execSu("touch ${RootShell.shellSingleQuote(f.absolutePath)}").exitCode == 0
    } catch (_: Exception) {
        RootShell.execSu("touch ${RootShell.shellSingleQuote(f.absolutePath)}").exitCode == 0
    }
    if (ok) {
        Toast.makeText(context, R.string.done, Toast.LENGTH_SHORT).show()
        onDone()
    } else {
        Toast.makeText(context, R.string.error_generic, Toast.LENGTH_SHORT).show()
    }
}
