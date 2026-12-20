package com.aurallis.core

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Process
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.graphics.Brush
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
import androidx.core.content.ContextCompat
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (restartOnceIfAppUpdated()) {
            return
        }
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )
        AudioPlaybackEngine.init(this)

        setContent {
            val appSettings by AudioPlaybackEngine.settings.collectAsState()
            LaunchedEffect(appSettings.lightMode) {
                val barStyle = if (appSettings.lightMode) {
                    SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT)
                } else {
                    SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                }
                enableEdgeToEdge(statusBarStyle = barStyle, navigationBarStyle = barStyle)
            }
            AurallisTheme(lightMode = appSettings.lightMode) {
                AurallisRootApp()
            }
        }
    }

    /**
     * Performs a clean one-shot process restart on the first launch after an APK update/reinstall.
     * Prevents post-upgrade Android AudioFlinger / AudioTrack stalls on built-in speaker playback.
     */
    private fun restartOnceIfAppUpdated(): Boolean {
        val pi = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(
                    packageName,
                    PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, 0)
            }
        } catch (_: Throwable) {
            return false
        }
        val updateTime = pi.lastUpdateTime
        val verCode = pi.longVersionCode
        if (updateTime <= 0L) return false

        val prefs = getSharedPreferences("aurallis_prefs", Context.MODE_PRIVATE)
        val savedUpdateTime = prefs.getLong("last_restarted_update_time", -1L)
        val savedVerCode = prefs.getLong("last_restarted_version_code", -1L)
        val isExistingInstall = savedUpdateTime != -1L || savedVerCode != -1L || prefs.all.isNotEmpty()
        if (!isExistingInstall) {
            // Truly fresh first-ever install: record without restarting
            prefs.edit()
                .putLong("last_restarted_update_time", updateTime)
                .putLong("last_restarted_version_code", verCode)
                .commit()
            return false
        }
        if (savedUpdateTime == updateTime && savedVerCode == verCode) {
            return false
        }

        // Persist synchronously BEFORE restarting so the relaunched process never loops!
        prefs.edit()
            .putLong("last_restarted_update_time", updateTime)
            .putLong("last_restarted_version_code", verCode)
            .commit()

        try { stopService(Intent(this, PlaybackService::class.java)) } catch (_: Throwable) {}
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        } ?: return false
        startActivity(launchIntent)
        finishAffinity()
        Process.killProcess(Process.myPid())
        return true
    }

    override fun onStart() {
        super.onStart()
        AudioPlaybackEngine.setAppInForeground(true)
    }

    override fun onResume() {
        super.onResume()
        AudioPlaybackEngine.setAppInForeground(true)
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
    val updateState by GitHubUpdater.state.collectAsState()
    var dismissedUpdateTag by remember { mutableStateOf<String?>(null) }

    var selectedTab by remember { mutableIntStateOf(2) } // 0=PEQ/DSP, 1=HOME, 2=PLAYER (right-thumb friendly!)
    var showNowPlaying by remember { mutableStateOf(false) }
    var showSmbDialog by remember { mutableStateOf(false) }
    var activeSettingsPage by remember { mutableStateOf<SettingsPage?>(null) }

    // Hoisted across tab switches so PLAYER view/scroll/folder, HOME, and PEQ scroll NEVER reset!
    val playerLibraryState = rememberPlayerLibraryState()
    val homeScrollState = rememberScrollState()
    val peqScrollState = rememberScrollState()
    var peqJumpTarget by remember { mutableIntStateOf(0) } // 0=PEQ top, 1=DSP section
    var peqJumpNonce by remember { mutableIntStateOf(0) }

    val notifPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Notification permission result */ }

    // Request POST_NOTIFICATIONS on Android 13+ & silently check GitHub Releases on every app launch!
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        GitHubUpdater.checkForUpdates(context, silent = true)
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

    Box(modifier = Modifier.fillMaxSize()) {
        AurallisBackdrop(modifier = Modifier.fillMaxSize())
        ModalNavigationDrawer(
            drawerState = drawerState,
            // Default OFF when closed so left-edge back swipe never accidentally opens the drawer;
            // still allows swiping closed once opened via ≡, or opening via swipe when enabled in settings.
            gesturesEnabled = !showNowPlaying && activeSettingsPage == null && (settings.drawerSwipeEnabled || !drawerState.isClosed),
            drawerContent = {
                AurallisNavigationDrawer(
                    uiState = uiState,
                    settings = settings,
                    activeLibraryView = playerLibraryState.activeView,
                    isPlayerTabActive = (selectedTab == 2),
                    onSelectLibraryView = { view ->
                        playerLibraryState.activeView = view
                        playerLibraryState.selectedAlbum = null
                        playerLibraryState.selectedArtist = null
                        playerLibraryState.selectedPlaylistId = null
                        playerLibraryState.playlistEditing = false
                        selectedTab = 2
                    },
                    onOpenSettings = { page -> activeSettingsPage = page },
                    onExitApp = {
                        AudioPlaybackEngine.stop()
                        (context as? android.app.Activity)?.finish()
                    },
                    onCloseDrawer = { scope.launch { drawerState.close() } }
                )
            }
        ) {
            Scaffold(
                containerColor = Color.Transparent,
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
                        val hasMiniTrack = (uiState.upnpEnabled && uiState.upnpTrack != null) ||
                            (!uiState.upnpEnabled && uiState.currentIndex in uiState.tracks.indices)
                        if (hasMiniTrack) {
                            MiniPlayerBar(
                                uiState = uiState,
                                onExpand = { showNowPlaying = true }
                            )
                        }
                        HorizontalDivider(color = AurallisColors.BorderSubtle, thickness = 1.dp)
                        NavigationBar(
                            containerColor = Color.Transparent,
                            tonalElevation = 0.dp,
                            windowInsets = WindowInsets(0, 0, 0, 0)
                        ) {
                            // Swapped for effortless one-handed right-thumb reach to PLAYER!
                            val tabs = listOf("PEQ / DSP", "HOME", "PLAYER")
                            tabs.forEachIndexed { idx, label ->
                                val sel = selectedTab == idx
                                NavigationBarItem(
                                    selected = sel,
                                    onClick = {
                                        if (idx == 2 && selectedTab == 2) {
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
                                                0 -> "≋"
                                                1 -> "◈"
                                                else -> "♪"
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
                        0 -> PeqDspControlTab(
                            uiState = uiState,
                            settings = settings,
                            scrollState = peqScrollState,
                            jumpSection = peqJumpTarget,
                            jumpNonce = peqJumpNonce,
                            onOpenDrawer = { scope.launch { drawerState.open() } },
                            onOpenSettings = { activeSettingsPage = it }
                        )
                        1 -> HomeControlTab(
                            uiState = uiState,
                            settings = settings,
                            telemetry = telemetry,
                            scrollState = homeScrollState,
                            onOpenDrawer = { scope.launch { drawerState.open() } },
                            onOpenSettings = { activeSettingsPage = it },
                            onJumpToPeqDsp = { section ->
                                peqJumpTarget = section
                                peqJumpNonce++
                                selectedTab = 0
                            }
                        )
                        else -> PlayerLibraryScreen(
                            uiState = uiState,
                            settings = settings,
                            libraryState = playerLibraryState,
                            onOpenDrawer = { scope.launch { drawerState.open() } },
                            onOpenSettings = { activeSettingsPage = it },
                            onScanLibrary = { requestLibraryScan() },
                            onPickFolder = { openFolderLauncher.launch(null) },
                            onOpenSmb = { showSmbDialog = true }
                        )
                    }

                    uiState.errorMessage?.let { err ->
                        Row(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                                .background(AurallisColors.AmberBg)
                                .border(0.75.dp, AurallisColors.AmberBorder)
                                .clickable { AudioPlaybackEngine.clearErrorMessage() }
                                .padding(horizontal = 14.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = err,
                                color = AurallisColors.Amber,
                                fontSize = 11.5.sp,
                                lineHeight = 16.sp,
                                modifier = Modifier.weight(1f)
                            )
                            Spacer(modifier = Modifier.width(10.dp))
                            Text(
                                text = "閉じる",
                                color = AurallisColors.GoldBright,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }
        }

        // Dedicated Full-Screen Settings Overlay (Clean categorized settings hub)
        AnimatedVisibility(
            visible = activeSettingsPage != null,
            enter = fadeIn(),
            exit = fadeOut()
        ) {
            activeSettingsPage?.let { page ->
                SettingsOverlayScreen(
                    initialPage = page,
                    uiState = uiState,
                    settings = settings,
                    onDismiss = { activeSettingsPage = null },
                    onScanLibrary = { requestLibraryScan() },
                    onPickFolder = { openFolderLauncher.launch(null) },
                    onPickFile = { openFileLauncher.launch(arrayOf("audio/*", "application/octet-stream")) },
                    onOpenSmb = { showSmbDialog = true }
                )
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

        if (showSmbDialog) {
            SmbLibraryDialog(
                uiState = uiState,
                onDismiss = { showSmbDialog = false }
            )
        }

        // Automatic Startup Update Notification Dialog (shown when a newer GitHub Release is detected)
        val availableRel = updateState.availableRelease
        if (availableRel != null && dismissedUpdateTag != availableRel.tagName && activeSettingsPage != SettingsPage.ABOUT) {
            AlertDialog(
                onDismissRequest = { if (!updateState.downloading) dismissedUpdateTag = availableRel.tagName },
                containerColor = AurallisColors.BgDialog,
                title = {
                    Text(
                        text = "新しいバージョン ${availableRel.tagName} があります",
                        color = AurallisColors.GoldBright,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold
                    )
                },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = availableRel.title.ifBlank { "Aurallis Core ${availableRel.tagName}" },
                            color = AurallisColors.TextPrimary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        if (availableRel.body.isNotBlank()) {
                            Text(
                                text = availableRel.body.lines().take(5).joinToString("\n"),
                                color = AurallisColors.TextSecondary,
                                fontSize = 11.5.sp,
                                lineHeight = 16.sp,
                                maxLines = 6,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        if (updateState.downloading) {
                            LinearProgressIndicator(
                                progress = { updateState.downloadProgress.coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth(),
                                color = AurallisColors.Gold
                            )
                            Text(
                                text = "ダウンロード中... ${(updateState.downloadProgress * 100).roundToInt()}%",
                                color = AurallisColors.Gold,
                                fontSize = 11.sp
                            )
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
                                Text("不明なアプリのインストール許可を開く", color = AurallisColors.Amber, fontSize = 12.sp)
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(
                        enabled = !updateState.downloading,
                        onClick = { GitHubUpdater.downloadAndInstall(context, availableRel) }
                    ) {
                        Text(
                            text = if (updateState.downloading) "更新中..." else "今すぐ更新",
                            color = AurallisColors.GoldBright,
                            fontWeight = FontWeight.Bold
                        )
                    }
                },
                dismissButton = {
                    TextButton(
                        enabled = !updateState.downloading,
                        onClick = { dismissedUpdateTag = availableRel.tagName }
                    ) {
                        Text("あとで", color = AurallisColors.TextSecondary)
                    }
                }
            )
        }

        // First-time USB DAC Safety Volume Notice Alert
        uiState.safetyNoticeMessage?.let { msg ->
            AlertDialog(
                onDismissRequest = { AudioPlaybackEngine.dismissSafetyNotice() },
                containerColor = AurallisColors.BgDialog,
                title = {
                    Text(
                        text = "安全音量保護が作動しました",
                        color = AurallisColors.Amber,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold
                    )
                },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = msg,
                            color = AurallisColors.TextPrimary,
                            fontSize = 13.sp,
                            lineHeight = 19.sp
                        )
                        Text(
                            text = "現在の音量: ${String.format("%.1f dB", settings.volumeDb)}（「設定 → 音量と保護」からこの機能を OFF にできます）",
                            color = AurallisColors.TextSecondary,
                            fontSize = 11.5.sp,
                            lineHeight = 16.sp
                        )
                    }
                },
                confirmButton = {
                    TextButton(onClick = { AudioPlaybackEngine.dismissSafetyNotice() }) {
                        Text("確認", color = AurallisColors.GoldBright, fontWeight = FontWeight.Bold)
                    }
                }
            )
        }
    }
}

// =========================================================================
// TAB 2: HOME (Non-Scrolling 3-Panel Console: Output / Volume / Sound Quality)
// =========================================================================

private enum class HomeQualityView { MENU, ORGANIC, CONVERSION }

@Composable
private fun HomeControlTab(
    uiState: PlaybackUiState,
    settings: DspSettings,
    telemetry: SpectrumTelemetry,
    scrollState: ScrollState,
    onOpenDrawer: () -> Unit,
    onOpenSettings: (SettingsPage) -> Unit,
    onJumpToPeqDsp: (Int) -> Unit
) {
    val context = LocalContext.current
    var qualityView by remember { mutableStateOf(HomeQualityView.MENU) }

    BackHandler(enabled = qualityView != HomeQualityView.MENU) {
        qualityView = HomeQualityView.MENU
    }

    val usbReady = uiState.usbDacName != null && uiState.usbPermissionGranted
    val plannedOutput = remember(settings.outputMode, settings.targetRateMode, settings.dsdBaseFamily) {
        if (settings.outputMode == OutputMode.PCM) {
            "PCM ${settings.targetRateMode.label.substringBefore(" [").substringBefore(" ★")}"
        } else {
            val fam = when (settings.dsdBaseFamily) {
                DsdBaseFamily.FIXED_44K -> "44.1kHz系"
                DsdBaseFamily.FIXED_48K -> "48kHz系"
                DsdBaseFamily.AUTO -> "系統自動"
            }
            "${settings.outputMode.label.substringBefore(" [")} ($fam)"
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Calm Top Header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(AurallisColors.BgHeader)
                .statusBarsPadding()
                .padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(AurallisColors.BgControl)
                        .border(1.dp, AurallisColors.BorderSubtle, RoundedCornerShape(10.dp))
                        .clickable { onOpenDrawer() },
                    contentAlignment = Alignment.Center
                ) {
                    Text("≡", color = AurallisColors.GoldBright, fontSize = 19.sp)
                }
                Spacer(modifier = Modifier.width(12.dp))
                Text(
                    text = "ホーム",
                    color = AurallisColors.TextPrimary,
                    fontSize = 16.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 0.4.sp
                )
            }
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(AurallisColors.BgControl)
                    .border(1.dp, AurallisColors.BorderSubtle, RoundedCornerShape(10.dp))
                    .clickable { onOpenSettings(SettingsPage.ROOT) },
                contentAlignment = Alignment.Center
            ) {
                SettingsGearIcon(color = AurallisColors.TextSecondary, modifier = Modifier.size(18.dp))
            }
        }
        HorizontalDivider(color = AurallisColors.BorderSubtle)

        // Responsive 3-Panel Body:
        // Tall displays (>= 580dp body height, e.g. 20:9 phones) stay fixed & non-scrolling;
        // shorter displays (< 580dp, e.g. 16:9 phones/DAPs or landscape) automatically enable smooth vertical scroll
        // so Sound Quality tiles & sub-panels never clip!
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val enableScroll = maxHeight < 580.dp
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .then(if (enableScroll) Modifier.verticalScroll(scrollState) else Modifier)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
            // 1. OUTPUT PANEL (Astra-inspired layout + compact 2s peak-hold L/R dB meter, zero spectrum analyzer)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(AurallisColors.BgCard)
                    .border(
                        1.dp,
                        if (uiState.isPlaying && uiState.bitPerfectActive) AurallisColors.EmeraldBorder
                        else AurallisColors.BorderSubtle,
                        RoundedCornerShape(12.dp)
                    )
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                // Row A: Section label + Route badge + Detail link
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "出力",
                        color = AurallisColors.TextSecondary,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        letterSpacing = 0.5.sp
                    )
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val routeLabel = when {
                            uiState.isPlaying && uiState.bitPerfectActive -> "USB 直接"
                            uiState.isPlaying -> "標準出力"
                            usbReady -> "USB 待機"
                            else -> "停止中"
                        }
                        val routeColor = when {
                            uiState.isPlaying && uiState.bitPerfectActive -> AurallisColors.Emerald
                            usbReady -> AurallisColors.Emerald.copy(alpha = 0.85f)
                            uiState.isPlaying -> AurallisColors.GoldBright
                            else -> AurallisColors.TextMuted
                        }
                        Text(
                            text = routeLabel,
                            color = routeColor,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            fontFamily = FontFamily.Monospace
                        )
                        Text(
                            text = "詳細 ›",
                            color = AurallisColors.TextMuted,
                            fontSize = 10.5.sp,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable { onOpenSettings(SettingsPage.USB_DAC) }
                                .padding(horizontal = 4.dp, vertical = 1.dp)
                        )
                    }
                }

                // Row B: Active Device Name + Speed / Permission action
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = uiState.usbDacName ?: "本体・標準オーディオ出力",
                        color = AurallisColors.TextPrimary,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    if (uiState.usbDacName != null && !uiState.usbPermissionGranted) {
                        Spacer(modifier = Modifier.width(8.dp))
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(7.dp))
                                .background(AurallisColors.Amber)
                                .clickable { AudioPlaybackEngine.requestUsbPermission(context) }
                                .padding(horizontal = 9.dp, vertical = 3.dp)
                        ) {
                            Text("USB 許可", color = AurallisColors.BgChassis, fontSize = 10.5.sp, fontWeight = FontWeight.Bold)
                        }
                    } else if (uiState.isPlaying && uiState.rtSpeed > 0.01) {
                        Text(
                            text = String.format("%.2fx", uiState.rtSpeed),
                            color = AurallisColors.TextMuted,
                            fontSize = 10.5.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                }

                // Row C: Signal Path (Playing vs Stopped clearly separated)
                if (uiState.isPlaying) {
                    val inStr = uiState.compactInputInfo.ifBlank { uiState.inputInfo }
                    val outStr = uiState.compactOutputInfo.ifBlank { uiState.outputInfo }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "$inStr  →  ",
                            color = AurallisColors.TextSecondary,
                            fontSize = 11.5.sp,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1
                        )
                        Text(
                            text = outStr,
                            color = if (uiState.bitPerfectActive) AurallisColors.Emerald else AurallisColors.GoldBright,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                } else {
                    Text(
                        text = "次回出力  $plannedOutput",
                        color = AurallisColors.TextSecondary,
                        fontSize = 11.5.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                // Row D: Compact Single-Line L/R dB Meter (2-second peak hold)
                CompactLrDbMeterRow(
                    telemetry = telemetry,
                    playing = uiState.isPlaying && !uiState.isPaused
                )

                // Inline compact UPnP strip if active
                if (uiState.upnpEnabled) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(7.dp))
                            .background(AurallisColors.BgOled)
                            .border(0.75.dp, AurallisColors.IceBlue.copy(alpha = 0.45f), RoundedCornerShape(7.dp))
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "UPnP 稼働中: ${uiState.upnpTrack?.title ?: UpnpAvRenderer.FRIENDLY_NAME}",
                            color = AurallisColors.IceBlue,
                            fontSize = 10.5.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "停止",
                            color = AurallisColors.Amber,
                            fontSize = 10.5.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier
                                .clip(RoundedCornerShape(5.dp))
                                .clickable { AudioPlaybackEngine.setUpnpRendererEnabled(false) }
                                .padding(horizontal = 5.dp, vertical = 1.dp)
                        )
                    }
                }
            }

            // 2. SLIM VOLUME PANEL (Same familiar controls, compact horizontal layout so text never clips on 16:9 screens!)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(AurallisColors.BgCard)
                    .border(1.dp, AurallisColors.BorderSubtle, RoundedCornerShape(12.dp))
                    .padding(horizontal = 12.dp, vertical = 7.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        modifier = Modifier.weight(1f, fill = false),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(
                            text = "音量",
                            color = AurallisColors.TextSecondary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = 0.5.sp,
                            maxLines = 1,
                            softWrap = false
                        )
                        Text(
                            text = "上限 ${String.format("%.1f", settings.maxVolumeDb)} dB ›",
                            color = AurallisColors.TextMuted,
                            fontSize = 10.sp,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .clip(RoundedCornerShape(5.dp))
                                .background(AurallisColors.BgControl)
                                .border(0.5.dp, AurallisColors.BorderSubtle, RoundedCornerShape(5.dp))
                                .clickable { onOpenSettings(SettingsPage.VOLUME_SAFETY) }
                                .padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                    Spacer(modifier = Modifier.width(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(7.dp))
                                .background(AurallisColors.BgControl)
                                .border(0.75.dp, AurallisColors.BorderControl, RoundedCornerShape(7.dp))
                                .clickable { AudioPlaybackEngine.updateVolume(settings.volumeDb - 0.5, false) }
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text("−0.5", color = AurallisColors.GoldBright, fontSize = 11.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, maxLines = 1, softWrap = false)
                        }
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(7.dp))
                                .background(AurallisColors.BgControl)
                                .border(0.75.dp, AurallisColors.BorderControl, RoundedCornerShape(7.dp))
                                .clickable { AudioPlaybackEngine.updateVolume(settings.volumeDb + 0.5, false) }
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text("+0.5", color = AurallisColors.GoldBright, fontSize = 11.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace, maxLines = 1, softWrap = false)
                        }
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(7.dp))
                                .background(if (settings.muted) AurallisColors.DangerRed.copy(alpha = 0.18f) else AurallisColors.BgControl)
                                .border(
                                    0.75.dp,
                                    if (settings.muted) AurallisColors.DangerRed.copy(alpha = 0.65f) else AurallisColors.BorderControl,
                                    RoundedCornerShape(7.dp)
                                )
                                .clickable { AudioPlaybackEngine.updateVolume(settings.volumeDb, !settings.muted) }
                                .padding(horizontal = 8.dp, vertical = 4.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = if (settings.muted) "解除" else "ミュート",
                                color = if (settings.muted) AurallisColors.DangerRed else AurallisColors.TextPrimary,
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = if (settings.muted) "MUTED" else String.format("%.1f dB", settings.volumeDb),
                        color = if (settings.muted) AurallisColors.DangerRed else AurallisColors.GoldBright,
                        fontSize = 16.5.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.widthIn(min = 82.dp)
                    )
                    SafeVolumeBar(
                        volumeDb = settings.volumeDb,
                        maxVolumeDb = settings.maxVolumeDb,
                        muted = settings.muted,
                        onVolumeChange = { AudioPlaybackEngine.updateVolume(it, false) },
                        barHeight = 28.dp,
                        modifier = Modifier.weight(1f)
                    )
                }
            }

            // 3. SOUND QUALITY PANEL (Fills remaining height on tall screens; expands cleanly inside scroll on 16:9 screens!)
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .then(if (enableScroll) Modifier else Modifier.weight(1f))
                    .clip(RoundedCornerShape(12.dp))
                    .background(AurallisColors.BgCard)
                    .border(1.dp, AurallisColors.BorderSubtle, RoundedCornerShape(12.dp))
                    .padding(horizontal = 11.dp, vertical = 9.dp)
            ) {
                AnimatedContent(
                    targetState = qualityView,
                    transitionSpec = { fadeIn() togetherWith fadeOut() },
                    label = "HomeQualityPanel",
                    modifier = if (enableScroll) Modifier.fillMaxWidth() else Modifier.fillMaxSize()
                ) { view ->
                    when (view) {
                        HomeQualityView.MENU -> {
                            HomeSoundQualityMenu(
                                settings = settings,
                                scrollMode = enableScroll,
                                onOpenOrganic = { qualityView = HomeQualityView.ORGANIC },
                                onOpenConversion = { qualityView = HomeQualityView.CONVERSION },
                                onJumpPeq = { onJumpToPeqDsp(0) },
                                onJumpDsp = { onJumpToPeqDsp(1) }
                            )
                        }
                        HomeQualityView.ORGANIC -> {
                            Column(modifier = if (enableScroll) Modifier.fillMaxWidth() else Modifier.fillMaxSize()) {
                                HomeSubPanelHeader(
                                    title = "Organic Engine",
                                    onBack = { qualityView = HomeQualityView.MENU }
                                )
                                Spacer(modifier = Modifier.height(6.dp))
                                Box(
                                    modifier = if (enableScroll) {
                                        Modifier.fillMaxWidth()
                                    } else {
                                        Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                                    },
                                    contentAlignment = Alignment.TopCenter
                                ) {
                                    AurallisOrganicEngineDeck(
                                        settings = settings,
                                        onUpdateOrganic = { AudioPlaybackEngine.updateOrganic(it) },
                                        compact = true
                                    )
                                }
                            }
                        }
                        HomeQualityView.CONVERSION -> {
                            Column(modifier = if (enableScroll) Modifier.fillMaxWidth() else Modifier.fillMaxSize()) {
                                HomeSubPanelHeader(
                                    title = "変換設定",
                                    onBack = { qualityView = HomeQualityView.MENU }
                                )
                                Spacer(modifier = Modifier.height(5.dp))
                                Column(
                                    modifier = if (enableScroll) {
                                        Modifier.fillMaxWidth()
                                    } else {
                                        Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                                    },
                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    GoldDropdown(
                                        label = "出力モード",
                                        selectedText = settings.outputMode.label,
                                        options = OutputMode.entries.map { it to it.label },
                                        onSelect = { mode -> AudioPlaybackEngine.updatePipelineSettings { it.copy(outputMode = mode) } },
                                        compact = true
                                    )
                                    if (settings.outputMode != OutputMode.PCM) {
                                        GoldDropdown(
                                            label = "DSD ベースレート系統",
                                            selectedText = settings.dsdBaseFamily.label,
                                            options = DsdBaseFamily.entries.map { it to it.label },
                                            onSelect = { fam -> AudioPlaybackEngine.updatePipelineSettings { it.copy(dsdBaseFamily = fam) } },
                                            compact = true
                                        )
                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .padding(vertical = 2.dp)
                                                .clip(RoundedCornerShape(7.dp))
                                                .background(AurallisColors.AmberBg)
                                                .border(0.75.dp, AurallisColors.AmberBorder, RoundedCornerShape(7.dp))
                                                .padding(horizontal = 8.dp, vertical = 4.dp)
                                        ) {
                                            Text(
                                                text = "※ DSD 再生中は他アプリ併用時に音切れする場合があります（PCM 推奨）",
                                                color = AurallisColors.Amber,
                                                fontSize = 10.sp,
                                                lineHeight = 13.sp
                                            )
                                        }
                                    }
                                    if (settings.outputMode == OutputMode.PCM) {
                                        GoldDropdown(
                                            label = "PCM ターゲットレート",
                                            selectedText = settings.targetRateMode.label,
                                            options = TargetRateMode.entries.map { it to it.label },
                                            onSelect = { rate -> AudioPlaybackEngine.updatePipelineSettings { it.copy(targetRateMode = rate) } },
                                            compact = true
                                        )
                                    }
                                    GoldDropdown(
                                        label = "アップサンプリングフィルター",
                                        selectedText = settings.filterName,
                                        options = PresetCatalog.filters,
                                        onSelect = { name -> AudioPlaybackEngine.updatePipelineSettings { it.copy(filterName = name) } },
                                        compact = true
                                    )
                                    if (settings.outputMode == OutputMode.PCM) {
                                        GoldDropdown(
                                            label = "PCM ノイズシェーパー",
                                            selectedText = PresetCatalog.pcmShapers.firstOrNull { it.first == settings.pcmShaperName }?.second ?: settings.pcmShaperName,
                                            options = PresetCatalog.pcmShapers,
                                            onSelect = { name -> AudioPlaybackEngine.updatePipelineSettings { it.copy(pcmShaperName = name) } },
                                            compact = true
                                        )
                                        val shaperMinMult = when (settings.pcmShaperName) {
                                            "shaper-15" -> 8
                                            "shaper-9" -> 4
                                            else -> 1
                                        }
                                        if (shaperMinMult > 1 && settings.targetRateMode.mult < shaperMinMult) {
                                            val effLabel = if (uiState.activeShaperOrder > 0) "（現在 ${uiState.activeShaperOrder}次に自動調整中）" else "（低レート時は自動安全調整）"
                                            Text(
                                                text = "※ ${settings.pcmShaperName} は高レート推奨です$effLabel",
                                                color = AurallisColors.TextMuted,
                                                fontSize = 9.5.sp
                                            )
                                        }
                                    } else {
                                        GoldDropdown(
                                            label = "DSD モジュレーター (SDM5/7)",
                                            selectedText = PresetCatalog.modulators.firstOrNull { it.first == settings.modulatorName }?.second ?: settings.modulatorName,
                                            options = PresetCatalog.modulators,
                                            onSelect = { name -> AudioPlaybackEngine.updatePipelineSettings { it.copy(modulatorName = name) } },
                                            compact = true
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
            }
        }
    }
}

@Composable
private fun CompactLrDbMeterRow(
    telemetry: SpectrumTelemetry,
    playing: Boolean
) {
    val dbL = if (playing && telemetry.dbLx10 > -900) String.format("%5.1f", telemetry.dbLx10 / 10.0) else "  -∞"
    val dbR = if (playing && telemetry.dbRx10 > -900) String.format("%5.1f", telemetry.dbRx10 / 10.0) else "  -∞"
    val fracL = if (playing) (telemetry.levelL.coerceIn(0, 99) / 99f) else 0f
    val fracR = if (playing) (telemetry.levelR.coerceIn(0, 99) / 99f) else 0f
    val peakFracL = if (playing && telemetry.dbLx10 > -900) ((telemetry.dbLx10 / 10.0 + 60.0) / 60.0).toFloat().coerceIn(0f, 1f) else 0f
    val peakFracR = if (playing && telemetry.dbRx10 > -900) ((telemetry.dbRx10 / 10.0 + 60.0) / 60.0).toFloat().coerceIn(0f, 1f) else 0f

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(7.dp))
            .background(AurallisColors.BgOled)
            .border(0.5.dp, AurallisColors.BorderOled, RoundedCornerShape(7.dp))
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        // Mini L/R horizontal level bars with 2-second peak-hold tick
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            MiniChannelBar(label = "L", levelFrac = fracL, peakFrac = peakFracL, dbText = dbL)
            MiniChannelBar(label = "R", levelFrac = fracR, peakFrac = peakFracR, dbText = dbR)
        }
        if (playing && telemetry.ovrMask != 0) {
            Text(
                text = "OVR",
                color = AurallisColors.DangerRed,
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace
            )
        } else {
            Text(
                text = "dB",
                color = AurallisColors.TextMuted,
                fontSize = 9.5.sp,
                fontFamily = FontFamily.Monospace
            )
        }
    }
}

