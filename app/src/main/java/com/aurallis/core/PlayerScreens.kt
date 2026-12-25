package com.aurallis.core

import android.content.Context
import android.content.Intent
import android.graphics.BlurMaskFilter
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

enum class LibraryView(private val labelJa: String, private val labelEn: String) {
    ALBUMS("アルバム", "Albums"),
    ARTISTS("アーティスト", "Artists"),
    SONGS("曲", "Songs"),
    FOLDERS("フォルダ", "Folders"),
    PLAYLISTS("プレイリスト", "Playlists");

    val label: String get() = tr(labelJa, labelEn)
}

class PlayerLibraryState(
    val albumGridState: LazyGridState,
    val artistListState: LazyListState,
    val songListState: LazyListState,
    val folderListState: LazyListState,
    val playlistListState: LazyListState
) {
    var activeView by mutableStateOf(LibraryView.ALBUMS)
    var searchQuery by mutableStateOf("")
    var showSearch by mutableStateOf(false)
    var selectedAlbum by mutableStateOf<AlbumGroup?>(null)
    var selectedArtist by mutableStateOf<ArtistGroup?>(null)
    var selectedPlaylistId by mutableStateOf<String?>(null)
    var playlistEditing by mutableStateOf(false)
    var currentFolderPath by mutableStateOf<List<String>>(emptyList())
    var albumFilterPath by mutableStateOf<List<String>>(emptyList())
    var returnToHomeOnBack by mutableStateOf(false)
    var lastRootLabel: String? = null
}

@Composable
fun rememberPlayerLibraryState(): PlayerLibraryState {
    val albumGridState = rememberLazyGridState()
    val artistListState = rememberLazyListState()
    val songListState = rememberLazyListState()
    val folderListState = rememberLazyListState()
    val playlistListState = rememberLazyListState()
    return remember(albumGridState, artistListState, songListState, folderListState, playlistListState) {
        PlayerLibraryState(albumGridState, artistListState, songListState, folderListState, playlistListState)
    }
}

// =========================================================================
// 1. LEFT HAMBURGER DRAWER (Folders, Volume Ceiling, USB, Diagnostics)
// =========================================================================

@Composable
fun SettingsDrawerContent(
    uiState: PlaybackUiState,
    settings: DspSettings,
    onCloseDrawer: () -> Unit,
    onScanLibrary: () -> Unit,
    onPickFolder: () -> Unit,
    onPickFile: () -> Unit,
    onOpenSmb: () -> Unit
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val updateState by GitHubUpdater.state.collectAsState()
    val currentVer = remember { GitHubUpdater.currentVersionName(context) }

    ModalDrawerSheet(
        drawerContainerColor = AurallisColors.BgHeader,
        drawerContentColor = AurallisColors.TextPrimary,
        windowInsets = WindowInsets(0, 0, 0, 0),
        modifier = Modifier.width(310.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Brand header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text(
                        text = "Aurallis Core",
                        color = AurallisColors.GoldBright,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 0.6.sp
                    )
                    Text(
                        text = "Android FP64 • v$currentVer",
                        color = AurallisColors.TextMuted,
                        fontSize = 11.sp
                    )
                }
                TextButton(onClick = onCloseDrawer) {
                    Text("✕", color = AurallisColors.TextSecondary, fontSize = 16.sp)
                }
            }

            HorizontalDivider(color = AurallisColors.BorderSubtle)

            // Music Source & Folders (Multi-folder & Multi-NAS integrated management)
            AurallisCard(title = tr("フォルダ ＆ ライブラリ設定", "Folders & Library")) {
                if (!uiState.savedFolderLabel.isNullOrBlank()) {
                    Text(
                        text = tr(
                            "ライブラリ: ${uiState.savedFolderLabel}（${uiState.tracks.size} 曲）",
                            "Library: ${uiState.savedFolderLabel} (${uiState.tracks.size} songs)"
                        ),
                        color = if (uiState.activeSmbServerId != null) AurallisColors.IceBlue else AurallisColors.Gold,
                        fontSize = 11.sp
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                }

                // Registered Local Folders list with ON/OFF & remove
                if (uiState.localFolders.isNotEmpty()) {
                    Text(tr("登録済みローカルフォルダ", "Local Folders"), color = AurallisColors.TextMuted, fontSize = 10.sp)
                    Spacer(modifier = Modifier.height(4.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        uiState.localFolders.forEach { folder ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (folder.enabled) AurallisColors.BgControl else AurallisColors.BgOled)
                                    .border(
                                        0.75.dp,
                                        if (folder.enabled) AurallisColors.GoldDim else AurallisColors.BorderSubtle,
                                        RoundedCornerShape(8.dp)
                                    )
                                    .padding(horizontal = 8.dp, vertical = 6.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier.weight(1f).padding(end = 6.dp)
                                    ) {
                                        FolderIcon(
                                            color = if (folder.enabled) AurallisColors.Gold else AurallisColors.TextMuted,
                                            modifier = Modifier.size(15.dp)
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text(
                                            text = folder.label,
                                            color = if (folder.enabled) AurallisColors.TextPrimary else AurallisColors.TextMuted,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    Switch(
                                        checked = folder.enabled,
                                        onCheckedChange = { en ->
                                            AudioPlaybackEngine.setLocalFolderEnabled(context, folder.id, en)
                                        }
                                    )
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(
                                        text = tr("再スキャン", "Rescan"),
                                        color = AurallisColors.GoldBright,
                                        fontSize = 10.sp,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(5.dp))
                                            .background(AurallisColors.BgHeader)
                                            .border(0.5.dp, AurallisColors.BorderControl, RoundedCornerShape(5.dp))
                                            .clickable(enabled = !uiState.isScanning) {
                                                AudioPlaybackEngine.rescanLocalFolder(context, folder.id)
                                            }
                                            .padding(horizontal = 7.dp, vertical = 3.dp)
                                    )
                                    Text(
                                        text = tr("解除", "Remove"),
                                        color = AurallisColors.DangerRed,
                                        fontSize = 10.sp,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(5.dp))
                                            .background(AurallisColors.BgHeader)
                                            .border(0.5.dp, AurallisColors.BorderControl, RoundedCornerShape(5.dp))
                                            .clickable {
                                                AudioPlaybackEngine.removeLocalFolder(context, folder.id)
                                            }
                                            .padding(horizontal = 7.dp, vertical = 3.dp)
                                    )
                                }
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                }

                // Registered NAS / SMB Servers quick toggle & remove
                if (uiState.smbServers.isNotEmpty()) {
                    Text(tr("登録済み NAS / SMB 共有", "NAS / SMB Shares"), color = AurallisColors.TextMuted, fontSize = 10.sp)
                    Spacer(modifier = Modifier.height(4.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        uiState.smbServers.forEach { srv ->
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (srv.enabled) AurallisColors.BgControl else AurallisColors.BgOled)
                                    .border(
                                        0.75.dp,
                                        if (srv.enabled) AurallisColors.IceBlue.copy(alpha = 0.6f) else AurallisColors.BorderSubtle,
                                        RoundedCornerShape(8.dp)
                                    )
                                    .padding(horizontal = 8.dp, vertical = 6.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        modifier = Modifier.weight(1f).padding(end = 6.dp)
                                    ) {
                                        ServerIcon(
                                            color = if (srv.enabled) AurallisColors.IceBlue else AurallisColors.TextMuted,
                                            modifier = Modifier.size(15.dp)
                                        )
                                        Spacer(modifier = Modifier.width(6.dp))
                                        Text(
                                            text = srv.displayTitle,
                                            color = if (srv.enabled) AurallisColors.TextPrimary else AurallisColors.TextMuted,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    Switch(
                                        checked = srv.enabled,
                                        onCheckedChange = { en ->
                                            AudioPlaybackEngine.setSmbServerEnabled(context, srv.id, en)
                                        }
                                    )
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(
                                        text = tr("再スキャン", "Rescan"),
                                        color = AurallisColors.IceBlue,
                                        fontSize = 10.sp,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(5.dp))
                                            .background(AurallisColors.BgHeader)
                                            .border(0.5.dp, AurallisColors.BorderControl, RoundedCornerShape(5.dp))
                                            .clickable(enabled = !uiState.isScanning) {
                                                AudioPlaybackEngine.connectAndLoadSmbLibrary(context, srv.copy(enabled = true), forceRescan = true)
                                            }
                                            .padding(horizontal = 7.dp, vertical = 3.dp)
                                    )
                                    Text(
                                        text = tr("解除", "Remove"),
                                        color = AurallisColors.DangerRed,
                                        fontSize = 10.sp,
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(5.dp))
                                            .background(AurallisColors.BgHeader)
                                            .border(0.5.dp, AurallisColors.BorderControl, RoundedCornerShape(5.dp))
                                            .clickable {
                                                AudioPlaybackEngine.deleteSmbServer(srv.id)
                                            }
                                            .padding(horizontal = 7.dp, vertical = 3.dp)
                                    )
                                }
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                }

                Button(
                    onClick = {
                        onCloseDrawer()
                        onPickFolder()
                    },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = AurallisColors.Gold,
                        contentColor = AurallisColors.BgChassis
                    )
                ) {
                    Text(tr("＋ フォルダを追加（microSD / 内蔵）", "+ Add Folder (microSD / Internal)"), fontWeight = FontWeight.Bold, fontSize = 12.sp)
                }
                Spacer(modifier = Modifier.height(6.dp))
                OutlinedButton(
                    onClick = {
                        onCloseDrawer()
                        onOpenSmb()
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        ServerIcon(color = AurallisColors.IceBlue, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = if (uiState.smbServers.isNotEmpty()) {
                                tr("NAS / SMB 共有を追加・管理", "Add / Manage NAS / SMB")
                            } else {
                                tr("NAS / SMB 共有ライブラリ", "NAS / SMB Share Library")
                            },
                            color = AurallisColors.IceBlue,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
                if (uiState.localFolders.any { it.enabled } || uiState.smbServers.any { it.enabled } || uiState.mediaStoreEnabled) {
                    Spacer(modifier = Modifier.height(6.dp))
                    OutlinedButton(
                        onClick = {
                            onCloseDrawer()
                            AudioPlaybackEngine.rescanAllEnabledLibraries(context)
                        },
                        enabled = !uiState.isScanning,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            text = if (uiState.isScanning) {
                                tr("ライブラリを再スキャン中...", "Rescanning library...")
                            } else {
                                tr("有効なライブラリをすべて再スキャン", "Rescan All Enabled Libraries")
                            },
                            color = AurallisColors.GoldBright,
                            fontSize = 11.sp
                        )
                    }
                }
                Spacer(modifier = Modifier.height(6.dp))
                if (uiState.mediaStoreEnabled) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(AurallisColors.BgControl)
                            .border(0.75.dp, AurallisColors.BorderSubtle, RoundedCornerShape(8.dp))
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(tr("端末の音楽ライブラリ", "Device Music Library"), color = AurallisColors.TextPrimary, fontSize = 11.sp)
                        Switch(
                            checked = uiState.mediaStoreEnabled,
                            onCheckedChange = { AudioPlaybackEngine.setMediaStoreEnabled(context, it) }
                        )
                    }
                } else {
                    OutlinedButton(
                        onClick = {
                            onCloseDrawer()
                            onScanLibrary()
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(tr("端末の音楽ライブラリをスキャン", "Scan Device Music Library"), color = AurallisColors.TextPrimary, fontSize = 12.sp)
                    }
                }
                Spacer(modifier = Modifier.height(6.dp))
                OutlinedButton(
                    onClick = {
                        onCloseDrawer()
                        onPickFile()
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(tr("単体ファイルを開く", "Open Single File"), color = AurallisColors.TextSecondary, fontSize = 12.sp)
                }
            }

            // Display & Navigation Settings (Drawer edge-swipe toggle + Album Grid columns)
            AurallisCard(title = tr("表示 ＆ 操作設定", "Display & Controls")) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                        Text(tr("左端スワイプでメニューを開く", "Edge-Swipe to Open Menu"), color = AurallisColors.TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                        Text(
                            text = tr("OFF 時は左上の ≡ ボタンのみで開きます", "When OFF, use the top-left ≡ button only"),
                            color = AurallisColors.TextMuted,
                            fontSize = 10.sp,
                            lineHeight = 14.sp
                        )
                    }
                    Switch(
                        checked = settings.drawerSwipeEnabled,
                        onCheckedChange = { AudioPlaybackEngine.updateDrawerSwipeEnabled(it) }
                    )
                }
                HorizontalDivider(color = AurallisColors.BorderSubtle, modifier = Modifier.padding(vertical = 8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(tr("アルバム表示列数", "Album Grid Columns"), color = AurallisColors.TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                    Text(
                        text = tr("${settings.albumGridColumns} 列（ピンチ拡縮可）", "${settings.albumGridColumns} cols (pinch to zoom)"),
                        color = AurallisColors.Gold,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }
                Spacer(modifier = Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    (2..6).forEach { cols ->
                        val active = settings.albumGridColumns == cols
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(6.dp))
                                .background(if (active) AurallisColors.GoldDarkBg else AurallisColors.BgControl)
                                .border(
                                    1.dp,
                                    if (active) AurallisColors.Gold else AurallisColors.BorderSubtle,
                                    RoundedCornerShape(6.dp)
                                )
                                .clickable { AudioPlaybackEngine.updateAlbumGridColumns(cols) }
                                .padding(vertical = 6.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = tr("${cols}列", "$cols"),
                                color = if (active) AurallisColors.GoldBright else AurallisColors.TextSecondary,
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Normal
                            )
                        }
                    }
                }
            }

            // Digital Volume Ceiling
            AurallisCard(title = tr("ボリューム上限設定", "Volume Ceiling"), accent = AurallisColors.Amber) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(tr("最大許可音量", "Max Allowed Volume"), color = AurallisColors.TextSecondary, fontSize = 12.sp)
                    Text(
                        text = String.format("MAX %.1f dB", settings.maxVolumeDb),
                        color = AurallisColors.Amber,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace
                    )
                }
                Slider(
                    value = settings.maxVolumeDb.toFloat(),
                    onValueChange = { v ->
                        val stepped = (v * 2f).roundToInt() / 2.0
                        AudioPlaybackEngine.updateMaxVolume(stepped)
                    },
                    valueRange = -40f..0f,
                    colors = SliderDefaults.colors(
                        thumbColor = AurallisColors.Amber,
                        activeTrackColor = AurallisColors.Amber,
                        inactiveTrackColor = AurallisColors.BorderControl
                    )
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    listOf(-18.0, -12.0, -6.0, -3.0, 0.0).forEach { preset ->
                        val active = kotlin.math.abs(settings.maxVolumeDb - preset) < 0.25
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(6.dp))
                                .background(if (active) AurallisColors.AmberBg else AurallisColors.BgControl)
                                .border(
                                    1.dp,
                                    if (active) AurallisColors.Amber else AurallisColors.BorderSubtle,
                                    RoundedCornerShape(6.dp)
                                )
                                .clickable { AudioPlaybackEngine.updateMaxVolume(preset) }
                                .padding(vertical = 6.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = "${preset.toInt()}",
                                color = if (active) AurallisColors.Amber else AurallisColors.TextSecondary,
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Normal
                            )
                        }
                    }
                }
            }

            // USB & Protection Settings (Phase 1 VID:PID Safety Volume + Phase 2 Quirks & Manual Overrides)
            var showUsbOverride by remember { mutableStateOf(false) }
            val saveDiagLauncher = rememberLauncherForActivityResult(
                contract = ActivityResultContracts.CreateDocument("text/plain")
            ) { uri ->
                val rep = uiState.audioDiagReport
                if (uri != null && !rep.isNullOrBlank()) {
                    val ok = DiagnosticLogger.writeToUri(context, uri, rep)
                    Toast.makeText(
                        context,
                        if (ok) tr("診断ログを保存しました", "Diagnostic log saved") else tr("診断ログの保存に失敗しました", "Failed to save diagnostic log"),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }

            AurallisCard(title = tr("USB DAC ＆ 保護設定", "USB DAC & Protection")) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(tr("独自 UAC2 USB ドライバ", "Direct UAC2 USB Driver"), color = AurallisColors.TextPrimary, fontSize = 13.sp)
                        val dacLine = when {
                            uiState.usbDacName != null && uiState.usbDacVidPid != null ->
                                "${uiState.usbDacName} (${uiState.usbDacVidPid.uppercase()})"
                            uiState.usbDacName != null -> uiState.usbDacName
                            else -> tr("USB DAC 未接続", "No USB DAC connected")
                        }
                        Text(
                            text = dacLine,
                            color = if (uiState.usbPermissionGranted) AurallisColors.Emerald else AurallisColors.TextMuted,
                            fontSize = 11.sp
                        )
                        uiState.usbDacQuirkName?.let { qName ->
                            Text(
                                text = "Quirk: $qName",
                                color = AurallisColors.IceBlue,
                                fontSize = 10.sp
                            )
                        }
                    }
                    Switch(
                        checked = settings.useDirectUsbDriver,
                        onCheckedChange = { en ->
                            AudioPlaybackEngine.updatePipelineSettings { it.copy(useDirectUsbDriver = en) }
                        }
                    )
                }
                if (uiState.usbDacName != null && !uiState.usbPermissionGranted) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Button(
                        onClick = { AudioPlaybackEngine.requestUsbPermission(context) },
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = AurallisColors.Amber,
                            contentColor = AurallisColors.BgChassis
                        )
                    ) {
                        Text(tr("USB DAC 直接制御を許可", "Allow Direct USB DAC Access"), fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    }
                }
                HorizontalDivider(color = AurallisColors.BorderSubtle, modifier = Modifier.padding(vertical = 8.dp))

                // Phase 1: First-time DAC Safety Volume (-40 dB default, toggleable!)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                        Text(tr("初回接続 DAC 安全音量", "First-Connect DAC Safety Volume"), color = AurallisColors.TextPrimary, fontSize = 12.5.sp)
                        Text(
                            text = tr(
                                "未登録 DAC 接続時に自動で ${settings.firstConnectSafetyVolumeDb.roundToInt()} dB へ減衰",
                                "Auto-attenuate new DACs to ${settings.firstConnectSafetyVolumeDb.roundToInt()} dB"
                            ),
                            color = AurallisColors.TextMuted,
                            fontSize = 10.sp,
                            lineHeight = 14.sp
                        )
                    }
                    Switch(
                        checked = settings.firstConnectSafetyVolumeEnabled,
                        onCheckedChange = { en ->
                            AudioPlaybackEngine.updateFirstConnectSafetyVolume(en)
                        }
                    )
                }
                if (settings.firstConnectSafetyVolumeEnabled) {
                    Spacer(modifier = Modifier.height(5.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        listOf(-40.0, -35.0, -30.0).forEach { presetDb ->
                            val sel = abs(settings.firstConnectSafetyVolumeDb - presetDb) < 0.5
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(if (sel) AurallisColors.AmberBg else AurallisColors.BgControl)
                                    .border(1.dp, if (sel) AurallisColors.Amber else AurallisColors.BorderSubtle, RoundedCornerShape(6.dp))
                                    .clickable { AudioPlaybackEngine.updateFirstConnectSafetyVolume(true, presetDb) }
                                    .padding(vertical = 5.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "${presetDb.toInt()} dB",
                                    color = if (sel) AurallisColors.Amber else AurallisColors.TextSecondary,
                                    fontSize = 10.5.sp,
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal
                                )
                            }
                        }
                    }
                }

                HorizontalDivider(color = AurallisColors.BorderSubtle, modifier = Modifier.padding(vertical = 8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(tr("SafeHeadroom クリップ保護", "SafeHeadroom Clip Protection"), color = AurallisColors.TextPrimary, fontSize = 13.sp)
                    Switch(
                        checked = settings.safeHeadroom,
                        onCheckedChange = { en ->
                            AudioPlaybackEngine.updatePipelineSettings { it.copy(safeHeadroom = en) }
                        }
                    )
                }

                // Per-DAC PEQ binding & Experimental USB Override (when a USB DAC is attached)
                if (uiState.usbDacVidPid != null) {
                    HorizontalDivider(color = AurallisColors.BorderSubtle, modifier = Modifier.padding(vertical = 8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(7.dp))
                                .background(if (uiState.usbDacHasAssignedPeq) AurallisColors.GoldDarkBg else AurallisColors.BgControl)
                                .border(1.dp, if (uiState.usbDacHasAssignedPeq) AurallisColors.Gold else AurallisColors.BorderControl, RoundedCornerShape(7.dp))
                                .clickable { AudioPlaybackEngine.assignCurrentPeqToConnectedDac() }
                                .padding(vertical = 6.dp, horizontal = 6.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = if (uiState.usbDacHasAssignedPeq) {
                                    tr("PEQ 紐付済（更新）", "PEQ Bound (Update)")
                                } else {
                                    tr("現在 PEQ を DAC に記憶", "Bind Current PEQ to DAC")
                                },
                                color = if (uiState.usbDacHasAssignedPeq) AurallisColors.GoldBright else AurallisColors.TextPrimary,
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (uiState.usbDacHasAssignedPeq) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(7.dp))
                                    .background(AurallisColors.BgControl)
                                    .border(1.dp, AurallisColors.BorderControl, RoundedCornerShape(7.dp))
                                    .clickable { AudioPlaybackEngine.clearAssignedPeqForConnectedDac() }
                                    .padding(vertical = 6.dp, horizontal = 8.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(tr("解除", "Clear"), color = AurallisColors.TextSecondary, fontSize = 10.5.sp)
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(8.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(7.dp))
                            .background(if (showUsbOverride || !settings.usbOverride.isDefault) AurallisColors.BgOled else AurallisColors.BgControl)
                            .border(
                                1.dp,
                                if (!settings.usbOverride.isDefault) AurallisColors.Amber else AurallisColors.BorderControl,
                                RoundedCornerShape(7.dp)
                            )
                            .clickable { showUsbOverride = !showUsbOverride }
                            .padding(horizontal = 10.dp, vertical = 7.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(tr("実験的 USB オーバーライド（上級者用）", "Experimental USB Overrides (Advanced)"), color = AurallisColors.Gold, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                                Text(settings.usbOverride.summaryText(), color = AurallisColors.TextMuted, fontSize = 10.sp)
                            }
                            Text(if (showUsbOverride) "▲" else "▼", color = AurallisColors.Gold, fontSize = 10.sp)
                        }
                    }

                    AnimatedVisibility(visible = showUsbOverride) {
                        val ovr = settings.usbOverride
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(tr("AltSetting 手動指定", "Manual AltSetting"), color = AurallisColors.TextSecondary, fontSize = 10.5.sp)
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                listOf(0, 1, 2, 3, 4, 5).forEach { alt ->
                                    val sel = ovr.altSetting == alt
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .clip(RoundedCornerShape(5.dp))
                                            .background(if (sel) AurallisColors.GoldDarkBg else AurallisColors.BgControl)
                                            .border(1.dp, if (sel) AurallisColors.Gold else AurallisColors.BorderSubtle, RoundedCornerShape(5.dp))
                                            .clickable { AudioPlaybackEngine.updateUsbOverride(ovr.copy(altSetting = alt)) }
                                            .padding(vertical = 5.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = if (alt == 0) tr("自動", "Auto") else "$alt",
                                            color = if (sel) AurallisColors.GoldBright else AurallisColors.TextSecondary,
                                            fontSize = 10.sp,
                                            fontFamily = FontFamily.Monospace
                                        )
                                    }
                                }
                            }

                            Text(tr("Native DSD パッキング方式", "Native DSD Packing"), color = AurallisColors.TextSecondary, fontSize = 10.5.sp)
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                DsdPackingMode.entries.forEach { pack ->
                                    val sel = ovr.dsdPacking == pack
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .clip(RoundedCornerShape(5.dp))
                                            .background(if (sel) AurallisColors.GoldDarkBg else AurallisColors.BgControl)
                                            .border(1.dp, if (sel) AurallisColors.Gold else AurallisColors.BorderSubtle, RoundedCornerShape(5.dp))
                                            .clickable { AudioPlaybackEngine.updateUsbOverride(ovr.copy(dsdPacking = pack)) }
                                            .padding(vertical = 5.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = when (pack) {
                                                DsdPackingMode.AUTO -> tr("自動", "Auto")
                                                DsdPackingMode.DSD_U32_BE -> "U32_BE"
                                                DsdPackingMode.DSD_U32_LE -> "U32_LE"
                                                DsdPackingMode.DSD_U16_LE -> "U16_LE"
                                            },
                                            color = if (sel) AurallisColors.GoldBright else AurallisColors.TextSecondary,
                                            fontSize = 9.5.sp,
                                            fontFamily = FontFamily.Monospace
                                        )
                                    }
                                }
                            }

                            Text(tr("DoP アライメント (32-bit コンテナ)", "DoP Alignment (32-bit Container)"), color = AurallisColors.TextSecondary, fontSize = 10.5.sp)
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                DopAlignmentMode.entries.forEach { align ->
                                    val sel = ovr.dopAlignment == align
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .clip(RoundedCornerShape(5.dp))
                                            .background(if (sel) AurallisColors.GoldDarkBg else AurallisColors.BgControl)
                                            .border(1.dp, if (sel) AurallisColors.Gold else AurallisColors.BorderSubtle, RoundedCornerShape(5.dp))
                                            .clickable { AudioPlaybackEngine.updateUsbOverride(ovr.copy(dopAlignment = align)) }
                                            .padding(vertical = 5.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = align.label,
                                            color = if (sel) AurallisColors.GoldBright else AurallisColors.TextSecondary,
                                            fontSize = 9.5.sp,
                                            maxLines = 1
                                        )
                                    }
                                }
                            }

                            Text(tr("最大サンプルレート制限", "Max Sample Rate Limit"), color = AurallisColors.TextSecondary, fontSize = 10.5.sp)
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                listOf(0 to tr("自動", "Auto"), 192000 to "192k", 384000 to "384k", 768000 to "768k").forEach { (hz, lbl) ->
                                    val sel = ovr.maxSampleRateHz == hz
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .clip(RoundedCornerShape(5.dp))
                                            .background(if (sel) AurallisColors.GoldDarkBg else AurallisColors.BgControl)
                                            .border(1.dp, if (sel) AurallisColors.Gold else AurallisColors.BorderSubtle, RoundedCornerShape(5.dp))
                                            .clickable { AudioPlaybackEngine.updateUsbOverride(ovr.copy(maxSampleRateHz = hz)) }
                                            .padding(vertical = 5.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = lbl,
                                            color = if (sel) AurallisColors.GoldBright else AurallisColors.TextSecondary,
                                            fontSize = 10.sp,
                                            fontFamily = FontFamily.Monospace
                                        )
                                    }
                                }
                            }

                            if (!ovr.isDefault) {
                                OutlinedButton(
                                    onClick = { AudioPlaybackEngine.updateUsbOverride(UsbManualOverride()) },
                                    modifier = Modifier.fillMaxWidth(),
                                    contentPadding = PaddingValues(vertical = 4.dp)
                                ) {
                                    Text(tr("オーバーライドを自動にリセット", "Reset Overrides to Auto"), color = AurallisColors.TextSecondary, fontSize = 11.sp)
                                }
                            }
                        }
                    }
                }
            }

            // Phase 3: UPnP AV Renderer (Qobuz / TIDAL via BubbleUPnP / mconnect)
            AurallisCard(title = tr("UPnP AV レンダラー（外部連携）", "UPnP AV Renderer (External)"), accent = AurallisColors.IceBlue) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                        Text(tr("UPnP レンダラーを起動", "Enable UPnP Renderer"), color = AurallisColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        Text(
                            text = if (uiState.upnpEnabled) {
                                tr(
                                    "稼働中: ${UpnpAvRenderer.FRIENDLY_NAME}\n${uiState.upnpEndpoint}",
                                    "Active: ${UpnpAvRenderer.FRIENDLY_NAME}\n${uiState.upnpEndpoint}"
                                )
                            } else {
                                tr(
                                    "BubbleUPnP / mconnect 等から Qobuz・TIDAL 音源を直接再生（起動中はプレーヤーと排他）",
                                    "Stream Qobuz / TIDAL via BubbleUPnP, mconnect, etc. (exclusive with built-in player)"
                                )
                            },
                            color = if (uiState.upnpEnabled) AurallisColors.IceBlue else AurallisColors.TextMuted,
                            fontSize = 10.5.sp,
                            lineHeight = 14.sp
                        )
                    }
                    Switch(
                        checked = uiState.upnpEnabled,
                        onCheckedChange = { AudioPlaybackEngine.setUpnpRendererEnabled(it) }
                    )
                }
            }

            // Diagnostics (Fixed USB probe + Tester Log File Export & Share!)
            AurallisCard(title = tr("診断 ＆ ベンチマーク", "Diagnostics & Benchmark")) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = { AudioPlaybackEngine.runSelfTest() },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
                    ) { Text(tr("DSP 計測", "DSP Bench"), fontSize = 11.sp, color = AurallisColors.Gold) }
                    OutlinedButton(
                        onClick = { AudioPlaybackEngine.runAudioDiagnostics() },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp)
                    ) { Text(tr("出力＆DAC診断", "Audio & DAC Diag"), fontSize = 11.sp, color = AurallisColors.IceBlue) }
                }
                uiState.selfTestReport?.let { rep ->
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(rep, color = AurallisColors.Emerald, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                }
                uiState.audioDiagReport?.let { diag ->
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        OutlinedButton(
                            onClick = { saveDiagLauncher.launch(DiagnosticLogger.suggestedFileName()) },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp)
                        ) { Text(tr("ログ保存", "Save Log"), fontSize = 10.5.sp, color = AurallisColors.GoldBright) }
                        OutlinedButton(
                            onClick = {
                                try {
                                    val file = DiagnosticLogger.writeToCacheFile(context, diag)
                                    val uri = androidx.core.content.FileProvider.getUriForFile(
                                        context,
                                        "${context.packageName}.fileprovider",
                                        file
                                    )
                                    val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                        type = "text/plain"
                                        putExtra(Intent.EXTRA_SUBJECT, file.name)
                                        putExtra(Intent.EXTRA_STREAM, uri)
                                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    }
                                    context.startActivity(Intent.createChooser(shareIntent, tr("診断ログを共有", "Share Diagnostic Log")))
                                } catch (t: Throwable) {
                                    Toast.makeText(context, tr("共有エラー: ${t.message}", "Share error: ${t.message}"), Toast.LENGTH_SHORT).show()
                                }
                            },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp)
                        ) { Text(tr("共有", "Share"), fontSize = 10.5.sp, color = AurallisColors.IceBlue) }
                        OutlinedButton(
                            onClick = {
                                clipboard.setText(AnnotatedString(diag))
                                Toast.makeText(context, tr("診断ログをコピーしました", "Diagnostic log copied"), Toast.LENGTH_SHORT).show()
                            },
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 4.dp)
                        ) { Text(tr("コピー", "Copy"), fontSize = 10.5.sp, color = AurallisColors.Amber) }
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(diag, color = AurallisColors.TextSecondary, fontSize = 9.sp, lineHeight = 13.sp, fontFamily = FontFamily.Monospace)
                }
            }

            // About, Self-Update & Developer Support
            AurallisCard(title = tr("ABOUT ＆ アップデート", "About & Updates")) {
                Text(
                    text = "Aurallis Core for Android",
                    color = AurallisColors.TextPrimary,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = "Version $currentVer • GNU GPLv3",
                    color = AurallisColors.Gold,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace
                )
                Text(
                    text = "64-Bit FP64 ARM64 NEON • Direct UAC2 USB Engine",
                    color = AurallisColors.TextMuted,
                    fontSize = 10.sp
                )
                Spacer(modifier = Modifier.height(10.dp))

                // In-app GitHub APK Self-Updater
                OutlinedButton(
                    onClick = { GitHubUpdater.checkForUpdates(context, silent = false) },
                    enabled = !updateState.checking && !updateState.downloading,
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
                ) {
                    Text(
                        text = if (updateState.checking) {
                            tr("GitHub を確認中...", "Checking GitHub...")
                        } else {
                            tr("GitHub からアップデートを確認", "Check GitHub for Updates")
                        },
                        color = AurallisColors.GoldBright,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }

                updateState.statusMessage?.let { msg ->
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = msg,
                        color = if (updateState.availableRelease != null || updateState.needInstallPermission) {
                            AurallisColors.Amber
                        } else {
                            AurallisColors.TextSecondary
                        },
                        fontSize = 11.sp,
                        lineHeight = 15.sp
                    )
                }

                if (updateState.downloading) {
                    Spacer(modifier = Modifier.height(6.dp))
                    LinearProgressIndicator(
                        progress = { updateState.downloadProgress.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(3.dp)),
                        color = AurallisColors.GoldBright,
                        trackColor = AurallisColors.BorderControl
                    )
                    Text(
                        text = "${(updateState.downloadProgress * 100f).roundToInt()}%",
                        color = AurallisColors.Gold,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(top = 3.dp)
                    )
                }

                updateState.availableRelease?.let { rel ->
                    Spacer(modifier = Modifier.height(8.dp))
                    Button(
                        onClick = { GitHubUpdater.downloadAndInstall(context, rel) },
                        enabled = !updateState.downloading,
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = AurallisColors.Emerald,
                            contentColor = AurallisColors.BgChassis
                        ),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
                    ) {
                        val sizeMb = if (rel.apkSizeBytes > 0) String.format(" (%.1f MB)", rel.apkSizeBytes / (1024.0 * 1024.0)) else ""
                        Text(tr("${rel.tagName} をダウンロード＆更新$sizeMb", "Download & Install ${rel.tagName}$sizeMb"), fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    }
                }

                HorizontalDivider(color = AurallisColors.BorderSubtle, modifier = Modifier.padding(vertical = 10.dp))

                Text(
                    text = tr(
                        "開発の継続・実機検証機材の拡充にご支援いただけると励みになります。",
                        "Your support helps sustain ongoing development and real-device DAC testing."
                    ),
                    color = AurallisColors.TextSecondary,
                    fontSize = 11.sp,
                    lineHeight = 16.sp
                )
                Spacer(modifier = Modifier.height(8.dp))
                Button(
                    onClick = {
                        try {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(GitHubUpdater.BOOTH_URL)))
                        } catch (_: Throwable) {}
                    },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = AurallisColors.Gold,
                        contentColor = AurallisColors.BgChassis
                    ),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp)
                ) {
                    Text(tr("BOOTH で開発者を支援", "Support Developer on BOOTH"), fontWeight = FontWeight.Bold, fontSize = 12.sp)
                }
                Text(
                    text = GitHubUpdater.BOOTH_URL,
                    color = AurallisColors.TextMuted,
                    fontSize = 10.sp,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.padding(top = 3.dp, bottom = 6.dp)
                )
                OutlinedButton(
                    onClick = {
                        try {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(GitHubUpdater.REPO_URL)))
                        } catch (_: Throwable) {}
                    },
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 7.dp)
                ) {
                    Text(tr("GitHub（Android 版）を開く", "Open GitHub (Android)"), color = AurallisColors.TextPrimary, fontSize = 11.sp)
                }
                Text(
                    text = GitHubUpdater.REPO_URL,
                    color = AurallisColors.TextMuted,
                    fontSize = 9.sp,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.padding(top = 3.dp)
                )
            }
        }
    }
}

