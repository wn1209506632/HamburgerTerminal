package com.tencent.weishi.file

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.History
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tencent.weishi.core.res.R
import com.tencent.weishi.core.prefs.AppSettings
import com.tencent.weishi.core.root.RootShell
import com.tencent.weishi.designsystem.appColors
import com.tencent.weishi.file.ui.FeedbackBus
import com.tencent.weishi.file.ui.FeedbackKind
import com.tencent.weishi.file.ui.LocalFeedback
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
    dialogSettings: Boolean,
    setSettings: (Boolean) -> Unit,
    dialogPathJump: Boolean,
    setPathJump: (Boolean) -> Unit,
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
    val feedback = LocalFeedback.current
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
            mutableStateOf(if (kind == CreateKind.FOLDER) nameSuggest(vm.dirOf(pane)) else "新建.txt")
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
                    val parent = vm.dirOf(pane)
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

    if (dialogSettings) {
        var localUseDualPane by remember { mutableStateOf(settings.useDualPane) }
        var rootProbeKey by remember { mutableIntStateOf(0) }
        var rootAvailable by remember { mutableStateOf(false) }
        /** 「重新检测 ROOT」的最近一次回显；null = 还没点过。 */
        var rootRecheckMsg by remember { mutableStateOf<String?>(null) }
        var rootRechecking by remember { mutableStateOf(false) }
        val rootScope = rememberCoroutineScope()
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
                            // 探测最长 2s（主线程调用会卡 UI），一律丢到 IO 线程。
                            rootAvailable = withContext(Dispatchers.IO) {
                                com.tencent.weishi.core.root.SuResolver.ensureInitialized()
                                com.tencent.weishi.core.root.RootShell.invalidateCache()
                                com.tencent.weishi.core.root.RootShell.isAvailable()
                            }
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
                            val (path, avail) = withContext(Dispatchers.IO) {
                                com.tencent.weishi.core.root.SuResolver.ensureInitialized()
                                com.tencent.weishi.core.root.RootShell.invalidateCache()
                                com.tencent.weishi.core.root.SuResolver.displaySuPath() to
                                    com.tencent.weishi.core.root.RootShell.isAvailable()
                            }
                            currentSuPath = path
                            suAvailable = avail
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
                            color = if (suAvailable) c.success else c.error,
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

                        // 「重新检测 ROOT」：清内存缓存 + 清 SP + 立即实探，并回显结果。
                        // 授权后 App 仍认为没 root 时，这是用户唯一能自救的一步（不必杀进程/重装）。
                        TextButton(
                            onClick = {
                                if (!rootRechecking) {
                                    rootRechecking = true
                                    rootRecheckMsg = "检测中…"
                                    rootScope.launch {
                                        val r = withContext(Dispatchers.IO) {
                                            runCatching {
                                                com.tencent.weishi.core.root.RootShell.recheckRootNow()
                                            }.getOrNull()
                                        }
                                        rootRechecking = false
                                        if (r == null) {
                                            rootRecheckMsg = "✗ 检测失败（内部错误），请稍后重试"
                                        } else {
                                            rootAvailable = r.available
                                            suAvailable = r.available
                                            rootRecheckMsg = if (r.available) {
                                                val type = r.rootType?.let { " / $it" } ?: ""
                                                "✓ 已获取：${r.suPath}$type"
                                            } else {
                                                "✗ 未获取"
                                            }
                                            // 状态行/路径行跟着刷新（SP 刚被清掉，重新读一遍）
                                            rootProbeKey++
                                            refresh()
                                        }
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(if (rootRechecking) "正在检测 ROOT…" else "重新检测 ROOT")
                        }
                        rootRecheckMsg?.let { msg ->
                            Text(
                                msg,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (msg.startsWith("✓")) c.success else c.error,
                                modifier = Modifier.padding(bottom = 8.dp)
                            )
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
                                                    feedback.success("已保存为默认 su 路径")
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
                    val newName = nameValue.text.trim()
                    if (RootAwareFileOps.rename(target, newName)) {
                        feedback.success(R.string.done)
                        refresh()
                    } else {
                        // 重命名也是写入：目标落在 erofs 上时要说「只读」，不能只回「操作失败」
                        val dest = File(target.parentFile, newName).absolutePath
                        feedback.error(
                            readOnlyWriteMessage(context, dest, null)
                                ?: context.getString(R.string.error_generic)
                        )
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
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    // 名称 / 路径：长按任意一行都复制完整路径（路径 + 名称，MT §6）
                    CopyablePropLine(
                        label = stringResource(R.string.prop_name, file.name.ifBlank { file.absolutePath }),
                        copyValue = file.absolutePath,
                        context = context
                    )
                    CopyablePropLine(
                        label = stringResource(R.string.prop_path, file.absolutePath),
                        copyValue = file.absolutePath,
                        context = context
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
                        if (ok) feedback.success(R.string.done) else feedback.error(R.string.error_generic)
                        refresh()
                    }) { Text(stringResource(R.string.apply_perm)) }
                    Text(
                        text = stringResource(R.string.prop_copy_hint),
                        style = MaterialTheme.typography.labelSmall,
                        color = c.textTertiary
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { setProps(null) }) { Text(stringResource(R.string.ok)) }
            }
        )
    }
    
    // ── 路径跳转（P3-B4 / MT §6：长按底栏「返回上级」）──
    if (dialogPathJump) {
        PathJumpDialog(
            currentPath = vm.dirOf(vm.activePane).absolutePath,
            history = settings.jumpHistory(),
            onDismiss = { setPathJump(false) },
            onJump = { path ->
                // navigateTo 内部判可读性并触发刷新（FileLister.canOpenDir 会自动尝试 ROOT）
                val ok = vm.navigateTo(vm.activePane, File(path))
                if (ok) settings.noteJumpPath(path)
                ok
            }
        )
    }
}

/**
 * 路径跳转对话框（P3-B4，对齐 MT §6「长按下方工具栏的返回上级 → 输入路径跳转」）。
 *
 * 三个硬要求：
 *  1. **历史下拉**：最近 10 条手动跳转过的路径（[AppSettings.jumpHistory]），落 prefs，冷启后还在；
 *  2. **回车 = 确定**：`ImeAction.Go` 直接提交，不用先收键盘再点按钮；
 *  3. **失败不关**：路径打不开时行内报错（红框 + 一行说明），输入内容原样留着，
 *     用户改一个字符就能重试 —— 关掉再重开是最烦人的那种「差一点」。
 *
 * @param currentPath 打开时的当前目录（作为初始值：多数情况是改其中一段，不是从零敲）
 * @param history     最近跳转过的路径（最新在前，最多 10 条）
 * @param onJump      提交回调；返回 true = 已跳转（对话框随即关闭），false = 路径不可用
 */
@Composable
internal fun PathJumpDialog(
    currentPath: String,
    history: List<String>,
    onDismiss: () -> Unit,
    onJump: (String) -> Boolean
) {
    val c = MaterialTheme.appColors
    var text by remember { mutableStateOf(currentPath) }
    var error by remember { mutableStateOf<String?>(null) }
    var historyOpen by remember { mutableStateOf(false) }
    val errBlank = stringResource(R.string.path_jump_error_blank)
    val errMissing = stringResource(R.string.path_jump_error_missing)

    fun submit() {
        val target = text.trim()
        if (target.isEmpty()) {
            error = errBlank
            return
        }
        if (onJump(target)) onDismiss() else error = errMissing
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.path_jump_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = stringResource(R.string.path_jump_sub),
                    style = MaterialTheme.typography.labelSmall,
                    color = c.textTertiary
                )
                OutlinedTextField(
                    value = text,
                    onValueChange = {
                        text = it
                        // 一改输入就清掉旧报错：报错说的是上一次的路径，不该黏在新内容上
                        if (error != null) error = null
                    },
                    singleLine = true,
                    isError = error != null,
                    label = { Text(stringResource(R.string.path_jump_label)) },
                    placeholder = { Text(stringResource(R.string.path_jump_placeholder)) },
                    trailingIcon = {
                        Box {
                            IconButton(
                                onClick = { historyOpen = true },
                                enabled = history.isNotEmpty()
                            ) {
                                Icon(
                                    imageVector = Icons.Default.History,
                                    contentDescription = stringResource(R.string.path_jump_history),
                                    tint = if (history.isEmpty()) c.textTertiary else c.accent
                                )
                            }
                            DropdownMenu(
                                expanded = historyOpen,
                                onDismissRequest = { historyOpen = false },
                                modifier = Modifier.heightIn(max = 320.dp)
                            ) {
                                if (history.isEmpty()) {
                                    DropdownMenuItem(
                                        text = {
                                            Text(
                                                stringResource(R.string.path_jump_history_empty),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = c.textSecondary
                                            )
                                        },
                                        onClick = { historyOpen = false },
                                        enabled = false
                                    )
                                } else {
                                    history.take(10).forEach { path ->
                                        DropdownMenuItem(
                                            text = {
                                                Text(
                                                    text = path,
                                                    style = MaterialTheme.typography.bodyMedium,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            },
                                            onClick = {
                                                historyOpen = false
                                                text = path
                                                error = null
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    },
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Go),
                    keyboardActions = KeyboardActions(onGo = { submit() }),
                    modifier = Modifier.fillMaxWidth()
                )
                error?.let { msg ->
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.bodySmall,
                        color = c.error
                    )
                }
            }
        },
        confirmButton = {
            Button(onClick = { submit() }) { Text(stringResource(R.string.ok)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        }
    )
}

/**
 * 属性弹窗的一行文字：单击无操作，长按复制 [copyValue]。
 * 名称行与路径行共用，两处的长按行为必须一模一样（MT §6）。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CopyablePropLine(label: String, copyValue: String, context: Context) {
    Text(
        text = label,
        style = MaterialTheme.typography.bodySmall,
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(
                onClick = { /* 单击无操作：这一行只有长按语义 */ },
                onLongClick = { copyPathToClipboard(context, copyValue) }
            )
            .padding(vertical = 2.dp)
    )
}

/** 复制路径到剪贴板 + 统一提示（顶栏 / 属性弹窗共用，提示文案只有一处）。 */
internal fun copyPathToClipboard(context: Context, path: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText("path", path))
    // 没有宿主（例如独立预览）时 FeedbackBus 自己退回 Toast，不丢提示
    FeedbackBus.post(context, R.string.toast_path_copied, FeedbackKind.SUCCESS)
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
    val target = File(parent, name)
    if (RootAwareFileOps.mkdir(parent, name)) {
        FeedbackBus.post(context, R.string.done, FeedbackKind.SUCCESS)
        onDone()
    } else {
        // mkdir 只回 Boolean、拿不到 errno：靠目标路径的文件系统类型兜（erofs → 只读）
        FeedbackBus.post(
            context,
            readOnlyWriteMessage(context, target.absolutePath, null)
                ?: context.getString(R.string.error_generic),
            FeedbackKind.ERROR,
        )
    }
}

