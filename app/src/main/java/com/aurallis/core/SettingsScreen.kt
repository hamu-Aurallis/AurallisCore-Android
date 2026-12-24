package com.aurallis.core

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

enum class SettingsPage(val title: String) {
    ROOT("設定"),
    LIBRARY("ライブラリ"),
    USB_DAC("出力と USB DAC"),
    VOLUME_SAFETY("音量と保護"),
    UPNP("UPnP レンダラー"),
    DISPLAY("表示と操作"),
    DIAGNOSTICS("診断・ログ出力"),
    ABOUT("アプリ情報・アップデート")
}

// =========================================================================
// Clean Monochrome Vector Icons (Zero OS Color Emojis)
// =========================================================================

@Composable
fun SettingsGearIcon(
    color: Color = AurallisColors.TextSecondary,
    modifier: Modifier = Modifier.size(20.dp)
) {
    Canvas(modifier = modifier) {
        val cx = size.width / 2f
        val cy = size.height / 2f
        val rOuter = size.minDimension * 0.42f
        val rInner = size.minDimension * 0.30f
        val rHole = size.minDimension * 0.14f
        val stroke = size.minDimension * 0.085f
        for (i in 0 until 8) {
            val a = (i * PI / 4.0)
            val x1 = cx + (rInner * cos(a)).toFloat()
            val y1 = cy + (rInner * sin(a)).toFloat()
            val x2 = cx + (rOuter * cos(a)).toFloat()
            val y2 = cy + (rOuter * sin(a)).toFloat()
            drawLine(color, Offset(x1, y1), Offset(x2, y2), strokeWidth = stroke, cap = StrokeCap.Round)
        }
        drawCircle(color = color, radius = rInner, center = Offset(cx, cy), style = Stroke(width = stroke))
        drawCircle(color = color, radius = rHole, center = Offset(cx, cy), style = Stroke(width = stroke))
    }
}

@Composable
fun BackArrowIcon(
    color: Color = AurallisColors.TextPrimary,
    modifier: Modifier = Modifier.size(20.dp)
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val stroke = size.minDimension * 0.095f
        val path = Path().apply {
            moveTo(w * 0.52f, h * 0.22f)
            lineTo(w * 0.22f, h * 0.50f)
            lineTo(w * 0.52f, h * 0.78f)
        }
        drawPath(path, color, style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
        drawLine(color, Offset(w * 0.25f, h * 0.50f), Offset(w * 0.80f, h * 0.50f), strokeWidth = stroke, cap = StrokeCap.Round)
    }
}