// =========================================================================
// 2. MAIN PLAYER LIBRARY SCREEN (2-Col Albums, Artists, Songs, Hierarchy Folders)
// =========================================================================

@Composable
fun PlayerLibraryScreen(
    uiState: PlaybackUiState,
    settings: DspSettings,
    libraryState: PlayerLibraryState,
    onOpenDrawer: () -> Unit,
    onOpenSettings: (SettingsPage) -> Unit,
    onReturnToHome: () -> Unit = {},
    onScanLibrary: () -> Unit,
    onPickFolder: () -> Unit,
    onOpenSmb: () -> Unit
) {
    val activeView = libraryState.activeView
    val searchQuery = libraryState.searchQuery
    val showSearch = libraryState.showSearch
    val albumGridState = libraryState.albumGridState
    val artistListState = libraryState.artistListState
    val songListState = libraryState.songListState
    val folderListState = libraryState.folderListState
    val playlistListState = libraryState.playlistListState
    val selectedAlbum = libraryState.selectedAlbum
    val selectedArtist = libraryState.selectedArtist
    val selectedPlaylist = uiState.playlists.firstOrNull { it.id == libraryState.selectedPlaylistId }
    val currentFolderPath = libraryState.currentFolderPath

    // Modal dialog states for adding tracks/albums to playlists, metadata editing & playlist management
    val context = LocalContext.current
    var addToPlaylistTracks by remember { mutableStateOf<List<TrackItem>?>(null) }
    var addToPlaylistTitle by remember { mutableStateOf("") }
    var metadataEditTracks by remember { mutableStateOf<List<TrackItem>?>(null) }
    var metadataEditIsAlbum by remember { mutableStateOf(false) }
    var metadataEditTitle by remember { mutableStateOf("") }
    var showCreatePlaylistDialog by remember { mutableStateOf(false) }
    var renamePlaylistTarget by remember { mutableStateOf<UserPlaylist?>(null) }
    var deletePlaylistTarget by remember { mutableStateOf<UserPlaylist?>(null) }

    // M3U8 import / export / save states & SAF launchers
    var pendingM3uImportTargetId by remember { mutableStateOf<String?>(null) }
    var pendingM3uExportPlaylistId by remember { mutableStateOf<String?>(null) }
    var m3uImportReportDialog by remember { mutableStateOf<AudioPlaybackEngine.M3uImportReport?>(null) }
    var m3uMessageDialog by remember { mutableStateOf<Pair<String, String>?>(null) }

    val importM3uLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        val targetId = pendingM3uImportTargetId
        pendingM3uImportTargetId = null
        if (uri != null) {
            val report = AudioPlaybackEngine.importM3uPlaylist(context, uri, targetPlaylistId = targetId)
            if (report.success) {
                if (targetId == null && report.playlistId != null) {
                    libraryState.selectedPlaylistId = report.playlistId
                    libraryState.playlistEditing = false
                }
                if (report.unmatchedLocations.isNotEmpty() || report.matchedCount == 0) {
                    m3uImportReportDialog = report
                } else {
                    Toast.makeText(
                        context,
                        tr(
                            "「${report.playlistName}」を読み込みました（${report.matchedCount} 曲）",
                            "Imported \"${report.playlistName}\" (${report.matchedCount} songs)"
                        ),
                        Toast.LENGTH_SHORT
                    ).show()
                }
            } else {
                m3uMessageDialog = tr("M3U8 読込エラー", "M3U8 Import Error") to (report.errorMessage ?: tr("読み込みに失敗しました", "Import failed"))
            }
        }
    }

    val exportM3uLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("audio/x-mpegurl")
    ) { uri ->
        val plId = pendingM3uExportPlaylistId
        pendingM3uExportPlaylistId = null
        if (uri != null && plId != null) {
            val report = AudioPlaybackEngine.exportM3uPlaylist(context, plId, uri)
            if (report.success) {
                Toast.makeText(
                    context,
                    tr(
                        "「${report.playlistName}」を M3U8 に保存しました（${report.exportedCount} 曲）",
                        "Exported \"${report.playlistName}\" to M3U8 (${report.exportedCount} songs)"
                    ),
                    Toast.LENGTH_SHORT
                ).show()
            } else {
                m3uMessageDialog = tr("M3U8 保存エラー", "M3U8 Save Error") to (report.errorMessage ?: tr("保存に失敗しました", "Save failed"))
            }
        }
    }

    fun launchM3uImport(targetPlaylistId: String? = null) {
        pendingM3uImportTargetId = targetPlaylistId
        importM3uLauncher.launch(arrayOf("*/*"))
    }

    fun launchM3uExportAs(pl: UserPlaylist) {
        pendingM3uExportPlaylistId = pl.id
        exportM3uLauncher.launch(M3uPlaylistCodec.sanitizePlaylistFileName(pl.name))
    }

    fun savePlaylistM3u(pl: UserPlaylist) {
        val res = AudioPlaybackEngine.saveLinkedM3uPlaylist(context, pl.id)
        if (res.needsFilePicker) {
            launchM3uExportAs(pl)
        } else if (res.success) {
            Toast.makeText(
                context,
                tr(
                    "「${res.playlistName}」を M3U8 に上書き保存しました（${res.exportedCount} 曲）",
                    "Saved \"${res.playlistName}\" to M3U8 (${res.exportedCount} songs)"
                ),
                Toast.LENGTH_SHORT
            ).show()
        } else {
            m3uMessageDialog = tr("M3U8 保存エラー", "M3U8 Save Error") to (res.errorMessage ?: tr("保存に失敗しました", "Save failed"))
        }
    }

    val albumFilterPath = libraryState.albumFilterPath
    var albumFolderDropdownExpanded by remember { mutableStateOf(false) }

    val inFolderSubdir = (activeView == LibraryView.FOLDERS && currentFolderPath.isNotEmpty())
    val isFolderFilterView = (activeView == LibraryView.ALBUMS || activeView == LibraryView.ARTISTS || activeView == LibraryView.SONGS)
    val inAlbumFolderFilter = (isFolderFilterView && selectedAlbum == null && selectedArtist == null && albumFilterPath.isNotEmpty())
    val showHeaderBack = selectedAlbum != null || selectedArtist != null || selectedPlaylist != null || inFolderSubdir
    val canStepBack = showHeaderBack || albumFolderDropdownExpanded || inAlbumFolderFilter

    fun handleBack() {
        when {
            albumFolderDropdownExpanded -> albumFolderDropdownExpanded = false
            libraryState.selectedAlbum != null -> {
                libraryState.selectedAlbum = null
                if (libraryState.returnToHomeOnBack) {
                    libraryState.returnToHomeOnBack = false
                    onReturnToHome()
                }
            }
            libraryState.selectedArtist != null -> libraryState.selectedArtist = null
            libraryState.selectedPlaylistId != null -> {
                libraryState.selectedPlaylistId = null
                libraryState.playlistEditing = false
                if (libraryState.returnToHomeOnBack) {
                    libraryState.returnToHomeOnBack = false
                    onReturnToHome()
                }
            }
            inFolderSubdir -> libraryState.currentFolderPath = libraryState.currentFolderPath.dropLast(1)
            inAlbumFolderFilter -> libraryState.albumFilterPath = libraryState.albumFilterPath.dropLast(1)
        }
    }

    BackHandler(enabled = canStepBack) { handleBack() }

    // Only reset folder path when the root folder actually changes (NEVER when returning from HOME/CORE tabs!)
    LaunchedEffect(uiState.savedFolderLabel) {
        if (libraryState.lastRootLabel != null && libraryState.lastRootLabel != uiState.savedFolderLabel) {
            libraryState.currentFolderPath = emptyList()
            libraryState.albumFilterPath = emptyList()
        }
        libraryState.lastRootLabel = uiState.savedFolderLabel
    }

    val enabledSourceCount = remember(uiState.localFolders, uiState.smbServers, uiState.mediaStoreEnabled) {
        uiState.localFolders.count { it.enabled } +
            uiState.smbServers.count { it.enabled } +
            (if (uiState.mediaStoreEnabled) 1 else 0)
    }
    val isEnglish = AppLocale.isEnglish
    val sourceLabelById = remember(uiState.localFolders, uiState.smbServers, isEnglish) {
        buildMap<String, String> {
            uiState.localFolders.forEach { put(it.id, it.label) }
            uiState.smbServers.forEach { put(it.id, "NAS: ${it.displayTitle}") }
            put("media_store", tr("端末ライブラリ", "Device Library"))
        }
    }
    fun fullFolderPathOf(t: TrackItem): List<String> {
        val fallbackRoot = sourceLabelById[t.sourceId] ?: uiState.savedFolderLabel ?: tr("フォルダ", "Folder")
        return if (enabledSourceCount > 1) {
            if (t.relativePath.isNotEmpty()) t.relativePath else listOf(fallbackRoot)
        } else {
            listOf(fallbackRoot) + t.relativePath
        }
    }

    val albumFolderRoots = remember(uiState.tracks, enabledSourceCount, sourceLabelById, uiState.savedFolderLabel, isEnglish) {
        buildAlbumFolderTree(uiState.tracks) { fullFolderPathOf(it) }
    }

    // Filtered tracks
    val indexedTracks = remember(uiState.tracks, searchQuery) {
        val q = searchQuery.trim().lowercase()
        uiState.tracks.mapIndexedNotNull { idx, t ->
            if (q.isEmpty() ||
                t.title.lowercase().contains(q) ||
                t.artist.lowercase().contains(q) ||
                t.album.lowercase().contains(q) ||
                t.folderName.lowercase().contains(q)
            ) idx to t else null
        }
    }

    val allAlbums = remember(indexedTracks) {
        indexedTracks
            .groupBy { (_, t) -> t.album.ifBlank { t.folderName.ifBlank { "Single / Unknown" } } }
            .map { (albumName, entries) ->
                val sorted = entries.sortedWith(
                    compareBy<Pair<Int, TrackItem>> {
                        if (it.second.discNumber > 0) it.second.discNumber else 0
                    }.thenBy {
                        if (it.second.trackNumber > 0) it.second.trackNumber else Int.MAX_VALUE
                    }.thenBy {
                        it.second.cueStartSec
                    }.thenBy {
                        it.second.fileName.lowercase()
                    }
                )
                val first = sorted.first().second
                val albumArtists = sorted.mapNotNull { it.second.albumArtist.takeIf { a -> a.isNotBlank() } }
                val distinctArtists = sorted.mapNotNull { it.second.artist.takeIf { a -> a.isNotBlank() } }.distinctBy { it.lowercase() }
                val resolvedArtist = when {
                    albumArtists.isNotEmpty() -> albumArtists.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key ?: albumArtists.first()
                    distinctArtists.size == 1 -> distinctArtists.first()
                    distinctArtists.size > 1 -> "Various Artists"
                    else -> "Unknown Artist"
                }
                AlbumGroup(
                    name = albumName,
                    artist = resolvedArtist,
                    coverTrack = first,
                    trackIndices = sorted.map { it.first },
                    isHiRes = sorted.any { it.second.isHiRes },
                    isDsd = sorted.any { it.second.isDsd }
                )
            }
            .sortedBy { it.name.lowercase() }
    }

    val folderFilteredTracks = remember(indexedTracks, albumFilterPath, enabledSourceCount, sourceLabelById, uiState.savedFolderLabel, isEnglish) {
        if (albumFilterPath.isEmpty()) {
            indexedTracks
        } else {
            indexedTracks.filter { (_, t) ->
                val fp = fullFolderPathOf(t)
                fp.size >= albumFilterPath.size && fp.take(albumFilterPath.size) == albumFilterPath
            }
        }
    }

    val albums = remember(allAlbums, folderFilteredTracks, albumFilterPath) {
        if (albumFilterPath.isEmpty()) {
            allAlbums
        } else {
            folderFilteredTracks
                .groupBy { (_, t) -> t.album.ifBlank { t.folderName.ifBlank { "Single / Unknown" } } }
                .map { (albumName, entries) ->
                    val sorted = entries.sortedWith(
                        compareBy<Pair<Int, TrackItem>> {
                            if (it.second.discNumber > 0) it.second.discNumber else 0
                        }.thenBy {
                            if (it.second.trackNumber > 0) it.second.trackNumber else Int.MAX_VALUE
                        }.thenBy {
                            it.second.cueStartSec
                        }.thenBy {
                            it.second.fileName.lowercase()
                        }
                    )
                    val first = sorted.first().second
                    val albumArtists = sorted.mapNotNull { it.second.albumArtist.takeIf { a -> a.isNotBlank() } }
                    val distinctArtists = sorted.mapNotNull { it.second.artist.takeIf { a -> a.isNotBlank() } }.distinctBy { it.lowercase() }
                    val resolvedArtist = when {
                        albumArtists.isNotEmpty() -> albumArtists.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key ?: albumArtists.first()
                        distinctArtists.size == 1 -> distinctArtists.first()
                        distinctArtists.size > 1 -> "Various Artists"
                        else -> "Unknown Artist"
                    }
                    AlbumGroup(
                        name = albumName,
                        artist = resolvedArtist,
                        coverTrack = first,
                        trackIndices = sorted.map { it.first },
                        isHiRes = sorted.any { it.second.isHiRes },
                        isDsd = sorted.any { it.second.isDsd }
                    )
                }
                .sortedBy { it.name.lowercase() }
        }
    }

    val allArtists = remember(indexedTracks) {
        indexedTracks
            .groupBy { (_, t) -> t.artist.ifBlank { t.albumArtist.ifBlank { "Unknown Artist" } } }
            .map { (name, entries) ->
                val sorted = entries.sortedWith(
                    compareBy<Pair<Int, TrackItem>> {
                        it.second.album.ifBlank { it.second.folderName }.lowercase()
                    }.thenBy {
                        if (it.second.discNumber > 0) it.second.discNumber else 0
                    }.thenBy {
                        if (it.second.trackNumber > 0) it.second.trackNumber else Int.MAX_VALUE
                    }.thenBy {
                        it.second.cueStartSec
                    }.thenBy {
                        it.second.fileName.lowercase()
                    }
                )
                ArtistGroup(
                    name = name,
                    coverTrack = sorted.first().second,
                    trackIndices = sorted.map { it.first }
                )
            }
            .sortedBy { it.name.lowercase() }
    }

    val artists = remember(allArtists, folderFilteredTracks, albumFilterPath) {
        if (albumFilterPath.isEmpty()) {
            allArtists
        } else {
            folderFilteredTracks
                .groupBy { (_, t) -> t.artist.ifBlank { t.albumArtist.ifBlank { "Unknown Artist" } } }
                .map { (name, entries) ->
                    val sorted = entries.sortedWith(
                        compareBy<Pair<Int, TrackItem>> {
                            it.second.album.ifBlank { it.second.folderName }.lowercase()
                        }.thenBy {
                            if (it.second.discNumber > 0) it.second.discNumber else 0
                        }.thenBy {
                            if (it.second.trackNumber > 0) it.second.trackNumber else Int.MAX_VALUE
                        }.thenBy {
                            it.second.cueStartSec
                        }.thenBy {
                            it.second.fileName.lowercase()
                        }
                    )
                    ArtistGroup(
                        name = name,
                        coverTrack = sorted.first().second,
                        trackIndices = sorted.map { it.first }
                    )
                }
                .sortedBy { it.name.lowercase() }
        }
    }

    // Keep selectedAlbum / selectedArtist synced with live library updates (e.g. after tag editing or SMB backfill)
    val liveSelectedAlbum = selectedAlbum?.let { sel ->
        allAlbums.firstOrNull { it.name == sel.name } ?: sel
    }
    val liveSelectedArtist = selectedArtist?.let { sel ->
        allArtists.firstOrNull { it.name == sel.name } ?: sel
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Top header bar (consistent top-right "← 戻る" on detail pages, ≡ on root list)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(AurallisColors.BgHeader)
                .statusBarsPadding()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (!showHeaderBack) {
                // ≡ Hamburger button
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(AurallisColors.BgControl)
                        .border(1.dp, AurallisColors.BorderSubtle, RoundedCornerShape(10.dp))
                        .clickable { onOpenDrawer() },
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "≡",
                        color = AurallisColors.GoldBright,
                        fontSize = 22.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
                Spacer(modifier = Modifier.width(12.dp))
            } else {
                Spacer(modifier = Modifier.width(4.dp))
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = when {
                        selectedAlbum != null -> selectedAlbum.name
                        selectedArtist != null -> selectedArtist.name
                        selectedPlaylist != null -> selectedPlaylist.name
                        inFolderSubdir -> currentFolderPath.last()
                        else -> "Aurallis Core Player"
                    },
                    color = AurallisColors.TextPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.4.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = if (uiState.isScanning) {
                        uiState.scanStatusMessage ?: tr("ライブラリをスキャン中...", "Scanning library...")
                    } else if (uiState.usbDacName != null && uiState.usbPermissionGranted) {
                        tr(
                            "${activeView.label} • ${uiState.tracks.size} 曲 • ${uiState.usbDacName}",
                            "${activeView.label} • ${uiState.tracks.size} songs • ${uiState.usbDacName}"
                        )
                    } else {
                        tr(
                            "${activeView.label} • ${uiState.tracks.size} 曲",
                            "${activeView.label} • ${uiState.tracks.size} songs"
                        )
                    },
                    color = AurallisColors.Gold,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (showHeaderBack) {
                Spacer(modifier = Modifier.width(8.dp))
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(AurallisColors.BgControl)
                        .border(0.75.dp, AurallisColors.BorderControl, RoundedCornerShape(8.dp))
                        .clickable { handleBack() }
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = tr("← 戻る", "← Back"),
                        color = AurallisColors.GoldBright,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            } else {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (showSearch) AurallisColors.GoldDarkBg else AurallisColors.BgControl)
                            .border(
                                1.dp,
                                if (showSearch) AurallisColors.Gold else AurallisColors.BorderSubtle,
                                RoundedCornerShape(10.dp)
                            )
                            .clickable {
                                libraryState.showSearch = !libraryState.showSearch
                                if (!libraryState.showSearch) libraryState.searchQuery = ""
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Text("⌕", color = AurallisColors.GoldBright, fontSize = 18.sp)
                    }
                    Box(
                        modifier = Modifier
                            .size(38.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(AurallisColors.BgControl)
                            .border(1.dp, AurallisColors.BorderSubtle, RoundedCornerShape(10.dp))
                            .clickable { onOpenSettings(SettingsPage.ROOT) },
                        contentAlignment = Alignment.Center
                    ) {
                        SettingsGearIcon(color = AurallisColors.TextSecondary, modifier = Modifier.size(19.dp))
                    }
                }
            }
        }

        // PC-style Amber Mutual Exclusion Banner while UPnP AV Renderer is active
        if (uiState.upnpEnabled) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(AurallisColors.AmberBg)
                    .border(0.75.dp, AurallisColors.AmberBorder)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                    Text(
                        text = tr("UPnP レンダラー稼働中（内蔵プレーヤー排他）", "UPnP Renderer Active (Built-in Player Exclusive)"),
                        color = AurallisColors.Amber,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = uiState.upnpTrack?.let { tr("再生中: ${it.title}", "Now Playing: ${it.title}") }
                            ?: tr("内蔵プレーヤーを使うには UPnP を停止してください", "Stop UPnP to use the built-in player"),
                        color = AurallisColors.TextSecondary,
                        fontSize = 10.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Button(
                    onClick = { AudioPlaybackEngine.setUpnpRendererEnabled(false) },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = AurallisColors.Amber,
                        contentColor = AurallisColors.BgChassis
                    ),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Text(tr("UPnP 停止", "Stop UPnP"), fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }
            }
        }

        // Optional Search Bar
        if (showSearch && selectedAlbum == null && selectedArtist == null && selectedPlaylist == null) {
            OutlinedTextField(
                value = searchQuery,
                onValueChange = { libraryState.searchQuery = it },
                placeholder = { Text(tr("曲名・アルバム・アーティストで絞り込み", "Filter by song, album, or artist"), color = AurallisColors.TextMuted, fontSize = 13.sp) },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 6.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = AurallisColors.Gold,
                    unfocusedBorderColor = AurallisColors.BorderControl,
                    focusedTextColor = AurallisColors.TextPrimary,
                    unfocusedTextColor = AurallisColors.TextPrimary,
                    focusedContainerColor = AurallisColors.BgCard,
                    unfocusedContainerColor = AurallisColors.BgCard
                )
            )
        }

        // Top library tabs removed (view selection lives cleanly inside the left ≡ menu)
        HorizontalDivider(color = AurallisColors.BorderSubtle, thickness = 1.dp)

        // Content area
        if (uiState.tracks.isEmpty() && activeView != LibraryView.PLAYLISTS) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(24.dp),
                contentAlignment = Alignment.Center
            ) {
                AurallisCard(title = "Aurallis Core Player") {
                    Text(
                        text = tr(
                            "音楽ファイルがまだ読み込まれていません。\n下のボタンまたは左上の ≡ メニューから読み込んでください。",
                            "No music files loaded yet.\nAdd a folder below or open the top-left ≡ menu."
                        ),
                        color = AurallisColors.TextSecondary,
                        fontSize = 13.sp,
                        lineHeight = 20.sp
                    )
                    Spacer(modifier = Modifier.height(14.dp))
                    Button(
                        onClick = onPickFolder,
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = AurallisColors.Gold,
                            contentColor = AurallisColors.BgChassis
                        )
                    ) {
                        Text(tr("音楽フォルダを選択（microSD / 内蔵）", "Select Music Folder (microSD / Internal)"), fontWeight = FontWeight.Bold)
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = onOpenSmb,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            ServerIcon(color = AurallisColors.IceBlue, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(tr("NAS / SMB 共有フォルダに接続", "Connect to NAS / SMB Share"), color = AurallisColors.IceBlue, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = onScanLibrary,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(tr("端末ライブラリを自動スキャン", "Auto-Scan Device Library"), color = AurallisColors.TextPrimary)
                    }
                }
            }
        } else if (liveSelectedAlbum != null) {
            AlbumDetailView(
                album = liveSelectedAlbum,
                tracks = uiState.tracks,
                currentIndex = uiState.currentIndex,
                favoriteKeys = uiState.favoriteKeys,
                onOpenAddToPlaylist = { list, title ->
                    addToPlaylistTracks = list
                    addToPlaylistTitle = title
                },
                onOpenEditMetadata = { list, isAlbum, title ->
                    metadataEditTracks = list
                    metadataEditIsAlbum = isAlbum
                    metadataEditTitle = title
                }
            )
        } else if (liveSelectedArtist != null) {
            GroupTrackListView(
                title = liveSelectedArtist.name,
                subtitle = tr("${liveSelectedArtist.trackIndices.size} 曲", "${liveSelectedArtist.trackIndices.size} songs"),
                coverTrack = liveSelectedArtist.coverTrack,
                trackIndices = liveSelectedArtist.trackIndices,
                tracks = uiState.tracks,
                currentIndex = uiState.currentIndex,
                favoriteKeys = uiState.favoriteKeys,
                onOpenAddToPlaylist = { list, title ->
                    addToPlaylistTracks = list
                    addToPlaylistTitle = title
                },
                onOpenEditMetadata = { track ->
                    metadataEditTracks = listOf(track)
                    metadataEditIsAlbum = false
                    metadataEditTitle = track.title
                }
            )
        } else if (selectedPlaylist != null) {
            PlaylistDetailView(
                playlist = selectedPlaylist,
                tracks = uiState.tracks,
                currentIndex = uiState.currentIndex,
                favoriteKeys = uiState.favoriteKeys,
                editing = libraryState.playlistEditing,
                onToggleEditing = { libraryState.playlistEditing = !libraryState.playlistEditing },
                onSaveM3u = { savePlaylistM3u(selectedPlaylist) },
                onExportM3u = { launchM3uExportAs(selectedPlaylist) },
                onImportM3uInto = { launchM3uImport(selectedPlaylist.id) },
                onOpenAddToPlaylist = { list, title ->
                    addToPlaylistTracks = list
                    addToPlaylistTitle = title
                },
                onOpenEditMetadata = { track ->
                    metadataEditTracks = listOf(track)
                    metadataEditIsAlbum = false
                    metadataEditTitle = track.title
                }
            )
        } else {
            when (activeView) {
                LibraryView.ALBUMS -> {
                    // Pinch-zoomable 2..6-column square Album Art Grid with compact top folder hierarchy selector
                    val albumCols = settings.albumGridColumns.coerceIn(2, 6)
                    val currentColsState by rememberUpdatedState(albumCols)
                    var zoomBadgeVisible by remember { mutableStateOf(false) }
                    var zoomBadgeToken by remember { mutableIntStateOf(0) }
                    LaunchedEffect(zoomBadgeToken) {
                        if (zoomBadgeToken > 0) {
                            zoomBadgeVisible = true
                            delay(1300)
                            zoomBadgeVisible = false
                        }
                    }

                    Column(modifier = Modifier.fillMaxSize()) {
                        if (albumFolderRoots.isNotEmpty()) {
                            AlbumFolderFilterBar(
                                roots = albumFolderRoots,
                                selectedPath = albumFilterPath,
                                expanded = albumFolderDropdownExpanded,
                                totalTrackCount = uiState.tracks.size,
                                onToggleExpanded = { albumFolderDropdownExpanded = !albumFolderDropdownExpanded },
                                onSelectPath = { nextPath ->
                                    libraryState.albumFilterPath = nextPath
                                    albumFolderDropdownExpanded = false
                                },
                                onStepBack = {
                                    libraryState.albumFilterPath = libraryState.albumFilterPath.dropLast(1)
                                }
                            )
                        }

                    BoxWithConstraints(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f)
                            .pointerInput(Unit) {
                                awaitEachGesture {
                                    var zoomAccum = 1f
                                    var pinching = false
                                    while (true) {
                                        val event = awaitPointerEvent(PointerEventPass.Initial)
                                        val pressed = event.changes.filter { it.pressed }
                                        if (pressed.isEmpty()) break
                                        if (pressed.size >= 2) {
                                            val zoom = event.calculateZoom()
                                            if (zoom.isFinite() && zoom > 0f && abs(zoom - 1f) > 0.002f) {
                                                zoomAccum *= zoom
                                                if (!pinching && abs(zoomAccum - 1f) > 0.04f) {
                                                    pinching = true
                                                }
                                                if (pinching) {
                                                    event.changes.forEach { it.consume() }
                                                    val cur = currentColsState
                                                    if (zoomAccum <= 0.78f && cur < 6) {
                                                        AudioPlaybackEngine.updateAlbumGridColumns(cur + 1)
                                                        zoomAccum = 1f
                                                        zoomBadgeToken++
                                                    } else if (zoomAccum >= 1.28f && cur > 2) {
                                                        AudioPlaybackEngine.updateAlbumGridColumns(cur - 1)
                                                        zoomAccum = 1f
                                                        zoomBadgeToken++
                                                    }
                                                }
                                            }
                                        } else if (pinching) {
                                            // Consume trailing finger lift so pinching never triggers an accidental album tap
                                            event.changes.forEach { it.consume() }
                                        }
                                    }
                                }
                            }
                    ) {
                        val gridSpacing = when {
                            albumCols <= 2 -> 12.dp
                            albumCols == 3 -> 9.dp
                            albumCols == 4 -> 7.dp
                            else -> 5.dp
                        }
                        val cardPad = when {
                            albumCols <= 2 -> 8.dp
                            albumCols == 3 -> 6.dp
                            albumCols == 4 -> 5.dp
                            else -> 4.dp
                        }
                        val cardCorner = when {
                            albumCols <= 2 -> 12.dp
                            albumCols == 3 -> 10.dp
                            else -> 8.dp
                        }
                        val availW = (maxWidth - 12.dp - 22.dp - gridSpacing * (albumCols - 1)).coerceAtLeast(100.dp)
                        val cellWidthDp = availW / albumCols
                        val showOverlayActions = cellWidthDp >= 98.dp
                        val actionBtnSize = if (cellWidthDp >= 135.dp) 28.dp else 22.dp
                        val actionIconSize = if (cellWidthDp >= 135.dp) 15.dp else 12.dp
                        val actionPad = if (cellWidthDp >= 135.dp) 5.dp else 3.dp
                        val showHiResBadge = cellWidthDp >= 78.dp
                        val titleSp = when {
                            cellWidthDp >= 135.dp -> 13.sp
                            cellWidthDp >= 98.dp -> 11.sp
                            else -> 10.sp
                        }
                        val showArtistRow = cellWidthDp >= 82.dp
                        val showTrackCount = cellWidthDp >= 115.dp

                        LazyVerticalGrid(
                            state = albumGridState,
                            columns = GridCells.Fixed(albumCols),
                            contentPadding = PaddingValues(start = 12.dp, top = 12.dp, end = 22.dp, bottom = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(gridSpacing),
                            verticalArrangement = Arrangement.spacedBy(gridSpacing + 2.dp),
                            modifier = Modifier.fillMaxSize()
                        ) {
                            items(albums, key = { it.name }) { album ->
                                val isPlayingAlbum = uiState.currentIndex in album.trackIndices
                                val isFavAlbum = AudioPlaybackEngine.isFavoriteAlbum(album, uiState.tracks)
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(cardCorner))
                                        .background(AurallisColors.BgCard)
                                        .border(
                                            1.dp,
                                            if (isPlayingAlbum) AurallisColors.Gold else AurallisColors.BorderSubtle,
                                            RoundedCornerShape(cardCorner)
                                        )
                                        .clickable { libraryState.selectedAlbum = album }
                                        .padding(cardPad)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .aspectRatio(1f)
                                    ) {
                                        TrackArtwork(
                                            track = album.coverTrack,
                                            highRes = false,
                                            cornerRadius = (cardCorner - 3.dp).coerceAtLeast(4.dp),
                                            borderColor = if (isPlayingAlbum) AurallisColors.GoldDim else AurallisColors.BorderOled,
                                            modifier = Modifier.fillMaxSize()
                                        )
                                        if (showOverlayActions) {
                                            // Top-Right: ⋮ Album contextual menu (Playlist / Local Metadata Edit)
                                            var albumCardMenuOpen by remember(album.name) { mutableStateOf(false) }
                                            val albumTracksForMenu = remember(album.trackIndices, uiState.tracks) {
                                                album.trackIndices.mapNotNull { uiState.tracks.getOrNull(it) }
                                            }
                                            val canEditAlbumLocal = remember(albumTracksForMenu) {
                                                albumTracksForMenu.any { !it.isSmb && !it.isCueTrack }
                                            }
                                            Box(
                                                modifier = Modifier
                                                    .align(Alignment.TopEnd)
                                                    .padding(actionPad)
                                            ) {
                                                Box(
                                                    modifier = Modifier
                                                        .size(actionBtnSize)
                                                        .clip(CircleShape)
                                                        .background(AurallisColors.BgOled.copy(alpha = 0.78f))
                                                        .border(0.75.dp, AurallisColors.BorderControl, CircleShape)
                                                        .clickable { albumCardMenuOpen = true },
                                                    contentAlignment = Alignment.Center
                                                ) {
                                                    MoreVertIcon(color = AurallisColors.TextPrimary, modifier = Modifier.size(actionIconSize))
                                                }
                                                DropdownMenu(
                                                    expanded = albumCardMenuOpen,
                                                    onDismissRequest = { albumCardMenuOpen = false },
                                                    modifier = Modifier.background(AurallisColors.BgDialog)
                                                ) {
                                                    DropdownMenuItem(
                                                        text = { Text(tr("再生リストに追加", "Add to Queue"), color = AurallisColors.TextPrimary, fontSize = 13.sp) },
                                                        onClick = {
                                                            albumCardMenuOpen = false
                                                            val added = AudioPlaybackEngine.addTracksToQueue(albumTracksForMenu)
                                                            Toast.makeText(
                                                                context,
                                                                if (added > 0) {
                                                                    tr("再生リストに $added 曲を追加しました", "Added $added songs to Queue")
                                                                } else {
                                                                    tr("すでに再生リストに入っています", "Already in Queue")
                                                                },
                                                                Toast.LENGTH_SHORT
                                                            ).show()
                                                        }
                                                    )
                                                    DropdownMenuItem(
                                                        text = { Text(tr("プレイリストに追加...", "Add to Playlist..."), color = AurallisColors.TextPrimary, fontSize = 13.sp) },
                                                        onClick = {
                                                            albumCardMenuOpen = false
                                                            addToPlaylistTracks = albumTracksForMenu
                                                            addToPlaylistTitle = album.name
                                                        }
                                                    )
                                                    if (canEditAlbumLocal) {
                                                        DropdownMenuItem(
                                                            text = { Text(tr("メタ情報を編集...", "Edit Metadata..."), color = AurallisColors.GoldBright, fontSize = 13.sp, fontWeight = FontWeight.SemiBold) },
                                                            onClick = {
                                                                albumCardMenuOpen = false
                                                                metadataEditTracks = albumTracksForMenu
                                                                metadataEditIsAlbum = true
                                                                metadataEditTitle = album.name
                                                            }
                                                        )
                                                    }
                                                }
                                            }
                                            // Bottom-Right: Favorite Heart button
                                            Box(
                                                modifier = Modifier
                                                    .align(Alignment.BottomEnd)
                                                    .padding(actionPad)
                                                    .size(actionBtnSize)
                                                    .clip(CircleShape)
                                                    .background(AurallisColors.BgOled.copy(alpha = 0.78f))
                                                    .border(
                                                        0.75.dp,
                                                        if (isFavAlbum) AurallisColors.Gold else AurallisColors.BorderControl,
                                                        CircleShape
                                                    )
                                                    .clickable { AudioPlaybackEngine.toggleFavoriteAlbum(album) },
                                                contentAlignment = Alignment.Center
                                            ) {
                                                HeartIcon(
                                                    filled = isFavAlbum,
                                                    color = if (isFavAlbum) AurallisColors.GoldBright else AurallisColors.TextPrimary,
                                                    modifier = Modifier.size(actionIconSize)
                                                )
                                            }
                                        }
                                        // Bottom-Left: DSD (green) or Hi-Res (gold) badge
                                        if (album.isDsd && showHiResBadge) {
                                            DsdBadge(
                                                modifier = Modifier
                                                    .align(Alignment.BottomStart)
                                                    .padding(actionPad)
                                            )
                                        } else if (album.isHiRes && showHiResBadge) {
                                            HiResBadge(
                                                modifier = Modifier
                                                    .align(Alignment.BottomStart)
                                                    .padding(actionPad)
                                            )
                                        }
                                    }
                                    Spacer(modifier = Modifier.height(if (cellWidthDp >= 110.dp) 7.dp else 4.dp))
                                    Text(
                                        text = album.name,
                                        color = if (isPlayingAlbum) AurallisColors.GoldBright else AurallisColors.TextPrimary,
                                        fontSize = titleSp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    if (showArtistRow) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                text = album.artist,
                                                color = AurallisColors.TextSecondary,
                                                fontSize = if (cellWidthDp >= 135.dp) 11.sp else 9.sp,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                modifier = Modifier.weight(1f)
                                            )
                                            if (showTrackCount) {
                                                Text(
                                                    text = tr("${album.trackIndices.size}曲", "${album.trackIndices.size} trk"),
                                                    color = AurallisColors.TextMuted,
                                                    fontSize = 10.sp
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        FastGridScrollbar(
                            state = albumGridState,
                            totalItems = albums.size,
                            columns = albumCols,
                            modifier = Modifier.align(Alignment.CenterEnd)
                        )
                        // Brief floating indicator pill while pinch-zooming columns
                        androidx.compose.animation.AnimatedVisibility(
                            visible = zoomBadgeVisible,
                            enter = fadeIn(),
                            exit = fadeOut(),
                            modifier = Modifier
                                .align(Alignment.TopCenter)
                                .padding(top = 12.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(18.dp))
                                    .background(AurallisColors.BgHeader.copy(alpha = 0.94f))
                                    .border(1.dp, AurallisColors.Gold, RoundedCornerShape(18.dp))
                                    .padding(horizontal = 14.dp, vertical = 6.dp)
                            ) {
                                Text(
                                    text = tr("アルバム表示：${albumCols} 列", "Albums: $albumCols cols"),
                                    color = AurallisColors.GoldBright,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Bold,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                        }
                    }
                    }
                }

                LibraryView.ARTISTS -> {
                    Column(modifier = Modifier.fillMaxSize()) {
                        if (albumFolderRoots.isNotEmpty()) {
                            AlbumFolderFilterBar(
                                roots = albumFolderRoots,
                                selectedPath = albumFilterPath,
                                expanded = albumFolderDropdownExpanded,
                                totalTrackCount = uiState.tracks.size,
                                onToggleExpanded = { albumFolderDropdownExpanded = !albumFolderDropdownExpanded },
                                onSelectPath = { nextPath ->
                                    libraryState.albumFilterPath = nextPath
                                    albumFolderDropdownExpanded = false
                                },
                                onStepBack = {
                                    libraryState.albumFilterPath = libraryState.albumFilterPath.dropLast(1)
                                }
                            )
                        }
                        Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                            LazyColumn(
                                state = artistListState,
                                contentPadding = PaddingValues(start = 12.dp, top = 12.dp, end = 22.dp, bottom = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.fillMaxSize()
                            ) {
                                items(artists, key = { it.name }) { artist ->
                                    val isPlaying = uiState.currentIndex in artist.trackIndices
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(10.dp))
                                            .background(AurallisColors.BgCard)
                                            .border(
                                                1.dp,
                                                if (isPlaying) AurallisColors.Gold else AurallisColors.BorderSubtle,
                                                RoundedCornerShape(10.dp)
                                            )
                                            .clickable { libraryState.selectedArtist = artist }
                                            .padding(10.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        TrackArtwork(
                                            track = artist.coverTrack,
                                            cornerRadius = 24.dp,
                                            modifier = Modifier.size(46.dp)
                                        )
                                        Spacer(modifier = Modifier.width(12.dp))
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = artist.name,
                                                color = if (isPlaying) AurallisColors.GoldBright else AurallisColors.TextPrimary,
                                                fontSize = 14.sp,
                                                fontWeight = FontWeight.SemiBold,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Text(
                                                text = tr("${artist.trackIndices.size} 曲", "${artist.trackIndices.size} songs"),
                                                color = AurallisColors.TextMuted,
                                                fontSize = 11.sp
                                            )
                                        }
                                        Text("›", color = AurallisColors.GoldDim, fontSize = 20.sp)
                                    }
                                }
                            }
                            FastListScrollbar(
                                state = artistListState,
                                totalItems = artists.size,
                                modifier = Modifier.align(Alignment.CenterEnd)
                            )
                        }
                    }
                }

                LibraryView.SONGS -> {
                    val songQueue = remember(folderFilteredTracks) { folderFilteredTracks.map { it.first } }
                    Column(modifier = Modifier.fillMaxSize()) {
                        if (albumFolderRoots.isNotEmpty()) {
                            AlbumFolderFilterBar(
                                roots = albumFolderRoots,
                                selectedPath = albumFilterPath,
                                expanded = albumFolderDropdownExpanded,
                                totalTrackCount = uiState.tracks.size,
                                onToggleExpanded = { albumFolderDropdownExpanded = !albumFolderDropdownExpanded },
                                onSelectPath = { nextPath ->
                                    libraryState.albumFilterPath = nextPath
                                    albumFolderDropdownExpanded = false
                                },
                                onStepBack = {
                                    libraryState.albumFilterPath = libraryState.albumFilterPath.dropLast(1)
                                }
                            )
                        }
                        Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                            LazyColumn(
                                state = songListState,
                                contentPadding = PaddingValues(start = 10.dp, top = 8.dp, end = 22.dp, bottom = 8.dp),
                                modifier = Modifier.fillMaxSize()
                            ) {
                                items(folderFilteredTracks, key = { it.first }) { (idx, track) ->
                                    val isFav = track.stableKey in uiState.favoriteKeys || track.uri.toString() in uiState.favoriteKeys
                                    TrackRowItem(
                                        track = track,
                                        active = idx == uiState.currentIndex,
                                        indexBadge = null,
                                        showArtwork = true,
                                        isFavorite = isFav,
                                        onToggleFavorite = { AudioPlaybackEngine.toggleFavoriteTrack(track) },
                                        onMoreClick = {
                                            addToPlaylistTracks = listOf(track)
                                            addToPlaylistTitle = track.title
                                        },
                                        onEditMetadata = if (!track.isSmb && !track.isCueTrack) {
                                            {
                                                metadataEditTracks = listOf(track)
                                                metadataEditIsAlbum = false
                                                metadataEditTitle = track.title
                                            }
                                        } else null,
                                        onClick = { AudioPlaybackEngine.playIndex(idx, queueIndices = songQueue) }
                                    )
                                }
                            }
                            FastListScrollbar(
                                state = songListState,
                                totalItems = folderFilteredTracks.size,
                                modifier = Modifier.align(Alignment.CenterEnd)
                            )
                        }
                    }
                }

                LibraryView.FOLDERS -> {
                    HierarchicalFolderView(
                        rootLabel = uiState.savedFolderLabel ?: tr("ルート", "Root"),
                        currentPath = currentFolderPath,
                        folderListState = folderListState,
                        indexedTracks = indexedTracks,
                        currentIndex = uiState.currentIndex,
                        favoriteKeys = uiState.favoriteKeys,
                        onEnterSubfolder = { name -> libraryState.currentFolderPath = libraryState.currentFolderPath + name },
                        onNavigateBreadcrumb = { depth -> libraryState.currentFolderPath = libraryState.currentFolderPath.take(depth) },
                        onOpenAddToPlaylist = { list, title ->
                            addToPlaylistTracks = list
                            addToPlaylistTitle = title
                        },
                        onOpenEditMetadata = { track ->
                            metadataEditTracks = listOf(track)
                            metadataEditIsAlbum = false
                            metadataEditTitle = track.title
                        }
                    )
                }

                LibraryView.PLAYLISTS -> {
                    PlaylistListView(
                        playlists = uiState.playlists,
                        tracks = uiState.tracks,
                        listState = playlistListState,
                        onOpenPlaylist = { pl, editMode ->
                            libraryState.selectedPlaylistId = pl.id
                            libraryState.playlistEditing = editMode
                        },
                        onCreatePlaylist = { showCreatePlaylistDialog = true },
                        onImportM3uNew = { launchM3uImport(null) },
                        onSaveM3u = { savePlaylistM3u(it) },
                        onExportM3u = { launchM3uExportAs(it) },
                        onImportM3uInto = { launchM3uImport(it.id) },
                        onRenamePlaylist = { renamePlaylistTarget = it },
                        onDeletePlaylist = { deletePlaylistTarget = it }
                    )
                }
            }
        }
    }

    // Add-to-Playlist Dialog
    addToPlaylistTracks?.let { targetTracks ->
        AddToPlaylistDialog(
            title = addToPlaylistTitle,
            playlists = uiState.playlists,
            onDismiss = { addToPlaylistTracks = null },
            onSelectPlaylist = { pl ->
                AudioPlaybackEngine.addTracksToPlaylist(pl.id, targetTracks)
                addToPlaylistTracks = null
            },
            onCreateAndAdd = { newName ->
                AudioPlaybackEngine.createPlaylist(newName, targetTracks)
                addToPlaylistTracks = null
            }
        )
    }

    // Local Track / Album Metadata Editor Dialog
    metadataEditTracks?.let { targets ->
        LocalMetadataEditorDialog(
            headerTitle = metadataEditTitle,
            targets = targets,
            isAlbumMode = metadataEditIsAlbum,
            onDismiss = { metadataEditTracks = null },
            onSave = { req, onFinished ->
                AudioPlaybackEngine.editLocalTracksMetadata(context, targets, req) { msg ->
                    onFinished()
                    metadataEditTracks = null
                    if (metadataEditIsAlbum && !req.album.isNullOrBlank() && libraryState.selectedAlbum != null) {
                        libraryState.selectedAlbum = libraryState.selectedAlbum?.copy(name = req.album.trim())
                    }
                    Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
                }
            }
        )
    }

    // Create Playlist Dialog
    if (showCreatePlaylistDialog) {
        PlaylistNameDialog(
            title = tr("新しいプレイリスト", "New Playlist"),
            initialName = "",
            confirmLabel = tr("作成", "Create"),
            onDismiss = { showCreatePlaylistDialog = false },
            onConfirm = { name ->
                AudioPlaybackEngine.createPlaylist(name)
                showCreatePlaylistDialog = false
            }
        )
    }

    // Rename Playlist Dialog
    renamePlaylistTarget?.let { target ->
        PlaylistNameDialog(
            title = tr("プレイリスト名を変更", "Rename Playlist"),
            initialName = target.name,
            confirmLabel = tr("保存", "Save"),
            onDismiss = { renamePlaylistTarget = null },
            onConfirm = { name ->
                AudioPlaybackEngine.renamePlaylist(target.id, name)
                renamePlaylistTarget = null
            }
        )
    }

    // Delete Playlist Confirmation Dialog
    deletePlaylistTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { deletePlaylistTarget = null },
            containerColor = AurallisColors.BgDialog,
            title = { Text(tr("プレイリストを削除", "Delete Playlist"), color = AurallisColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold) },
            text = { Text(tr("「${target.name}」を削除しますか？", "Delete \"${target.name}\"?"), color = AurallisColors.TextSecondary, fontSize = 13.sp) },
            confirmButton = {
                TextButton(onClick = {
                    AudioPlaybackEngine.deletePlaylist(target.id)
                    if (libraryState.selectedPlaylistId == target.id) {
                        libraryState.selectedPlaylistId = null
                    }
                    deletePlaylistTarget = null
                }) { Text(tr("削除", "Delete"), color = AurallisColors.DangerRed, fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                TextButton(onClick = { deletePlaylistTarget = null }) {
                    Text(tr("キャンセル", "Cancel"), color = AurallisColors.TextSecondary)
                }
            }
        )
    }

    // M3U8 Import Summary Dialog (shown when some entries are not in the scanned library)
    m3uImportReportDialog?.let { report ->
        AlertDialog(
            onDismissRequest = { m3uImportReportDialog = null },
            containerColor = AurallisColors.BgDialog,
            title = {
                Text(
                    text = tr("M3U8 読込結果", "M3U8 Import Result"),
                    color = AurallisColors.GoldBright,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = tr(
                            "「${report.playlistName}」：${report.matchedCount} / ${report.totalEntries} 曲が一致しました。",
                            "\"${report.playlistName}\": matched ${report.matchedCount} of ${report.totalEntries} songs."
                        ),
                        color = AurallisColors.TextPrimary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    if (report.unmatchedLocations.isNotEmpty()) {
                        Text(
                            text = tr(
                                "ライブラリ未登録のためスキップされた曲（${report.unmatchedLocations.size} 件）：",
                                "Skipped songs not in library (${report.unmatchedLocations.size}):"
                            ),
                            color = AurallisColors.Amber,
                            fontSize = 11.5.sp
                        )
                        val preview = report.unmatchedLocations.take(6).joinToString("\n") {
                            "• " + it.replace('\\', '/').substringAfterLast('/')
                        }
                        val suffix = if (report.unmatchedLocations.size > 6) {
                            tr("\n…他 ${report.unmatchedLocations.size - 6} 件", "\n...and ${report.unmatchedLocations.size - 6} more")
                        } else ""
                        Text(
                            text = preview + suffix,
                            color = AurallisColors.TextSecondary,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            lineHeight = 16.sp
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { m3uImportReportDialog = null }) {
                    Text("OK", color = AurallisColors.GoldBright, fontWeight = FontWeight.Bold)
                }
            }
        )
    }

    // Generic M3U8 Error/Info Dialog
    m3uMessageDialog?.let { (title, message) ->
        AlertDialog(
            onDismissRequest = { m3uMessageDialog = null },
            containerColor = AurallisColors.BgDialog,
            title = { Text(title, color = AurallisColors.Amber, fontSize = 15.sp, fontWeight = FontWeight.Bold) },
            text = { Text(message, color = AurallisColors.TextSecondary, fontSize = 12.5.sp) },
            confirmButton = {
                TextButton(onClick = { m3uMessageDialog = null }) {
                    Text(tr("閉じる", "Close"), color = AurallisColors.GoldBright)
                }
            }
        )
    }
}

private data class AlbumFolderNode(
    val name: String,
    val path: List<String>,
    val trackCount: Int,
    val children: List<AlbumFolderNode>
)

private fun buildAlbumFolderTree(
    tracks: List<TrackItem>,
    pathOf: (TrackItem) -> List<String>
): List<AlbumFolderNode> {
    class MutableNode(val name: String, val path: List<String>) {
        var count = 0
        val children = LinkedHashMap<String, MutableNode>()
    }
    val roots = LinkedHashMap<String, MutableNode>()
    for (t in tracks) {
        val segs = pathOf(t).filter { it.isNotBlank() }
        if (segs.isEmpty()) continue
        var curMap = roots
        val accPath = ArrayList<String>(segs.size)
        for (seg in segs) {
            accPath.add(seg)
            val node = curMap.getOrPut(seg) { MutableNode(seg, accPath.toList()) }
            node.count++
            curMap = node.children
        }
    }
    fun freeze(m: MutableNode): AlbumFolderNode = AlbumFolderNode(
        name = m.name,
        path = m.path,
        trackCount = m.count,
        children = m.children.values.map { freeze(it) }.sortedBy { it.name.lowercase() }
    )
    return roots.values.map { freeze(it) }
}

@Composable
private fun AlbumFolderFilterBar(
    roots: List<AlbumFolderNode>,
    selectedPath: List<String>,
    expanded: Boolean,
    totalTrackCount: Int,
    onToggleExpanded: () -> Unit,
    onSelectPath: (List<String>) -> Unit,
    onStepBack: () -> Unit
) {
    val expandedKeys = remember { mutableStateMapOf<String, Boolean>() }

    // Ensure ancestor nodes of currently selected folder are expanded when opening dropdown
    LaunchedEffect(expanded, selectedPath) {
        if (expanded && selectedPath.size > 1) {
            for (d in 1 until selectedPath.size) {
                expandedKeys[selectedPath.take(d).joinToString("/")] = true
            }
        }
    }

    val currentLabel = if (selectedPath.isEmpty()) {
        tr("すべてのフォルダ", "All Folders")
    } else {
        selectedPath.joinToString(" / ")
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(AurallisColors.BgHeader.copy(alpha = 0.92f))
    ) {
        // Slim, unobtrusive current-folder bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 36.dp)
                .clickable { onToggleExpanded() }
                .padding(horizontal = 12.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            FolderIcon(
                color = if (selectedPath.isNotEmpty()) AurallisColors.GoldBright else AurallisColors.Gold,
                modifier = Modifier.size(15.dp)
            )
            Spacer(modifier = Modifier.width(7.dp))
            Text(
                text = currentLabel,
                color = if (selectedPath.isNotEmpty()) AurallisColors.GoldBright else AurallisColors.TextSecondary,
                fontSize = 12.sp,
                fontWeight = if (selectedPath.isNotEmpty()) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            if (selectedPath.isNotEmpty()) {
                Spacer(modifier = Modifier.width(6.dp))
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .background(AurallisColors.BgControl)
                        .border(0.75.dp, AurallisColors.BorderControl, RoundedCornerShape(6.dp))
                        .clickable { onStepBack() }
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = tr("← 戻る", "← Back"),
                        color = AurallisColors.GoldBright,
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }
            Spacer(modifier = Modifier.width(6.dp))
            Box(
                modifier = Modifier
                    .size(26.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(if (expanded) AurallisColors.GoldDarkBg else AurallisColors.BgControl)
                    .border(
                        0.75.dp,
                        if (expanded) AurallisColors.Gold else AurallisColors.BorderSubtle,
                        RoundedCornerShape(6.dp)
                    )
                    .clickable { onToggleExpanded() },
                contentAlignment = Alignment.Center
            ) {
                ChevronIcon(
                    up = expanded,
                    color = if (expanded) AurallisColors.GoldBright else AurallisColors.TextSecondary,
                    strokeWidthDp = 1.8.dp,
                    modifier = Modifier.size(12.dp)
                )
            }
        }

        // Expandable hierarchical folder picker panel
        AnimatedVisibility(
            visible = expanded,
            enter = androidx.compose.animation.expandVertically() + fadeIn(),
            exit = androidx.compose.animation.shrinkVertically() + fadeOut()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 310.dp)
                    .background(AurallisColors.BgCard)
                    .border(0.5.dp, AurallisColors.BorderSubtle)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                // Top row: "すべてのフォルダ" (clear filter) + back button when filtered
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(7.dp))
                        .background(
                            if (selectedPath.isEmpty()) AurallisColors.GoldDarkBg.copy(alpha = 0.72f)
                            else Color.Transparent
                        )
                        .clickable { onSelectPath(emptyList()) }
                        .padding(horizontal = 8.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = tr("すべてのフォルダ", "All Folders"),
                        color = if (selectedPath.isEmpty()) AurallisColors.GoldBright else AurallisColors.TextPrimary,
                        fontSize = 12.5.sp,
                        fontWeight = if (selectedPath.isEmpty()) FontWeight.Bold else FontWeight.Medium,
                        modifier = Modifier.weight(1f)
                    )
                    Text(
                        text = tr("${totalTrackCount}曲", "$totalTrackCount trk"),
                        color = AurallisColors.TextMuted,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }
                HorizontalDivider(color = AurallisColors.BorderSubtle.copy(alpha = 0.6f), modifier = Modifier.padding(vertical = 2.dp))

                // Recursive folder tree starting from each added parent folder
                roots.forEach { rootNode ->
                    AlbumFolderTreeRow(
                        node = rootNode,
                        depth = 0,
                        selectedPath = selectedPath,
                        expandedKeys = expandedKeys,
                        onSelectPath = onSelectPath
                    )
                }
            }
        }
        HorizontalDivider(color = AurallisColors.BorderSubtle, thickness = 0.5.dp)
    }
}

