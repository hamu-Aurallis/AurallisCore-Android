package com.aurallis.core

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        AudioPlaybackEngine.init(this)

        setContent {
            AurallisTheme {
                AurallisRootApp()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        AudioPlaybackEngine.setAppInForeground(true)
    }

    override fun onResume() {
        super.onResume()
        AudioPlaybackEngine.refreshUsbState()
    }

    override fun onStop() {
        AudioPlaybackEngine.setAppInForeground(false)
        super.onStop()
    }
}

@Composable
private fun AurallisRootApp() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val drawerState = rememberDrawerState(DrawerValue.Closed)

    val uiState by AudioPlaybackEngine.uiState.collectAsState()
    val settings by AudioPlaybackEngine.settings.collectAsState()
    val telemetry by AudioPlaybackEngine.telemetry.collectAsState()

    var selectedTab by remember { mutableIntStateOf(0) } // 0=PLAYER, 1=HOME, 2=PEQ/DSP
    var showNowPlaying by remember { mutableStateOf(false) }

    // Hoisted across tab switches so PLAYER view/scroll/folder, HOME scroll, and PEQ scroll NEVER reset!
    val playerLibraryState = rememberPlayerLibraryState()
    val homeScrollState = rememberScrollState()
    val peqScrollState = rememberScrollState()

    val notifPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Notification permission result */ }

    // Request POST_NOTIFICATIONS on Android 13+ & silently check GitHub Releases once on startup!
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        GitHubUpdater.checkOnStartupOnce(context)
    }

    val audioPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { granted ->
        val audioOk = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            granted[Manifest.permission.READ_MEDIA_AUDIO] == true
        } else {
            granted[Manifest.permission.READ_EXTERNAL_STORAGE] == true
        }
        if (audioOk) {
            AudioPlaybackEngine.loadFromMediaStore(context)
        }
    }

    val openFileLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Throwable) {}
            AudioPlaybackEngine.addSingleUri(context, uri)
        }
    }

    val openFolderLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Throwable) {}
            AudioPlaybackEngine.loadFolderTree(context, uri, persist = true)
        }
    }

    fun requestLibraryScan() {
        val perms = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                add(Manifest.permission.READ_MEDIA_AUDIO)
                add(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        }
        val audioPerm = perms.first()
        if (ContextCompat.checkSelfPermission(context, audioPerm) == PackageManager.PERMISSION_GRANTED) {
            AudioPlaybackEngine.loadFromMediaStore(context)
        } else {
            audioPermLauncher.launch(perms.toTypedArray())
        }
    }

    Box(modifier = Modifier.fillMaxSize().background(AurallisColors.BgChassis)) {
        ModalNavigationDrawer(
            drawerState = drawerState,
            gesturesEnabled = !showNowPlaying,
            drawerContent = {
                SettingsDrawerContent(
                    uiState = uiState,
                    settings = settings,
                    onCloseDrawer = { scope.launch { drawerState.close() } },
                    onScanLibrary = { requestLibraryScan() },
                    onPickFolder = { openFolderLauncher.launch(null) },
                    onPickFile = { openFileLauncher.launch(arrayOf("audio/*", "application/octet-stream")) }
                )
            }
        ) {
            Scaffold(
                containerColor = AurallisColors.BgChassis,
                // Zero default Scaffold insets so each screen's top header draws seamlessly behind the status bar
                // without double statusBarsPadding() on tall Android 15+ screens (Find X9 Ultra etc.)!
                contentWindowInsets = WindowInsets(0, 0, 0, 0),
                bottomBar = {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(AurallisColors.BgHeader)
                            .navigationBarsPadding()
                    ) {
                        // Persistent bottom Mini-Player Bar (tap to open full-screen luxury Now Playing!)
                        if (uiState.currentIndex in uiState.tracks.indices) {
                            MiniPlayerBar(
                                uiState = uiState,
                                onExpand = { showNowPlaying = true }
                            )
                        }
                        HorizontalDivider(color = AurallisColors.BorderSubtle, thickness = 1.dp)
                        NavigationBar(
                            containerColor = AurallisColors.BgHeader,
                            tonalElevation = 0.dp,
                            windowInsets = WindowInsets(0, 0, 0, 0)
                        ) {
                            val tabs = listOf("PLAYER", "HOME", "PEQ / DSP")
                            tabs.forEachIndexed { idx, label ->
                                val sel = selectedTab == idx
                                NavigationBarItem(
                                    selected = sel,
                                    onClick = {
                                        if (idx == 0 && selectedTab == 0) {
                                            // Tapping PLAYER while inside Album / Artist / Playlist detail returns to list (keeping scroll position!)
                                            playerLibraryState.selectedAlbum = null
                                            playerLibraryState.selectedArtist = null
                                            playerLibraryState.selectedPlaylistId = null
                                            playerLibraryState.playlistEditing = false
                                        }
                                        selectedTab = idx
                                    },
                                    icon = {
                                        Text(
                                            text = when (idx) {
                                                0 -> "♪"
                                                1 -> "◈"
                                                else -> "≋"
                                            },
                                            fontSize = 18.sp,
                                            color = if (sel) AurallisColors.GoldBright else AurallisColors.TextMuted
                                        )
                                    },
                                    label = {
                                        Text(
                                            text = label,
                                            fontSize = 11.sp,
                                            fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal,
                                            color = if (sel) AurallisColors.GoldBright else AurallisColors.TextMuted
                                        )
                                    },
                                    colors = NavigationBarItemDefaults.colors(
                                        indicatorColor = AurallisColors.GoldDarkBg
                                    )
                                )
                            }
                        }
                    }
                }
            ) { padding ->
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(padding)
                ) {
                    when (selectedTab) {
                        0 -> PlayerLibraryScreen(
                            uiState = uiState,
                            libraryState = playerLibraryState,
                            onOpenDrawer = { scope.launch { drawerState.open() } },
                            onScanLibrary = { requestLibraryScan() },
                            onPickFolder = { openFolderLauncher.launch(null) }
                        )
                        1 -> HomeControlTab(
                            uiState = uiState,
                            settings = settings,
                            telemetry = telemetry,
                            scrollState = homeScrollState,
                            onOpenDrawer = { scope.launch { drawerState.open() } }
                        )
                        else -> PeqDspControlTab(
                            settings = settings,
                            scrollState = peqScrollState,
                            onOpenDrawer = { scope.launch { drawerState.open() } }
                        )
                    }

                    uiState.errorMessage?.let { err ->
                        Box(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .background(AurallisColors.AmberBg)
                                .border(0.5.dp, AurallisColors.AmberBorder)
                                .padding(horizontal = 14.dp, vertical = 7.dp)
                        ) {
                            Text(text = err, color = AurallisColors.Amber, fontSize = 11.sp)
                        }
                    }
                }
            }
        }

        // Full-Screen Luxury Now Playing Detail Overlay
        AnimatedVisibility(
            visible = showNowPlaying,
            enter = slideInVertically(initialOffsetY = { it / 2 }) + fadeIn(),
            exit = slideOutVertically(targetOffsetY = { it / 2 }) + fadeOut()
        ) {
            NowPlayingFullScreen(
                uiState = uiState,
                settings = settings,
                telemetry = telemetry,
                onDismiss = { showNowPlaying = false },
                onJumpToTab = { tab -> selectedTab = tab }
            )
        }

        // Global Bottom Undo Snackbar (e.g., removing from Favorites -> "元に戻す" for 4.5 seconds!)
        AnimatedVisibility(
            visible = uiState.undoBanner != null,
            enter = fadeIn() + slideInVertically(initialOffsetY = { it }),
            exit = fadeOut() + slideOutVertically(targetOffsetY = { it }),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = if (showNowPlaying) 24.dp else 96.dp)
        ) {
            val banner = uiState.undoBanner
            if (banner != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(AurallisColors.BgHeader.copy(alpha = 0.96f))
                        .border(1.dp, AurallisColors.Gold, RoundedCornerShape(12.dp))
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = banner.message,
                        color = AurallisColors.TextPrimary,
                        fontSize = 12.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(
                        text = "元に戻す",
                        color = AurallisColors.GoldBright,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(AurallisColors.GoldDarkBg)
                            .border(0.75.dp, AurallisColors.Gold, RoundedCornerShape(6.dp))
                            .clickable { AudioPlaybackEngine.undoLastAction() }
                            .padding(horizontal = 10.dp, vertical = 5.dp)
                    )
                }
            }
        }
    }
}

