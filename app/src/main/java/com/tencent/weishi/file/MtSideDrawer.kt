package com.tencent.weishi.file

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tencent.weishi.R
import com.tencent.weishi.prefs.AppSettings
import com.tencent.weishi.ui.theme.MtFolderAccent
import com.tencent.weishi.ui.theme.MtLightBackground
import com.tencent.weishi.ui.theme.MtLightSecondary
import com.tencent.weishi.ui.theme.MtTextPrimary
import com.tencent.weishi.ui.theme.MtTextSecondary
import com.tencent.weishi.ui.theme.MtTopBar
import androidx.core.graphics.drawable.toBitmap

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
    val headerBg = MtTopBar
    val listBg = MtLightBackground
    val titleOnDark = MtTextPrimary
    val subOnDark = MtTextSecondary
    val titleOnLight = Color(0xFF1A1A1A)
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
            .background(listBg)
            .verticalScroll(rememberScrollState())
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(headerBg)
                .padding(horizontal = 12.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (appIcon != null) {
                Image(
                    bitmap = appIcon,
                    contentDescription = null,
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape),
                    contentScale = ContentScale.Crop
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(MtFolderAccent),
                    contentAlignment = Alignment.Center
                ) {
                    Text("App", color = Color.White, fontSize = 11.sp)
                }
            }
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text(
                    stringResource(R.string.app_name),
                    color = titleOnDark,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Medium
                )
            }
            IconButton(onClick = {
                onDarkThemeChange(!darkTheme)
                settings.useDarkTheme = !darkTheme
            }) {
                Text("☾", color = titleOnDark, fontSize = 20.sp)
            }
            Box {
                IconButton(onClick = { menuOpen = true }) {
                    Icon(Icons.Default.MoreVert, contentDescription = null, tint = titleOnDark)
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
        Column(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
            SectionHeader(
                title = stringResource(R.string.drawer_section_local),
                expanded = localOpen,
                onToggle = { localOpen = !localOpen },
                titleColor = titleOnLight
            )
            if (localOpen) {
                MtStorageRow(
                    title = stringResource(R.string.drawer_root),
                    subtitle = rootVol?.let {
                        StorageStats.formatUsedAvail(it.used, it.avail)
                    } ?: "—",
                    ratio = rootVol?.ratio ?: 0f,
                    circleLabel = "R",
                    onClick = onNavigateRoot
                )
                MtStorageRow(
                    title = stringResource(R.string.drawer_internal_storage),
                    subtitle = internalVol?.let {
                        StorageStats.formatUsedAvail(it.used, it.avail)
                    } ?: "—",
                    ratio = internalVol?.ratio ?: 0f,
                    circleLabel = "I",
                    onClick = onNavigateInternal
                )
            }
            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            SectionHeader(
                title = stringResource(R.string.drawer_section_tools),
                expanded = toolsOpen,
                onToggle = { toolsOpen = !toolsOpen },
                titleColor = titleOnLight
            )
            if (toolsOpen) {
                MtToolRow(
                    title = stringResource(R.string.drawer_apk_extract),
                    glyph = "▣",
                    onClick = onApkExtract
                )
                MtToolRow(
                    title = stringResource(R.string.drawer_terminal),
                    glyph = ">",
                    onClick = onTerminal
                )
                MtToolRow(
                    title = "dfm下发",
                    glyph = "D",
                    onClick = onNavigateToDfm
                )
                MtToolRow(
                    title = "最新发布地址",
                    glyph = "🔗",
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
                                "无法打开链接",
                                android.widget.Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                )
                MtToolRow(
                    title = "联系作者",
                    glyph = "✉",
                    onClick = {
                        val intent = android.content.Intent(
                            android.content.Intent.ACTION_VIEW,
                            android.net.Uri.parse("https://qm.qq.com/q/kjBy9seKWI")
                        )
                        try {
                            context.startActivity(intent)
                        } catch (e: Exception) {
                            android.widget.Toast.makeText(
                                context,
                                "无法打开链接",
                                android.widget.Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                )
            }
            // 底部说明
            Spacer(Modifier.weight(1f))
            Text(
                text = "by zukiol",
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 16.dp),
                color = MtLightSecondary,
                fontSize = 12.sp,
                textAlign = TextAlign.Center
            )
        }
    }
}

@Composable
private fun SectionHeader(
    title: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    titleColor: Color
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onToggle)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, color = titleColor, fontSize = 14.sp, fontWeight = FontWeight.Medium)
        Icon(
            imageVector = if (expanded) Icons.Default.KeyboardArrowUp else Icons.Default.KeyboardArrowDown,
            contentDescription = null,
            tint = MtLightSecondary,
            modifier = Modifier.size(22.dp)
        )
    }
}

@Composable
private fun MtStorageRow(
    title: String,
    subtitle: String,
    ratio: Float,
    circleLabel: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(44.dp)
                .clip(CircleShape)
                .background(Color(0xFF3A3A3A)),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = circleLabel,
                color = Color.White,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium
            )
        }
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(title, color = Color(0xFF1A1A1A), fontSize = 15.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(6.dp))
            LinearProgressIndicator(
                progress = { ratio.coerceIn(0f, 1f) },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(3.dp),
                color = MtFolderAccent,
                trackColor = Color(0xFFE0E0E0),
            )
            Spacer(Modifier.height(4.dp))
            Text(subtitle, color = MtLightSecondary, fontSize = 11.sp)
        }
    }
}

@Composable
private fun MtToolRow(
    title: String,
    glyph: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(44.dp)
                .clip(CircleShape)
                .background(Color(0xFF3A3A3A)),
            contentAlignment = Alignment.Center
        ) {
            Text(text = glyph, color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.Medium)
        }
        Text(
            title,
            modifier = Modifier.padding(start = 12.dp),
            color = Color(0xFF1A1A1A),
            fontSize = 15.sp
        )
    }
}
