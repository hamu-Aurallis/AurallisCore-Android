package com.aurallis.core

import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioMixerAttributes
import android.media.AudioTrack
import android.net.Uri
import android.os.Build
import android.os.PerformanceHintManager
import android.os.Process
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.random.Random

object AudioPlaybackEngine {
    private const val TAG = "AurallisEngine"

    private val _settings = MutableStateFlow(DspSettings())
    val settings: StateFlow<DspSettings> = _settings.asStateFlow()

    private val _uiState = MutableStateFlow(PlaybackUiState())
    val uiState: StateFlow<PlaybackUiState> = _uiState.asStateFlow()

    private val _telemetry = MutableStateFlow(SpectrumTelemetry())
    val telemetry: StateFlow<SpectrumTelemetry> = _telemetry.asStateFlow()

    private var appContext: Context? = null
    private var nativeHandle: Long = 0L
    private var playThread: Thread? = null
    private var telemetryThread: Thread? = null

    private val stopRequested = AtomicBoolean(false)
    private val activeSessionStop = AtomicReference(AtomicBoolean(false))
    private val pausedFlag = AtomicBoolean(false)
    private val appInForeground = AtomicBoolean(true)
    private val lockScreenVisible = AtomicBoolean(false)
    @Volatile var mainActivityLockScreenArmed: Boolean = false
    private val keepUsbOpenForSwitch = AtomicBoolean(false)
    private val pendingPipelineReopen = AtomicBoolean(false)
    private val pendingSeekSec = AtomicReference<Double?>(null)
    private val currentTrackPosSec = AtomicReference(0.0)
    private val parkedUsbOutput = AtomicReference<OpenedOutput?>(null)
    private val queuePolicyVersion = java.util.concurrent.atomic.AtomicLong(0L)
    private val handedOverPreload = AtomicReference<PreloadedTrack?>(null)
    @Volatile private var lastConnectedDacVidPid: String? = null
    @Volatile private var lastAutoPromptedUsbKey: String? = null
    @Volatile private var lastUsbNegotiationSummary: String? = null
    @Volatile private var activeUpnpTrack: UpnpTrackMetadata? = null
    private val playbackTelemLock = Any()
    private val recentPlaybackTelemetry = ArrayDeque<String>(64)
    @Volatile private var lastPlaybackTelemHeader: String = ""
    @Volatile private var lastActiveShaperOrder: Int = 0
    @Volatile private var currentTrackLoudness: TrackLoudnessInfo? = null
    @Volatile private var currentTrackIsStream: Boolean = false
    @Volatile private var currentTrackKeyForLoudness: String? = null
    private val hiResBackfillRunning = AtomicBoolean(false)
    private var activeSink: AudioSink? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    @Volatile private var pausedByTransientFocus = false
    @Volatile private var resetMetersFlag = false
    @Volatile private var activeQueueKeys: List<String> = emptyList()
    private val shuffleHistory = ArrayDeque<Int>()
    @Volatile private var undoAction: (() -> Unit)? = null
    private val undoTokenCounter = java.util.concurrent.atomic.AtomicLong(0L)
    private val sourceTracksCache = java.util.concurrent.ConcurrentHashMap<String, List<TrackItem>>()
    private const val MEDIA_STORE_SOURCE_ID = "__mediastore__"
    private const val PREF_LOCAL_FOLDERS_JSON = "local_folders_json_v1"
    private const val PREF_PRE_DSP_JSON = "pre_dsp_json_v1"

    private interface AudioSink {
        fun start()
        fun write(data: ByteArray, offset: Int, len: Int): Int
        fun pause()
        fun resume()
        fun flush()
        fun setBackgroundMode(background: Boolean) {}
        fun abortWrite() {}
        fun clearWriteAbort() {}
        fun drainToSilence(maxWaitMs: Int) {}
        fun isAlive(): Boolean = true
        fun consumeNeedFadeIn(): Boolean = false
        fun ioThreadTid(): Int = 0
        fun underruns(): Long = 0L
        fun getDiagnostics(out8: LongArray) { out8.fill(0L) }
        fun closeForSwitch() { close() }
        fun close()
    }