// =========================================================================
// TAB 2: HOME / ORGANIC ENGINE / FILTERS (PC Aurallis Core Design Language)
// =========================================================================

@Composable
private fun HomeControlTab(
    uiState: PlaybackUiState,
    settings: DspSettings,
    telemetry: SpectrumTelemetry,
    scrollState: ScrollState,
    onOpenDrawer: () -> Unit
) {
    val context = LocalContext.current
    Column(modifier = Modifier.fillMaxSize()) {
        // Unified PC-style header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(AurallisColors.BgHeader)
                .statusBarsPadding()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(38.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(AurallisColors.BgControl)
                        .border(1.dp, AurallisColors.BorderSubtle, RoundedCornerShape(10.dp))
                        .clickable { onOpenDrawer() },
                    contentAlignment = Alignment.Center
                ) {
                    Text("≡", color = AurallisColors.GoldBright, fontSize = 20.sp)
                }
                Spacer(modifier = Modifier.width(12.dp))
                Column {
                    Text(
                        text = "Aurallis Core",
                        color = AurallisColors.TextPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 0.6.sp
                    )
                    Text(
                        text = "64-Bit FP64 Audio Engine",
                        color = AurallisColors.Gold,
                        fontSize = 11.sp
                    )
                }
            }

            if (uiState.isPlaying) {
                val speedText = if (uiState.rtSpeed > 0.01) String.format("%.2fx", uiState.rtSpeed) else "..."
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (uiState.bitPerfectActive) AurallisColors.EmeraldBg else AurallisColors.GoldDarkBg)
                        .border(
                            1.dp,
                            if (uiState.bitPerfectActive) AurallisColors.EmeraldBorder else AurallisColors.GoldDim,
                            RoundedCornerShape(12.dp)
                        )
                        .padding(horizontal = 10.dp, vertical = 4.dp)
                ) {
                    Text(
                        text = if (uiState.bitPerfectActive) "BP • $speedText" else "RT $speedText",
                        color = if (uiState.bitPerfectActive) AurallisColors.Emerald else AurallisColors.GoldBright,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }
        }
        HorizontalDivider(color = AurallisColors.BorderSubtle)

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scrollState)
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // USB DAC Banner (when attached & permission needed)
            if (uiState.usbDacName != null && !uiState.usbPermissionGranted) {
                AurallisCard(title = "USB DAC 検出", accent = AurallisColors.Amber) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(uiState.usbDacName, color = AurallisColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                            Text("独自 UAC2 許可で 384k / DSD 完全直結", color = AurallisColors.Amber, fontSize = 11.sp)
                        }
                        Button(
                            onClick = { AudioPlaybackEngine.requestUsbPermission(context) },
                            colors = ButtonDefaults.buttonColors(containerColor = AurallisColors.Amber, contentColor = AurallisColors.BgChassis),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        ) { Text("USB 許可", fontWeight = FontWeight.Bold, fontSize = 12.sp) }
                    }
                }
            }

            // 1. SIGNAL PATH & OLED SPECTRUM ANALYZER
            AurallisCard(title = "SIGNAL PATH ＆ SPECTRUM ANALYZER") {
                Text(
                    text = "IN : ${uiState.inputInfo}",
                    color = AurallisColors.TextPrimary,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace
                )
                Text(
                    text = "OUT: ${uiState.outputInfo}",
                    color = if (uiState.bitPerfectActive) AurallisColors.Emerald else AurallisColors.GoldBright,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace
                )
                val preActive = settings.preDsp.peqEnabled || settings.preDsp.crossfeedLevel > 0 ||
                    settings.preDsp.loudnessEnabled || settings.preDsp.nosSincComp || settings.preDsp.invertPolarity
                val orgText = if (settings.organic.enabled) "Organic(${settings.organic.topology.label.substringBefore(' ')})" else "Organic OFF"
                val hasUsbAlert = uiState.usbUnderruns > 0L || uiState.usbIoDrains > 0L || uiState.usbIsoErrors > 0L
                val usbDiagLine = if (uiState.bitPerfectActive && uiState.usbPrimedUrbs > 0L) {
                    "USB: UR:${uiState.usbUnderruns} IO:${uiState.usbIoDrains} XE:${uiState.usbIsoErrors} • Q:${uiState.usbMinInFlight}/${uiState.usbPrimedUrbs} • max:${uiState.usbMaxGapMs}ms"
                } else null
                Text(
                    text = "DSP: ${if (preActive) "Pre-DSP ON" else "Pre-DSP Bypass"} • $orgText • ${uiState.firTaps} taps",
                    color = AurallisColors.TextSecondary,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace
                )
                if (usbDiagLine != null) {
                    Text(
                        text = usbDiagLine,
                        color = if (hasUsbAlert) AurallisColors.Amber else AurallisColors.TextMuted,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace
                    )
                }
                Spacer(modifier = Modifier.height(10.dp))
                AurallisSpectrumOled(telemetry = telemetry)
            }

            // 2. FP64 PRECISION DIGITAL VOLUME (with Blast-Protection Ceiling!)
            AurallisCard(
                title = "FP64 高精度デジタルボリューム",
                trailing = {
                    Text(
                        text = "上限 ${String.format("%.1f", settings.maxVolumeDb)} dB",
                        color = AurallisColors.Amber,
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(AurallisColors.AmberBg)
                            .border(0.5.dp, AurallisColors.AmberBorder, RoundedCornerShape(6.dp))
                            .clickable { onOpenDrawer() }
                            .padding(horizontal = 7.dp, vertical = 2.dp)
                    )
                }
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = if (settings.muted) "MUTED" else String.format("%.1f dB", settings.volumeDb),
                        color = if (settings.muted) AurallisColors.DangerRed else AurallisColors.GoldBright,
                        fontSize = 22.sp,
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
                                .padding(horizontal = 11.dp, vertical = 6.dp),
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
                                .padding(horizontal = 11.dp, vertical = 6.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text("+0.5", color = AurallisColors.GoldBright, fontSize = 12.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                        }
                        OutlinedButton(
                            onClick = { AudioPlaybackEngine.updateVolume(settings.volumeDb, !settings.muted) },
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                        ) { Text(if (settings.muted) "解除" else "ミュート", fontSize = 11.sp, color = AurallisColors.TextPrimary) }
                    }
                }
                SafeVolumeBar(
                    volumeDb = settings.volumeDb,
                    maxVolumeDb = settings.maxVolumeDb,
                    muted = settings.muted,
                    onVolumeChange = { AudioPlaybackEngine.updateVolume(it, false) }
                )
            }

            // 3. AURALLIS ORGANIC ENGINE DECK
            val org = settings.organic
            AurallisCard(title = "Aurallis Organic Engine（64-bit 出力段アナログモデリング）", accent = AurallisColors.Amber) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Switch(
                            checked = org.enabled,
                            onCheckedChange = { AudioPlaybackEngine.updateOrganic(org.copy(enabled = it)) }
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = if (org.enabled) "ACTIVE" else "BYPASS",
                            color = if (org.enabled) AurallisColors.Amber else AurallisColors.TextMuted,
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = if (org.enabled && org.voicing) "質感 ON" else "フラット",
                            color = if (org.enabled) AurallisColors.TextPrimary else AurallisColors.TextMuted,
                            fontSize = 12.sp
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Switch(
                            checked = org.enabled && org.voicing,
                            enabled = org.enabled,
                            onCheckedChange = { AudioPlaybackEngine.updateOrganic(org.copy(voicing = it)) }
                        )
                    }
                }

                if (settings.outputMode == OutputMode.PCM && settings.targetRateMode.mult in listOf(0, 2)) {
                    Text(
                        text = "※ PCM 176.4 kHz 未満は自動バイパス（4x 以上または DSD 推奨）",
                        color = AurallisColors.Amber.copy(alpha = 0.85f),
                        fontSize = 11.sp
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    OrganicTopology.entries.forEach { topo ->
                        val selected = org.topology == topo
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (selected) AurallisColors.AmberBg else AurallisColors.BgControl)
                                .border(1.dp, if (selected) AurallisColors.Amber else AurallisColors.BorderSubtle, RoundedCornerShape(8.dp))
                                .clickable {
                                    AudioPlaybackEngine.updateOrganic(
                                        org.copy(
                                            topology = topo,
                                            drive = topo.recDrive,
                                            iron = topo.recIron,
                                            harmonic = topo.recHarmonic
                                        )
                                    )
                                }
                                .padding(vertical = 9.dp, horizontal = 4.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = when (topo) {
                                    OrganicTopology.WARM -> "SET 真空管"
                                    OrganicTopology.RICH -> "POWER 管"
                                    OrganicTopology.CLASS_A -> "純A級"
                                },
                                color = if (selected) AurallisColors.Amber else AurallisColors.TextPrimary,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
                Text(text = org.topology.desc, color = AurallisColors.TextMuted, fontSize = 11.sp, modifier = Modifier.padding(top = 6.dp))

                val driveLabel = if (org.topology == OrganicTopology.CLASS_A) "BIAS" else "TUBE DRIVE"
                val ironLabel = if (org.topology == OrganicTopology.CLASS_A) "BODY" else "IRON CORE"

                GoldSlider(driveLabel, org.drive, 0.0..100.0, "%.0f") {
                    AudioPlaybackEngine.updateOrganic(org.copy(drive = it))
                }
                GoldSlider(ironLabel, org.iron, 0.0..100.0, "%.0f") {
                    AudioPlaybackEngine.updateOrganic(org.copy(iron = it))
                }
                GoldSlider("H2 ↔ H3 質感", org.harmonic, 0.0..100.0, "%.0f") {
                    AudioPlaybackEngine.updateOrganic(org.copy(harmonic = it))
                }
            }

            // 4. SOUND CONTROL (Output Mode, Rate, Filter, Modulator)
            AurallisCard(title = "サウンドコントロール（出力・フィルター・モジュレーター）") {
                GoldDropdown(
                    label = "出力モード",
                    selectedText = settings.outputMode.label,
                    options = OutputMode.entries.map { it to it.label },
                    onSelect = { mode -> AudioPlaybackEngine.updatePipelineSettings { it.copy(outputMode = mode) } }
                )
                if (settings.outputMode != OutputMode.PCM) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(AurallisColors.AmberBg)
                            .border(0.75.dp, AurallisColors.AmberBorder, RoundedCornerShape(8.dp))
                            .padding(horizontal = 10.dp, vertical = 7.dp)
                    ) {
                        Text(
                            text = "※ DSD リアルタイム変換再生中は、他アプリの操作・新規起動時の OS 制御により音切れやノイズが出る場合があります（他アプリ併用時は PCM 推奨）",
                            color = AurallisColors.Amber,
                            fontSize = 11.sp,
                            lineHeight = 16.sp
                        )
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                }
                if (settings.outputMode == OutputMode.PCM) {
                    GoldDropdown(
                        label = "PCM ターゲットレート",
                        selectedText = settings.targetRateMode.label,
                        options = TargetRateMode.entries.map { it to it.label },
                        onSelect = { rate -> AudioPlaybackEngine.updatePipelineSettings { it.copy(targetRateMode = rate) } }
                    )
                }
                GoldDropdown(
                    label = "アップサンプリングフィルター",
                    selectedText = settings.filterName,
                    options = PresetCatalog.filters,
                    onSelect = { name -> AudioPlaybackEngine.updatePipelineSettings { it.copy(filterName = name) } }
                )
                if (settings.outputMode == OutputMode.PCM) {
                    GoldDropdown(
                        label = "PCM ノイズシェーパー",
                        selectedText = PresetCatalog.pcmShapers.firstOrNull { it.first == settings.pcmShaperName }?.second ?: settings.pcmShaperName,
                        options = PresetCatalog.pcmShapers,
                        onSelect = { name -> AudioPlaybackEngine.updatePipelineSettings { it.copy(pcmShaperName = name) } }
                    )
                } else {
                    GoldDropdown(
                        label = "DSD 軽量モジュレーター (SDM5/7)",
                        selectedText = PresetCatalog.modulators.firstOrNull { it.first == settings.modulatorName }?.second ?: settings.modulatorName,
                        options = PresetCatalog.modulators,
                        onSelect = { name -> AudioPlaybackEngine.updatePipelineSettings { it.copy(modulatorName = name) } }
                    )
                }
            }
        }
    }
}