internal fun createEmptyFile(context: Context, parent: File, name: String, onDone: () -> Unit = {}) {
    if (name.isBlank()) return
    val f = File(parent, name)
    if (f.exists()) {
        FeedbackBus.post(context, R.string.exists, FeedbackKind.ERROR)
        return
    }
    // 留住失败原因（Java 异常 message / su 的 stderr）：EROFS 要翻成「该分区只读（erofs）」，
    // 不能只回兜底的「操作失败」—— 用户拿不到「这分区根本写不了」这个可行动信息。
    var reason: String? = null
    val createdDirectly = try {
        f.createNewFile()
    } catch (e: Exception) {
        reason = e.message
        false
    }
    val ok = createdDirectly || run {
        val r = RootShell.execSu("touch ${RootShell.shellSingleQuote(f.absolutePath)}")
        if (r.exitCode != 0) {
            val raw = r.stderr.ifBlank { r.stdout }
            if (raw.isNotBlank()) reason = raw
        }
        r.exitCode == 0
    }
    if (ok) {
        FeedbackBus.post(context, R.string.done, FeedbackKind.SUCCESS)
        onDone()
    } else {
        FeedbackBus.post(
            context,
            readOnlyWriteMessage(context, f.absolutePath, reason)
                ?: context.getString(R.string.error_generic),
            FeedbackKind.ERROR,
        )
    }
}