@Composable
private fun AlbumFolderTreeRow(
    node: AlbumFolderNode,
    depth: Int,
    selectedPath: List<String>,
    expandedKeys: MutableMap<String, Boolean>,
    onSelectPath: (List<String>) -> Unit
) {
    val nodeKey = node.path.joinToString("/")
    val isSelected = selectedPath == node.path
    val isNodeExpanded = expandedKeys[nodeKey] == true
    val hasChildren = node.children.isNotEmpty()

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = (depth * 18).dp)
            .clip(RoundedCornerShape(7.dp))
            .background(
                if (isSelected) AurallisColors.GoldDarkBg.copy(alpha = 0.72f)
                else Color.Transparent
            )
            .padding(end = 8.dp, top = 2.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // Left ▼ / ▶ hierarchy expand/collapse toggle button
        if (hasChildren) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .clickable { expandedKeys[nodeKey] = !isNodeExpanded },
                contentAlignment = Alignment.Center
            ) {
                Canvas(modifier = Modifier.size(10.dp)) {
                    val w = size.width
                    val h = size.height
                    val p = Path()
                    if (isNodeExpanded) {
                        // Down-pointing triangle ▼
                        p.moveTo(w * 0.12f, h * 0.28f)
                        p.lineTo(w * 0.88f, h * 0.28f)
                        p.lineTo(w * 0.50f, h * 0.78f)
                        p.close()
                    } else {
                        // Right-pointing triangle ▶
                        p.moveTo(w * 0.28f, h * 0.12f)
                        p.lineTo(w * 0.78f, h * 0.50f)
                        p.lineTo(w * 0.28f, h * 0.88f)
                        p.close()
                    }
                    drawPath(p, color = if (isNodeExpanded) AurallisColors.GoldBright else AurallisColors.TextSecondary)
                }
            }
        } else {
            Spacer(modifier = Modifier.width(28.dp))
        }

        // Tapping folder name selects this folder and closes dropdown!
        Row(
            modifier = Modifier
                .weight(1f)
                .clip(RoundedCornerShape(6.dp))
                .clickable { onSelectPath(node.path) }
                .padding(horizontal = 4.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            FolderIcon(
                color = if (isSelected) AurallisColors.GoldBright else AurallisColors.Gold,
                modifier = Modifier.size(15.dp)
            )
            Spacer(modifier = Modifier.width(7.dp))
            Text(
                text = node.name,
                color = if (isSelected) AurallisColors.GoldBright else AurallisColors.TextPrimary,
                fontSize = 12.5.sp,
                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = tr("${node.trackCount}曲", "${node.trackCount} trk"),
                color = AurallisColors.TextMuted,
                fontSize = 10.sp,
                fontFamily = FontFamily.Monospace
            )
        }
    }

    if (hasChildren && isNodeExpanded) {
        node.children.forEach { child ->
            AlbumFolderTreeRow(
                node = child,
                depth = depth + 1,
                selectedPath = selectedPath,
                expandedKeys = expandedKeys,
                onSelectPath = onSelectPath
            )
        }
    }
}

