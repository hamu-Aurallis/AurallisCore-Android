package com.aurallis.core

import android.app.KeyguardManager
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * Full-screen Lock Screen Artwork & Playback Overlay (Poweramp / HiBy / FiiO style).
 * Shown above the OS keyguard when enabled in Settings and audio is actively playing.
 *
 * Hearing-safety note: Intentionally omits volume sliders so pocket or blind lock-screen
 * touches can never raise digital volume into fixed-output USB dongle DACs.
 */
class LockScreenActivity : ComponentActivity() {
    companion object {
        const val ACTION_DISMISS = "com.aurallis.core.ACTION_DISMISS_LOCKSCREEN"
        @Volatile
        var isActive: Boolean = false
            private set
    }

    private val dismissReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_USER_PRESENT, ACTION_DISMISS -> finishQuietly()
            }
        }
    }
    private var receiverRegistered = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Allow displaying over the OS lock screen without waking the display unsolicited
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
        }

        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        )

        AudioPlaybackEngine.init(this)

        // Clear any pending full-screen lockscreen trigger notification now that we're visible
        try {
            getSystemService(NotificationManager::class.java)?.cancel(PlaybackService.LOCKSCREEN_NOTIF_ID)
        } catch (_: Throwable) {}

        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(ACTION_DISMISS)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(dismissReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(dismissReceiver, filter)
            }
            receiverRegistered = true
        } catch (_: Throwable) {}

        setContent {
            AurallisTheme(lightMode = false) {
                LockScreenPlayerContent(
                    onDismiss = { finishQuietly() },
                    onOpenApp = { openMainAppAfterUnlock() }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        isActive = true
        // If user already unlocked the device before resume, close immediately
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (km != null && !km.isKeyguardLocked) {
            finishQuietly()
            return
        }
        val st = AudioPlaybackEngine.uiState.value
        if (!st.isPlaying || !AudioPlaybackEngine.settings.value.lockScreenArtEnabled) {
            finishQuietly()
            return
        }
        AudioPlaybackEngine.setLockScreenVisible(true)
    }

    override fun onPause() {
        AudioPlaybackEngine.setLockScreenVisible(false)
        super.onPause()
        isActive = false
    }

    override fun onDestroy() {
        AudioPlaybackEngine.setLockScreenVisible(false)
        isActive = false
        if (receiverRegistered) {
            try { unregisterReceiver(dismissReceiver) } catch (_: Throwable) {}
            receiverRegistered = false
        }
        super.onDestroy()
    }

    private fun openMainAppAfterUnlock() {
        val launchMain = {
            try {
                val i = Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                }
                startActivity(i)
            } catch (_: Throwable) {}
            finishQuietly()
        }
        val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && km != null && km.isKeyguardLocked) {
            km.requestDismissKeyguard(this, object : KeyguardManager.KeyguardDismissCallback() {
                override fun onDismissSucceeded() {
                    launchMain()
                }
                override fun onDismissCancelled() {}
                override fun onDismissError() {
                    launchMain()
                }
            })
        } else {
            launchMain()
        }
    }

    private fun finishQuietly() {
        isActive = false
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }
}