    private class AudioTrackSink(
        private val track: AudioTrack,
        private val onCloseCleanup: (() -> Unit)? = null,
        val isFiioDsd: Boolean = false,
        private val fiioSampleRate: Int = 0
    ) : AudioSink {
        private val isFloatPcm = !isFiioDsd && (track.audioFormat == AudioFormat.ENCODING_PCM_FLOAT)
        private var floatScratch = FloatArray(0)
        @Volatile private var aborted = false
        @Volatile private var fiioPreRolled = false

        fun routedDeviceSummary(): String = try {
            track.routedDevice?.let { d -> "id=${d.id}/type=${d.type}/${d.productName}" } ?: "none"
        } catch (_: Throwable) {
            "unknown"
        }

        fun writeFiioDsdSilence(durationMs: Int) {
            if (!isFiioDsd || fiioSampleRate <= 0) return
            val frames = ((fiioSampleRate.toLong() * durationMs.coerceIn(10, 200)) / 1000L).toInt().coerceAtLeast(256)
            val silence = ByteArray(frames * FiioDapSupport.BYTES_PER_FRAME) { FiioDapSupport.DSD_SILENCE_BYTE }
            var pos = 0
            val deadline = System.nanoTime() + 400_000_000L
            while (pos < silence.size && System.nanoTime() < deadline) {
                val n = try {
                    track.write(silence, pos, silence.size - pos, AudioTrack.WRITE_NON_BLOCKING)
                } catch (_: Throwable) {
                    break
                }
                if (n > 0) {
                    pos += n
                } else if (n < 0) {
                    break
                } else {
                    try { Thread.sleep(2) } catch (_: InterruptedException) { break }
                }
            }
        }

        override fun abortWrite() { aborted = true }
        override fun clearWriteAbort() { aborted = false }

        override fun start() {
            aborted = false
            if (isFiioDsd && !fiioPreRolled) {
                fiioPreRolled = true
                // Pre-roll ~40 ms of neutral 0x69 DSD silence before starting playback to prevent DAC relay pops
                writeFiioDsdSilence(40)
            }
            track.play()
        }

        override fun write(data: ByteArray, offset: Int, len: Int): Int {
            if (len <= 0) return 0
            if (isFloatPcm) {
                val floatCount = len / 4
                if (floatCount <= 0) return 0
                if (floatScratch.size < floatCount) {
                    floatScratch = FloatArray(floatCount)
                }
                ByteBuffer.wrap(data, offset, floatCount * 4)
                    .order(ByteOrder.nativeOrder())
                    .asFloatBuffer()
                    .get(floatScratch, 0, floatCount)
                var pos = 0
                var stallStartNs = 0L
                while (pos < floatCount && !aborted) {
                    val n = track.write(floatScratch, pos, floatCount - pos, AudioTrack.WRITE_NON_BLOCKING)
                    if (n > 0) {
                        pos += n
                        stallStartNs = 0L
                    } else if (n < 0) {
                        return n
                    } else {
                        if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                            try { track.play() } catch (_: Throwable) {}
                        }
                        val now = System.nanoTime()
                        if (stallStartNs == 0L) {
                            stallStartNs = now
                        } else if (now - stallStartNs > 1_500_000_000L) {
                            DiagnosticLogger.log("AUDIO", "AudioTrack Float32 write stalled >1.5s; triggering recovery")
                            return AudioTrack.ERROR_DEAD_OBJECT
                        }
                        try { Thread.sleep(2) } catch (_: InterruptedException) { break }
                    }
                }
                return pos * 4
            }

            var pos = 0
            var stallStartNs = 0L
            while (pos < len && !aborted) {
                val n = track.write(data, offset + pos, len - pos, AudioTrack.WRITE_NON_BLOCKING)
                if (n > 0) {
                    pos += n
                    stallStartNs = 0L
                } else if (n < 0) {
                    return n
                } else {
                    if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                        try { track.play() } catch (_: Throwable) {}
                    }
                    val now = System.nanoTime()
                    if (stallStartNs == 0L) {
                        stallStartNs = now
                    } else if (now - stallStartNs > 1_500_000_000L) {
                        DiagnosticLogger.log("AUDIO", "AudioTrack PCM write stalled >1.5s; triggering recovery")
                        return AudioTrack.ERROR_DEAD_OBJECT
                    }
                    try { Thread.sleep(2) } catch (_: InterruptedException) { break }
                }
            }
            return pos
        }
        override fun pause() { try { track.pause() } catch (_: Throwable) {} }
        override fun resume() {
            aborted = false
            try { track.play() } catch (_: Throwable) {}
        }
        override fun flush() { try { track.flush() } catch (_: Throwable) {} }
        override fun close() {
            aborted = true
            try { track.pause() } catch (_: Throwable) {}
            try { track.flush() } catch (_: Throwable) {}
            try { track.stop() } catch (_: Throwable) {}
            try { track.release() } catch (_: Throwable) {}
            try { onCloseCleanup?.invoke() } catch (_: Throwable) {}
        }
    }

    private class AAudioSink(private val handle: Long, private val bytesPerFrame: Int) : AudioSink {
        override fun start() { /* already started on open */ }
        override fun write(data: ByteArray, offset: Int, len: Int): Int =
            AurallisNative.nativeAAudioWrite(handle, data, offset, len, bytesPerFrame)
        override fun pause() { AurallisNative.nativeAAudioPause(handle) }
        override fun resume() { AurallisNative.nativeAAudioResume(handle) }
        override fun flush() { AurallisNative.nativeAAudioFlush(handle) }
        override fun close() { AurallisNative.nativeAAudioClose(handle) }
    }

    /**
     * Ultra-lightweight streaming silent AudioTrack (48kHz stereo 16-bit MODE_STREAM writing
     * bit-exact zero PCM at 1.0 volume, routed strictly to built-in speaker) kept active while
     * Direct USB (usbfs) is playing. Registers this UID as an active streaming media player inside
     * Android AudioFlinger so OEM freezers (e.g. ColorOS Hans) do not 2-second-freeze the process
     * during cold app launches.
     */
    private class AudioFlingerKeepAlive(ctx: Context) {
        private val appCtx = ctx.applicationContext
        private var track: AudioTrack? = null
        private var feedThread: Thread? = null
        private val running = AtomicBoolean(false)
        private val paused = AtomicBoolean(false)

        @Synchronized
        fun start() {
            if (running.get()) {
                paused.set(false)
                try { track?.play() } catch (_: Throwable) {}
                return
            }
            try {
                val sampleRate = 48000
                val minBuf = AudioTrack.getMinBufferSize(
                    sampleRate,
                    AudioFormat.CHANNEL_OUT_STEREO,
                    AudioFormat.ENCODING_PCM_16BIT
                ).coerceAtLeast(16384)
                val bufBytes = max(minBuf * 2, sampleRate * 4 / 2) // ~500 ms buffer
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
                val fmt = AudioFormat.Builder()
                    .setSampleRate(sampleRate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build()
                val t = AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(fmt)
                    .setBufferSizeInBytes(bufBytes)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
                if (t.state != AudioTrack.STATE_INITIALIZED) {
                    DiagnosticLogger.log("QOS", "AudioFlingerKeepAlive failed: AudioTrack uninitialized (state=${t.state})")
                    try { t.release() } catch (_: Throwable) {}
                    return
                }
                // Route strictly to built-in speaker so Bluetooth / USB routing is never disturbed
                var routedLabel = "default"
                try {
                    val am = appCtx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                    val spk = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                        .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    if (spk != null) {
                        t.setPreferredDevice(spk)
                        routedLabel = "speaker(id=${spk.id})"
                    }
                } catch (_: Throwable) {}
                t.setVolume(1.0f) // Bit-exact digital zeros -> -inf dBFS silence, non-muted to AudioService
                t.play()
                track = t
                paused.set(false)
                running.set(true)
                val th = Thread({
                    try { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) } catch (_: Throwable) {}
                    val zeros = ByteArray(sampleRate * 4 / 5) // 200 ms of pure digital zeros
                    while (running.get()) {
                        if (paused.get()) {
                            try { Thread.sleep(60) } catch (_: InterruptedException) { break }
                            continue
                        }
                        val cur = track ?: break
                        val n = try {
                            cur.write(zeros, 0, zeros.size, AudioTrack.WRITE_BLOCKING)
                        } catch (_: Throwable) {
                            break
                        }
                        if (n < 0) break
                    }
                }, "AurallisKeepAlive").apply {
                    isDaemon = true
                    start()
                }
                feedThread = th
                DiagnosticLogger.log("QOS", "AudioFlingerKeepAlive active: MODE_STREAM 48kHz stereo silent ($routedLabel)")
            } catch (t: Throwable) {
                DiagnosticLogger.log("QOS", "AudioFlingerKeepAlive exception: ${t.javaClass.simpleName}: ${t.message}")
                Log.w(TAG, "AudioFlingerKeepAlive start skipped: ${t.message}")
                release()
            }
        }

        @Synchronized
        fun pause() {
            if (!running.get()) return
            paused.set(true)
            try { track?.pause() } catch (_: Throwable) {}
        }

        @Synchronized
        fun resume() {
            if (!running.get()) {
                start()
                return
            }
            paused.set(false)
            try {
                track?.setVolume(1.0f)
                track?.play()
            } catch (_: Throwable) {
                release()
                start()
            }
        }

        @Synchronized
        fun release() {
            running.set(false)
            paused.set(false)
            val t = track
            track = null
            if (t != null) {
                try { t.pause() } catch (_: Throwable) {}
                try { t.flush() } catch (_: Throwable) {}
                try { t.stop() } catch (_: Throwable) {}
            }
            val th = feedThread
            feedThread = null
            if (th != null) {
                try { th.interrupt() } catch (_: Throwable) {}
                try { th.join(250) } catch (_: Throwable) {}
            }
            if (t != null) {
                try { t.release() } catch (_: Throwable) {}
            }
        }
    }

    private class DirectUsbSink(
        initialHandle: Long,
        private val conn: android.hardware.usb.UsbDeviceConnection,
        ctx: Context
    ) : AudioSink {
        private val rwLock = ReentrantReadWriteLock()
        @Volatile private var handle: Long = initialHandle
        private val keepAlive = AudioFlingerKeepAlive(ctx)

        override fun start() {
            keepAlive.start()
        }
        override fun write(data: ByteArray, offset: Int, len: Int): Int = rwLock.read {
            val h = handle
            if (h == 0L) -1 else AurallisNative.nativeUsbWrite(h, data, offset, len)
        }
        override fun pause() = rwLock.read {
            keepAlive.pause()
            val h = handle
            if (h != 0L) AurallisNative.nativeUsbSetPaused(h, true)
        }
        override fun resume() = rwLock.read {
            keepAlive.resume()
            val h = handle
            if (h != 0L) AurallisNative.nativeUsbSetPaused(h, false)
        }
        override fun flush() = rwLock.read {
            val h = handle
            if (h != 0L) AurallisNative.nativeUsbFlush(h)
        }
        override fun setBackgroundMode(background: Boolean) = rwLock.read {
            val h = handle
            if (h != 0L) AurallisNative.nativeUsbSetBackground(h, background)
        }
        override fun abortWrite() = rwLock.read {
            val h = handle
            if (h != 0L) AurallisNative.nativeUsbAbortWrite(h)
        }
        override fun clearWriteAbort() = rwLock.read {
            val h = handle
            if (h != 0L) AurallisNative.nativeUsbClearWriteAbort(h)
        }
        override fun drainToSilence(maxWaitMs: Int) = rwLock.read {
            val h = handle
            if (h != 0L) AurallisNative.nativeUsbDrainToSilence(h, maxWaitMs)
        }
        override fun isAlive(): Boolean = rwLock.read {
            val h = handle
            h != 0L && AurallisNative.nativeUsbIsOpen(h)
        }
        override fun consumeNeedFadeIn(): Boolean = rwLock.read {
            val h = handle
            h != 0L && AurallisNative.nativeUsbConsumeNeedFadeIn(h)
        }
        override fun ioThreadTid(): Int = rwLock.read {
            val h = handle
            if (h == 0L) 0 else AurallisNative.nativeUsbGetIoTid(h)
        }
        override fun underruns(): Long = rwLock.read {
            val h = handle
            if (h == 0L) 0L else AurallisNative.nativeUsbUnderruns(h)
        }
        override fun getDiagnostics(out8: LongArray) = rwLock.read {
            val h = handle
            if (h != 0L) AurallisNative.nativeUsbGetDiag(h, out8) else out8.fill(0L)
        }
        private fun closeInternal(reattachKernel: Boolean) {
            keepAlive.release()
            // Wake any blocked write() before acquiring writeLock
            rwLock.read {
                val h = handle
                if (h != 0L) AurallisNative.nativeUsbAbortWrite(h)
            }
            rwLock.write {
                val h = handle
                if (h == 0L) return
                handle = 0L
                AurallisNative.nativeUsbClose(h, reattachKernel)
                try { conn.close() } catch (_: Throwable) {}
            }
        }
        override fun closeForSwitch() {
            // Mode/rate switch inside Aurallis Core: keep kernel snd-usb-audio detached to avoid probe collision!
            closeInternal(reattachKernel = false)
        }
        override fun close() {
            // Full stop/release: unmute at Alt 0 and reattach kernel snd-usb-audio for other Android apps!
            closeInternal(reattachKernel = true)
        }
    }

    @Synchronized
    fun init(context: Context) {
        if (appContext == null) {
            appContext = context.applicationContext
            loadPersistedSettings(appContext!!)
            resetPlaybackSubsystemIfUpdated(appContext!!)
            nativeHandle = AurallisNative.nativeCreate()
            val cur = _settings.value
            AurallisNative.nativeSetMaxVolume(nativeHandle, cur.maxVolumeDb)
            AurallisNative.nativeSetVolume(nativeHandle, cur.volumeDb.coerceAtMost(cur.maxVolumeDb), cur.muted)
            pushLiveAmp(cur.organic)
            pushLivePreDsp(cur.preDsp)
            val fiioCaps = FiioDapSupport.detect()
            _uiState.update {
                it.copy(fiioDapCapabilities = fiioCaps)
            }
            if (fiioCaps.isFiioPlayer) {
                DiagnosticLogger.log(
                    "FIIO",
                    "Detected FiiO DAP: dsdNative=${fiioCaps.dsdNativeSupported} maxDsd=${fiioCaps.maxDsdRate} maxPcm=${fiioCaps.maxPcmSampleRate} fmt=${fiioCaps.audioTrackDsdFormat}"
                )
            }
            UsbAudioManager.register(appContext!!) { refreshUsbState() }
            refreshUsbState()
            startTelemetryLoop()
            autoLoadSavedLibrary(appContext!!)
        } else {
            refreshUsbState()
        }
    }

    /**
     * Resets stale Android AudioFlinger mixer attributes, AudioFocus, PlaybackService,
     * and runtime playback flags once after an APK upgrade so built-in speaker / USB playback
     * starts cleanly without requiring a manual app restart.
     */
    private fun resetPlaybackSubsystemIfUpdated(ctx: Context) {
        val currentVersionCode = try {
            val pi = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ctx.packageManager.getPackageInfo(
                    ctx.packageName,
                    android.content.pm.PackageManager.PackageInfoFlags.of(0)
                )
            } else {
                @Suppress("DEPRECATION")
                ctx.packageManager.getPackageInfo(ctx.packageName, 0)
            }
            pi.longVersionCode
        } catch (_: Throwable) {
            -1L
        }
        val prefs = ctx.getSharedPreferences("aurallis_prefs", Context.MODE_PRIVATE)
        val lastVer = prefs.getLong("last_initialized_version_code", -1L)
        if (currentVersionCode <= 0L || lastVer == currentVersionCode) return

        prefs.edit().putLong("last_initialized_version_code", currentVersionCode).apply()
        DiagnosticLogger.log("AUDIO", "App version updated ($lastVer -> $currentVersionCode): resetting playback subsystem")

        try { ctx.stopService(Intent(ctx, PlaybackService::class.java)) } catch (_: Throwable) {}
        try { parkedUsbOutput.getAndSet(null)?.sink?.close() } catch (_: Throwable) {}
        try { activeSink?.close() } catch (_: Throwable) {}
        activeSink = null
        stopRequested.set(false)
        pausedFlag.set(false)
        pausedByTransientFocus = false
        pendingSeekSec.set(null)
        currentTrackPosSec.set(0.0)
        resetMetersFlag = true
        _telemetry.value = SpectrumTelemetry()
        try { abandonAudioFocus(ctx) } catch (_: Throwable) {}

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
                for (dev in am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) {
                    try { am.clearPreferredMixerAttributes(attrs, dev) } catch (_: Throwable) {}
                }
            } catch (_: Throwable) {}
        }
    }

    private fun loadPersistedSettings(ctx: Context) {
        PlaybackHistoryStore.init(ctx)
        val prefs = ctx.getSharedPreferences("aurallis_prefs", Context.MODE_PRIVATE)
        val maxVol = prefs.getFloat("maxVolumeDb", -3.0f).toDouble().coerceIn(-40.0, 0.0)
        val vol = prefs.getFloat("volumeDb", -6.0f).toDouble().coerceIn(-99.0, maxVol)
        val outModeId = prefs.getInt("outputMode", OutputMode.PCM.id)
        val outMode = OutputMode.entries.firstOrNull { it.id == outModeId } ?: OutputMode.PCM
        val rateMult = prefs.getInt("targetRateMult", TargetRateMode.X4.mult)
        val rateMode = TargetRateMode.entries.firstOrNull { it.mult == rateMult } ?: TargetRateMode.X4
        val dsdFamCode = prefs.getInt("dsdBaseFamily", DsdBaseFamily.AUTO.code)
        val dsdBaseFamily = DsdBaseFamily.entries.firstOrNull { it.code == dsdFamCode } ?: DsdBaseFamily.AUTO
        val filter = prefs.getString("filterName", "aura-dpss-gauss-medium") ?: "aura-dpss-gauss-medium"
        val mod = prefs.getString("modulatorName", "sdm7-balanced") ?: "sdm7-balanced"
        val shaper = prefs.getString("pcmShaperName", "shaper-5") ?: "shaper-5"
        val safeHr = prefs.getBoolean("safeHeadroom", true)
        val directUsb = prefs.getBoolean("useDirectUsbDriver", true)
        val firstSafetyEn = prefs.getBoolean("firstConnectSafetyVolumeEnabled", true)
        val firstSafetyDb = prefs.getFloat("firstConnectSafetyVolumeDb", -40.0f).toDouble().coerceIn(-60.0, -10.0)
        val autoRequestUsbPerm = prefs.getBoolean("autoRequestUsbPermission", true)
        val gaplessEnabled = prefs.getBoolean("gaplessPlaybackEnabled", true)
        val appLanguage = AppLanguage.fromCode(prefs.getString("appLanguage", AppLanguage.SYSTEM.code))
        AppLocale.apply(appLanguage)
        // One-shot v1.2.1 migration: default left-edge drawer swipe to ON while preserving subsequent user choice
        val drawerSwipe = if (!prefs.getBoolean("drawer_swipe_v121_migrated", false)) {
            prefs.edit()
                .putBoolean("drawerSwipeEnabled", true)
                .putBoolean("drawer_swipe_v121_migrated", true)
                .apply()
            true
        } else {
            prefs.getBoolean("drawerSwipeEnabled", true)
        }
        val albumCols = prefs.getInt("albumGridColumns", 2).coerceIn(2, 6)
        // One-shot v1.2.0 migration: default to Light Mode for both fresh installs and upgrades from v1.1.x,
        // while preserving any subsequent user choice!
        val lightMode = if (!prefs.getBoolean("light_mode_v120_migrated", false)) {
            prefs.edit()
                .putBoolean("lightMode", true)
                .putBoolean("light_mode_v120_migrated", true)
                .apply()
            true
        } else {
            prefs.getBoolean("lightMode", true)
        }
        // One-shot v1.2.1 migration: default lock screen artwork overlay to OFF while preserving subsequent user choice
        val lockScreenArt = if (!prefs.getBoolean("lock_screen_art_off_v121_migrated", false)) {
            prefs.edit()
                .putBoolean("lockScreenArtEnabled", false)
                .putBoolean("lock_screen_art_off_v121_migrated", true)
                .apply()
            false
        } else {
            prefs.getBoolean("lockScreenArtEnabled", false)
        }
        val orgEn = prefs.getBoolean("orgEnabled", false)
        val orgTopoId = prefs.getString("orgTopo", OrganicTopology.WARM.id) ?: OrganicTopology.WARM.id
        val orgTopo = OrganicTopology.entries.firstOrNull { it.id == orgTopoId } ?: OrganicTopology.WARM
        val orgDrive = prefs.getFloat("orgDrive", orgTopo.recDrive.toFloat()).toDouble()
        val orgIron = prefs.getFloat("orgIron", orgTopo.recIron.toFloat()).toDouble()
        val orgHarm = prefs.getFloat("orgHarm", orgTopo.recHarmonic.toFloat()).toDouble()
        val orgVoicing = prefs.getBoolean("orgVoicing", true)
        val folderLabel = prefs.getString("savedFolderLabel", null)
        val repeatId = prefs.getInt("repeatMode", RepeatMode.OFF.id)
        val repeatMode = RepeatMode.entries.firstOrNull { it.id == repeatId } ?: RepeatMode.OFF
        val shuffleEnabled = prefs.getBoolean("shuffleEnabled", false)
        val playlists = loadPlaylistsFromPrefs(prefs)
        val favKeys = playlists.firstOrNull { it.isFavorites }?.trackKeys?.toSet() ?: emptySet()
        val smbServers = SmbClientManager.loadSavedServers(ctx)
        val localFolders = loadLocalFoldersWithMigration(ctx, prefs)
        val mediaStoreEnabled = prefs.getBoolean(
            "mediaStoreEnabled",
            prefs.getString("activeLibraryMode", "folder") == "mediastore"
        )
        val preDsp = loadPreDspFromPrefs(prefs)
        val activeSmbId = smbServers.firstOrNull { it.enabled }?.id

        _settings.value = DspSettings(
            outputMode = outMode,
            targetRateMode = rateMode,
            dsdBaseFamily = dsdBaseFamily,
            filterName = filter,
            modulatorName = mod,
            pcmShaperName = shaper,
            volumeDb = vol,
            maxVolumeDb = maxVol,
            muted = false,
            safeHeadroom = safeHr,
            useDirectUsbDriver = directUsb,
            firstConnectSafetyVolumeEnabled = firstSafetyEn,
            firstConnectSafetyVolumeDb = firstSafetyDb,
            autoRequestUsbPermission = autoRequestUsbPerm,
            gaplessPlaybackEnabled = gaplessEnabled,
            appLanguage = appLanguage,
            drawerSwipeEnabled = drawerSwipe,
            albumGridColumns = albumCols,
            lightMode = lightMode,
            lockScreenArtEnabled = lockScreenArt,
            organic = OrganicSettings(orgEn, orgTopo, orgDrive, orgIron, orgHarm, orgVoicing),
            preDsp = preDsp
        )
        _uiState.update {
            it.copy(
                savedFolderLabel = folderLabel,
                repeatMode = repeatMode,
                shuffleEnabled = shuffleEnabled,
                playlists = playlists,
                favoriteKeys = favKeys,
                localFolders = localFolders,
                mediaStoreEnabled = mediaStoreEnabled,
                smbServers = smbServers,
                activeSmbServerId = activeSmbId
            )
        }
    }

    private fun loadLocalFoldersWithMigration(
        ctx: Context,
        prefs: android.content.SharedPreferences
    ): List<LocalFolderConfig> {
        val result = mutableListOf<LocalFolderConfig>()
        val raw = prefs.getString(PREF_LOCAL_FOLDERS_JSON, null)
        var hadExplicitList = false
        if (!raw.isNullOrBlank()) {
            hadExplicitList = true
            try {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    val id = o.optString("id", "").ifBlank { "dir_" + UUID.randomUUID().toString().take(8) }
                    val uri = o.optString("uri", "")
                    if (uri.isBlank()) continue
                    val label = o.optString("label", "").ifBlank { "音楽フォルダ" }
                    val enabled = o.optBoolean("enabled", true)
                    if (result.none { it.uriString == uri }) {
                        result.add(LocalFolderConfig(id = id, uriString = uri, label = label, enabled = enabled))
                    }
                }
            } catch (_: Throwable) {}
        }

        // Migrate legacy single savedFolderUri (v0.9.1 and earlier) on upgrade
        if (!hadExplicitList) {
            val legacyUri = prefs.getString("savedFolderUri", null)
            val legacyLabel = prefs.getString("savedFolderLabel", null)?.removePrefix("NAS: ")?.takeIf { it.isNotBlank() }
            val legacyMode = prefs.getString("activeLibraryMode", "folder")
            if (!legacyUri.isNullOrBlank() && result.none { it.uriString == legacyUri }) {
                val label = legacyLabel ?: runCatching {
                    DocumentFile.fromTreeUri(ctx, Uri.parse(legacyUri))?.name
                }.getOrNull() ?: "音楽フォルダ"
                result.add(
                    LocalFolderConfig(
                        id = "dir_" + UUID.randomUUID().toString().take(8),
                        uriString = legacyUri,
                        label = label,
                        enabled = (legacyMode == "folder")
                    )
                )
            }
            // Recover persisted SAF folder permissions automatically after update if prefs were empty
            val persisted = try {
                ctx.contentResolver.persistedUriPermissions.filter {
                    it.isReadPermission && it.uri.toString().contains("/tree/")
                }
            } catch (_: Throwable) {
                emptyList()
            }
            for (perm in persisted) {
                val uStr = perm.uri.toString()
                if (result.none { it.uriString == uStr }) {
                    val name = runCatching { DocumentFile.fromTreeUri(ctx, perm.uri)?.name }.getOrNull() ?: "音楽フォルダ"
                    result.add(
                        LocalFolderConfig(
                            id = "dir_" + UUID.randomUUID().toString().take(8),
                            uriString = uStr,
                            label = name,
                            enabled = (legacyMode != "smb" && legacyMode != "mediastore")
                        )
                    )
                }
            }
            if (result.isNotEmpty()) {
                persistLocalFolders(ctx, result)
            }
        }
        return result
    }

    private fun persistLocalFolders(ctx: Context, folders: List<LocalFolderConfig>) {
        try {
            val arr = JSONArray()
            for (f in folders) {
                val o = JSONObject()
                o.put("id", f.id)
                o.put("uri", f.uriString)
                o.put("label", f.label)
                o.put("enabled", f.enabled)
                arr.put(o)
            }
            ctx.getSharedPreferences("aurallis_prefs", Context.MODE_PRIVATE).edit()
                .putString(PREF_LOCAL_FOLDERS_JSON, arr.toString())
                .commit()
        } catch (_: Throwable) {}
    }

    private fun loadPreDspFromPrefs(prefs: android.content.SharedPreferences): PreDspSettings {
        val raw = prefs.getString(PREF_PRE_DSP_JSON, null) ?: return PreDspSettings()
        return try {
            val o = JSONObject(raw)
            val curve = PeqCurve.fromJson(o)
            val normEnabled = o.optBoolean("loudnessNormEnabled", false)
            var targetLufs = o.optDouble("loudnessNormTargetLufs", -16.0).coerceIn(-23.0, -10.0)
            if (!prefs.getBoolean("loudness_norm_v121_default_migrated", false)) {
                prefs.edit().putBoolean("loudness_norm_v121_default_migrated", true).apply()
                if (!normEnabled && kotlin.math.abs(targetLufs - (-14.0)) < 0.01) {
                    targetLufs = -16.0
                }
            }
            PreDspSettings(
                peqEnabled = o.optBoolean("peqEnabled", false),
                peqPreampDb = curve.preampDb,
                bands = curve.bands,
                crossfeedMode = o.optInt("crossfeedMode", 1).coerceIn(0, 1),
                crossfeedLevel = o.optInt("crossfeedLevel", 0).coerceIn(0, 10),
                loudnessEnabled = o.optBoolean("loudnessEnabled", false),
                loudnessBassDb = o.optDouble("loudnessBassDb", 6.0).coerceIn(0.0, 10.0),
                loudnessTrebleDb = o.optDouble("loudnessTrebleDb", 4.0).coerceIn(0.0, 10.0),
                loudnessVolRefDb = o.optDouble("loudnessVolRefDb", -5.0).coerceIn(-60.0, 0.0),
                loudnessNormEnabled = normEnabled,
                loudnessNormMode = if (o.optInt("loudnessNormMode", 0) == 1) LoudnessNormMode.DYNAMIC else LoudnessNormMode.TRACK,
                loudnessNormTargetLufs = targetLufs,
                nosSincComp = o.optBoolean("nosSincComp", false),
                balanceDb = o.optDouble("balanceDb", 0.0).coerceIn(-6.0, 6.0),
                invertPolarity = o.optBoolean("invertPolarity", false)
            )
        } catch (_: Throwable) {
            PreDspSettings()
        }
    }

    private fun savePreDsp(p: PreDspSettings) {
        val ctx = appContext ?: return
        try {
            val o = PeqCurve(p.peqPreampDb, p.bands).toJson()
            o.put("peqEnabled", p.peqEnabled)
            o.put("crossfeedMode", p.crossfeedMode)
            o.put("crossfeedLevel", p.crossfeedLevel)
            o.put("loudnessEnabled", p.loudnessEnabled)
            o.put("loudnessBassDb", p.loudnessBassDb)
            o.put("loudnessTrebleDb", p.loudnessTrebleDb)
            o.put("loudnessVolRefDb", p.loudnessVolRefDb)
            o.put("loudnessNormEnabled", p.loudnessNormEnabled)
            o.put("loudnessNormMode", p.loudnessNormMode.code)
            o.put("loudnessNormTargetLufs", p.loudnessNormTargetLufs)
            o.put("nosSincComp", p.nosSincComp)
            o.put("balanceDb", p.balanceDb)
            o.put("invertPolarity", p.invertPolarity)
            ctx.getSharedPreferences("aurallis_prefs", Context.MODE_PRIVATE).edit()
                .putString(PREF_PRE_DSP_JSON, o.toString())
                .apply()
        } catch (_: Throwable) {}
    }

    private fun loadPlaylistsFromPrefs(prefs: android.content.SharedPreferences): List<UserPlaylist> {
        val raw = prefs.getString("playlists_json", null)
        val result = mutableListOf<UserPlaylist>()
        if (!raw.isNullOrBlank()) {
            try {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val id = obj.optString("id", "")
                    val name = obj.optString("name", "")
                    val isFav = obj.optBoolean("isFav", id == FAVORITES_PLAYLIST_ID)
                    if (id.isBlank() || name.isBlank()) continue
                    val keysArr = obj.optJSONArray("keys")
                    val keys = mutableListOf<String>()
                    if (keysArr != null) {
                        for (k in 0 until keysArr.length()) {
                            val s = keysArr.optString(k, "")
                            if (s.isNotBlank()) keys.add(s)
                        }
                    }
                    val linkedUri = obj.optString("m3uUri", "").ifBlank { null }
                    result.add(
                        UserPlaylist(
                            id = id,
                            name = if (isFav) "お気に入り" else name,
                            trackKeys = keys,
                            isFavorites = isFav,
                            linkedM3uUri = linkedUri
                        )
                    )
                }
            } catch (_: Throwable) {}
        }
        val fav = result.firstOrNull { it.isFavorites || it.id == FAVORITES_PLAYLIST_ID }
            ?: UserPlaylist(FAVORITES_PLAYLIST_ID, "お気に入り", emptyList(), isFavorites = true)
        val others = result.filterNot { it.isFavorites || it.id == FAVORITES_PLAYLIST_ID }
        return listOf(fav.copy(id = FAVORITES_PLAYLIST_ID, name = "お気に入り", isFavorites = true)) + others
    }

    private fun persistPlaylists(playlists: List<UserPlaylist>) {
        val ctx = appContext ?: return
        try {
            val arr = JSONArray()
            for (pl in playlists) {
                val obj = JSONObject()
                obj.put("id", pl.id)
                obj.put("name", pl.name)
                obj.put("isFav", pl.isFavorites)
                if (!pl.linkedM3uUri.isNullOrBlank()) {
                    obj.put("m3uUri", pl.linkedM3uUri)
                }
                val keys = JSONArray()
                for (k in pl.trackKeys) keys.put(k)
                obj.put("keys", keys)
                arr.put(obj)
            }
            ctx.getSharedPreferences("aurallis_prefs", Context.MODE_PRIVATE).edit()
                .putString("playlists_json", arr.toString())
                .apply()
        } catch (_: Throwable) {}
    }

    private fun updatePlaylistsState(next: List<UserPlaylist>) {
        val fav = next.firstOrNull { it.isFavorites || it.id == FAVORITES_PLAYLIST_ID }
            ?: UserPlaylist(FAVORITES_PLAYLIST_ID, "お気に入り", emptyList(), isFavorites = true)
        val normalized = listOf(fav.copy(id = FAVORITES_PLAYLIST_ID, name = "お気に入り", isFavorites = true)) +
            next.filterNot { it.isFavorites || it.id == FAVORITES_PLAYLIST_ID }
        val favKeys = normalized.first().trackKeys.toSet()
        _uiState.update { it.copy(playlists = normalized, favoriteKeys = favKeys) }
        persistPlaylists(normalized)
    }

    private fun showUndoBanner(message: String, onUndo: () -> Unit) {
        val tok = undoTokenCounter.incrementAndGet()
        undoAction = onUndo
        _uiState.update { it.copy(undoBanner = UndoBannerState(message, tok)) }
        Thread({
            try {
                Thread.sleep(4500)
                if (undoTokenCounter.get() == tok) {
                    undoAction = null
                    _uiState.update { st ->
                        if (st.undoBanner?.token == tok) st.copy(undoBanner = null) else st
                    }
                }
            } catch (_: InterruptedException) {}
        }, "AurallisUndoTimer").apply {
            isDaemon = true
            start()
        }
    }

    fun undoLastAction() {
        val act = undoAction
        undoAction = null
        undoTokenCounter.incrementAndGet()
        _uiState.update { it.copy(undoBanner = null) }
        act?.invoke()
    }

    fun dismissUndoBanner() {
        undoAction = null
        undoTokenCounter.incrementAndGet()
        _uiState.update { it.copy(undoBanner = null) }
    }

    fun isFavoriteTrack(track: TrackItem): Boolean {
        val favs = _uiState.value.favoriteKeys
        return track.stableKey in favs || track.uri.toString() in favs
    }

    fun isFavoriteAlbum(album: AlbumGroup, tracks: List<TrackItem>): Boolean {
        if (album.trackIndices.isEmpty()) return false
        val favs = _uiState.value.favoriteKeys
        return album.trackIndices.all { idx ->
            val t = tracks.getOrNull(idx) ?: return@all false
            t.stableKey in favs || t.uri.toString() in favs
        }
    }

    fun resolveTrackIndex(trackKey: String, tracks: List<TrackItem> = _uiState.value.tracks): Int {
        val exact = tracks.indexOfFirst { it.stableKey == trackKey || it.uri.toString() == trackKey }
        if (exact >= 0) return exact
        val suffix = trackKey.substringAfterLast('/')
        if (suffix.isNotBlank()) {
            return tracks.indexOfFirst { it.fileName == suffix }
        }
        return -1
    }

    fun toggleFavoriteTrack(track: TrackItem) {
        val current = _uiState.value.playlists
        val fav = current.firstOrNull { it.isFavorites } ?: return
        val key = track.stableKey
        val uriKey = track.uri.toString()
        val prevKeys = fav.trackKeys
        val existingIdx = prevKeys.indexOfFirst { it == key || it == uriKey }
        if (existingIdx >= 0) {
            val nextKeys = prevKeys.filterNot { it == key || it == uriKey }
            val nextPlaylists = current.map { if (it.isFavorites) it.copy(trackKeys = nextKeys) else it }
            updatePlaylistsState(nextPlaylists)
            showUndoBanner(trBg("「${track.title}」をお気に入りから削除しました", "Removed \"${track.title}\" from Favorites")) {
                val curNow = _uiState.value.playlists
                val restored = curNow.map { pl ->
                    if (pl.isFavorites) {
                        val list = pl.trackKeys.toMutableList()
                        if (key !in list) list.add(existingIdx.coerceIn(0, list.size), key)
                        pl.copy(trackKeys = list)
                    } else pl
                }
                updatePlaylistsState(restored)
            }
        } else {
            // Newest favorite is added at top (index 0)!
            val nextKeys = listOf(key) + prevKeys
            val nextPlaylists = current.map { if (it.isFavorites) it.copy(trackKeys = nextKeys) else it }
            updatePlaylistsState(nextPlaylists)
        }
    }

    fun toggleFavoriteAlbum(album: AlbumGroup) {
        val tracks = _uiState.value.tracks
        val albumTracks = album.trackIndices.mapNotNull { tracks.getOrNull(it) }
        if (albumTracks.isEmpty()) return
        val current = _uiState.value.playlists
        val fav = current.firstOrNull { it.isFavorites } ?: return
        val prevKeys = fav.trackKeys
        val albumKeySet = albumTracks.flatMap { listOf(it.stableKey, it.uri.toString()) }.toSet()
        val allFav = albumTracks.all { it.stableKey in prevKeys || it.uri.toString() in prevKeys }
        if (allFav) {
            val nextKeys = prevKeys.filterNot { it in albumKeySet }
            updatePlaylistsState(current.map { if (it.isFavorites) it.copy(trackKeys = nextKeys) else it })
            showUndoBanner(trBg("「${album.name}」をお気に入りから削除しました", "Removed \"${album.name}\" from Favorites")) {
                val curNow = _uiState.value.playlists
                updatePlaylistsState(curNow.map { if (it.isFavorites) it.copy(trackKeys = prevKeys) else it })
            }
        } else {
            // Prepend missing album tracks at top in track order
            val toAdd = albumTracks.map { it.stableKey }.filter { it !in prevKeys }
            val nextKeys = toAdd + prevKeys
            updatePlaylistsState(current.map { if (it.isFavorites) it.copy(trackKeys = nextKeys) else it })
        }
    }

    fun createPlaylist(name: String, initialTracks: List<TrackItem> = emptyList()): String {
        val clean = name.trim().ifBlank { "新規プレイリスト" }
        val id = "pl_" + UUID.randomUUID().toString().take(8)
        val keys = initialTracks.map { it.stableKey }.distinct()
        val next = _uiState.value.playlists + UserPlaylist(id = id, name = clean, trackKeys = keys, isFavorites = false)
        updatePlaylistsState(next)
        return id
    }

    fun renamePlaylist(playlistId: String, newName: String) {
        if (playlistId == FAVORITES_PLAYLIST_ID) return
        val clean = newName.trim()
        if (clean.isBlank()) return
        updatePlaylistsState(_uiState.value.playlists.map {
            if (it.id == playlistId && !it.isFavorites) it.copy(name = clean) else it
        })
    }

    fun deletePlaylist(playlistId: String) {
        if (playlistId == FAVORITES_PLAYLIST_ID) return
        updatePlaylistsState(_uiState.value.playlists.filterNot { it.id == playlistId && !it.isFavorites })
    }

    fun addTracksToPlaylist(playlistId: String, tracksToAdd: List<TrackItem>) {
        if (tracksToAdd.isEmpty()) return
        val newKeys = tracksToAdd.map { it.stableKey }.distinct()
        val next = _uiState.value.playlists.map { pl ->
            if (pl.id != playlistId) pl
            else if (pl.isFavorites) {
                val add = newKeys.filter { it !in pl.trackKeys }
                pl.copy(trackKeys = add + pl.trackKeys) // Favorites: newest at top
            } else {
                val add = newKeys.filter { it !in pl.trackKeys }
                pl.copy(trackKeys = pl.trackKeys + add)
            }
        }
        updatePlaylistsState(next)
    }

    fun removeTrackFromPlaylist(playlistId: String, trackKey: String) {
        val current = _uiState.value.playlists
        val pl = current.firstOrNull { it.id == playlistId } ?: return
        val idx = pl.trackKeys.indexOf(trackKey)
        if (idx < 0) return
        val nextKeys = pl.trackKeys.filterNot { it == trackKey }
        updatePlaylistsState(current.map { if (it.id == playlistId) it.copy(trackKeys = nextKeys) else it })
        if (pl.isFavorites) {
            val tIdx = resolveTrackIndex(trackKey)
            val label = _uiState.value.tracks.getOrNull(tIdx)?.title ?: trackKey.substringAfterLast('/')
            showUndoBanner(trBg("「$label」をお気に入りから削除しました", "Removed \"$label\" from Favorites")) {
                val curNow = _uiState.value.playlists
                updatePlaylistsState(curNow.map { item ->
                    if (item.id == playlistId) {
                        val list = item.trackKeys.toMutableList()
                        if (trackKey !in list) list.add(idx.coerceIn(0, list.size), trackKey)
                        item.copy(trackKeys = list)
                    } else item
                })
            }
        }
    }

    fun moveTrackInPlaylist(playlistId: String, fromIndex: Int, toIndex: Int) {
        val next = _uiState.value.playlists.map { pl ->
            if (pl.id != playlistId) pl
            else if (fromIndex !in pl.trackKeys.indices || toIndex !in pl.trackKeys.indices || fromIndex == toIndex) pl
            else {
                val list = pl.trackKeys.toMutableList()
                val item = list.removeAt(fromIndex)
                list.add(toIndex, item)
                pl.copy(trackKeys = list)
            }
        }
        updatePlaylistsState(next)
    }

    fun movePlaylistOrder(playlistId: String, delta: Int) {
        val list = _uiState.value.playlists.toMutableList()
        val idx = list.indexOfFirst { it.id == playlistId }
        // Index 0 is permanently pinned Favorites!
        if (idx <= 0) return
        val target = (idx + delta).coerceIn(1, list.lastIndex)
        if (target == idx) return
        val item = list.removeAt(idx)
        list.add(target, item)
        updatePlaylistsState(list)
    }

    data class M3uImportReport(
        val success: Boolean,
        val playlistId: String? = null,
        val playlistName: String = "",
        val matchedCount: Int = 0,
        val totalEntries: Int = 0,
        val unmatchedLocations: List<String> = emptyList(),
        val errorMessage: String? = null
    )

    data class M3uExportReport(
        val success: Boolean,
        val playlistName: String = "",
        val exportedCount: Int = 0,
        val needsFilePicker: Boolean = false,
        val errorMessage: String? = null
    )

    private fun takeSafPermissionBestEffort(context: Context, uri: Uri, write: Boolean) {
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
            if (write) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0
        try {
            context.contentResolver.takePersistableUriPermission(uri, flags)
        } catch (_: Throwable) {
            if (write) {
                try {
                    context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: Throwable) {}
            }
        }
    }

    fun importM3uPlaylist(
        context: Context,
        uri: Uri,
        targetPlaylistId: String? = null
    ): M3uImportReport {
        takeSafPermissionBestEffort(context, uri, write = true)
        val rawBytes = try {
            context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: return M3uImportReport(false, errorMessage = "M3U8 ファイルを開けませんでした")
        } catch (t: Throwable) {
            return M3uImportReport(false, errorMessage = "読込エラー: ${t.message ?: t.javaClass.simpleName}")
        }

        val text = M3uPlaylistCodec.decodeBytes(rawBytes)
        val parsed = M3uPlaylistCodec.parse(text)
        if (parsed.entries.isEmpty()) {
            return M3uImportReport(false, errorMessage = "有効な曲エントリが見つかりませんでした")
        }

        val library = _uiState.value.tracks
        val match = M3uPlaylistCodec.matchEntries(parsed.entries, library)
        val fileName = queryDisplayName(context, uri)
        val suggestedName = parsed.playlistTitle?.takeIf { it.isNotBlank() }
            ?: M3uPlaylistCodec.stripM3uExtension(fileName)

        val uriStr = uri.toString()
        if (targetPlaylistId != null) {
            val target = _uiState.value.playlists.firstOrNull { it.id == targetPlaylistId }
                ?: return M3uImportReport(false, errorMessage = "対象プレイリストが見つかりません")
            val newKeys = match.matchedTracks.map { it.stableKey }.distinct()
            val next = _uiState.value.playlists.map { pl ->
                if (pl.id != targetPlaylistId) pl
                else {
                    val add = newKeys.filter { it !in pl.trackKeys }
                    val updatedKeys = if (pl.isFavorites) add + pl.trackKeys else pl.trackKeys + add
                    pl.copy(
                        trackKeys = updatedKeys,
                        linkedM3uUri = pl.linkedM3uUri ?: uriStr
                    )
                }
            }
            updatePlaylistsState(next)
            return M3uImportReport(
                success = true,
                playlistId = target.id,
                playlistName = target.name,
                matchedCount = match.matchedTracks.size,
                totalEntries = match.totalEntries,
                unmatchedLocations = match.unmatchedLocations
            )
        } else {
            val id = "pl_" + UUID.randomUUID().toString().take(8)
            val keys = match.matchedTracks.map { it.stableKey }.distinct()
            val next = _uiState.value.playlists + UserPlaylist(
                id = id,
                name = suggestedName,
                trackKeys = keys,
                isFavorites = false,
                linkedM3uUri = uriStr
            )
            updatePlaylistsState(next)
            return M3uImportReport(
                success = true,
                playlistId = id,
                playlistName = suggestedName,
                matchedCount = match.matchedTracks.size,
                totalEntries = match.totalEntries,
                unmatchedLocations = match.unmatchedLocations
            )
        }
    }

    fun exportM3uPlaylist(context: Context, playlistId: String, targetUri: Uri): M3uExportReport {
        val pl = _uiState.value.playlists.firstOrNull { it.id == playlistId }
            ?: return M3uExportReport(false, errorMessage = "プレイリストが見つかりません")
        val tracks = _uiState.value.tracks
        val resolved = pl.trackKeys.mapNotNull { key ->
            val idx = resolveTrackIndex(key, tracks)
            if (idx >= 0) tracks[idx] else null
        }
        val content = M3uPlaylistCodec.formatM3u8(pl.name, resolved)
        try {
            val out = try {
                context.contentResolver.openOutputStream(targetUri, "wt")
            } catch (_: Throwable) {
                null
            } ?: context.contentResolver.openOutputStream(targetUri, "w")
                ?: return M3uExportReport(false, playlistName = pl.name, errorMessage = "書き込みストリームを開けませんでした")
            out.use { stream ->
                stream.write(content.toByteArray(Charsets.UTF_8))
                stream.flush()
            }
        } catch (t: Throwable) {
            return M3uExportReport(
                success = false,
                playlistName = pl.name,
                errorMessage = "保存エラー: ${t.message ?: t.javaClass.simpleName}"
            )
        }

        takeSafPermissionBestEffort(context, targetUri, write = true)
        val uriStr = targetUri.toString()
        updatePlaylistsState(_uiState.value.playlists.map {
            if (it.id == playlistId) it.copy(linkedM3uUri = uriStr) else it
        })
        return M3uExportReport(
            success = true,
            playlistName = pl.name,
            exportedCount = resolved.size
        )
    }

    fun saveLinkedM3uPlaylist(context: Context, playlistId: String): M3uExportReport {
        val pl = _uiState.value.playlists.firstOrNull { it.id == playlistId }
            ?: return M3uExportReport(false, errorMessage = "プレイリストが見つかりません")
        val linked = pl.linkedM3uUri
        if (linked.isNullOrBlank()) {
            return M3uExportReport(false, playlistName = pl.name, needsFilePicker = true)
        }
        val res = exportM3uPlaylist(context, playlistId, Uri.parse(linked))
        if (!res.success) {
            // Linked URI may have been moved or revoked -> seamlessly ask user for a new destination
            return M3uExportReport(false, playlistName = pl.name, needsFilePicker = true)
        }
        return res
    }

    fun toggleShuffle() {
        val next = !_uiState.value.shuffleEnabled
        queuePolicyVersion.incrementAndGet()
        _uiState.update { it.copy(shuffleEnabled = next) }
        appContext?.getSharedPreferences("aurallis_prefs", Context.MODE_PRIVATE)?.edit()
            ?.putBoolean("shuffleEnabled", next)?.apply()
    }

    fun cycleRepeatMode() {
        val next = when (_uiState.value.repeatMode) {
            RepeatMode.OFF -> RepeatMode.ALL
            RepeatMode.ALL -> RepeatMode.ONE
            RepeatMode.ONE -> RepeatMode.OFF
        }
        queuePolicyVersion.incrementAndGet()
        _uiState.update { it.copy(repeatMode = next) }
        appContext?.getSharedPreferences("aurallis_prefs", Context.MODE_PRIVATE)?.edit()
            ?.putInt("repeatMode", next.id)?.apply()
    }

    private fun saveSettings(s: DspSettings) {
        val ctx = appContext ?: return
        ctx.getSharedPreferences("aurallis_prefs", Context.MODE_PRIVATE).edit()
            .putFloat("volumeDb", s.volumeDb.toFloat())
            .putFloat("maxVolumeDb", s.maxVolumeDb.toFloat())
            .putInt("outputMode", s.outputMode.id)
            .putInt("targetRateMult", s.targetRateMode.mult)
            .putInt("dsdBaseFamily", s.dsdBaseFamily.code)
            .putString("filterName", s.filterName)
            .putString("modulatorName", s.modulatorName)
            .putString("pcmShaperName", s.pcmShaperName)
            .putBoolean("safeHeadroom", s.safeHeadroom)
            .putBoolean("useDirectUsbDriver", s.useDirectUsbDriver)
            .putBoolean("firstConnectSafetyVolumeEnabled", s.firstConnectSafetyVolumeEnabled)
            .putFloat("firstConnectSafetyVolumeDb", s.firstConnectSafetyVolumeDb.toFloat())
            .putBoolean("autoRequestUsbPermission", s.autoRequestUsbPermission)
            .putBoolean("gaplessPlaybackEnabled", s.gaplessPlaybackEnabled)
            .putString("appLanguage", s.appLanguage.code)
            .putBoolean("drawerSwipeEnabled", s.drawerSwipeEnabled)
            .putInt("albumGridColumns", s.albumGridColumns)
            .putBoolean("lightMode", s.lightMode)
            .putBoolean("lockScreenArtEnabled", s.lockScreenArtEnabled)
            .putBoolean("orgEnabled", s.organic.enabled)
            .putString("orgTopo", s.organic.topology.id)
            .putFloat("orgDrive", s.organic.drive.toFloat())
            .putFloat("orgIron", s.organic.iron.toFloat())
            .putFloat("orgHarm", s.organic.harmonic.toFloat())
            .putBoolean("orgVoicing", s.organic.voicing)
            .apply()
    }

    fun updateDrawerSwipeEnabled(enabled: Boolean) {
        _settings.update { it.copy(drawerSwipeEnabled = enabled) }
        saveSettings(_settings.value)
    }

    fun updateAppLanguage(language: AppLanguage) {
        if (_settings.value.appLanguage == language) return
        AppLocale.apply(language)
        _settings.update { it.copy(appLanguage = language) }
        saveSettings(_settings.value)
    }

    fun updateAutoRequestUsbPermission(enabled: Boolean) {
        if (_settings.value.autoRequestUsbPermission == enabled) return
        _settings.update { it.copy(autoRequestUsbPermission = enabled) }
        saveSettings(_settings.value)
        if (enabled) {
            lastAutoPromptedUsbKey = null
            refreshUsbState()
        }
    }

    fun updateGaplessPlaybackEnabled(enabled: Boolean) {
        if (_settings.value.gaplessPlaybackEnabled == enabled) return
        _settings.update { it.copy(gaplessPlaybackEnabled = enabled) }
        saveSettings(_settings.value)
        queuePolicyVersion.incrementAndGet()
    }

    fun updateAlbumGridColumns(columns: Int) {
        val clamped = columns.coerceIn(2, 6)
        if (_settings.value.albumGridColumns == clamped) return
        _settings.update { it.copy(albumGridColumns = clamped) }
        saveSettings(_settings.value)
    }

    fun updateLightMode(enabled: Boolean) {
        if (_settings.value.lightMode == enabled) return
        _settings.update { it.copy(lightMode = enabled) }
        saveSettings(_settings.value)
    }

    fun updateLockScreenArtEnabled(enabled: Boolean) {
        if (_settings.value.lockScreenArtEnabled == enabled) return
        _settings.update { it.copy(lockScreenArtEnabled = enabled) }
        saveSettings(_settings.value)
        if (!enabled) {
            appContext?.let { ctx ->
                try {
                    ctx.sendBroadcast(Intent(LockScreenActivity.ACTION_DISMISS).setPackage(ctx.packageName))
                } catch (_: Throwable) {}
            }
        }
    }

    fun getSmbServer(serverId: String?): SmbServerConfig? {
        if (serverId.isNullOrBlank()) return null
        return _uiState.value.smbServers.firstOrNull { it.id == serverId }
    }

    fun saveSmbServer(config: SmbServerConfig): SmbServerConfig {
        val ctx = appContext
        val clean = config.copy(
            id = config.id.ifBlank { "smb_" + UUID.randomUUID().toString().take(8) },
            host = SmbSecurity.normalizeHost(config.host),
            port = config.port.coerceIn(1, 65535),
            shareName = config.shareName.trim().trim('\\', '/'),
            subPath = config.subPath.trim().trim('\\', '/'),
            label = config.label.trim()
        )
        val cur = _uiState.value.smbServers
        val next = if (cur.any { it.id == clean.id }) {
            cur.map { if (it.id == clean.id) clean else it }
        } else {
            cur + clean
        }
        _uiState.update { it.copy(smbServers = next, activeSmbServerId = next.firstOrNull { s -> s.enabled }?.id) }
        if (ctx != null) SmbClientManager.saveServers(ctx, next)
        return clean
    }

    fun setSmbServerEnabled(context: Context, serverId: String, enabled: Boolean) {
        init(context)
        val next = _uiState.value.smbServers.map {
            if (it.id == serverId) it.copy(enabled = enabled) else it
        }
        _uiState.update { it.copy(smbServers = next, activeSmbServerId = next.firstOrNull { s -> s.enabled }?.id) }
        SmbClientManager.saveServers(context, next)
        if (enabled) {
            val srv = next.firstOrNull { it.id == serverId } ?: return
            if (!sourceTracksCache.containsKey(serverId)) {
                val disk = SmbClientManager.loadTrackIndexCache(context, serverId, defaultSmbServerId = serverId)
                if (disk.isNotEmpty()) {
                    sourceTracksCache[serverId] = disk
                    rebuildMergedLibrary()
                    return
                }
                connectAndLoadSmbLibrary(context, srv, forceRescan = true)
                return
            }
        }
        rebuildMergedLibrary()
    }

    fun deleteSmbServer(serverId: String) {
        val ctx = appContext
        val next = _uiState.value.smbServers.filterNot { it.id == serverId }
        sourceTracksCache.remove(serverId)
        _uiState.update {
            it.copy(
                smbServers = next,
                activeSmbServerId = next.firstOrNull { s -> s.enabled }?.id
            )
        }
        if (ctx != null) {
            SmbClientManager.saveServers(ctx, next)
            SmbClientManager.deleteTrackIndexCache(ctx, serverId)
        }
        rebuildMergedLibrary()
    }

    fun setLocalFolderEnabled(context: Context, folderId: String, enabled: Boolean) {
        init(context)
        val next = _uiState.value.localFolders.map {
            if (it.id == folderId) it.copy(enabled = enabled) else it
        }
        _uiState.update { it.copy(localFolders = next) }
        persistLocalFolders(context, next)
        if (enabled) {
            val folder = next.firstOrNull { it.id == folderId } ?: return
            if (!sourceTracksCache.containsKey(folderId)) {
                val disk = SmbClientManager.loadTrackIndexCache(context, folderId)
                if (disk.isNotEmpty()) {
                    sourceTracksCache[folderId] = disk
                    rebuildMergedLibrary()
                    return
                }
                rescanLocalFolder(context, folderId)
                return
            }
        }
        rebuildMergedLibrary()
    }

    fun removeLocalFolder(context: Context, folderId: String) {
        init(context)
        val removed = _uiState.value.localFolders.firstOrNull { it.id == folderId }
        val next = _uiState.value.localFolders.filterNot { it.id == folderId }
        sourceTracksCache.remove(folderId)
        _uiState.update { it.copy(localFolders = next) }
        persistLocalFolders(context, next)
        SmbClientManager.deleteTrackIndexCache(context, folderId)
        if (removed != null) {
            try {
                context.contentResolver.releasePersistableUriPermission(
                    Uri.parse(removed.uriString),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Throwable) {}
        }
        rebuildMergedLibrary()
    }

    fun rescanLocalFolder(context: Context, folderId: String) {
        init(context)
        val folder = _uiState.value.localFolders.firstOrNull { it.id == folderId } ?: return
        _uiState.update {
            it.copy(
                isScanning = true,
                scanStatusMessage = trBg("フォルダ「${folder.label}」をスキャン中...", "Scanning folder \"${folder.label}\"..."),
                errorMessage = null
            )
        }
        Thread({
            try {
                val found = scanLocalFolderTracks(context, folder) { count ->
                    _uiState.update { st ->
                        if (st.isScanning) st.copy(scanStatusMessage = trBg("「${folder.label}」スキャン中... $count 曲検出", "Scanning \"${folder.label}\"... $count tracks")) else st
                    }
                }
                sourceTracksCache[folder.id] = found
                SmbClientManager.saveTrackIndexCache(context, folder.id, found)
                rebuildMergedLibrary(
                    clearScan = true,
                    error = if (found.isEmpty()) trBg("フォルダ「${folder.label}」に対応音声ファイルが見つかりませんでした", "No supported audio files found in \"${folder.label}\"") else null
                )
            } catch (e: Throwable) {
                Log.e(TAG, "Local folder scan failed: ${folder.label}", e)
                _uiState.update {
                    it.copy(
                        isScanning = false,
                        scanStatusMessage = null,
                        errorMessage = "フォルダ読込エラー: ${e.message}"
                    )
                }
            }
        }, "AurallisFolderScan").start()
    }

    fun setMediaStoreEnabled(context: Context, enabled: Boolean) {
        init(context)
        context.getSharedPreferences("aurallis_prefs", Context.MODE_PRIVATE).edit()
            .putBoolean("mediaStoreEnabled", enabled)
            .apply()
        _uiState.update { it.copy(mediaStoreEnabled = enabled) }
        if (enabled) {
            if (!sourceTracksCache.containsKey(MEDIA_STORE_SOURCE_ID)) {
                loadFromMediaStore(context)
                return
            }
        }
        rebuildMergedLibrary()
    }

    fun connectAndLoadSmbLibrary(
        context: Context,
        config: SmbServerConfig,
        forceRescan: Boolean = true
    ) {
        init(context)
        val saved = saveSmbServer(config.copy(enabled = true))

        if (!forceRescan) {
            val cached = sourceTracksCache[saved.id]
                ?: SmbClientManager.loadTrackIndexCache(context, saved.id, defaultSmbServerId = saved.id)
            if (cached.isNotEmpty()) {
                sourceTracksCache[saved.id] = cached
                rebuildMergedLibrary(clearScan = true)
                return
            }
        }

        _uiState.update {
            it.copy(
                isScanning = true,
                scanStatusMessage = trBg("SMB「${saved.displayTitle}」へ接続中...", "Connecting to SMB \"${saved.displayTitle}\"..."),
                errorMessage = null
            )
        }

        Thread({
            try {
                val found = SmbClientManager.scanShareTracks(saved) { count ->
                    _uiState.update { st ->
                        if (st.isScanning) st.copy(scanStatusMessage = "「${saved.displayTitle}」スキャン中... $count 曲検出") else st
                    }
                }
                sourceTracksCache[saved.id] = found
                if (found.isNotEmpty()) {
                    SmbClientManager.saveTrackIndexCache(context, saved.id, found)
                }
                rebuildMergedLibrary(
                    clearScan = true,
                    error = if (found.isEmpty()) "SMB 共有「${saved.displayTitle}」に対応音声ファイルが見つかりませんでした" else null
                )
            } catch (e: Throwable) {
                Log.e(TAG, "SMB library scan failed", e)
                _uiState.update {
                    it.copy(
                        isScanning = false,
                        scanStatusMessage = null,
                        errorMessage = "SMB 接続/読込エラー: ${e.message ?: e.javaClass.simpleName}"
                    )
                }
            }
        }, "AurallisSmbScan").start()
    }

    fun rescanActiveSmbLibrary(context: Context) {
        rescanAllEnabledLibraries(context)
    }

    fun rescanAllEnabledLibraries(context: Context) {
        init(context)
        val st = _uiState.value
        val enabledFolders = st.localFolders.filter { it.enabled }
        val enabledSmbs = st.smbServers.filter { it.enabled }
        val useMedia = st.mediaStoreEnabled
        if (enabledFolders.isEmpty() && enabledSmbs.isEmpty() && !useMedia) return

        _uiState.update {
            it.copy(
                isScanning = true,
                scanStatusMessage = trBg("有効なライブラリを再スキャン中...", "Rescanning enabled library sources..."),
                errorMessage = null
            )
        }
        Thread({
            val errors = mutableListOf<String>()
            for (folder in enabledFolders) {
                try {
                    _uiState.update { it.copy(scanStatusMessage = "「${folder.label}」をスキャン中...") }
                    val found = scanLocalFolderTracks(context, folder) { count ->
                        _uiState.update { s ->
                            if (s.isScanning) s.copy(scanStatusMessage = "「${folder.label}」スキャン中... $count 曲") else s
                        }
                    }
                    sourceTracksCache[folder.id] = found
                    SmbClientManager.saveTrackIndexCache(context, folder.id, found)
                } catch (e: Throwable) {
                    errors.add("${folder.label}: ${e.message}")
                }
            }
            for (srv in enabledSmbs) {
                try {
                    _uiState.update { it.copy(scanStatusMessage = "NAS「${srv.displayTitle}」へ接続中...") }
                    val found = SmbClientManager.scanShareTracks(srv) { count ->
                        _uiState.update { s ->
                            if (s.isScanning) s.copy(scanStatusMessage = "NAS「${srv.displayTitle}」スキャン中... $count 曲") else s
                        }
                    }
                    sourceTracksCache[srv.id] = found
                    if (found.isNotEmpty()) {
                        SmbClientManager.saveTrackIndexCache(context, srv.id, found)
                    }
                } catch (e: Throwable) {
                    errors.add("${srv.displayTitle}: ${e.message ?: e.javaClass.simpleName}")
                }
            }
            if (useMedia) {
                try {
                    _uiState.update { it.copy(scanStatusMessage = "端末ライブラリをスキャン中...") }
                    val found = queryMediaStoreTracks(context)
                    sourceTracksCache[MEDIA_STORE_SOURCE_ID] = found
                } catch (e: Throwable) {
                    errors.add("端末ライブラリ: ${e.message}")
                }
            }
            rebuildMergedLibrary(
                clearScan = true,
                error = if (errors.isNotEmpty()) errors.joinToString(" / ") else null
            )
        }, "AurallisAllScan").start()
    }

    private fun rebuildMergedLibrary(clearScan: Boolean = false, error: String? = null, triggerHiResBackfill: Boolean = true) {
        val st = _uiState.value
        val enabledFolders = st.localFolders.filter { it.enabled }
        val enabledSmbs = st.smbServers.filter { it.enabled }
        val useMedia = st.mediaStoreEnabled

        val totalEnabledSources = enabledFolders.size + enabledSmbs.size + (if (useMedia) 1 else 0)
        val multiRoot = totalEnabledSources > 1
        val merged = ArrayList<TrackItem>(4096)

        for (folder in enabledFolders) {
            val list = sourceTracksCache[folder.id].orEmpty()
            if (multiRoot) {
                for (t in list) {
                    merged.add(AudioTagReader.healCorruptedTrackMetadata(t.copy(relativePath = listOf(folder.label) + t.relativePath)))
                }
            } else {
                for (t in list) {
                    merged.add(AudioTagReader.healCorruptedTrackMetadata(t))
                }
            }
        }
        for (srv in enabledSmbs) {
            val list = sourceTracksCache[srv.id].orEmpty()
            val prefix = "NAS: ${srv.displayTitle}"
            if (multiRoot) {
                for (t in list) {
                    merged.add(AudioTagReader.healCorruptedTrackMetadata(t.copy(relativePath = listOf(prefix) + t.relativePath)))
                }
            } else {
                for (t in list) {
                    merged.add(AudioTagReader.healCorruptedTrackMetadata(t))
                }
            }
        }
        if (useMedia) {
            val list = sourceTracksCache[MEDIA_STORE_SOURCE_ID].orEmpty()
            if (multiRoot) {
                for (t in list) {
                    merged.add(AudioTagReader.healCorruptedTrackMetadata(t.copy(relativePath = listOf("端末ライブラリ") + t.relativePath)))
                }
            } else {
                for (t in list) {
                    merged.add(AudioTagReader.healCorruptedTrackMetadata(t))
                }
            }
        }

        val summaryLabel = when {
            totalEnabledSources == 0 -> null
            totalEnabledSources == 1 -> when {
                enabledFolders.size == 1 -> enabledFolders.first().label
                enabledSmbs.size == 1 -> "NAS: ${enabledSmbs.first().displayTitle}"
                else -> "端末ライブラリ"
            }
            else -> buildList {
                if (enabledFolders.isNotEmpty()) add("${enabledFolders.size}フォルダ")
                if (enabledSmbs.isNotEmpty()) add("${enabledSmbs.size}NAS")
                if (useMedia) add("端末")
            }.joinToString(" + ")
        }

        // Preserve current playing track index across source toggles/rescans
        val playingKey = st.tracks.getOrNull(st.currentIndex)?.stableKey
        val nextCurrentIdx = if (playingKey != null) {
            merged.indexOfFirst { it.stableKey == playingKey }
        } else {
            -1
        }

        _uiState.update { cur ->
            cur.copy(
                tracks = merged,
                currentIndex = if (cur.isPlaying && nextCurrentIdx >= 0) nextCurrentIdx else if (!cur.isPlaying) nextCurrentIdx else cur.currentIndex.coerceIn(-1, merged.lastIndex),
                savedFolderLabel = summaryLabel,
                activeSmbServerId = enabledSmbs.firstOrNull()?.id,
                isScanning = if (clearScan) false else cur.isScanning,
                scanStatusMessage = if (clearScan) null else cur.scanStatusMessage,
                errorMessage = if (error != null) error else if (clearScan) null else cur.errorMessage
            )
        }
        if (merged.isNotEmpty()) {
            PlaybackHistoryStore.registerLibraryAlbums(merged)
        }
        if (triggerHiResBackfill && merged.isNotEmpty()) {
            backfillMissingHiResMetadataAsync()
        }
    }

    /**
     * Background low-priority backfill for cached/large libraries whose albums still have
     * sampleRate == 0 && bitsPerSample == 0. Probes 1 representative file per (source, folder/album, ext)
     * across local SAF, MediaStore, and SMB so Hi-Res album badges appear automatically without rescanning!
     */
    private fun backfillMissingHiResMetadataAsync() {
        val ctx = appContext ?: return
        if (!hiResBackfillRunning.compareAndSet(false, true)) return
        Thread({
            try {
                try { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) } catch (_: Throwable) {}
                val st = _uiState.value
                val smbMap = st.smbServers.associateBy { it.id }
                val sourceIds = sourceTracksCache.keys.toList()
                var anyChanged = false

                for (srcId in sourceIds) {
                    val list = sourceTracksCache[srcId] ?: continue
                    val mutable = list.toMutableList()
                    var srcChanged = false
                    val isSmbSrc = smbMap.containsKey(srcId)

                    // Phase A: Backfill embedded metadata tags for cached SMB / Local SAF libraries created before v1.2.1
                    val missingTagIndices = ArrayList<Int>()
                    for (i in mutable.indices) {
                        if (!mutable[i].tagsLoaded && srcId != MEDIA_STORE_SOURCE_ID) {
                            missingTagIndices.add(i)
                        }
                    }
                    if (missingTagIndices.isNotEmpty()) {
                        if (isSmbSrc) {
                            val srv = smbMap[srcId]
                            if (srv != null) {
                                val pathToIndices = LinkedHashMap<String, MutableList<Int>>()
                                val reqs = ArrayList<Triple<String, String, Long>>()
                                for (idx in missingTagIndices) {
                                    val t = mutable[idx]
                                    val p = t.smbPath ?: continue
                                    val bucket = pathToIndices.getOrPut(p) {
                                        reqs.add(Triple(p, t.extension.lowercase(), t.smbFileSize))
                                        ArrayList()
                                    }
                                    bucket.add(idx)
                                }
                                if (reqs.isNotEmpty()) {
                                    SmbClientManager.probeSmbMetadataBatch(srv, reqs, budgetMs = 90000L) { chunk ->
                                        var chunkChanged = false
                                        for ((p, tags) in chunk) {
                                            pathToIndices[p]?.forEach { idx ->
                                                val cur = mutable[idx]
                                                val nextArtist = tags.artist.ifBlank { tags.albumArtist.ifBlank { cur.artist } }
                                                val nextAlbum = tags.album.ifBlank { cur.album }
                                                val nextTitle = if (cur.isCueTrack) cur.title else tags.title.ifBlank { cur.title }
                                                mutable[idx] = cur.copy(
                                                    title = nextTitle,
                                                    artist = nextArtist,
                                                    album = nextAlbum,
                                                    albumArtist = tags.albumArtist.ifBlank { cur.albumArtist },
                                                    trackNumber = if (cur.isCueTrack) cur.trackNumber else if (tags.trackNumber > 0) tags.trackNumber else cur.trackNumber,
                                                    discNumber = if (tags.discNumber > 0) tags.discNumber else cur.discNumber,
                                                    year = tags.year.ifBlank { cur.year },
                                                    genre = tags.genre.ifBlank { cur.genre },
                                                    durationMs = if (cur.isCueTrack) cur.durationMs else if (tags.durationMs > 0L) tags.durationMs else cur.durationMs,
                                                    sampleRate = if (tags.sampleRate > 0) tags.sampleRate else cur.sampleRate,
                                                    bitsPerSample = if (tags.bitsPerSample > 0) tags.bitsPerSample else cur.bitsPerSample,
                                                    tagsLoaded = true
                                                )
                                                chunkChanged = true
                                            }
                                        }
                                        if (chunkChanged) {
                                            srcChanged = true
                                            sourceTracksCache[srcId] = mutable.toList()
                                            rebuildMergedLibrary(triggerHiResBackfill = false)
                                        }
                                    }
                                }
                            }
                        } else {
                            val deadline = System.currentTimeMillis() + 30000L
                            var batchCount = 0
                            for (idx in missingTagIndices) {
                                if (System.currentTimeMillis() >= deadline) break
                                val cur = mutable[idx]
                                val tags = AudioTagReader.readFromUri(ctx, cur.uri, cur.extension.lowercase())
                                mutable[idx] = cur.copy(
                                    title = if (cur.isCueTrack) cur.title else tags.title.ifBlank { cur.title },
                                    artist = tags.artist.ifBlank { tags.albumArtist.ifBlank { cur.artist } },
                                    album = tags.album.ifBlank { cur.album },
                                    albumArtist = tags.albumArtist.ifBlank { cur.albumArtist },
                                    trackNumber = if (cur.isCueTrack) cur.trackNumber else if (tags.trackNumber > 0) tags.trackNumber else cur.trackNumber,
                                    discNumber = if (tags.discNumber > 0) tags.discNumber else cur.discNumber,
                                    year = tags.year.ifBlank { cur.year },
                                    genre = tags.genre.ifBlank { cur.genre },
                                    durationMs = if (cur.isCueTrack) cur.durationMs else if (tags.durationMs > 0L) tags.durationMs else cur.durationMs,
                                    sampleRate = if (tags.sampleRate > 0) tags.sampleRate else cur.sampleRate,
                                    bitsPerSample = if (tags.bitsPerSample > 0) tags.bitsPerSample else cur.bitsPerSample,
                                    tagsLoaded = true
                                )
                                srcChanged = true
                                batchCount++
                                if (batchCount % 50 == 0) {
                                    sourceTracksCache[srcId] = AudioTagEditor.applyOverrides(ctx, mutable)
                                    rebuildMergedLibrary(triggerHiResBackfill = false)
                                }
                            }
                            if (srcChanged) {
                                val applied = AudioTagEditor.applyOverrides(ctx, mutable)
                                mutable.clear()
                                mutable.addAll(applied)
                            }
                        }
                    }

                    // Phase B: Group remaining unknown-format tracks by (folder/album + ext) to probe 1 representative per group
                    val groups = LinkedHashMap<String, MutableList<Int>>()
                    for (i in mutable.indices) {
                        val t = mutable[i]
                        if (t.sampleRate > 0 || t.bitsPerSample > 0) continue
                        val ext = t.extension.lowercase()
                        if (ext in AudioHeaderProbe.DSD_EXTS || ext in AudioHeaderProbe.PROBABLE_HIRES_EXTS) {
                            val groupKey = "${t.album.ifBlank { t.folderName }}|$ext"
                            groups.getOrPut(groupKey) { ArrayList() }.add(i)
                        }
                    }

                    if (groups.isNotEmpty()) {
                        if (isSmbSrc) {
                            val srv = smbMap[srcId]
                            if (srv != null) {
                                val reqs = ArrayList<Pair<String, String>>()
                                val pathToGroup = HashMap<String, List<Int>>()
                                for ((_, idxs) in groups) {
                                    val rep = mutable[idxs.first()]
                                    val ext = rep.extension.lowercase()
                                    if (ext in AudioHeaderProbe.DSD_EXTS) {
                                        for (idx in idxs) {
                                            mutable[idx] = mutable[idx].copy(sampleRate = 88200, bitsPerSample = 1)
                                        }
                                        srcChanged = true
                                    } else if (!rep.smbPath.isNullOrBlank()) {
                                        reqs.add(rep.smbPath to ext)
                                        pathToGroup[rep.smbPath] = idxs
                                    }
                                }
                                if (reqs.isNotEmpty()) {
                                    val probed = SmbClientManager.probeSmbHeadersBatch(srv, reqs, budgetMs = 15000L)
                                    for ((path, pair) in probed) {
                                        val (sr, bps) = pair
                                        if (sr > 0 || bps > 0) {
                                            pathToGroup[path]?.forEach { idx ->
                                                mutable[idx] = mutable[idx].copy(sampleRate = sr, bitsPerSample = bps)
                                            }
                                            srcChanged = true
                                        }
                                    }
                                }
                            }
                        } else {
                            val deadline = System.currentTimeMillis() + 15000L
                            for ((_, idxs) in groups) {
                                if (System.currentTimeMillis() >= deadline) break
                                val rep = mutable[idxs.first()]
                                val ext = rep.extension.lowercase()
                                val (sr, bps) = AudioHeaderProbe.probeUri(ctx, rep.uri, ext)
                                if (sr > 0 || bps > 0) {
                                    for (idx in idxs) {
                                        mutable[idx] = mutable[idx].copy(sampleRate = sr, bitsPerSample = bps)
                                    }
                                    srcChanged = true
                                }
                            }
                        }
                    }

                    if (srcChanged) {
                        sourceTracksCache[srcId] = mutable
                        if (srcId != MEDIA_STORE_SOURCE_ID) {
                            SmbClientManager.saveTrackIndexCache(ctx, srcId, mutable)
                        }
                        anyChanged = true
                    }
                }

                if (anyChanged) {
                    rebuildMergedLibrary(triggerHiResBackfill = false)
                }
            } catch (_: Throwable) {
            } finally {
                hiResBackfillRunning.set(false)
            }
        }, "AurallisHiResProbe").apply {
            isDaemon = true
            start()
        }
    }

    private fun backfillPlayedTrackFormat(track: TrackItem, sampleRate: Int, bitsPerSample: Int) {
        if (sampleRate <= 0 && bitsPerSample <= 0) return
        if (track.sampleRate > 0 && track.bitsPerSample > 0) return
        val srcId = track.sourceId
        val key = track.stableKey
        if (srcId.isNotBlank()) {
            val list = sourceTracksCache[srcId]
            if (list != null) {
                var changed = false
                val updated = list.map { t ->
                    if (t.stableKey == key && (t.sampleRate <= 0 || t.bitsPerSample <= 0)) {
                        changed = true
                        t.copy(
                            sampleRate = if (t.sampleRate > 0) t.sampleRate else sampleRate,
                            bitsPerSample = if (t.bitsPerSample > 0) t.bitsPerSample else bitsPerSample
                        )
                    } else t
                }
                if (changed) {
                    sourceTracksCache[srcId] = updated
                    appContext?.let { ctx ->
                        if (srcId != MEDIA_STORE_SOURCE_ID) {
                            Thread({ SmbClientManager.saveTrackIndexCache(ctx, srcId, updated) }, "AurallisCacheSave").start()
                        }
                    }
                }
            }
        }
        _uiState.update { st ->
            var touched = false
            val nextTracks = st.tracks.map { t ->
                if (t.stableKey == key && (t.sampleRate <= 0 || t.bitsPerSample <= 0)) {
                    touched = true
                    t.copy(
                        sampleRate = if (t.sampleRate > 0) t.sampleRate else sampleRate,
                        bitsPerSample = if (t.bitsPerSample > 0) t.bitsPerSample else bitsPerSample
                    )
                } else t
            }
            if (touched) st.copy(tracks = nextTracks) else st
        }
    }

    private fun autoLoadSavedLibrary(ctx: Context) {
        val st = _uiState.value
        val enabledFolders = st.localFolders.filter { it.enabled }
        val enabledSmbs = st.smbServers.filter { it.enabled }
        val useMedia = st.mediaStoreEnabled
        if (enabledFolders.isEmpty() && enabledSmbs.isEmpty() && !useMedia) return

        // Load cached indexes on background thread so startup is smooth even with 20,000+ tracks
        Thread({
            val missingFolders = mutableListOf<LocalFolderConfig>()
            val missingSmbs = mutableListOf<SmbServerConfig>()
            var loadedAnyCache = false

            for (folder in enabledFolders) {
                val cached = SmbClientManager.loadTrackIndexCache(ctx, folder.id)
                if (cached.isNotEmpty()) {
                    sourceTracksCache[folder.id] = cached
                    loadedAnyCache = true
                } else {
                    missingFolders.add(folder)
                }
            }
            for (srv in enabledSmbs) {
                val cached = SmbClientManager.loadTrackIndexCache(ctx, srv.id, defaultSmbServerId = srv.id)
                if (cached.isNotEmpty()) {
                    sourceTracksCache[srv.id] = cached
                    loadedAnyCache = true
                } else {
                    missingSmbs.add(srv)
                }
            }
            if (loadedAnyCache) {
                rebuildMergedLibrary()
            }

            if (missingFolders.isEmpty() && missingSmbs.isEmpty() && !useMedia) return@Thread

            _uiState.update { it.copy(isScanning = true, scanStatusMessage = trBg("ライブラリを読み込み中...", "Loading library...")) }
            for (folder in missingFolders) {
                try {
                    val found = scanLocalFolderTracks(ctx, folder) { count ->
                        _uiState.update { s ->
                            if (s.isScanning) s.copy(scanStatusMessage = "「${folder.label}」スキャン中... $count 曲") else s
                        }
                    }
                    sourceTracksCache[folder.id] = found
                    if (found.isNotEmpty()) SmbClientManager.saveTrackIndexCache(ctx, folder.id, found)
                } catch (e: Throwable) {
                    Log.w(TAG, "Auto-load folder skipped (${folder.label}): ${e.message}")
                }
            }
            for (srv in missingSmbs) {
                try {
                    val found = SmbClientManager.scanShareTracks(srv) { count ->
                        _uiState.update { s ->
                            if (s.isScanning) s.copy(scanStatusMessage = "NAS「${srv.displayTitle}」スキャン中... $count 曲") else s
                        }
                    }
                    sourceTracksCache[srv.id] = found
                    if (found.isNotEmpty()) SmbClientManager.saveTrackIndexCache(ctx, srv.id, found)
                } catch (e: Throwable) {
                    Log.w(TAG, "Auto-load SMB skipped (${srv.displayTitle}): ${e.message}")
                }
            }
            if (useMedia) {
                try {
                    sourceTracksCache[MEDIA_STORE_SOURCE_ID] = queryMediaStoreTracks(ctx)
                } catch (_: Throwable) {}
            }
            rebuildMergedLibrary(clearScan = true)
        }, "AurallisAutoLoad").start()
    }

    fun dismissSafetyNotice() {
        _uiState.update { it.copy(safetyNoticeMessage = null) }
    }

    fun updateFirstConnectSafetyVolume(enabled: Boolean, safetyDb: Double = _settings.value.firstConnectSafetyVolumeDb) {
        val clampedDb = safetyDb.coerceIn(-60.0, -10.0)
        _settings.update {
            it.copy(
                firstConnectSafetyVolumeEnabled = enabled,
                firstConnectSafetyVolumeDb = clampedDb
            )
        }
        saveSettings(_settings.value)
        DiagnosticLogger.log("SAFETY", "First-connect safety volume: enabled=$enabled target=${clampedDb}dB")
    }

    fun updateUsbOverride(override: UsbManualOverride) {
        _settings.update { it.copy(usbOverride = override) }
        saveConnectedDacProfile()
        DiagnosticLogger.log("USB", "Updated USB manual override: ${override.summaryText()}")
    }

    fun assignCurrentPeqToConnectedDac() {
        val ctx = appContext ?: return
        val vidPid = lastConnectedDacVidPid ?: return
        val prefs = ctx.getSharedPreferences("aurallis_prefs", Context.MODE_PRIVATE)
        val store = UsbDacProfileStore(prefs)
        val cur = _settings.value
        val existing = store.get(vidPid)
        val updated = (existing ?: UsbDacProfile(
            vidPid = vidPid,
            name = _uiState.value.usbDacName ?: vidPid,
            lastVolumeDb = cur.volumeDb,
            outputMode = cur.outputMode,
            targetRateMode = cur.targetRateMode,
            usbOverride = cur.usbOverride
        )).copy(
            peqCurve = PeqCurve(cur.preDsp.peqPreampDb, cur.preDsp.bands),
            peqEnabled = cur.preDsp.peqEnabled
        )
        store.upsert(updated)
        _uiState.update { it.copy(usbDacHasAssignedPeq = true) }
        DiagnosticLogger.log("USB", "Assigned current PEQ curve to DAC $vidPid")
    }

    fun clearAssignedPeqForConnectedDac() {
        val ctx = appContext ?: return
        val vidPid = lastConnectedDacVidPid ?: return
        val prefs = ctx.getSharedPreferences("aurallis_prefs", Context.MODE_PRIVATE)
        val store = UsbDacProfileStore(prefs)
        val existing = store.get(vidPid) ?: return
        store.upsert(existing.copy(peqCurve = null, peqEnabled = null))
        _uiState.update { it.copy(usbDacHasAssignedPeq = false) }
        DiagnosticLogger.log("USB", "Cleared assigned PEQ curve for DAC $vidPid")
    }

    private fun saveConnectedDacProfile() {
        val ctx = appContext ?: return
        val vidPid = lastConnectedDacVidPid ?: return
        val prefs = ctx.getSharedPreferences("aurallis_prefs", Context.MODE_PRIVATE)
        val store = UsbDacProfileStore(prefs)
        val cur = _settings.value
        val existing = store.get(vidPid)
        val updated = UsbDacProfile(
            vidPid = vidPid,
            name = _uiState.value.usbDacName ?: existing?.name ?: vidPid,
            lastVolumeDb = cur.volumeDb,
            outputMode = cur.outputMode,
            targetRateMode = cur.targetRateMode,
            dsdBaseFamily = cur.dsdBaseFamily,
            peqCurve = existing?.peqCurve,
            peqEnabled = existing?.peqEnabled,
            usbOverride = cur.usbOverride
        )
        store.upsert(updated)
    }

    fun refreshUsbState() {
        val ctx = appContext ?: return
        val dac = UsbAudioManager.findAudioDac(ctx)
        val prevPerm = _uiState.value.usbPermissionGranted

        if (dac == null) {
            lastAutoPromptedUsbKey = null
            if (lastConnectedDacVidPid != null) {
                DiagnosticLogger.log("USB", "DAC disconnected: $lastConnectedDacVidPid")
                lastConnectedDacVidPid = null
                lastUsbNegotiationSummary = null
                _settings.update { it.copy(usbOverride = UsbManualOverride()) }
            }
            _uiState.update {
                it.copy(
                    usbDacName = null,
                    usbDacVidPid = null,
                    usbDacQuirkName = null,
                    usbDacQuirkNotes = null,
                    usbDacHasAssignedPeq = false,
                    usbNegotiationSummary = null,
                    usbPermissionGranted = false
                )
            }
            return
        }

        val quirk = UsbDacQuirksRepository.findQuirk(ctx, dac.vidPid)
        val prefs = ctx.getSharedPreferences("aurallis_prefs", Context.MODE_PRIVATE)
        val profileStore = UsbDacProfileStore(prefs)
        var safetyMessage: String? = null
        var hasAssignedPeq = profileStore.get(dac.vidPid)?.peqCurve != null

        if (dac.vidPid != lastConnectedDacVidPid) {
            lastConnectedDacVidPid = dac.vidPid
            lastUsbNegotiationSummary = null
            DiagnosticLogger.log(
                "USB",
                "DAC attached: ${dac.displayName} (${dac.vidPid}) perm=${dac.hasPermission} quirk=${quirk?.name ?: "none"}"
            )
            val existing = profileStore.get(dac.vidPid)
            if (existing == null) {
                // First-time unseen DAC: apply safety volume (-40 dB default) when enabled!
                val cur = _settings.value
                val targetVol = if (cur.firstConnectSafetyVolumeEnabled) {
                    val safeDb = cur.firstConnectSafetyVolumeDb.coerceIn(-60.0, cur.maxVolumeDb)
                    if (cur.volumeDb > safeDb) {
                        safetyMessage = trBg(
                            "初めて接続されたDACを検知したため、安全のため音量が下げられました",
                            "New DAC detected — volume lowered for hearing safety"
                        )
                        DiagnosticLogger.log("SAFETY", "First-time DAC ${dac.vidPid}: volume lowered ${cur.volumeDb} -> $safeDb dB")
                        safeDb
                    } else cur.volumeDb
                } else cur.volumeDb

                _settings.update { it.copy(volumeDb = targetVol, usbOverride = UsbManualOverride()) }
                saveSettings(_settings.value)
                if (nativeHandle != 0L) {
                    AurallisNative.nativeSetVolume(nativeHandle, targetVol, _settings.value.muted)
                }
                profileStore.upsert(
                    UsbDacProfile(
                        vidPid = dac.vidPid,
                        name = dac.displayName,
                        lastVolumeDb = targetVol,
                        outputMode = _settings.value.outputMode,
                        targetRateMode = _settings.value.targetRateMode,
                        dsdBaseFamily = _settings.value.dsdBaseFamily,
                        usbOverride = UsbManualOverride()
                    )
                )
                hasAssignedPeq = false
            } else {
                // Known DAC: restore saved per-DAC profile automatically
                val cur = _settings.value
                val restoredVol = existing.lastVolumeDb.coerceIn(-99.0, cur.maxVolumeDb)
                val nextPre = if (existing.peqCurve != null) {
                    cur.preDsp.copy(
                        peqEnabled = existing.peqEnabled ?: cur.preDsp.peqEnabled,
                        peqPreampDb = existing.peqCurve.preampDb,
                        bands = existing.peqCurve.bands
                    )
                } else cur.preDsp
                _settings.update {
                    it.copy(
                        volumeDb = restoredVol,
                        outputMode = existing.outputMode,
                        targetRateMode = existing.targetRateMode,
                        dsdBaseFamily = existing.dsdBaseFamily,
                        usbOverride = existing.usbOverride,
                        preDsp = nextPre
                    )
                }
                saveSettings(_settings.value)
                if (existing.peqCurve != null) {
                    savePreDsp(nextPre)
                    pushLivePreDsp(nextPre)
                }
                if (nativeHandle != 0L) {
                    AurallisNative.nativeSetVolume(nativeHandle, restoredVol, _settings.value.muted)
                }
                hasAssignedPeq = existing.peqCurve != null
                DiagnosticLogger.log(
                    "USB",
                    "Restored DAC profile ${dac.vidPid}: vol=${restoredVol}dB mode=${existing.outputMode} rate=${existing.targetRateMode} dsdFam=${existing.dsdBaseFamily} override=${existing.usbOverride.summaryText()}"
                )
            }
        }

        _uiState.update {
            it.copy(
                usbDacName = dac.displayName,
                usbDacVidPid = dac.vidPid,
                usbDacQuirkName = quirk?.name,
                usbDacQuirkNotes = quirk?.notes?.ifBlank { null },
                usbDacHasAssignedPeq = hasAssignedPeq,
                usbNegotiationSummary = lastUsbNegotiationSummary,
                usbPermissionGranted = dac.hasPermission,
                safetyNoticeMessage = safetyMessage ?: it.safetyNoticeMessage
            )
        }

        // Auto-request Android USB permission popup when a new unpermitted DAC is detected (debounced per device)
        val curSettings = _settings.value
        val usbDeviceKey = "${dac.vidPid}:${dac.device.deviceId}"
        if (dac.hasPermission) {
            if (lastAutoPromptedUsbKey == usbDeviceKey) {
                lastAutoPromptedUsbKey = null
            }
        } else if (curSettings.autoRequestUsbPermission && curSettings.useDirectUsbDriver &&
            lastAutoPromptedUsbKey != usbDeviceKey
        ) {
            lastAutoPromptedUsbKey = usbDeviceKey
            DiagnosticLogger.log("USB", "Auto-requesting USB permission for ${dac.displayName} (${dac.vidPid})")
            try {
                UsbAudioManager.requestPermission(ctx, dac.device)
            } catch (t: Throwable) {
                DiagnosticLogger.log("USB", "Auto USB permission request failed: ${t.message}")
            }
        }

        // NEVER auto-start playback on USB permission grant or attach!
        // If playback was paused on a previous sink, release it cleanly so the next user-initiated Play uses Direct UAC2.
        if (!prevPerm && dac.hasPermission) {
            DiagnosticLogger.log("USB", "USB permission granted for ${dac.displayName} (${dac.vidPid}); keeping playback stopped/paused until user presses Play")
            val st = _uiState.value
            if (st.isPlaying && st.isPaused) {
                keepUsbOpenForSwitch.set(false)
                stopInternal(clearState = true)
                parkedUsbOutput.getAndSet(null)?.let { parked ->
                    try { parked.sink.close() } catch (_: Throwable) {}
                }
            }
        }
    }

    fun requestUsbPermission(context: Context) {
        init(context)
        val dac = UsbAudioManager.findAudioDac(context)
        if (dac == null) {
            _uiState.update { it.copy(errorMessage = "USB DAC が検出されませんでした") }
            return
        }
        if (dac.hasPermission) {
            refreshUsbState()
        } else {
            UsbAudioManager.requestPermission(context, dac.device)
        }
    }

    fun setAppInForeground(foreground: Boolean) {
        appInForeground.set(foreground)
        val h = nativeHandle
        if (h != 0L) {
            AurallisNative.nativeSetForeground(h, foreground)
        }
        // Expand Direct USB ring watermark 300ms -> 2500ms immediately on background transition!
        try { activeSink?.setBackgroundMode(!foreground) } catch (_: Throwable) {}
    }

    fun setLockScreenVisible(visible: Boolean) {
        lockScreenVisible.set(visible)
        if (visible && _uiState.value.isPlaying) {
            _uiState.update { it.copy(positionSec = currentTrackPosSec.get()) }
        }
    }

    private fun requestAudioFocus(ctx: Context) {
        try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            val listener = AudioManager.OnAudioFocusChangeListener { change ->
                val isDirectUsb = activeSink is DirectUsbSink
                when (change) {
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                        // Never duck or interrupt playback on short notification sounds!
                    }
                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                        // On Direct USB DAC (exclusive usbfs, detached from Android mixer), IGNORE transient focus
                        // blips from cold-launching other apps so DSD playback NEVER stops & pops on resume!
                        if (!isDirectUsb && _uiState.value.isPlaying && !pausedFlag.get()) {
                            pausedByTransientFocus = true
                            setPausedState(true)
                        }
                    }
                    AudioManager.AUDIOFOCUS_GAIN -> {
                        if (pausedByTransientFocus && _uiState.value.isPlaying && pausedFlag.get()) {
                            pausedByTransientFocus = false
                            setPausedState(false)
                        }
                    }
                    AudioManager.AUDIOFOCUS_LOSS -> {
                        // Permanent focus loss (e.g., user explicitly started YouTube/Spotify or phone call)
                        pausedByTransientFocus = false
                        if (_uiState.value.isPlaying && !pausedFlag.get()) {
                            setPausedState(true)
                        }
                    }
                }
            }
            audioFocusRequest?.let { old ->
                try { am.abandonAudioFocusRequest(old) } catch (_: Throwable) {}
            }
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setWillPauseWhenDucked(false)
                .setAcceptsDelayedFocusGain(false)
                .setOnAudioFocusChangeListener(listener)
                .build()
            audioFocusRequest = req
            am.requestAudioFocus(req)
        } catch (t: Throwable) {
            Log.w(TAG, "requestAudioFocus skipped: ${t.message}")
        }
    }

    private fun abandonAudioFocus(ctx: Context) {
        pausedByTransientFocus = false
        val req = audioFocusRequest ?: return
        audioFocusRequest = null
        try {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.abandonAudioFocusRequest(req)
        } catch (_: Throwable) {}
    }

    private fun resetPlaybackTelemetry(header: String) {
        synchronized(playbackTelemLock) {
            lastPlaybackTelemHeader = header
            recentPlaybackTelemetry.clear()
        }
    }

    private fun pushPlaybackTelemetry(line: String) {
        synchronized(playbackTelemLock) {
            if (recentPlaybackTelemetry.size >= 60) {
                recentPlaybackTelemetry.removeFirst()
            }
            recentPlaybackTelemetry.addLast(line)
        }
    }

    private fun dumpPlaybackTelemetry(): String {
        val (hdr, lines) = synchronized(playbackTelemLock) {
            lastPlaybackTelemHeader to recentPlaybackTelemetry.toList()
        }
        if (hdr.isEmpty() && lines.isEmpty()) return "  (再生ループ計測履歴なし)\n"
        return buildString {
            if (hdr.isNotEmpty()) append("  ").append(hdr).append('\n')
            for (l in lines) append("  ").append(l).append('\n')
        }
    }

    private fun startTelemetryLoop() {
        if (telemetryThread != null) return
        telemetryThread = Thread({
            val spec = IntArray(38)
            val stats = DoubleArray(4)
            val usbDiag = LongArray(8)

            // 2-second peak hold + gentle falloff for L/R dB meters
            var peakHoldDbL = -99.9
            var peakHoldDbR = -99.9
            var holdUntilMsL = 0L
            var holdUntilMsR = 0L
            var lastTickMs = System.currentTimeMillis()

            // ~1 Hz averaged RT speed readout so numbers stay calm and readable
            var rtSum = 0.0
            var rtCount = 0
            var lastRtPublishMs = 0L
            var displayedRtSpeed = 0.0

            while (true) {
                try {
                    // Pause 30 Hz UI telemetry completely in background to eliminate GC & CPU wakeups!
                    // Keep lightweight 4 Hz playback position sync while LockScreenActivity is visible.
                    if (!appInForeground.get()) {
                        if (lockScreenVisible.get() && _uiState.value.isPlaying && !_uiState.value.isPaused) {
                            _uiState.update { it.copy(positionSec = currentTrackPosSec.get()) }
                        }
                        Thread.sleep(250)
                        lastTickMs = System.currentTimeMillis()
                        continue
                    }
                    Thread.sleep(33) // ~30 Hz smooth spectrum bars when visible
                    val nowMs = System.currentTimeMillis()
                    val dtSec = ((nowMs - lastTickMs).coerceIn(1L, 500L)) / 1000.0
                    lastTickMs = nowMs

                    if (resetMetersFlag) {
                        resetMetersFlag = false
                        peakHoldDbL = -99.9
                        peakHoldDbR = -99.9
                        holdUntilMsL = 0L
                        holdUntilMsR = 0L
                        rtSum = 0.0
                        rtCount = 0
                        lastRtPublishMs = 0L
                        displayedRtSpeed = 0.0
                    }

                    val h = nativeHandle
                    if (h == 0L) continue
                    if (_uiState.value.isPlaying && !_uiState.value.isPaused) {
                        val updated = AurallisNative.nativePollTelemetry(h, spec, stats)
                        if (updated) {
                            val rawL = (spec[35] / 10.0).coerceIn(-99.9, 6.0)
                            val rawR = (spec[36] / 10.0).coerceIn(-99.9, 6.0)
                            if (rawL >= peakHoldDbL) {
                                peakHoldDbL = rawL
                                holdUntilMsL = nowMs + 2000L
                            } else if (nowMs >= holdUntilMsL) {
                                peakHoldDbL = (peakHoldDbL - 12.0 * dtSec).coerceAtLeast(rawL)
                            }
                            if (rawR >= peakHoldDbR) {
                                peakHoldDbR = rawR
                                holdUntilMsR = nowMs + 2000L
                            } else if (nowMs >= holdUntilMsR) {
                                peakHoldDbR = (peakHoldDbR - 12.0 * dtSec).coerceAtLeast(rawR)
                            }

                            val bands = List(32) { i -> spec[3 + i] }
                            _telemetry.value = SpectrumTelemetry(
                                levelL = spec[1],
                                levelR = spec[2],
                                bands = bands,
                                dbLx10 = (peakHoldDbL * 10.0).roundToInt(),
                                dbRx10 = (peakHoldDbR * 10.0).roundToInt(),
                                ovrMask = spec[37]
                            )
                        }

                        if (stats[0] > 0.01) {
                            rtSum += stats[0]
                            rtCount++
                            if (displayedRtSpeed <= 0.01 || (nowMs - lastRtPublishMs) >= 1000L) {
                                displayedRtSpeed = rtSum / rtCount.toDouble()
                                rtSum = 0.0
                                rtCount = 0
                                lastRtPublishMs = nowMs
                            }
                        }

                        val sink = activeSink
                        if (sink != null) sink.getDiagnostics(usbDiag) else usbDiag.fill(0L)
                        val normGainDb = AurallisNative.nativeGetLoudnessNormGainDb(h)
                        _uiState.update {
                            it.copy(
                                positionSec = currentTrackPosSec.get(),
                                rtSpeed = displayedRtSpeed,
                                peakDbtp = stats[1],
                                grDb = stats[2],
                                loudnessNormGainDb = normGainDb,
                                firTaps = stats[3].toInt(),
                                activeShaperOrder = lastActiveShaperOrder,
                                usbUnderruns = usbDiag[0],
                                usbShallowUnderruns = usbDiag[6],
                                usbIoDrains = usbDiag[1],
                                usbIsoErrors = usbDiag[2],
                                usbMaxGapMs = usbDiag[3],
                                usbMinInFlight = usbDiag[4],
                                usbPrimedUrbs = usbDiag[5],
                                usbRingFillMinMs = usbDiag[7]
                            )
                        }
                    } else if (_telemetry.value.levelL != 0 || _telemetry.value.levelR != 0) {
                        peakHoldDbL = -99.9
                        peakHoldDbR = -99.9
                        holdUntilMsL = 0L
                        holdUntilMsR = 0L
                        _telemetry.value = SpectrumTelemetry()
                    }
                } catch (_: InterruptedException) {
                    break
                } catch (_: Throwable) {
                }
            }
        }, "AurallisTelemetry").apply {
            isDaemon = true
            start()
        }
    }

    fun runSelfTest() {
        Thread({
            val report = AurallisNative.nativeSelfTest()
            _uiState.update { it.copy(selfTestReport = report) }
        }, "AurallisSelfTest").start()
    }

    fun runAudioDiagnostics() {
        val ctx = appContext ?: return
        Thread({
            DiagnosticLogger.log("DIAG", "Starting full audio & USB DAC diagnostics")
            val preStopSink = activeSink
            var liveUsbSnapshot: String? = null
            if (preStopSink is DirectUsbSink) {
                val d = LongArray(8)
                try {
                    preStopSink.getDiagnostics(d)
                    liveUsbSnapshot = "UR=${d[0]} sUR=${d[6]} IO_drain=${d[1]} XE=${d[2]} maxGap=${d[3]}ms Q=${d[4]}/${d[5]} ringFillMin=${d[7]}ms"
                    DiagnosticLogger.log("DIAG", "Pre-stop live USB counters: $liveUsbSnapshot")
                } catch (_: Throwable) {}
            }
            val wasStreaming = _uiState.value.isPlaying || activeSink != null || parkedUsbOutput.get() != null
            if (wasStreaming) {
                // Cleanly release active/paused playback & parked USB handle so usbfs can be probed reliably!
                keepUsbOpenForSwitch.set(false)
                stopInternal(clearState = true)
                parkedUsbOutput.getAndSet(null)?.let { parked ->
                    try { parked.sink.close() } catch (_: Throwable) {}
                }
                try { Thread.sleep(160) } catch (_: InterruptedException) {}
            }

            val sb = StringBuilder()
            val ver = GitHubUpdater.currentVersionName(ctx)
            sb.appendLine("===== Aurallis Core for Android Diagnostic Report =====")
            sb.appendLine("App Version : $ver")
            sb.appendLine("Device      : ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT})")
            sb.appendLine("ABI         : ${Build.SUPPORTED_ABIS.joinToString(",")}")
            if (wasStreaming) {
                sb.appendLine("Notice      : 診断のため一時停止/再生中の出力ハンドルを安全に解放してプローブしました")
            }

            val cfg = _settings.value
            val st = _uiState.value
            sb.appendLine("\n[DSP & Engine Settings]")
            sb.appendLine("  OutputMode=${cfg.outputMode} TargetRate=${cfg.targetRateMode} DsdFamily=${cfg.dsdBaseFamily} DirectUSB=${cfg.useDirectUsbDriver}")
            sb.appendLine("  Filter=${cfg.filterName} Modulator=${cfg.modulatorName} Shaper=${cfg.pcmShaperName} (effOrder=${lastActiveShaperOrder})")
            sb.appendLine("  Volume=${cfg.volumeDb}dB MaxVol=${cfg.maxVolumeDb}dB Muted=${cfg.muted} SafeHeadroom=${cfg.safeHeadroom}")
            sb.appendLine("  FirstConnectSafetyVol=${cfg.firstConnectSafetyVolumeEnabled} (${cfg.firstConnectSafetyVolumeDb}dB)")
            sb.appendLine("  Organic=${cfg.organic.enabled} (${cfg.organic.topology.id} D=${cfg.organic.drive.toInt()} I=${cfg.organic.iron.toInt()} H=${cfg.organic.harmonic.toInt()} V=${cfg.organic.voicing})")
            sb.appendLine("  PEQ=${cfg.preDsp.peqEnabled} Preamp=${cfg.preDsp.peqPreampDb}dB Crossfeed=${cfg.preDsp.crossfeedMode}/${cfg.preDsp.crossfeedLevel} Loudness=${cfg.preDsp.loudnessEnabled} LoudnessNorm=${cfg.preDsp.loudnessNormEnabled}(${cfg.preDsp.loudnessNormMode}/${cfg.preDsp.loudnessNormTargetLufs.roundToInt()}LUFS) NOS=${cfg.preDsp.nosSincComp}")
            sb.appendLine("  UPnP=${st.upnpEnabled} Endpoint=${st.upnpEndpoint.ifBlank { "-" }}")
            val battIgnored = try {
                val pm = ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
                pm.isIgnoringBatteryOptimizations(ctx.packageName)
            } catch (_: Throwable) { false }
            sb.appendLine("  BatteryOptIgnored=$battIgnored")
            sb.appendLine("  RealtimeQoS=${AurallisNative.nativeGetLastQoSStatus()}")
            if (liveUsbSnapshot != null) {
                sb.appendLine("  PreStopUSB=$liveUsbSnapshot")
            }

            val usbDac = UsbAudioManager.findAudioDac(ctx)
            sb.appendLine("\n[USB DAC & Policy]")
            if (usbDac != null) {
                val quirk = UsbDacQuirksRepository.findQuirk(ctx, usbDac.vidPid)
                val wantNativeDsd = cfg.outputMode in setOf(OutputMode.NATIVE_DSD64, OutputMode.NATIVE_DSD128, OutputMode.NATIVE_DSD256)
                val wantDop = cfg.outputMode in setOf(OutputMode.DOP_DSD64, OutputMode.DOP_DSD128, OutputMode.DOP_DSD256)
                val policy = UsbDacQuirksRepository.resolvePolicy(cfg.usbOverride, quirk, wantNativeDsd, wantDop)
                sb.appendLine("  Name       : ${usbDac.displayName}")
                sb.appendLine("  VID:PID    : ${usbDac.vidPid} (permission=${usbDac.hasPermission})")
                sb.appendLine("  Quirk      : ${quirk?.let { "${it.name} [pack=${it.dsdPacking.id}, altDsd=${it.altSettingDsd ?: "auto"}, dopMax=${it.dopMaxRateHz ?: "auto"}]" } ?: "(none)"}")
                sb.appendLine("  ManualOvr  : ${cfg.usbOverride.summaryText()}")
                sb.appendLine("  Policy     : ${policy.sourceSummary} -> alt=${policy.overrideAltSetting} pack=${policy.dsdPacking.id} dopAlign=${policy.dopAlignment.id} maxRate=${policy.maxRateHz}")
                sb.appendLine("  LastNegot  : ${lastUsbNegotiationSummary ?: "(not opened yet)"}")

                if (usbDac.hasPermission) {
                    val conn = UsbAudioManager.openDevice(ctx, usbDac.device)
                    if (conn != null) {
                        try {
                            val raw = conn.rawDescriptors
                            if (raw != null) {
                                sb.append(AurallisNative.nativeUsbProbe(conn.fileDescriptor, raw))
                            } else {
                                sb.appendLine("  [Direct UAC2 USB] rawDescriptors is null")
                            }
                        } catch (t: Throwable) {
                            sb.appendLine("  [Direct UAC2 USB] probe exception: ${t.message}")
                        } finally {
                            conn.close()
                        }
                    } else {
                        sb.appendLine("  [Direct UAC2 USB] UsbManager.openDevice() returned null")
                    }
                } else {
                    sb.appendLine("  [Direct UAC2 USB] 権限未許可（「USB 許可」をタップしてから再実行してください）")
                }
            } else {
                sb.appendLine("  (USB DAC 未接続)")
            }

            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()

            val outs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            sb.appendLine("\n[Android Output Devices]")
            for (d in outs) {
                val rates = d.sampleRates.joinToString(",")
                val encs = d.encodings.joinToString(",") { encodingName(it) }
                val isUsb = d.type == AudioDeviceInfo.TYPE_USB_DEVICE || d.type == AudioDeviceInfo.TYPE_USB_HEADSET
                sb.appendLine("  id=${d.id} type=${d.type}${if (isUsb) "(USB)" else ""} name=${d.productName} rates=[$rates] enc=[$encs]")
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                sb.appendLine("\n[Android 14+ USB MixerAttributes]")
                var anyUsb = false
                for (d in outs) {
                    if (d.type == AudioDeviceInfo.TYPE_USB_DEVICE || d.type == AudioDeviceInfo.TYPE_USB_HEADSET) {
                        anyUsb = true
                        val list = try { am.getSupportedMixerAttributes(d) } catch (_: Throwable) { emptyList() }
                        if (list.isEmpty()) {
                            sb.appendLine("  ${d.productName}: (none advertised)")
                        } else {
                            for (m in list) {
                                val beh = if (m.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT) "BIT_PERFECT" else "DEFAULT"
                                sb.appendLine("  ${d.productName}: $beh ${m.format.sampleRate}Hz ${encodingName(m.format.encoding)}")
                            }
                        }
                    }
                }
                if (!anyUsb) sb.appendLine("  (USB DAC 未接続)")
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                sb.appendLine("\n[Direct Profiles]")
                val profs = try { am.getDirectProfilesForAttributes(attrs) } catch (_: Throwable) { emptyList() }
                if (profs.isEmpty()) {
                    sb.appendLine("  (none)")
                } else {
                    for (p in profs) {
                        sb.appendLine("  ${encodingName(p.format)} rates=${p.sampleRates.joinToString(",")}")
                    }
                }
            }

            val fiioCaps = FiioDapSupport.detect()
            _uiState.update {
                it.copy(fiioDapCapabilities = fiioCaps)
            }
            sb.appendLine("\n[FiiO DAP Native DSD Protocol]")
            sb.append(fiioCaps.diagnosticSummary())
            if (fiioCaps.dsdNativeSupported) {
                val testRates = listOf(64, 128, 256).filter { it <= fiioCaps.maxDsdRate }
                for (dsdMult in testRates) {
                    val sr = FiioDapSupport.audioTrackSampleRateForDsd(dsdMult) ?: continue
                    val probeRes = probeFiioDsdTrack(attrs, sr, fiioCaps.audioTrackDsdFormat)
                    sb.appendLine("  Probe DSD$dsdMult (${sr}Hz fmt=${fiioCaps.audioTrackDsdFormat}): $probeRes")
                }
            }

            sb.appendLine("\n[Java AudioTrack Direct Probe]")
            val probeRates = buildList {
                add(176400)
                add(192000)
                add(352800)
                add(384000)
                if (fiioCaps.maxPcmSampleRate >= 768000) {
                    add(705600)
                    add(768000)
                }
            }
            for (r in probeRates) {
                val enc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) AudioFormat.ENCODING_PCM_32BIT else AudioFormat.ENCODING_PCM_FLOAT
                val res = probeJavaTrack(attrs, r, enc)
                sb.appendLine("  ${r}Hz (${encodingName(enc)}): $res")
            }

            sb.appendLine()
            sb.append(AurallisNative.nativeProbeAlsa())

            sb.appendLine("\n[Last Direct UAC2 USB Telemetry (1s x 60s)]")
            sb.append(AurallisNative.nativeUsbGetLastTelemetryHistory())

            sb.appendLine("\n[Last Live Playback Telemetry (1s x 60s)]")
            sb.append(dumpPlaybackTelemetry())

            sb.appendLine("\n[Recent Internal Event Log]")
            sb.append(DiagnosticLogger.dumpRecentLines())

            _uiState.update { it.copy(audioDiagReport = sb.toString().trimEnd()) }
            DiagnosticLogger.log("DIAG", "Diagnostics report generated (${sb.length} chars)")
        }, "AurallisAudioDiag").start()
    }

    private fun probeJavaTrack(attrs: AudioAttributes, rate: Int, enc: Int): String {
        return try {
            val t = tryCreateAudioTrack(attrs, rate, enc, null)
            if (t != null) {
                val actual = t.sampleRate
                val sink = AudioTrackSink(t)
                var writeRes = 0
                var routed = "-"
                try {
                    t.play()
                    val bytesPerFrame = when (enc) {
                        AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_32BIT -> 8
                        AudioFormat.ENCODING_PCM_24BIT_PACKED -> 6
                        else -> 4
                    }
                    val silence = ByteArray(64 * bytesPerFrame)
                    writeRes = sink.write(silence, 0, silence.size)
                    routed = sink.routedDeviceSummary()
                } catch (e: Throwable) {
                    writeRes = -999
                    routed = "err:${e.message}"
                } finally {
                    sink.close()
                }
                if (writeRes > 0) {
                    "OK (actual=${actual}Hz, write=${writeRes}B, routed=$routed)"
                } else {
                    "WRITE_FAILED (actual=${actual}Hz, write=$writeRes, routed=$routed)"
                }
            } else {
                "FAILED"
            }
        } catch (e: Throwable) {
            "ERR: ${e.message}"
        }
    }

    private fun probeFiioDsdTrack(attrs: AudioAttributes, rate: Int, fiioFormat: Int): String {
        return try {
            val t = tryCreateFiioDsdAudioTrack(attrs, rate, fiioFormat)
            if (t != null) {
                val actual = t.sampleRate
                val sink = AudioTrackSink(t, isFiioDsd = true, fiioSampleRate = actual)
                var writeRes = 0
                var routed = "-"
                try {
                    t.play()
                    val silence = ByteArray(64 * FiioDapSupport.BYTES_PER_FRAME) { FiioDapSupport.DSD_SILENCE_BYTE }
                    writeRes = sink.write(silence, 0, silence.size)
                    routed = sink.routedDeviceSummary()
                } catch (e: Throwable) {
                    writeRes = -999
                    routed = "err:${e.message}"
                } finally {
                    sink.close()
                }
                if (writeRes > 0) {
                    "OK (actual=${actual}Hz, write=${writeRes}B, routed=$routed)"
                } else {
                    "WRITE_FAILED (actual=${actual}Hz, write=$writeRes, routed=$routed)"
                }
            } else {
                "FAILED"
            }
        } catch (e: Throwable) {
            "ERR: ${e.message}"
        }
    }

    fun addSingleUri(context: Context, uri: Uri) {
        init(context)
        val name = queryDisplayName(context, uri)
        val ext = name.substringAfterLast('.', "")
        val title = name.substringBeforeLast('.')
        val item = TrackItem(uri = uri, title = title, fileName = name, extension = ext)
        val list = _uiState.value.tracks + item
        _uiState.update { it.copy(tracks = list, errorMessage = null) }
        playIndex(list.lastIndex, queueIndices = listOf(list.lastIndex))
    }

    fun loadFolderTree(context: Context, treeUri: Uri, persist: Boolean = true) {
        init(context)
        val uriStr = treeUri.toString()
        val root = DocumentFile.fromTreeUri(context, treeUri)
        val rootName = root?.name?.takeIf { it.isNotBlank() } ?: "選択フォルダ"
        val existing = _uiState.value.localFolders.firstOrNull { it.uriString == uriStr }
        val folder = existing?.copy(label = rootName, enabled = true)
            ?: LocalFolderConfig(
                id = "dir_" + UUID.randomUUID().toString().take(8),
                uriString = uriStr,
                label = rootName,
                enabled = true
            )
        val nextFolders = if (existing != null) {
            _uiState.value.localFolders.map { if (it.id == existing.id) folder else it }
        } else {
            _uiState.value.localFolders + folder
        }
        _uiState.update { it.copy(localFolders = nextFolders) }
        if (persist) {
            persistLocalFolders(context, nextFolders)
        }
        rescanLocalFolder(context, folder.id)
    }

    /**
     * Edits metadata tags on one or more local non-CUE audio files (single track or album batch).
     * Safely writes embedded tags directly to local FLAC/MP3/DSF/WAV/AIFF when writable,
     * persists an override fallback otherwise, and refreshes the in-memory library & NDJSON cache.
     */
    fun editLocalTracksMetadata(
        context: Context,
        targets: List<TrackItem>,
        req: MetadataEditRequest,
        onComplete: (String) -> Unit
    ) {
        val editable = targets.filter { !it.isSmb && !it.isCueTrack }
        if (editable.isEmpty()) {
            onComplete("編集できるローカル楽曲がありません")
            return
        }
        val appCtx = context.applicationContext
        Thread({
            try {
                // If one of the target URIs is currently being decoded, pause/stop briefly to avoid inode truncation glitches
                val stBefore = _uiState.value
                val playingTrack = stBefore.tracks.getOrNull(stBefore.currentIndex)
                val targetUris = editable.map { it.uri.toString() }.toSet()
                val resumePlaying = stBefore.isPlaying && playingTrack != null && playingTrack.uri.toString() in targetUris
                val resumeKey = playingTrack?.stableKey
                val resumePos = currentTrackPosSec.get()
                val resumeWasPaused = stBefore.isPaused
                if (resumePlaying) {
                    keepUsbOpenForSwitch.set(true)
                    stopInternal(clearState = false)
                }

                var wroteFileCount = 0
                var fallbackCount = 0
                var lastMessage = ""
                val updatedByKey = HashMap<String, TrackItem>(editable.size)
                val updatedByUri = HashMap<String, TrackItem>(editable.size)
                val touchedSources = LinkedHashSet<String>()

                for (t in editable) {
                    val outcome = AudioTagEditor.writeToLocalUri(appCtx, t.uri, t.extension, req)
                    val updated = AudioTagEditor.applyRequestToTrack(t, req)
                    if (outcome.writtenToFile) {
                        wroteFileCount++
                        AudioTagEditor.clearOverride(appCtx, updated.stableKey)
                    } else {
                        fallbackCount++
                        AudioTagEditor.saveOverride(appCtx, updated.stableKey, updated)
                    }
                    lastMessage = outcome.message
                    updatedByKey[t.stableKey] = updated
                    updatedByUri[t.uri.toString()] = updated
                    if (t.sourceId.isNotBlank()) touchedSources.add(t.sourceId)
                }

                for (srcId in touchedSources) {
                    val list = sourceTracksCache[srcId] ?: continue
                    val nextList = list.map { cur ->
                        val rep = updatedByKey[cur.stableKey] ?: updatedByUri[cur.uri.toString()]
                        if (rep != null && !cur.isCueTrack) {
                            cur.copy(
                                title = rep.title,
                                artist = rep.artist,
                                album = rep.album,
                                albumArtist = rep.albumArtist,
                                trackNumber = rep.trackNumber,
                                discNumber = rep.discNumber,
                                year = rep.year,
                                genre = rep.genre,
                                tagsLoaded = true
                            )
                        } else cur
                    }
                    sourceTracksCache[srcId] = nextList
                    if (srcId != MEDIA_STORE_SOURCE_ID) {
                        SmbClientManager.saveTrackIndexCache(appCtx, srcId, nextList)
                    }
                }

                rebuildMergedLibrary(triggerHiResBackfill = false)

                if (resumePlaying && resumeKey != null) {
                    val idxNow = _uiState.value.tracks.indexOfFirst { it.stableKey == resumeKey }
                    if (idxNow >= 0) {
                        playIndex(idxNow, startAtSec = resumePos)
                        if (resumeWasPaused) {
                            pausedFlag.set(true)
                            _uiState.update { it.copy(isPaused = true) }
                        }
                    }
                } else if (stBefore.isPlaying) {
                    updateServiceNotification(appCtx)
                }

                val summary = when {
                    editable.size == 1 -> lastMessage
                    wroteFileCount == editable.size -> "${wroteFileCount} 曲のファイル本体とライブラリを更新しました"
                    wroteFileCount > 0 -> "${wroteFileCount} 曲をファイル書込・${fallbackCount} 曲をライブラリ更新しました"
                    else -> "${fallbackCount} 曲のライブラリ表示を更新しました（ファイル書込権限なし）"
                }
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    onComplete(summary)
                }
            } catch (t: Throwable) {
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    onComplete("メタ情報の更新に失敗しました: ${t.message ?: t.javaClass.simpleName}")
                }
            }
        }, "AurallisTagEdit").start()
    }

    private fun scanLocalFolderTracks(
        context: Context,
        folder: LocalFolderConfig,
        onProgress: (Int) -> Unit = {}
    ): List<TrackItem> {
        val root = DocumentFile.fromTreeUri(context, Uri.parse(folder.uriString)) ?: return emptyList()
        val rootName = root.name?.takeIf { it.isNotBlank() } ?: folder.label
        val found = ArrayList<TrackItem>(1024)
        val supported = setOf("wav", "wave", "flac", "dsf", "dff", "aif", "aiff", "aifc", "mp3", "m4a", "aac", "ogg", "opus")
        val imageExts = setOf("jpg", "jpeg", "png", "webp", "bmp")
        val coverPriority = listOf(
            "cover.jpg", "cover.jpeg", "cover.png", "cover.webp",
            "folder.jpg", "folder.jpeg", "folder.png", "folder.webp",
            "front.jpg", "front.jpeg", "front.png", "jacket.jpg", "jacket.png",
            "album.jpg", "album.png", "artwork.jpg", "artwork.png"
        )
        val probeDeadlineMs = System.currentTimeMillis() + 15000L
        var lastProgMs = 0L

        data class Node(val dir: DocumentFile, val depth: Int, val relSegs: List<String>)
        val stack = ArrayDeque<Node>()
        stack.addLast(Node(root, 0, emptyList()))

        while (stack.isNotEmpty()) {
            val node = stack.removeLast()
            if (node.depth > 32) continue
            val files = try {
                node.dir.listFiles().sortedBy { it.name?.lowercase() ?: "" }
            } catch (_: Throwable) {
                continue
            }
            val subDirs = ArrayList<Pair<DocumentFile, String>>()
            val audioFiles = ArrayList<Pair<DocumentFile, String>>()
            val cueFiles = ArrayList<Pair<DocumentFile, String>>()
            var bestCoverUri: Uri? = null
            var bestCoverRank = Int.MAX_VALUE

            for (f in files) {
                if (f.isDirectory) {
                    val subName = f.name?.takeIf { it.isNotBlank() } ?: continue
                    subDirs.add(f to subName)
                } else if (f.isFile) {
                    val name = f.name ?: continue
                    if (name.startsWith("._") || name.startsWith(".")) continue
                    val lower = name.lowercase()
                    val ext = lower.substringAfterLast('.', "")
                    if (ext in supported) {
                        audioFiles.add(f to name)
                    } else if (ext == "cue") {
                        cueFiles.add(f to name)
                    } else if (ext in imageExts) {
                        val exactRank = coverPriority.indexOf(lower)
                        val rank = when {
                            exactRank >= 0 -> exactRank
                            lower.contains("cover") || lower.contains("folder") || lower.contains("front") || lower.contains("jacket") || lower.contains("album") -> 100
                            else -> 200
                        }
                        if (rank < bestCoverRank) {
                            bestCoverRank = rank
                            bestCoverUri = f.uri
                        }
                    }
                }
            }

            val folderCoverStr = bestCoverUri?.toString()
            val curFolder = node.relSegs.lastOrNull() ?: rootName
            val (inferredFolderAlbum, inferredFolderArtist) = AudioTagReader.inferAlbumAndArtistFromPath(node.relSegs, rootName)
            val probedByExt = HashMap<String, Pair<Int, Int>>()
            val folderTracks = ArrayList<TrackItem>(audioFiles.size)
            val embeddedCueByFile = HashMap<String, String>()
            val trackNumRegex = Regex("^(\\d{1,3})[.\\-_\\s]+(.+)$")

            for ((f, name) in audioFiles) {
                val ext = name.substringAfterLast('.', "").lowercase()
                val rawStem = name.substringBeforeLast('.')
                val fallbackTitle = AudioTagReader.cleanFilenameTitle(name).ifBlank { rawStem }
                val parsedTrackNum = trackNumRegex.find(rawStem.trim())?.groupValues?.get(1)?.toIntOrNull() ?: 0
                val tags = AudioTagReader.readFromUri(context, f.uri, ext)
                if (tags.embeddedCueSheet.isNotBlank()) {
                    embeddedCueByFile[name.lowercase()] = tags.embeddedCueSheet
                }
                val (sr, bps) = when {
                    tags.sampleRate > 0 || tags.bitsPerSample > 0 -> tags.sampleRate to tags.bitsPerSample
                    ext in AudioHeaderProbe.DSD_EXTS -> 88200 to 1
                    ext in AudioHeaderProbe.PROBABLE_HIRES_EXTS -> {
                        probedByExt.getOrPut(ext) {
                            if (System.currentTimeMillis() < probeDeadlineMs) {
                                probeAudioHeaderFast(context, f.uri, ext)
                            } else {
                                0 to 0
                            }
                        }
                    }
                    else -> 0 to 0
                }
                val resolvedAlbum = tags.album.ifBlank { inferredFolderAlbum.ifBlank { curFolder } }
                val (_, resolvedFolderArtist) = AudioTagReader.inferAlbumAndArtistFromPath(node.relSegs, rootName, resolvedAlbum)
                val resolvedArtist = tags.artist.ifBlank {
                    tags.albumArtist.ifBlank {
                        resolvedFolderArtist.ifBlank { inferredFolderArtist }
                    }
                }
                folderTracks.add(
                    TrackItem(
                        uri = f.uri,
                        title = tags.title.ifBlank { fallbackTitle },
                        artist = resolvedArtist,
                        album = resolvedAlbum,
                        albumArtist = tags.albumArtist,
                        fileName = name,
                        extension = ext,
                        folderName = curFolder,
                        relativePath = node.relSegs,
                        trackNumber = if (tags.trackNumber > 0) tags.trackNumber else parsedTrackNum,
                        discNumber = tags.discNumber,
                        year = tags.year,
                        genre = tags.genre,
                        durationMs = tags.durationMs,
                        sampleRate = sr,
                        bitsPerSample = bps,
                        localCoverUri = folderCoverStr,
                        tagsLoaded = true,
                        sourceId = folder.id
                    )
                )
            }

            // Expand external .cue sheets first, then embedded FLAC CUESHEET comments
            val claimedLower = HashSet<String>()
            if (cueFiles.isNotEmpty() && folderTracks.isNotEmpty()) {
                for ((cueDoc, cueName) in cueFiles) {
                    val cueBytes = try {
                        context.contentResolver.openInputStream(cueDoc.uri)?.use { inp ->
                            val baos = java.io.ByteArrayOutputStream(4096)
                            val buf = ByteArray(4096)
                            var total = 0
                            while (total < 4 * 1024 * 1024) {
                                val n = inp.read(buf)
                                if (n <= 0) break
                                baos.write(buf, 0, n)
                                total += n
                            }
                            baos.toByteArray()
                        }
                    } catch (_: Throwable) {
                        null
                    } ?: continue
                    val res = CueSheetParser.parseBytes(
                        bytes = cueBytes,
                        cueFileName = cueName,
                        cueSourceId = cueDoc.uri.toString(),
                        folderAudioTracks = folderTracks
                    )
                    if (res.cueTracks.isNotEmpty()) {
                        found.addAll(res.cueTracks)
                        claimedLower.addAll(res.claimedFileNamesLower)
                    }
                }
            }
            for (t in folderTracks) {
                val low = t.fileName.lowercase()
                if (low in claimedLower) continue
                val embCue = embeddedCueByFile[low]
                if (!embCue.isNullOrBlank()) {
                    val res = CueSheetParser.parseText(
                        cueText = embCue,
                        cueFileName = t.fileName,
                        cueSourceId = t.uri.toString(),
                        folderAudioTracks = listOf(t),
                        forcedBackingTrack = t
                    )
                    if (res.cueTracks.size >= 2) {
                        found.addAll(res.cueTracks)
                        continue
                    }
                }
                found.add(t)
            }
            val now = System.currentTimeMillis()
            if (now - lastProgMs >= 200L) {
                lastProgMs = now
                onProgress(found.size)
            }
            for (i in subDirs.lastIndex downTo 0) {
                val (subDir, subName) = subDirs[i]
                stack.addLast(Node(subDir, node.depth + 1, node.relSegs + subName))
            }
        }
        onProgress(found.size)
        return AudioTagEditor.applyOverrides(context, found)
    }

    private fun queryMediaStoreTracks(context: Context): List<TrackItem> {
        val found = ArrayList<TrackItem>(1024)
        val probeDeadlineMs = System.currentTimeMillis() + 15000L
        val probedByAlbumExt = HashMap<String, Pair<Int, Int>>()
        val projection = buildList {
            add(MediaStore.Audio.Media._ID)
            add(MediaStore.Audio.Media.TITLE)
            add(MediaStore.Audio.Media.ARTIST)
            add(MediaStore.Audio.Media.ALBUM)
            add(MediaStore.Audio.Media.ALBUM_ID)
            add(MediaStore.Audio.Media.TRACK)
            add(MediaStore.Audio.Media.DURATION)
            add(MediaStore.Audio.Media.DISPLAY_NAME)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                add(MediaStore.Audio.Media.BUCKET_DISPLAY_NAME)
                add(MediaStore.Audio.Media.RELATIVE_PATH)
            }
        }.toTypedArray()
        val selection = "${MediaStore.Audio.Media.IS_MUSIC} != 0"
        val sortOrder = "${MediaStore.Audio.Media.ALBUM} ASC, ${MediaStore.Audio.Media.TRACK} ASC"
        context.contentResolver.query(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            projection,
            selection,
            null,
            sortOrder
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
            val titleCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
            val artistCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
            val albumCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
            val albumIdCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM_ID)
            val trackCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TRACK)
            val durCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
            val bucketCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                cursor.getColumnIndex(MediaStore.Audio.Media.BUCKET_DISPLAY_NAME)
            } else -1
            val relCol = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                cursor.getColumnIndex(MediaStore.Audio.Media.RELATIVE_PATH)
            } else -1
            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                val contentUri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
                val fileName = cursor.getString(nameCol) ?: "track"
                val title = cursor.getString(titleCol)?.takeIf { it.isNotBlank() } ?: fileName.substringBeforeLast('.')
                val artist = cursor.getString(artistCol)?.takeIf { it != "<unknown>" } ?: ""
                val album = cursor.getString(albumCol)?.takeIf { it != "<unknown>" } ?: ""
                val albumId = cursor.getLong(albumIdCol)
                val trackNum = cursor.getInt(trackCol)
                val durMs = cursor.getLong(durCol)
                val folder = if (bucketCol >= 0) cursor.getString(bucketCol) ?: "" else ""
                val relStr = if (relCol >= 0) cursor.getString(relCol) ?: "" else ""
                val relSegs = relStr.split('/').map { it.trim() }.filter { it.isNotEmpty() }
                    .ifEmpty { if (folder.isNotBlank()) listOf(folder) else emptyList() }
                val ext = fileName.substringAfterLast('.', "").lowercase()
                val (sr, bps) = when {
                    ext in AudioHeaderProbe.DSD_EXTS -> 88200 to 1
                    ext in AudioHeaderProbe.PROBABLE_HIRES_EXTS -> {
                        val aKey = "${album.ifBlank { folder }}|$ext"
                        probedByAlbumExt.getOrPut(aKey) {
                            if (System.currentTimeMillis() < probeDeadlineMs) {
                                probeAudioHeaderFast(context, contentUri, ext)
                            } else {
                                0 to 0
                            }
                        }
                    }
                    else -> 0 to 0
                }
                found.add(
                    TrackItem(
                        uri = contentUri,
                        title = title,
                        artist = artist,
                        album = album,
                        fileName = fileName,
                        extension = ext,
                        albumId = albumId,
                        folderName = folder.ifBlank { album.ifBlank { "Music" } },
                        relativePath = relSegs,
                        trackNumber = trackNum,
                        durationMs = durMs,
                        sampleRate = sr,
                        bitsPerSample = bps,
                        tagsLoaded = true,
                        sourceId = MEDIA_STORE_SOURCE_ID
                    )
                )
            }
        }
        return AudioTagEditor.applyOverrides(context, found)
    }

    fun loadFromMediaStore(context: Context) {
        init(context)
        context.getSharedPreferences("aurallis_prefs", Context.MODE_PRIVATE).edit()
            .putBoolean("mediaStoreEnabled", true)
            .apply()
        _uiState.update {
            it.copy(
                mediaStoreEnabled = true,
                isScanning = true,
                scanStatusMessage = "端末ライブラリをスキャン中...",
                errorMessage = null
            )
        }
        Thread({
            try {
                val found = queryMediaStoreTracks(context)
                sourceTracksCache[MEDIA_STORE_SOURCE_ID] = found
                rebuildMergedLibrary(
                    clearScan = true,
                    error = if (found.isEmpty()) "端末ライブラリに曲が見つかりませんでした（左上 ≡ メニューからフォルダを直接選択できます）" else null
                )
            } catch (e: Throwable) {
                _uiState.update { it.copy(isScanning = false, scanStatusMessage = null, errorMessage = "ライブラリ読込エラー: ${e.message}") }
            }
        }, "AurallisMediaScan").start()
    }

    private fun probeAudioHeaderFast(context: Context, uri: Uri, ext: String): Pair<Int, Int> {
        return AudioHeaderProbe.probeUri(context, uri, ext)
    }

    private fun queryDisplayName(context: Context, uri: Uri): String {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) return c.getString(idx) ?: "audio"
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "audio"
    }

    // ---- Live DSP Control ----

    fun updateVolume(volumeDb: Double, muted: Boolean = _settings.value.muted) {
        val maxVol = _settings.value.maxVolumeDb
        val clamped = volumeDb.coerceIn(-99.0, maxVol)
        _settings.update { it.copy(volumeDb = clamped, muted = muted) }
        saveSettings(_settings.value)
        saveConnectedDacProfile()
        if (nativeHandle != 0L) {
            AurallisNative.nativeSetVolume(nativeHandle, clamped, muted)
        }
        if (UpnpAvRenderer.isRunning) UpnpAvRenderer.notifyStateChanged()
    }

    fun updateMaxVolume(maxVolumeDb: Double) {
        val newMax = maxVolumeDb.coerceIn(-40.0, 0.0)
        val cur = _settings.value
        val clampedVol = cur.volumeDb.coerceAtMost(newMax)
        _settings.update { it.copy(maxVolumeDb = newMax, volumeDb = clampedVol) }
        saveSettings(_settings.value)
        saveConnectedDacProfile()
        if (nativeHandle != 0L) {
            AurallisNative.nativeSetMaxVolume(nativeHandle, newMax)
            if (clampedVol != cur.volumeDb) {
                AurallisNative.nativeSetVolume(nativeHandle, clampedVol, cur.muted)
            }
        }
    }

    fun updateOrganic(organic: OrganicSettings) {
        _settings.update { it.copy(organic = organic) }
        saveSettings(_settings.value)
        pushLiveAmp(organic)
    }

    private fun pushLiveAmp(organic: OrganicSettings) {
        if (nativeHandle != 0L) {
            AurallisNative.nativeSetAmp(
                nativeHandle,
                organic.enabled,
                organic.topology.id,
                organic.drive,
                organic.iron,
                organic.harmonic,
                organic.voicing
            )
        }
    }

    fun updatePreDsp(preDsp: PreDspSettings) {
        _settings.update { it.copy(preDsp = preDsp) }
        savePreDsp(preDsp)
        // If user enabled Per-Track mode mid-playback and we haven't analyzed the current track yet, analyze asynchronously!
        if (preDsp.loudnessNormEnabled && preDsp.loudnessNormMode == LoudnessNormMode.TRACK &&
            !currentTrackIsStream && currentTrackLoudness == null
        ) {
            val st = _uiState.value
            val curTrack = if (st.isPlaying && !st.upnpEnabled) st.tracks.getOrNull(st.currentIndex) else null
            val ctx = appContext
            if (curTrack != null && ctx != null) {
                val trackKey = curTrack.stableKey
                Thread({
                    val measured = TrackLoudnessAnalyzer.analyzeTrack(ctx, curTrack)
                    if (measured != null && currentTrackKeyForLoudness == trackKey) {
                        currentTrackLoudness = measured
                        pushLivePreDsp(_settings.value.preDsp)
                    }
                }, "AurallisTrackNorm").apply {
                    isDaemon = true
                    start()
                }
            }
        }
        pushLivePreDsp(preDsp)
    }

    private fun pushLivePreDsp(p: PreDspSettings) {
        if (nativeHandle == 0L) return
        val n = p.bands.size
        val trackInfo = currentTrackLoudness
        val effectiveNormMode = when {
            p.loudnessNormMode == LoudnessNormMode.DYNAMIC -> 1
            currentTrackIsStream -> 1 // UPnP live streams cannot be pre-scanned -> graceful dynamic fallback
            else -> 0
        }
        val trackGainDb = if (effectiveNormMode == 0 && trackInfo != null) {
            TrackLoudnessAnalyzer.computeTrackGainDb(trackInfo, p.loudnessNormTargetLufs)
        } else {
            0.0
        }
        AurallisNative.nativeSetPreDsp(
            nativeHandle,
            p.peqEnabled,
            p.peqPreampDb,
            BooleanArray(n) { p.bands[it].enabled },
            IntArray(n) { p.bands[it].type },
            DoubleArray(n) { p.bands[it].freqHz },
            DoubleArray(n) { p.bands[it].gainDb },
            DoubleArray(n) { p.bands[it].q },
            p.crossfeedMode,
            p.crossfeedLevel,
            p.loudnessEnabled,
            p.loudnessBassDb,
            p.loudnessTrebleDb,
            p.loudnessVolRefDb,
            p.loudnessNormEnabled,
            effectiveNormMode,
            p.loudnessNormTargetLufs,
            trackGainDb,
            p.nosSincComp,
            p.balanceDb,
            p.invertPolarity
        )
    }

    fun updatePipelineSettings(transform: (DspSettings) -> DspSettings) {
        _settings.update(transform)
        saveSettings(_settings.value)
        saveConnectedDacProfile()
        // Only seamlessly apply live if ACTIVELY playing (NEVER unpause or auto-start when paused/stopped!)
        // If currently paused, defer reopening until the user presses Resume so mode/rate changes always take effect!
        val st = _uiState.value
        if (st.isPlaying && !st.isPaused) {
            pendingPipelineReopen.set(false)
            val upnp = activeUpnpTrack
            if (st.upnpEnabled && upnp != null) {
                playUpnpStream(upnp, startAtSec = currentTrackPosSec.get())
            } else if (!st.upnpEnabled && st.currentIndex in st.tracks.indices) {
                playIndex(st.currentIndex, startAtSec = currentTrackPosSec.get())
            }
        } else if (st.isPlaying && st.isPaused) {
            pendingPipelineReopen.set(true)
        }
    }

    // ---- Phase 3: UPnP AV Renderer (Mutually Exclusive with Built-In Player!) ----

    private val upnpBridge = object : UpnpAvRenderer.PlaybackBridge {
        override fun onUpnpSetUri(meta: UpnpTrackMetadata) {
            activeUpnpTrack = meta
            _uiState.update {
                it.copy(
                    upnpTrack = meta,
                    durationSec = meta.durationSec,
                    errorMessage = null
                )
            }
            appContext?.let { updateServiceNotification(it) }
        }

        override fun onUpnpPlay(meta: UpnpTrackMetadata) {
            playUpnpStream(meta, startAtSec = 0.0)
        }

        override fun onUpnpPause() {
            if (_uiState.value.isPlaying && !pausedFlag.get()) {
                setPausedState(true)
            }
        }

        override fun onUpnpResume() {
            if (_uiState.value.isPlaying && pausedFlag.get()) {
                appContext?.let { requestAudioFocus(it) }
                if (pendingPipelineReopen.getAndSet(false)) {
                    activeUpnpTrack?.let { playUpnpStream(it, startAtSec = currentTrackPosSec.get()) }
                } else {
                    setPausedState(false)
                }
            } else {
                activeUpnpTrack?.let { playUpnpStream(it, startAtSec = currentTrackPosSec.get()) }
            }
        }

        override fun onUpnpStop() {
            stopUpnpPlaybackOnly()
        }

        override fun onUpnpSeek(seconds: Double) {
            seekTo(seconds)
        }

        override fun onUpnpSetVolumePercent(percent: Int) {
            val p = percent.coerceIn(0, 100)
            val maxVol = _settings.value.maxVolumeDb
            val minVol = -60.0
            val targetDb = if (p <= 0) -99.0 else minVol + (p / 100.0) * (maxVol - minVol)
            // Preserve current mute state per UPnP AV RenderingControl spec!
            updateVolume(targetDb, muted = _settings.value.muted)
        }

        override fun onUpnpSetMute(muted: Boolean) {
            updateVolume(_settings.value.volumeDb, muted = muted)
        }

        override fun getUpnpVolumePercent(): Int {
            val vol = _settings.value.volumeDb
            val maxVol = _settings.value.maxVolumeDb
            val minVol = -60.0
            if (vol <= minVol || maxVol <= minVol) return 0
            return (((vol - minVol) / (maxVol - minVol)) * 100.0).roundToInt().coerceIn(0, 100)
        }

        override fun getUpnpMuted(): Boolean = _settings.value.muted

        override fun getUpnpTransportState(): String {
            val st = _uiState.value
            return when {
                !st.isPlaying -> "STOPPED"
                st.isPaused -> "PAUSED_PLAYBACK"
                else -> "PLAYING"
            }
        }

        override fun getUpnpPositionSec(): Double = currentTrackPosSec.get()

        override fun getUpnpDurationSec(): Double = _uiState.value.durationSec
    }

    fun setUpnpRendererEnabled(enabled: Boolean) {
        val ctx = appContext ?: return
        if (enabled == _uiState.value.upnpEnabled) return
        if (enabled) {
            // Strict mutual exclusion with built-in player: stop local playback first!
            keepUsbOpenForSwitch.set(false)
            stopInternal(clearState = true)
            parkedUsbOutput.getAndSet(null)?.let { parked ->
                try { parked.sink.close() } catch (_: Throwable) {}
            }
            activeUpnpTrack = null
            val ok = UpnpAvRenderer.start(ctx, upnpBridge)
            if (ok) {
                _settings.update { it.copy(upnpRendererEnabled = true) }
                _uiState.update {
                    it.copy(
                        upnpEnabled = true,
                        upnpEndpoint = UpnpAvRenderer.getCurrentEndpoint(),
                        upnpTrack = null,
                        inputInfo = "UPnP 待機中 (${UpnpAvRenderer.FRIENDLY_NAME})",
                        outputInfo = "-",
                        errorMessage = null
                    )
                }
                startForegroundService(ctx)
            } else {
                _uiState.update { it.copy(errorMessage = "UPnP レンダラーを起動できませんでした") }
            }
        } else {
            stopUpnpPlaybackOnly()
            UpnpAvRenderer.stop()
            activeUpnpTrack = null
            _settings.update { it.copy(upnpRendererEnabled = false) }
            _uiState.update {
                it.copy(
                    upnpEnabled = false,
                    upnpEndpoint = "",
                    upnpTrack = null,
                    inputInfo = trBg("停止中", "Stopped"),
                    outputInfo = "-"
                )
            }
            abandonAudioFocus(ctx)
            ctx.stopService(Intent(ctx, PlaybackService::class.java))
        }
    }

    private fun stopUpnpPlaybackOnly() {
        keepUsbOpenForSwitch.set(false)
        handedOverPreload.getAndSet(null)?.let { runCatching { it.decoder.close() } }
        stopInternal(clearState = true)
        parkedUsbOutput.getAndSet(null)?.let { parked ->
            try { parked.sink.close() } catch (_: Throwable) {}
        }
        if (_uiState.value.upnpEnabled) {
            _uiState.update { it.copy(inputInfo = "UPnP 待機中 (${UpnpAvRenderer.FRIENDLY_NAME})") }
            appContext?.let { updateServiceNotification(it) }
            UpnpAvRenderer.notifyStateChanged()
        }
    }

    private fun preflightDsdError(ctx: Context): String? {
        val cfg = _settings.value
        if (cfg.outputMode == OutputMode.PCM) return null
        val wantNativeDsd = cfg.outputMode in setOf(
            OutputMode.NATIVE_DSD64, OutputMode.NATIVE_DSD128, OutputMode.NATIVE_DSD256
        )
        val dac = if (cfg.useDirectUsbDriver) UsbAudioManager.findAudioDac(ctx) else null
        if (dac != null) {
            if (!dac.hasPermission) {
                return "USB DAC (${dac.displayName}) の直接アクセス権限が未許可です（許可するか、出力モードを PCM に変更してください）"
            }
            return null
        }

        // No external Direct USB DAC active: check FiiO DAP internal Native DSD protocol
        val fiioCaps = _uiState.value.fiioDapCapabilities
        if (fiioCaps.dsdNativeSupported) {
            if (wantNativeDsd) {
                val reqDsd = FiioDapSupport.dsdRateForMode(cfg.outputMode) ?: 64
                if (reqDsd <= fiioCaps.maxDsdRate) {
                    return null
                }
                return "この FiiO 端末は最大 DSD${fiioCaps.maxDsdRate} Native まで対応しています（出力モードを DSD${fiioCaps.maxDsdRate} 以下に変更してください）"
            }
            return trBg(
                "FiiO 内蔵 DAC で DSD 再生するには Native DSD モードを選択してください（DoP は USB DAC 専用です）",
                "Select Native DSD mode for FiiO internal DAC (DoP is USB DAC only)"
            )
        }

        if (!cfg.useDirectUsbDriver) {
            return trBg(
                "DSD / DoP 再生は「独自 UAC2 USB ドライバ」が有効な対応 USB DAC でのみ再生できます（本体スピーカー再生時は PCM へ変更してください）",
                "DSD / DoP requires a compatible USB DAC with Direct UAC2 Driver enabled (switch to PCM for speaker output)"
            )
        }
        return trBg(
            "DSD / DoP モードは本体スピーカーでは再生できません（対応 USB DAC を接続するか、出力モードを PCM に変更してください）",
            "DSD / DoP cannot play on device speakers (connect a compatible USB DAC or switch to PCM)"
        )
    }

    fun clearErrorMessage() {
        _uiState.update { it.copy(errorMessage = null) }
    }

    fun playUpnpStream(meta: UpnpTrackMetadata, startAtSec: Double = 0.0) {
        val ctx = appContext ?: return
        if (!_uiState.value.upnpEnabled) return
        preflightDsdError(ctx)?.let { msg ->
            DiagnosticLogger.log("USB", "Blocked UPnP DSD start: $msg")
            _uiState.update { it.copy(isPlaying = false, isPaused = false, errorMessage = msg) }
            return
        }
        activeUpnpTrack = meta
        handedOverPreload.getAndSet(null)?.let { runCatching { it.decoder.close() } }

        keepUsbOpenForSwitch.set(true)
        stopInternal(clearState = false)
        keepUsbOpenForSwitch.set(false)

        stopRequested.set(false)
        val sessionStop = AtomicBoolean(false)
        activeSessionStop.set(sessionStop)
        pausedFlag.set(false)
        pausedByTransientFocus = false
        resetMetersFlag = true
        pendingSeekSec.set(if (startAtSec > 0.05) startAtSec else null)
        currentTrackPosSec.set(startAtSec)

        requestAudioFocus(ctx)

        _uiState.update {
            it.copy(
                upnpTrack = meta,
                isPlaying = true,
                isPaused = false,
                positionSec = startAtSec,
                durationSec = meta.durationSec,
                usbUnderruns = 0L,
                usbShallowUnderruns = 0L,
                usbIoDrains = 0L,
                usbIsoErrors = 0L,
                usbMaxGapMs = 0L,
                usbMinInFlight = 0L,
                usbPrimedUrbs = 0L,
                usbRingFillMinMs = 0L,
                errorMessage = null
            )
        }
        startForegroundService(ctx)
        UpnpAvRenderer.notifyStateChanged()

        playThread = Thread({
            playbackLoop(ctx, track = null, trackIndex = -1, upnpMeta = meta, sessionStop = sessionStop)
        }, "AurallisPlayback").apply {
            start()
        }
    }

    // ---- Transport Control ----

    fun playIndex(index: Int, startAtSec: Double = 0.0, queueIndices: List<Int>? = null) {
        val ctx = appContext ?: return
        if (_uiState.value.upnpEnabled) {
            _uiState.update {
                it.copy(errorMessage = trBg("UPnP レンダラー起動中は内蔵プレーヤーと排他です（UPnP を停止してください）", "Stop UPnP Renderer to use the local player"))
            }
            return
        }
        val tracks = _uiState.value.tracks
        if (index !in tracks.indices) return
        preflightDsdError(ctx)?.let { msg ->
            DiagnosticLogger.log("USB", "Blocked DSD playback without eligible USB DAC: $msg")
            _uiState.update { it.copy(isPlaying = false, isPaused = false, errorMessage = msg) }
            return
        }
        val targetTrack = tracks[index]
        if (handedOverPreload.get()?.track?.stableKey != targetTrack.stableKey) {
            handedOverPreload.getAndSet(null)?.let { runCatching { it.decoder.close() } }
        }
        if (queueIndices != null && queueIndices.isNotEmpty()) {
            val keys = queueIndices.mapNotNull { tracks.getOrNull(it)?.stableKey }.distinct()
            activeQueueKeys = if (targetTrack.stableKey in keys) keys else listOf(targetTrack.stableKey) + keys
            queuePolicyVersion.incrementAndGet()
        } else {
            val curKeys = activeQueueKeys
            if (curKeys.isEmpty() || targetTrack.stableKey !in curKeys) {
                activeQueueKeys = buildAlbumQueueKeysForTrack(targetTrack, tracks)
                queuePolicyVersion.incrementAndGet()
            }
        }
        val queueSnapshot = activeQueueKeys
        val prevIdx = _uiState.value.currentIndex
        if (prevIdx in tracks.indices && prevIdx != index) {
            shuffleHistory.addLast(prevIdx)
            while (shuffleHistory.size > 64) shuffleHistory.removeFirst()
        }

        // Keep Direct USB stream seamlessly alive across track switches (avoids Alt-Setting/clock pops!)
        keepUsbOpenForSwitch.set(true)
        stopInternal(clearState = false)

        val track = tracks[index]
        keepUsbOpenForSwitch.set(false)
        stopRequested.set(false)
        val sessionStop = AtomicBoolean(false)
        activeSessionStop.set(sessionStop)
        pausedFlag.set(false)
        pausedByTransientFocus = false
        resetMetersFlag = true
        pendingSeekSec.set(if (startAtSec > 0.05) startAtSec else null)
        currentTrackPosSec.set(startAtSec)

        requestAudioFocus(ctx)

        _uiState.update {
            it.copy(
                activeQueueKeys = queueSnapshot,
                currentIndex = index,
                isPlaying = true,
                isPaused = false,
                positionSec = startAtSec,
                usbUnderruns = 0L,
                usbShallowUnderruns = 0L,
                usbIoDrains = 0L,
                usbIsoErrors = 0L,
                usbMaxGapMs = 0L,
                usbMinInFlight = 0L,
                usbPrimedUrbs = 0L,
                usbRingFillMinMs = 0L,
                errorMessage = null
            )
        }
        startForegroundService(ctx)

        playThread = Thread({
            playbackLoop(ctx, track, index, sessionStop = sessionStop)
        }, "AurallisPlayback").apply {
            start()
        }
    }

    fun addTracksToQueue(items: List<TrackItem>): Int {
        if (items.isEmpty()) return 0
        val st = _uiState.value
        val cur = activeQueueKeys.toMutableList()
        if (cur.isEmpty() && st.currentIndex in st.tracks.indices) {
            cur.add(st.tracks[st.currentIndex].stableKey)
        }
        val existing = cur.toHashSet()
        var added = 0
        for (item in items) {
            if (existing.add(item.stableKey)) {
                cur.add(item.stableKey)
                added++
            }
        }
        if (added > 0) {
            val nextKeys = cur.toList()
            activeQueueKeys = nextKeys
            queuePolicyVersion.incrementAndGet()
            _uiState.update { it.copy(activeQueueKeys = nextKeys) }
        }
        return added
    }

    fun removeQueueItemAt(pos: Int) {
        val cur = activeQueueKeys.toMutableList()
        if (pos !in cur.indices) return
        val removedKey = cur.removeAt(pos)
        val nextKeys = cur.toList()
        activeQueueKeys = nextKeys
        queuePolicyVersion.incrementAndGet()
        _uiState.update { it.copy(activeQueueKeys = nextKeys) }

        val st = _uiState.value
        val curPlayingKey = st.tracks.getOrNull(st.currentIndex)?.stableKey
        if (st.isPlaying && curPlayingKey == removedKey) {
            if (nextKeys.isEmpty()) {
                stop()
            } else {
                val nextKey = nextKeys[pos.coerceAtMost(nextKeys.lastIndex)]
                val nextIdx = st.tracks.indexOfFirst { it.stableKey == nextKey }
                if (nextIdx >= 0) playIndex(nextIdx) else stop()
            }
        }
    }

    fun moveQueueItem(fromPos: Int, toPos: Int) {
        val cur = activeQueueKeys.toMutableList()
        if (fromPos !in cur.indices || toPos !in cur.indices || fromPos == toPos) return
        val moved = cur.removeAt(fromPos)
        cur.add(toPos, moved)
        val nextKeys = cur.toList()
        activeQueueKeys = nextKeys
        queuePolicyVersion.incrementAndGet()
        _uiState.update { it.copy(activeQueueKeys = nextKeys) }
    }

    fun playQueueItemAt(pos: Int) {
        val key = activeQueueKeys.getOrNull(pos) ?: return
        val idx = _uiState.value.tracks.indexOfFirst { it.stableKey == key }
        if (idx >= 0) {
            playIndex(idx)
        }
    }

    private fun buildAlbumQueueKeysForTrack(target: TrackItem, tracks: List<TrackItem>): List<String> {
        val targetAlbumKey = target.album.ifBlank { target.folderName.ifBlank { "Single / Unknown" } }
        val sameAlbum = tracks
            .filter { t -> t.album.ifBlank { t.folderName.ifBlank { "Single / Unknown" } } == targetAlbumKey }
            .sortedWith(
                compareBy<TrackItem> {
                    if (it.discNumber > 0) it.discNumber else 0
                }.thenBy {
                    if (it.trackNumber > 0) it.trackNumber else Int.MAX_VALUE
                }.thenBy {
                    it.cueStartSec
                }.thenBy {
                    it.fileName.lowercase()
                }
            )
            .map { it.stableKey }
            .distinct()
        return if (target.stableKey in sameAlbum) sameAlbum else listOf(target.stableKey)
    }

    private fun resolveEffectiveQueue(tracks: List<TrackItem>, anchorIndex: Int = -1): List<Int> {
        if (tracks.isEmpty()) return emptyList()
        val indexByKey = HashMap<String, Int>(tracks.size * 2)
        for (i in tracks.indices) {
            indexByKey.putIfAbsent(tracks[i].stableKey, i)
        }
        val q = activeQueueKeys.mapNotNull { indexByKey[it] }
        if (q.isNotEmpty()) return q
        val anchorTrack = tracks.getOrNull(anchorIndex) ?: return emptyList()
        val albumKeys = buildAlbumQueueKeysForTrack(anchorTrack, tracks)
        activeQueueKeys = albumKeys
        return albumKeys.mapNotNull { indexByKey[it] }
    }

    private fun pickNextTrackIndex(currentIndex: Int, autoAdvance: Boolean): Int? {
        val st = _uiState.value
        if (st.tracks.isEmpty()) return null
        if (autoAdvance && st.repeatMode == RepeatMode.ONE) {
            return currentIndex
        }
        val queue = resolveEffectiveQueue(st.tracks, anchorIndex = currentIndex)
        if (queue.isEmpty()) return null
        if (st.shuffleEnabled) {
            if (queue.size == 1) {
                return if (!autoAdvance || st.repeatMode != RepeatMode.OFF) queue.first() else null
            }
            val candidates = queue.filter { it != currentIndex }
            return candidates[Random.nextInt(candidates.size)]
        }
        val pos = queue.indexOf(currentIndex)
        val nextPos = if (pos < 0) 0 else pos + 1
        return when {
            nextPos < queue.size -> queue[nextPos]
            !autoAdvance || st.repeatMode == RepeatMode.ALL -> queue.first()
            else -> null
        }
    }

    private fun setPausedState(nextPaused: Boolean) {
        pausedFlag.set(nextPaused)
        try {
            if (nextPaused) {
                activeSink?.pause()
            } else {
                val curSink = activeSink
                if (curSink is AudioTrackSink && curSink.isFiioDsd && nativeHandle != 0L) {
                    AurallisNative.nativeFadeIn(nativeHandle, 0.045)
                }
                curSink?.resume()
            }
        } catch (_: Throwable) {}
        _uiState.update { it.copy(isPaused = nextPaused) }
        appContext?.let { updateServiceNotification(it) }
        if (UpnpAvRenderer.isRunning) UpnpAvRenderer.notifyStateChanged()
    }

    fun togglePlayPause() {
        val st = _uiState.value
        if (st.upnpEnabled) {
            if (!st.isPlaying) {
                activeUpnpTrack?.let { playUpnpStream(it) }
                return
            }
            pausedByTransientFocus = false
            val nextPaused = !pausedFlag.get()
            if (!nextPaused) {
                appContext?.let { requestAudioFocus(it) }
                if (pendingPipelineReopen.getAndSet(false)) {
                    activeUpnpTrack?.let { playUpnpStream(it, startAtSec = currentTrackPosSec.get()) }
                    return
                }
            }
            setPausedState(nextPaused)
            return
        }
        if (!st.isPlaying) {
            pendingPipelineReopen.set(false)
            if (st.tracks.isNotEmpty()) {
                playIndex(if (st.currentIndex in st.tracks.indices) st.currentIndex else 0)
            }
            return
        }
        pausedByTransientFocus = false
        val nextPaused = !pausedFlag.get()
        if (!nextPaused) {
            appContext?.let { requestAudioFocus(it) }
            if (pendingPipelineReopen.getAndSet(false) && st.currentIndex in st.tracks.indices) {
                playIndex(st.currentIndex, startAtSec = currentTrackPosSec.get())
                return
            }
        }
        setPausedState(nextPaused)
    }

    fun nextTrack() {
        val st = _uiState.value
        if (st.upnpEnabled) return
        if (st.tracks.isEmpty()) return
        val next = pickNextTrackIndex(st.currentIndex, autoAdvance = false) ?: return
        playIndex(next)
    }

    fun prevTrack() {
        val st = _uiState.value
        if (st.upnpEnabled) return
        if (st.tracks.isEmpty()) return
        if (currentTrackPosSec.get() > 3.0 && st.currentIndex in st.tracks.indices) {
            seekTo(0.0)
            return
        }
        if (st.shuffleEnabled && shuffleHistory.isNotEmpty()) {
            val prev = shuffleHistory.removeLast()
            if (prev in st.tracks.indices) {
                playIndex(prev)
                return
            }
        }
        val queue = resolveEffectiveQueue(st.tracks, anchorIndex = st.currentIndex)
        if (queue.isEmpty()) return
        val pos = queue.indexOf(st.currentIndex)
        val prev = if (pos <= 0) queue.last() else queue[pos - 1]
        playIndex(prev)
    }

    fun seekTo(seconds: Double) {
        pendingSeekSec.set(seconds.coerceAtLeast(0.0))
        currentTrackPosSec.set(seconds.coerceAtLeast(0.0))
        _uiState.update { it.copy(positionSec = seconds.coerceAtLeast(0.0)) }
    }

    fun stop() {
        if (_uiState.value.upnpEnabled) {
            stopUpnpPlaybackOnly()
            return
        }
        keepUsbOpenForSwitch.set(false)
        handedOverPreload.getAndSet(null)?.let { runCatching { it.decoder.close() } }
        stopInternal(clearState = true)
        parkedUsbOutput.getAndSet(null)?.let { parked ->
            try { parked.sink.close() } catch (_: Throwable) {}
        }
        appContext?.let { ctx ->
            abandonAudioFocus(ctx)
            ctx.stopService(Intent(ctx, PlaybackService::class.java))
        }
    }

    private fun stopInternal(clearState: Boolean) {
        val wasPaused = pausedFlag.get()
        stopRequested.set(true)
        activeSessionStop.get().set(true)
        val curSink = activeSink
        val isSmoothFadeSink = curSink is DirectUsbSink ||
            (curSink is AudioTrackSink && curSink.isFiioDsd)
        // Do NOT hard-pause/flush DirectUsbSink or FiiO Native DSD before playbackLoop runs its clean 30ms fade-out + silence tail!
        if (!isSmoothFadeSink) {
            pausedFlag.set(false)
            try { curSink?.pause() } catch (_: Throwable) {}
            try { curSink?.flush() } catch (_: Throwable) {}
        } else if (wasPaused) {
            // Wake write() immediately if paused mid-write; keep paused state so it skips drain cleanly
            try { curSink?.abortWrite() } catch (_: Throwable) {}
        }
        playThread?.let { t ->
            if (t !== Thread.currentThread()) {
                try { t.join(2500) } catch (_: InterruptedException) {}
            }
        }
        pausedFlag.set(false)
        playThread = null
        if (clearState) {
            _uiState.update {
                it.copy(
                    isPlaying = false,
                    isPaused = false,
                    positionSec = 0.0,
                    inputInfo = trBg("停止中", "Stopped"),
                    inputBitrateInfo = "",
                    outputInfo = "-",
                    bitPerfectActive = false,
                    rtSpeed = 0.0,
                    usbUnderruns = 0L,
                    usbShallowUnderruns = 0L,
                    usbIoDrains = 0L,
                    usbIsoErrors = 0L,
                    usbMaxGapMs = 0L,
                    usbMinInFlight = 0L,
                    usbPrimedUrbs = 0L,
                    usbRingFillMinMs = 0L
                )
            }
            _telemetry.value = SpectrumTelemetry()
        }
    }

    private fun startForegroundService(ctx: Context) {
        val intent = Intent(ctx, PlaybackService::class.java).setAction(PlaybackService.ACTION_UPDATE)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(intent)
            } else {
                ctx.startService(intent)
            }
        } catch (_: Throwable) {
        }
    }

    private fun updateServiceNotification(ctx: Context) {
        startForegroundService(ctx)
    }

    // ---- AudioTrack Creation with Android 14+ Bit-Perfect USB Audio ----

    private data class OpenedOutput(
        val sink: AudioSink,
        val actualRate: Int,
        val nativeFormatCode: Int,
        val encodingLabel: String,
        val bitPerfect: Boolean,
        val backendTag: String,
        val effectiveMode: OutputMode,
        val vidPid: String? = null,
        val altSetting: Int = 0,
        val dsdBaseFamily: DsdBaseFamily = DsdBaseFamily.AUTO,
        val usbOverride: UsbManualOverride = UsbManualOverride(),
        val isFiioNativeDsd: Boolean = false
    )

    private fun openBestAudioTrack(
        ctx: Context,
        inputRate: Int,
        cfg: DspSettings
    ): OpenedOutput {
        val pcmBaseRate = if (inputRate % 48000 == 0) 48000 else 44100
        val dsdBaseRate = when (cfg.dsdBaseFamily) {
            DsdBaseFamily.FIXED_44K -> 44100
            DsdBaseFamily.FIXED_48K -> 48000
            DsdBaseFamily.AUTO -> pcmBaseRate
        }
        val audioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()

        val wantNativeDsd = cfg.outputMode in setOf(
            OutputMode.NATIVE_DSD64, OutputMode.NATIVE_DSD128, OutputMode.NATIVE_DSD256
        )
        val wantDop = cfg.outputMode in setOf(
            OutputMode.DOP_DSD64, OutputMode.DOP_DSD128, OutputMode.DOP_DSD256
        )
        val dacCandidate = if (cfg.useDirectUsbDriver) UsbAudioManager.findAudioDac(ctx) else null
        val matchedQuirk = UsbDacQuirksRepository.findQuirk(ctx, dacCandidate?.vidPid)
        val usbPolicy = UsbDacQuirksRepository.resolvePolicy(
            manual = cfg.usbOverride,
            quirk = matchedQuirk,
            wantNativeDsd = wantNativeDsd,
            wantDop = wantDop
        )

        val fiioCaps = _uiState.value.fiioDapCapabilities
        val internalTargetAllowed = !cfg.useDirectUsbDriver || dacCandidate == null

        val useFiioNativeDsd = wantNativeDsd && fiioCaps.dsdNativeSupported && internalTargetAllowed
        val fiioRequestedDsdMult = if (useFiioNativeDsd) FiioDapSupport.dsdRateForMode(cfg.outputMode) else null
        val fiioRequestedRate = fiioRequestedDsdMult?.let { FiioDapSupport.audioTrackSampleRateForDsd(it) }

        val dsdRateMult = if (usbPolicy.dsdPacking == DsdPackingMode.DSD_U16_LE) 2 else 1
        val requestedRate = when {
            fiioRequestedRate != null -> fiioRequestedRate
            cfg.outputMode == OutputMode.DOP_DSD64 -> dsdBaseRate * 4
            cfg.outputMode == OutputMode.DOP_DSD128 -> dsdBaseRate * 8
            cfg.outputMode == OutputMode.DOP_DSD256 -> dsdBaseRate * 16
            cfg.outputMode == OutputMode.NATIVE_DSD64 -> dsdBaseRate * 2 * dsdRateMult
            cfg.outputMode == OutputMode.NATIVE_DSD128 -> dsdBaseRate * 4 * dsdRateMult
            cfg.outputMode == OutputMode.NATIVE_DSD256 -> dsdBaseRate * 8 * dsdRateMult
            else -> if (cfg.targetRateMode == TargetRateMode.NATIVE) inputRate else pcmBaseRate * cfg.targetRateMode.mult
        }.coerceIn(44100, 768000)

        var uac2Error: String? = null
        var fiioError: String? = null

        // Seamless Handover: reuse parked Direct USB stream or FiiO Native DSD AudioTrack
        // ONLY if device, mode, rate, and overrides all match identically!
        val parked = parkedUsbOutput.getAndSet(null)
        if (parked != null) {
            val canReuseUsb = cfg.useDirectUsbDriver &&
                !useFiioNativeDsd &&
                parked.sink is DirectUsbSink &&
                parked.vidPid == dacCandidate?.vidPid &&
                parked.effectiveMode == cfg.outputMode &&
                parked.actualRate == requestedRate &&
                parked.dsdBaseFamily == cfg.dsdBaseFamily &&
                parked.usbOverride == cfg.usbOverride &&
                parked.sink.isAlive()
            val canReuseFiioDsd = useFiioNativeDsd &&
                parked.isFiioNativeDsd &&
                parked.effectiveMode == cfg.outputMode &&
                parked.actualRate == requestedRate &&
                parked.sink.isAlive()
            if (canReuseUsb || canReuseFiioDsd) {
                parked.sink.clearWriteAbort()
                parked.sink.setBackgroundMode(!appInForeground.get())
                Log.i(TAG, "Reusing live ${parked.backendTag} stream seamlessly: mode=${parked.effectiveMode} rate=${parked.actualRate}")
                return parked
            } else {
                // Rate, mode, or device changed: close parked stream cleanly first!
                // When immediately reopening the same USB DAC, skip USBDEVFS_CONNECT so kernel snd-usb-audio
                // does not race with our next nativeUsbOpen()!
                try {
                    if (parked.sink is DirectUsbSink && cfg.useDirectUsbDriver && dacCandidate != null && dacCandidate.hasPermission) {
                        parked.sink.closeForSwitch()
                    } else {
                        parked.sink.close()
                    }
                } catch (_: Throwable) {}
            }
        }

        // 1. Priority 1: Custom Direct UAC2 USB Audio Driver (bypasses Android OS mixer & 192 kHz limit completely!)
        if (cfg.useDirectUsbDriver && dacCandidate != null) {
            if (dacCandidate.hasPermission) {
                val conn = UsbAudioManager.openDevice(ctx, dacCandidate.device)
                if (conn != null) {
                    val raw = conn.rawDescriptors
                    if (raw != null) {
                        val params7 = IntArray(7)
                        val err1 = arrayOfNulls<String>(1)
                        val h = AurallisNative.nativeUsbOpen(
                            conn.fileDescriptor,
                            raw,
                            requestedRate,
                            wantDop,
                            wantNativeDsd,
                            usbPolicy.overrideAltSetting,
                            usbPolicy.maxRateHz,
                            usbPolicy.dsdPacking.code,
                            usbPolicy.dopAlignment.code,
                            params7,
                            err1
                        )
                        if (h != 0L) {
                            val actualUsbRate = params7[0]
                            val subslot = params7[1]
                            val bitRes = params7[4]
                            val isRawDsd = params7[3] == 1
                            val altNum = params7[5]
                            val dopRj24 = params7[6] == 1
                            val nativeFmt = when {
                                isRawDsd -> when {
                                    subslot == 2 -> AurallisNative.FMT_DSD_U16_LE
                                    usbPolicy.dsdPacking == DsdPackingMode.DSD_U32_LE -> AurallisNative.FMT_DSD_U32_LE
                                    else -> AurallisNative.FMT_DSD_U32_BE
                                }
                                wantDop && subslot == 4 -> if (dopRj24) AurallisNative.FMT_PCM_24_IN_32_LSB else AurallisNative.FMT_PCM_32BIT
                                subslot == 4 -> AurallisNative.FMT_PCM_32BIT
                                subslot == 3 -> AurallisNative.FMT_PCM_24BIT_PACKED
                                else -> AurallisNative.FMT_PCM_16BIT
                            }
                            val fbTag = if (params7[2] == 1) " Async" else ""
                            val encLabel = when (nativeFmt) {
                                AurallisNative.FMT_DSD_U32_BE -> "DSD_U32_BE$fbTag"
                                AurallisNative.FMT_DSD_U32_LE -> "DSD_U32_LE$fbTag"
                                AurallisNative.FMT_DSD_U16_LE -> "DSD_U16_LE$fbTag"
                                else -> "${subslot * 8}b/${bitRes}b$fbTag"
                            }
                            val summary = "Alt=$altNum $encLabel @ ${actualUsbRate}Hz (${usbPolicy.sourceSummary})"
                            lastUsbNegotiationSummary = summary
                            _uiState.update { it.copy(usbNegotiationSummary = summary) }
                            DiagnosticLogger.log("USB", "Direct UAC2 opened: ${dacCandidate.displayName} (${dacCandidate.vidPid}) -> $summary")
                            return OpenedOutput(
                                sink = DirectUsbSink(h, conn, ctx),
                                actualRate = actualUsbRate,
                                nativeFormatCode = nativeFmt,
                                encodingLabel = encLabel,
                                bitPerfect = true,
                                backendTag = "UAC2-Direct",
                                effectiveMode = cfg.outputMode,
                                vidPid = dacCandidate.vidPid,
                                altSetting = altNum,
                                dsdBaseFamily = cfg.dsdBaseFamily,
                                usbOverride = cfg.usbOverride
                            )
                        } else {
                            conn.close()
                            uac2Error = err1[0] ?: "UAC2 接続失敗"
                            lastUsbNegotiationSummary = "FAILED: $uac2Error (${usbPolicy.sourceSummary})"
                            _uiState.update { it.copy(usbNegotiationSummary = lastUsbNegotiationSummary) }
                            DiagnosticLogger.log("USB", "Direct UAC2 failed: $uac2Error (policy=${usbPolicy.sourceSummary})")
                        }
                    } else {
                        conn.close()
                        uac2Error = "USB ディスクリプタ取得失敗"
                    }
                } else {
                    uac2Error = "USB デバイスを開けませんでした"
                }
            } else {
                uac2Error = "USB DAC の直接制御が未許可です（「USB 許可」をタップしてください）"
            }
        }

        // 1.5 Priority 2: FiiO DAP Internal Native DSD Protocol (AudioTrack format 254 on A12+, 21 on A<12)
        if (useFiioNativeDsd && fiioRequestedDsdMult != null && fiioRequestedRate != null) {
            if (fiioRequestedDsdMult > fiioCaps.maxDsdRate) {
                fiioError = "この FiiO 端末は最大 DSD${fiioCaps.maxDsdRate} Native まで対応しています（現在: DSD$fiioRequestedDsdMult）"
            } else {
                val fiioFmt = fiioCaps.audioTrackDsdFormat
                val fiioTrack = tryCreateFiioDsdAudioTrack(attrs, fiioRequestedRate, fiioFmt)
                if (fiioTrack != null) {
                    val actualRate = fiioTrack.sampleRate
                    DiagnosticLogger.log(
                        "FIIO",
                        "Opened FiiO Native DSD AudioTrack: DSD$fiioRequestedDsdMult rate=${actualRate}Hz fmt=$fiioFmt"
                    )
                    return OpenedOutput(
                        sink = AudioTrackSink(fiioTrack, isFiioDsd = true, fiioSampleRate = actualRate),
                        actualRate = actualRate,
                        nativeFormatCode = AurallisNative.FMT_FIIO_DSD_NATIVE,
                        encodingLabel = "FiiO DSD(fmt=$fiioFmt)",
                        bitPerfect = true,
                        backendTag = "FiiO-DSD",
                        effectiveMode = cfg.outputMode,
                        dsdBaseFamily = DsdBaseFamily.FIXED_44K,
                        isFiioNativeDsd = true
                    )
                } else {
                    fiioError = "FiiO Native DSD AudioTrack 作成失敗 (DSD$fiioRequestedDsdMult / ${fiioRequestedRate}Hz / fmt=$fiioFmt)"
                    DiagnosticLogger.log("FIIO", fiioError)
                }
            }
        }

        // Strict NO-FALLBACK rule for Native DSD / DoP modes:
        // If DSD or DoP cannot open on Direct UAC2 USB or FiiO Native DSD, STOP cleanly (never fall back to PCM!).
        if (wantNativeDsd || wantDop) {
            val reason = when {
                fiioError != null -> trBg("FiiO Native DSD エラー: $fiioError", "FiiO Native DSD Error: $fiioError")
                fiioCaps.dsdNativeSupported && wantDop && internalTargetAllowed ->
                    trBg("FiiO 内蔵 DAC で DSD 再生するには Native DSD モードを選択してください（DoP は USB DAC 専用です）", "Select Native DSD mode for FiiO internal DAC (DoP is USB DAC only)")
                !cfg.useDirectUsbDriver -> trBg("DSD / DoP 再生には「独自 UAC2 USB ドライバ」を有効にする必要があります", "Enable Direct UAC2 USB Driver for USB DSD / DoP playback")
                dacCandidate == null -> trBg("DSD / DoP 再生には対応 USB DAC の接続が必要です", "Connect a compatible USB DAC for DSD / DoP playback")
                uac2Error != null -> trBg("DSD / DoP 出力エラー: $uac2Error", "DSD / DoP Output Error: $uac2Error")
                else -> trBg("DSD / DoP 出力を開始できませんでした（出力モードを確認してください）", "Failed to start DSD / DoP output (check Output Mode)")
            }
            DiagnosticLogger.log("USB", "DSD/DoP aborted (no fallback): $reason")
            throw IllegalStateException(reason)
        }

        // Standard Android AudioTrack path (max 192 kHz PCM, or up to FiiO's advertised maxPcmSampleRate up to 768 kHz!)
        val effectiveModeForAudioTrack = OutputMode.PCM
        if (uac2Error != null) {
            _uiState.update { it.copy(errorMessage = "UAC2 USB: $uac2Error（標準 PCM 出力へ切替）") }
        } else if (cfg.outputMode != OutputMode.PCM) {
            _uiState.update {
                it.copy(errorMessage = "DSD 出力は独自 UAC2 USB ドライバ有効時（USB DAC 権限許可済）に動作します。現在は PCM で再生中です。")
            }
        }

        val maxAudioTrackPcmRate = max(192000, fiioCaps.maxPcmSampleRate.coerceIn(0, 768000))
        val cappedRate = requestedRate.coerceAtMost(maxAudioTrackPcmRate)
        val candidateRates = buildList {
            add(cappedRate)
            val ladder = buildList {
                if (maxAudioTrackPcmRate >= 705600) {
                    add(pcmBaseRate * 16)
                    add(768000)
                }
                if (maxAudioTrackPcmRate >= 352800) {
                    add(pcmBaseRate * 8)
                    add(384000)
                }
                add(pcmBaseRate * 4)
                add(pcmBaseRate * 2)
                add(pcmBaseRate)
                add(192000)
                add(96000)
                add(48000)
                add(44100)
            }
            for (r in ladder) if (r !in this && r <= cappedRate) add(r)
            if (48000 !in this) add(48000)
        }

        val usbDevices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter {
            it.type == AudioDeviceInfo.TYPE_USB_DEVICE || it.type == AudioDeviceInfo.TYPE_USB_HEADSET
        }

        // 2. Android 14+ Bit-Perfect USB Audio (<= 192 kHz PCM)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            for (usb in usbDevices) {
                val supportedAttrs = try {
                    audioManager.getSupportedMixerAttributes(usb)
                } catch (_: Throwable) {
                    emptyList()
                }
                val bpList = supportedAttrs.filter {
                    it.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT
                }
                for (rate in candidateRates) {
                    val preferredEncodings = listOf(
                        AudioFormat.ENCODING_PCM_32BIT,
                        AudioFormat.ENCODING_PCM_24BIT_PACKED,
                        AudioFormat.ENCODING_PCM_FLOAT,
                        AudioFormat.ENCODING_PCM_16BIT
                    )
                    for (enc in preferredEncodings) {
                        val match = bpList.firstOrNull {
                            it.format.sampleRate == rate &&
                                it.format.encoding == enc &&
                                it.format.channelMask == AudioFormat.CHANNEL_OUT_STEREO
                        } ?: continue
                        val ok = try {
                            audioManager.setPreferredMixerAttributes(attrs, usb, match)
                        } catch (_: Throwable) {
                            false
                        }
                        if (ok) {
                            val track = tryCreateAudioTrack(attrs, rate, enc, usb)
                            if (track != null) {
                                val clearMixer: () -> Unit = {
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                                        try { audioManager.clearPreferredMixerAttributes(attrs, usb) } catch (_: Throwable) {}
                                    }
                                }
                                return OpenedOutput(
                                    sink = AudioTrackSink(track, onCloseCleanup = clearMixer),
                                    actualRate = track.sampleRate,
                                    nativeFormatCode = mapEncodingToNative(enc),
                                    encodingLabel = encodingName(enc),
                                    bitPerfect = true,
                                    backendTag = "USB-BP",
                                    effectiveMode = effectiveModeForAudioTrack
                                )
                            }
                        }
                    }
                }
            }
        }

        // 3. Standard Java AudioTrack (Cayin N7 DTA / Android DAPs: clean bit-exact up to 176.4 / 192 kHz!)
        val encodings = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(AudioFormat.ENCODING_PCM_32BIT)
            }
            add(AudioFormat.ENCODING_PCM_FLOAT)
            add(AudioFormat.ENCODING_PCM_16BIT)
        }

        for (rate in candidateRates) {
            for (enc in encodings) {
                val track = tryCreateAudioTrack(attrs, rate, enc, usbDevices.firstOrNull())
                if (track != null) {
                    return OpenedOutput(
                        sink = AudioTrackSink(track),
                        actualRate = track.sampleRate,
                        nativeFormatCode = mapEncodingToNative(enc),
                        encodingLabel = encodingName(enc),
                        bitPerfect = false,
                        backendTag = "AudioTrack",
                        effectiveMode = effectiveModeForAudioTrack
                    )
                }
            }
        }

        // 4. Final guaranteed fallback: 48 kHz PCM Float or 16-bit
        val fallbackTrack = tryCreateAudioTrack(attrs, 48000, AudioFormat.ENCODING_PCM_FLOAT, null)
            ?: tryCreateAudioTrack(attrs, 48000, AudioFormat.ENCODING_PCM_16BIT, null)
            ?: throw IllegalStateException("AudioTrack を初期化できませんでした")
        return OpenedOutput(
            sink = AudioTrackSink(fallbackTrack),
            actualRate = fallbackTrack.sampleRate,
            nativeFormatCode = mapEncodingToNative(fallbackTrack.audioFormat),
            encodingLabel = encodingName(fallbackTrack.audioFormat),
            bitPerfect = false,
            backendTag = "Fallback",
            effectiveMode = OutputMode.PCM
        )
    }

    private fun tryCreateAudioTrack(
        attrs: AudioAttributes,
        rate: Int,
        encoding: Int,
        preferredDev: AudioDeviceInfo?
    ): AudioTrack? {
        return try {
            val bytesPerFrame = when (encoding) {
                AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_32BIT -> 8
                AudioFormat.ENCODING_PCM_24BIT_PACKED -> 6
                else -> 4
            }
            // Do NOT abort if getMinBufferSize() returns error for >192kHz; compute buffer size directly!
            val minBuf = try {
                AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_STEREO, encoding).coerceAtLeast(0)
            } catch (_: Throwable) {
                0
            }
            val targetBuf = max(minBuf * 3, (rate / 4) * bytesPerFrame)
            val format = AudioFormat.Builder()
                .setSampleRate(rate)
                .setEncoding(encoding)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .build()
            val track = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(targetBuf)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            if (track.state == AudioTrack.STATE_INITIALIZED) {
                if (preferredDev != null) {
                    try { track.setPreferredDevice(preferredDev) } catch (_: Throwable) {}
                }
                try { track.setVolume(1.0f) } catch (_: Throwable) {}
                track
            } else {
                track.release()
                null
            }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Creates an AudioTrack configured for FiiO's third-party DSD Native protocol
     * (format 254 on Android 12+, format 21 on Android <12; sample rate 88.2/176.4/352.8 kHz; 8 bytes/frame).
     * Tries modern AudioTrack.Builder first, then falls back to legacy AudioTrack constructor for older FiiO ROMs.
     */
    private fun tryCreateFiioDsdAudioTrack(
        attrs: AudioAttributes,
        sampleRate: Int,
        fiioEncoding: Int
    ): AudioTrack? {
        val bytesPerFrame = FiioDapSupport.BYTES_PER_FRAME
        val minBuf = try {
            AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_STEREO, fiioEncoding).coerceAtLeast(0)
        } catch (_: Throwable) {
            0
        }
        val rawBuf = max(minBuf * 3, (sampleRate / 4) * bytesPerFrame)
        val targetBuf = ((rawBuf + bytesPerFrame - 1) / bytesPerFrame) * bytesPerFrame

        // Attempt 1: Modern AudioTrack.Builder
        try {
            val format = AudioFormat.Builder()
                .setSampleRate(sampleRate)
                .setEncoding(fiioEncoding)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                .build()
            val track = AudioTrack.Builder()
                .setAudioAttributes(attrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(targetBuf)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            if (track.state == AudioTrack.STATE_INITIALIZED) {
                try { track.setVolume(1.0f) } catch (_: Throwable) {}
                return track
            }
            track.release()
        } catch (t: Throwable) {
            DiagnosticLogger.log("FIIO", "AudioTrack.Builder(fmt=$fiioEncoding, rate=$sampleRate) failed: ${t.message}")
        }

        // Attempt 2: Legacy AudioTrack constructor fallback (for pre-Android 12 or customized FiiO frameworks)
        return try {
            @Suppress("DEPRECATION")
            val track = AudioTrack(
                AudioManager.STREAM_MUSIC,
                sampleRate,
                AudioFormat.CHANNEL_OUT_STEREO,
                fiioEncoding,
                targetBuf,
                AudioTrack.MODE_STREAM
            )
            if (track.state == AudioTrack.STATE_INITIALIZED) {
                try { track.setVolume(1.0f) } catch (_: Throwable) {}
                track
            } else {
                track.release()
                null
            }
        } catch (t: Throwable) {
            DiagnosticLogger.log("FIIO", "Legacy AudioTrack(fmt=$fiioEncoding, rate=$sampleRate) failed: ${t.message}")
            null
        }
    }

    private fun mapEncodingToNative(encoding: Int): Int = when (encoding) {
        AudioFormat.ENCODING_PCM_32BIT -> AurallisNative.FMT_PCM_32BIT
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> AurallisNative.FMT_PCM_24BIT_PACKED
        AudioFormat.ENCODING_PCM_16BIT -> AurallisNative.FMT_PCM_16BIT
        else -> AurallisNative.FMT_PCM_FLOAT
    }

    private fun encodingName(encoding: Int): String = when (encoding) {
        AudioFormat.ENCODING_PCM_32BIT -> "32-bit"
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> "24-bit"
        AudioFormat.ENCODING_PCM_16BIT -> "16-bit"
        AudioFormat.ENCODING_PCM_FLOAT -> "Float32"
        31 -> "DSD"
        else -> "fmt($encoding)"
    }

    // ---- True 0-Sample Gapless Support (Local SAF / MediaStore / CUE / SMB) ----

    private class PreloadedTrack(
        val trackIndex: Int,
        val track: TrackItem,
        val decoder: UnifiedAudioDecoder,
        val info: DecodedTrackInfo,
        val cueStartSec: Double,
        val cueEndSec: Double,
        val cueEndFrame: Long,
        val resolvedDuration: Double,
        val loudness: TrackLoudnessInfo?,
        val policyVersion: Long,
        val reusesCurrentDecoder: Boolean = false
    )

    private data class GaplessTransition(
        val nextIndex: Int,
        val nextTrack: TrackItem,
        val nextInfo: DecodedTrackInfo,
        val cueStartSec: Double,
        val cueEndSec: Double,
        val resolvedDuration: Double,
        val loudness: TrackLoudnessInfo?
    )

    private data class DecodeSeekRequest(
        val track: TrackItem?,
        val absSec: Double,
        val cueStartSec: Double,
        val cueEndSec: Double,
        val cueEndFrame: Long,
        val resolvedDuration: Double
    )

    // ---- Main Playback Thread ----

    private fun playbackLoop(
        ctx: Context,
        track: TrackItem?,
        trackIndex: Int,
        upnpMeta: UpnpTrackMetadata? = null,
        sessionStop: AtomicBoolean = AtomicBoolean(false)
    ) {
        fun isStopped(): Boolean = sessionStop.get() || stopRequested.get()
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        } catch (_: Throwable) {}

        // Consume a pre-opened track handed over across a sample-rate boundary if it matches
        val claimedHandover = handedOverPreload.getAndSet(null)
        val matchedHandover = if (
            claimedHandover != null &&
            upnpMeta == null &&
            track != null &&
            claimedHandover.track.stableKey == track.stableKey
        ) {
            claimedHandover
        } else {
            if (claimedHandover != null && !claimedHandover.reusesCurrentDecoder) {
                try { claimedHandover.decoder.close() } catch (_: Throwable) {}
            }
            null
        }

        val initialDecoder = matchedHandover?.decoder ?: UnifiedAudioDecoder(ctx)
        val activeDecoderRef = AtomicReference<UnifiedAudioDecoder?>(initialDecoder)
        val preloadedNextRef = AtomicReference<PreloadedTrack?>(null)
        val preloadThreadRef = AtomicReference<Thread?>(null)
        var opened: OpenedOutput? = null
        var completedNormally = false
        var hintSession: PerformanceHintManager.Session? = null
        var decodeRing: DecodeRingBuffer? = null
        var decodeThread: Thread? = null
        val decodeStop = AtomicBoolean(false)

        // Track-level mutable state updated seamlessly on 0-sample gapless transitions
        var activeTrack: TrackItem? = track
        var activeTrackIndex: Int = trackIndex

        try {
            val info = when {
                matchedHandover != null -> {
                    DiagnosticLogger.log(
                        "GAPLESS",
                        "Consumed pre-opened track (${if (track?.isSmb == true) "SMB" else "Local"}): ${track?.title} [${matchedHandover.info.codecLabel} ${matchedHandover.info.sampleRate}Hz]"
                    )
                    matchedHandover.info
                }
                upnpMeta != null -> initialDecoder.openHttpStream(upnpMeta.streamUrl, upnpMeta.protocolInfo)
                track != null -> initialDecoder.openTrack(track)
                else -> throw IllegalStateException("再生ソースがありません")
            }
            if (track != null && upnpMeta == null) {
                backfillPlayedTrackFormat(track, info.sampleRate, info.bitsPerSample)
            }
            val cfg = _settings.value
            // Prepare per-track loudness before configuring DSP so sample 0 starts at exact constant track gain!
            if (track != null && upnpMeta == null) {
                currentTrackIsStream = false
                currentTrackKeyForLoudness = track.stableKey
                currentTrackLoudness = matchedHandover?.loudness ?: if (
                    cfg.preDsp.loudnessNormEnabled && cfg.preDsp.loudnessNormMode == LoudnessNormMode.TRACK
                ) {
                    TrackLoudnessAnalyzer.analyzeTrack(ctx, track)
                } else {
                    TrackLoudnessAnalyzer.getCached(ctx, track.stableKey)
                }
            } else {
                currentTrackIsStream = true
                currentTrackKeyForLoudness = null
                currentTrackLoudness = null
            }
            var out = openBestAudioTrack(ctx, info.sampleRate, cfg)
            opened = out
            activeSink = out.sink
            out.sink.setBackgroundMode(!appInForeground.get())

            // Push Pre-DSP config BEFORE nativeConfigure so Per-Track constant gain initializes cleanly at sample 0!
            // FiiO internal Native DSD strictly uses 44.1 kHz family rates (88.2 / 176.4 / 352.8 kHz).
            val effectiveDsdFamilyCode = if (out.isFiioNativeDsd) {
                DsdBaseFamily.FIXED_44K.code
            } else {
                cfg.dsdBaseFamily.code
            }
            pushLivePreDsp(cfg.preDsp)
            val actualOutRate = AurallisNative.nativeConfigure(
                nativeHandle,
                info.sampleRate,
                out.effectiveMode.id,
                out.actualRate,
                effectiveDsdFamilyCode,
                cfg.filterName,
                cfg.modulatorName,
                cfg.pcmShaperName,
                cfg.volumeDb,
                cfg.muted,
                cfg.safeHeadroom
            )
            if (actualOutRate <= 0) {
                throw IllegalStateException("DSP エンジンの初期化に失敗しました")
            }
            val effShaperOrder = AurallisNative.nativeGetActiveShaperOrder(nativeHandle)
            lastActiveShaperOrder = effShaperOrder
            pushLiveAmp(cfg.organic)
            pushLivePreDsp(cfg.preDsp)
            DiagnosticLogger.log(
                "DSP",
                "Configured: in=${info.sampleRate}Hz out=${actualOutRate}Hz mode=${out.effectiveMode} " +
                    "filter=${cfg.filterName} shaper=${cfg.pcmShaperName}(effOrder=$effShaperOrder) " +
                    "organic=${cfg.organic.enabled}(active=${cfg.organic.enabled && (out.effectiveMode != OutputMode.PCM || actualOutRate >= 176400)})"
            )

            // CUE sheet track boundaries (track-relative time 0..effectiveDuration mapped to [cueStartSec, cueEndSec])
            var activeCueStartSec = if (upnpMeta == null && track != null && track.isCueTrack) {
                track.cueStartSec.coerceAtLeast(0.0)
            } else 0.0
            var activeCueEndSec = if (upnpMeta == null && track != null && track.isCueTrack && track.cueEndSec > activeCueStartSec + 0.1) {
                track.cueEndSec
            } else 0.0
            val initialCueEndFrame = if (activeCueEndSec > 0.0) (activeCueEndSec * info.sampleRate).toLong() else Long.MAX_VALUE
            var activeResolvedDuration = when {
                upnpMeta == null && track != null && track.isCueTrack -> {
                    if (activeCueEndSec > activeCueStartSec) (activeCueEndSec - activeCueStartSec)
                    else (info.durationSec - activeCueStartSec).coerceAtLeast(0.0)
                }
                info.durationSec > 0.5 -> info.durationSec
                else -> upnpMeta?.durationSec ?: 0.0
            }

            // Perform any initial startAtSec + cueStartSec seek synchronously BEFORE launching the decode producer thread
            val initialRelSec = (pendingSeekSec.getAndSet(null) ?: 0.0).coerceAtLeast(0.0)
            val initialAbsSec = activeCueStartSec + initialRelSec
            var framesReadTotal = (initialRelSec * info.sampleRate).toLong()
            if (matchedHandover != null) {
                // Pre-opened handover already sought to activeCueStartSec; seek only if starting non-zero offset
                if (initialRelSec > 0.001) {
                    initialDecoder.seek(initialAbsSec)
                }
            } else if (initialAbsSec > 0.001) {
                initialDecoder.seek(initialAbsSec)
            }
            currentTrackPosSec.set(initialRelSec)

            // Dedicated producer thread + ~1000ms bounded stereo float ring buffer to isolate SAF/SMB/HTTP I/O jitter
            val chunkFrames = 1024
            val ringCapFrames = max(44100, info.sampleRate)
            val dRing = DecodeRingBuffer(ringCapFrames)
            decodeRing = dRing
            val decodeSeekTarget = AtomicReference<DecodeSeekRequest?>(null)
            val decodeSeekAck = java.util.concurrent.atomic.AtomicInteger(0)
            val decodeTidAtomic = java.util.concurrent.atomic.AtomicInteger(0)
            val decNsSum = java.util.concurrent.atomic.AtomicLong(0L)
            val decNsMax = java.util.concurrent.atomic.AtomicLong(0L)
            val decCalls = java.util.concurrent.atomic.AtomicLong(0L)

            val dThread = Thread({
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
                } catch (_: Throwable) {}
                decodeTidAtomic.set(Process.myTid())
                val decBuf = FloatArray(chunkFrames * 2)
                var producerDecoder = initialDecoder
                var producerTrack = track
                var producerInfo = info
                var producerCueStartSec = activeCueStartSec
                var producerCueEndSec = activeCueEndSec
                var producerCueEndFrame = initialCueEndFrame
                var producerDurationSec = activeResolvedDuration
                var decAbsFrames = (initialAbsSec * info.sampleRate).toLong()
                var hitEof = false

                var preloadTriggeredKey: String? = null
                var preloadTriggeredPolicyVer = -1L
                val preloadInFlight = AtomicBoolean(false)

                fun discardPreloaded() {
                    preloadedNextRef.getAndSet(null)?.let { stale ->
                        if (!stale.reusesCurrentDecoder && stale.decoder !== producerDecoder) {
                            try { stale.decoder.close() } catch (_: Throwable) {}
                        }
                    }
                }

                fun maybeStartGaplessPreload(forceNow: Boolean) {
                    if (upnpMeta != null) return
                    if (!_settings.value.gaplessPlaybackEnabled) {
                        discardPreloaded()
                        preloadTriggeredKey = null
                        preloadTriggeredPolicyVer = -1L
                        return
                    }
                    val curTr = producerTrack ?: return
                    val curPolicyVer = queuePolicyVersion.get()

                    // Invalidate cached preload if queue / shuffle / repeat changed
                    val existing = preloadedNextRef.get()
                    if (existing != null && existing.policyVersion != curPolicyVer) {
                        discardPreloaded()
                        preloadTriggeredKey = null
                        preloadTriggeredPolicyVer = -1L
                    }

                    if (preloadInFlight.get()) return
                    if (preloadTriggeredKey == curTr.stableKey && preloadTriggeredPolicyVer == curPolicyVer) return

                    val startFrame = (producerCueStartSec * producerInfo.sampleRate).toLong()
                    val decodedRelSec = ((decAbsFrames - startFrame).coerceAtLeast(0L)).toDouble() / producerInfo.sampleRate.toDouble()
                    val leadSec = if (curTr.isSmb) 18.0 else 12.0
                    val shouldStart = when {
                        forceNow -> true
                        producerDurationSec > 0.5 -> (producerDurationSec - decodedRelSec) <= leadSec
                        else -> decodedRelSec >= 2.0
                    }
                    if (!shouldStart) return

                    preloadTriggeredKey = curTr.stableKey
                    preloadTriggeredPolicyVer = curPolicyVer
                    preloadInFlight.set(true)

                    val snapTrack = curTr
                    val snapCueEndSec = producerCueEndSec
                    val snapDecoder = producerDecoder
                    val snapInfo = producerInfo

                    val pThread = Thread({
                        try {
                            val st = _uiState.value
                            val liveCurIdx = st.tracks.indexOfFirst { it.stableKey == snapTrack.stableKey }
                            if (liveCurIdx < 0) return@Thread
                            val nextIdx = pickNextTrackIndex(liveCurIdx, autoAdvance = true) ?: return@Thread
                            val nextTrack = st.tracks.getOrNull(nextIdx) ?: return@Thread
                            if (decodeStop.get() || isStopped() || queuePolicyVersion.get() != curPolicyVer) return@Thread

                            // Fast path: consecutive CUE tracks in the exact same backing file (Local or SMB)!
                            val isContiguousCue = nextTrack.isCueTrack &&
                                snapTrack.isCueTrack &&
                                nextTrack.stableKey != snapTrack.stableKey &&
                                nextTrack.uri == snapTrack.uri &&
                                nextTrack.smbPath == snapTrack.smbPath &&
                                snapCueEndSec > 0.0 &&
                                kotlin.math.abs(nextTrack.cueStartSec - snapCueEndSec) < 0.02

                            val nextDec: UnifiedAudioDecoder
                            val nextInfo: DecodedTrackInfo
                            if (isContiguousCue) {
                                nextDec = snapDecoder
                                nextInfo = snapInfo
                            } else {
                                nextDec = UnifiedAudioDecoder(ctx)
                                nextInfo = try {
                                    nextDec.openTrack(nextTrack)
                                } catch (t: Throwable) {
                                    try { nextDec.close() } catch (_: Throwable) {}
                                    DiagnosticLogger.log("GAPLESS", "Preload failed for ${nextTrack.title}: ${t.message}")
                                    return@Thread
                                }
                            }

                            val nextCueStart = if (nextTrack.isCueTrack) nextTrack.cueStartSec.coerceAtLeast(0.0) else 0.0
                            val nextCueEnd = if (nextTrack.isCueTrack && nextTrack.cueEndSec > nextCueStart + 0.1) nextTrack.cueEndSec else 0.0
                            val nextCueEndFrame = if (nextCueEnd > 0.0) (nextCueEnd * nextInfo.sampleRate).toLong() else Long.MAX_VALUE
                            val nextDur = if (nextTrack.isCueTrack) {
                                if (nextCueEnd > nextCueStart) (nextCueEnd - nextCueStart)
                                else (nextInfo.durationSec - nextCueStart).coerceAtLeast(0.0)
                            } else {
                                nextInfo.durationSec.coerceAtLeast(0.0)
                            }

                            if (!isContiguousCue && nextCueStart > 0.001) {
                                nextDec.seek(nextCueStart)
                            }

                            val curPreDsp = _settings.value.preDsp
                            val nextLoudness = if (curPreDsp.loudnessNormEnabled && curPreDsp.loudnessNormMode == LoudnessNormMode.TRACK) {
                                TrackLoudnessAnalyzer.analyzeTrack(ctx, nextTrack)
                            } else {
                                TrackLoudnessAnalyzer.getCached(ctx, nextTrack.stableKey)
                            }

                            if (decodeStop.get() || isStopped() || queuePolicyVersion.get() != curPolicyVer) {
                                if (!isContiguousCue) {
                                    try { nextDec.close() } catch (_: Throwable) {}
                                }
                                return@Thread
                            }

                            val preloaded = PreloadedTrack(
                                trackIndex = nextIdx,
                                track = nextTrack,
                                decoder = nextDec,
                                info = nextInfo,
                                cueStartSec = nextCueStart,
                                cueEndSec = nextCueEnd,
                                cueEndFrame = nextCueEndFrame,
                                resolvedDuration = nextDur,
                                loudness = nextLoudness,
                                policyVersion = curPolicyVer,
                                reusesCurrentDecoder = isContiguousCue
                            )
                            val prev = preloadedNextRef.getAndSet(preloaded)
                            if (prev != null && !prev.reusesCurrentDecoder && prev.decoder !== snapDecoder) {
                                try { prev.decoder.close() } catch (_: Throwable) {}
                            }
                            DiagnosticLogger.log(
                                "GAPLESS",
                                "Preloaded next (${if (nextTrack.isSmb) "SMB" else "Local"}${if (isContiguousCue) "/CUE-Contiguous" else ""}): " +
                                    "${nextTrack.title} [${nextInfo.codecLabel} ${nextInfo.sampleRate}Hz]"
                            )
                        } catch (t: Throwable) {
                            DiagnosticLogger.log("GAPLESS", "Preload error: ${t.message}")
                        } finally {
                            preloadInFlight.set(false)
                        }
                    }, "AurallisGaplessPreload").apply {
                        isDaemon = true
                        start()
                    }
                    preloadThreadRef.set(pThread)
                }

                fun handleTrackEndAndTryGapless(): Boolean {
                    if (upnpMeta != null || producerTrack == null || !_settings.value.gaplessPlaybackEnabled) return false

                    maybeStartGaplessPreload(forceNow = true)
                    val waitDeadline = System.currentTimeMillis() + 3500L
                    while (preloadInFlight.get() && !decodeStop.get() && !isStopped() &&
                        decodeSeekTarget.get() == null && System.currentTimeMillis() < waitDeadline
                    ) {
                        try { Thread.sleep(8) } catch (_: InterruptedException) { return false }
                    }
                    if (decodeStop.get() || isStopped() || decodeSeekTarget.get() != null) return false

                    val candidate = preloadedNextRef.get() ?: return false
                    if (candidate.policyVersion != queuePolicyVersion.get()) {
                        discardPreloaded()
                        return false
                    }

                    if (candidate.info.sampleRate == info.sampleRate) {
                        // Hold decoder swap until ring drains to <= ~200 ms so seeks on Track N stay instant right up to the end!
                        val swapThresholdFrames = minOf(info.sampleRate / 5, chunkFrames * 8)
                        while (dRing.availableFrames() > swapThresholdFrames && !decodeStop.get() && !isStopped() &&
                            decodeSeekTarget.get() == null
                        ) {
                            try { Thread.sleep(8) } catch (_: InterruptedException) { return false }
                        }
                        if (decodeStop.get() || isStopped() || decodeSeekTarget.get() != null) return false

                        val claimed = preloadedNextRef.getAndSet(null) ?: return false
                        if (claimed.policyVersion != queuePolicyVersion.get() || claimed.info.sampleRate != info.sampleRate) {
                            if (!claimed.reusesCurrentDecoder && claimed.decoder !== producerDecoder) {
                                try { claimed.decoder.close() } catch (_: Throwable) {}
                            }
                            return false
                        }

                        val oldDec = producerDecoder
                        producerDecoder = claimed.decoder
                        activeDecoderRef.set(producerDecoder)
                        if (!claimed.reusesCurrentDecoder && oldDec !== producerDecoder) {
                            try { oldDec.close() } catch (_: Throwable) {}
                        }
                        producerTrack = claimed.track
                        producerInfo = claimed.info
                        producerCueStartSec = claimed.cueStartSec
                        producerCueEndSec = claimed.cueEndSec
                        producerCueEndFrame = claimed.cueEndFrame
                        producerDurationSec = claimed.resolvedDuration
                        decAbsFrames = (claimed.cueStartSec * info.sampleRate).toLong()
                        preloadTriggeredKey = null
                        preloadTriggeredPolicyVer = -1L

                        dRing.markBoundary(
                            GaplessTransition(
                                nextIndex = claimed.trackIndex,
                                nextTrack = claimed.track,
                                nextInfo = claimed.info,
                                cueStartSec = claimed.cueStartSec,
                                cueEndSec = claimed.cueEndSec,
                                resolvedDuration = claimed.resolvedDuration,
                                loudness = claimed.loudness
                            )
                        )
                        return true
                    } else {
                        // Sample rate differs (e.g. 44.1 kHz -> 96 kHz): DSP/DAC must reconfigure, so hand over pre-opened decoder!
                        val claimed = preloadedNextRef.getAndSet(null)
                        if (claimed != null && !claimed.reusesCurrentDecoder) {
                            handedOverPreload.getAndSet(claimed)?.let { stale ->
                                if (!stale.reusesCurrentDecoder) {
                                    try { stale.decoder.close() } catch (_: Throwable) {}
                                }
                            }
                            DiagnosticLogger.log(
                                "GAPLESS",
                                "Rate change (${info.sampleRate}Hz -> ${claimed.info.sampleRate}Hz): handing over pre-opened track ${claimed.track.title}"
                            )
                        }
                        return false
                    }
                }

                try {
                    while (!decodeStop.get() && !isStopped()) {
                        val sReq = decodeSeekTarget.get()
                        if (sReq != null) {
                            // If user sought in the tiny ~200ms window after producer swapped to Track N+1, reopen Track N!
                            if (sReq.track != null && producerTrack?.stableKey != sReq.track.stableKey) {
                                val reopened = UnifiedAudioDecoder(ctx)
                                val reInfo = reopened.openTrack(sReq.track)
                                val oldDec = producerDecoder
                                producerDecoder = reopened
                                activeDecoderRef.set(producerDecoder)
                                try { oldDec.close() } catch (_: Throwable) {}
                                producerTrack = sReq.track
                                producerInfo = reInfo
                                producerCueStartSec = sReq.cueStartSec
                                producerCueEndSec = sReq.cueEndSec
                                producerCueEndFrame = sReq.cueEndFrame
                                producerDurationSec = sReq.resolvedDuration
                                discardPreloaded()
                                preloadTriggeredKey = null
                                preloadTriggeredPolicyVer = -1L
                            }
                            producerDecoder.seek(sReq.absSec)
                            decAbsFrames = (sReq.absSec * info.sampleRate).toLong()
                            dRing.clearForSeek()
                            hitEof = false
                            decodeSeekTarget.compareAndSet(sReq, null)
                            decodeSeekAck.incrementAndGet()
                            continue
                        }
                        if (hitEof) {
                            try { Thread.sleep(10) } catch (_: InterruptedException) { break }
                            continue
                        }

                        maybeStartGaplessPreload(forceNow = false)

                        val wantFrames = if (producerCueEndFrame < Long.MAX_VALUE) {
                            val remain = producerCueEndFrame - decAbsFrames
                            if (remain <= 0L) {
                                if (handleTrackEndAndTryGapless()) continue
                                if (decodeSeekTarget.get() != null) continue
                                dRing.markEof()
                                hitEof = true
                                continue
                            }
                            minOf(chunkFrames.toLong(), remain).toInt()
                        } else {
                            chunkFrames
                        }
                        val t0 = System.nanoTime()
                        val got = producerDecoder.readStereoFloat(decBuf, wantFrames)
                        val dt = System.nanoTime() - t0
                        decNsSum.addAndGet(dt)
                        decCalls.incrementAndGet()
                        while (true) {
                            val prev = decNsMax.get()
                            if (dt <= prev || decNsMax.compareAndSet(prev, dt)) break
                        }
                        if (got <= 0) {
                            if (handleTrackEndAndTryGapless()) continue
                            if (decodeSeekTarget.get() != null) continue
                            dRing.markEof()
                            hitEof = true
                            continue
                        }
                        decAbsFrames += got.toLong()
                        dRing.writeBlocking(decBuf, got) {
                            decodeStop.get() || isStopped() || decodeSeekTarget.get() != null
                        }
                        if (producerCueEndFrame < Long.MAX_VALUE && decAbsFrames >= producerCueEndFrame) {
                            if (handleTrackEndAndTryGapless()) continue
                            if (decodeSeekTarget.get() != null) continue
                            dRing.markEof()
                            hitEof = true
                        }
                    }
                } catch (t: Throwable) {
                    if (!decodeStop.get() && !isStopped()) {
                        dRing.markError(t)
                    }
                }
            }, "AurallisDecode").apply {
                isDaemon = true
                start()
            }
            decodeThread = dThread
            // Wait briefly (<= 20ms) for decode TID so ADPF session can track it too
            for (i in 0 until 20) {
                if (decodeTidAtomic.get() != 0) break
                try { Thread.sleep(1) } catch (_: InterruptedException) { break }
            }

            // Android ADPF (PerformanceHintManager, API 31+): bind Playback + USB IO + Modulator + Decode threads
            // so PowerHAL maintains healthy uclamp_min across top-app -> background cpuset transitions!
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try {
                    val phm = ctx.getSystemService(PerformanceHintManager::class.java)
                    val tids = buildList {
                        add(Process.myTid())
                        val ioTid = out.sink.ioThreadTid()
                        if (ioTid > 0) add(ioTid)
                        val modTid = AurallisNative.nativeGetWorkerTid(nativeHandle)
                        if (modTid > 0) add(modTid)
                        val decTid = decodeTidAtomic.get()
                        if (decTid > 0) add(decTid)
                    }.distinct().toIntArray()
                    if (phm != null && tids.isNotEmpty()) {
                        val s = phm.createHintSession(tids, 10_000_000L) // 10 ms target cycle
                        if (s != null) {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                                try { s.setPreferPowerEfficiency(false) } catch (_: Throwable) {}
                            }
                            hintSession = s
                            Log.i(TAG, "ADPF PerformanceHintSession active for tids=${tids.joinToString(",")}")
                            DiagnosticLogger.log("QOS", "ADPF PerformanceHintSession active: tids=${tids.joinToString(",")}")
                        }
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "ADPF session unavailable: ${t.message}")
                    DiagnosticLogger.log("QOS", "ADPF unavailable: ${t.message}")
                }
            }

            val rateKhzIn = formatKhzCompact(info.sampleRate)
            val rateKhzOut = formatKhzCompact(actualOutRate)
            val shortCodec = when {
                info.codecLabel.startsWith("FLAC") -> "FLAC"
                info.codecLabel.startsWith("WAV") -> "WAV"
                info.codecLabel.startsWith("DSF") || info.codecLabel.startsWith("DFF") -> "DSD"
                else -> info.codecLabel
            }
            val compactIn = if (info.bitsPerSample > 0) "$shortCodec $rateKhzIn/${info.bitsPerSample}bit" else "$shortCodec $rateKhzIn"
            val outBitStr = when (out.nativeFormatCode) {
                AurallisNative.FMT_PCM_32BIT -> "32bit"
                AurallisNative.FMT_PCM_24BIT_PACKED, AurallisNative.FMT_PCM_24_IN_32_LSB -> "24bit"
                AurallisNative.FMT_PCM_FLOAT -> "32f"
                AurallisNative.FMT_PCM_16BIT -> "16bit"
                else -> "1bit"
            }
            val compactOut = when (out.effectiveMode) {
                OutputMode.DOP_DSD64 -> "DoP DSD64"
                OutputMode.DOP_DSD128 -> "DoP DSD128"
                OutputMode.DOP_DSD256 -> "DoP DSD256"
                OutputMode.NATIVE_DSD64 -> "DSD64"
                OutputMode.NATIVE_DSD128 -> "DSD128"
                OutputMode.NATIVE_DSD256 -> "DSD256"
                OutputMode.PCM -> "PCM $rateKhzOut/$outBitStr"
            }
            val modeLabel = when (out.effectiveMode) {
                OutputMode.DOP_DSD64 -> "DoP DSD64 ($rateKhzOut ${out.encodingLabel})"
                OutputMode.DOP_DSD128 -> "DoP DSD128 ($rateKhzOut ${out.encodingLabel})"
                OutputMode.DOP_DSD256 -> "DoP DSD256 ($rateKhzOut ${out.encodingLabel})"
                OutputMode.NATIVE_DSD64 -> "Native DSD64 ($rateKhzOut ${out.encodingLabel})"
                OutputMode.NATIVE_DSD128 -> "Native DSD128 ($rateKhzOut ${out.encodingLabel})"
                OutputMode.NATIVE_DSD256 -> "Native DSD256 ($rateKhzOut ${out.encodingLabel})"
                OutputMode.PCM -> "PCM $rateKhzOut ${out.encodingLabel}"
            }
            val tagSuffix = " [${out.backendTag}]"
            val extLower = track?.extension?.lowercase() ?: ""
            val isTrackDsd = extLower == "dsf" || extLower == "dff" || info.codecLabel.startsWith("DSF") || info.codecLabel.startsWith("DFF")
            val isTrackHiRes = isTrackDsd || info.sampleRate > 48000 || info.bitsPerSample >= 24
            val isNativePassthrough = (out.effectiveMode == OutputMode.PCM && actualOutRate == info.sampleRate)
            val inPrefix = if (upnpMeta != null) "[UPnP] " else ""
            val bitrateStr = if (info.bitrateKbps > 0) "${info.bitrateKbps} kbps" else ""
            if (upnpMeta == null && track != null) {
                PlaybackHistoryStore.recordPlayStart(track)
            }

            _uiState.update {
                it.copy(
                    durationSec = activeResolvedDuration,
                    inputInfo = "$inPrefix$compactIn",
                    inputBitrateInfo = bitrateStr,
                    outputInfo = "$modeLabel$tagSuffix",
                    compactInputInfo = compactIn,
                    compactOutputInfo = compactOut,
                    isNativePassthrough = isNativePassthrough,
                    currentTrackHiRes = isTrackHiRes,
                    currentTrackDsd = isTrackDsd,
                    bitPerfectActive = out.bitPerfect,
                    activeShaperOrder = effShaperOrder
                )
            }
            updateServiceNotification(ctx)
            if (upnpMeta != null) UpnpAvRenderer.notifyStateChanged()

            resetPlaybackTelemetry(
                "Session: $compactIn -> $compactOut$tagSuffix filter=${cfg.filterName} shaper=${cfg.pcmShaperName}(ord=$effShaperOrder) decBufCap=${(ringCapFrames * 1000L) / info.sampleRate}ms"
            )

            val inFloats = FloatArray(chunkFrames * 2)
            val outBytes = ByteArray(512 * 1024) // 512 KB reusable output buffer

            var slowStreak = 0
            var lastUrCount = 0L
            var urBurst = 0
            var urWindowStart = System.currentTimeMillis()
            var lastAdpfReportMs = System.currentTimeMillis()
            var lastSeenMaxGapMs = 0L
            val loopDiag8 = LongArray(8)
            var safetyTripped = false

            // 1-second live telemetry accumulators (decode / DSP / write / buffer fill)
            val sessionStartMs = System.currentTimeMillis()
            var activeSessionStartMs = sessionStartMs
            var lastPerfLogMs = sessionStartMs
            var dspNsSum = 0L
            var dspNsMax = 0L
            var audioSecSum = 0.0
            var writeNsSum = 0L
            var writeNsMax = 0L
            var iterCount = 0
            var decBufMinMs = Int.MAX_VALUE
            var highLoadSecStreak = 0
            var pcmLoadWarnLogged = false
            var audioTrackRecoveryAttempts = 0

            fun applyGaplessTransition(tr: GaplessTransition) {
                activeTrack?.let { prevTr ->
                    PlaybackHistoryStore.recordPlayComplete(prevTr)
                }
                PlaybackHistoryStore.recordPlayStart(tr.nextTrack)
                activeTrack = tr.nextTrack
                val liveNextIdx = _uiState.value.tracks
                    .indexOfFirst { it.stableKey == tr.nextTrack.stableKey }
                    .takeIf { it >= 0 } ?: tr.nextIndex
                activeTrackIndex = liveNextIdx
                activeCueStartSec = tr.cueStartSec
                activeCueEndSec = tr.cueEndSec
                activeResolvedDuration = tr.resolvedDuration
                framesReadTotal = 0L
                currentTrackPosSec.set(0.0)
                activeSessionStartMs = System.currentTimeMillis()

                backfillPlayedTrackFormat(tr.nextTrack, tr.nextInfo.sampleRate, tr.nextInfo.bitsPerSample)
                currentTrackKeyForLoudness = tr.nextTrack.stableKey
                currentTrackLoudness = tr.loudness
                pushLivePreDsp(_settings.value.preDsp)

                val nextRateKhz = formatKhzCompact(tr.nextInfo.sampleRate)
                val nextShortCodec = when {
                    tr.nextInfo.codecLabel.startsWith("FLAC") -> "FLAC"
                    tr.nextInfo.codecLabel.startsWith("WAV") -> "WAV"
                    tr.nextInfo.codecLabel.startsWith("DSF") || tr.nextInfo.codecLabel.startsWith("DFF") -> "DSD"
                    else -> tr.nextInfo.codecLabel
                }
                val nextCompactIn = if (tr.nextInfo.bitsPerSample > 0) {
                    "$nextShortCodec $nextRateKhz/${tr.nextInfo.bitsPerSample}bit"
                } else {
                    "$nextShortCodec $nextRateKhz"
                }
                val nextBitrateStr = if (tr.nextInfo.bitrateKbps > 0) "${tr.nextInfo.bitrateKbps} kbps" else ""
                val nextExt = tr.nextTrack.extension.lowercase()
                val nextIsDsd = nextExt == "dsf" || nextExt == "dff" ||
                    tr.nextInfo.codecLabel.startsWith("DSF") || tr.nextInfo.codecLabel.startsWith("DFF")
                val nextIsHiRes = nextIsDsd || tr.nextInfo.sampleRate > 48000 || tr.nextInfo.bitsPerSample >= 24

                _uiState.update {
                    it.copy(
                        currentIndex = liveNextIdx,
                        positionSec = 0.0,
                        durationSec = tr.resolvedDuration,
                        inputInfo = nextCompactIn,
                        compactInputInfo = nextCompactIn,
                        inputBitrateInfo = nextBitrateStr,
                        currentTrackHiRes = nextIsHiRes,
                        currentTrackDsd = nextIsDsd
                    )
                }
                updateServiceNotification(ctx)
                DiagnosticLogger.log(
                    "GAPLESS",
                    "Seamless 0-sample transition -> ${tr.nextTrack.title} (${if (tr.nextTrack.isSmb) "SMB" else "Local"}, ${tr.nextInfo.sampleRate}Hz)"
                )
            }

            out.sink.start()
            val startSink = out.sink
            if (startSink is AudioTrackSink) {
                DiagnosticLogger.log(
                    "AUDIO",
                    "AudioTrack started: ${out.actualRate}Hz ${out.encodingLabel} [${out.backendTag}] routed=${startSink.routedDeviceSummary()}"
                )
            }

            while (!isStopped()) {
                if (pausedFlag.get()) {
                    Thread.sleep(25)
                    continue
                }

                // Apply any sample-exact gapless track transition reached right before the next read
                while (true) {
                    val tr = dRing.pollBoundaryIfReached() as? GaplessTransition ?: break
                    applyGaplessTransition(tr)
                }

                val seekReq = pendingSeekSec.getAndSet(null)
                if (seekReq != null) {
                    val clampedRel = if (activeResolvedDuration > 0.5) seekReq.coerceIn(0.0, activeResolvedDuration) else seekReq.coerceAtLeast(0.0)
                    val curCueEndFrame = if (activeCueEndSec > 0.0) (activeCueEndSec * info.sampleRate).toLong() else Long.MAX_VALUE
                    val beforeAck = decodeSeekAck.get()
                    decodeSeekTarget.set(
                        DecodeSeekRequest(
                            track = activeTrack,
                            absSec = activeCueStartSec + clampedRel,
                            cueStartSec = activeCueStartSec,
                            cueEndSec = activeCueEndSec,
                            cueEndFrame = curCueEndFrame,
                            resolvedDuration = activeResolvedDuration
                        )
                    )
                    dRing.clearForSeek()
                    val seekDeadline = System.currentTimeMillis() + 2000L
                    while (decodeSeekAck.get() == beforeAck && !isStopped() && System.currentTimeMillis() < seekDeadline) {
                        try { Thread.sleep(2) } catch (_: InterruptedException) { break }
                    }
                    framesReadTotal = (clampedRel * info.sampleRate).toLong()
                    currentTrackPosSec.set(clampedRel)
                    out.sink.flush()
                    if (out.effectiveMode != OutputMode.PCM) {
                        AurallisNative.nativeFadeIn(nativeHandle, 0.035)
                    }
                }

                val bufMsNow = dRing.fillMs(info.sampleRate)
                if (bufMsNow < decBufMinMs) decBufMinMs = bufMsNow

                val gotFrames = dRing.readBlocking(inFloats, chunkFrames) {
                    isStopped() || pausedFlag.get() || pendingSeekSec.get() != null
                }
                if (gotFrames <= 0) {
                    val boundary = dRing.pollBoundaryIfReached() as? GaplessTransition
                    if (boundary != null) {
                        applyGaplessTransition(boundary)
                        continue
                    }
                    if (isStopped() || pausedFlag.get() || pendingSeekSec.get() != null) {
                        continue
                    }
                    completedNormally = true
                    break
                }

                // Clickless resume after pause OR after any unexpected underrun recovery (NEVER jumps to full scale!)
                if (out.sink.consumeNeedFadeIn() && out.effectiveMode != OutputMode.PCM) {
                    AurallisNative.nativeFadeIn(nativeHandle, 0.045)
                }

                val tProc0 = System.nanoTime()
                val outLen = AurallisNative.nativeProcessFloat(
                    nativeHandle,
                    inFloats,
                    gotFrames,
                    outBytes,
                    out.nativeFormatCode
                )
                val procNs = System.nanoTime() - tProc0
                val procSec = procNs / 1e9
                val chunkSec = gotFrames.toDouble() / info.sampleRate.toDouble()
                dspNsSum += procNs
                if (procNs > dspNsMax) dspNsMax = procNs
                audioSecSum += chunkSec
                iterCount++

                // Periodic ADPF work-duration hint (~150 ms cadence from AurallisPlayback, NEVER from io_loop!)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && hintSession != null) {
                    val nowMs = System.currentTimeMillis()
                    if (nowMs - lastAdpfReportMs >= 150L) {
                        lastAdpfReportMs = nowMs
                        val loadRatio = (procSec / chunkSec.coerceAtLeast(0.001)).coerceIn(0.15, 1.6)
                        var reportNs = (10_000_000.0 * maxOf(0.82, loadRatio)).toLong().coerceIn(6_000_000L, 18_000_000L)
                        if (out.sink is DirectUsbSink) {
                            out.sink.getDiagnostics(loopDiag8)
                            val curGap = loopDiag8[3]
                            if (curGap > lastSeenMaxGapMs && curGap >= 12L) {
                                lastSeenMaxGapMs = curGap
                                reportNs = maxOf(reportNs, 15_000_000L) // Spike hint to boost uclamp_min!
                            }
                        }
                        try { hintSession.reportActualWorkDuration(reportNs) } catch (_: Throwable) {}
                    }
                }

                // Safety watchdog: detect sustained CPU overload or DSD underrun burst so fixed-output DACs never noise-blast!
                if (procSec > chunkSec * 0.96) {
                    slowStreak++
                } else {
                    slowStreak = 0
                }
                if (out.sink is DirectUsbSink && out.effectiveMode != OutputMode.PCM) {
                    val curUr = out.sink.underruns()
                    val nowMs = System.currentTimeMillis()
                    if (nowMs - urWindowStart > 3000L) {
                        urWindowStart = nowMs
                        urBurst = 0
                    }
                    if (curUr > lastUrCount) {
                        urBurst += (curUr - lastUrCount).toInt()
                        lastUrCount = curUr
                    }
                    if (urBurst >= 4 || slowStreak >= 35) {
                        safetyTripped = true
                        sessionStop.set(true)
                        stopRequested.set(true)
                        _uiState.update {
                            it.copy(
                                isPlaying = false,
                                isPaused = false,
                                errorMessage = trBg(
                                    "処理負荷の上昇を検知したため、ノイズ防止のため安全に停止しました（出力レートやフィルターを下げてお試しください）",
                                    "Playback stopped safely to prevent noise under high CPU load (try a lighter filter or lower rate)"
                                )
                            )
                        }
                        break
                    }
                }

                val tWrite0 = System.nanoTime()
                if (outLen > 0) {
                    var offset = 0
                    while (offset < outLen && !isStopped()) {
                        if (pausedFlag.get()) {
                            Thread.sleep(25)
                            continue
                        }
                        val written = out.sink.write(outBytes, offset, outLen - offset)
                        if (written < 0 && !isStopped() && out.sink is AudioTrackSink) {
                            val errSink = out.sink as AudioTrackSink
                            DiagnosticLogger.log(
                                "AUDIO",
                                "AudioTrack write error=$written rate=${out.actualRate}Hz enc=${out.encodingLabel} routed=${errSink.routedDeviceSummary()}"
                            )
                            // Never fall back to PCM when running FiiO Native DSD (strict NO-FALLBACK safety rule!)
                            if (!out.isFiioNativeDsd && audioTrackRecoveryAttempts < 1) {
                                audioTrackRecoveryAttempts++
                                // Safe one-shot recovery to 48 kHz 16-bit PCM if HAL rejects Float32/32-bit or stalls after update/route change
                                val fallbackAttrs = AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_MEDIA)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                    .build()
                                val fbTrack = tryCreateAudioTrack(fallbackAttrs, 48000, AudioFormat.ENCODING_PCM_16BIT, null)
                                    ?: tryCreateAudioTrack(fallbackAttrs, out.actualRate, AudioFormat.ENCODING_PCM_16BIT, null)
                                if (fbTrack != null) {
                                    try { out.sink.close() } catch (_: Throwable) {}
                                    val fbSink = AudioTrackSink(fbTrack)
                                    val fbRate = fbTrack.sampleRate
                                    val fbOut = OpenedOutput(
                                        sink = fbSink,
                                        actualRate = fbRate,
                                        nativeFormatCode = AurallisNative.FMT_PCM_16BIT,
                                        encodingLabel = encodingName(AudioFormat.ENCODING_PCM_16BIT),
                                        bitPerfect = false,
                                        backendTag = "AudioTrack-FB16",
                                        effectiveMode = OutputMode.PCM
                                    )
                                    out = fbOut
                                    opened = fbOut
                                    activeSink = fbSink
                                    val reconfRate = AurallisNative.nativeConfigure(
                                        nativeHandle,
                                        info.sampleRate,
                                        OutputMode.PCM.id,
                                        fbRate,
                                        DsdBaseFamily.AUTO.code,
                                        cfg.filterName,
                                        cfg.modulatorName,
                                        cfg.pcmShaperName,
                                        cfg.volumeDb,
                                        cfg.muted,
                                        cfg.safeHeadroom
                                    )
                                    if (reconfRate <= 0) {
                                        throw IllegalStateException("DSP エンジンの再初期化に失敗しました")
                                    }
                                    pushLiveAmp(cfg.organic)
                                    pushLivePreDsp(cfg.preDsp)
                                    fbSink.start()
                                    val fbKhz = formatKhzCompact(reconfRate)
                                    _uiState.update {
                                        it.copy(
                                            outputInfo = "PCM $fbKhz 16-bit [AudioTrack-FB16]",
                                            compactOutputInfo = "PCM $fbKhz/16bit",
                                            isNativePassthrough = (reconfRate == info.sampleRate),
                                            bitPerfectActive = false
                                        )
                                    }
                                    DiagnosticLogger.log(
                                        "AUDIO",
                                        "Recovered via 48kHz 16-bit AudioTrack fallback: ${fbRate}Hz routed=${fbSink.routedDeviceSummary()}"
                                    )
                                    break
                                }
                            }
                            throw IllegalStateException("AudioTrack 出力エラー (code=$written, ${out.actualRate}Hz ${out.encodingLabel})")
                        }
                        if (written < 0 && !isStopped() && out.sink is DirectUsbSink && !out.sink.isAlive()) {
                            DiagnosticLogger.log("USB", "Direct USB stream stopped unexpectedly (io_error / stall)")
                            throw IllegalStateException(trBg("USB DAC との通信が中断されました（再接続または再生ボタンを押してください）", "USB DAC connection lost (reconnect or press Play)"))
                        }
                        if (written <= 0) break
                        offset += written
                    }
                }
                val writeNs = System.nanoTime() - tWrite0
                writeNsSum += writeNs
                if (writeNs > writeNsMax) writeNsMax = writeNs

                framesReadTotal += gotFrames
                currentTrackPosSec.set(framesReadTotal.toDouble() / info.sampleRate.toDouble())

                // 1-second live supply-side telemetry (decodeMs / dspMs / RT ratio / writeMs / decBufMs)
                val nowMs = System.currentTimeMillis()
                if (nowMs - lastPerfLogMs >= 1000L && iterCount > 0) {
                    lastPerfLogMs = nowMs
                    val dCalls = decCalls.getAndSet(0L).coerceAtLeast(1L)
                    val dAvgMs = (decNsSum.getAndSet(0L) / dCalls) / 1e6
                    val dMaxMs = decNsMax.getAndSet(0L) / 1e6
                    val dspAvgMs = (dspNsSum / iterCount) / 1e6
                    val dspMaxMs = dspNsMax / 1e6
                    val dspRtRatio = (dspNsSum / 1e9) / audioSecSum.coerceAtLeast(1e-6)
                    val wrAvgMs = (writeNsSum / iterCount) / 1e6
                    val wrMaxMs = writeNsMax / 1e6
                    val bufMin = if (decBufMinMs == Int.MAX_VALUE) dRing.fillMs(info.sampleRate) else decBufMinMs
                    val elSec = ((nowMs - sessionStartMs) / 1000L).toInt()
                    val usbSuffix = if (out.sink is DirectUsbSink) {
                        out.sink.getDiagnostics(loopDiag8)
                        " usbUR=${loopDiag8[0]}(s${loopDiag8[6]}) usbFill=${loopDiag8[7]}ms"
                    } else ""
                    val line = String.format(
                        java.util.Locale.US,
                        "[+%03ds] dec=%.2f/%.1fms dsp=%.2f/%.1fms(rt=%.2f) wr=%.2f/%.1fms decBufMin=%dms%s",
                        elSec, dAvgMs, dMaxMs, dspAvgMs, dspMaxMs, dspRtRatio, wrAvgMs, wrMaxMs, bufMin, usbSuffix
                    )
                    Log.i(TAG, "[1s] $line")
                    pushPlaybackTelemetry(line)

                    if (dspRtRatio > 0.75) {
                        highLoadSecStreak++
                        if (highLoadSecStreak >= 3 && !pcmLoadWarnLogged) {
                            pcmLoadWarnLogged = true
                            DiagnosticLogger.log(
                                "PERF",
                                "Sustained high DSP CPU ratio (rt=${String.format(java.util.Locale.US, "%.2f", dspRtRatio)}) — consider lighter filter or lower rate"
                            )
                        }
                    } else {
                        highLoadSecStreak = 0
                    }

                    dspNsSum = 0L
                    dspNsMax = 0L
                    audioSecSum = 0.0
                    writeNsSum = 0L
                    writeNsMax = 0L
                    iterCount = 0
                    decBufMinMs = Int.MAX_VALUE
                }
            }

            // Stop decode producer cleanly BEFORE fade-out so decoder is never accessed concurrently!
            decodeStop.set(true)

            if (upnpMeta == null && activeTrack != null) {
                val listenedSec = ((System.currentTimeMillis() - activeSessionStartMs) / 1000.0).coerceAtLeast(0.0)
                val durForStats = activeResolvedDuration.coerceAtLeast(1.0)
                if (completedNormally || listenedSec >= durForStats * 0.60 || listenedSec >= 35.0) {
                    PlaybackHistoryStore.recordPlayComplete(activeTrack!!)
                } else if (isStopped() && listenedSec < durForStats * 0.20 && listenedSec < 15.0) {
                    PlaybackHistoryStore.recordSkip(activeTrack!!)
                }
            }

            // For DSD / DoP over Direct USB: execute a full cosine fade-out + parallel-pipeline silence flush
            // scaled to input sample rate (44.1k .. 192k) so the DAC receives a 100% ramped-to-zero DSD waveform
            // before seamless track handover or Alt-Setting teardown! (Skip if already paused & silent.)
            val liveTrackIdx = activeTrack?.let { tr ->
                _uiState.value.tracks.indexOfFirst { it.stableKey == tr.stableKey }
            }?.takeIf { it >= 0 } ?: activeTrackIndex
            val autoNextIdx = if (completedNormally && !isStopped() && upnpMeta == null) {
                pickNextTrackIndex(liveTrackIdx, autoAdvance = true)
            } else null
            val willHandoverOutput = (keepUsbOpenForSwitch.get() || autoNextIdx != null) &&
                !safetyTripped &&
                (out.sink is DirectUsbSink || out.isFiioNativeDsd) &&
                out.sink.isAlive()

            if ((isStopped() || safetyTripped || completedNormally) && !pausedFlag.get() &&
                (out.sink is DirectUsbSink || out.isFiioNativeDsd) &&
                (out.effectiveMode != OutputMode.PCM || willHandoverOutput)
            ) {
                try {
                    AurallisNative.nativeFadeOut(nativeHandle, 0.030)
                    val fadeBlocks = ceil(0.035 * info.sampleRate.toDouble() / chunkFrames.toDouble()).toInt().coerceIn(1, 8)
                    repeat(fadeBlocks) {
                        val gotFade = dRing.readNonBlocking(inFloats, chunkFrames)
                        val n1 = if (gotFade > 0) gotFade else {
                            inFloats.fill(0f, 0, chunkFrames * 2)
                            chunkFrames
                        }
                        val b1 = AurallisNative.nativeProcessFloat(nativeHandle, inFloats, n1, outBytes, out.nativeFormatCode)
                        if (b1 > 0) out.sink.write(outBytes, 0, b1)
                    }
                    // Pure silence blocks to completely flush the 1-block parallel modulator pipeline!
                    inFloats.fill(0f, 0, chunkFrames * 2)
                    repeat(3) {
                        val bs = AurallisNative.nativeProcessFloat(nativeHandle, inFloats, chunkFrames, outBytes, out.nativeFormatCode)
                        if (bs > 0) out.sink.write(outBytes, 0, bs)
                    }
                    if (!willHandoverOutput && out.isFiioNativeDsd && out.sink is AudioTrackSink) {
                        // Append ~60 ms of neutral 0x69 DSD silence tail before closing FiiO DSD AudioTrack
                        (out.sink as AudioTrackSink).writeFiioDsdSilence(60)
                    }
                } catch (_: Throwable) {}
            }

            if (willHandoverOutput) {
                // Drain old track's fade-out + silence flush to pure 0x69/0x00 silence WITHOUT closing DAC stream!
                out.sink.drainToSilence(1000)
                parkedUsbOutput.getAndSet(out)?.let { parkedOld ->
                    try { parkedOld.sink.close() } catch (_: Throwable) {}
                }
                opened = null // Handed over cleanly — do NOT close in finally!
            }
        } catch (e: Throwable) {
            Log.e(TAG, "Playback error", e)
            parkedUsbOutput.getAndSet(null)?.let { stale ->
                try { stale.sink.close() } catch (_: Throwable) {}
            }
            _uiState.update {
                it.copy(
                    isPlaying = false,
                    isPaused = false,
                    errorMessage = trBg("再生エラー: ${e.message ?: e.javaClass.simpleName}", "Playback Error: ${e.message ?: e.javaClass.simpleName}")
                )
            }
            if (!_uiState.value.upnpEnabled) {
                try { ctx.stopService(Intent(ctx, PlaybackService::class.java)) } catch (_: Throwable) {}
            }
        } finally {
            decodeStop.set(true)
            decodeRing?.close()
            preloadThreadRef.getAndSet(null)?.let { t ->
                try { t.join(600) } catch (_: InterruptedException) {}
            }
            decodeThread?.let { t ->
                try { t.join(1000) } catch (_: InterruptedException) {}
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try { hintSession?.close() } catch (_: Throwable) {}
            }
            val activeDec = activeDecoderRef.getAndSet(null)
            preloadedNextRef.getAndSet(null)?.let { stale ->
                if (!stale.reusesCurrentDecoder && stale.decoder !== activeDec) {
                    try { stale.decoder.close() } catch (_: Throwable) {}
                }
            }
            try { activeDec?.close() } catch (_: Throwable) {}
            if (!completedNormally || isStopped()) {
                handedOverPreload.getAndSet(null)?.let { stale ->
                    if (!stale.reusesCurrentDecoder) {
                        try { stale.decoder.close() } catch (_: Throwable) {}
                    }
                }
            }
            try { opened?.sink?.close() } catch (_: Throwable) {}
            if (opened != null && activeSink === opened.sink) activeSink = null
        }

        // Auto-advance to next track if finished naturally (honoring UPnP NextURI, Shuffle & Repeat!)
        if (completedNormally && !isStopped()) {
            if (upnpMeta != null) {
                val nextUpnp = UpnpAvRenderer.consumeNextTrack()
                if (nextUpnp != null && _uiState.value.upnpEnabled) {
                    playUpnpStream(nextUpnp, startAtSec = 0.0)
                } else {
                    _uiState.update {
                        it.copy(
                            isPlaying = false,
                            isPaused = false,
                            rtSpeed = 0.0,
                            inputInfo = if (it.upnpEnabled) trBg("UPnP 待機中 (${UpnpAvRenderer.FRIENDLY_NAME})", "UPnP Ready (${UpnpAvRenderer.FRIENDLY_NAME})") else trBg("停止中", "Stopped")
                        )
                    }
                    appContext?.let { updateServiceNotification(it) }
                    UpnpAvRenderer.notifyStateChanged()
                }
            } else {
                val liveTrackIdx = activeTrack?.let { tr ->
                    _uiState.value.tracks.indexOfFirst { it.stableKey == tr.stableKey }
                }?.takeIf { it >= 0 } ?: activeTrackIndex
                val nextIdx = pickNextTrackIndex(liveTrackIdx, autoAdvance = true)
                if (nextIdx != null) {
                    playIndex(nextIdx)
                } else {
                    _uiState.update {
                        it.copy(
                            isPlaying = false,
                            isPaused = false,
                            rtSpeed = 0.0,
                            inputBitrateInfo = ""
                        )
                    }
                    appContext?.let {
                        abandonAudioFocus(it)
                        it.stopService(Intent(it, PlaybackService::class.java))
                    }
                }
            }
        }
    }
}