@Composable
fun ChevronRightIcon(
    color: Color = AurallisColors.TextMuted,
    modifier: Modifier = Modifier.size(16.dp)
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val stroke = size.minDimension * 0.11f
        val path = Path().apply {
            moveTo(w * 0.36f, h * 0.22f)
            lineTo(w * 0.66f, h * 0.50f)
            lineTo(w * 0.36f, h * 0.78f)
        }
        drawPath(path, color, style = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

@Composable
private fun NavVectorIcon(
    kind: String,
    color: Color,
    modifier: Modifier = Modifier.size(20.dp)
) {
    if (kind == "gear") {
        SettingsGearIcon(color = color, modifier = modifier)
        return
    }
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val s = size.minDimension * 0.085f
        val st = Stroke(width = s, cap = StrokeCap.Round, join = StrokeJoin.Round)
        when (kind) {
            "folder" -> {
                val p = Path().apply {
                    moveTo(w * 0.14f, h * 0.24f)
                    lineTo(w * 0.42f, h * 0.24f)
                    lineTo(w * 0.52f, h * 0.34f)
                    lineTo(w * 0.86f, h * 0.34f)
                    lineTo(w * 0.86f, h * 0.78f)
                    lineTo(w * 0.14f, h * 0.78f)
                    close()
                }
                drawPath(p, color, style = st)
            }
            "playlist" -> {
                drawLine(color, Offset(w * 0.18f, h * 0.28f), Offset(w * 0.72f, h * 0.28f), strokeWidth = s, cap = StrokeCap.Round)
                drawLine(color, Offset(w * 0.18f, h * 0.50f), Offset(w * 0.72f, h * 0.50f), strokeWidth = s, cap = StrokeCap.Round)
                drawLine(color, Offset(w * 0.18f, h * 0.72f), Offset(w * 0.52f, h * 0.72f), strokeWidth = s, cap = StrokeCap.Round)
                drawLine(color, Offset(w * 0.72f, h * 0.58f), Offset(w * 0.72f, h * 0.84f), strokeWidth = s, cap = StrokeCap.Round)
                drawLine(color, Offset(w * 0.59f, h * 0.71f), Offset(w * 0.85f, h * 0.71f), strokeWidth = s, cap = StrokeCap.Round)
            }
            "home" -> {
                val p = Path().apply {
                    moveTo(w * 0.16f, h * 0.48f)
                    lineTo(w * 0.50f, h * 0.18f)
                    lineTo(w * 0.84f, h * 0.48f)
                }
                drawPath(p, color, style = st)
                drawRoundRect(
                    color = color,
                    topLeft = Offset(w * 0.24f, h * 0.46f),
                    size = Size(w * 0.52f, h * 0.36f),
                    cornerRadius = CornerRadius(w * 0.06f),
                    style = st
                )
            }
            "eq" -> {
                val xs = listOf(0.24f, 0.50f, 0.76f)
                val ys = listOf(0.38f, 0.64f, 0.32f)
                xs.forEachIndexed { idx, xf ->
                    val x = w * xf
                    drawLine(color, Offset(x, h * 0.18f), Offset(x, h * 0.82f), strokeWidth = s, cap = StrokeCap.Round)
                    drawCircle(AurallisColors.BgChassis, radius = w * 0.09f, center = Offset(x, h * ys[idx]))
                    drawCircle(color, radius = w * 0.085f, center = Offset(x, h * ys[idx]), style = st)
                }
            }
            "library" -> {
                drawLine(color, Offset(w * 0.22f, h * 0.20f), Offset(w * 0.22f, h * 0.80f), strokeWidth = s, cap = StrokeCap.Round)
                drawLine(color, Offset(w * 0.44f, h * 0.20f), Offset(w * 0.44f, h * 0.80f), strokeWidth = s, cap = StrokeCap.Round)
                drawLine(color, Offset(w * 0.64f, h * 0.22f), Offset(w * 0.80f, h * 0.80f), strokeWidth = s, cap = StrokeCap.Round)
            }
            "album" -> {
                drawRoundRect(color, Offset(w * 0.16f, h * 0.18f), Size(w * 0.68f, h * 0.64f), CornerRadius(w * 0.09f), style = st)
                drawCircle(color, radius = w * 0.14f, center = Offset(w * 0.50f, h * 0.50f), style = st)
            }
            "artist" -> {
                drawCircle(color, radius = w * 0.16f, center = Offset(w * 0.50f, h * 0.33f), style = st)
                val arc = Path().apply {
                    moveTo(w * 0.22f, h * 0.82f)
                    cubicTo(w * 0.22f, h * 0.58f, w * 0.78f, h * 0.58f, w * 0.78f, h * 0.82f)
                }
                drawPath(arc, color, style = st)
            }
            "song" -> {
                drawLine(color, Offset(w * 0.38f, h * 0.70f), Offset(w * 0.38f, h * 0.24f), strokeWidth = s, cap = StrokeCap.Round)
                drawLine(color, Offset(w * 0.74f, h * 0.62f), Offset(w * 0.74f, h * 0.18f), strokeWidth = s, cap = StrokeCap.Round)
                drawLine(color, Offset(w * 0.38f, h * 0.24f), Offset(w * 0.74f, h * 0.18f), strokeWidth = s, cap = StrokeCap.Round)
                drawCircle(color, radius = w * 0.11f, center = Offset(w * 0.29f, h * 0.72f), style = st)
                drawCircle(color, radius = w * 0.11f, center = Offset(w * 0.65f, h * 0.64f), style = st)
            }
            "dac" -> {
                drawRoundRect(color, Offset(w * 0.22f, h * 0.20f), Size(w * 0.56f, h * 0.44f), CornerRadius(w * 0.10f), style = st)
                drawLine(color, Offset(w * 0.40f, h * 0.64f), Offset(w * 0.40f, h * 0.84f), strokeWidth = s, cap = StrokeCap.Round)
                drawLine(color, Offset(w * 0.60f, h * 0.64f), Offset(w * 0.60f, h * 0.84f), strokeWidth = s, cap = StrokeCap.Round)
                drawCircle(color, radius = w * 0.07f, center = Offset(w * 0.50f, h * 0.42f))
            }
            "volume" -> {
                val p = Path().apply {
                    moveTo(w * 0.18f, h * 0.40f)
                    lineTo(w * 0.36f, h * 0.40f)
                    lineTo(w * 0.56f, h * 0.22f)
                    lineTo(w * 0.56f, h * 0.78f)
                    lineTo(w * 0.36f, h * 0.60f)
                    lineTo(w * 0.18f, h * 0.60f)
                    close()
                }
                drawPath(p, color, style = st)
                drawArc(color, -45f, 90f, false, Offset(w * 0.56f, h * 0.30f), Size(w * 0.24f, h * 0.40f), style = st)
            }
            "network" -> {
                drawArc(color, 210f, 120f, false, Offset(w * 0.16f, h * 0.22f), Size(w * 0.68f, h * 0.68f), style = st)
                drawArc(color, 210f, 120f, false, Offset(w * 0.30f, h * 0.38f), Size(w * 0.40f, h * 0.40f), style = st)
                drawCircle(color, radius = w * 0.06f, center = Offset(w * 0.50f, h * 0.74f))
            }
            "display" -> {
                drawRoundRect(color, Offset(w * 0.26f, h * 0.14f), Size(w * 0.48f, h * 0.72f), CornerRadius(w * 0.09f), style = st)
                drawLine(color, Offset(w * 0.42f, h * 0.74f), Offset(w * 0.58f, h * 0.74f), strokeWidth = s, cap = StrokeCap.Round)
            }
            "diag" -> {
                val p = Path().apply {
                    moveTo(w * 0.14f, h * 0.52f)
                    lineTo(w * 0.34f, h * 0.52f)
                    lineTo(w * 0.44f, h * 0.24f)
                    lineTo(w * 0.58f, h * 0.76f)
                    lineTo(w * 0.68f, h * 0.52f)
                    lineTo(w * 0.86f, h * 0.52f)
                }
                drawPath(p, color, style = st)
            }
            "info" -> {
                drawCircle(color, radius = w * 0.36f, center = Offset(w * 0.50f, h * 0.50f), style = st)
                drawLine(color, Offset(w * 0.50f, h * 0.46f), Offset(w * 0.50f, h * 0.68f), strokeWidth = s, cap = StrokeCap.Round)
                drawCircle(color, radius = w * 0.045f, center = Offset(w * 0.50f, h * 0.33f))
            }
            "search" -> {
                drawCircle(color, radius = w * 0.26f, center = Offset(w * 0.44f, h * 0.44f), style = st)
                drawLine(color, Offset(w * 0.63f, h * 0.63f), Offset(w * 0.82f, h * 0.82f), strokeWidth = s, cap = StrokeCap.Round)
            }
            "exit" -> {
                val p = Path().apply {
                    moveTo(w * 0.52f, h * 0.20f)
                    lineTo(w * 0.22f, h * 0.20f)
                    lineTo(w * 0.22f, h * 0.80f)
                    lineTo(w * 0.52f, h * 0.80f)
                }
                drawPath(p, color, style = st)
                drawLine(color, Offset(w * 0.44f, h * 0.50f), Offset(w * 0.80f, h * 0.50f), strokeWidth = s, cap = StrokeCap.Round)
                val arrow = Path().apply {
                    moveTo(w * 0.66f, h * 0.36f)
                    lineTo(w * 0.80f, h * 0.50f)
                    lineTo(w * 0.66f, h * 0.64f)
                }
                drawPath(arrow, color, style = st)
            }
            "nas" -> {
                drawRoundRect(color, Offset(w * 0.18f, h * 0.20f), Size(w * 0.64f, h * 0.24f), CornerRadius(w * 0.06f), style = st)
                drawRoundRect(color, Offset(w * 0.18f, h * 0.56f), Size(w * 0.64f, h * 0.24f), CornerRadius(w * 0.06f), style = st)
                drawCircle(color, radius = w * 0.04f, center = Offset(w * 0.30f, h * 0.32f))
                drawCircle(color, radius = w * 0.04f, center = Offset(w * 0.30f, h * 0.68f))
            }
            "file" -> {
                val p = Path().apply {
                    moveTo(w * 0.26f, h * 0.16f)
                    lineTo(w * 0.58f, h * 0.16f)
                    lineTo(w * 0.74f, h * 0.32f)
                    lineTo(w * 0.74f, h * 0.84f)
                    lineTo(w * 0.26f, h * 0.84f)
                    close()
                }
                drawPath(p, color, style = st)
            }
            "battery" -> {
                // Crisp monochrome horizontal battery icon (body + positive terminal + charge bars)
                drawRoundRect(
                    color = color,
                    topLeft = Offset(w * 0.12f, h * 0.28f),
                    size = Size(w * 0.68f, h * 0.44f),
                    cornerRadius = CornerRadius(w * 0.08f),
                    style = st
                )
                drawRoundRect(
                    color = color,
                    topLeft = Offset(w * 0.82f, h * 0.40f),
                    size = Size(w * 0.08f, h * 0.20f),
                    cornerRadius = CornerRadius(w * 0.03f)
                )
                drawRoundRect(
                    color = color,
                    topLeft = Offset(w * 0.21f, h * 0.38f),
                    size = Size(w * 0.16f, h * 0.24f),
                    cornerRadius = CornerRadius(w * 0.03f)
                )
                drawRoundRect(
                    color = color,
                    topLeft = Offset(w * 0.43f, h * 0.38f),
                    size = Size(w * 0.16f, h * 0.24f),
                    cornerRadius = CornerRadius(w * 0.03f)
                )
            }
        }
    }
}

// =========================================================================
// Aurallis Core Compact Command Drawer (6 Focused Actions, Hardware-Deck Style)
// =========================================================================

@Composable
fun AurallisNavigationDrawer(
    uiState: PlaybackUiState,
    settings: DspSettings,
    activeLibraryView: LibraryView,
    isPlayerTabActive: Boolean,
    onSelectLibraryView: (LibraryView) -> Unit,
    onOpenSettings: (SettingsPage) -> Unit,
    onExitApp: () -> Unit,
    onCloseDrawer: () -> Unit
) {
    val context = LocalContext.current
    val versionName = remember(context) { GitHubUpdater.currentVersionName(context) }
    val updateState by GitHubUpdater.state.collectAsState()
    val usbReady = uiState.usbDacName != null && uiState.usbPermissionGranted
    val librarySummary = remember(uiState.tracks.size, uiState.localFolders.size, uiState.smbServers.size) {
        val sources = uiState.localFolders.size + uiState.smbServers.size
        if (uiState.tracks.isNotEmpty()) "${uiState.tracks.size}曲 • ソース $sources" else "フォルダ / NAS 管理"
    }

    ModalDrawerSheet(
        drawerContainerColor = AurallisColors.BgChassis,
        drawerContentColor = AurallisColors.TextPrimary,
        windowInsets = WindowInsets(0, 0, 0, 0),
        modifier = Modifier.widthIn(min = 270.dp, max = 304.dp)
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            AurallisBackdrop(modifier = Modifier.fillMaxSize())
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
            ) {
                // Compact Aurallis Hardware-Console Header Strip (with quick Light/Dark pill)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(AurallisColors.BgHeader)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(
                            modifier = Modifier
                                .size(7.5.dp)
                                .clip(CircleShape)
                                .background(if (uiState.isPlaying) AurallisColors.Emerald else AurallisColors.Gold)
                        )
                        Text(
                            text = "Aurallis Core",
                            color = AurallisColors.TextPrimary,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = 0.4.sp
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (settings.lightMode) AurallisColors.GoldDarkBg else AurallisColors.BgControl)
                                .border(
                                    0.75.dp,
                                    if (settings.lightMode) AurallisColors.Gold else AurallisColors.BorderControl,
                                    RoundedCornerShape(10.dp)
                                )
                                .clickable { AudioPlaybackEngine.updateLightMode(!settings.lightMode) }
                                .padding(horizontal = 8.dp, vertical = 3.dp)
                        ) {
                            Text(
                                text = if (settings.lightMode) "ライト" else "ダーク",
                                color = if (settings.lightMode) AurallisColors.GoldBright else AurallisColors.TextSecondary,
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                        Text(
                            text = "v$versionName",
                            color = AurallisColors.Gold,
                            fontSize = 10.5.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }
            HorizontalDivider(color = AurallisColors.GoldDim.copy(alpha = 0.45f), thickness = 1.dp)

            // Main Function Deck (Comfortable breathing room with subtle section labels)
            // Note: Keep the drawer open underneath SettingsOverlayScreen so returning from any
            // settings sub-page brings the user straight back to the menu instead of closing it.
            Column(
                modifier = Modifier
                    .weight(1f)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = "Aurallis Core Player",
                    color = AurallisColors.TextMuted.copy(alpha = 0.85f),
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.Medium,
                    letterSpacing = 0.5.sp,
                    modifier = Modifier.padding(start = 4.dp, bottom = 2.dp)
                )

                // Revived 5 Library Views
                val libraryItems = listOf(
                    Triple(LibraryView.ALBUMS, "album", "アルバム"),
                    Triple(LibraryView.ARTISTS, "artist", "アーティスト"),
                    Triple(LibraryView.SONGS, "song", "曲"),
                    Triple(LibraryView.FOLDERS, "folder", "フォルダ"),
                    Triple(LibraryView.PLAYLISTS, "playlist", "プレイリスト")
                )
                libraryItems.forEach { (view, iconKind, label) ->
                    val selected = isPlayerTabActive && activeLibraryView == view
                    DrawerDeckItem(
                        iconKind = iconKind,
                        label = label,
                        highlighted = selected,
                        compact = true,
                        showChevron = false,
                        onClick = {
                            onSelectLibraryView(view)
                            onCloseDrawer()
                        }
                    )
                }

                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "かんたん設定",
                    color = AurallisColors.TextMuted.copy(alpha = 0.85f),
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.Medium,
                    letterSpacing = 0.5.sp,
                    modifier = Modifier.padding(start = 4.dp, bottom = 2.dp)
                )

                DrawerDeckItem(
                    iconKind = "dac",
                    label = "出力先",
                    badgeText = uiState.usbDacName ?: if (uiState.fiioDapCapabilities.dsdNativeSupported) "FiiO DSD" else "内蔵出力",
                    badgeAccent = if (usbReady || (uiState.usbDacName == null && uiState.fiioDapCapabilities.dsdNativeSupported)) AurallisColors.Emerald else AurallisColors.TextMuted,
                    compact = true,
                    onClick = { onOpenSettings(SettingsPage.USB_DAC) }
                )
                DrawerDeckItem(
                    iconKind = "library",
                    label = "ライブラリ管理",
                    badgeText = librarySummary,
                    badgeAccent = AurallisColors.TextMuted,
                    compact = true,
                    onClick = { onOpenSettings(SettingsPage.LIBRARY) }
                )
                DrawerDeckItem(
                    iconKind = "network",
                    label = "UPnP レンダラー",
                    badgeText = if (uiState.upnpEnabled) "稼働中" else "停止中",
                    badgeAccent = if (uiState.upnpEnabled) AurallisColors.IceBlue else AurallisColors.TextMuted,
                    compact = true,
                    onClick = { onOpenSettings(SettingsPage.UPNP) }
                )
                DrawerDeckItem(
                    iconKind = "diag",
                    label = "診断・ログ出力",
                    compact = true,
                    onClick = { onOpenSettings(SettingsPage.DIAGNOSTICS) }
                )
            }

            // Bottom Docked Section: App Info -> Settings -> Exit
            HorizontalDivider(color = AurallisColors.BorderSubtle.copy(alpha = 0.7f))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                val rel = updateState.availableRelease
                DrawerDeckItem(
                    iconKind = "info",
                    label = "アプリ情報・アップデート",
                    badgeText = rel?.let { "新バージョン ${it.tagName} あり" },
                    badgeAccent = AurallisColors.GoldBright,
                    compact = true,
                    onClick = { onOpenSettings(SettingsPage.ABOUT) }
                )
                DrawerDeckItem(
                    iconKind = "gear",
                    label = "設定",
                    highlighted = true,
                    compact = true,
                    onClick = { onOpenSettings(SettingsPage.ROOT) }
                )
                DrawerDeckItem(
                    iconKind = "exit",
                    label = "終了",
                    danger = true,
                    compact = true,
                    onClick = {
                        onCloseDrawer()
                        onExitApp()
                    }
                )
            }
            }
        }
    }
}