@Composable
internal fun LockScreenPlayerContent(
    onDismiss: () -> Unit,
    onOpenApp: () -> Unit
) {
    val context = LocalContext.current
    val uiState by AudioPlaybackEngine.uiState.collectAsState()
    val settings by AudioPlaybackEngine.settings.collectAsState()

    // Auto-dismiss if playback stops or user disables the feature
    LaunchedEffect(uiState.isPlaying, settings.lockScreenArtEnabled) {
        if (!uiState.isPlaying || !settings.lockScreenArtEnabled) {
            onDismiss()
        }
    }

    val activeTrack: TrackItem? = remember(uiState.upnpEnabled, uiState.upnpTrack, uiState.tracks, uiState.currentIndex) {
        if (uiState.upnpEnabled) {
            uiState.upnpTrack?.let { u ->
                TrackItem(
                    uri = android.net.Uri.parse(u.artUrl ?: u.streamUrl),
                    title = u.title,
                    artist = u.artist,
                    album = u.album
                )
            }
        } else {
            uiState.tracks.getOrNull(uiState.currentIndex)
        }
    }

    // Load high-res ImageBitmap for both ambient blurred background and hero jacket
    var artBitmap by remember(activeTrack?.stableKey) {
        mutableStateOf<ImageBitmap?>(activeTrack?.let { ArtworkCache.peek(ArtworkCache.keyFor(it, true)) })
    }
    LaunchedEffect(activeTrack?.stableKey, activeTrack?.localCoverUri, activeTrack?.smbCoverPath) {
        val tr = activeTrack
        if (tr == null) {
            artBitmap = null
        } else {
            val key = ArtworkCache.keyFor(tr, true)
            artBitmap = ArtworkCache.peek(key) ?: ArtworkCache.load(context, tr, highRes = true)
        }
    }

    // Live lock-screen clock (HH:mm + M月d日 (E))
    var nowMillis by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            nowMillis = System.currentTimeMillis()
            delay(15_000L)
        }
    }
    val timeText = remember(nowMillis) {
        SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(nowMillis))
    }
    val dateText = remember(nowMillis) {
        if (AppLocale.isEnglish) {
            SimpleDateFormat("EEE, MMM d", Locale.ENGLISH).format(Date(nowMillis))
        } else {
            SimpleDateFormat("M月d日 (E)", Locale.JAPANESE).format(Date(nowMillis))
        }
    }

    val gold = Color(0xFFD6B36A)
    val goldBright = Color(0xFFEBD090)
    val textPrimary = Color(0xFFF6F7FA)
    val textSecondary = Color(0xFFBDC6D6)
    val textMuted = Color(0xFF8C97AB)

    val isFav = activeTrack != null && !uiState.upnpEnabled &&
        (activeTrack.stableKey in uiState.favoriteKeys || activeTrack.uri.toString() in uiState.favoriteKeys)

    var verticalSwipeAccum by remember { mutableFloatStateOf(0f) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF070A11))
            .pointerInput(Unit) {
                detectVerticalDragGestures(
                    onDragStart = { verticalSwipeAccum = 0f },
                    onDragEnd = {
                        if (verticalSwipeAccum < -130f) {
                            onDismiss()
                        }
                        verticalSwipeAccum = 0f
                    },
                    onDragCancel = { verticalSwipeAccum = 0f },
                    onVerticalDrag = { _, dragAmount ->
                        verticalSwipeAccum += dragAmount
                    }
                )
            }
    ) {
        // 1. Ambient Full-Bleed Blurred Jacket Backdrop
        val bgImg = artBitmap
        if (bgImg != null) {
            Image(
                bitmap = bgImg,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxSize()
                    .then(if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Modifier.blur(42.dp) else Modifier)
            )
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            colorStops = arrayOf(
                                0.0f to Color(0xB8060911),
                                0.45f to Color(0x9E080C16),
                                0.78f to Color(0xD8070B14),
                                1.0f to Color(0xF2060911)
                            )
                        )
                    )
            )
        } else {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            listOf(Color(0xFF101728), Color(0xFF090D16), Color(0xFF06080E))
                        )
                    )
            )
        }

        // 2. Foreground Content
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 24.dp, vertical = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Top bar: Clock + Date centered, Dismiss ✕ button at top-right
            Box(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.align(Alignment.Center),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        text = timeText,
                        color = textPrimary,
                        fontSize = 44.sp,
                        fontWeight = FontWeight.Light,
                        letterSpacing = 1.sp
                    )
                    Text(
                        text = dateText,
                        color = textSecondary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(Color(0x44000000))
                        .border(0.75.dp, Color(0x38FFFFFF), CircleShape)
                        .clickable { onDismiss() },
                    contentAlignment = Alignment.Center
                ) {
                    Text("✕", color = textSecondary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                }
            }

            Spacer(modifier = Modifier.weight(0.6f))

            // Hero Large Square Album Artwork (supports horizontal swipe to skip track)
            var horizAccum by remember { mutableFloatStateOf(0f) }
            Box(
                modifier = Modifier
                    .fillMaxWidth(0.82f)
                    .aspectRatio(1f)
                    .clip(RoundedCornerShape(20.dp))
                    .background(Color(0xFF121824))
                    .border(1.dp, Color(0x40D6B36A), RoundedCornerShape(20.dp))
                    .pointerInput(uiState.upnpEnabled) {
                        if (!uiState.upnpEnabled) {
                            detectHorizontalDragGestures(
                                onDragStart = { horizAccum = 0f },
                                onDragEnd = {
                                    if (horizAccum < -120f) {
                                        AudioPlaybackEngine.nextTrack()
                                    } else if (horizAccum > 120f) {
                                        AudioPlaybackEngine.prevTrack()
                                    }
                                    horizAccum = 0f
                                },
                                onDragCancel = { horizAccum = 0f },
                                onHorizontalDrag = { _, dragAmount -> horizAccum += dragAmount }
                            )
                        }
                    },
                contentAlignment = Alignment.Center
            ) {
                if (bgImg != null) {
                    Image(
                        bitmap = bgImg,
                        contentDescription = activeTrack?.album ?: "Album Art",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = "AC",
                            color = gold,
                            fontSize = 42.sp,
                            fontWeight = FontWeight.Light,
                            letterSpacing = 4.sp
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "AURALLIS CORE",
                            color = textMuted,
                            fontSize = 11.sp,
                            letterSpacing = 2.sp
                        )
                    }
                }
                if (uiState.currentTrackDsd || activeTrack?.isDsd == true) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .padding(10.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color(0xC8071D15))
                            .border(0.75.dp, Color(0xFF34D399), RoundedCornerShape(6.dp))
                            .padding(horizontal = 7.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = "DSD",
                            color = Color(0xFF34D399),
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                } else if (uiState.currentTrackHiRes) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .padding(10.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color(0xC80D111A))
                            .border(0.75.dp, gold, RoundedCornerShape(6.dp))
                            .padding(horizontal = 7.dp, vertical = 2.dp)
                    ) {
                        Text(
                            text = "Hi-Res",
                            color = goldBright,
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(22.dp))

            // Track Title & Artist / Album
            Text(
                text = activeTrack?.title ?: "Aurallis Core",
                color = textPrimary,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(5.dp))
            val subLine = listOfNotNull(
                activeTrack?.artist?.takeIf { it.isNotBlank() },
                activeTrack?.album?.takeIf { it.isNotBlank() }
            ).joinToString(" • ")
            if (subLine.isNotBlank()) {
                Text(
                    text = subLine,
                    color = textSecondary,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth()
                )
            }
            val fmtLine = listOfNotNull(
                uiState.compactInputInfo.takeIf { it.isNotBlank() },
                uiState.compactOutputInfo.takeIf { it.isNotBlank() }
            ).joinToString(" → ")
            if (fmtLine.isNotBlank()) {
                Spacer(modifier = Modifier.height(8.dp))
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color(0x40FFFFFF))
                        .border(0.5.dp, Color(0x33FFFFFF), RoundedCornerShape(12.dp))
                        .padding(horizontal = 10.dp, vertical = 3.dp)
                ) {
                    Text(
                        text = fmtLine,
                        color = textPrimary.copy(alpha = 0.9f),
                        fontSize = 10.5.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Spacer(modifier = Modifier.weight(0.5f))

            // Progress Seekbar
            val dur = uiState.durationSec.coerceAtLeast(0.0)
            var draggingPos by remember { mutableStateOf<Float?>(null) }
            val shownSec = draggingPos?.toDouble() ?: uiState.positionSec.coerceIn(0.0, dur.coerceAtLeast(1.0))

            Slider(
                value = if (dur > 0.5) shownSec.toFloat().coerceIn(0f, dur.toFloat()) else 0f,
                onValueChange = { draggingPos = it },
                onValueChangeFinished = {
                    draggingPos?.let { AudioPlaybackEngine.seekTo(it.toDouble()) }
                    draggingPos = null
                },
                valueRange = 0f..(dur.toFloat().coerceAtLeast(1f)),
                enabled = dur > 0.5 && !uiState.upnpEnabled,
                colors = SliderDefaults.colors(
                    thumbColor = goldBright,
                    activeTrackColor = gold,
                    inactiveTrackColor = Color(0x44FFFFFF)
                ),
                modifier = Modifier.fillMaxWidth()
            )
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .offset(y = (-6).dp),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = formatLockTime(shownSec),
                    color = textMuted,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace
                )
                Text(
                    text = formatLockTime(dur),
                    color = textMuted,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace
                )
            }

            Spacer(modifier = Modifier.height(8.dp))

            // Transport Row: Heart, Prev, Play/Pause, Next, Open App
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Favorite Heart
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(Color(0x28FFFFFF))
                        .clickable(enabled = activeTrack != null && !uiState.upnpEnabled) {
                            activeTrack?.let { AudioPlaybackEngine.toggleFavoriteTrack(it) }
                        },
                    contentAlignment = Alignment.Center
                ) {
                    LockHeartIcon(
                        filled = isFav,
                        color = if (isFav) goldBright else textSecondary,
                        modifier = Modifier.size(20.dp)
                    )
                }

                // Previous Track
                Box(
                    modifier = Modifier
                        .size(50.dp)
                        .clip(CircleShape)
                        .background(Color(0x30FFFFFF))
                        .clickable(enabled = !uiState.upnpEnabled) { AudioPlaybackEngine.prevTrack() },
                    contentAlignment = Alignment.Center
                ) {
                    LockSkipIcon(next = false, color = textPrimary, modifier = Modifier.size(22.dp))
                }

                // Play / Pause Hero Button
                Box(
                    modifier = Modifier
                        .size(68.dp)
                        .clip(CircleShape)
                        .background(gold)
                        .clickable { AudioPlaybackEngine.togglePlayPause() },
                    contentAlignment = Alignment.Center
                ) {
                    LockPlayPauseIcon(
                        paused = uiState.isPaused,
                        color = Color(0xFF0A0E17),
                        modifier = Modifier.size(28.dp)
                    )
                }

                // Next Track
                Box(
                    modifier = Modifier
                        .size(50.dp)
                        .clip(CircleShape)
                        .background(Color(0x30FFFFFF))
                        .clickable(enabled = !uiState.upnpEnabled) { AudioPlaybackEngine.nextTrack() },
                    contentAlignment = Alignment.Center
                ) {
                    LockSkipIcon(next = true, color = textPrimary, modifier = Modifier.size(22.dp))
                }

                // Open Aurallis Core App (requests unlock if locked)
                Box(
                    modifier = Modifier
                        .size(44.dp)
                        .clip(CircleShape)
                        .background(Color(0x28FFFFFF))
                        .clickable { onOpenApp() },
                    contentAlignment = Alignment.Center
                ) {
                    LockOpenAppIcon(color = textSecondary, modifier = Modifier.size(19.dp))
                }
            }

            Spacer(modifier = Modifier.height(18.dp))

            // Subtle bottom swipe-up hint
            Text(
                text = tr("⌃  上にスワイプしてロック画面に戻る", "⌃  Swipe up to return to lock screen"),
                color = textMuted.copy(alpha = 0.85f),
                fontSize = 11.sp,
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .clickable { onDismiss() }
                    .padding(horizontal = 12.dp, vertical = 4.dp)
            )
        }
    }
}

