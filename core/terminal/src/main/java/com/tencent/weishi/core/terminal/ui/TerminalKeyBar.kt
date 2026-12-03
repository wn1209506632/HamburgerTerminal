package com.tencent.weishi.core.terminal.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 终端底部快捷键栏（P4-2，MT 管理器风格两行）。
 *
 * 布局固定两行，顺序就是产品要求的顺序：
 * ```
 * Esc  Tab  PgUp  Home  ▲  End  ⋮
 * Ctrl Alt  PgDn  ◀    ▼  ▶    ⤢
 * ```
 *
 * 分工（**别把这些按键改成往 shell 里塞文本**）：
 * - 普通键 / 方向键 / 翻页键：由调用方 [TerminalKeyBar.onKey] 把**控制序列**原文写进 PTY
 *   （`ESC[A` 这类），不能靠 Compose 焦点去模拟按键 —— 焦点一旦离开 TerminalView，
 *   硬件按键只会走 Compose 的焦点系统，进不了 PTY。
 * - `Ctrl` / `Alt`：粘滞修饰键，只是把 [PtyViewClient] 的位翻过来；真正的 Ctrl 转换由
 *   TerminalView 自己做（a-z → 0x01-0x1A），键栏不参与编码。
 * - `⋮`：更多菜单（复制/粘贴/清屏/设置），由 [TerminalKeyBar.onMore] 交给页面层弹。
 * - `⤢`：全屏（隐藏顶部栏）。
 *
 * 按键视觉：等宽字体 + 固定 38dp 高，两行之间 3dp 间距；按下不做涟漪动画（终端里连点
 * 方向键时涟漪反而碍事）。
 */
@Composable
fun TerminalKeyBar(
    foreground: Color,
    background: Color,
    ctrlActive: Boolean,
    altActive: Boolean,
    onKey: (String) -> Unit,
    onCtrlToggle: () -> Unit,
    onAltToggle: () -> Unit,
    onMore: () -> Unit,
    onFullscreenToggle: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(background)
            .padding(horizontal = 4.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        KeyRow {
            KeyButton("Esc", foreground, Modifier.weight(1f)) { onKey(TermSeq.ESC) }
            KeyButton("Tab", foreground, Modifier.weight(1f)) { onKey(TermSeq.TAB) }
            KeyButton("PgUp", foreground, Modifier.weight(1f)) { onKey(TermSeq.PAGE_UP) }
            KeyButton("Home", foreground, Modifier.weight(1f)) { onKey(TermSeq.HOME) }
            KeyButton("▲", foreground, Modifier.weight(1f)) { onKey(TermSeq.ARROW_UP) }
            KeyButton("End", foreground, Modifier.weight(1f)) { onKey(TermSeq.END) }
            KeyButton("⋮", foreground, Modifier.weight(1f)) { onMore() }
        }
        KeyRow {
            KeyButton("Ctrl", foreground, Modifier.weight(1f), active = ctrlActive) { onCtrlToggle() }
            KeyButton("Alt", foreground, Modifier.weight(1f), active = altActive) { onAltToggle() }
            KeyButton("PgDn", foreground, Modifier.weight(1f)) { onKey(TermSeq.PAGE_DOWN) }
            // 左右方向键用 ◀ ▶（不是 ← →）：箭头在等宽字体下宽度稳定，键位不跳
            KeyButton("◀", foreground, Modifier.weight(1f)) { onKey(TermSeq.ARROW_LEFT) }
            KeyButton("▼", foreground, Modifier.weight(1f)) { onKey(TermSeq.ARROW_DOWN) }
            KeyButton("▶", foreground, Modifier.weight(1f)) { onKey(TermSeq.ARROW_RIGHT) }
            KeyButton("⤢", foreground, Modifier.weight(1f)) { onFullscreenToggle() }
        }
    }
}

@Composable
private fun KeyRow(content: @Composable RowScope.() -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

@Composable
private fun KeyButton(
    label: String,
    foreground: Color,
    modifier: Modifier = Modifier,
    active: Boolean = false,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(6.dp)
    Box(
        modifier = modifier
            .height(38.dp)
            .clip(shape)
            .background(if (active) foreground.copy(alpha = 0.30f) else Color.Transparent)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (active) foreground else foreground.copy(alpha = 0.86f),
            fontSize = 12.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
            maxLines = 1,
        )
    }
}

// ---------------------------------------------------------------- 控制序列
//
// 值一律是「终端真正收到的字节」，不是键名：
// - 方向键 / Home / End 走 CSI（xterm 默认方言，`ESC [ A` 等）；
// - PgUp/PgDn 是 `ESC [ 5 ~` / `ESC [ 6 ~`（rxvt/xterm 通用，htop、less 都认）；
// - Esc 是单独的 0x1B，Tab 是 0x09。

object TermSeq {
    const val ESC: String = "\u001B"
    const val TAB: String = "\t"
    const val ARROW_UP: String = "\u001B[A"
    const val ARROW_DOWN: String = "\u001B[B"
    const val ARROW_RIGHT: String = "\u001B[C"
    const val ARROW_LEFT: String = "\u001B[D"
    const val HOME: String = "\u001B[H"
    const val END: String = "\u001B[F"
    const val PAGE_UP: String = "\u001B[5~"
    const val PAGE_DOWN: String = "\u001B[6~"

    /** Ctrl-L：清屏但保留当前命令行，和 `clear` 的效果一致。 */
    const val CTRL_L: String = "\u000C"
}