@Composable
private fun DrawerDeckItem(
    iconKind: String,
    label: String,
    badgeText: String? = null,
    badgeAccent: Color = AurallisColors.TextMuted,
    highlighted: Boolean = false,
    danger: Boolean = false,
    compact: Boolean = false,
    showChevron: Boolean = true,
    onClick: () -> Unit
) {
    val borderCol = when {
        highlighted -> AurallisColors.GoldDim
        else -> AurallisColors.BorderSubtle
    }
    val bgCol = when {
        highlighted -> AurallisColors.GoldDarkBg.copy(alpha = 0.65f)
        else -> AurallisColors.BgCard
    }
    val iconCol = when {
        danger -> AurallisColors.DangerRed.copy(alpha = 0.85f)
        highlighted -> AurallisColors.GoldBright
        else -> AurallisColors.Gold
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = if (compact) 43.dp else 48.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(bgCol)
            .border(0.75.dp, borderCol, RoundedCornerShape(10.dp))
            .clickable { onClick() }
            .padding(horizontal = 11.dp, vertical = if (compact) 8.dp else 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(if (compact) 27.dp else 29.dp)
                .clip(RoundedCornerShape(7.dp))
                .background(AurallisColors.BgOled)
                .border(0.5.dp, AurallisColors.BorderControl, RoundedCornerShape(7.dp)),
            contentAlignment = Alignment.Center
        ) {
            NavVectorIcon(kind = iconKind, color = iconCol, modifier = Modifier.size(if (compact) 15.dp else 16.dp))
        }
        Spacer(modifier = Modifier.width(11.dp))
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = label,
                color = if (danger) AurallisColors.DangerRed else if (highlighted) AurallisColors.GoldBright else AurallisColors.TextPrimary,
                fontSize = if (compact) 13.sp else 13.5.sp,
                fontWeight = if (highlighted) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
            )
            if (!badgeText.isNullOrBlank()) {
                Spacer(modifier = Modifier.width(6.dp))
                Text(
                    text = badgeText,
                    color = badgeAccent,
                    fontSize = 10.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (!danger && showChevron) {
            Spacer(modifier = Modifier.width(4.dp))
            ChevronRightIcon(color = if (highlighted) AurallisColors.Gold else AurallisColors.TextMuted)
        }
    }
}

// =========================================================================
// Dedicated Full-Screen Settings Hub & Sub-Pages (Aurallis Core Style)
// =========================================================================

@Composable
fun SettingsOverlayScreen(
    initialPage: SettingsPage,
    uiState: PlaybackUiState,
    settings: DspSettings,
    onDismiss: () -> Unit,
    onScanLibrary: () -> Unit,
    onPickFolder: () -> Unit,
    onPickFile: () -> Unit,
    onOpenSmb: () -> Unit
) {
    var currentPage by remember(initialPage) { mutableStateOf(initialPage) }
    var searchQuery by remember { mutableStateOf("") }
    // Hoisted scroll state so returning from any sub-page restores exact scroll position!
    val rootScrollState = rememberScrollState()

    BackHandler(enabled = true) {
        if (currentPage != SettingsPage.ROOT && initialPage == SettingsPage.ROOT) {
            currentPage = SettingsPage.ROOT
        } else {
            onDismiss()
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        AurallisBackdrop(modifier = Modifier.fillMaxSize())
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
        // Aurallis Header Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(AurallisColors.BgHeader)
                .height(54.dp)
                .padding(horizontal = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(AurallisColors.BgControl)
                    .border(0.75.dp, AurallisColors.BorderSubtle, RoundedCornerShape(10.dp))
                    .clickable {
                        if (currentPage != SettingsPage.ROOT && initialPage == SettingsPage.ROOT) {
                            currentPage = SettingsPage.ROOT
                        } else {
                            onDismiss()
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                BackArrowIcon(color = AurallisColors.GoldBright, modifier = Modifier.size(19.dp))
            }
            Spacer(modifier = Modifier.width(12.dp))
            Text(
                text = currentPage.title,
                color = AurallisColors.TextPrimary,
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 0.3.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        HorizontalDivider(color = AurallisColors.GoldDim.copy(alpha = 0.45f), thickness = 1.dp)

        when (currentPage) {
            SettingsPage.ROOT -> SettingsRootList(
                uiState = uiState,
                settings = settings,
                scrollState = rootScrollState,
                searchQuery = searchQuery,
                onSearchChange = { searchQuery = it },
                onNavigate = { currentPage = it },
                onPickFile = onPickFile,
                onOpenSmb = onOpenSmb
            )
            SettingsPage.LIBRARY -> SettingsLibraryPage(
                uiState = uiState,
                onScanLibrary = onScanLibrary,
                onPickFolder = onPickFolder,
                onPickFile = onPickFile,
                onOpenSmb = onOpenSmb
            )
            SettingsPage.USB_DAC -> SettingsUsbDacPage(
                uiState = uiState,
                settings = settings
            )
            SettingsPage.VOLUME_SAFETY -> SettingsVolumeSafetyPage(
                settings = settings
            )
            SettingsPage.UPNP -> SettingsUpnpPage(
                uiState = uiState
            )
            SettingsPage.DISPLAY -> SettingsDisplayPage(
                settings = settings
            )
            SettingsPage.DIAGNOSTICS -> SettingsDiagnosticsPage(
                uiState = uiState
            )
            SettingsPage.ABOUT -> SettingsAboutPage()
        }
        }
    }
}

@Composable
private fun SettingsRootList(
    uiState: PlaybackUiState,
    settings: DspSettings,
    scrollState: androidx.compose.foundation.ScrollState,
    searchQuery: String,
    onSearchChange: (String) -> Unit,
    onNavigate: (SettingsPage) -> Unit,
    onPickFile: () -> Unit,
    onOpenSmb: () -> Unit
) {
    val context = LocalContext.current
    val versionName = remember(context) { GitHubUpdater.currentVersionName(context) }
    val updateState by GitHubUpdater.state.collectAsState()
    val q = searchQuery.trim().lowercase()
    fun matches(vararg terms: String): Boolean = q.isEmpty() || terms.any { it.lowercase().contains(q) }

    val enabledFolders = uiState.localFolders.count { it.enabled }
    val enabledSmb = uiState.smbServers.count { it.enabled }
    val librarySummary = buildList {
        if (enabledFolders > 0) add("${enabledFolders}フォルダ")
        if (uiState.mediaStoreEnabled) add("端末音源")
        if (enabledSmb > 0) add("NAS ${enabledSmb}件")
    }.ifEmpty { listOf("未設定") }.joinToString(" • ")

    val usbConnected = uiState.usbDacName != null
    val usbPermOk = usbConnected && uiState.usbPermissionGranted
    val fiioCaps = uiState.fiioDapCapabilities
    val dacTitle = uiState.usbDacName ?: if (fiioCaps.isFiioPlayer) fiioCaps.deviceDisplayLabel() else "内蔵オーディオ出力"
    val dacSummary = when {
        usbConnected && !uiState.usbPermissionGranted -> "USB DAC 検出 • アクセス許可が必要"
        usbPermOk && settings.useDirectUsbDriver -> "USB 直接出力 • ${settings.usbOverride.summaryText()}"
        usbConnected -> "標準 AudioTrack 出力"
        fiioCaps.dsdNativeSupported -> "FiiO Native DSD 対応 (最大 DSD${fiioCaps.effectiveMaxAppDsdRate})"
        else -> if (settings.useDirectUsbDriver) "USB DAC 未接続 • 独自ドライバ待機中" else "標準 AudioTrack 出力"
    }

    val volSummary = "上限 ${String.format("%.1f", settings.maxVolumeDb)} dB • 初回保護 ${
        if (settings.firstConnectSafetyVolumeEnabled) "${settings.firstConnectSafetyVolumeDb.toInt()} dB" else "OFF"
    } • SafeHeadroom ${if (settings.safeHeadroom) "ON" else "OFF"}"

    val upnpSummary = if (uiState.upnpEnabled) "稼働中 • ${uiState.upnpEndpoint.ifBlank { UpnpAvRenderer.FRIENDLY_NAME }}" else "停止中"
    val displaySummary = "${if (settings.lightMode) "ライト" else "ダーク"} • アルバム ${settings.albumGridColumns}列 • ロック画面 ${if (settings.lockScreenArtEnabled) "ON" else "OFF"}"
    val aboutSummary = if (updateState.availableRelease != null) {
        "v$versionName • 新版 ${updateState.availableRelease?.tagName} あり"
    } else {
        "v$versionName • GNU GPLv3"
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Search box (Aurallis OLED Recessed Input)
        OutlinedTextField(
            value = searchQuery,
            onValueChange = onSearchChange,
            singleLine = true,
            placeholder = { Text("設定項目を検索", color = AurallisColors.TextMuted, fontSize = 13.5.sp) },
            leadingIcon = { NavVectorIcon("search", AurallisColors.Gold, Modifier.size(18.dp)) },
            shape = RoundedCornerShape(10.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = AurallisColors.BgOled,
                unfocusedContainerColor = AurallisColors.BgOled,
                focusedBorderColor = AurallisColors.Gold,
                unfocusedBorderColor = AurallisColors.BorderControl,
                focusedTextColor = AurallisColors.TextPrimary,
                unfocusedTextColor = AurallisColors.TextPrimary
            ),
            modifier = Modifier.fillMaxWidth()
        )

        // Recessed OLED Active Output Status Deck
        if (matches("dac", "usb", "出力", "uac2", dacTitle)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(AurallisColors.BgOled)
                    .border(
                        1.dp,
                        when {
                            usbPermOk -> AurallisColors.EmeraldBorder
                            usbConnected -> AurallisColors.AmberBorder
                            else -> AurallisColors.GoldDim
                        },
                        RoundedCornerShape(12.dp)
                    )
                    .clickable { onNavigate(SettingsPage.USB_DAC) }
                    .padding(horizontal = 14.dp, vertical = 13.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(if (usbPermOk) AurallisColors.EmeraldBg else AurallisColors.GoldDarkBg)
                        .border(
                            0.75.dp,
                            if (usbPermOk) AurallisColors.EmeraldBorder else AurallisColors.GoldDim,
                            RoundedCornerShape(10.dp)
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    NavVectorIcon(
                        kind = "dac",
                        color = if (usbPermOk) AurallisColors.Emerald else AurallisColors.GoldBright,
                        modifier = Modifier.size(20.dp)
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = "現在の出力先",
                            color = AurallisColors.TextMuted,
                            fontSize = 10.5.sp
                        )
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(
                                    when {
                                        usbPermOk -> AurallisColors.Emerald
                                        usbConnected -> AurallisColors.Amber
                                        else -> AurallisColors.Gold
                                    }
                                )
                        )
                    }
                    Text(
                        text = dacTitle,
                        color = AurallisColors.TextPrimary,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = dacSummary,
                        color = when {
                            usbConnected && !uiState.usbPermissionGranted -> AurallisColors.Amber
                            usbPermOk -> AurallisColors.Emerald
                            else -> AurallisColors.TextSecondary
                        },
                        fontSize = 11.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                ChevronRightIcon(color = AurallisColors.Gold)
            }
        }

        // Section: ライブラリ
        val showLibFolder = matches("ライブラリ", "フォルダ", "端末", "スキャン")
        val showLibSmb = matches("nas", "smb", "ネットワーク", "サーバー")
        val showLibFile = matches("ファイル", "追加", "単体")
        if (showLibFolder || showLibSmb || showLibFile) {
            SettingsDeckGroup("ライブラリ") {
                var added = false
                if (showLibFolder) {
                    SettingsMenuItemRow(
                        iconKind = "library",
                        title = "ライブラリ管理",
                        subtitle = "$librarySummary（${uiState.tracks.size} 曲）",
                        onClick = { onNavigate(SettingsPage.LIBRARY) }
                    )
                    added = true
                }
                if (showLibSmb) {
                    if (added) SettingsDeckDivider()
                    SettingsMenuItemRow(
                        iconKind = "nas",
                        title = "NAS / SMB サーバー",
                        subtitle = if (uiState.smbServers.isEmpty()) "未登録" else "${uiState.smbServers.size}件登録（有効 ${enabledSmb}件）",
                        onClick = onOpenSmb
                    )
                    added = true
                }
                if (showLibFile) {
                    if (added) SettingsDeckDivider()
                    SettingsMenuItemRow(
                        iconKind = "file",
                        title = "単体ファイルを追加",
                        subtitle = "FLAC / WAV / DSF / DFF / M4A / MP3",
                        onClick = onPickFile
                    )
                }
            }
        }

        // Section: 出力・音量
        val showVol = matches("音量", "上限", "保護", "初回", "safeheadroom", "リミッター")
        val showDac = matches("dac", "usb", "alt", "dop", "dsd", "オーバーライド", "ドライバ", "出力")
        if (showVol || showDac) {
            SettingsDeckGroup("出力・音量") {
                var added = false
                if (showVol) {
                    SettingsMenuItemRow(
                        iconKind = "volume",
                        title = "音量と保護",
                        subtitle = volSummary,
                        onClick = { onNavigate(SettingsPage.VOLUME_SAFETY) }
                    )
                    added = true
                }
                if (showDac) {
                    if (added) SettingsDeckDivider()
                    SettingsMenuItemRow(
                        iconKind = "dac",
                        title = "USB DAC 詳細設定",
                        subtitle = if (uiState.usbDacQuirkName != null) "Quirk: ${uiState.usbDacQuirkName}" else settings.usbOverride.summaryText(),
                        onClick = { onNavigate(SettingsPage.USB_DAC) }
                    )
                }
            }
        }

        // Section: ネットワーク
        if (matches("upnp", "dlna", "レンダラー", "ネットワーク", "qobuz", "bubble")) {
            SettingsDeckGroup("ネットワーク") {
                SettingsMenuItemRow(
                    iconKind = "network",
                    title = "UPnP AV レンダラー",
                    subtitle = upnpSummary,
                    accentSubtitle = uiState.upnpEnabled,
                    onClick = { onNavigate(SettingsPage.UPNP) }
                )
            }
        }

        // Section: アプリ・システム
        val lifecycleOwner = LocalLifecycleOwner.current
        var batteryOptIgnored by remember(context) {
            mutableStateOf(
                try {
                    val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
                    pm.isIgnoringBatteryOptimizations(context.packageName)
                } catch (_: Throwable) {
                    false
                }
            )
        }
        DisposableEffect(lifecycleOwner, context) {
            val obs = LifecycleEventObserver { _, event ->
                if (event == Lifecycle.Event.ON_RESUME) {
                    batteryOptIgnored = try {
                        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
                        pm.isIgnoringBatteryOptimizations(context.packageName)
                    } catch (_: Throwable) {
                        false
                    }
                }
            }
            lifecycleOwner.lifecycle.addObserver(obs)
            onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
        }

        val showDisp = matches("表示", "アルバム", "列", "スワイプ", "操作", "ライト", "ダーク", "テーマ", "外観")
        val showBatt = matches("バッテリー", "最適化", "バックグラウンド", "スリープ", "途切れ", "省電力", "保護")
        val showDiag = matches("診断", "ログ", "テスト", "不具合", "出力")
        val showAbout = matches("アップデート", "更新", "booth", "about", "バージョン", "ライセンス", "アプリ情報")
        if (showDisp || showBatt || showDiag || showAbout) {
            SettingsDeckGroup("アプリ・システム") {
                var added = false
                if (showDisp) {
                    SettingsMenuItemRow(
                        iconKind = "display",
                        title = "表示と操作",
                        subtitle = displaySummary,
                        onClick = { onNavigate(SettingsPage.DISPLAY) }
                    )
                    added = true
                }
                if (showBatt) {
                    if (added) SettingsDeckDivider()
                    SettingsMenuItemRow(
                        iconKind = "battery",
                        title = "バッテリー最適化の除外",
                        subtitle = if (batteryOptIgnored) "設定済み（バックグラウンド保護）" else "未設定（タップして許可）",
                        accentSubtitle = batteryOptIgnored,
                        onClick = {
                            val pkgUri = Uri.parse("package:${context.packageName}")
                            val launched = try {
                                val intent = if (batteryOptIgnored) {
                                    Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                                } else {
                                    Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkgUri)
                                }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                context.startActivity(intent)
                                true
                            } catch (_: Throwable) {
                                false
                            }
                            if (!launched) {
                                try {
                                    context.startActivity(
                                        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, pkgUri)
                                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                    )
                                } catch (_: Throwable) {}
                            }
                        }
                    )
                    added = true
                }
                if (showDiag) {
                    if (added) SettingsDeckDivider()
                    SettingsMenuItemRow(
                        iconKind = "diag",
                        title = "診断・ログ出力",
                        subtitle = if (uiState.audioDiagReport != null) "前回の診断レポートあり" else "USB・DSP の状態確認とファイル保存",
                        onClick = { onNavigate(SettingsPage.DIAGNOSTICS) }
                    )
                    added = true
                }
                if (showAbout) {
                    if (added) SettingsDeckDivider()
                    SettingsMenuItemRow(
                        iconKind = "info",
                        title = "アプリ情報・アップデート",
                        subtitle = aboutSummary,
                        accentSubtitle = updateState.availableRelease != null,
                        onClick = { onNavigate(SettingsPage.ABOUT) }
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))
    }
}

@Composable
private fun SettingsDeckGroup(
    title: String,
    content: @Composable ColumnScope.() -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.padding(start = 4.dp, bottom = 6.dp)
        ) {
            Box(
                modifier = Modifier
                    .width(3.dp)
                    .height(11.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(AurallisColors.Gold)
            )
            Text(
                text = title,
                color = AurallisColors.Gold.copy(alpha = 0.9f),
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 0.4.sp
            )
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(AurallisColors.BgCard)
                .border(0.75.dp, AurallisColors.BorderSubtle, RoundedCornerShape(12.dp))
        ) {
            content()
        }
    }
}

@Composable
private fun SettingsDeckDivider() {
    HorizontalDivider(
        color = AurallisColors.BorderSubtle.copy(alpha = 0.65f),
        thickness = 0.75.dp,
        modifier = Modifier.padding(start = 58.dp, end = 14.dp)
    )
}

@Composable
private fun SettingsSectionHeader(title: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.padding(start = 18.dp, end = 18.dp, top = 16.dp, bottom = 6.dp)
    ) {
        Box(
            modifier = Modifier
                .width(3.dp)
                .height(11.dp)
                .clip(RoundedCornerShape(2.dp))
                .background(AurallisColors.Gold)
        )
        Text(
            text = title,
            color = AurallisColors.Gold.copy(alpha = 0.9f),
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.4.sp
        )
    }
}

@Composable
private fun SettingsMenuItemRow(
    iconKind: String,
    title: String,
    subtitle: String,
    accentSubtitle: Boolean = false,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 58.dp)
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(RoundedCornerShape(9.dp))
                .background(AurallisColors.BgControl)
                .border(0.5.dp, AurallisColors.BorderControl, RoundedCornerShape(9.dp)),
            contentAlignment = Alignment.Center
        ) {
            NavVectorIcon(
                kind = iconKind,
                color = if (accentSubtitle) AurallisColors.GoldBright else AurallisColors.Gold.copy(alpha = 0.85f),
                modifier = Modifier.size(18.dp)
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                color = AurallisColors.TextPrimary,
                fontSize = 14.5.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = subtitle,
                color = if (accentSubtitle) AurallisColors.GoldBright else AurallisColors.TextMuted,
                fontSize = 11.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        ChevronRightIcon(color = AurallisColors.TextMuted)
    }
}