@Composable
private fun HierarchicalFolderView(
    rootLabel: String,
    currentPath: List<String>,
    folderListState: LazyListState,
    indexedTracks: List<Pair<Int, TrackItem>>,
    currentIndex: Int,
    favoriteKeys: Set<String>,
    onEnterSubfolder: (String) -> Unit,
    onNavigateBreadcrumb: (Int) -> Unit,
    onOpenAddToPlaylist: (List<TrackItem>, String) -> Unit,
    onOpenEditMetadata: (TrackItem) -> Unit
) {
    val depth = currentPath.size

    // Collect immediate child folders and direct files under currentPath
    val matching = remember(indexedTracks, currentPath) {
        indexedTracks.filter { (_, t) ->
            t.relativePath.size >= depth && t.relativePath.take(depth) == currentPath
        }
    }

    val childFolders = remember(matching, depth) {
        matching
            .filter { (_, t) -> t.relativePath.size > depth }
            .groupBy { (_, t) -> t.relativePath[depth] }
            .map { (subName, entries) ->
                val directSubDirs = entries.mapNotNull { (_, t) ->
                    if (t.relativePath.size > depth + 1) t.relativePath[depth + 1] else null
                }.distinct().size
                Triple(subName, entries, directSubDirs)
            }
            .sortedBy { it.first.lowercase() }
    }

    val directTracks = remember(matching, depth) {
        matching
            .filter { (_, t) -> t.relativePath.size == depth }
            .sortedWith(compareBy<Pair<Int, TrackItem>> {
                if (it.second.trackNumber > 0) it.second.trackNumber else Int.MAX_VALUE
            }.thenBy { it.second.fileName.lowercase() })
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Breadcrumb bar rooted at the user's configured folder
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(AurallisColors.BgOled)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = rootLabel,
                color = if (currentPath.isEmpty()) AurallisColors.GoldBright else AurallisColors.TextSecondary,
                fontSize = 12.sp,
                fontWeight = if (currentPath.isEmpty()) FontWeight.Bold else FontWeight.Normal,
                modifier = Modifier.clickable { onNavigateBreadcrumb(0) }
            )
            currentPath.forEachIndexed { i, seg ->
                Text("  /  ", color = AurallisColors.TextMuted, fontSize = 11.sp)
                val isLast = (i == currentPath.lastIndex)
                Text(
                    text = seg,
                    color = if (isLast) AurallisColors.GoldBright else AurallisColors.TextSecondary,
                    fontSize = 12.sp,
                    fontWeight = if (isLast) FontWeight.Bold else FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.clickable { onNavigateBreadcrumb(i + 1) }
                )
            }
        }
        HorizontalDivider(color = AurallisColors.BorderSubtle, thickness = 0.5.dp)

        val totalFolderEntries = childFolders.size + directTracks.size
        Box(modifier = Modifier.fillMaxSize()) {
            LazyColumn(
                state = folderListState,
                contentPadding = PaddingValues(start = 10.dp, top = 8.dp, end = 22.dp, bottom = 10.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                if (directTracks.isNotEmpty()) {
                    item {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = tr("このフォルダの曲 (${directTracks.size})", "Songs in Folder (${directTracks.size})"),
                                color = AurallisColors.TextMuted,
                                fontSize = 11.sp
                            )
                            Button(
                                onClick = {
                                    val q = directTracks.map { it.first }
                                    directTracks.firstOrNull()?.let { AudioPlaybackEngine.playIndex(it.first, queueIndices = q) }
                                },
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = AurallisColors.Gold,
                                    contentColor = AurallisColors.BgChassis
                                ),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    PlayIcon(color = AurallisColors.BgChassis, modifier = Modifier.size(12.dp))
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text(tr("フォルダを再生", "Play Folder"), fontWeight = FontWeight.Bold, fontSize = 11.sp)
                                }
                            }
                        }
                    }
                }

                // Compact Explorer-style child folder rows
                items(childFolders, key = { "dir:${it.first}" }) { (subName, entries, subDirCount) ->
                    val isPlayingInside = entries.any { it.first == currentIndex }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(AurallisColors.BgCard)
                            .border(
                                0.75.dp,
                                if (isPlayingInside) AurallisColors.Gold else AurallisColors.BorderSubtle,
                                RoundedCornerShape(8.dp)
                            )
                            .clickable { onEnterSubfolder(subName) }
                            .padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        FolderIcon(
                            color = if (isPlayingInside) AurallisColors.GoldBright else AurallisColors.Gold,
                            modifier = Modifier.size(26.dp)
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Text(
                            text = subName,
                            color = if (isPlayingInside) AurallisColors.GoldBright else AurallisColors.TextPrimary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        val meta = if (subDirCount > 0) {
                            tr("${subDirCount}F/${entries.size}曲", "${subDirCount}F/${entries.size}T")
                        } else {
                            tr("${entries.size}曲", "${entries.size} trk")
                        }
                        Text(text = meta, color = AurallisColors.TextMuted, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
                        Spacer(modifier = Modifier.width(4.dp))
                        Text("›", color = AurallisColors.GoldDim, fontSize = 16.sp)
                    }
                }

                // Direct audio files inside current folder
                items(directTracks, key = { "trk:${it.first}" }) { (idx, track) ->
                    val isFav = track.stableKey in favoriteKeys || track.uri.toString() in favoriteKeys
                    val folderQueue = directTracks.map { it.first }
                    TrackRowItem(
                        track = track,
                        active = idx == currentIndex,
                        indexBadge = null,
                        showArtwork = true,
                        isFavorite = isFav,
                        onToggleFavorite = { AudioPlaybackEngine.toggleFavoriteTrack(track) },
                        onMoreClick = { onOpenAddToPlaylist(listOf(track), track.title) },
                        onEditMetadata = if (!track.isSmb && !track.isCueTrack) { { onOpenEditMetadata(track) } } else null,
                        onClick = { AudioPlaybackEngine.playIndex(idx, queueIndices = folderQueue) }
                    )
                }
            }
            FastListScrollbar(
                state = folderListState,
                totalItems = totalFolderEntries,
                modifier = Modifier.align(Alignment.CenterEnd)
            )
        }
    }
}