// =========================================================================
// TAB 3: PEQ / PRE-DSP (PC Aurallis Core Design Language)
// =========================================================================

@Composable
private fun PeqDspControlTab(
    settings: DspSettings,
    scrollState: ScrollState,
    onOpenDrawer: () -> Unit
) {
    val pre = settings.preDsp
    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(AurallisColors.BgHeader)
                .statusBarsPadding()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(AurallisColors.BgControl)
                    .border(1.dp, AurallisColors.BorderSubtle, RoundedCornerShape(10.dp))
                    .clickable { onOpenDrawer() },
                contentAlignment = Alignment.Center
            ) {
                Text("≡", color = AurallisColors.GoldBright, fontSize = 20.sp)
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column {
                Text("PEQ / PRE-DSP", color = AurallisColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.0.sp)
                Text("64-Bit FP64 • 12ms Clickless Crossfade", color = AurallisColors.Gold, fontSize = 11.sp)
            }
        }
        HorizontalDivider(color = AurallisColors.BorderSubtle)

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scrollState)
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            AurallisCard(title = "12バンド FP64 パラメトリック EQ") {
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
                            text = if (pre.peqEnabled) "PEQ ACTIVE" else "PEQ BYPASS",
                            color = if (pre.peqEnabled) AurallisColors.GoldBright else AurallisColors.TextMuted,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 13.sp
                        )
                    }
                    OutlinedButton(
                        onClick = {
                            AudioPlaybackEngine.updatePreDsp(
                                pre.copy(peqPreampDb = 0.0, bands = PreDspSettings.defaultPeqBands())
                            )
                        },
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
                    ) { Text("フラット", fontSize = 11.sp, color = AurallisColors.Gold) }
                }

                GoldSlider("プリアンプ (dB)", pre.peqPreampDb, -12.0..6.0, "%+.1f dB") {
                    AudioPlaybackEngine.updatePreDsp(pre.copy(peqPreampDb = (it * 2).roundToInt() / 2.0))
                }

                HorizontalDivider(color = AurallisColors.BorderSubtle, modifier = Modifier.padding(vertical = 6.dp))

                pre.bands.forEachIndexed { idx, band ->
                    val typeTag = when (band.type) {
                        1 -> "LS"
                        2 -> "HS"
                        else -> "PK"
                    }
                    val freqStr = if (band.freqHz >= 1000.0) String.format("%.1fk", band.freqHz / 1000.0) else "${band.freqHz.toInt()}Hz"
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Checkbox(
                            checked = band.enabled,
                            onCheckedChange = { en ->
                                val next = pre.bands.toMutableList()
                                next[idx] = band.copy(enabled = en)
                                AudioPlaybackEngine.updatePreDsp(pre.copy(bands = next))
                            }
                        )
                        Text(
                            text = "$typeTag $freqStr",
                            color = if (band.enabled) AurallisColors.TextPrimary else AurallisColors.TextMuted,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.width(66.dp)
                        )
                        Slider(
                            value = band.gainDb.toFloat(),
                            onValueChange = { v ->
                                val stepped = (v * 2f).roundToInt() / 2.0
                                val next = pre.bands.toMutableList()
                                next[idx] = band.copy(gainDb = stepped)
                                AudioPlaybackEngine.updatePreDsp(pre.copy(bands = next))
                            },
                            valueRange = -12f..12f,
                            enabled = band.enabled,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = String.format("%+.1f", band.gainDb),
                            color = if (band.gainDb != 0.0 && band.enabled) AurallisColors.GoldBright else AurallisColors.TextMuted,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.width(42.dp)
                        )
                    }
                }
            }

            AurallisCard(title = "クロスフィード ＆ ISO 226 ラウドネス ＆ その他 DSP") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    listOf(0 to "BS2B 標準", 1 to "ITD 高度").forEach { (mode, label) ->
                        val sel = pre.crossfeedMode == mode
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (sel) AurallisColors.GoldDarkBg else AurallisColors.BgControl)
                                .border(1.dp, if (sel) AurallisColors.Gold else AurallisColors.BorderSubtle, RoundedCornerShape(8.dp))
                                .clickable { AudioPlaybackEngine.updatePreDsp(pre.copy(crossfeedMode = mode)) }
                                .padding(vertical = 8.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = label,
                                color = if (sel) AurallisColors.GoldBright else AurallisColors.TextSecondary,
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
                GoldSlider("クロスフィード強度 (0=OFF)", pre.crossfeedLevel.toDouble(), 0.0..10.0, "%.0f") {
                    AudioPlaybackEngine.updatePreDsp(pre.copy(crossfeedLevel = it.roundToInt()))
                }

                HorizontalDivider(color = AurallisColors.BorderSubtle, modifier = Modifier.padding(vertical = 6.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("ISO 226 ダイナミック・ラウドネス", color = AurallisColors.TextPrimary, fontSize = 13.sp)
                    Switch(
                        checked = pre.loudnessEnabled,
                        onCheckedChange = { AudioPlaybackEngine.updatePreDsp(pre.copy(loudnessEnabled = it)) }
                    )
                }
                if (pre.loudnessEnabled) {
                    GoldSlider("Bass 最大ブースト (95Hz)", pre.loudnessBassDb, 0.0..10.0, "+%.1f dB") {
                        AudioPlaybackEngine.updatePreDsp(pre.copy(loudnessBassDb = (it * 2).roundToInt() / 2.0))
                    }
                    GoldSlider("Treble 最大ブースト (9.5kHz)", pre.loudnessTrebleDb, 0.0..10.0, "+%.1f dB") {
                        AudioPlaybackEngine.updatePreDsp(pre.copy(loudnessTrebleDb = (it * 2).roundToInt() / 2.0))
                    }
                    GoldSlider("基準音量 Vol-Ref", pre.loudnessVolRefDb, -40.0..0.0, "%.0f dB") {
                        AudioPlaybackEngine.updatePreDsp(pre.copy(loudnessVolRefDb = it.roundToInt().toDouble()))
                    }
                }

                HorizontalDivider(color = AurallisColors.BorderSubtle, modifier = Modifier.padding(vertical = 6.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("NOS DAC 逆 Sinc 高域補償", color = AurallisColors.TextPrimary, fontSize = 13.sp)
                    Switch(
                        checked = pre.nosSincComp,
                        onCheckedChange = { AudioPlaybackEngine.updatePreDsp(pre.copy(nosSincComp = it)) }
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text("極性反転（180°）", color = AurallisColors.TextPrimary, fontSize = 13.sp)
                    Switch(
                        checked = pre.invertPolarity,
                        onCheckedChange = { AudioPlaybackEngine.updatePreDsp(pre.copy(invertPolarity = it)) }
                    )
                }
                GoldSlider("L/R バランス", pre.balanceDb, -6.0..6.0, "%+.1f dB") {
                    AudioPlaybackEngine.updatePreDsp(pre.copy(balanceDb = (it * 2).roundToInt() / 2.0))
                }
            }
        }
    }
}

