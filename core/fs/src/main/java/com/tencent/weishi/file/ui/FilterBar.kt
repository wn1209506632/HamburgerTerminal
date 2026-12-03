package com.tencent.weishi.file.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import com.tencent.weishi.core.res.R
import com.tencent.weishi.designsystem.Radius
import com.tencent.weishi.designsystem.Space
import com.tencent.weishi.designsystem.TouchMin
import com.tencent.weishi.designsystem.appColors

/**
 * ─────────────────────────────────────────────────────────────────────────────
 * 内联过滤条（P3-B2a，对齐 MT 顶部的「过滤」条，不是搜索对话框）
 *
 * 关键点：
 *  1. **边输边筛**：输入框每次变化直接回调 [FilterBar.onQueryChange]，没有「确定」按钮；
 *     真正的裁剪由调用方交给 `FileQuery` / `InMemoryFilter` 完成，本组件不持有查询逻辑。
 *  2. 展开即聚焦：进入组合时抢焦点并拉起输入法，避免用户还要再点一次输入框。
 *  3. 样式只走令牌：颜色 `MaterialTheme.appColors`，间距/圆角/最小触摸高度 `Space`/`Radius`/`TouchMin`，
 *     字阶 `MaterialTheme.typography` —— 本文件不出现裸色值、裸字号，也不判断深浅主题。
 * ─────────────────────────────────────────────────────────────────────────────
 *
 * @param query        当前过滤串（原样，不做 trim，`FileQuery` 自己会处理）
 * @param matchedCount 当前命中条数（不含「..」占位行）
 * @param totalCount   当前栏未过滤时的总条数
 * @param onQueryChange 输入变化回调
 * @param onDismiss    关闭：调用方负责清空 query 并让列表恢复全量
 */
@Composable
fun FilterBar(
    query: String,
    matchedCount: Int,
    totalCount: Int,
    onQueryChange: (String) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier
) {
    val c = MaterialTheme.appColors
    val focusRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current

    LaunchedEffect(Unit) {
        focusRequester.requestFocus()
        keyboard?.show()
    }

    Column(modifier = modifier.fillMaxWidth()) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Space.x2, vertical = Space.x2)
            .background(color = c.surfaceContainer, shape = RoundedCornerShape(Radius.md))
            .heightIn(min = TouchMin)
            .padding(start = Space.x3, end = Space.x1),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.x2)
    ) {
        Icon(
            imageVector = Icons.Default.Search,
            contentDescription = null,
            tint = c.textSecondary,
            modifier = Modifier.size(FilterIconSize)
        )
        BasicTextField(
            value = query,
            onValueChange = onQueryChange,
            singleLine = true,
            textStyle = MaterialTheme.typography.bodyLarge.copy(color = c.textPrimary),
            cursorBrush = SolidColor(c.accent),
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { keyboard?.hide() }),
            modifier = Modifier
                .weight(1f)
                .focusRequester(focusRequester),
            decorationBox = { innerTextField ->
                if (query.isEmpty()) {
                    Text(
                        text = stringResource(R.string.filter_hint),
                        style = MaterialTheme.typography.bodyMedium,
                        color = c.textTertiary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                innerTextField()
            }
        )
        Text(
            // 匹配计数：命中/总数，数字等宽（labelMedium 带 tnum），滚动时不抖
            text = "$matchedCount/$totalCount",
            style = MaterialTheme.typography.labelMedium,
            color = if (matchedCount == 0 && totalCount > 0) c.warning else c.textSecondary
        )
        IconButton(onClick = onDismiss) {
            Icon(
                imageVector = Icons.Default.Close,
                contentDescription = stringResource(R.string.filter_close),
                tint = c.textSecondary,
                modifier = Modifier.size(FilterIconSize)
            )
        }
    }
    // 过滤空态副文案：0/12 已经说明没命中，这里只补一句，不抢主行
    if (matchedCount == 0 && totalCount > 0) {
        Text(
            text = stringResource(R.string.filter_empty_sub),
            style = MaterialTheme.typography.labelSmall,
            color = c.warning,
            modifier = Modifier.padding(start = Space.x4, bottom = Space.x1)
        )
    }
    }
}

/** 20dp —— 由 4pt 网格令牌组合而来，避免在组件里写裸 dp */
private val FilterIconSize = Space.x4 + Space.x1