@Composable
private fun AlbumDetailView(
    album: AlbumGroup,
    tracks: List<TrackItem>,
    currentIndex: Int,
    favoriteKeys: Set<String>,
    onOpenAddToPlaylist: (List<TrackItem>, String) -> Unit,
    onOpenEditMetadata: (List<TrackItem>, Boolean, String) -> Unit
) {
    val context = LocalContext.current
    val isFavAlbum = AudioPlaybackEngine.isFavoriteAlbum(album, tracks)
    val albumTracksAll = remember(album.trackIndices, tracks) {
        album.trackIndices.mapNotNull { tracks.getOrNull(it) }
    }
    val canEditAlbumLocal = remember(albumTracksAll) {
        albumTracksAll.any { !it.isSmb && !it.isCueTrack }
    }
    var albumHeaderMenuOpen by remember(album.name) { mutableStateOf(false) }
    LazyColumn(
        contentPadding = PaddingValues(14.dp),
        modifier = Modifier.fillMaxSize()
    ) {
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(AurallisColors.BgCard)
                    .border(1.dp, AurallisColors.BorderSubtle, RoundedCornerShape(14.dp))
                    .padding(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(modifier = Modifier.size(116.dp)) {
                    TrackArtwork(
                        track = album.coverTrack,
                        highRes = true,
                        cornerRadius = 10.dp,
                        borderColor = AurallisColors.GoldDim,
                        modifier = Modifier.fillMaxSize()
                    )
                    if (album.isDsd) {
                        DsdBadge(
                            modifier = Modifier
                                .align(Alignment.BottomStart)
                                .padding(5.dp)
                        )
                    } else if (album.isHiRes) {
                        HiResBadge(
                            modifier = Modifier
                                .align(Alignment.BottomStart)
                                .padding(5.dp)
                        )
                    }
                    // Bottom-Right Favorite Heart on Album Artwork
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(4.dp)
                            .size(26.dp)
                            .clip(CircleShape)
                            .background(AurallisColors.BgOled.copy(alpha = 0.78f))
                            .border(0.75.dp, if (isFavAlbum) AurallisColors.Gold else AurallisColors.BorderControl, CircleShape)
                            .clickable { AudioPlaybackEngine.toggleFavoriteAlbum(album) },
                        contentAlignment = Alignment.Center
                    ) {
                        HeartIcon(
                            filled = isFavAlbum,
                            color = if (isFavAlbum) AurallisColors.GoldBright else AurallisColors.TextPrimary,
                            modifier = Modifier.size(14.dp)
                        )
                    }
                    // Top-Right ⋮ Album contextual menu (Playlist / Local Metadata Edit)
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(4.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(26.dp)
                                .clip(CircleShape)
                                .background(AurallisColors.BgOled.copy(alpha = 0.78f))
                                .border(0.75.dp, AurallisColors.BorderControl, CircleShape)
                                .clickable { albumHeaderMenuOpen = true },
                            contentAlignment = Alignment.Center
                        ) {
                            MoreVertIcon(color = AurallisColors.TextPrimary, modifier = Modifier.size(15.dp))
                        }
                        DropdownMenu(
                            expanded = albumHeaderMenuOpen,
                            onDismissRequest = { albumHeaderMenuOpen = false },
                            modifier = Modifier.background(AurallisColors.BgDialog)
                        ) {
                            DropdownMenuItem(
                                text = { Text(tr("再生リストに追加", "Add to Queue"), color = AurallisColors.TextPrimary, fontSize = 13.sp) },
                                onClick = {
                                    albumHeaderMenuOpen = false
                                    val added = AudioPlaybackEngine.addTracksToQueue(albumTracksAll)
                                    Toast.makeText(
                                        context,
                                        if (added > 0) {
                                            tr("再生リストに $added 曲を追加しました", "Added $added songs to Queue")
                                        } else {
                                            tr("すでに再生リストに入っています", "Already in Queue")
                                        },
                                        Toast.LENGTH_SHORT
                                    ).show()
                                }
                            )
                            DropdownMenuItem(
                                text = { Text(tr("プレイリストに追加...", "Add to Playlist..."), color = AurallisColors.TextPrimary, fontSize = 13.sp) },
                                onClick = {
                                    albumHeaderMenuOpen = false
                                    onOpenAddToPlaylist(albumTracksAll, album.name)
                                }
                            )
                            if (canEditAlbumLocal) {
                                DropdownMenuItem(
                                    text = { Text(tr("メタ情報を編集...", "Edit Metadata..."), color = AurallisColors.GoldBright, fontSize = 13.sp, fontWeight = FontWeight.SemiBold) },
                                    onClick = {
                                        albumHeaderMenuOpen = false
                                        onOpenEditMetadata(albumTracksAll, true, album.name)
                                    }
                                )
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.width(14.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = album.name,
                        color = AurallisColors.TextPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = album.artist,
                        color = AurallisColors.TextSecondary,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = tr("${album.trackIndices.size} 曲", "${album.trackIndices.size} songs"),
                        color = AurallisColors.Gold,
                        fontSize = 11.sp
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    Button(
                        onClick = {
                            album.trackIndices.firstOrNull()?.let {
                                AudioPlaybackEngine.playIndex(it, queueIndices = album.trackIndices)
                            }
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = AurallisColors.Gold,
                            contentColor = AurallisColors.BgChassis
                        ),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            PlayIcon(color = AurallisColors.BgChassis, modifier = Modifier.size(13.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(tr("先頭から再生", "Play All"), fontWeight = FontWeight.Bold, fontSize = 12.sp)
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(12.dp))
        }

        items(album.trackIndices.withIndex().toList(), key = { it.value }) { (pos, trackIdx) ->
            val t = tracks.getOrNull(trackIdx) ?: return@items
            val isFav = t.stableKey in favoriteKeys || t.uri.toString() in favoriteKeys
            TrackRowItem(
                track = t,
                active = trackIdx == currentIndex,
                indexBadge = "${pos + 1}",
                showArtwork = false,
                isFavorite = isFav,
                onToggleFavorite = { AudioPlaybackEngine.toggleFavoriteTrack(t) },
                onMoreClick = { onOpenAddToPlaylist(listOf(t), t.title) },
                onEditMetadata = if (!t.isSmb && !t.isCueTrack) { { onOpenEditMetadata(listOf(t), false, t.title) } } else null,
                onClick = { AudioPlaybackEngine.playIndex(trackIdx, queueIndices = album.trackIndices) }
            )
        }
    }
}

@Composable
private fun GroupTrackListView(
    title: String,
    subtitle: String,
    coverTrack: TrackItem,
    trackIndices: List<Int>,
    tracks: List<TrackItem>,
    currentIndex: Int,
    favoriteKeys: Set<String>,
    onOpenAddToPlaylist: (List<TrackItem>, String) -> Unit,
    onOpenEditMetadata: (TrackItem) -> Unit
) {
    LazyColumn(
        contentPadding = PaddingValues(12.dp),
        modifier = Modifier.fillMaxSize()
    ) {
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(AurallisColors.BgCard)
                    .border(1.dp, AurallisColors.BorderSubtle, RoundedCornerShape(12.dp))
                    .padding(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                TrackArtwork(track = coverTrack, cornerRadius = 8.dp, modifier = Modifier.size(64.dp))
                Spacer(modifier = Modifier.width(12.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(title, color = AurallisColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(subtitle, color = AurallisColors.Gold, fontSize = 12.sp)
                }
                Button(
                    onClick = { trackIndices.firstOrNull()?.let { AudioPlaybackEngine.playIndex(it, queueIndices = trackIndices) } },
                    colors = ButtonDefaults.buttonColors(containerColor = AurallisColors.Gold, contentColor = AurallisColors.BgChassis),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        PlayIcon(color = AurallisColors.BgChassis, modifier = Modifier.size(12.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(tr("再生", "Play"), fontWeight = FontWeight.Bold, fontSize = 12.sp)
                    }
                }
            }
            Spacer(modifier = Modifier.height(10.dp))
        }
        items(trackIndices, key = { it }) { idx ->
            val t = tracks.getOrNull(idx) ?: return@items
            val isFav = t.stableKey in favoriteKeys || t.uri.toString() in favoriteKeys
            TrackRowItem(
                track = t,
                active = idx == currentIndex,
                indexBadge = null,
                showArtwork = true,
                isFavorite = isFav,
                onToggleFavorite = { AudioPlaybackEngine.toggleFavoriteTrack(t) },
                onMoreClick = { onOpenAddToPlaylist(listOf(t), t.title) },
                onEditMetadata = if (!t.isSmb && !t.isCueTrack) { { onOpenEditMetadata(t) } } else null,
                onClick = { AudioPlaybackEngine.playIndex(idx, queueIndices = trackIndices) }
            )
        }
    }
}

@Composable
private fun PlaylistListView(
    playlists: List<UserPlaylist>,
    tracks: List<TrackItem>,
    listState: LazyListState,
    onOpenPlaylist: (UserPlaylist, Boolean) -> Unit,
    onCreatePlaylist: () -> Unit,
    onImportM3uNew: () -> Unit,
    onSaveM3u: (UserPlaylist) -> Unit,
    onExportM3u: (UserPlaylist) -> Unit,
    onImportM3uInto: (UserPlaylist) -> Unit,
    onRenamePlaylist: (UserPlaylist) -> Unit,
    onDeletePlaylist: (UserPlaylist) -> Unit
) {
    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = tr("${playlists.size} 件のプレイリスト", "${playlists.size} Playlists"),
                color = AurallisColors.TextMuted,
                fontSize = 11.sp
            )
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(18.dp))
                        .background(AurallisColors.BgControl)
                        .border(1.dp, AurallisColors.GoldDim, RoundedCornerShape(18.dp))
                        .clickable { onImportM3uNew() }
                        .padding(horizontal = 11.dp, vertical = 7.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = tr("M3U8 読込", "Import M3U8"),
                        color = AurallisColors.GoldBright,
                        fontWeight = FontWeight.Bold,
                        fontSize = 11.5.sp
                    )
                }
                Button(
                    onClick = onCreatePlaylist,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = AurallisColors.Gold,
                        contentColor = AurallisColors.BgChassis
                    ),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text(tr("＋ 新規作成", "+ New"), fontWeight = FontWeight.Bold, fontSize = 12.sp)
                }
            }
        }
        HorizontalDivider(color = AurallisColors.BorderSubtle, thickness = 0.5.dp)

        Box(modifier = Modifier.fillMaxSize()) {
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(start = 12.dp, top = 10.dp, end = 22.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                items(playlists, key = { it.id }) { pl ->
                    var menuExpanded by remember { mutableStateOf(false) }
                    val firstTrack = pl.trackKeys.firstNotNullOfOrNull { k ->
                        val i = AudioPlaybackEngine.resolveTrackIndex(k, tracks)
                        if (i >= 0) tracks[i] else null
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (pl.isFavorites) AurallisColors.GoldDarkBg.copy(alpha = 0.55f) else AurallisColors.BgCard)
                            .border(
                                1.dp,
                                if (pl.isFavorites) AurallisColors.GoldDim else AurallisColors.BorderSubtle,
                                RoundedCornerShape(10.dp)
                            )
                            .clickable { onOpenPlaylist(pl, false) }
                            .padding(horizontal = 10.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier
                                .size(46.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(AurallisColors.BgOled)
                                .border(0.75.dp, if (pl.isFavorites) AurallisColors.Gold else AurallisColors.BorderControl, RoundedCornerShape(8.dp)),
                            contentAlignment = Alignment.Center
                        ) {
                            if (pl.isFavorites) {
                                HeartIcon(filled = true, color = AurallisColors.GoldBright, modifier = Modifier.size(22.dp))
                            } else if (firstTrack != null) {
                                TrackArtwork(track = firstTrack, cornerRadius = 8.dp, modifier = Modifier.fillMaxSize())
                            } else {
                                PlaylistIcon(color = AurallisColors.Gold, modifier = Modifier.size(22.dp))
                            }
                        }
                        Spacer(modifier = Modifier.width(12.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = pl.name,
                                color = if (pl.isFavorites) AurallisColors.GoldBright else AurallisColors.TextPrimary,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            val m3uTag = if (!pl.linkedM3uUri.isNullOrBlank()) " • M3U8" else ""
                            Text(
                                text = if (pl.isFavorites) {
                                    tr(
                                        "${pl.trackKeys.size} 曲 • 常駐（新着順／順序変更可）$m3uTag",
                                        "${pl.trackKeys.size} songs • Pinned (Newest / Reorderable)$m3uTag"
                                    )
                                } else {
                                    tr("${pl.trackKeys.size} 曲$m3uTag", "${pl.trackKeys.size} songs$m3uTag")
                                },
                                color = AurallisColors.TextMuted,
                                fontSize = 11.sp
                            )
                        }
                        Box {
                            Box(
                                modifier = Modifier
                                    .size(34.dp)
                                    .clip(CircleShape)
                                    .clickable { menuExpanded = true },
                                contentAlignment = Alignment.Center
                            ) {
                                MoreVertIcon(color = AurallisColors.TextSecondary, modifier = Modifier.size(18.dp))
                            }
                            DropdownMenu(
                                expanded = menuExpanded,
                                onDismissRequest = { menuExpanded = false },
                                modifier = Modifier.background(AurallisColors.BgCard)
                            ) {
                                DropdownMenuItem(
                                    text = { Text(tr("曲の順序を変更・編集", "Reorder / Edit Tracks"), color = AurallisColors.TextPrimary, fontSize = 13.sp) },
                                    onClick = {
                                        menuExpanded = false
                                        onOpenPlaylist(pl, true)
                                    }
                                )
                                if (!pl.linkedM3uUri.isNullOrBlank()) {
                                    DropdownMenuItem(
                                        text = { Text(tr("M3U8 に上書き保存", "Overwrite M3U8"), color = AurallisColors.GoldBright, fontSize = 13.sp, fontWeight = FontWeight.SemiBold) },
                                        onClick = {
                                            menuExpanded = false
                                            onSaveM3u(pl)
                                        }
                                    )
                                }
                                DropdownMenuItem(
                                    text = { Text(tr("M3U8 を出力・保存...", "Export M3U8..."), color = AurallisColors.TextPrimary, fontSize = 13.sp) },
                                    onClick = {
                                        menuExpanded = false
                                        onExportM3u(pl)
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text(tr("M3U8 から曲を追加読込...", "Append from M3U8..."), color = AurallisColors.TextPrimary, fontSize = 13.sp) },
                                    onClick = {
                                        menuExpanded = false
                                        onImportM3uInto(pl)
                                    }
                                )
                                if (!pl.isFavorites) {
                                    DropdownMenuItem(
                                        text = { Text(tr("プレイリストを上へ移動", "Move Playlist Up"), color = AurallisColors.TextPrimary, fontSize = 13.sp) },
                                        onClick = {
                                            menuExpanded = false
                                            AudioPlaybackEngine.movePlaylistOrder(pl.id, -1)
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text(tr("プレイリストを下へ移動", "Move Playlist Down"), color = AurallisColors.TextPrimary, fontSize = 13.sp) },
                                        onClick = {
                                            menuExpanded = false
                                            AudioPlaybackEngine.movePlaylistOrder(pl.id, +1)
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text(tr("名前を変更", "Rename"), color = AurallisColors.TextPrimary, fontSize = 13.sp) },
                                        onClick = {
                                            menuExpanded = false
                                            onRenamePlaylist(pl)
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text(tr("削除", "Delete"), color = AurallisColors.DangerRed, fontSize = 13.sp) },
                                        onClick = {
                                            menuExpanded = false
                                            onDeletePlaylist(pl)
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }
            FastListScrollbar(
                state = listState,
                totalItems = playlists.size,
                modifier = Modifier.align(Alignment.CenterEnd)
            )
        }
    }
}

@Composable
private fun PlaylistDetailView(
    playlist: UserPlaylist,
    tracks: List<TrackItem>,
    currentIndex: Int,
    favoriteKeys: Set<String>,
    editing: Boolean,
    onToggleEditing: () -> Unit,
    onSaveM3u: () -> Unit,
    onExportM3u: () -> Unit,
    onImportM3uInto: () -> Unit,
    onOpenAddToPlaylist: (List<TrackItem>, String) -> Unit,
    onOpenEditMetadata: (TrackItem) -> Unit
) {
    val resolvedEntries = remember(playlist.trackKeys, tracks) {
        playlist.trackKeys.mapIndexedNotNull { pos, key ->
            val idx = AudioPlaybackEngine.resolveTrackIndex(key, tracks)
            if (idx >= 0) Triple(pos, key, idx) else null
        }
    }
    val playQueue = remember(resolvedEntries) { resolvedEntries.map { it.third } }
    val hasLinkedM3u = !playlist.linkedM3uUri.isNullOrBlank()

    LazyColumn(
        contentPadding = PaddingValues(12.dp),
        modifier = Modifier.fillMaxSize()
    ) {
        item {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(AurallisColors.BgCard)
                    .border(1.dp, if (playlist.isFavorites) AurallisColors.GoldDim else AurallisColors.BorderSubtle, RoundedCornerShape(12.dp))
                    .padding(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Box(
                        modifier = Modifier
                            .size(54.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(AurallisColors.BgOled)
                            .border(0.75.dp, AurallisColors.GoldDim, RoundedCornerShape(10.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        if (playlist.isFavorites) {
                            HeartIcon(filled = true, color = AurallisColors.GoldBright, modifier = Modifier.size(26.dp))
                        } else {
                            PlaylistIcon(color = AurallisColors.Gold, modifier = Modifier.size(26.dp))
                        }
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = playlist.name,
                            color = AurallisColors.TextPrimary,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = if (hasLinkedM3u) {
                                tr("${resolvedEntries.size} 曲 • M3U8 連携済", "${resolvedEntries.size} songs • M3U8 Linked")
                            } else {
                                tr("${resolvedEntries.size} 曲", "${resolvedEntries.size} songs")
                            },
                            color = AurallisColors.Gold,
                            fontSize = 11.5.sp
                        )
                    }
                    OutlinedButton(
                        onClick = onToggleEditing,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                    ) {
                        Text(
                            text = if (editing) tr("完了", "Done") else tr("順序変更", "Reorder"),
                            color = if (editing) AurallisColors.GoldBright else AurallisColors.TextSecondary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Spacer(modifier = Modifier.width(6.dp))
                    Button(
                        onClick = { playQueue.firstOrNull()?.let { AudioPlaybackEngine.playIndex(it, queueIndices = playQueue) } },
                        enabled = playQueue.isNotEmpty(),
                        colors = ButtonDefaults.buttonColors(containerColor = AurallisColors.Gold, contentColor = AurallisColors.BgChassis),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            PlayIcon(color = AurallisColors.BgChassis, modifier = Modifier.size(12.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(tr("再生", "Play"), fontWeight = FontWeight.Bold, fontSize = 12.sp)
                        }
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))
                HorizontalDivider(color = AurallisColors.BorderSubtle, thickness = 0.5.dp)
                Spacer(modifier = Modifier.height(8.dp))

                // M3U8 Save / Export / Import action bar
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val saveBg = if (hasLinkedM3u) AurallisColors.GoldDarkBg else AurallisColors.BgControl
                    val saveBorder = if (hasLinkedM3u) AurallisColors.Gold else AurallisColors.BorderControl
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(7.dp))
                            .background(saveBg)
                            .border(1.dp, saveBorder, RoundedCornerShape(7.dp))
                            .clickable { onSaveM3u() }
                            .padding(vertical = 7.dp, horizontal = 4.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (hasLinkedM3u) tr("M3U8 上書き保存", "Save M3U8") else tr("M3U8 保存", "Save M3U8"),
                            color = AurallisColors.GoldBright,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(7.dp))
                            .background(AurallisColors.BgControl)
                            .border(1.dp, AurallisColors.BorderControl, RoundedCornerShape(7.dp))
                            .clickable { onExportM3u() }
                            .padding(vertical = 7.dp, horizontal = 4.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = tr("M3U8 出力", "Export M3U8"),
                            color = AurallisColors.TextPrimary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(7.dp))
                            .background(AurallisColors.BgControl)
                            .border(1.dp, AurallisColors.BorderControl, RoundedCornerShape(7.dp))
                            .clickable { onImportM3uInto() }
                            .padding(vertical = 7.dp, horizontal = 4.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = tr("M3U8 追加読込", "Append M3U8"),
                            color = AurallisColors.TextPrimary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(10.dp))
        }

        if (resolvedEntries.isEmpty()) {
            item {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 36.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = if (playlist.isFavorites) {
                            tr(
                                "お気に入りの曲がまだありません。\n曲やアルバムのハートマークから追加できます。",
                                "No favorite songs yet.\nTap the heart icon on any song or album to add it."
                            )
                        } else {
                            tr(
                                "このプレイリストにはまだ曲がありません。\n曲やアルバムの ⋮ メニューから追加できます。",
                                "This playlist is empty.\nUse the ⋮ menu on any song or album to add tracks."
                            )
                        },
                        color = AurallisColors.TextMuted,
                        fontSize = 12.sp,
                        textAlign = TextAlign.Center,
                        lineHeight = 19.sp
                    )
                }
            }
        } else {
            items(resolvedEntries, key = { "${it.second}_${it.first}" }) { (pos, key, trackIdx) ->
                val t = tracks.getOrNull(trackIdx) ?: return@items
                if (editing) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(AurallisColors.BgCard)
                            .border(0.5.dp, AurallisColors.BorderSubtle, RoundedCornerShape(8.dp))
                            .padding(horizontal = 8.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TrackArtwork(track = t, cornerRadius = 6.dp, modifier = Modifier.size(38.dp))
                        Spacer(modifier = Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(t.title, color = AurallisColors.TextPrimary, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(t.artist.ifBlank { t.album }, color = AurallisColors.TextMuted, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(AurallisColors.BgControl)
                                .clickable(enabled = pos > 0) {
                                    AudioPlaybackEngine.moveTrackInPlaylist(playlist.id, pos, pos - 1)
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            ChevronIcon(up = true, color = if (pos > 0) AurallisColors.GoldBright else AurallisColors.TextDisabled, modifier = Modifier.size(16.dp))
                        }
                        Spacer(modifier = Modifier.width(4.dp))
                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(AurallisColors.BgControl)
                                .clickable(enabled = pos < playlist.trackKeys.lastIndex) {
                                    AudioPlaybackEngine.moveTrackInPlaylist(playlist.id, pos, pos + 1)
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            ChevronIcon(up = false, color = if (pos < playlist.trackKeys.lastIndex) AurallisColors.GoldBright else AurallisColors.TextDisabled, modifier = Modifier.size(16.dp))
                        }
                        Spacer(modifier = Modifier.width(4.dp))
                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .clip(RoundedCornerShape(6.dp))
                                .background(AurallisColors.BgControl)
                                .clickable { AudioPlaybackEngine.removeTrackFromPlaylist(playlist.id, key) },
                            contentAlignment = Alignment.Center
                        ) {
                            Text("✕", color = AurallisColors.DangerRed, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                } else {
                    val isFav = t.stableKey in favoriteKeys || t.uri.toString() in favoriteKeys
                    TrackRowItem(
                        track = t,
                        active = trackIdx == currentIndex,
                        indexBadge = null,
                        showArtwork = true,
                        isFavorite = isFav,
                        onToggleFavorite = {
                            if (playlist.isFavorites) {
                                AudioPlaybackEngine.removeTrackFromPlaylist(playlist.id, key)
                            } else {
                                AudioPlaybackEngine.toggleFavoriteTrack(t)
                            }
                        },
                        onMoreClick = { onOpenAddToPlaylist(listOf(t), t.title) },
                        onEditMetadata = if (!t.isSmb && !t.isCueTrack) { { onOpenEditMetadata(t) } } else null,
                        onClick = { AudioPlaybackEngine.playIndex(trackIdx, queueIndices = playQueue) }
                    )
                }
            }
        }
    }
}

@Composable
private fun AddToPlaylistDialog(
    title: String,
    playlists: List<UserPlaylist>,
    onDismiss: () -> Unit,
    onSelectPlaylist: (UserPlaylist) -> Unit,
    onCreateAndAdd: (String) -> Unit
) {
    var newName by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = AurallisColors.BgDialog,
        title = {
            Column {
                Text(tr("プレイリストに追加", "Add to Playlist"), color = AurallisColors.GoldBright, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                Text(title, color = AurallisColors.TextMuted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                playlists.forEach { pl ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(AurallisColors.BgControl)
                            .border(0.75.dp, if (pl.isFavorites) AurallisColors.GoldDim else AurallisColors.BorderSubtle, RoundedCornerShape(8.dp))
                            .clickable { onSelectPlaylist(pl) }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (pl.isFavorites) {
                                HeartIcon(filled = true, color = AurallisColors.GoldBright, modifier = Modifier.size(16.dp))
                            } else {
                                PlaylistIcon(color = AurallisColors.Gold, modifier = Modifier.size(16.dp))
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(pl.name, color = AurallisColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                        }
                        Text(tr("${pl.trackKeys.size}曲", "${pl.trackKeys.size} songs"), color = AurallisColors.TextMuted, fontSize = 11.sp)
                    }
                }
                HorizontalDivider(color = AurallisColors.BorderSubtle, modifier = Modifier.padding(vertical = 4.dp))
                OutlinedTextField(
                    value = newName,
                    onValueChange = { newName = it },
                    placeholder = { Text(tr("新しいプレイリスト名", "New playlist name"), color = AurallisColors.TextMuted, fontSize = 12.sp) },
                    singleLine = true,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = AurallisColors.Gold,
                        unfocusedBorderColor = AurallisColors.BorderControl,
                        focusedTextColor = AurallisColors.TextPrimary,
                        unfocusedTextColor = AurallisColors.TextPrimary
                    ),
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = newName.trim().isNotEmpty(),
                onClick = { onCreateAndAdd(newName.trim()) }
            ) {
                Text(tr("新規作成して追加", "Create & Add"), color = if (newName.trim().isNotEmpty()) AurallisColors.GoldBright else AurallisColors.TextDisabled, fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(tr("閉じる", "Close"), color = AurallisColors.TextSecondary)
            }
        }
    )
}

@Composable
private fun PlaylistNameDialog(
    title: String,
    initialName: String,
    confirmLabel: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var name by remember(initialName) { mutableStateOf(initialName) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = AurallisColors.BgDialog,
        title = { Text(title, color = AurallisColors.GoldBright, fontSize = 15.sp, fontWeight = FontWeight.Bold) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                placeholder = { Text(tr("プレイリスト名を入力", "Enter playlist name"), color = AurallisColors.TextMuted, fontSize = 12.sp) },
                singleLine = true,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = AurallisColors.Gold,
                    unfocusedBorderColor = AurallisColors.BorderControl,
                    focusedTextColor = AurallisColors.TextPrimary,
                    unfocusedTextColor = AurallisColors.TextPrimary
                ),
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            TextButton(
                enabled = name.trim().isNotEmpty(),
                onClick = { onConfirm(name.trim()) }
            ) {
                Text(confirmLabel, color = if (name.trim().isNotEmpty()) AurallisColors.GoldBright else AurallisColors.TextDisabled, fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(tr("キャンセル", "Cancel"), color = AurallisColors.TextSecondary)
            }
        }
    )
}

@Composable
private fun LocalMetadataEditorDialog(
    headerTitle: String,
    targets: List<TrackItem>,
    isAlbumMode: Boolean,
    onDismiss: () -> Unit,
    onSave: (MetadataEditRequest, () -> Unit) -> Unit
) {
    val editable = remember(targets) { targets.filter { !it.isSmb && !it.isCueTrack } }
    val first = editable.firstOrNull() ?: return

    fun commonOrEmpty(selector: (TrackItem) -> String): String {
        val vals = editable.map { selector(it).trim() }.distinct()
        return if (vals.size == 1) vals.first() else ""
    }

    var title by remember(editable) { mutableStateOf(if (!isAlbumMode) first.title else "") }
    var artist by remember(editable) { mutableStateOf(if (isAlbumMode) commonOrEmpty { it.artist } else first.artist) }
    var album by remember(editable) { mutableStateOf(if (isAlbumMode) commonOrEmpty { it.album }.ifBlank { headerTitle } else first.album) }
    var albumArtist by remember(editable) { mutableStateOf(if (isAlbumMode) commonOrEmpty { it.albumArtist } else first.albumArtist) }
    var trackNum by remember(editable) { mutableStateOf(if (!isAlbumMode && first.trackNumber > 0) first.trackNumber.toString() else "") }
    var discNum by remember(editable) { mutableStateOf(if (!isAlbumMode && first.discNumber > 0) first.discNumber.toString() else "") }
    var year by remember(editable) { mutableStateOf(if (isAlbumMode) commonOrEmpty { it.year } else first.year) }
    var genre by remember(editable) { mutableStateOf(if (isAlbumMode) commonOrEmpty { it.genre } else first.genre) }
    var saving by remember { mutableStateOf(false) }

    val fieldColors = OutlinedTextFieldDefaults.colors(
        focusedBorderColor = AurallisColors.Gold,
        unfocusedBorderColor = AurallisColors.BorderControl,
        focusedTextColor = AurallisColors.TextPrimary,
        unfocusedTextColor = AurallisColors.TextPrimary,
        focusedLabelColor = AurallisColors.GoldBright,
        unfocusedLabelColor = AurallisColors.TextMuted,
        focusedContainerColor = AurallisColors.BgOled,
        unfocusedContainerColor = AurallisColors.BgOled
    )

    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        containerColor = AurallisColors.BgDialog,
        title = {
            Column {
                Text(
                    text = if (isAlbumMode) tr("アルバムのメタ情報を編集", "Edit Album Metadata") else tr("曲のメタ情報を編集", "Edit Track Metadata"),
                    color = AurallisColors.TextPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold
                )
                if (isAlbumMode) {
                    Text(
                        text = tr("${editable.size} 曲（空欄のままの項目は変更しません）", "${editable.size} songs (blank fields stay unchanged)"),
                        color = AurallisColors.TextMuted,
                        fontSize = 11.sp
                    )
                }
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (!isAlbumMode) {
                    OutlinedTextField(
                        value = title,
                        onValueChange = { title = it },
                        label = { Text(tr("タイトル", "Title"), fontSize = 11.sp) },
                        singleLine = true,
                        enabled = !saving,
                        modifier = Modifier.fillMaxWidth(),
                        colors = fieldColors
                    )
                }
                OutlinedTextField(
                    value = artist,
                    onValueChange = { artist = it },
                    label = { Text(tr("アーティスト", "Artist"), fontSize = 11.sp) },
                    singleLine = true,
                    enabled = !saving,
                    modifier = Modifier.fillMaxWidth(),
                    colors = fieldColors
                )
                OutlinedTextField(
                    value = album,
                    onValueChange = { album = it },
                    label = { Text(tr("アルバム", "Album"), fontSize = 11.sp) },
                    singleLine = true,
                    enabled = !saving,
                    modifier = Modifier.fillMaxWidth(),
                    colors = fieldColors
                )
                OutlinedTextField(
                    value = albumArtist,
                    onValueChange = { albumArtist = it },
                    label = { Text(tr("アルバムアーティスト", "Album Artist"), fontSize = 11.sp) },
                    singleLine = true,
                    enabled = !saving,
                    modifier = Modifier.fillMaxWidth(),
                    colors = fieldColors
                )
                if (!isAlbumMode) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedTextField(
                            value = trackNum,
                            onValueChange = { s -> trackNum = s.filter { it.isDigit() }.take(4) },
                            label = { Text(tr("トラック", "Track"), fontSize = 11.sp) },
                            singleLine = true,
                            enabled = !saving,
                            modifier = Modifier.weight(1f),
                            colors = fieldColors
                        )
                        OutlinedTextField(
                            value = discNum,
                            onValueChange = { s -> discNum = s.filter { it.isDigit() }.take(3) },
                            label = { Text(tr("ディスク", "Disc"), fontSize = 11.sp) },
                            singleLine = true,
                            enabled = !saving,
                            modifier = Modifier.weight(1f),
                            colors = fieldColors
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = year,
                        onValueChange = { year = it.take(10) },
                        label = { Text(tr("年", "Year"), fontSize = 11.sp) },
                        singleLine = true,
                        enabled = !saving,
                        modifier = Modifier.weight(1f),
                        colors = fieldColors
                    )
                    OutlinedTextField(
                        value = genre,
                        onValueChange = { genre = it },
                        label = { Text(tr("ジャンル", "Genre"), fontSize = 11.sp) },
                        singleLine = true,
                        enabled = !saving,
                        modifier = Modifier.weight(1f),
                        colors = fieldColors
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !saving,
                onClick = {
                    saving = true
                    val req = if (isAlbumMode) {
                        MetadataEditRequest(
                            artist = artist.trim().takeIf { it.isNotEmpty() },
                            album = album.trim().takeIf { it.isNotEmpty() },
                            albumArtist = albumArtist.trim().takeIf { it.isNotEmpty() },
                            year = year.trim().takeIf { it.isNotEmpty() },
                            genre = genre.trim().takeIf { it.isNotEmpty() }
                        )
                    } else {
                        MetadataEditRequest(
                            title = title.trim().takeIf { it.isNotEmpty() },
                            artist = artist.trim(),
                            album = album.trim().takeIf { it.isNotEmpty() },
                            albumArtist = albumArtist.trim(),
                            trackNumber = trackNum.toIntOrNull() ?: 0,
                            discNumber = discNum.toIntOrNull() ?: 0,
                            year = year.trim(),
                            genre = genre.trim()
                        )
                    }
                    onSave(req) { saving = false }
                }
            ) {
                Text(if (saving) tr("保存中...", "Saving...") else tr("保存", "Save"), color = AurallisColors.GoldBright, fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(enabled = !saving, onClick = onDismiss) {
                Text(tr("キャンセル", "Cancel"), color = AurallisColors.TextSecondary)
            }
        }
    )
}

@Composable
private fun TrackRowItem(
    track: TrackItem,
    active: Boolean,
    indexBadge: String?,
    showArtwork: Boolean,
    isFavorite: Boolean,
    onToggleFavorite: () -> Unit,
    onMoreClick: () -> Unit,
    onEditMetadata: (() -> Unit)? = null,
    onClick: () -> Unit
) {
    val context = LocalContext.current
    var rowMenuExpanded by remember(track.stableKey) { mutableStateOf(false) }
    Column {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .background(if (active) AurallisColors.GoldDarkBg.copy(alpha = 0.72f) else Color.Transparent)
                .clickable { onClick() }
                .padding(start = 8.dp, end = 2.dp, top = 7.dp, bottom = 7.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (showArtwork) {
                TrackArtwork(
                    track = track,
                    cornerRadius = 6.dp,
                    borderColor = if (active) AurallisColors.Gold else AurallisColors.BorderOled,
                    modifier = Modifier.size(44.dp)
                )
                Spacer(modifier = Modifier.width(10.dp))
            } else if (indexBadge != null) {
                Box(modifier = Modifier.width(28.dp), contentAlignment = Alignment.Center) {
                    if (active) {
                        PlayIcon(color = AurallisColors.GoldBright, modifier = Modifier.size(12.dp))
                    } else {
                        Text(
                            text = indexBadge,
                            color = AurallisColors.TextMuted,
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace,
                            textAlign = TextAlign.Center
                        )
                    }
                }
                Spacer(modifier = Modifier.width(6.dp))
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = track.title,
                    color = if (active) AurallisColors.GoldBright else AurallisColors.TextPrimary,
                    fontSize = 14.sp,
                    fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val sub = listOf(track.artist, track.album).filter { it.isNotBlank() }.joinToString(" • ")
                if (sub.isNotBlank()) {
                    Text(
                        text = sub,
                        color = AurallisColors.TextSecondary,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Spacer(modifier = Modifier.width(4.dp))
            // Heart button placed directly to the LEFT of Hi-Res badge!
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(CircleShape)
                    .clickable { onToggleFavorite() },
                contentAlignment = Alignment.Center
            ) {
                HeartIcon(
                    filled = isFavorite,
                    color = if (isFavorite) AurallisColors.GoldBright else AurallisColors.TextMuted,
                    modifier = Modifier.size(16.dp)
                )
            }
            Spacer(modifier = Modifier.width(4.dp))
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.widthIn(min = 42.dp)
            ) {
                if (track.isDsd) {
                    DsdBadge()
                } else if (track.isHiRes) {
                    HiResBadge()
                }
                if (track.durationMs > 0) {
                    if (track.isDsd || track.isHiRes) Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = formatTimeMs(track.durationMs / 1000.0),
                        color = AurallisColors.TextMuted,
                        fontSize = 10.sp,
                        fontFamily = FontFamily.Monospace,
                        textAlign = TextAlign.Center
                    )
                }
            }
            // Far-Right: ⋮ contextual menu (Queue + Playlist + Local Metadata Edit)
            Box {
                Box(
                    modifier = Modifier
                        .size(28.dp)
                        .clip(CircleShape)
                        .clickable { rowMenuExpanded = true },
                    contentAlignment = Alignment.Center
                ) {
                    MoreVertIcon(color = AurallisColors.TextMuted, modifier = Modifier.size(16.dp))
                }
                DropdownMenu(
                    expanded = rowMenuExpanded,
                    onDismissRequest = { rowMenuExpanded = false },
                    modifier = Modifier.background(AurallisColors.BgDialog)
                ) {
                    DropdownMenuItem(
                        text = { Text(tr("再生リストに追加", "Add to Queue"), color = AurallisColors.TextPrimary, fontSize = 13.sp) },
                        onClick = {
                            rowMenuExpanded = false
                            val added = AudioPlaybackEngine.addTracksToQueue(listOf(track))
                            Toast.makeText(
                                context,
                                if (added > 0) tr("再生リストに追加しました", "Added to Queue") else tr("すでに再生リストに入っています", "Already in Queue"),
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    )
                    DropdownMenuItem(
                        text = { Text(tr("プレイリストに追加...", "Add to Playlist..."), color = AurallisColors.TextPrimary, fontSize = 13.sp) },
                        onClick = {
                            rowMenuExpanded = false
                            onMoreClick()
                        }
                    )
                    if (onEditMetadata != null) {
                        DropdownMenuItem(
                            text = { Text(tr("メタ情報を編集...", "Edit Metadata..."), color = AurallisColors.GoldBright, fontSize = 13.sp, fontWeight = FontWeight.SemiBold) },
                            onClick = {
                                rowMenuExpanded = false
                                onEditMetadata()
                            }
                        )
                    }
                }
            }
        }
        HorizontalDivider(color = AurallisColors.BorderSubtle.copy(alpha = 0.45f), thickness = 0.5.dp)
    }
}

// =========================================================================
// 3. PERSISTENT BOTTOM MINI-PLAYER BAR (Tap -> Full-Screen Luxury Detail)
// =========================================================================

@Composable
fun MiniPlayerBar(
    uiState: PlaybackUiState,
    onExpand: () -> Unit
) {
    val track = if (uiState.upnpEnabled) {
        uiState.upnpTrack?.let { u ->
            TrackItem(
                uri = Uri.parse(u.artUrl ?: u.streamUrl),
                title = u.title,
                artist = u.artist.ifBlank { "UPnP Stream" },
                album = u.album
            )
        } ?: return
    } else {
        uiState.tracks.getOrNull(uiState.currentIndex) ?: return
    }
    val progress = if (uiState.durationSec > 0.0) {
        (uiState.positionSec / uiState.durationSec).toFloat().coerceIn(0f, 1f)
    } else 0f

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(AurallisColors.BgHeader)
            .clickable { onExpand() }
    ) {
        // Luminous Champagne Gold hairline progress bar
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(2.5.dp)
        ) {
            drawRect(color = AurallisColors.BorderSubtle)
            if (progress > 0f) {
                drawRect(
                    brush = Brush.horizontalGradient(listOf(AurallisColors.Gold, AurallisColors.GoldBright)),
                    size = androidx.compose.ui.geometry.Size(size.width * progress, size.height)
                )
            }
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TrackArtwork(
                track = track,
                cornerRadius = 7.dp,
                borderColor = AurallisColors.GoldDim,
                modifier = Modifier.size(46.dp)
            )
            Spacer(modifier = Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = track.title,
                    color = AurallisColors.TextPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val infoLine = when {
                    uiState.isNativePassthrough && uiState.compactInputInfo.isNotBlank() -> uiState.compactInputInfo
                    uiState.compactOutputInfo.isNotBlank() -> "${uiState.compactInputInfo} → ${uiState.compactOutputInfo}"
                    else -> track.artist
                }
                Text(
                    text = infoLine,
                    color = if (uiState.bitPerfectActive) AurallisColors.Emerald else AurallisColors.Gold,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(CircleShape)
                    .background(AurallisColors.Gold)
                    .clickable { AudioPlaybackEngine.togglePlayPause() },
                contentAlignment = Alignment.Center
            ) {
                if (uiState.isPlaying && !uiState.isPaused) {
                    PauseIcon(color = AurallisColors.BgChassis, modifier = Modifier.size(18.dp))
                } else {
                    PlayIcon(color = AurallisColors.BgChassis, modifier = Modifier.size(18.dp))
                }
            }
            Spacer(modifier = Modifier.width(6.dp))
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(AurallisColors.BgControl)
                    .clickable { AudioPlaybackEngine.nextTrack() },
                contentAlignment = Alignment.Center
            ) {
                NextTrackIcon(color = AurallisColors.TextPrimary, modifier = Modifier.size(16.dp))
            }
        }
    }
}

// =========================================================================
// 4. LUXURY FULL-SCREEN NOW PLAYING (Swipe-Down Dismiss, Swipe-Up DSP Sheet)
// =========================================================================

@Composable
fun NowPlayingFullScreen(
    uiState: PlaybackUiState,
    settings: DspSettings,
    telemetry: SpectrumTelemetry,
    onDismiss: () -> Unit,
    onJumpToTab: (Int) -> Unit
) {
    var showRta by remember { mutableStateOf(false) }
    var showLyrics by remember { mutableStateOf(false) }
    var showSignalDetail by remember { mutableStateOf(false) }
    var showControlsSheet by remember { mutableStateOf(false) }
    var showQuickEq by remember { mutableStateOf(false) }
    var showPresets by remember { mutableStateOf(false) }
    var addToPlaylistTarget by remember { mutableStateOf<TrackItem?>(null) }
    var dragOffsetY by remember { mutableFloatStateOf(0f) }

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val pagerState = rememberPagerState(initialPage = 0, pageCount = { 2 })
    val peqStore = remember(context) {
        PeqPresetStore(context.getSharedPreferences("aurallis_prefs", Context.MODE_PRIVATE))
    }
    var presetSlots by remember(peqStore) { mutableStateOf(peqStore.load()) }
    val pre = settings.preDsp
    val currentCurve = remember(pre.peqPreampDb, pre.bands) { PeqCurve(pre.peqPreampDb, pre.bands) }
    val activeQuick = remember(pre.peqEnabled, currentCurve) {
        if (pre.peqEnabled) quickPresets.firstOrNull { it.curve == currentCurve } else null
    }
    val activeMyPreset = remember(pre.peqEnabled, currentCurve, presetSlots) {
        if (pre.peqEnabled) presetSlots.firstOrNull { it?.curve == currentCurve } else null
    }

    BackHandler {
        when {
            showControlsSheet -> showControlsSheet = false
            pagerState.currentPage != 0 -> scope.launch { pagerState.animateScrollToPage(0) }
            showSignalDetail -> showSignalDetail = false
            showLyrics -> showLyrics = false
            else -> onDismiss()
        }
    }

    val track = if (uiState.upnpEnabled) {
        uiState.upnpTrack?.let { u ->
            TrackItem(
                uri = Uri.parse(u.artUrl ?: u.streamUrl),
                title = u.title,
                artist = u.artist.ifBlank { "UPnP Stream" },
                album = u.album
            )
        }
    } else {
        uiState.tracks.getOrNull(uiState.currentIndex)
    }

    var ambientArtBitmap by remember(track?.stableKey) {
        mutableStateOf<ImageBitmap?>(track?.let { ArtworkCache.peek(ArtworkCache.keyFor(it, true)) })
    }
    LaunchedEffect(track?.stableKey, track?.localCoverUri, track?.smbCoverPath) {
        val tr = track
        if (tr == null) {
            ambientArtBitmap = null
        } else {
            val key = ArtworkCache.keyFor(tr, true)
            ambientArtBitmap = ArtworkCache.peek(key) ?: ArtworkCache.load(context, tr, highRes = true)
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .offset { IntOffset(0, dragOffsetY.coerceAtLeast(0f).roundToInt()) }
            .then(
                if (AurallisColors.isLightMode) Modifier
                else Modifier.background(
                    Brush.verticalGradient(
                        listOf(
                            Color(0xFF1A1610),
                            Color(0xFF0E121A),
                            AurallisColors.BgChassis
                        )
                    )
                )
            )
            .pointerInput(showControlsSheet, pagerState.currentPage) {
                if (pagerState.currentPage != 0 && !showControlsSheet) return@pointerInput
                var accumY = 0f
                detectVerticalDragGestures(
                    onDragStart = { accumY = 0f },
                    onVerticalDrag = { _, dragAmount ->
                        accumY += dragAmount
                        if (!showControlsSheet && accumY > 0f) {
                            dragOffsetY = accumY
                        }
                    },
                    onDragEnd = {
                        if (showControlsSheet) {
                            if (accumY > 90f) showControlsSheet = false
                        } else {
                            if (accumY > 180f) {
                                onDismiss()
                            } else if (accumY < -110f) {
                                showControlsSheet = true
                            }
                        }
                        dragOffsetY = 0f
                        accumY = 0f
                    },
                    onDragCancel = {
                        dragOffsetY = 0f
                        accumY = 0f
                    }
                )
            }
    ) {
        if (AurallisColors.isLightMode) {
            AurallisBackdrop(modifier = Modifier.fillMaxSize())
        }
        val bgArt = ambientArtBitmap
        if (bgArt != null) {
            val canNativeBlur = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
            Image(
                bitmap = bgArt,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                alpha = if (AurallisColors.isLightMode) {
                    if (canNativeBlur) 0.52f else 0.20f
                } else {
                    if (canNativeBlur) 0.44f else 0.22f
                },
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        scaleX = 1.24f
                        scaleY = 1.24f
                    }
                    .then(
                        if (canNativeBlur) Modifier.blur(48.dp, edgeTreatment = BlurredEdgeTreatment.Unbounded)
                        else Modifier
                    )
            )
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        if (AurallisColors.isLightMode) {
                            Brush.verticalGradient(
                                colorStops = arrayOf(
                                    0.00f to Color(0x34F5F9FF),
                                    0.42f to Color(0x16FAFCFF),
                                    0.78f to Color(0x40F2F7FE),
                                    1.00f to Color(0x62EEF5FD)
                                )
                            )
                        } else {
                            Brush.verticalGradient(
                                colorStops = arrayOf(
                                    0.00f to Color(0x720A0D14),
                                    0.42f to Color(0x560C1018),
                                    0.78f to Color(0xA4090C12),
                                    1.00f to Color(0xCC080B10)
                                )
                            )
                        }
                    )
            )
        }
        // Ambient Champagne Gold halo behind album artwork
        Canvas(modifier = Modifier.fillMaxSize()) {
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        AurallisColors.Gold.copy(alpha = 0.14f),
                        AurallisColors.Amber.copy(alpha = 0.05f),
                        Color.Transparent
                    ),
                    center = Offset(size.width * 0.5f, size.height * 0.36f),
                    radius = size.width * 0.85f
                ),
                radius = size.width * 0.85f,
                center = Offset(size.width * 0.5f, size.height * 0.36f)
            )
        }

        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            val screenW = maxWidth
            val screenH = maxHeight
            val isWideLandscape = screenW > screenH * 1.15f && screenH < 560.dp
            val isCompactHeight = screenH < 740.dp
            val horizontalPad = if (screenW > 520.dp) 26.dp else 20.dp
            val verticalPad = if (isCompactHeight) 8.dp else 12.dp

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(vertical = verticalPad),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // 1. TOP BAR (always reserved & never clipped; title dead-centered even with 2 right-side buttons)
                Box(modifier = Modifier.fillMaxWidth().padding(horizontal = horizontalPad)) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.CenterStart)
                            .size(38.dp)
                            .clip(CircleShape)
                            .background(AurallisColors.BgCard.copy(alpha = 0.85f))
                            .border(1.dp, AurallisColors.BorderSubtle, CircleShape)
                            .clickable { onDismiss() },
                        contentAlignment = Alignment.Center
                    ) {
                        ChevronIcon(up = false, color = AurallisColors.TextPrimary, modifier = Modifier.size(18.dp))
                    }

                    Column(
                        modifier = Modifier.align(Alignment.Center),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = "Aurallis Core Player",
                            color = AurallisColors.GoldBright,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = 0.6.sp
                        )
                        if (uiState.rtSpeed > 0.01) {
                            val sp = String.format("%.2fx", uiState.rtSpeed)
                            Text(
                                text = if (uiState.bitPerfectActive) tr("USB 直接 • $sp", "USB Direct • $sp") else tr("標準出力 • $sp", "Standard • $sp"),
                                color = if (uiState.bitPerfectActive) AurallisColors.Emerald else AurallisColors.TextMuted,
                                fontSize = 10.sp,
                                fontFamily = FontFamily.Monospace
                            )
                        }
                        Spacer(modifier = Modifier.height(4.dp))
                        // Left/Right page indicator: "ー ・" (Now Playing) / "・ ー" (Queue)
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable {
                                    val target = if (pagerState.currentPage == 0) 1 else 0
                                    scope.launch { pagerState.animateScrollToPage(target) }
                                }
                                .padding(horizontal = 8.dp, vertical = 2.dp),
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            repeat(2) { pageIdx ->
                                val activePage = pagerState.currentPage == pageIdx
                                Box(
                                    modifier = Modifier
                                        .height(4.dp)
                                        .width(if (activePage) 16.dp else 4.dp)
                                        .clip(CircleShape)
                                        .background(AurallisColors.TextSecondary.copy(alpha = 0.45f))
                                )
                            }
                        }
                    }

                    if (pagerState.currentPage == 0) {
                        Row(
                            modifier = Modifier.align(Alignment.CenterEnd),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(38.dp)
                                    .clip(CircleShape)
                                    .background(if (showLyrics) AurallisColors.GoldDarkBg else AurallisColors.BgCard.copy(alpha = 0.85f))
                                    .border(1.dp, if (showLyrics) AurallisColors.Gold else AurallisColors.BorderSubtle, CircleShape)
                                    .clickable {
                                        showLyrics = !showLyrics
                                        if (showLyrics) {
                                            showRta = false
                                            showSignalDetail = false
                                        }
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                LyricsNoteIcon(
                                    color = if (showLyrics) AurallisColors.GoldBright else AurallisColors.TextSecondary,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .size(38.dp)
                                    .clip(CircleShape)
                                    .background(if (showRta) AurallisColors.GoldDarkBg else AurallisColors.BgCard.copy(alpha = 0.85f))
                                    .border(1.dp, if (showRta) AurallisColors.Gold else AurallisColors.BorderSubtle, CircleShape)
                                    .clickable {
                                        showRta = !showRta
                                        if (showRta) {
                                            showLyrics = false
                                            showSignalDetail = false
                                        }
                                    },
                                contentAlignment = Alignment.Center
                            ) {
                                WaveformIcon(
                                    color = if (showRta) AurallisColors.GoldBright else AurallisColors.TextSecondary,
                                    modifier = Modifier.size(19.dp)
                                )
                            }
                        }
                    }
                }

                HorizontalPager(
                    state = pagerState,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                ) { page ->
                    if (page == 0) {
                        Column(
                            modifier = Modifier.fillMaxSize(),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            if (isWideLandscape) {
                                // Wide landscape 2-pane layout (Left: Artwork, Right: Controls)
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .weight(1f)
                                        .padding(horizontal = horizontalPad, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(20.dp)
                                ) {
                                    BoxWithConstraints(
                                        modifier = Modifier
                                            .weight(0.44f)
                                            .fillMaxHeight(),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        val artSize = minOf(maxWidth, maxHeight).coerceAtLeast(96.dp)
                                        NowPlayingArtworkCard(
                                            track = track,
                                            uiState = uiState,
                                            settings = settings,
                                            telemetry = telemetry,
                                            showRta = showRta,
                                            showLyrics = showLyrics,
                                            showSignalDetail = showSignalDetail,
                                            activeQuickName = activeQuick?.name,
                                            activeMyPresetName = activeMyPreset?.name,
                                            onToggleDetail = { showSignalDetail = !showSignalDetail },
                                            onOpenQuickEq = { showQuickEq = true },
                                            onOpenMyPresets = {
                                                presetSlots = peqStore.load()
                                                showPresets = true
                                            },
                                            artSize = artSize,
                                            detailWidth = if (showSignalDetail && artSize < 260.dp) minOf(maxWidth, 380.dp) else artSize,
                                            detailHeight = if (showSignalDetail && artSize < 260.dp) maxHeight else artSize
                                        )
                                    }
                                    Column(
                                        modifier = Modifier
                                            .weight(0.56f)
                                            .fillMaxHeight()
                                            .verticalScroll(rememberScrollState()),
                                        verticalArrangement = Arrangement.Center,
                                        horizontalAlignment = Alignment.CenterHorizontally
                                    ) {
                                        NowPlayingControlsBlock(
                                            track = track,
                                            uiState = uiState,
                                            compact = true,
                                            onAddToPlaylist = {
                                                if (track != null && !uiState.upnpEnabled) {
                                                    addToPlaylistTarget = track
                                                }
                                            }
                                        )
                                    }
                                }
                            } else {
                                // Portrait & Square / Foldable (e.g. Galaxy Fold 1:1):
                                // Full-bleed BoxWithConstraints inside HorizontalPager gives ~28dp shadow headroom on all sides!
                                BoxWithConstraints(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .weight(1f)
                                        .padding(vertical = if (isCompactHeight) 4.dp else 8.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    val innerW = (maxWidth - horizontalPad * 2).coerceAtLeast(88.dp)
                                    val maxArtCap = if (innerW > 520.dp) 460.dp else innerW * 0.94f
                                    val artSize = minOf(innerW * 0.94f, (maxHeight - 16.dp).coerceAtLeast(88.dp), maxArtCap).coerceAtLeast(88.dp)
                                    val expandDetail = showSignalDetail && artSize < 260.dp
                                    val detailW = if (expandDetail) minOf(innerW * 0.96f, 440.dp) else artSize
                                    val detailH = if (expandDetail) maxHeight.coerceAtLeast(artSize) else artSize
                                    NowPlayingArtworkCard(
                                        track = track,
                                        uiState = uiState,
                                        settings = settings,
                                        telemetry = telemetry,
                                        showRta = showRta,
                                        showLyrics = showLyrics,
                                        showSignalDetail = showSignalDetail,
                                        activeQuickName = activeQuick?.name,
                                        activeMyPresetName = activeMyPreset?.name,
                                        onToggleDetail = { showSignalDetail = !showSignalDetail },
                                        onOpenQuickEq = { showQuickEq = true },
                                        onOpenMyPresets = {
                                            presetSlots = peqStore.load()
                                            showPresets = true
                                        },
                                        artSize = artSize,
                                        detailWidth = detailW,
                                        detailHeight = detailH
                                    )
                                }

                                // Bottom controls block — guaranteed visible & comfortably tappable on every aspect ratio!
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = horizontalPad)
                                        .widthIn(max = 520.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally
                                ) {
                                    NowPlayingControlsBlock(
                                        track = track,
                                        uiState = uiState,
                                        compact = isCompactHeight,
                                        onAddToPlaylist = {
                                            if (track != null && !uiState.upnpEnabled) {
                                                addToPlaylistTarget = track
                                            }
                                        }
                                    )
                                }
                                Spacer(modifier = Modifier.height(if (isCompactHeight) 10.dp else 18.dp))
                            }

                            // Bottom Upward Chevron Button (Tap or Swipe Up -> Volume / Organic / PEQ Sheet)
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(20.dp))
                                    .background(AurallisColors.BgCard.copy(alpha = 0.78f))
                                    .border(1.dp, AurallisColors.BorderSubtle, RoundedCornerShape(20.dp))
                                    .clickable { showControlsSheet = true }
                                    .padding(horizontal = 24.dp, vertical = if (isCompactHeight) 6.dp else 8.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                ChevronIcon(
                                    up = true,
                                    color = AurallisColors.GoldBright,
                                    strokeWidthDp = 2.2.dp,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    } else {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(horizontal = horizontalPad)
                        ) {
                            NowPlayingQueuePage(
                                uiState = uiState,
                                onSelectTrack = { pos -> AudioPlaybackEngine.playQueueItemAt(pos) },
                                onMoveUp = { pos -> AudioPlaybackEngine.moveQueueItem(pos, pos - 1) },
                                onMoveDown = { pos -> AudioPlaybackEngine.moveQueueItem(pos, pos + 1) },
                                onRemoveAt = { pos -> AudioPlaybackEngine.removeQueueItemAt(pos) }
                            )
                        }
                    }
                }
            }
        }

        // Pop-up Quick Controls Sheet (Volume, Organic Engine, PEQ)
        AnimatedVisibility(
            visible = showControlsSheet,
            enter = fadeIn(),
            exit = fadeOut()
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.52f))
                    .clickable { showControlsSheet = false }
            )
        }

        AnimatedVisibility(
            visible = showControlsSheet,
            enter = slideInVertically(initialOffsetY = { it }) + fadeIn(),
            exit = slideOutVertically(targetOffsetY = { it }) + fadeOut(),
            modifier = Modifier.align(Alignment.BottomCenter)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 560.dp)
                    .clip(RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp))
                    .background(AurallisColors.BgHeader)
                    .border(1.dp, AurallisColors.BorderControl, RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp))
                    .navigationBarsPadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 18.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // Sheet handle (tap to collapse)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showControlsSheet = false }
                        .padding(vertical = 2.dp),
                    contentAlignment = Alignment.Center
                ) {
                    ChevronIcon(up = false, color = AurallisColors.Gold, modifier = Modifier.size(22.dp))
                }

                // 1. Digital Volume
                AurallisCard(
                    title = tr("音量", "Volume"),
                    trailing = {
                        Text(
                            text = tr("上限 ${String.format("%.1f", settings.maxVolumeDb)} dB", "Max ${String.format("%.1f", settings.maxVolumeDb)} dB"),
                            color = AurallisColors.Amber,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (settings.muted) "MUTE" else String.format("%.1f dB", settings.volumeDb),
                            color = if (settings.muted) AurallisColors.DangerRed else AurallisColors.GoldBright,
                            fontSize = 18.sp,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(AurallisColors.BgControl)
                                    .border(1.dp, AurallisColors.BorderControl, RoundedCornerShape(8.dp))
                                    .clickable { AudioPlaybackEngine.updateVolume(settings.volumeDb - 0.5, false) }
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text("−0.5", color = AurallisColors.GoldBright, fontSize = 12.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                            }
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(AurallisColors.BgControl)
                                    .border(1.dp, AurallisColors.BorderControl, RoundedCornerShape(8.dp))
                                    .clickable { AudioPlaybackEngine.updateVolume(settings.volumeDb + 0.5, false) }
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text("+0.5", color = AurallisColors.GoldBright, fontSize = 12.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                            }
                            OutlinedButton(
                                onClick = { AudioPlaybackEngine.updateVolume(settings.volumeDb, !settings.muted) },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                            ) { Text(if (settings.muted) tr("解除", "Unmute") else tr("ミュート", "Mute"), fontSize = 11.sp, color = AurallisColors.TextPrimary) }
                        }
                    }
                    SafeVolumeBar(
                        volumeDb = settings.volumeDb,
                        maxVolumeDb = settings.maxVolumeDb,
                        muted = settings.muted,
                        onVolumeChange = { AudioPlaybackEngine.updateVolume(it, false) }
                    )
                }

                // 2. Quick Organic Engine
                val org = settings.organic
                val quickLowRateBypass = settings.outputMode == OutputMode.PCM && settings.targetRateMode.mult in listOf(0, 2)
                AurallisCard(
                    title = "Aurallis Organic Engine",
                    accent = AurallisColors.Amber,
                    trailing = {
                        Text(
                            text = tr("詳細へ ›", "Details ›"),
                            color = AurallisColors.Gold,
                            fontSize = 11.sp,
                            modifier = Modifier.clickable {
                                showControlsSheet = false
                                onDismiss()
                                onJumpToTab(1)
                            }
                        )
                    }
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OrganicStageVisual(
                            topology = org.topology,
                            lit = org.enabled,
                            bypassed = quickLowRateBypass,
                            intensity = ((org.drive + org.iron) / 200.0).coerceIn(0.0, 1.0),
                            showBadge = false,
                            onClick = { AudioPlaybackEngine.updateOrganic(org.copy(enabled = !org.enabled)) },
                            modifier = Modifier.size(width = 36.dp, height = 56.dp)
                        )
                        Column(
                            modifier = Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Switch(
                                    checked = org.enabled,
                                    onCheckedChange = { AudioPlaybackEngine.updateOrganic(org.copy(enabled = it)) }
                                )
                                OrganicTopology.entries.forEach { topo ->
                                    val sel = org.topology == topo
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .clip(RoundedCornerShape(7.dp))
                                            .background(if (sel && org.enabled) AurallisColors.AmberBg else AurallisColors.BgControl)
                                            .border(
                                                1.dp,
                                                if (sel && org.enabled) AurallisColors.Amber else AurallisColors.BorderSubtle,
                                                RoundedCornerShape(7.dp)
                                            )
                                            .clickable {
                                                AudioPlaybackEngine.updateOrganic(
                                                    org.copy(
                                                        enabled = true,
                                                        topology = topo,
                                                        drive = topo.recDrive,
                                                        iron = topo.recIron,
                                                        harmonic = topo.recHarmonic
                                                    )
                                                )
                                            }
                                            .padding(vertical = 7.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = when (topo) {
                                                OrganicTopology.WARM -> "SET"
                                                OrganicTopology.RICH -> "POWER"
                                                OrganicTopology.CLASS_A -> tr("純A級", "Class A")
                                            },
                                            color = if (sel && org.enabled) AurallisColors.Amber else AurallisColors.TextSecondary,
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // 3. Quick PEQ / Pre-DSP
                val pre = settings.preDsp
                AurallisCard(
                    title = "PEQ / Pre-DSP",
                    accent = AurallisColors.IceBlue,
                    trailing = {
                        Text(
                            text = tr("詳細へ ›", "Details ›"),
                            color = AurallisColors.Gold,
                            fontSize = 11.sp,
                            modifier = Modifier.clickable {
                                showControlsSheet = false
                                onDismiss()
                                onJumpToTab(0)
                            }
                        )
                    }
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Switch(
                                checked = pre.peqEnabled,
                                onCheckedChange = { AudioPlaybackEngine.updatePreDsp(pre.copy(peqEnabled = it)) }
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = if (pre.peqEnabled) tr("12バンド PEQ ON", "12-Band PEQ ON") else tr("12バンド PEQ OFF", "12-Band PEQ OFF"),
                                color = if (pre.peqEnabled) AurallisColors.IceBlue else AurallisColors.TextMuted,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                        Text(
                            text = if (pre.crossfeedLevel > 0) "XFeed ${pre.crossfeedLevel}" else "XFeed OFF",
                            color = AurallisColors.TextSecondary,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }
            }
        }

        // Now Playing Quick EQ Dialog (includes Flat (OFF))
        if (showQuickEq) {
            QuickEqDialog(
                peqEnabled = pre.peqEnabled,
                activePreset = activeQuick,
                onDismiss = { showQuickEq = false },
                onSelect = { preset ->
                    AudioPlaybackEngine.updatePreDsp(preset.curve.applyTo(pre))
                    showQuickEq = false
                },
                onFlatOff = {
                    AudioPlaybackEngine.updatePreDsp(
                        pre.copy(peqEnabled = false, peqPreampDb = 0.0, bands = PreDspSettings.defaultPeqBands())
                    )
                    showQuickEq = false
                }
            )
        }

        // Now Playing My Presets Dialog
        if (showPresets) {
            PresetDialog(
                slots = presetSlots,
                current = currentCurve,
                onDismiss = { showPresets = false },
                onRecall = { curve ->
                    AudioPlaybackEngine.updatePreDsp(curve.applyTo(pre))
                    showPresets = false
                },
                onChange = { index, preset ->
                    peqStore.save(index, preset)
                    presetSlots = presetSlots.toMutableList().also { it[index] = preset }
                }
            )
        }

        // Now Playing Add-to-Playlist Dialog
        addToPlaylistTarget?.let { target ->
            AddToPlaylistDialog(
                title = target.title,
                playlists = uiState.playlists,
                onDismiss = { addToPlaylistTarget = null },
                onSelectPlaylist = { pl ->
                    AudioPlaybackEngine.addTracksToPlaylist(pl.id, listOf(target))
                    Toast.makeText(context, tr("「${pl.name}」に追加しました", "Added to \"${pl.name}\""), Toast.LENGTH_SHORT).show()
                    addToPlaylistTarget = null
                },
                onCreateAndAdd = { newName ->
                    AudioPlaybackEngine.createPlaylist(newName, listOf(target))
                    Toast.makeText(context, tr("「$newName」を作成して追加しました", "Created \"$newName\" and added track"), Toast.LENGTH_SHORT).show()
                    addToPlaylistTarget = null
                }
            )
        }
    }
}

@Composable
private fun NowPlayingArtworkCard(
    track: TrackItem?,
    uiState: PlaybackUiState,
    settings: DspSettings,
    telemetry: SpectrumTelemetry,
    showRta: Boolean,
    showLyrics: Boolean,
    showSignalDetail: Boolean,
    activeQuickName: String?,
    activeMyPresetName: String?,
    onToggleDetail: () -> Unit,
    onOpenQuickEq: () -> Unit,
    onOpenMyPresets: () -> Unit,
    artSize: Dp,
    detailWidth: Dp,
    detailHeight: Dp
) {
    val boxW = if (showSignalDetail) detailWidth else artSize
    val boxH = if (showSignalDetail) detailHeight else artSize
    val corner = if (artSize >= 180.dp) 18.dp else 12.dp

    val isLight = settings.lightMode
    Box(
        modifier = Modifier
            .width(boxW)
            .height(boxH)
            .drawBehind {
                val radiusPx = corner.toPx()
                val baseShadowColor = Color(0xFF1A1510)
                drawIntoCanvas { canvas ->
                    // Soft ambient diffuse shadow (zero harsh edges or vertical clipping)
                    val ambientPaint = Paint().apply {
                        isAntiAlias = true
                        color = baseShadowColor.copy(alpha = if (isLight) 0.22f else 0.48f).toArgb()
                        maskFilter = BlurMaskFilter(18.dp.toPx(), BlurMaskFilter.Blur.NORMAL)
                    }
                    val ambientDy = 7.dp.toPx()
                    canvas.nativeCanvas.drawRoundRect(
                        0f,
                        ambientDy,
                        size.width,
                        size.height + ambientDy,
                        radiusPx,
                        radiusPx,
                        ambientPaint
                    )
                    // Subtle closer contact shadow for natural depth
                    val contactPaint = Paint().apply {
                        isAntiAlias = true
                        color = baseShadowColor.copy(alpha = if (isLight) 0.11f else 0.28f).toArgb()
                        maskFilter = BlurMaskFilter(6.dp.toPx(), BlurMaskFilter.Blur.NORMAL)
                    }
                    val contactDy = 3.dp.toPx()
                    canvas.nativeCanvas.drawRoundRect(
                        1.dp.toPx(),
                        contactDy,
                        size.width - 1.dp.toPx(),
                        size.height + contactDy,
                        radiusPx,
                        radiusPx,
                        contactPaint
                    )
                }
            }
            .clip(RoundedCornerShape(corner))
            .clickable(enabled = !showRta && !showLyrics) { onToggleDetail() },
        contentAlignment = Alignment.Center
    ) {
        TrackArtwork(
            track = track,
            highRes = true,
            cornerRadius = corner,
            borderColor = AurallisColors.Gold.copy(alpha = 0.45f),
            modifier = Modifier.size(artSize)
        )

        // In-artwork Synced / Plain Online Lyrics Overlay (tap synced line to seek!)
        androidx.compose.animation.AnimatedVisibility(
            visible = showLyrics && !showSignalDetail && !showRta,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.fillMaxSize()
        ) {
            NowPlayingLyricsOverlay(
                track = track,
                positionSec = uiState.positionSec,
                durationSec = uiState.durationSec,
                corner = corner,
                onSeekTo = { AudioPlaybackEngine.seekTo(it) }
            )
        }

        // In-artwork Spectrum + EQ Curve Overlay (keeps dimmed artwork subtly visible underneath)
        androidx.compose.animation.AnimatedVisibility(
            visible = showRta && !showSignalDetail && !showLyrics,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.fillMaxSize()
        ) {
            NowPlayingRtaEqOverlay(
                telemetry = telemetry,
                pre = settings.preDsp,
                activeQuickName = activeQuickName,
                activeMyPresetName = activeMyPresetName,
                corner = corner,
                onOpenQuickEq = onOpenQuickEq,
                onOpenMyPresets = onOpenMyPresets
            )
        }

        androidx.compose.animation.AnimatedVisibility(
            visible = showSignalDetail,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.fillMaxSize()
        ) {
            val pre = settings.preDsp
            val activePeqBands = pre.bands.count { it.enabled && abs(it.gainDb) > 0.01 }
            val preParts = buildList {
                if (pre.peqEnabled) add("PEQ ON (${activePeqBands}B, Pre ${String.format("%+.1f", pre.peqPreampDb)}dB)")
                if (pre.crossfeedLevel > 0) add("${if (pre.crossfeedMode == 1) "ITD" else "BS2B"} Lv.${pre.crossfeedLevel}")
                if (pre.loudnessEnabled) add("ISO226")
                if (pre.loudnessNormEnabled) add("${if (pre.loudnessNormMode == LoudnessNormMode.TRACK) tr("Norm曲", "Norm Trk") else tr("Norm動", "Norm Dyn")} ${pre.loudnessNormTargetLufs.roundToInt()}LUFS")
                if (pre.nosSincComp) add(tr("NOS補償", "NOS Comp"))
                if (pre.invertPolarity) add(tr("極性反転", "Inv Phase"))
                if (abs(pre.balanceDb) > 0.05) add("Bal ${String.format("%+.1f", pre.balanceDb)}dB")
            }
            val preSummary = if (preParts.isEmpty()) "Bypass" else preParts.joinToString(" • ")
            val org = settings.organic
            val orgSummary = if (org.enabled) {
                "${org.topology.pcTitle} (D:${org.drive.toInt()} I:${org.iron.toInt()} H:${org.harmonic.toInt()} ${if (org.voicing) tr("質感ON", "Voice ON") else "Flat"})"
            } else {
                "Bypass"
            }
            val modOrShaperLabel = if (settings.outputMode == OutputMode.PCM) "PCM Shaper" else "DSD Modulator"
            val modOrShaperVal = if (settings.outputMode == OutputMode.PCM) settings.pcmShaperName else settings.modulatorName

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .background(AurallisColors.BgOled.copy(alpha = 0.92f))
                    .border(1.dp, AurallisColors.Gold.copy(alpha = 0.65f), RoundedCornerShape(corner))
                    .verticalScroll(rememberScrollState())
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = tr("出力・DSP 詳細", "Output & DSP Details"),
                        color = AurallisColors.TextPrimary,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = 0.4.sp
                    )
                    Text(
                        text = if (uiState.bitPerfectActive) tr("USB 直接", "USB Direct") else tr("標準出力", "Standard"),
                        color = if (uiState.bitPerfectActive) AurallisColors.Emerald else AurallisColors.Gold,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace
                    )
                }
                HorizontalDivider(color = AurallisColors.BorderSubtle)
                if (track?.isSmb == true) {
                    SignalDetailLine("SOURCE", tr("SMB2/3 (8MB 先読みキャッシュ)", "SMB2/3 (8MB Read-Ahead Cache)"))
                }
                SignalDetailLine("INPUT", uiState.inputInfo)
                if (uiState.inputBitrateInfo.isNotBlank()) {
                    SignalDetailLine("BITRATE", uiState.inputBitrateInfo)
                }
                SignalDetailLine("OUTPUT", uiState.outputInfo, highlight = uiState.bitPerfectActive)
                SignalDetailLine("FILTER", "${settings.filterName} (${uiState.firTaps} taps)")
                SignalDetailLine(modOrShaperLabel.uppercase(), modOrShaperVal)
                SignalDetailLine("ORGANIC", orgSummary)
                SignalDetailLine("PRE-DSP", preSummary)
                SignalDetailLine(
                    "VOLUME",
                    "${if (settings.muted) "MUTED" else String.format("%.1f dB", settings.volumeDb)} (${tr("上限", "Max")} ${String.format("%.1f", settings.maxVolumeDb)} dB)"
                )
                SignalDetailLine(
                    "HEADROOM",
                    if (settings.safeHeadroom) {
                        "ON • Peak ${String.format("%.1f", uiState.peakDbtp)} dBTP • GR ${String.format("%.1f", uiState.grDb)} dB"
                    } else {
                        "OFF"
                    }
                )
                if (uiState.bitPerfectActive && uiState.usbPrimedUrbs > 0L) {
                    SignalDetailLine(
                        "USB IO",
                        "UR:${uiState.usbUnderruns} IO:${uiState.usbIoDrains} XE:${uiState.usbIsoErrors} • Q:${uiState.usbMinInFlight}/${uiState.usbPrimedUrbs} • max:${uiState.usbMaxGapMs}ms"
                    )
                }
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = tr("タップしてジャケットに戻る", "Tap to return to artwork"),
                    color = AurallisColors.TextMuted,
                    fontSize = 10.sp,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
    }
}

@Composable
private fun NowPlayingLyricsOverlay(
    track: TrackItem?,
    positionSec: Double,
    durationSec: Double,
    corner: Dp,
    onSeekTo: (Double) -> Unit
) {
    val context = LocalContext.current
    var retryNonce by remember { mutableIntStateOf(0) }
    var loading by remember(track?.stableKey) { mutableStateOf(false) }
    var lyrics by remember(track?.stableKey) {
        mutableStateOf<TrackLyrics?>(track?.let { LyricsRepository.peekCached(context, it, durationSec) })
    }

    LaunchedEffect(track?.stableKey, retryNonce) {
        val tr = track
        if (tr == null) {
            lyrics = null
            loading = false
            return@LaunchedEffect
        }
        val force = retryNonce > 0
        if (!force) {
            val cached = LyricsRepository.peekCached(context, tr, durationSec)
            if (cached != null) {
                lyrics = cached
                loading = false
                return@LaunchedEffect
            }
        }
        loading = true
        lyrics = LyricsRepository.fetchLyrics(context, tr, durationSec, forceRefresh = force)
        loading = false
    }

    val light = AurallisColors.isLightMode
    val scrimColor = if (light) Color(0xFFF6F9FF).copy(alpha = 0.86f) else AurallisColors.BgOled.copy(alpha = 0.88f)
    val listState = rememberLazyListState()

    val synced = lyrics?.syncedLines.orEmpty()
    val activeIdx = remember(synced, positionSec) {
        if (synced.isEmpty()) -1
        else {
            var found = -1
            for (i in synced.indices) {
                if (synced[i].timeSec <= positionSec + 0.15) found = i else break
            }
            found
        }
    }

    LaunchedEffect(activeIdx, synced.size) {
        if (activeIdx >= 0 && synced.isNotEmpty()) {
            try {
                listState.animateScrollToItem(index = activeIdx, scrollOffset = -220)
            } catch (_: Throwable) {}
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(scrimColor)
            .border(1.dp, AurallisColors.Gold.copy(alpha = 0.55f), RoundedCornerShape(corner))
    ) {
        when {
            loading -> {
                Column(
                    modifier = Modifier.align(Alignment.Center),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    CircularProgressIndicator(
                        color = AurallisColors.GoldBright,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(26.dp)
                    )
                    Text(
                        text = tr("歌詞を取得中...", "Fetching lyrics..."),
                        color = AurallisColors.TextSecondary,
                        fontSize = 12.sp
                    )
                }
            }
            synced.isNotEmpty() -> {
                LazyColumn(
                    state = listState,
                    contentPadding = PaddingValues(horizontal = 18.dp, vertical = 88.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.fillMaxSize()
                ) {
                    items(synced.withIndex().toList(), key = { "${it.index}:${it.value.timeSec}" }) { (idx, line) ->
                        val isActive = idx == activeIdx
                        Text(
                            text = line.text,
                            color = if (isActive) {
                                AurallisColors.TextPrimary
                            } else {
                                AurallisColors.TextSecondary.copy(alpha = 0.65f)
                            },
                            fontSize = if (isActive) 16.sp else 13.5.sp,
                            fontWeight = if (isActive) FontWeight.Bold else FontWeight.Medium,
                            lineHeight = if (isActive) 23.sp else 20.sp,
                            textAlign = TextAlign.Center,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { onSeekTo(line.timeSec) }
                                .padding(horizontal = 10.dp, vertical = 5.dp)
                        )
                    }
                }
            }
            lyrics != null && lyrics!!.plainText.isNotBlank() -> {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 18.dp, vertical = 22.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = lyrics!!.plainText,
                        color = AurallisColors.TextPrimary,
                        fontSize = 13.5.sp,
                        lineHeight = 22.sp,
                        textAlign = TextAlign.Center
                    )
                }
            }
            else -> {
                Column(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(20.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = tr("歌詞が見つかりませんでした", "Lyrics not found"),
                        color = AurallisColors.TextSecondary,
                        fontSize = 13.sp,
                        textAlign = TextAlign.Center
                    )
                    OutlinedButton(
                        onClick = { retryNonce++ },
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp)
                    ) {
                        Text(tr("再取得", "Retry"), color = AurallisColors.GoldBright, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

@Composable
private fun NowPlayingRtaEqOverlay(
    telemetry: SpectrumTelemetry,
    pre: PreDspSettings,
    activeQuickName: String?,
    activeMyPresetName: String?,
    corner: Dp,
    onOpenQuickEq: () -> Unit,
    onOpenMyPresets: () -> Unit
) {
    val samples = 140
    val freqs = remember {
        DoubleArray(samples) { i ->
            val t = i.toDouble() / (samples - 1)
            PeqMath.MIN_FREQ * (PeqMath.MAX_FREQ / PeqMath.MIN_FREQ).pow(t)
        }
    }
    val totalDb = remember(pre.peqEnabled, pre.bands) {
        DoubleArray(samples).also { out ->
            if (pre.peqEnabled) {
                PeqMath.evaluateResponseDb(pre.bands, freqs, out, null, -1)
            }
        }
    }
    val logSpan = remember { ln(PeqMath.MAX_FREQ / PeqMath.MIN_FREQ) }
    val labelPaint = remember {
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = AurallisColors.TextMuted.copy(alpha = 0.72f).toArgb()
            typeface = Typeface.MONOSPACE
            textAlign = Paint.Align.CENTER
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(AurallisColors.BgOled.copy(alpha = 0.72f))
            .border(1.dp, AurallisColors.Gold.copy(alpha = 0.35f), RoundedCornerShape(corner))
            .padding(horizontal = 10.dp, vertical = 8.dp)
    ) {
        // Subtle understated EQ preset buttons docked at top of artwork
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val quickLabel = when {
                !pre.peqEnabled -> tr("かんたん: OFF", "Quick: OFF")
                activeQuickName != null -> tr("かんたん: $activeQuickName", "Quick: $activeQuickName")
                else -> tr("かんたんEQ", "Quick EQ")
            }
            val presetLabel = if (pre.peqEnabled && activeMyPresetName != null) {
                tr("マイ: $activeMyPresetName", "My: $activeMyPresetName")
            } else {
                tr("マイプリセット", "My Presets")
            }
            SubtleOverlayEqPill(
                label = quickLabel,
                active = pre.peqEnabled && activeQuickName != null,
                onClick = onOpenQuickEq,
                modifier = Modifier.weight(1f)
            )
            SubtleOverlayEqPill(
                label = presetLabel,
                active = pre.peqEnabled && activeMyPresetName != null,
                onClick = onOpenMyPresets,
                modifier = Modifier.weight(1f)
            )
        }

        Spacer(modifier = Modifier.height(6.dp))

        // Background Spectrum Analyzer + Foreground EQ Frequency Response Curve
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
        ) {
            val padL = 6.dp.toPx()
            val padR = 6.dp.toPx()
            val padT = 8.dp.toPx()
            val padB = 18.dp.toPx()
            val plotW = (size.width - padL - padR).coerceAtLeast(24f)
            val plotH = (size.height - padT - padB).coerceAtLeast(24f)
            val bottomY = padT + plotH

            // 1. Background 32-band RTA spectrum (richer translucent backdrop behind EQ curve)
            val bands = telemetry.bands
            val count = bands.size.coerceAtLeast(1)
            val gap = 2.dp.toPx()
            val barW = ((plotW - gap * (count - 1)) / count).coerceAtLeast(2f)
            val specBrush = Brush.verticalGradient(
                colors = listOf(
                    AurallisColors.Amber.copy(alpha = 0.58f),
                    AurallisColors.Gold.copy(alpha = 0.44f),
                    AurallisColors.GoldDim.copy(alpha = 0.18f)
                ),
                startY = padT,
                endY = bottomY
            )
            val capH = 2.dp.toPx()
            for (i in 0 until count) {
                val frac = (bands[i].coerceIn(0, 99) / 99f)
                val barH = (plotH * frac * 0.92f).coerceAtLeast(2f)
                val x = padL + i * (barW + gap)
                val topY = bottomY - barH
                drawRoundRect(
                    brush = specBrush,
                    topLeft = Offset(x, topY),
                    size = Size(barW, barH),
                    cornerRadius = CornerRadius(2.dp.toPx(), 2.dp.toPx())
                )
                if (frac > 0.04f) {
                    drawRoundRect(
                        color = AurallisColors.GoldBright.copy(alpha = 0.52f),
                        topLeft = Offset(x, topY),
                        size = Size(barW, capH.coerceAtMost(barH)),
                        cornerRadius = CornerRadius(1.5.dp.toPx(), 1.5.dp.toPx())
                    )
                }
            }

            // 2. Subtle reference grid (+6, 0, -6 dB)
            fun dbToY(db: Double): Float {
                val clamped = db.coerceIn(-PeqMath.MAX_DB, PeqMath.MAX_DB)
                val norm = (PeqMath.MAX_DB - clamped) / (2.0 * PeqMath.MAX_DB)
                return padT + (norm * plotH).toFloat()
            }
            val zeroY = dbToY(0.0)
            drawLine(
                color = Color.White.copy(alpha = 0.07f),
                start = Offset(padL, dbToY(6.0)),
                end = Offset(padL + plotW, dbToY(6.0)),
                strokeWidth = 0.75.dp.toPx()
            )
            drawLine(
                color = Color.White.copy(alpha = 0.07f),
                start = Offset(padL, dbToY(-6.0)),
                end = Offset(padL + plotW, dbToY(-6.0)),
                strokeWidth = 0.75.dp.toPx()
            )
            drawLine(
                color = Color.White.copy(alpha = 0.15f),
                start = Offset(padL, zeroY),
                end = Offset(padL + plotW, zeroY),
                strokeWidth = 0.9.dp.toPx()
            )

            // 3. Foreground EQ curve (Active = luminous champagne gold; OFF = greyed-out flat line)
            if (!pre.peqEnabled) {
                drawLine(
                    color = AurallisColors.TextMuted.copy(alpha = 0.48f),
                    start = Offset(padL, zeroY),
                    end = Offset(padL + plotW, zeroY),
                    strokeWidth = 2.dp.toPx(),
                    cap = StrokeCap.Round
                )
            } else {
                val curvePath = Path()
                val fillPath = Path()
                for (i in totalDb.indices) {
                    val x = padL + (i.toFloat() / (samples - 1)) * plotW
                    val y = dbToY(totalDb[i])
                    if (i == 0) {
                        curvePath.moveTo(x, y)
                        fillPath.moveTo(x, zeroY)
                        fillPath.lineTo(x, y)
                    } else {
                        curvePath.lineTo(x, y)
                        fillPath.lineTo(x, y)
                    }
                }
                fillPath.lineTo(padL + plotW, zeroY)
                fillPath.close()

                drawPath(fillPath, color = AurallisColors.Gold.copy(alpha = 0.14f))
                drawPath(
                    path = curvePath,
                    color = AurallisColors.GoldBright,
                    style = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                )
            }

            // 4. Subtle bottom frequency labels
            labelPaint.textSize = 8.5.sp.toPx()
            val freqTicks = listOf(50.0 to "50", 200.0 to "200", 1000.0 to "1k", 5000.0 to "5k", 16000.0 to "16k")
            drawIntoCanvas { canvas ->
                freqTicks.forEach { (hz, lbl) ->
                    val norm = (ln(hz / PeqMath.MIN_FREQ) / logSpan).toFloat().coerceIn(0f, 1f)
                    val x = padL + norm * plotW
                    canvas.nativeCanvas.drawText(lbl, x, size.height - 3.dp.toPx(), labelPaint)
                }
            }
        }
    }
}

@Composable
private fun SubtleOverlayEqPill(
    label: String,
    active: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val shape = RoundedCornerShape(7.dp)
    Box(
        modifier = modifier
            .clip(shape)
            .background(
                if (active) AurallisColors.GoldDarkBg.copy(alpha = 0.45f)
                else AurallisColors.BgOled.copy(alpha = 0.42f)
            )
            .border(
                0.75.dp,
                if (active) AurallisColors.Gold.copy(alpha = 0.45f)
                else AurallisColors.BorderSubtle.copy(alpha = 0.45f),
                shape
            )
            .clickable { onClick() }
            .padding(horizontal = 8.dp, vertical = 5.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = if (active) AurallisColors.GoldBright.copy(alpha = 0.88f) else AurallisColors.TextSecondary.copy(alpha = 0.78f),
            fontSize = 10.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun NowPlayingControlsBlock(
    track: TrackItem?,
    uiState: PlaybackUiState,
    compact: Boolean,
    onAddToPlaylist: () -> Unit
) {
    // Track Title & Artist first for clean visual hierarchy
    Text(
        text = track?.title ?: tr("曲を選択してください", "Select a track"),
        color = AurallisColors.TextPrimary,
        fontSize = if (compact) 18.sp else 20.sp,
        fontWeight = FontWeight.Bold,
        textAlign = TextAlign.Center,
        maxLines = if (compact) 1 else 2,
        overflow = TextOverflow.Ellipsis
    )
    Spacer(modifier = Modifier.height(3.dp))
    val subline = listOfNotNull(
        track?.artist?.takeIf { it.isNotBlank() },
        track?.album?.takeIf { it.isNotBlank() }
    ).joinToString(" — ")
    if (subline.isNotBlank()) {
        Text(
            text = subline,
            color = AurallisColors.TextSecondary,
            fontSize = if (compact) 12.sp else 13.sp,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }

    Spacer(modifier = Modifier.height(if (compact) 6.dp else 10.dp))

    // Subtle compact Audio Signal Line + DSD / Hi-Res Badge below artist
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (uiState.currentTrackDsd || track?.isDsd == true) {
            DsdBadge()
        } else if (uiState.currentTrackHiRes || track?.isHiRes == true) {
            HiResBadge()
        }
        val rateSummary = when {
            uiState.isNativePassthrough && uiState.compactInputInfo.isNotBlank() -> uiState.compactInputInfo
            uiState.compactOutputInfo.isNotBlank() -> "${uiState.compactInputInfo} → ${uiState.compactOutputInfo}"
            else -> uiState.inputInfo
        }
        Text(
            text = rateSummary,
            color = if (uiState.bitPerfectActive) AurallisColors.Emerald else AurallisColors.TextSecondary,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }

    Spacer(modifier = Modifier.height(if (compact) 10.dp else 16.dp))

    // Qobuz-style Softly Glowing Champagne Gold Seek Bar
    val dur = uiState.durationSec.coerceAtLeast(1.0)
    var seeking by remember { mutableStateOf(false) }
    var seekFrac by remember { mutableFloatStateOf(0f) }
    val liveFrac = (uiState.positionSec / dur).toFloat().coerceIn(0f, 1f)

    GlowingSeekBar(
        progress = if (seeking) seekFrac else liveFrac,
        enabled = uiState.isPlaying && uiState.durationSec > 0.0,
        onSeekStart = { seeking = true },
        onSeekChange = { seekFrac = it },
        onSeekFinish = {
            AudioPlaybackEngine.seekTo(it * dur)
            seeking = false
        }
    )
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = formatTimeMs(if (seeking) seekFrac * dur else uiState.positionSec),
            color = AurallisColors.TextPrimary,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace
        )
        Text(
            text = formatTimeMs(uiState.durationSec),
            color = AurallisColors.TextPrimary,
            fontSize = 11.sp,
            fontFamily = FontFamily.Monospace
        )
    }

    Spacer(modifier = Modifier.height(if (compact) 10.dp else 18.dp))

    // Main Transport Controls (100% Crisp Monochrome Vector Icons)
    val skipSize = if (compact) 46.dp else 50.dp
    val playSize = if (compact) 62.dp else 68.dp
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(skipSize)
                .clip(CircleShape)
                .background(AurallisColors.BgCard)
                .border(1.dp, AurallisColors.BorderSubtle, CircleShape)
                .clickable { AudioPlaybackEngine.prevTrack() },
            contentAlignment = Alignment.Center
        ) {
            PrevTrackIcon(color = AurallisColors.TextPrimary, modifier = Modifier.size(if (compact) 20.dp else 22.dp))
        }

        Box(
            modifier = Modifier
                .size(playSize)
                .shadow(18.dp, CircleShape, ambientColor = AurallisColors.GoldBright, spotColor = AurallisColors.Gold)
                .clip(CircleShape)
                .background(Brush.linearGradient(listOf(AurallisColors.GoldBright, AurallisColors.Gold)))
                .clickable { AudioPlaybackEngine.togglePlayPause() },
            contentAlignment = Alignment.Center
        ) {
            if (uiState.isPlaying && !uiState.isPaused) {
                PauseIcon(color = AurallisColors.BgChassis, modifier = Modifier.size(if (compact) 25.dp else 28.dp))
            } else {
                PlayIcon(color = AurallisColors.BgChassis, modifier = Modifier.size(if (compact) 25.dp else 28.dp))
            }
        }

        Box(
            modifier = Modifier
                .size(skipSize)
                .clip(CircleShape)
                .background(AurallisColors.BgCard)
                .border(1.dp, AurallisColors.BorderSubtle, CircleShape)
                .clickable { AudioPlaybackEngine.nextTrack() },
            contentAlignment = Alignment.Center
        ) {
            NextTrackIcon(color = AurallisColors.TextPrimary, modifier = Modifier.size(if (compact) 20.dp else 22.dp))
        }
    }

    Spacer(modifier = Modifier.height(if (compact) 10.dp else 16.dp))

    // Secondary Controls Row: Shuffle • Repeat • Favorite Heart • Add to Playlist (+)
    val isCurFav = track != null && (track.stableKey in uiState.favoriteKeys || track.uri.toString() in uiState.favoriteKeys)
    val repeatActive = uiState.repeatMode != RepeatMode.OFF
    val canAddPlaylist = track != null && !uiState.upnpEnabled
    val secSize = if (compact) 38.dp else 42.dp
    Row(
        modifier = Modifier.fillMaxWidth(0.86f),
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(secSize)
                .clip(CircleShape)
                .background(if (uiState.shuffleEnabled) AurallisColors.GoldDarkBg else Color.Transparent)
                .border(
                    1.dp,
                    if (uiState.shuffleEnabled) AurallisColors.Gold else AurallisColors.BorderSubtle.copy(alpha = 0.65f),
                    CircleShape
                )
                .clickable { AudioPlaybackEngine.toggleShuffle() },
            contentAlignment = Alignment.Center
        ) {
            ShuffleIcon(
                color = if (uiState.shuffleEnabled) AurallisColors.GoldBright else AurallisColors.TextSecondary,
                modifier = Modifier.size(if (compact) 18.dp else 20.dp)
            )
        }

        Box(
            modifier = Modifier
                .size(secSize)
                .clip(CircleShape)
                .background(if (repeatActive) AurallisColors.GoldDarkBg else Color.Transparent)
                .border(
                    1.dp,
                    if (repeatActive) AurallisColors.Gold else AurallisColors.BorderSubtle.copy(alpha = 0.65f),
                    CircleShape
                )
                .clickable { AudioPlaybackEngine.cycleRepeatMode() },
            contentAlignment = Alignment.Center
        ) {
            RepeatIcon(
                one = uiState.repeatMode == RepeatMode.ONE,
                color = if (repeatActive) AurallisColors.GoldBright else AurallisColors.TextSecondary,
                modifier = Modifier.size(if (compact) 18.dp else 20.dp)
            )
        }

        Box(
            modifier = Modifier
                .size(secSize + 2.dp)
                .clip(CircleShape)
                .background(if (isCurFav) AurallisColors.GoldDarkBg else Color.Transparent)
                .border(
                    1.dp,
                    if (isCurFav) AurallisColors.Gold else AurallisColors.BorderSubtle.copy(alpha = 0.65f),
                    CircleShape
                )
                .clickable(enabled = track != null) {
                    track?.let { AudioPlaybackEngine.toggleFavoriteTrack(it) }
                },
            contentAlignment = Alignment.Center
        ) {
            HeartIcon(
                filled = isCurFav,
                color = if (isCurFav) AurallisColors.GoldBright else AurallisColors.TextSecondary,
                modifier = Modifier.size(if (compact) 19.dp else 22.dp)
            )
        }

        Box(
            modifier = Modifier
                .size(secSize)
                .clip(CircleShape)
                .background(Color.Transparent)
                .border(
                    1.dp,
                    if (canAddPlaylist) AurallisColors.BorderSubtle.copy(alpha = 0.65f)
                    else AurallisColors.BorderSubtle.copy(alpha = 0.28f),
                    CircleShape
                )
                .clickable(enabled = canAddPlaylist) { onAddToPlaylist() },
            contentAlignment = Alignment.Center
        ) {
            PlusIcon(
                color = if (canAddPlaylist) AurallisColors.TextSecondary else AurallisColors.TextDisabled,
                modifier = Modifier.size(if (compact) 18.dp else 20.dp)
            )
        }
    }
}

@Composable
private fun SignalDetailLine(
    label: String,
    value: String,
    highlight: Boolean = false,
    accent: Boolean = false
) {
    Row(
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(
            text = label,
            color = AurallisColors.TextMuted,
            fontSize = 10.sp,
            lineHeight = 15.sp,
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            modifier = Modifier
                .width(74.dp)
                .alignByBaseline()
        )
        Text(
            text = value,
            color = when {
                highlight -> AurallisColors.Emerald
                accent -> AurallisColors.Amber
                else -> AurallisColors.TextPrimary
            },
            fontSize = 11.sp,
            lineHeight = 15.sp,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier
                .weight(1f)
                .alignByBaseline()
        )
    }
}

@Composable
private fun QueueCloseIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val sw = 1.7.dp.toPx()
        val p1 = size.width * 0.24f
        val p2 = size.width * 0.76f
        val q1 = size.height * 0.24f
        val q2 = size.height * 0.76f
        drawLine(color, Offset(p1, q1), Offset(p2, q2), strokeWidth = sw, cap = StrokeCap.Round)
        drawLine(color, Offset(p2, q1), Offset(p1, q2), strokeWidth = sw, cap = StrokeCap.Round)
    }
}

@Composable
private fun NowPlayingQueuePage(
    uiState: PlaybackUiState,
    onSelectTrack: (Int) -> Unit,
    onMoveUp: (Int) -> Unit,
    onMoveDown: (Int) -> Unit,
    onRemoveAt: (Int) -> Unit
) {
    val trackByKey = remember(uiState.tracks) {
        HashMap<String, TrackItem>(uiState.tracks.size * 2).apply {
            for (t in uiState.tracks) {
                putIfAbsent(t.stableKey, t)
            }
        }
    }
    val queueEntries = remember(uiState.activeQueueKeys, trackByKey) {
        uiState.activeQueueKeys.mapIndexedNotNull { pos, key ->
            trackByKey[key]?.let { pos to it }
        }
    }
    val curPlayingKey = uiState.tracks.getOrNull(uiState.currentIndex)?.stableKey
    val activeQueuePos = remember(queueEntries, curPlayingKey) {
        if (curPlayingKey == null) -1 else queueEntries.indexOfFirst { it.second.stableKey == curPlayingKey }
    }
    val listState = rememberLazyListState()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(top = 12.dp, bottom = 6.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = tr("再生リスト", "Queue"),
                color = AurallisColors.TextPrimary,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = when {
                    uiState.upnpEnabled -> tr("UPnP 再生中", "UPnP Active")
                    queueEntries.isEmpty() -> tr("0 曲", "0 songs")
                    activeQueuePos >= 0 -> tr("${activeQueuePos + 1} / ${queueEntries.size} 曲", "${activeQueuePos + 1} / ${queueEntries.size} songs")
                    else -> tr("${queueEntries.size} 曲", "${queueEntries.size} songs")
                },
                color = AurallisColors.TextSecondary,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace
            )
        }
        Spacer(modifier = Modifier.height(8.dp))

        if (uiState.upnpEnabled) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    text = tr("UPnP 再生中は再生リストを編集できません", "Queue cannot be edited during UPnP playback"),
                    color = AurallisColors.TextSecondary,
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center
                )
            }
        } else if (queueEntries.isEmpty()) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text(
                    text = tr(
                        "再生リストに曲がありません\nHOME や PLAYER の ⋮ から追加できます",
                        "Queue is empty\nAdd songs from the ⋮ menu in HOME or PLAYER"
                    ),
                    color = AurallisColors.TextSecondary,
                    fontSize = 13.sp,
                    textAlign = TextAlign.Center,
                    lineHeight = 20.sp
                )
            }
        } else {
            LazyColumn(
                state = listState,
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(bottom = 14.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                itemsIndexed(queueEntries, key = { _, (origPos, t) -> "${t.stableKey}_$origPos" }) { idx, (origPos, item) ->
                    val isCurrent = item.stableKey == curPlayingKey
                    val canUp = idx > 0
                    val canDown = idx < queueEntries.lastIndex
                    val cardBg = if (isCurrent) {
                        AurallisColors.GoldDarkBg.copy(alpha = if (AurallisColors.isLightMode) 0.88f else 0.84f)
                    } else {
                        AurallisColors.BgCard.copy(alpha = if (AurallisColors.isLightMode) 0.78f else 0.70f)
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(cardBg)
                            .border(
                                1.dp,
                                if (isCurrent) AurallisColors.Gold else AurallisColors.BorderSubtle.copy(alpha = 0.65f),
                                RoundedCornerShape(12.dp)
                            )
                            .clickable { onSelectTrack(origPos) }
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Box(
                            modifier = Modifier.width(24.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            if (isCurrent) {
                                PlayIcon(
                                    color = AurallisColors.GoldBright,
                                    modifier = Modifier.size(13.dp)
                                )
                            } else {
                                Text(
                                    text = "${idx + 1}",
                                    color = AurallisColors.TextMuted,
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                        }
                        Spacer(modifier = Modifier.width(6.dp))
                        TrackArtwork(
                            track = item,
                            cornerRadius = 6.dp,
                            borderColor = if (isCurrent) AurallisColors.Gold else AurallisColors.BorderSubtle,
                            modifier = Modifier.size(42.dp)
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = item.title,
                                color = if (isCurrent) AurallisColors.GoldBright else AurallisColors.TextPrimary,
                                fontSize = 13.sp,
                                fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = item.artist.ifBlank { item.album.ifBlank { "Unknown Artist" } },
                                color = AurallisColors.TextSecondary,
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Spacer(modifier = Modifier.width(6.dp))
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(28.dp)
                                    .clip(CircleShape)
                                    .background(AurallisColors.BgControl.copy(alpha = if (canUp) 0.85f else 0.35f))
                                    .clickable(enabled = canUp) { onMoveUp(origPos) },
                                contentAlignment = Alignment.Center
                            ) {
                                ChevronIcon(
                                    up = true,
                                    color = if (canUp) AurallisColors.TextPrimary else AurallisColors.TextDisabled,
                                    strokeWidthDp = 1.8.dp,
                                    modifier = Modifier.size(13.dp)
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .size(28.dp)
                                    .clip(CircleShape)
                                    .background(AurallisColors.BgControl.copy(alpha = if (canDown) 0.85f else 0.35f))
                                    .clickable(enabled = canDown) { onMoveDown(origPos) },
                                contentAlignment = Alignment.Center
                            ) {
                                ChevronIcon(
                                    up = false,
                                    color = if (canDown) AurallisColors.TextPrimary else AurallisColors.TextDisabled,
                                    strokeWidthDp = 1.8.dp,
                                    modifier = Modifier.size(13.dp)
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .size(28.dp)
                                    .clip(CircleShape)
                                    .background(AurallisColors.BgControl.copy(alpha = 0.85f))
                                    .clickable { onRemoveAt(origPos) },
                                contentAlignment = Alignment.Center
                            ) {
                                QueueCloseIcon(
                                    color = AurallisColors.TextSecondary,
                                    modifier = Modifier.size(13.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