@Composable
private fun MiniChannelBar(
    label: String,
    levelFrac: Float,
    peakFrac: Float,
    dbText: String
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Text(
            text = label,
            color = AurallisColors.Gold,
            fontSize = 9.5.sp,
            fontWeight = FontWeight.Bold,
            fontFamily = FontFamily.Monospace
        )
        val trackBg = if (AurallisColors.isLightMode) Color(0xFFDDE7F4) else Color(0xFF1A2232)
        Canvas(
            modifier = Modifier
                .weight(1f)
                .height(4.dp)
        ) {
            val r = CornerRadius(2.dp.toPx(), 2.dp.toPx())
            drawRoundRect(
                color = trackBg,
                topLeft = Offset.Zero,
                size = size,
                cornerRadius = r
            )
            if (levelFrac > 0.005f) {
                val fillW = (size.width * levelFrac).coerceAtLeast(2f)
                val barBrush = Brush.horizontalGradient(
                    colorStops = arrayOf(
                        0f to AurallisColors.Emerald.copy(alpha = 0.85f),
                        0.72f to AurallisColors.GoldBright,
                        0.94f to AurallisColors.Amber,
                        1f to AurallisColors.DangerRed
                    ),
                    startX = 0f,
                    endX = size.width
                )
                drawRoundRect(
                    brush = barBrush,
                    topLeft = Offset.Zero,
                    size = Size(fillW, size.height),
                    cornerRadius = r
                )
            }
            if (peakFrac > 0.01f) {
                val px = (size.width * peakFrac).coerceIn(1f, size.width - 1.5.dp.toPx())
                drawRect(
                    color = if (peakFrac >= 0.96f) AurallisColors.DangerRed else AurallisColors.GoldBright,
                    topLeft = Offset(px, 0f),
                    size = Size(1.5.dp.toPx(), size.height)
                )
            }
        }
        Text(
            text = dbText,
            color = AurallisColors.TextSecondary,
            fontSize = 9.5.sp,
            fontFamily = FontFamily.Monospace,
            modifier = Modifier.width(34.dp)
        )
    }
}