@Composable
private fun SettingsToggleRow(
    title: String,
    subtitle: String? = null,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(horizontal = 18.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, color = AurallisColors.TextPrimary, fontSize = 14.5.sp)
            if (!subtitle.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(2.dp))
                Text(subtitle, color = AurallisColors.TextMuted, fontSize = 12.sp, lineHeight = 16.sp)
            }
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

// =========================================================================
// Sub-Pages
// =========================================================================

@Composable
private fun SettingsLibraryPage(
    uiState: PlaybackUiState,
    onScanLibrary: () -> Unit,
    onPickFolder: () -> Unit,
    onPickFile: () -> Unit,
    onOpenSmb: () -> Unit
) {
    val context = LocalContext.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(bottom = 24.dp)
    ) {
        SettingsSectionHeader("ローカルフォルダ")
        if (uiState.localFolders.isEmpty()) {
            Text(
                text = "フォルダが登録されていません",
                color = AurallisColors.TextMuted,
                fontSize = 13.sp,
                modifier = Modifier.padding(horizontal = 18.dp, vertical = 8.dp)
            )
        } else {
            uiState.localFolders.forEach { folder ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 18.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(
                        checked = folder.enabled,
                        onCheckedChange = { AudioPlaybackEngine.setLocalFolderEnabled(context, folder.id, it) }
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = folder.label,
                        color = AurallisColors.TextPrimary,
                        fontSize = 14.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(
                        onClick = { AudioPlaybackEngine.rescanLocalFolder(context, folder.id) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                    ) { Text("再読込", color = AurallisColors.Gold, fontSize = 12.sp) }
                    TextButton(
                        onClick = { AudioPlaybackEngine.removeLocalFolder(context, folder.id) },
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                    ) { Text("削除", color = AurallisColors.DangerRed, fontSize = 12.sp) }
                }
            }
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Button(
                onClick = onPickFolder,
                colors = ButtonDefaults.buttonColors(containerColor = AurallisColors.Gold, contentColor = AurallisColors.BgChassis),
                modifier = Modifier.weight(1f)
            ) { Text("フォルダを追加", fontSize = 13.sp, fontWeight = FontWeight.SemiBold) }
            OutlinedButton(
                onClick = onPickFile,
                modifier = Modifier.weight(1f)
            ) { Text("ファイル追加", color = AurallisColors.TextPrimary, fontSize = 13.sp) }
        }

        HorizontalDivider(color = AurallisColors.BorderSubtle.copy(alpha = 0.5f), modifier = Modifier.padding(vertical = 8.dp))
        SettingsSectionHeader("端末内メディアストア")
        SettingsToggleRow(
            title = "端末内ライブラリを含める",
            subtitle = "Android 標準メディアストアから音源を読み込みます",
            checked = uiState.mediaStoreEnabled,
            onCheckedChange = { enabled ->
                if (enabled) onScanLibrary() else AudioPlaybackEngine.setMediaStoreEnabled(context, false)
            }
        )
        if (uiState.mediaStoreEnabled) {
            TextButton(
                onClick = onScanLibrary,
                modifier = Modifier.padding(horizontal = 14.dp)
            ) { Text("端末ライブラリを再スキャン", color = AurallisColors.Gold, fontSize = 13.sp) }
        }

        HorizontalDivider(color = AurallisColors.BorderSubtle.copy(alpha = 0.5f), modifier = Modifier.padding(vertical = 8.dp))
        SettingsSectionHeader("ネットワーク共有 (NAS / SMB)")
        SettingsMenuItemRow(
            iconKind = "nas",
            title = "SMB サーバー管理",
            subtitle = if (uiState.smbServers.isEmpty()) "未登録" else "${uiState.smbServers.size}件登録",
            onClick = onOpenSmb
        )
    }
}

