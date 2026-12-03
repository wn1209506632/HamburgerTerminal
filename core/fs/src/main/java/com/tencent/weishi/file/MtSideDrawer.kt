package com.tencent.weishi.file

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tencent.weishi.core.res.R
import com.tencent.weishi.core.prefs.AppSettings
import com.tencent.weishi.designsystem.MtFolderAccent
import com.tencent.weishi.designsystem.MtLightBackground
import com.tencent.weishi.designsystem.MtLightFolderAccent
import com.tencent.weishi.designsystem.MtLightOnSurface
import com.tencent.weishi.designsystem.MtLightSecondary
import com.tencent.weishi.designsystem.MtLightSurface
import com.tencent.weishi.designsystem.MtLightTopBar
import com.tencent.weishi.designsystem.MtLightDivider
import com.tencent.weishi.designsystem.MtPaneBackground
import com.tencent.weishi.designsystem.MtPaneSurface
import com.tencent.weishi.designsystem.MtSelectedOverlay
import com.tencent.weishi.designsystem.MtSurfaceVariant
import com.tencent.weishi.designsystem.MtTextPrimary
import com.tencent.weishi.designsystem.MtTextSecondary
import com.tencent.weishi.designsystem.MtTopBar
import androidx.core.graphics.drawable.toBitmap

// ── 侧栏颜色适配层 ──────────────────────────────────────────────

private data class SidebarColors(
    val background: Color,
    val surface: Color,
    val headerBg: Color,
    val iconCircleBg: Color,
    val iconText: Color,
    val titleText: Color,
    val subtitleText: Color,
    val rowHover: Color,
    val divider: Color,
    val progressTrack: Color,
    val progressFill: Color,
    val accent: Color,
    val footerText: Color,
)

@Composable
private fun sidebarColors(darkTheme: Boolean): SidebarColors = if (darkTheme) SidebarColors(
    background     = MtPaneBackground.copy(alpha = 0.88f),
    surface        = MtPaneSurface,
    headerBg       = MtTopBar.copy(alpha = 0.88f),
    iconCircleBg   = MtSurfaceVariant,
    iconText       = MtTextPrimary,
    titleText      = MtTextPrimary,
    subtitleText   = MtTextSecondary,
    rowHover       = MtSelectedOverlay,
    divider        = MtSurfaceVariant,
    progressTrack  = MtSurfaceVariant,
    progressFill   = MtFolderAccent,
    accent         = MtFolderAccent,
    footerText     = MtTextSecondary,
) else SidebarColors(
    background     = MtLightBackground.copy(alpha = 0.88f),
    surface        = MtLightSurface,
    headerBg       = MtLightTopBar.copy(alpha = 0.88f),
    iconCircleBg   = Color(0xFFE6E9EF),
    iconText       = MtLightOnSurface,
    titleText      = MtLightOnSurface,
    subtitleText   = MtLightSecondary,
    rowHover       = Color(0xFFDCE0E8).copy(alpha = 0.5f),
    divider        = MtLightDivider,
    progressTrack  = Color(0xFFE6E9EF),
    progressFill   = MtLightFolderAccent,
    accent         = MtLightFolderAccent,
    footerText     = MtLightSecondary,
)

// ── 主组件 ──────────────────────────────────────────────────────

/**
 * MT 管理器风格侧栏内容（由 [ModalNavigationDrawer] 承载，此处不再嵌套 Sheet）。
 */
