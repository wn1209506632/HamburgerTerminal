package com.tencent.weishi.file.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.Category
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Deselect
import androidx.compose.material.icons.filled.DriveFileMove
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.Swipe
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tencent.weishi.core.res.R
import com.tencent.weishi.designsystem.Radius
import com.tencent.weishi.designsystem.Space
import com.tencent.weishi.designsystem.TouchMin
import com.tencent.weishi.designsystem.appColors
import com.tencent.weishi.file.SelectionRules

/** 工具条图标尺寸：比底栏导航（22dp）小一档，五个键才排得进一行。 */
private val ActionBarIconSize = 16.dp

/** 第二行批量操作的图标尺寸。 */
private val BatchIconSize = 15.dp

/**
 * 多选操作栏（P3-B5 / MT 规格 §1）。
 *
 * 布局（进入多选态后替换 [com.tencent.weishi.file.MtBottomNavBar]）：
 * ```
 * ┌──────────────────────────────────────────────────────────┐
 * │ 连选：滑第一个，再滑第二个            ← 仅连选模式常驻提示 │
 * │ 已选 3 项   [全选] [反选] [取消]      [类选] [连选]        │
 * │ [复制到另一栏] [移动] [删除] [压缩]                    ⋮  │
 * └──────────────────────────────────────────────────────────┘
 * ```
 *
 * 从 MT 原文来的三条硬约束：
 *  1. 左到右的顺序就是 **全选 / 反选 / 取消 / 类选 / 连选**，计数在最左；
 *  2. **连选按钮只显示操作提示**，点它不改选区 —— 真正的区间由接下来的两笔滑选决定；
 *  3. 按类型批量选中（类选）与整类全选（溢出菜单）都在这里，不再藏进长按菜单。
 *
 * 无状态：只收计数与回调，选中集合归 ViewModel。这样单测/预览不需要 VM，
 * 也不会出现「工具条自己算一份选中」的双真相。
 */