@Composable
private fun SettingsUsbDacPage(
    uiState: PlaybackUiState,
    settings: DspSettings
) {
    val context = LocalContext.current
    var showAdvanced by remember { mutableStateOf(!settings.usbOverride.isDefault) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(bottom = 28.dp)
    ) {
        SettingsSectionHeader("接続中の DAC")
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = uiState.usbDacName ?: "USB DAC 未接続",
                color = if (uiState.usbDacName != null) AurallisColors.TextPrimary else AurallisColors.TextMuted,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold
            )
            if (uiState.usbDacVidPid != null) {
                Text(
                    text = "ID: ${uiState.usbDacVidPid}" + (uiState.usbDacQuirkName?.let { " • $it" } ?: ""),
                    color = AurallisColors.TextSecondary,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
            if (!uiState.usbNegotiationSummary.isNullOrBlank()) {
                Text(
                    text = uiState.usbNegotiationSummary,
                    color = AurallisColors.Emerald,
                    fontSize = 11.5.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
            if (uiState.usbDacName != null && !uiState.usbPermissionGranted) {
                Spacer(modifier = Modifier.height(4.dp))
                Button(
                    onClick = { AudioPlaybackEngine.requestUsbPermission(context) },
                    colors = ButtonDefaults.buttonColors(containerColor = AurallisColors.Amber, contentColor = AurallisColors.BgChassis)
                ) { Text("USB 直接アクセスを許可", fontWeight = FontWeight.Bold, fontSize = 13.sp) }
            }
            if (uiState.fiioDapCapabilities.isFiioPlayer) {
                val fc = uiState.fiioDapCapabilities
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = fc.deviceDisplayLabel(),
                    color = if (fc.dsdNativeSupported) AurallisColors.Emerald else AurallisColors.TextSecondary,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold
                )
                if (fc.dsdNativeSupported) {
                    Text(
                        text = "FiiO Native DSD プロトコル検出済み (AudioTrack fmt=${fc.audioTrackDsdFormat} / 端末上限 DSD${fc.maxDsdRate})",
                        color = AurallisColors.TextSecondary,
                        fontSize = 11.5.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }
        }

        HorizontalDivider(color = AurallisColors.BorderSubtle.copy(alpha = 0.5f), modifier = Modifier.padding(vertical = 8.dp))
        SettingsToggleRow(
            title = "独自 UAC2 USB ドライバ",
            subtitle = "OS ミキサーをバイパスして USB DAC へ直接出力します",
            checked = settings.useDirectUsbDriver,
            onCheckedChange = { enabled ->
                AudioPlaybackEngine.updatePipelineSettings { it.copy(useDirectUsbDriver = enabled) }
            }
        )

        if (uiState.usbDacVidPid != null) {
            HorizontalDivider(color = AurallisColors.BorderSubtle.copy(alpha = 0.5f), modifier = Modifier.padding(vertical = 8.dp))
            SettingsSectionHeader("この DAC の PEQ 紐付け")
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedButton(
                    onClick = { AudioPlaybackEngine.assignCurrentPeqToConnectedDac() },
                    modifier = Modifier.weight(1f)
                ) {
                    Text(
                        if (uiState.usbDacHasAssignedPeq) "現在の PEQ で更新" else "現在の PEQ を紐付け",
                        color = AurallisColors.Gold,
                        fontSize = 12.5.sp
                    )
                }
                if (uiState.usbDacHasAssignedPeq) {
                    OutlinedButton(
                        onClick = { AudioPlaybackEngine.clearAssignedPeqForConnectedDac() }
                    ) { Text("解除", color = AurallisColors.DangerRed, fontSize = 12.5.sp) }
                }
            }
        }

        HorizontalDivider(color = AurallisColors.BorderSubtle.copy(alpha = 0.5f), modifier = Modifier.padding(vertical = 8.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { showAdvanced = !showAdvanced }
                .padding(horizontal = 18.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("詳細設定（手動オーバーライド）", color = AurallisColors.TextPrimary, fontSize = 14.5.sp)
                Text(settings.usbOverride.summaryText(), color = AurallisColors.TextMuted, fontSize = 12.sp)
            }
            Text(if (showAdvanced) "閉じる" else "開く", color = AurallisColors.Gold, fontSize = 12.sp)
        }

        if (showAdvanced) {
            val ovr = settings.usbOverride
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 4.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("Alt-Setting（通常は自動）", color = AurallisColors.TextSecondary, fontSize = 12.sp)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(0 to "自動", 1 to "Alt 1", 2 to "Alt 2", 3 to "Alt 3", 4 to "Alt 4", 5 to "Alt 5").forEach { (alt, label) ->
                        CompactChoiceChip(label, ovr.altSetting == alt) {
                            AudioPlaybackEngine.updateUsbOverride(ovr.copy(altSetting = alt))
                        }
                    }
                }

                Text("Native DSD パッキング", color = AurallisColors.TextSecondary, fontSize = 12.sp)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    DsdPackingMode.entries.forEach { pack ->
                        CompactChoiceChip(pack.label, ovr.dsdPacking == pack) {
                            AudioPlaybackEngine.updateUsbOverride(ovr.copy(dsdPacking = pack))
                        }
                    }
                }

                Text("DoP 32-bit 整列位置", color = AurallisColors.TextSecondary, fontSize = 12.sp)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    DopAlignmentMode.entries.forEach { align ->
                        CompactChoiceChip(align.label, ovr.dopAlignment == align) {
                            AudioPlaybackEngine.updateUsbOverride(ovr.copy(dopAlignment = align))
                        }
                    }
                }

                Text("最大サンプルレート上限", color = AurallisColors.TextSecondary, fontSize = 12.sp)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    listOf(0 to "自動", 192000 to "192k", 384000 to "384k", 768000 to "768k").forEach { (hz, label) ->
                        CompactChoiceChip(label, ovr.maxSampleRateHz == hz) {
                            AudioPlaybackEngine.updateUsbOverride(ovr.copy(maxSampleRateHz = hz))
                        }
                    }
                }

                if (!ovr.isDefault) {
                    TextButton(
                        onClick = { AudioPlaybackEngine.updateUsbOverride(UsbManualOverride()) }
                    ) { Text("すべて自動に戻す", color = AurallisColors.Amber, fontSize = 12.5.sp) }
                }
            }
        }
    }
}