@Composable
private fun HomeSubPanelHeader(
    title: String,
    onBack: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = title,
            color = AurallisColors.TextPrimary,
            fontSize = 13.5.sp,
            fontWeight = FontWeight.SemiBold
        )
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .background(AurallisColors.BgControl)
                .border(0.75.dp, AurallisColors.BorderControl, RoundedCornerShape(8.dp))
                .clickable { onBack() }
                .padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            BackArrowIcon(color = AurallisColors.GoldBright, modifier = Modifier.size(15.dp))
            Text(
                text = "戻る",
                color = AurallisColors.TextPrimary,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold
            )
        }
    }
}

@Composable
private fun HomeSoundQualityMenu(
    settings: DspSettings,
    scrollMode: Boolean = false,
    onOpenOrganic: () -> Unit,
    onOpenConversion: () -> Unit,
    onJumpPeq: () -> Unit,
    onJumpDsp: () -> Unit
) {
    val org = settings.organic
    val pre = settings.preDsp
    val lowRateBypass = settings.outputMode == OutputMode.PCM && settings.targetRateMode.mult in listOf(0, 2)
    val orgEffectiveOn = org.enabled && !lowRateBypass

    val currentCurve = remember(pre.peqPreampDb, pre.bands) { PeqCurve(pre.peqPreampDb, pre.bands) }
    val activeQuick = remember(pre.peqEnabled, currentCurve) {
        if (pre.peqEnabled) quickPresets.firstOrNull { it.curve == currentCurve } else null
    }
    val enabledPeqBands = remember(pre.bands) { pre.bands.count { it.enabled } }

    val organicStatus = when {
        !org.enabled -> "OFF"
        lowRateBypass -> "${org.topology.shortBadge} • 待機"
        else -> "${org.topology.shortBadge} • ON"
    }
    val convStatus = if (settings.outputMode == OutputMode.PCM) {
        val r = settings.targetRateMode.label.substringBefore(" [").substringBefore(" ★")
        "PCM $r"
    } else {
        settings.outputMode.label.substringBefore(" [")
    }
    val peqStatus = when {
        !pre.peqEnabled -> "OFF"
        activeQuick != null -> activeQuick.name
        else -> "ON ($enabledPeqBands/12)"
    }
    val dspParts = buildList {
        if (pre.crossfeedLevel > 0) add("${if (pre.crossfeedMode == 1) "ITD" else "BS2B"} ${pre.crossfeedLevel}")
        if (pre.loudnessNormEnabled) add(if (pre.loudnessNormMode == LoudnessNormMode.TRACK) "Norm(曲)" else "Norm(動)")
        if (pre.loudnessEnabled) add("ISO226")
        if (pre.nosSincComp) add("NOS")
        if (pre.invertPolarity) add("反転")
        if (abs(pre.balanceDb) > 0.05) add("Bal")
    }
    val dspActive = dspParts.isNotEmpty()
    val dspStatus = if (dspActive) dspParts.joinToString(" • ") else "バイパス"

    Column(
        modifier = if (scrollMode) Modifier.fillMaxWidth() else Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(9.dp)
    ) {
        // Sound Quality Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "音質設定",
                color = AurallisColors.TextSecondary,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 0.5.sp
            )
            val activeSummary = buildList {
                if (orgEffectiveOn) add("Organic")
                if (pre.peqEnabled) add("PEQ")
                if (dspActive) add("DSP")
            }.joinToString(" • ").ifEmpty { "標準" }
            Text(
                text = activeSummary,
                color = if (activeSummary == "標準") AurallisColors.TextMuted else AurallisColors.Gold,
                fontSize = 10.5.sp,
                fontFamily = FontFamily.Monospace
            )
        }

        // Row 1: Organic Engine & Conversion Settings (expand in-place)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (scrollMode) Modifier.height(134.dp) else Modifier.weight(1f)),
            horizontalArrangement = Arrangement.spacedBy(9.dp)
        ) {
            HomeQualityTile(
                title = "Organic Engine",
                subtitle = organicStatus,
                active = orgEffectiveOn,
                accentColor = AurallisColors.Amber,
                isExternalJump = false,
                onClick = onOpenOrganic,
                modifier = Modifier.weight(1f).fillMaxHeight(),
                logo = {
                    OrganicStageVisual(
                        topology = org.topology,
                        lit = org.enabled,
                        bypassed = lowRateBypass,
                        intensity = ((org.drive + org.iron) / 200.0).coerceIn(0.0, 1.0),
                        showBadge = false,
                        modifier = Modifier.size(width = 44.dp, height = 64.dp)
                    )
                }
            )
            HomeQualityTile(
                title = "変換設定",
                subtitle = convStatus,
                active = settings.outputMode != OutputMode.PCM || settings.targetRateMode != TargetRateMode.NATIVE,
                accentColor = AurallisColors.Gold,
                isExternalJump = false,
                onClick = onOpenConversion,
                modifier = Modifier.weight(1f).fillMaxHeight(),
                logo = {
                    ConversionLogoVisual(
                        isDsd = settings.outputMode != OutputMode.PCM,
                        upsampling = settings.outputMode != OutputMode.PCM || settings.targetRateMode != TargetRateMode.NATIVE,
                        modifier = Modifier.size(width = 64.dp, height = 50.dp)
                    )
                }
            )
        }

        // Row 2: PEQ & DSP (jump directly to PEQ / DSP tab sections)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (scrollMode) Modifier.height(134.dp) else Modifier.weight(1f)),
            horizontalArrangement = Arrangement.spacedBy(9.dp)
        ) {
            HomeQualityTile(
                title = "PEQ",
                subtitle = peqStatus,
                active = pre.peqEnabled,
                accentColor = AurallisColors.GoldBright,
                isExternalJump = true,
                onClick = onJumpPeq,
                modifier = Modifier.weight(1f).fillMaxHeight(),
                logo = {
                    PeqLogoVisual(
                        bands = pre.bands,
                        enabled = pre.peqEnabled,
                        modifier = Modifier.size(width = 64.dp, height = 50.dp)
                    )
                }
            )
            HomeQualityTile(
                title = "DSP",
                subtitle = dspStatus,
                active = dspActive,
                accentColor = AurallisColors.IceBlue,
                isExternalJump = true,
                onClick = onJumpDsp,
                modifier = Modifier.weight(1f).fillMaxHeight(),
                logo = {
                    DspLogoVisual(
                        active = dspActive,
                        modifier = Modifier.size(width = 64.dp, height = 50.dp)
                    )
                }
            )
        }
    }
}

