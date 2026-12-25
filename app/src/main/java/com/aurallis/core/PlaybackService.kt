package com.aurallis.core

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.core.app.NotificationCompat
import java.util.concurrent.Executors

class PlaybackService : Service() {
    companion object {
        const val CHANNEL_ID = "aurallis_playback"
        const val LOCKSCREEN_CHANNEL_ID = "aurallis_lockscreen"
        const val NOTIF_ID = 1001
        const val LOCKSCREEN_NOTIF_ID = 1002
        const val ACTION_UPDATE = "com.aurallis.core.ACTION_UPDATE"
        const val ACTION_PLAY_PAUSE = "com.aurallis.core.ACTION_PLAY_PAUSE"
        const val ACTION_NEXT = "com.aurallis.core.ACTION_NEXT"
        const val ACTION_PREV = "com.aurallis.core.ACTION_PREV"
        const val ACTION_STOP = "com.aurallis.core.ACTION_STOP"
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var mediaSession: MediaSessionCompat? = null
    private val artExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "AurallisNotifArt").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var lastArtUri: String? = null
    @Volatile private var lastArtBitmap: Bitmap? = null
    private var screenReceiverRegistered = false

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> maybeShowLockScreen(fromScreenOff = true)
                Intent.ACTION_SCREEN_ON -> {
                    val km = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
                    if (km == null || km.isKeyguardLocked) {
                        maybeShowLockScreen(fromScreenOff = false)
                    }
                }
                Intent.ACTION_USER_PRESENT -> dismissLockScreen()
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "AurallisCore::PlaybackLock").apply {
            setReferenceCounted(false)
        }
        // Register an active MediaSession so Android / ColorOS officially recognizes active media playback
        // even when bypassing AudioFlinger via Direct UAC2 usbfs, and enables media button controls!
        mediaSession = MediaSessionCompat(this, "AurallisCoreSession").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() {
                    if (AudioPlaybackEngine.uiState.value.isPaused || !AudioPlaybackEngine.uiState.value.isPlaying) {
                        AudioPlaybackEngine.togglePlayPause()
                    }
                }
                override fun onPause() {
                    if (AudioPlaybackEngine.uiState.value.isPlaying && !AudioPlaybackEngine.uiState.value.isPaused) {
                        AudioPlaybackEngine.togglePlayPause()
                    }
                }
                override fun onSkipToNext() { AudioPlaybackEngine.nextTrack() }
                override fun onSkipToPrevious() { AudioPlaybackEngine.prevTrack() }
                override fun onStop() {
                    AudioPlaybackEngine.stop()
                    stopSelf()
                }
                override fun onSeekTo(pos: Long) {
                    AudioPlaybackEngine.seekTo(pos / 1000.0)
                }
            })
            isActive = true
        }
        val screenFilter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(screenReceiver, screenFilter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(screenReceiver, screenFilter)
            }
            screenReceiverRegistered = true
        } catch (_: Throwable) {}
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        AudioPlaybackEngine.init(this)
        val initialSt = AudioPlaybackEngine.uiState.value
        val initialTrack = resolveActiveTrackForNotification(initialSt)
        val initialArt = resolveTrackArtwork(initialTrack)
        // Always satisfy Android's startForegroundService() contract IMMEDIATELY before any stopSelf(),
        // preventing ForegroundServiceDidNotStartInTimeException if playback fails right after launch!
        try {
            startForeground(NOTIF_ID, buildNotification(initialSt, initialTrack, initialArt))
        } catch (_: Throwable) {}

        when (intent?.action) {
            ACTION_PLAY_PAUSE -> AudioPlaybackEngine.togglePlayPause()
            ACTION_NEXT -> AudioPlaybackEngine.nextTrack()
            ACTION_PREV -> AudioPlaybackEngine.prevTrack()
            ACTION_STOP -> {
                dismissLockScreen()
                AudioPlaybackEngine.stop()
                mediaSession?.isActive = false
                if (wakeLock?.isHeld == true) wakeLock?.release()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
        }

        val st = AudioPlaybackEngine.uiState.value
        val activeTrack = resolveActiveTrackForNotification(st)
        val artBmp = resolveTrackArtwork(activeTrack)

        updateMediaSession(st, activeTrack, artBmp)
        if (st.isPlaying || st.upnpEnabled) {
            if (wakeLock?.isHeld == false) {
                try { wakeLock?.acquire(4 * 60 * 60 * 1000L) } catch (_: Throwable) {}
            }
            mediaSession?.isActive = st.isPlaying
            try {
                startForeground(NOTIF_ID, buildNotification(st, activeTrack, artBmp))
            } catch (_: Throwable) {}
        } else {
            dismissLockScreen()
            mediaSession?.isActive = false
            if (wakeLock?.isHeld == true) wakeLock?.release()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun resolveActiveTrackForNotification(st: PlaybackUiState): TrackItem? {
        if (st.upnpEnabled) {
            val u = st.upnpTrack ?: return null
            return TrackItem(
                uri = android.net.Uri.parse(u.artUrl ?: u.streamUrl),
                title = u.title,
                artist = u.artist,
                album = u.album
            )
        }
        return st.tracks.getOrNull(st.currentIndex)
    }

    private fun resolveTrackArtwork(track: TrackItem?): Bitmap? {
        if (track == null) return null
        val uriKey = track.uri.toString()
        if (uriKey == lastArtUri) return lastArtBitmap

        // Fast path: already cached in memory
        val cached = ArtworkCache.peekNotificationBitmap(track)
        if (cached != null) {
            lastArtUri = uriKey
            lastArtBitmap = cached
            return cached
        }

        // Async decode so onStartCommand / UI thread NEVER blocks
        lastArtUri = uriKey
        lastArtBitmap = null
        val appCtx = applicationContext
        artExecutor.execute {
            val bmp = try {
                ArtworkCache.loadNotificationBitmapBlocking(appCtx, track)
            } catch (_: Throwable) {
                null
            }
            if (bmp != null && lastArtUri == uriKey) {
                lastArtBitmap = bmp
                mainHandler.post {
                    val cur = AudioPlaybackEngine.uiState.value
                    val curTrack = resolveActiveTrackForNotification(cur)
                    if ((cur.isPlaying || cur.upnpEnabled) && curTrack?.uri?.toString() == uriKey) {
                        updateMediaSession(cur, curTrack, bmp)
                        try {
                            val nm = getSystemService(NotificationManager::class.java)
                            nm.notify(NOTIF_ID, buildNotification(cur, curTrack, bmp))
                        } catch (_: Throwable) {}
                    }
                }
            }
        }
        return null
    }

    private fun updateMediaSession(st: PlaybackUiState, track: TrackItem?, artBmp: Bitmap?) {
        val session = mediaSession ?: return
        val stateCode = when {
            !st.isPlaying -> PlaybackStateCompat.STATE_STOPPED
            st.isPaused -> PlaybackStateCompat.STATE_PAUSED
            else -> PlaybackStateCompat.STATE_PLAYING
        }
        val actions = PlaybackStateCompat.ACTION_PLAY or
            PlaybackStateCompat.ACTION_PAUSE or
            PlaybackStateCompat.ACTION_PLAY_PAUSE or
            PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
            PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS or
            PlaybackStateCompat.ACTION_STOP or
            PlaybackStateCompat.ACTION_SEEK_TO
        val posMs = (st.positionSec * 1000.0).toLong().coerceAtLeast(0L)
        val pbState = PlaybackStateCompat.Builder()
            .setActions(actions)
            .setState(stateCode, posMs, if (stateCode == PlaybackStateCompat.STATE_PLAYING) 1.0f else 0.0f)
            .build()
        session.setPlaybackState(pbState)

        if (track != null) {
            val metaBuilder = MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, track.title)
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, track.artist.ifBlank { st.outputInfo })
                .putString(MediaMetadataCompat.METADATA_KEY_ALBUM, track.album.ifBlank { "Aurallis Core" })
                .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, (st.durationSec * 1000.0).toLong().coerceAtLeast(0L))
            if (artBmp != null) {
                metaBuilder.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, artBmp)
                metaBuilder.putBitmap(MediaMetadataCompat.METADATA_KEY_ART, artBmp)
                metaBuilder.putBitmap(MediaMetadataCompat.METADATA_KEY_DISPLAY_ICON, artBmp)
            }
            session.setMetadata(metaBuilder.build())
        }
    }

    private fun buildNotification(st: PlaybackUiState, track: TrackItem?, artBmp: Bitmap?): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        fun actionPending(action: String, req: Int): PendingIntent {
            val i = Intent(this, PlaybackService::class.java).setAction(action)
            return PendingIntent.getService(
                this, req, i,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        }

        val playPauseLabel = if (st.isPaused) trBg("再生", "Play") else trBg("一時停止", "Pause")
        val playPauseIcon = if (st.isPaused) android.R.drawable.ic_media_play else android.R.drawable.ic_media_pause

        val mediaStyle = androidx.media.app.NotificationCompat.MediaStyle()
            .setShowActionsInCompactView(0, 1, 2)
        mediaSession?.sessionToken?.let { mediaStyle.setMediaSession(it) }

        val notifTitle = when {
            track != null -> track.title
            st.upnpEnabled -> trBg("UPnP レンダラー待機中", "UPnP Renderer Ready")
            else -> "Aurallis Core"
        }
        val notifText = when {
            track != null -> listOfNotNull(
                track.artist.takeIf { it.isNotBlank() },
                st.compactOutputInfo.takeIf { it.isNotBlank() } ?: st.outputInfo.takeIf { it != "-" }
            ).joinToString(" • ").ifBlank { st.inputInfo }
            st.upnpEnabled -> "${UpnpAvRenderer.FRIENDLY_NAME} • ${st.upnpEndpoint}"
            else -> st.inputInfo
        }
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(notifTitle)
            .setContentText(notifText)
            .setSubText(track?.album?.takeIf { it.isNotBlank() })
            .setContentIntent(openIntent)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setOngoing(!st.isPaused)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setSilent(true)
            .addAction(android.R.drawable.ic_media_previous, trBg("前へ", "Previous"), actionPending(ACTION_PREV, 1))
            .addAction(playPauseIcon, playPauseLabel, actionPending(ACTION_PLAY_PAUSE, 2))
            .addAction(android.R.drawable.ic_media_next, trBg("次へ", "Next"), actionPending(ACTION_NEXT, 3))
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, trBg("停止", "Stop"), actionPending(ACTION_STOP, 4))
            .setStyle(mediaStyle)
        if (artBmp != null) {
            builder.setLargeIcon(artBmp)
        }
        return builder.build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val ch = NotificationChannel(
                CHANNEL_ID,
                trBg("Aurallis Core 再生", "Aurallis Core Playback"),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = trBg("Aurallis Core 再生コントロール・ジャケット通知", "Aurallis Core playback controls and artwork")
                setShowBadge(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            nm.createNotificationChannel(ch)

            val lockCh = NotificationChannel(
                LOCKSCREEN_CHANNEL_ID,
                trBg("ロック画面ジャケット表示", "Lock Screen Artwork"),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = trBg("再生中のロック画面全画面ジャケット表示", "Full-screen album artwork overlay on lock screen")
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
                enableLights(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            nm.createNotificationChannel(lockCh)
        }
    }

    private fun maybeShowLockScreen(fromScreenOff: Boolean) {
        if (!AudioPlaybackEngine.settings.value.lockScreenArtEnabled) return
        val st = AudioPlaybackEngine.uiState.value
        if (!st.isPlaying || st.isPaused) return
        if (LockScreenActivity.isActive) return
        // When MainActivity was foreground, it handles the full-screen lock overlay natively via setShowWhenLocked(true)
        if (AudioPlaybackEngine.mainActivityLockScreenArmed) return
        if (!fromScreenOff) return

        val lockIntent = Intent(this, LockScreenActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION or
                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
            )
        }

        // Official Android 14+ background lock-screen delivery via USE_FULL_SCREEN_INTENT (never spams ungranted banners)
        try {
            val nm = getSystemService(NotificationManager::class.java)
            val canFsi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                nm.canUseFullScreenIntent()
            } else true
            if (canFsi) {
                val pi = PendingIntent.getActivity(
                    this, 2002, lockIntent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
                val track = resolveActiveTrackForNotification(st)
                val n = NotificationCompat.Builder(this, LOCKSCREEN_CHANNEL_ID)
                    .setSmallIcon(android.R.drawable.ic_media_play)
                    .setContentTitle(track?.title ?: "Aurallis Core")
                    .setContentText(track?.artist?.ifBlank { track.album } ?: trBg("再生中", "Playing"))
                    .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
                    .setPriority(NotificationCompat.PRIORITY_HIGH)
                    .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                    .setSilent(true)
                    .setAutoCancel(true)
                    .setFullScreenIntent(pi, true)
                    .build()
                nm.notify(LOCKSCREEN_NOTIF_ID, n)
            }
        } catch (_: Throwable) {}
    }

    private fun dismissLockScreen() {
        try {
            getSystemService(NotificationManager::class.java)?.cancel(LOCKSCREEN_NOTIF_ID)
        } catch (_: Throwable) {}
        try {
            sendBroadcast(Intent(LockScreenActivity.ACTION_DISMISS).setPackage(packageName))
        } catch (_: Throwable) {}
    }

    override fun onDestroy() {
        dismissLockScreen()
        if (screenReceiverRegistered) {
            try { unregisterReceiver(screenReceiver) } catch (_: Throwable) {}
            screenReceiverRegistered = false
        }
        try {
            mediaSession?.isActive = false
            mediaSession?.release()
        } catch (_: Throwable) {}
        mediaSession = null
        artExecutor.shutdownNow()
        if (wakeLock?.isHeld == true) wakeLock?.release()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