@Composable
private fun SettingsVolumeSafetyPage(settings: DspSettings) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(bottom = 24.dp)
    ) {
        SettingsSectionHeader("ボリューム上限設定")
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("最大音量上限", color = AurallisColors.TextPrimary, fontSize = 14.5.sp)
                Text(
                    text = String.format("%.1f dB", settings.maxVolumeDb),
                    color = AurallisColors.GoldBright,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    fontFamily = FontFamily.Monospace
                )
            }
            Slider(
                value = settings.maxVolumeDb.toFloat(),
                onValueChange = {
                    val stepped = (it * 2f).roundToInt() / 2.0
                    AudioPlaybackEngine.updateMaxVolume(stepped)
                },
                valueRange = -40f..0f
            )
            Text(
                text = "固定出力 DAC 接続時に設定値以上の音量を禁止します",
                color = AurallisColors.TextMuted,
                fontSize = 12.sp
            )
        }

        HorizontalDivider(color = AurallisColors.BorderSubtle.copy(alpha = 0.5f), modifier = Modifier.padding(vertical = 8.dp))
        SettingsSectionHeader("初回接続時の安全音量")
        SettingsToggleRow(
            title = "未登録 DAC 接続時に音量を下げる",
            subtitle = "初めて接続された USB DAC を検知した際に安全音量へ減衰します",
            checked = settings.firstConnectSafetyVolumeEnabled,
            onCheckedChange = { en ->
                AudioPlaybackEngine.updateFirstConnectSafetyVolume(en, settings.firstConnectSafetyVolumeDb)
            }
        )
        if (settings.firstConnectSafetyVolumeEnabled) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                listOf(-40.0, -35.0, -30.0).forEach { db ->
                    val sel = kotlin.math.abs(settings.firstConnectSafetyVolumeDb - db) < 0.2
                    CompactChoiceChip("${db.toInt()} dB", sel) {
                        AudioPlaybackEngine.updateFirstConnectSafetyVolume(true, db)
                    }
                }
            }
        }

        HorizontalDivider(color = AurallisColors.BorderSubtle.copy(alpha = 0.5f), modifier = Modifier.padding(vertical = 8.dp))
        SettingsSectionHeader("クリッピング保護")
        SettingsToggleRow(
            title = "SafeHeadroom リミッター",
            subtitle = "インターサンプルピークによる歪みを自動で抑制します",
            checked = settings.safeHeadroom,
            onCheckedChange = { en ->
                AudioPlaybackEngine.updatePipelineSettings { it.copy(safeHeadroom = en) }
            }
        )
    }
}