@Composable
fun SelectionActionBar(
    selectedCount: Int,
    background: Color,
    chainSelectMode: Boolean = false,
    chainAwaitingFirstSwipe: Boolean = false,
    typeOptions: List<SelectionRules.TypeOption> = emptyList(),
    onSelectAll: () -> Unit,
    onInvertSelection: () -> Unit,
    onCancel: () -> Unit,
    onSelectSameType: () -> Unit,
    onToggleChainSelect: () -> Unit,
    onCopyToOtherPane: () -> Unit,
    onMove: () -> Unit,
    onDelete: () -> Unit,
    onCompress: () -> Unit,
    onSelectType: (String?) -> Unit,
    modifier: Modifier = Modifier
) {
    val c = MaterialTheme.appColors
    var typesMenuOpen by remember { mutableStateOf(false) }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(background)
            .windowInsetsPadding(WindowInsets.navigationBars)
    ) {
        HorizontalDivider(color = c.divider, thickness = 0.5.dp)

        // 连选提示：模式开着就常驻在这里（不是一闪而过的吐司），
        // 用户滑完第一笔后文案切到「再滑第二个」，笔数状态一眼可见。
        if (chainSelectMode) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(c.selectedContainer)
                    .padding(horizontal = Space.x3, vertical = Space.x2),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    Icons.Default.Swipe,
                    contentDescription = null,
                    tint = c.accent,
                    modifier = Modifier.size(ActionBarIconSize)
                )
                Text(
                    text = stringResource(
                        if (chainAwaitingFirstSwipe) {
                            R.string.selection_chain_hint_first
                        } else {
                            R.string.selection_chain_hint_second
                        }
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    color = c.accent,
                    maxLines = 1,
                    modifier = Modifier.padding(start = Space.x1)
                )
            }
        }

        // ── 第一行：计数 + 全选 / 反选 / 取消 + 类选 / 连选 ──
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Space.x2),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Space.x1)
        ) {
            Text(
                text = stringResource(R.string.selection_count, selectedCount),
                style = MaterialTheme.typography.labelMedium,
                color = c.accent,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.weight(1f))
            CompactAction(
                icon = Icons.Default.SelectAll,
                label = stringResource(R.string.selection_select_all),
                tint = c.textPrimary,
                onClick = onSelectAll
            )
            CompactAction(
                icon = Icons.Default.Deselect,
                label = stringResource(R.string.selection_invert),
                tint = c.textPrimary,
                onClick = onInvertSelection
            )
            CompactAction(
                icon = Icons.Default.Close,
                label = stringResource(R.string.selection_cancel),
                tint = c.textPrimary,
                onClick = onCancel
            )
            CompactAction(
                icon = Icons.Default.Category,
                label = stringResource(R.string.selection_same_type),
                tint = c.textPrimary,
                onClick = onSelectSameType
            )
            CompactAction(
                icon = Icons.Default.Swipe,
                label = stringResource(R.string.selection_chain),
                tint = if (chainSelectMode) c.accent else c.textPrimary,
                active = chainSelectMode,
                onClick = onToggleChainSelect
            )
        }

        // ── 第二行：批量操作 + 「全选类型」溢出 ──
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = Space.x1),
            verticalAlignment = Alignment.CenterVertically
        ) {
            BatchAction(
                icon = Icons.Default.ContentCopy,
                label = stringResource(R.string.selection_copy_other),
                tint = c.textPrimary,
                onClick = onCopyToOtherPane,
                // 「复制到另一栏」比另外三个长两个汉字，单独多分一点宽度，避免被省略成「复制到另…」
                modifier = Modifier.weight(1.3f)
            )
            BatchAction(
                icon = Icons.Default.DriveFileMove,
                label = stringResource(R.string.selection_move),
                tint = c.textPrimary,
                onClick = onMove,
                modifier = Modifier.weight(0.9f)
            )
            BatchAction(
                icon = Icons.Default.DeleteOutline,
                label = stringResource(R.string.selection_delete),
                tint = c.error,
                onClick = onDelete,
                modifier = Modifier.weight(0.9f)
            )
            BatchAction(
                icon = Icons.Default.Archive,
                label = stringResource(R.string.selection_compress),
                tint = c.textPrimary,
                onClick = onCompress,
                modifier = Modifier.weight(0.9f)
            )
            Box {
                IconButton(onClick = { typesMenuOpen = true }) {
                    Icon(
                        Icons.Default.MoreVert,
                        contentDescription = stringResource(R.string.selection_types),
                        tint = c.textPrimary,
                        modifier = Modifier.size(BatchIconSize + 4.dp)
                    )
                }
                DropdownMenu(expanded = typesMenuOpen, onDismissRequest = { typesMenuOpen = false }) {
                    Text(
                        text = stringResource(R.string.selection_types),
                        style = MaterialTheme.typography.labelMedium,
                        color = c.textSecondary,
                        modifier = Modifier.padding(horizontal = Space.x3, vertical = Space.x2)
                    )
                    if (typeOptions.isEmpty()) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.selection_types_empty)) },
                            onClick = { typesMenuOpen = false },
                            enabled = false
                        )
                    } else {
                        typeOptions.forEach { option ->
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = typeLabel(option),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = c.textPrimary
                                    )
                                },
                                onClick = {
                                    typesMenuOpen = false
                                    onSelectType(option.extension)
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

/** 类型菜单项的展示文案：`.txt（3 项）` / `无后缀（2 项）`。 */
@Composable
private fun typeLabel(option: SelectionRules.TypeOption): String =
    if (option.extension == null) {
        stringResource(R.string.selection_type_no_ext, option.count)
    } else {
        stringResource(R.string.selection_type_item, option.extension, option.count)
    }

/**
 * 第一行紧凑键：图标 + 文字，横向内边距 4dp。
 * 高度取 [TouchMin]，五个键各占一个完整触摸目标 —— 不做「看起来很小、点不着」的假紧凑。
 */
@Composable
private fun CompactAction(
    icon: ImageVector,
    label: String,
    tint: Color,
    onClick: () -> Unit,
    active: Boolean = false
) {
    val container = if (active) MaterialTheme.appColors.selectedContainer else Color.Transparent
    Row(
        modifier = Modifier
            .heightIn(min = TouchMin)
            .clip(RoundedCornerShape(Radius.md))
            .background(container)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = Space.x1),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.x1)
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(ActionBarIconSize)
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = tint,
            maxLines = 1
        )
    }
}

/** 第二行批量操作键：小图标 + 文字，均分宽度。 */
@Composable
private fun BatchAction(
    icon: ImageVector,
    label: String,
    tint: Color,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .heightIn(min = TouchMin)
            .clip(RoundedCornerShape(Radius.md))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = Space.x1),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Space.x1)
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(BatchIconSize)
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = tint,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}
