package com.tencent.weishi.file.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.tencent.weishi.core.res.R
import com.tencent.weishi.designsystem.Radius
import com.tencent.weishi.designsystem.Space
import com.tencent.weishi.designsystem.TouchMin
import com.tencent.weishi.designsystem.appColors
import com.tencent.weishi.file.search.SearchSpec
import com.tencent.weishi.file.search.SizeRange

/**
 * ─────────────────────────────────────────────────────────────────────────────
 * MT 风格搜索对话框（P3-B2b）。
 *
 * 布局对齐 MT 手册 §2 的搜索框：
 *   文件名表达式 ── 搜索子目录 ── 按文件大小过滤（最小/最大）── 文件内容包含（+ 区分大小写）。
 *
 * 两个复选框分别是「搜索子目录」和「按文件大小过滤」/「文件内容包含」的开关；
 * 大小或内容一旦指定，结果里**不返回文件夹**（判据在 [SearchSpec.hidesDirectories]）。
 *
 * 样式纪律：颜色 `MaterialTheme.appColors`、间距 `Space`、圆角 `Radius`、
 * 字阶 `MaterialTheme.typography` —— 本文件不写裸色值、不写裸字号、不判断深浅主题。
 * ─────────────────────────────────────────────────────────────────────────────
 *
 * @param rootPath 搜索起点（当前活动栏目录），只用于显示
 * @param initial  回填上次的搜索条件（菜单「搜索」再次打开时沿用）
 * @param onSearch 条件校验通过后回调，调用方负责发起 [com.tencent.weishi.file.search.FileSearchEngine]
 */
@Composable
fun SearchDialog(
    rootPath: String,
    initial: SearchSpec? = null,
    onDismiss: () -> Unit,
    onSearch: (SearchSpec) -> Unit
) {
    val c = MaterialTheme.appColors

    var pattern by remember { mutableStateOf(initial?.pattern.orEmpty()) }
    var recursive by remember { mutableStateOf(initial?.recursive ?: false) }

    var sizeEnabled by remember {
        mutableStateOf(initial?.sizeRange?.let { !it.isEmpty } ?: false)
    }
    var sizeMin by remember {
        mutableStateOf(initial?.sizeRange?.minBytes?.let { bytesToText(it) }.orEmpty())
    }
    var sizeMax by remember {
        mutableStateOf(initial?.sizeRange?.maxBytes?.let { bytesToText(it) }.orEmpty())
    }

    var contentEnabled by remember { mutableStateOf(initial?.contentFilter != null) }
    var contentText by remember { mutableStateOf(initial?.contentKeyword.orEmpty()) }
    var caseSensitive by remember { mutableStateOf(initial?.caseSensitive ?: false) }

    var sizeError by remember { mutableStateOf(false) }

    fun submit() {
        val range = if (sizeEnabled) SizeRange.parseRange(sizeMin, sizeMax) else null
        if (sizeEnabled && range == null) {
            sizeError = true
            return
        }
        sizeError = false
        onSearch(
            SearchSpec(
                pattern = pattern,
                recursive = recursive,
                sizeRange = range?.takeIf { !it.isEmpty },
                contentKeyword = if (contentEnabled) contentText else "",
                caseSensitive = caseSensitive && contentEnabled,
                useRoot = false
            )
        )
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(Space.x4)
                .background(color = c.surfaceContainer, shape = RoundedCornerShape(Radius.lg))
                .padding(horizontal = Space.x4, vertical = Space.x3)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(Space.x2)
        ) {
            Text(
                text = stringResource(R.string.search_title),
                style = MaterialTheme.typography.titleMedium,
                color = c.textPrimary
            )
            Text(
                text = stringResource(R.string.search_location, rootPath),
                style = MaterialTheme.typography.labelMedium,
                color = c.textSecondary,
                maxLines = 2
            )

            HorizontalDivider(color = c.divider, modifier = Modifier.padding(vertical = Space.x1))

            SectionLabel(stringResource(R.string.search_name_label))
            DialogTextField(
                value = pattern,
                onValueChange = { pattern = it },
                placeholder = stringResource(R.string.search_name_hint),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search)
            )

            CheckRow(
                label = stringResource(R.string.search_subdir),
                checked = recursive,
                onCheckedChange = { recursive = it }
            )

            CheckRow(
                label = stringResource(R.string.search_size_filter),
                checked = sizeEnabled,
                onCheckedChange = { sizeEnabled = it; sizeError = false }
            )
            if (sizeEnabled) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = Space.x2),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Space.x2)
                ) {
                    DialogTextField(
                        value = sizeMin,
                        onValueChange = { sizeMin = it; sizeError = false },
                        placeholder = stringResource(R.string.search_size_min),
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = "–",
                        style = MaterialTheme.typography.bodyMedium,
                        color = c.textTertiary
                    )
                    DialogTextField(
                        value = sizeMax,
                        onValueChange = { sizeMax = it; sizeError = false },
                        placeholder = stringResource(R.string.search_size_max),
                        modifier = Modifier.weight(1f)
                    )
                }
                Text(
                    text = stringResource(
                        if (sizeError) R.string.search_size_invalid else R.string.search_size_hint
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = if (sizeError) c.error else c.textTertiary,
                    modifier = Modifier.padding(start = Space.x2)
                )
            }

            CheckRow(
                label = stringResource(R.string.search_content_filter),
                checked = contentEnabled,
                onCheckedChange = { contentEnabled = it }
            )
            if (contentEnabled) {
                DialogTextField(
                    value = contentText,
                    onValueChange = { contentText = it },
                    placeholder = stringResource(R.string.search_content_hint),
                    modifier = Modifier.padding(start = Space.x2)
                )
                CheckRow(
                    label = stringResource(R.string.search_case_sensitive),
                    checked = caseSensitive,
                    onCheckedChange = { caseSensitive = it },
                    modifier = Modifier.padding(start = Space.x2)
                )
            }

            HorizontalDivider(color = c.divider, modifier = Modifier.padding(top = Space.x1))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = onDismiss) {
                    Text(
                        text = stringResource(R.string.search_cancel),
                        style = MaterialTheme.typography.labelLarge,
                        color = c.textSecondary
                    )
                }
                TextButton(
                    onClick = { submit() },
                    colors = ButtonDefaults.textButtonColors(contentColor = c.accent)
                ) {
                    Text(
                        text = stringResource(R.string.search_start),
                        style = MaterialTheme.typography.labelLarge
                    )
                }
            }
        }
    }
}