@Composable
private fun SettingsUpnpPage(uiState: PlaybackUiState) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(bottom = 24.dp)
    ) {
        SettingsToggleRow(
            title = "UPnP AV レンダラーを有効化",
            subtitle = "BubbleUPnP / mconnect 等から出力先として選択できます（稼働中は内蔵プレーヤーと排他）",
            checked = uiState.upnpEnabled,
            onCheckedChange = { AudioPlaybackEngine.setUpnpRendererEnabled(it) }
        )
        if (uiState.upnpEnabled) {
            HorizontalDivider(color = AurallisColors.BorderSubtle.copy(alpha = 0.5f), modifier = Modifier.padding(vertical = 8.dp))
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text("デバイス名: ${UpnpAvRenderer.FRIENDLY_NAME}", color = AurallisColors.TextPrimary, fontSize = 13.5.sp)
                if (uiState.upnpEndpoint.isNotBlank()) {
                    Text("Endpoint: ${uiState.upnpEndpoint}", color = AurallisColors.IceBlue, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                }
                uiState.upnpTrack?.let { t ->
                    Text("受信中: ${t.title}", color = AurallisColors.TextSecondary, fontSize = 12.5.sp)
                }
            }
        }
    }
}

@Composable
private fun SettingsDisplayPage(settings: DspSettings) {
    val context = LocalContext.current
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    fun checkFullScreenIntentAllowed(): Boolean {
        return if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                context.getSystemService(android.app.NotificationManager::class.java)?.canUseFullScreenIntent() == true
            } catch (_: Throwable) {
                false
            }
        } else {
            true
        }
    }
    var canFullScreenIntent by remember { mutableStateOf(checkFullScreenIntentAllowed()) }
    DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                canFullScreenIntent = checkFullScreenIntentAllowed()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(bottom = 24.dp)
    ) {
        SettingsSectionHeader("外観")
        SettingsToggleRow(
            title = "ライトモード",
            subtitle = if (settings.lightMode) "ライトテーマ" else "ダークテーマ",
            checked = settings.lightMode,
            onCheckedChange = { AudioPlaybackEngine.updateLightMode(it) }
        )

        HorizontalDivider(color = AurallisColors.BorderSubtle.copy(alpha = 0.5f), modifier = Modifier.padding(vertical = 8.dp))
        SettingsSectionHeader("ロック画面")
        SettingsToggleRow(
            title = "ロック画面にジャケット表示",
            subtitle = "再生中の画面点灯時に全画面ジャケットを表示",
            checked = settings.lockScreenArtEnabled,
            onCheckedChange = { AudioPlaybackEngine.updateLockScreenArtEnabled(it) }
        )
        if (settings.lockScreenArtEnabled && !canFullScreenIntent &&
            android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 4.dp)
            ) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(9.dp))
                        .background(AurallisColors.BgControl)
                        .border(0.75.dp, AurallisColors.GoldDim, RoundedCornerShape(9.dp))
                        .clickable {
                            try {
                                val intent = Intent(
                                    android.provider.Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                                    Uri.parse("package:${context.packageName}")
                                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                context.startActivity(intent)
                            } catch (_: Throwable) {}
                        }
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    Text(
                        text = "他アプリ使用中も全画面表示する権限を許可 ›",
                        color = AurallisColors.GoldBright,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
        }

        HorizontalDivider(color = AurallisColors.BorderSubtle.copy(alpha = 0.5f), modifier = Modifier.padding(vertical = 8.dp))
        SettingsSectionHeader("ライブラリ表示")
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 18.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("アルバム一覧の列数", color = AurallisColors.TextPrimary, fontSize = 14.5.sp)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                (2..6).forEach { cols ->
                    CompactChoiceChip("${cols}列", settings.albumGridColumns == cols) {
                        AudioPlaybackEngine.updateAlbumGridColumns(cols)
                    }
                }
            }
            Text("アルバム一覧上でピンチ操作でも変更できます", color = AurallisColors.TextMuted, fontSize = 12.sp)
        }

        HorizontalDivider(color = AurallisColors.BorderSubtle.copy(alpha = 0.5f), modifier = Modifier.padding(vertical = 8.dp))
        SettingsSectionHeader("ジェスチャー")
        SettingsToggleRow(
            title = "左端スワイプでメニューを開く",
            subtitle = "OFF 時は左上の ≡ ボタンのみで開きます",
            checked = settings.drawerSwipeEnabled,
            onCheckedChange = { AudioPlaybackEngine.updateDrawerSwipeEnabled(it) }
        )
    }
}