@Composable
internal fun MtSideDrawerContent(
    settings: AppSettings,
    darkTheme: Boolean,
    onDarkThemeChange: (Boolean) -> Unit,
    onNavigateInternal: () -> Unit,
    onNavigateRoot: () -> Unit,
    onSetHome: () -> Unit,
    onApkExtract: () -> Unit,
    onTerminal: () -> Unit,
    onStoragePermission: () -> Unit,
    onSettings: () -> Unit,
    onExitApp: () -> Unit,
    onNavigateToDfm: () -> Unit,
    modifier: Modifier = Modifier
) {
    val sc = sidebarColors(darkTheme)
    var localOpen by remember { mutableStateOf(true) }
    var toolsOpen by remember { mutableStateOf(true) }
    var menuOpen by remember { mutableStateOf(false) }

    val internalVol = remember { StorageStats.internalVolume() }
    val rootVol = remember { StorageStats.rootVolume() }
    val context = LocalContext.current
    val appIcon = remember(context.packageName) {
        try {
            context.packageManager.getApplicationIcon(context.packageName).toBitmap(128, 128).asImageBitmap()
        } catch (_: Exception) {
            null
        }
    }

    Column(
        modifier = modifier
            .fillMaxHeight()
            .widthIn(max = 420.dp)
            .fillMaxWidth()
            .background(sc.background)
            .verticalScroll(rememberScrollState())
    ) {
        // ── Header ──
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(sc.headerBg)
                .padding(horizontal = 12.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (appIcon != null) {
                Image(
                    bitmap = appIcon,
                    contentDescription = null,
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(10.dp)),
                    contentScale = ContentScale.Crop
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(sc.accent.copy(alpha = 0.15f)),
                    contentAlignment = Alignment.Center
                ) {
                    Text("App", color = sc.accent, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                }
            }
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text(
                    stringResource(R.string.app_name),
                    color = sc.titleText,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Medium
                )
            }
            IconButton(onClick = {
                onDarkThemeChange(!darkTheme)
                settings.useDarkTheme = !darkTheme
            }) {
                Text("\u263E", color = sc.titleText, fontSize = 20.sp)
            }
            Box {
                IconButton(onClick = { menuOpen = true }) {
                    Icon(Icons.Default.MoreVert, contentDescription = null, tint = sc.titleText)
                }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.action_storage)) },
                        onClick = {
                            menuOpen = false
                            onStoragePermission()
                        }
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.menu_settings)) },
                        onClick = {
                            menuOpen = false
                            onSettings()
                        }
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.menu_exit)) },
                        onClick = {
                            menuOpen = false
                            onExitApp()
                        }
                    )
                }
            }
        }

        // Header 与 body 之间的分割线
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(sc.divider.copy(alpha = 0.3f))
        )

        // ── Body ──
        Column(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {

            // ── 本地 ──
            SectionHeader(
                title = stringResource(R.string.drawer_section_local),
                expanded = localOpen,
                onToggle = { localOpen = !localOpen },
                sc = sc
            )
            if (localOpen) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(sc.surface)
                ) {
                    MtStorageRow(
                        title = stringResource(R.string.drawer_root),
                        subtitle = rootVol?.let {
                            StorageStats.formatUsedAvail(it.used, it.avail)
                        } ?: "\u2014",
                        ratio = rootVol?.ratio ?: 0f,
                        circleLabel = "R",
                        onClick = onNavigateRoot,
                        sc = sc
                    )
                    MtStorageRow(
                        title = stringResource(R.string.drawer_internal_storage),
                        subtitle = internalVol?.let {
                            StorageStats.formatUsedAvail(it.used, it.avail)
                        } ?: "\u2014",
                        ratio = internalVol?.ratio ?: 0f,
                        circleLabel = "I",
                        onClick = onNavigateInternal,
                        sc = sc
                    )
                }
            }

            Spacer(Modifier.height(8.dp))

            // ── 工具 ──
            SectionHeader(
                title = stringResource(R.string.drawer_section_tools),
                expanded = toolsOpen,
                onToggle = { toolsOpen = !toolsOpen },
                sc = sc
            )
            if (toolsOpen) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(sc.surface)
                ) {
                    MtToolRow(
                        title = stringResource(R.string.drawer_apk_extract),
                        glyph = "\u25A3",
                        onClick = onApkExtract,
                        sc = sc
                    )
                    MtToolRow(
                        title = stringResource(R.string.drawer_terminal),
                        glyph = ">",
                        onClick = onTerminal,
                        sc = sc
                    )
                    MtToolRow(
                        title = "dfm\u4E0B\u53D1",
                        glyph = "D",
                        onClick = onNavigateToDfm,
                        sc = sc
                    )
                    MtToolRow(
                        title = "\u6700\u65B0\u53D1\u5E03\u5730\u5740",
                        glyph = "\uD83D\uDD17",
                        onClick = {
                            val intent = android.content.Intent(
                                android.content.Intent.ACTION_VIEW,
                                android.net.Uri.parse("https://github.com/wn1209506632/HamburgerTerminal")
                            )
                            try {
                                context.startActivity(intent)
                            } catch (e: Exception) {
                                android.widget.Toast.makeText(
                                    context,
                                    "\u65E0\u6CD5\u6253\u5F00\u94FE\u63A5",
                                    android.widget.Toast.LENGTH_SHORT
                                ).show()
                            }
                        },
                        sc = sc
                    )
                    MtToolRow(
                        title = "\u52A0\u5165QQ\u7FA4\u804A",
                        glyph = "\uD83D\uDCAC",
                        onClick = {
                            val intent = android.content.Intent(
                                android.content.Intent.ACTION_VIEW,
                                android.net.Uri.parse("https://qun.qq.com/universal-share/share?ac=1&authKey=T9UJtDnspq6p44MX1MlmwU0qpUD4bU3RKHCiJkTnbGhDX0KtMvU57uz3Rp41yExy&busi_data=eyJncm91cENvZGUiOiIxMDcyMTc5MTAzIiwidG9rZW4iOiJmb2QwSEwwbHBEaitVa3BTM2RqbTRneVoxeUMxSzJRd0M2VkREcElWMUJ3MWIxUHFPaHBlYW01ejV6anRaMlNOIiwidWluIjoiMTIwOTUwNjYzMiJ9&data=4jpd0xV_AcBstVSA-GHhFSnjjFL1HqC9-oE1RaBPfLbikEvNBWFdIEO580jxemIihn3XFuG_gnGzSms-8KqdtQ&svctype=4&tempid=h5_group_info")
                            )
                            try {
                                context.startActivity(intent)
                            } catch (e: Exception) {
                                android.widget.Toast.makeText(
                                    context,
                                    "\u65E0\u6CD5\u6253\u5F00\u94FE\u63A5",
                                    android.widget.Toast.LENGTH_SHORT
                                ).show()
                            }
                        },
                        sc = sc
                    )
                }
            }

            // 底部说明
            Spacer(Modifier.weight(1f))
            Text(
                text = "by zukiol",
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 16.dp),
                color = sc.footerText,
                fontSize = 12.sp,
                textAlign = TextAlign.Center
            )
        }
    }
}