private fun formatLockTime(sec: Double): String {
    val s = sec.toLong().coerceAtLeast(0L)
    val m = s / 60L
    val r = s % 60L
    return String.format(Locale.US, "%d:%02d", m, r)
}

@Composable
private fun LockPlayPauseIcon(paused: Boolean, color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        if (paused) {
            val p = Path().apply {
                moveTo(w * 0.24f, h * 0.14f)
                lineTo(w * 0.84f, h * 0.50f)
                lineTo(w * 0.24f, h * 0.86f)
                close()
            }
            drawPath(p, color)
        } else {
            val barW = w * 0.22f
            drawRoundRect(
                color = color,
                topLeft = Offset(w * 0.20f, h * 0.16f),
                size = androidx.compose.ui.geometry.Size(barW, h * 0.68f),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(barW * 0.35f)
            )
            drawRoundRect(
                color = color,
                topLeft = Offset(w * 0.58f, h * 0.16f),
                size = androidx.compose.ui.geometry.Size(barW, h * 0.68f),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(barW * 0.35f)
            )
        }
    }
}

@Composable
private fun LockSkipIcon(next: Boolean, color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        if (next) {
            val p = Path().apply {
                moveTo(w * 0.18f, h * 0.18f)
                lineTo(w * 0.68f, h * 0.50f)
                lineTo(w * 0.18f, h * 0.82f)
                close()
            }
            drawPath(p, color)
            drawLine(color, Offset(w * 0.78f, h * 0.20f), Offset(w * 0.78f, h * 0.80f), strokeWidth = w * 0.12f, cap = StrokeCap.Round)
        } else {
            val p = Path().apply {
                moveTo(w * 0.82f, h * 0.18f)
                lineTo(w * 0.32f, h * 0.50f)
                lineTo(w * 0.82f, h * 0.82f)
                close()
            }
            drawPath(p, color)
            drawLine(color, Offset(w * 0.22f, h * 0.20f), Offset(w * 0.22f, h * 0.80f), strokeWidth = w * 0.12f, cap = StrokeCap.Round)
        }
    }
}