@Composable
private fun SettingsDiagnosticsPage(uiState: PlaybackUiState) {
    val context = LocalContext.current
    var showStopConfirm by remember { mutableStateOf(false) }
    var showFullReportDialog by remember { mutableStateOf(false) }

    val saveDiagLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain")
    ) { uri: Uri? ->
        val report = uiState.audioDiagReport
        if (uri != null && !report.isNullOrBlank()) {
            val ok = DiagnosticLogger.writeToUri(context, uri, report)
            Toast.makeText(
                context,
                if (ok) "診断ログを保存しました" else "保存に失敗しました",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    val summaryLines = remember(uiState.audioDiagReport) {
        val raw = uiState.audioDiagReport ?: return@remember emptyList<String>()
        val lines = raw.lineSequence().toList()
        buildList {
            lines.firstOrNull { it.trimStart().startsWith("Name") }?.let { add(it.trim()) }
            lines.firstOrNull { it.trimStart().startsWith("LastNegot") }?.let { add(it.trim()) }
            lines.firstOrNull { it.trimStart().startsWith("PreStopUSB=") }?.let { add(it.trim()) }
            lines.firstOrNull { it.trimStart().startsWith("RealtimeQoS=") }?.let { add(it.trim()) }
        }.take(4)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = "USB DAC・再生スレッド・60秒テレメトリ履歴を収集し、不具合報告用のテキストファイルを出力します。",
            color = AurallisColors.TextSecondary,
            fontSize = 13.sp,
            lineHeight = 18.sp
        )

        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
            Button(
                onClick = {
                    if (uiState.isPlaying) {
                        showStopConfirm = true
                    } else {
                        AudioPlaybackEngine.runAudioDiagnostics()
                    }
                },
                colors = ButtonDefaults.buttonColors(containerColor = AurallisColors.Gold, contentColor = AurallisColors.BgChassis),
                modifier = Modifier.weight(1f)
            ) { Text("オーディオ診断を実行", fontSize = 13.sp, fontWeight = FontWeight.SemiBold) }

            OutlinedButton(
                onClick = { AudioPlaybackEngine.runSelfTest() }
            ) { Text("DSP テスト", color = AurallisColors.TextPrimary, fontSize = 13.sp) }
        }

        uiState.selfTestReport?.let { rep ->
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(AurallisColors.BgOled)
                    .border(1.dp, AurallisColors.BorderSubtle, RoundedCornerShape(10.dp))
                    .padding(12.dp)
            ) {
                Text("DSP セルフテスト結果", color = AurallisColors.TextSecondary, fontSize = 11.5.sp)
                Spacer(modifier = Modifier.height(4.dp))
                Text(rep, color = AurallisColors.Emerald, fontSize = 11.5.sp, fontFamily = FontFamily.Monospace)
            }
        }

        if (!uiState.audioDiagReport.isNullOrBlank()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(AurallisColors.BgCard)
                    .border(1.dp, AurallisColors.BorderSubtle, RoundedCornerShape(10.dp))
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text("診断レポート要約", color = AurallisColors.TextPrimary, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
                if (summaryLines.isEmpty()) {
                    Text("レポート生成完了（${uiState.audioDiagReport.length} 文字）", color = AurallisColors.TextSecondary, fontSize = 12.sp)
                } else {
                    summaryLines.forEach { line ->
                        Text(line, color = AurallisColors.TextSecondary, fontSize = 11.5.sp, fontFamily = FontFamily.Monospace)
                    }
                }
                Spacer(modifier = Modifier.height(4.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    OutlinedButton(
                        onClick = { showFullReportDialog = true },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
                    ) { Text("詳細を見る", color = AurallisColors.TextPrimary, fontSize = 12.sp) }

                    OutlinedButton(
                        onClick = { saveDiagLauncher.launch(DiagnosticLogger.suggestedFileName()) },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
                    ) { Text("保存 (.txt)", color = AurallisColors.Gold, fontSize = 12.sp) }

                    OutlinedButton(
                        onClick = {
                            try {
                                val file = DiagnosticLogger.writeToCacheFile(context, uiState.audioDiagReport)
                                val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                                val intent = Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(Intent.EXTRA_SUBJECT, "Aurallis Core Diagnostic Log")
                                    putExtra(Intent.EXTRA_STREAM, uri)
                                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                }
                                context.startActivity(Intent.createChooser(intent, "診断ログを共有"))
                            } catch (t: Throwable) {
                                Toast.makeText(context, "共有エラー: ${t.message}", Toast.LENGTH_SHORT).show()
                            }
                        },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                    ) { Text("共有", color = AurallisColors.TextPrimary, fontSize = 12.sp) }
                }
            }
        }
    }

    if (showStopConfirm) {
        AlertDialog(
            onDismissRequest = { showStopConfirm = false },
            containerColor = AurallisColors.BgDialog,
            title = { Text("再生を停止して診断しますか？", color = AurallisColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold) },
            text = {
                Text(
                    "USB DAC の詳細情報を取得するため、現在の再生を一時停止します（直前までの 60 秒テレメトリ履歴はレポートに記録されます）。",
                    color = AurallisColors.TextSecondary,
                    fontSize = 13.sp,
                    lineHeight = 18.sp
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    showStopConfirm = false
                    AudioPlaybackEngine.runAudioDiagnostics()
                }) { Text("診断を実行", color = AurallisColors.GoldBright, fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = { showStopConfirm = false }) {
                    Text("キャンセル", color = AurallisColors.TextSecondary)
                }
            }
        )
    }

    if (showFullReportDialog && !uiState.audioDiagReport.isNullOrBlank()) {
        AlertDialog(
            onDismissRequest = { showFullReportDialog = false },
            containerColor = AurallisColors.BgDialog,
            title = { Text("診断レポート全文", color = AurallisColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold) },
            text = {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(AurallisColors.BgOled)
                        .padding(10.dp)
                        .verticalScroll(rememberScrollState())
                ) {
                    Text(
                        text = uiState.audioDiagReport,
                        color = AurallisColors.TextSecondary,
                        fontSize = 10.5.sp,
                        fontFamily = FontFamily.Monospace,
                        lineHeight = 14.sp
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showFullReportDialog = false }) {
                    Text("閉じる", color = AurallisColors.GoldBright, fontWeight = FontWeight.Bold)
                }
            }
        )
    }
}

@Composable
private fun SettingsAboutPage() {
    val context = LocalContext.current
    val versionName = remember(context) { GitHubUpdater.currentVersionName(context) }
    val updateState by GitHubUpdater.state.collectAsState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // App Identity & Description Card
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(AurallisColors.BgOled)
                .border(1.dp, AurallisColors.GoldDim, RoundedCornerShape(12.dp))
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Aurallis Core",
                    color = AurallisColors.GoldBright,
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.5.sp
                )
                Text(
                    text = "v$versionName",
                    color = AurallisColors.Gold,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
            Text(
                text = "ライセンス: GNU GPLv3（オープンソース）",
                color = AurallisColors.TextMuted,
                fontSize = 11.5.sp
            )
            HorizontalDivider(color = AurallisColors.BorderSubtle.copy(alpha = 0.7f))
            Text(
                text = "Windows 版 Aurallis Core のオーディオ処理基盤を Android 向けに移植した音楽プレーヤーです。独自 UAC2 USB DAC 直接出力、リアルタイム PCM / DSD 変換、12バンド PEQ、真空管・純A級アンプを模した Organic Engine、ローカル・NAS(SMB)・UPnP 再生に対応しています。",
                color = AurallisColors.TextSecondary,
                fontSize = 12.5.sp,
                lineHeight = 19.sp
            )
        }

        // Update Check Deck
        AurallisCard(title = "アップデート") {
            if (updateState.downloading) {
                LinearProgressIndicator(
                    progress = { updateState.downloadProgress.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                    color = AurallisColors.Gold
                )
                Spacer(modifier = Modifier.height(6.dp))
            }
            updateState.statusMessage?.let { msg ->
                Text(msg, color = AurallisColors.TextSecondary, fontSize = 12.5.sp)
                Spacer(modifier = Modifier.height(8.dp))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                OutlinedButton(
                    onClick = { GitHubUpdater.checkForUpdates(context, silent = false) },
                    enabled = !updateState.checking && !updateState.downloading,
                    modifier = Modifier.weight(1f)
                ) {
                    Text(if (updateState.checking) "確認中..." else "更新を確認", color = AurallisColors.TextPrimary, fontSize = 13.sp)
                }
                updateState.availableRelease?.let { rel ->
                    Button(
                        onClick = { GitHubUpdater.downloadAndInstall(context, rel) },
                        enabled = !updateState.downloading,
                        colors = ButtonDefaults.buttonColors(containerColor = AurallisColors.Gold, contentColor = AurallisColors.BgChassis),
                        modifier = Modifier.weight(1f)
                    ) { Text("${rel.tagName} を更新", fontSize = 13.sp, fontWeight = FontWeight.SemiBold) }
                }
            }
            if (updateState.needInstallPermission) {
                TextButton(onClick = {
                    try {
                        val intent = Intent(
                            android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:${context.packageName}")
                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        context.startActivity(intent)
                    } catch (_: Throwable) {}
                }) {
                    Text("不明なアプリのインストール許可を開く", color = AurallisColors.Amber, fontSize = 12.5.sp)
                }
            }
        }

        // Developer Support & Links Card
        AurallisCard(title = "開発者への支援・リンク", accent = AurallisColors.Gold) {
            Text(
                text = "Aurallis Core は個人で開発・無償公開しているプロジェクトです。いただいたご支援は検証用 USB DAC の確保や開発環境の維持に大切に使わせていただいております。アプリを気に入っていただけましたら、BOOTH からご支援を頂けると今後の開発の大きな励みになります。",
                color = AurallisColors.TextSecondary,
                fontSize = 12.5.sp,
                lineHeight = 19.sp
            )
            Spacer(modifier = Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxWidth()) {
                Button(
                    onClick = {
                        try {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(GitHubUpdater.BOOTH_URL)))
                        } catch (_: Throwable) {}
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = AurallisColors.Gold, contentColor = AurallisColors.BgChassis),
                    modifier = Modifier.weight(1f)
                ) { Text("BOOTH で支援する", fontSize = 13.sp, fontWeight = FontWeight.Bold) }
                OutlinedButton(
                    onClick = {
                        try {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(GitHubUpdater.REPO_URL)))
                        } catch (_: Throwable) {}
                    },
                    modifier = Modifier.weight(1f)
                ) { Text("GitHub", color = AurallisColors.TextPrimary, fontSize = 13.sp) }
            }
        }
    }
}

@Composable
private fun CompactChoiceChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(if (selected) AurallisColors.GoldDarkBg else AurallisColors.BgControl)
            .border(1.dp, if (selected) AurallisColors.Gold else AurallisColors.BorderSubtle, RoundedCornerShape(8.dp))
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = if (selected) AurallisColors.GoldBright else AurallisColors.TextSecondary,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
        )
    }
}