// =========================================================================
// Shared Obsidian + Gold Controls
// =========================================================================

@Composable
private fun GoldSlider(
    label: String,
    value: Double,
    range: ClosedFloatingPointRange<Double>,
    format: String,
    onValueChange: (Double) -> Unit
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(label, color = AurallisColors.TextSecondary, fontSize = 12.sp)
            Text(
                String.format(format, value),
                color = AurallisColors.GoldBright,
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace
            )
        }
        Slider(
            value = value.toFloat().coerceIn(range.start.toFloat(), range.endInclusive.toFloat()),
            onValueChange = { onValueChange(it.toDouble()) },
            valueRange = range.start.toFloat()..range.endInclusive.toFloat()
        )
    }
}

@Composable
private fun <T> GoldDropdown(
    label: String,
    selectedText: String,
    options: List<Pair<T, String>>,
    onSelect: (T) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text(label, color = AurallisColors.TextMuted, fontSize = 11.sp)
        Spacer(modifier = Modifier.height(3.dp))
        Box {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(AurallisColors.BgControl)
                    .border(1.dp, AurallisColors.BorderControl, RoundedCornerShape(8.dp))
                    .clickable { expanded = true }
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(selectedText, color = AurallisColors.TextPrimary, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Text("▼", color = AurallisColors.Gold, fontSize = 11.sp)
            }
            DropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
                modifier = Modifier.background(AurallisColors.BgCard)
            ) {
                options.forEach { (value, text) ->
                    DropdownMenuItem(
                        text = { Text(text, color = AurallisColors.TextPrimary, fontSize = 13.sp) },
                        onClick = {
                            expanded = false
                            onSelect(value)
                        }
                    )
                }
            }
        }
    }
}