// ── 分区标题 ────────────────────────────────────────────────────

@Composable
private fun SectionHeader(
    title: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    sc: SidebarColors
) {
    val rotation by animateFloatAsState(if (expanded) 90f else 0f, label = "sectionChevron")
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .clickable(onClick = onToggle)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // accent 竖条
        Box(
            modifier = Modifier
                .width(4.dp)
                .height(18.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(if (expanded) sc.accent else Color.Transparent)
        )
        Text(
            text = title,
            color = sc.titleText,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.weight(1f)
        )
        Icon(
            imageVector = Icons.Default.KeyboardArrowDown,
            contentDescription = null,
            tint = sc.subtitleText,
            modifier = Modifier
                .size(18.dp)
                .rotate(rotation - 90f)
        )
    }
}

// ── 存储行 ──────────────────────────────────────────────────────

@Composable
private fun MtStorageRow(
    title: String,
    subtitle: String,
    ratio: Float,
    circleLabel: String,
    onClick: () -> Unit,
    sc: SidebarColors
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(if (isPressed) sc.rowHover else Color.Transparent)
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(sc.iconCircleBg),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = circleLabel,
                color = sc.accent,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(title, color = sc.titleText, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(6.dp))
            SidebarProgressBar(fraction = ratio.coerceIn(0f, 1f), sc = sc)
            Spacer(Modifier.height(4.dp))
            Text(subtitle, color = sc.subtitleText, fontSize = 11.sp)
        }
    }
}

// ── 工具行 ──────────────────────────────────────────────────────

@Composable
private fun MtToolRow(
    title: String,
    glyph: String,
    onClick: () -> Unit,
    sc: SidebarColors
) {
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(if (isPressed) sc.rowHover else Color.Transparent)
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(sc.iconCircleBg),
            contentAlignment = Alignment.Center
        ) {
            Text(text = glyph, color = sc.accent, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        }
        Text(
            title,
            modifier = Modifier.padding(start = 12.dp),
            color = sc.titleText,
            fontSize = 14.sp
        )
    }
}

// ── 自定义进度条 ────────────────────────────────────────────────

@Composable
private fun SidebarProgressBar(
    fraction: Float,
    sc: SidebarColors,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(4.dp)
            .clip(RoundedCornerShape(2.dp))
            .background(sc.progressTrack)
    ) {
        Box(
            modifier = Modifier
                .fillMaxHeight()
                .fillMaxWidth(fraction)
                .clip(RoundedCornerShape(2.dp))
                .background(sc.progressFill)
        )
    }
}