/** 区块小标题（文件名 / 位置等） */
@Composable
private fun SectionLabel(text: String) {
    val c = MaterialTheme.appColors
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = c.textSecondary
    )
}

/**
 * 复选框行：整行可点（触摸目标 ≥ [TouchMin]），不只有 20dp 的小方块能点。
 * 颜色取自语义层，不读 MaterialTheme.colorScheme。
 */
@Composable
private fun CheckRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val c = MaterialTheme.appColors
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = TouchMin)
            .clickable { onCheckedChange(!checked) },
        verticalAlignment = Alignment.CenterVertically
    ) {
        Checkbox(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = CheckboxDefaults.colors(
                checkedColor = c.accent,
                uncheckedColor = c.outline,
                checkmarkColor = c.surfaceContainer
            )
        )
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            color = c.textPrimary
        )
    }
}

/** 对话框输入框：BasicTextField + 语义色描边，避免 Material3 TextField 的默认色板漏出主题。 */
@Composable
private fun DialogTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default
) {
    val c = MaterialTheme.appColors
    BasicTextField(
        value = value,
        onValueChange = onValueChange,
        singleLine = true,
        textStyle = MaterialTheme.typography.bodyLarge.copy(color = c.textPrimary),
        cursorBrush = SolidColor(c.accent),
        keyboardOptions = keyboardOptions,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = TouchMin)
            .background(color = c.paneSurface, shape = RoundedCornerShape(Radius.md))
            .border(
                width = Dp.Hairline,
                color = if (value.isEmpty()) c.outlineVariant else c.outline,
                shape = RoundedCornerShape(Radius.md)
            )
            .padding(horizontal = Space.x3, vertical = Space.x2),
        decorationBox = { inner ->
            if (value.isEmpty()) {
                Text(
                    text = placeholder,
                    style = MaterialTheme.typography.bodyMedium,
                    color = c.textTertiary,
                    maxLines = 1
                )
            }
            inner()
        }
    )
}

/** 字节数 → 便于编辑的短文本（1024 进制，整单位不带小数） */
private fun bytesToText(bytes: Long): String {
    val units = listOf("K" to 1024L, "M" to 1024L * 1024L, "G" to 1024L * 1024L * 1024L)
    for ((name, unit) in units.asReversed()) {
        if (bytes >= unit && bytes % unit == 0L) return "${bytes / unit}$name"
    }
    return bytes.toString()
}