@Composable
private fun LockHeartIcon(filled: Boolean, color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val p = Path().apply {
            moveTo(w * 0.50f, h * 0.84f)
            cubicTo(w * 0.14f, h * 0.58f, w * 0.08f, h * 0.24f, w * 0.30f, h * 0.18f)
            cubicTo(w * 0.42f, h * 0.15f, w * 0.48f, h * 0.24f, w * 0.50f, h * 0.31f)
            cubicTo(w * 0.52f, h * 0.24f, w * 0.58f, h * 0.15f, w * 0.70f, h * 0.18f)
            cubicTo(w * 0.92f, h * 0.24f, w * 0.86f, h * 0.58f, w * 0.50f, h * 0.84f)
            close()
        }
        if (filled) {
            drawPath(p, color)
        } else {
            drawPath(p, color, style = Stroke(width = w * 0.09f, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}

@Composable
private fun LockOpenAppIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val sw = w * 0.10f
        val st = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
        val box = Path().apply {
            moveTo(w * 0.46f, h * 0.22f)
            lineTo(w * 0.20f, h * 0.22f)
            lineTo(w * 0.20f, h * 0.80f)
            lineTo(w * 0.78f, h * 0.80f)
            lineTo(w * 0.78f, h * 0.54f)
        }
        drawPath(box, color, style = st)
        drawLine(color, Offset(w * 0.46f, h * 0.54f), Offset(w * 0.82f, h * 0.18f), strokeWidth = sw, cap = StrokeCap.Round)
        val head = Path().apply {
            moveTo(w * 0.58f, h * 0.18f)
            lineTo(w * 0.82f, h * 0.18f)
            lineTo(w * 0.82f, h * 0.42f)
        }
        drawPath(head, color, style = st)
    }
}