@Composable
private fun HomeQualityTile(
    title: String,
    subtitle: String,
    active: Boolean,
    accentColor: Color,
    isExternalJump: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    logo: @Composable () -> Unit
) {
    val shape = RoundedCornerShape(11.dp)
    Column(
        modifier = modifier
            .clip(shape)
            .background(if (active) AurallisColors.BgOled else AurallisColors.BgControl.copy(alpha = 0.72f))
            .border(
                width = 0.85.dp,
                color = if (active) accentColor.copy(alpha = 0.52f) else AurallisColors.BorderSubtle,
                shape = shape
            )
            .clickable { onClick() }
            .padding(horizontal = 11.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        // Top row: Visual Logo + corner indicator / chevron
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Top
        ) {
            logo()
            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(
                    modifier = Modifier
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(if (active) accentColor else AurallisColors.BorderControl)
                )
                Text(
                    text = if (isExternalJump) "↗" else "›",
                    color = if (active) accentColor.copy(alpha = 0.85f) else AurallisColors.TextMuted,
                    fontSize = if (isExternalJump) 13.sp else 16.sp,
                    fontWeight = FontWeight.Medium
                )
            }
        }

        // Bottom row: Title + concise active status
        Column {
            Text(
                text = title,
                color = AurallisColors.TextPrimary,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.height(1.dp))
            Text(
                text = subtitle,
                color = if (active) accentColor else AurallisColors.TextMuted,
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun ConversionLogoVisual(
    isDsd: Boolean,
    upsampling: Boolean,
    modifier: Modifier = Modifier
) {
    val shape = RoundedCornerShape(9.dp)
    Canvas(
        modifier = modifier
            .clip(shape)
            .background(AurallisColors.BgOled)
            .border(
                0.75.dp,
                if (upsampling) AurallisColors.GoldDim else AurallisColors.BorderOled,
                shape
            )
    ) {
        val padX = 7.dp.toPx()
        val padY = 8.dp.toPx()
        val w = (size.width - padX * 2f).coerceAtLeast(10f)
        val h = (size.height - padY * 2f).coerceAtLeast(10f)
        val midY = padY + h * 0.5f

        val midLineCol = if (AurallisColors.isLightMode) Color(0xFFCBD8EB) else Color(0xFF232C3D)
        drawLine(
            color = midLineCol,
            start = Offset(padX, midY),
            end = Offset(padX + w, midY),
            strokeWidth = 1f
        )

        if (isDsd) {
            // 1-bit DSD pulse-density modulation waveform motif
            val cols = 18
            val step = w / cols
            val pattern = floatArrayOf(0.85f, 0.2f, 0.9f, 0.7f, 0.15f, 0.95f, 0.85f, 0.9f, 0.3f, 0.15f, 0.25f, 0.1f, 0.75f, 0.9f, 0.8f, 0.25f, 0.65f, 0.4f)
            for (i in 0 until cols) {
                val x = padX + i * step + step * 0.5f
                val amp = pattern[i % pattern.size]
                val top = midY - h * 0.40f * amp
                val bot = midY + h * 0.40f * (1f - amp * 0.55f)
                drawLine(
                    color = AurallisColors.GoldBright.copy(alpha = 0.85f),
                    start = Offset(x, top),
                    end = Offset(x, bot),
                    strokeWidth = 1.6.dp.toPx(),
                    cap = StrokeCap.Round
                )
            }
        } else {
            // Digital staircase fading into smooth golden upsampled analog sine
            val stepPath = Path()
            val halfW = w * 0.46f
            val steps = 4
            for (i in 0 until steps) {
                val x0 = padX + (i.toFloat() / steps) * halfW
                val x1 = padX + ((i + 1).toFloat() / steps) * halfW
                val y = midY - sin((i + 0.5) / steps * PI).toFloat() * (h * 0.36f)
                if (i == 0) stepPath.moveTo(x0, midY)
                stepPath.lineTo(x0, y)
                stepPath.lineTo(x1, y)
            }
            drawPath(
                stepPath,
                color = AurallisColors.TextMuted.copy(alpha = 0.75f),
                style = Stroke(width = 1.3.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
            )

            val smoothPath = Path()
            val pts = 28
            for (i in 0 until pts) {
                val t = i.toFloat() / (pts - 1)
                val x = padX + halfW + t * (w - halfW)
                val y = midY + sin(t * 2.0 * PI).toFloat() * (h * 0.38f)
                if (i == 0) smoothPath.moveTo(x, y) else smoothPath.lineTo(x, y)
            }
            drawPath(
                smoothPath,
                color = if (upsampling) AurallisColors.GoldBright else AurallisColors.TextSecondary,
                style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
            )
        }
    }
}

@Composable
private fun PeqLogoVisual(
    bands: List<PeqBandState>,
    enabled: Boolean,
    modifier: Modifier = Modifier
) {
    val samples = 44
    val freqs = remember {
        DoubleArray(samples) { i ->
            val t = i.toDouble() / (samples - 1)
            PeqMath.MIN_FREQ * (PeqMath.MAX_FREQ / PeqMath.MIN_FREQ).pow(t)
        }
    }
    val response = remember(bands, enabled) {
        DoubleArray(samples).also { out ->
            if (enabled) PeqMath.evaluateResponseDb(bands, freqs, out, null, -1)
        }
    }
    val shape = RoundedCornerShape(9.dp)
    Canvas(
        modifier = modifier
            .clip(shape)
            .background(AurallisColors.BgOled)
            .border(
                0.75.dp,
                if (enabled) AurallisColors.GoldDim else AurallisColors.BorderOled,
                shape
            )
    ) {
        val padX = 6.dp.toPx()
        val padY = 7.dp.toPx()
        val w = (size.width - padX * 2f).coerceAtLeast(10f)
        val h = (size.height - padY * 2f).coerceAtLeast(10f)
        val zeroY = padY + h * 0.5f

        val zeroLineCol = if (AurallisColors.isLightMode) Color(0xFFCBD8EB) else Color(0xFF232C3D)
        drawLine(
            color = zeroLineCol,
            start = Offset(padX, zeroY),
            end = Offset(padX + w, zeroY),
            strokeWidth = 1f
        )

        if (!enabled) {
            drawLine(
                color = AurallisColors.TextMuted.copy(alpha = 0.52f),
                start = Offset(padX, zeroY),
                end = Offset(padX + w, zeroY),
                strokeWidth = 1.8.dp.toPx(),
                cap = StrokeCap.Round
            )
            return@Canvas
        }

        val maxScale = 6.0
        val path = Path()
        val fill = Path()
        for (i in response.indices) {
            val x = padX + (i.toFloat() / (samples - 1)) * w
            val c = response[i].coerceIn(-maxScale, maxScale)
            val y = padY + ((maxScale - c) / (2.0 * maxScale)).toFloat() * h
            if (i == 0) {
                path.moveTo(x, y)
                fill.moveTo(x, zeroY)
                fill.lineTo(x, y)
            } else {
                path.lineTo(x, y)
                fill.lineTo(x, y)
            }
        }
        fill.lineTo(padX + w, zeroY)
        fill.close()
        drawPath(fill, color = AurallisColors.Gold.copy(alpha = 0.22f))
        drawPath(
            path,
            color = AurallisColors.GoldBright,
            style = Stroke(width = 1.9.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        )
    }
}

@Composable
private fun DspLogoVisual(
    active: Boolean,
    modifier: Modifier = Modifier
) {
    val shape = RoundedCornerShape(9.dp)
    Canvas(
        modifier = modifier
            .clip(shape)
            .background(AurallisColors.BgOled)
            .border(
                0.75.dp,
                if (active) AurallisColors.IceBlue.copy(alpha = 0.65f) else AurallisColors.BorderOled,
                shape
            )
    ) {
        val cx = size.width * 0.5f
        val cy = size.height * 0.52f
        val primary = if (active) AurallisColors.IceBlue else AurallisColors.TextMuted.copy(alpha = 0.55f)
        val secondary = if (active) AurallisColors.Gold.copy(alpha = 0.78f) else AurallisColors.TextMuted.copy(alpha = 0.32f)
        val sw = 1.6.dp.toPx()

        // Stereo acoustic soundstage waves converging on center listener node
        for (i in 1..2) {
            val rx = size.width * (0.14f + i * 0.13f)
            val ry = size.height * (0.20f + i * 0.16f)
            val col = if (i == 1) primary else secondary
            drawArc(
                color = col,
                startAngle = 140f,
                sweepAngle = 80f,
                useCenter = false,
                topLeft = Offset(cx - rx, cy - ry),
                size = Size(rx * 2f, ry * 2f),
                style = Stroke(width = sw, cap = StrokeCap.Round)
            )
            drawArc(
                color = col,
                startAngle = -40f,
                sweepAngle = 80f,
                useCenter = false,
                topLeft = Offset(cx - rx, cy - ry),
                size = Size(rx * 2f, ry * 2f),
                style = Stroke(width = sw, cap = StrokeCap.Round)
            )
        }
        drawCircle(
            color = if (active) AurallisColors.IceBlue.copy(alpha = 0.25f) else Color.Transparent,
            radius = 6.dp.toPx(),
            center = Offset(cx, cy)
        )
        drawCircle(
            color = primary,
            radius = 3.dp.toPx(),
            center = Offset(cx, cy)
        )
    }
}

// =========================================================================
// TAB 3: PEQ / PRE-DSP (PC Aurallis Core Design Language)
// =========================================================================

@Composable
private fun PeqDspControlTab(
    uiState: PlaybackUiState,
    settings: DspSettings,
    scrollState: ScrollState,
    jumpSection: Int,
    jumpNonce: Int,
    onOpenDrawer: () -> Unit,
    onOpenSettings: (SettingsPage) -> Unit
) {
    val pre = settings.preDsp
    var selectedBand by remember { mutableIntStateOf(0) }

    LaunchedEffect(jumpNonce) {
        if (jumpNonce > 0) {
            val target = if (jumpSection == 1) scrollState.maxValue else 0
            scrollState.animateScrollTo(target)
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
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
                Text("PEQ / DSP", color = AurallisColors.TextPrimary, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.4.sp)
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
        HorizontalDivider(color = AurallisColors.BorderSubtle)

        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val pinGraphTop = maxHeight >= 460.dp

            Column(modifier = Modifier.fillMaxSize()) {
                if (pinGraphTop) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(Color.Transparent)
                            .padding(horizontal = 12.dp, vertical = 8.dp)
                    ) {
                        PeqResponseGraph(
                            pre = pre,
                            selectedBand = selectedBand,
                            onSelectBand = { selectedBand = it }
                        )
                    }
                    HorizontalDivider(color = AurallisColors.BorderSubtle, thickness = 0.5.dp)
                }

                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(scrollState)
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    if (!pinGraphTop) {
                        PeqResponseGraph(
                            pre = pre,
                            selectedBand = selectedBand,
                            onSelectBand = { selectedBand = it }
                        )
                    }

                    PeqBandsControlCard(
                        pre = pre,
                        selectedBand = selectedBand,
                        onSelectBand = { selectedBand = it },
                        onUpdatePreDsp = { AudioPlaybackEngine.updatePreDsp(it) }
                    )

                    AurallisCard(title = "その他 DSP") {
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
                            Text("ラウドネス・ノーマライゼーション", color = AurallisColors.TextPrimary, fontSize = 13.sp)
                            Switch(
                                checked = pre.loudnessNormEnabled,
                                onCheckedChange = { AudioPlaybackEngine.updatePreDsp(pre.copy(loudnessNormEnabled = it)) }
                            )
                        }
                        if (pre.loudnessNormEnabled) {
                            Spacer(modifier = Modifier.height(6.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                LoudnessNormMode.entries.forEach { mode ->
                                    val sel = pre.loudnessNormMode == mode
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(if (sel) AurallisColors.GoldDarkBg else AurallisColors.BgControl)
                                            .border(
                                                1.dp,
                                                if (sel) AurallisColors.Gold else AurallisColors.BorderSubtle,
                                                RoundedCornerShape(8.dp)
                                            )
                                            .clickable { AudioPlaybackEngine.updatePreDsp(pre.copy(loudnessNormMode = mode)) }
                                            .padding(vertical = 7.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = mode.label,
                                            color = if (sel) AurallisColors.GoldBright else AurallisColors.TextSecondary,
                                            fontSize = 11.5.sp,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                    }
                                }
                            }
                            Spacer(modifier = Modifier.height(6.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                listOf(
                                    -23.0 to "-23 EBU",
                                    -16.0 to "-16 標準",
                                    -14.0 to "-14 配信",
                                    -11.0 to "-11 大きめ"
                                ).forEach { (lufs, label) ->
                                    val sel = abs(pre.loudnessNormTargetLufs - lufs) < 0.5
                                    Box(
                                        modifier = Modifier
                                            .weight(1f)
                                            .clip(RoundedCornerShape(7.dp))
                                            .background(if (sel) AurallisColors.GoldDarkBg else AurallisColors.BgControl)
                                            .border(
                                                0.75.dp,
                                                if (sel) AurallisColors.Gold else AurallisColors.BorderSubtle,
                                                RoundedCornerShape(7.dp)
                                            )
                                            .clickable { AudioPlaybackEngine.updatePreDsp(pre.copy(loudnessNormTargetLufs = lufs)) }
                                            .padding(vertical = 5.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = label,
                                            color = if (sel) AurallisColors.GoldBright else AurallisColors.TextSecondary,
                                            fontSize = 10.sp,
                                            fontWeight = if (sel) FontWeight.Bold else FontWeight.Medium,
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                    }
                                }
                            }
                            Spacer(modifier = Modifier.height(4.dp))
                            GoldSlider("目標ラウドネス", pre.loudnessNormTargetLufs, -23.0..-10.0, "%.0f LUFS") {
                                AudioPlaybackEngine.updatePreDsp(pre.copy(loudnessNormTargetLufs = it.roundToInt().toDouble()))
                            }
                            if (uiState.isPlaying) {
                                val modeTag = if (pre.loudnessNormMode == LoudnessNormMode.TRACK && !uiState.upnpEnabled) "曲ごと補正" else "動的補正"
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.End
                                ) {
                                    Text(
                                        text = String.format("%s %+.1f dB", modeTag, uiState.loudnessNormGainDb),
                                        color = AurallisColors.IceBlue,
                                        fontSize = 10.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        fontFamily = FontFamily.Monospace
                                    )
                                }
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
    onSelect: (T) -> Unit,
    compact: Boolean = false
) {
    var expanded by remember { mutableStateOf(false) }
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = if (compact) 2.dp else 4.dp)) {
        Text(label, color = AurallisColors.TextMuted, fontSize = if (compact) 10.5.sp else 11.sp)
        Spacer(modifier = Modifier.height(if (compact) 2.dp else 3.dp))
        Box {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(AurallisColors.BgControl)
                    .border(1.dp, AurallisColors.BorderControl, RoundedCornerShape(8.dp))
                    .clickable { expanded = true }
                    .padding(horizontal = if (compact) 10.dp else 12.dp, vertical = if (compact) 7.dp else 10.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(selectedText, color = AurallisColors.TextPrimary, fontSize = if (compact) 12.sp else 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                Text("▼", color = AurallisColors.Gold, fontSize = 10.5.sp)
            }
            DropdownMenu(
                expanded = expanded,
                onDismissRequest = { expanded = false },
                modifier = Modifier.background(AurallisColors.BgDialog)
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
