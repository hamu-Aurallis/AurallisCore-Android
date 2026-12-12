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
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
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
    private val pausedFlag = AtomicBoolean(false)
    private val appInForeground = AtomicBoolean(true)
    private val keepUsbOpenForSwitch = AtomicBoolean(false)
    private val pendingSeekSec = AtomicReference<Double?>(null)
    private val currentTrackPosSec = AtomicReference(0.0)
    private val parkedUsbOutput = AtomicReference<OpenedOutput?>(null)
    private var activeSink: AudioSink? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    @Volatile private var pausedByTransientFocus = false
    @Volatile private var resetMetersFlag = false
    @Volatile private var activeQueueIndices: List<Int> = emptyList()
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
        fun getDiagnostics(out6: LongArray) { out6.fill(0L) }
        fun close()
    }

    private class AudioTrackSink(private val track: AudioTrack) : AudioSink {
        override fun start() { track.play() }
        override fun write(data: ByteArray, offset: Int, len: Int): Int =
            track.write(data, offset, len, AudioTrack.WRITE_BLOCKING)
        override fun pause() { try { track.pause() } catch (_: Throwable) {} }
        override fun resume() { try { track.play() } catch (_: Throwable) {} }
        override fun flush() { try { track.flush() } catch (_: Throwable) {} }
        override fun close() {
            try { track.stop() } catch (_: Throwable) {}
            try { track.release() } catch (_: Throwable) {}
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

    private class DirectUsbSink(
        private val handle: Long,
        private val conn: android.hardware.usb.UsbDeviceConnection
    ) : AudioSink {
        override fun start() { /* already started on nativeUsbOpen */ }
        override fun write(data: ByteArray, offset: Int, len: Int): Int =
            AurallisNative.nativeUsbWrite(handle, data, offset, len)
        override fun pause() { AurallisNative.nativeUsbSetPaused(handle, true) }
        override fun resume() { AurallisNative.nativeUsbSetPaused(handle, false) }
        override fun flush() { AurallisNative.nativeUsbFlush(handle) }
        override fun setBackgroundMode(background: Boolean) { AurallisNative.nativeUsbSetBackground(handle, background) }
        override fun abortWrite() { AurallisNative.nativeUsbAbortWrite(handle) }
        override fun clearWriteAbort() { AurallisNative.nativeUsbClearWriteAbort(handle) }
        override fun drainToSilence(maxWaitMs: Int) { AurallisNative.nativeUsbDrainToSilence(handle, maxWaitMs) }
        override fun isAlive(): Boolean = AurallisNative.nativeUsbIsOpen(handle)
        override fun consumeNeedFadeIn(): Boolean = AurallisNative.nativeUsbConsumeNeedFadeIn(handle)
        override fun ioThreadTid(): Int = AurallisNative.nativeUsbGetIoTid(handle)
        override fun underruns(): Long = AurallisNative.nativeUsbUnderruns(handle)
        override fun getDiagnostics(out6: LongArray) { AurallisNative.nativeUsbGetDiag(handle, out6) }
        override fun close() {
            AurallisNative.nativeUsbClose(handle)
            try { conn.close() } catch (_: Throwable) {}
        }
    }

    @Synchronized
    fun init(context: Context) {
        if (appContext == null) {
            appContext = context.applicationContext
            loadPersistedSettings(appContext!!)
            nativeHandle = AurallisNative.nativeCreate()
            val cur = _settings.value
            AurallisNative.nativeSetMaxVolume(nativeHandle, cur.maxVolumeDb)
            AurallisNative.nativeSetVolume(nativeHandle, cur.volumeDb.coerceAtMost(cur.maxVolumeDb), cur.muted)
            pushLiveAmp(cur.organic)
            pushLivePreDsp(cur.preDsp)
            UsbAudioManager.register(appContext!!) { refreshUsbState() }
            refreshUsbState()
            startTelemetryLoop()
            autoLoadSavedLibrary(appContext!!)
        } else {
            refreshUsbState()
        }
    }

    private fun loadPersistedSettings(ctx: Context) {
        val prefs = ctx.getSharedPreferences("aurallis_prefs", Context.MODE_PRIVATE)
        val maxVol = prefs.getFloat("maxVolumeDb", -3.0f).toDouble().coerceIn(-40.0, 0.0)
        val vol = prefs.getFloat("volumeDb", -6.0f).toDouble().coerceIn(-99.0, maxVol)
        val outModeId = prefs.getInt("outputMode", OutputMode.PCM.id)
        val outMode = OutputMode.entries.firstOrNull { it.id == outModeId } ?: OutputMode.PCM
        val rateMult = prefs.getInt("targetRateMult", TargetRateMode.X4.mult)
        val rateMode = TargetRateMode.entries.firstOrNull { it.mult == rateMult } ?: TargetRateMode.X4
        val filter = prefs.getString("filterName", "aura-dpss-gauss-medium") ?: "aura-dpss-gauss-medium"
        val mod = prefs.getString("modulatorName", "sdm7-balanced") ?: "sdm7-balanced"
        val shaper = prefs.getString("pcmShaperName", "shaper-9") ?: "shaper-9"
        val safeHr = prefs.getBoolean("safeHeadroom", true)
        val directUsb = prefs.getBoolean("useDirectUsbDriver", true)
        val drawerSwipe = prefs.getBoolean("drawerSwipeEnabled", false)
        val albumCols = prefs.getInt("albumGridColumns", 2).coerceIn(2, 6)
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
            filterName = filter,
            modulatorName = mod,
            pcmShaperName = shaper,
            volumeDb = vol,
            maxVolumeDb = maxVol,
            muted = false,
            safeHeadroom = safeHr,
            useDirectUsbDriver = directUsb,
            drawerSwipeEnabled = drawerSwipe,
            albumGridColumns = albumCols,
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
            showUndoBanner("「${track.title}」をお気に入りから削除しました") {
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
            showUndoBanner("「${album.name}」をお気に入りから削除しました") {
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
            showUndoBanner("「$label」をお気に入りから削除しました") {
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
            .putString("filterName", s.filterName)
            .putString("modulatorName", s.modulatorName)
            .putString("pcmShaperName", s.pcmShaperName)
            .putBoolean("safeHeadroom", s.safeHeadroom)
            .putBoolean("useDirectUsbDriver", s.useDirectUsbDriver)
            .putBoolean("drawerSwipeEnabled", s.drawerSwipeEnabled)
            .putInt("albumGridColumns", s.albumGridColumns)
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

    fun updateAlbumGridColumns(columns: Int) {
        val clamped = columns.coerceIn(2, 6)
        if (_settings.value.albumGridColumns == clamped) return
        _settings.update { it.copy(albumGridColumns = clamped) }
        saveSettings(_settings.value)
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
                scanStatusMessage = "フォルダ「${folder.label}」をスキャン中...",
                errorMessage = null
            )
        }
        Thread({
            try {
                val found = scanLocalFolderTracks(context, folder) { count ->
                    _uiState.update { st ->
                        if (st.isScanning) st.copy(scanStatusMessage = "「${folder.label}」スキャン中... $count 曲検出") else st
                    }
                }
                sourceTracksCache[folder.id] = found
                SmbClientManager.saveTrackIndexCache(context, folder.id, found)
                rebuildMergedLibrary(
                    clearScan = true,
                    error = if (found.isEmpty()) "フォルダ「${folder.label}」に対応音声ファイルが見つかりませんでした" else null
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
                scanStatusMessage = "SMB「${saved.displayTitle}」へ接続中...",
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
                scanStatusMessage = "有効なライブラリを再スキャン中...",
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

    private fun rebuildMergedLibrary(clearScan: Boolean = false, error: String? = null) {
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
                    merged.add(t.copy(relativePath = listOf(folder.label) + t.relativePath))
                }
            } else {
                merged.addAll(list)
            }
        }
        for (srv in enabledSmbs) {
            val list = sourceTracksCache[srv.id].orEmpty()
            val prefix = "NAS: ${srv.displayTitle}"
            if (multiRoot) {
                for (t in list) {
                    merged.add(t.copy(relativePath = listOf(prefix) + t.relativePath))
                }
            } else {
                merged.addAll(list)
            }
        }
        if (useMedia) {
            val list = sourceTracksCache[MEDIA_STORE_SOURCE_ID].orEmpty()
            if (multiRoot) {
                for (t in list) {
                    merged.add(t.copy(relativePath = listOf("端末ライブラリ") + t.relativePath))
                }
            } else {
                merged.addAll(list)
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

            _uiState.update { it.copy(isScanning = true, scanStatusMessage = "ライブラリを読み込み中...") }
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

    fun refreshUsbState() {
        val ctx = appContext ?: return
        val dac = UsbAudioManager.findAudioDac(ctx)
        val prevPerm = _uiState.value.usbPermissionGranted
        _uiState.update {
            it.copy(
                usbDacName = dac?.displayName,
                usbPermissionGranted = dac?.hasPermission == true
            )
        }
        // If permission was just granted while playing, seamlessly re-route to Direct UAC2 USB!
        if (!prevPerm && dac?.hasPermission == true && _settings.value.useDirectUsbDriver) {
            val st = _uiState.value
            if (st.isPlaying && st.currentIndex in st.tracks.indices) {
                playIndex(st.currentIndex, startAtSec = currentTrackPosSec.get())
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
        // Expand Direct USB ring watermark 300ms -> 800ms immediately on background transition!
        try { activeSink?.setBackgroundMode(!foreground) } catch (_: Throwable) {}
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

    private fun startTelemetryLoop() {
        if (telemetryThread != null) return
        telemetryThread = Thread({
            val spec = IntArray(38)
            val stats = DoubleArray(4)
            val usbDiag = LongArray(6)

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
                    if (!appInForeground.get()) {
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
                        _uiState.update {
                            it.copy(
                                positionSec = currentTrackPosSec.get(),
                                rtSpeed = displayedRtSpeed,
                                peakDbtp = stats[1],
                                grDb = stats[2],
                                firTaps = stats[3].toInt(),
                                usbUnderruns = usbDiag[0],
                                usbIoDrains = usbDiag[1],
                                usbIsoErrors = usbDiag[2],
                                usbMaxGapMs = usbDiag[3],
                                usbMinInFlight = usbDiag[4],
                                usbPrimedUrbs = usbDiag[5]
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
            val sb = StringBuilder()
            sb.appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT})")
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()

            val outs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            var usbId = 0
            sb.appendLine("[Output Devices]")
            for (d in outs) {
                val rates = d.sampleRates.joinToString(",")
                val encs = d.encodings.joinToString(",") { encodingName(it) }
                val isUsb = d.type == AudioDeviceInfo.TYPE_USB_DEVICE || d.type == AudioDeviceInfo.TYPE_USB_HEADSET
                if (isUsb && usbId == 0) usbId = d.id
                sb.appendLine("  id=${d.id} type=${d.type}${if (isUsb) "(USB)" else ""} name=${d.productName} rates=[$rates] enc=[$encs]")
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                sb.appendLine("[Android 14+ USB MixerAttributes]")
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
                sb.appendLine("[Direct Profiles]")
                val profs = try { am.getDirectProfilesForAttributes(attrs) } catch (_: Throwable) { emptyList() }
                if (profs.isEmpty()) {
                    sb.appendLine("  (none)")
                } else {
                    for (p in profs) {
                        sb.appendLine("  ${encodingName(p.format)} rates=${p.sampleRates.joinToString(",")}")
                    }
                }
            }

            sb.appendLine("[Java AudioTrack Direct Probe]")
            for (r in listOf(176400, 192000, 352800, 384000)) {
                val enc = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) AudioFormat.ENCODING_PCM_32BIT else AudioFormat.ENCODING_PCM_FLOAT
                val res = probeJavaTrack(attrs, r, enc)
                sb.appendLine("  ${r}Hz (${encodingName(enc)}): $res")
            }

            // Direct UAC2 USB Descriptor & Clock Probe (only when not actively streaming on USB)
            val usbDac = UsbAudioManager.findAudioDac(ctx)
            if (usbDac != null) {
                if (usbDac.hasPermission && activeSink !is DirectUsbSink) {
                    val conn = UsbAudioManager.openDevice(ctx, usbDac.device)
                    if (conn != null) {
                        try {
                            val raw = conn.rawDescriptors
                            if (raw != null) {
                                sb.append(AurallisNative.nativeUsbProbe(conn.fileDescriptor, raw))
                            }
                        } finally {
                            conn.close()
                        }
                    }
                } else if (!usbDac.hasPermission) {
                    sb.appendLine("[Direct UAC2 USB] ${usbDac.displayName}: 権限未許可（「USB 許可」をタップ）")
                } else {
                    sb.appendLine("[Direct UAC2 USB] ${usbDac.displayName}: 再生中（停止後に詳細プローブ可能）")
                }
            }

            // ALSA /dev/snd Probe (for Android DAPs such as Cayin N7)
            sb.append(AurallisNative.nativeProbeAlsa())

            _uiState.update { it.copy(audioDiagReport = sb.toString().trimEnd()) }
        }, "AurallisAudioDiag").start()
    }

    private fun probeJavaTrack(attrs: AudioAttributes, rate: Int, enc: Int): String {
        return try {
            val t = tryCreateAudioTrack(attrs, rate, enc, null)
            if (t != null) {
                val actual = t.sampleRate
                t.release()
                "OK (actual=${actual}Hz)"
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
        playIndex(list.lastIndex)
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

    private fun scanLocalFolderTracks(
        context: Context,
        folder: LocalFolderConfig,
        onProgress: (Int) -> Unit = {}
    ): List<TrackItem> {
        val root = DocumentFile.fromTreeUri(context, Uri.parse(folder.uriString)) ?: return emptyList()
        val rootName = root.name?.takeIf { it.isNotBlank() } ?: folder.label
        val found = ArrayList<TrackItem>(1024)
        val supported = setOf("wav", "wave", "flac", "dsf", "aif", "aiff", "aifc", "mp3", "m4a", "aac", "ogg", "opus")
        val probeDeadlineMs = System.currentTimeMillis() + 6000L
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
            for (f in files) {
                if (f.isDirectory) {
                    val subName = f.name?.takeIf { it.isNotBlank() } ?: continue
                    subDirs.add(f to subName)
                } else if (f.isFile) {
                    val name = f.name ?: continue
                    val ext = name.substringAfterLast('.', "").lowercase()
                    if (ext in supported) {
                        val fallbackTitle = name.substringBeforeLast('.')
                        val curFolder = node.relSegs.lastOrNull() ?: rootName
                        val parentFolder = if (node.relSegs.size >= 2) node.relSegs[node.relSegs.size - 2] else ""
                        val (sr, bps) = if (ext == "dsf") {
                            88200 to 1
                        } else if (found.size < 2500 && System.currentTimeMillis() < probeDeadlineMs) {
                            probeAudioHeaderFast(context, f.uri, ext)
                        } else {
                            0 to 0
                        }
                        found.add(
                            TrackItem(
                                uri = f.uri,
                                title = fallbackTitle,
                                artist = parentFolder,
                                album = curFolder,
                                fileName = name,
                                extension = ext,
                                folderName = curFolder,
                                relativePath = node.relSegs,
                                sampleRate = sr,
                                bitsPerSample = bps,
                                sourceId = folder.id
                            )
                        )
                    }
                }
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
        return found
    }

    private fun queryMediaStoreTracks(context: Context): List<TrackItem> {
        val found = ArrayList<TrackItem>(1024)
        val probeDeadlineMs = System.currentTimeMillis() + 6000L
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
                val (sr, bps) = if (ext == "dsf") {
                    88200 to 1
                } else if (found.size < 2500 && System.currentTimeMillis() < probeDeadlineMs) {
                    probeAudioHeaderFast(context, contentUri, ext)
                } else {
                    0 to 0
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
                        sourceId = MEDIA_STORE_SOURCE_ID
                    )
                )
            }
        }
        return found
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
        if (ext == "dsf") return 88200 to 1
        if (ext !in setOf("flac", "wav", "wave")) return 0 to 0
        return try {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                val hdr = ByteArray(48)
                val n = stream.read(hdr)
                if (n < 26) return 0 to 0
                if (ext == "flac" && hdr[0] == 'f'.code.toByte() && hdr[1] == 'L'.code.toByte() &&
                    hdr[2] == 'a'.code.toByte() && hdr[3] == 'C'.code.toByte()
                ) {
                    val b18 = hdr[18].toInt() and 0xFF
                    val b19 = hdr[19].toInt() and 0xFF
                    val b20 = hdr[20].toInt() and 0xFF
                    val b21 = hdr[21].toInt() and 0xFF
                    val sr = (b18 shl 12) or (b19 shl 4) or (b20 ushr 4)
                    val bps = (((b20 and 0x01) shl 4) or (b21 ushr 4)) + 1
                    return sr to bps
                }
                if ((ext == "wav" || ext == "wave") && n >= 36 &&
                    hdr[0] == 'R'.code.toByte() && hdr[1] == 'I'.code.toByte() &&
                    hdr[8] == 'W'.code.toByte() && hdr[9] == 'A'.code.toByte() &&
                    hdr[12] == 'f'.code.toByte() && hdr[13] == 'm'.code.toByte()
                ) {
                    val sr = (hdr[24].toInt() and 0xFF) or
                        ((hdr[25].toInt() and 0xFF) shl 8) or
                        ((hdr[26].toInt() and 0xFF) shl 16) or
                        ((hdr[27].toInt() and 0xFF) shl 24)
                    val bps = (hdr[34].toInt() and 0xFF) or ((hdr[35].toInt() and 0xFF) shl 8)
                    return sr to bps
                }
                0 to 0
            } ?: (0 to 0)
        } catch (_: Throwable) {
            0 to 0
        }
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
        if (nativeHandle != 0L) {
            AurallisNative.nativeSetVolume(nativeHandle, clamped, muted)
        }
    }

    fun updateMaxVolume(maxVolumeDb: Double) {
        val newMax = maxVolumeDb.coerceIn(-40.0, 0.0)
        val cur = _settings.value
        val clampedVol = cur.volumeDb.coerceAtMost(newMax)
        _settings.update { it.copy(maxVolumeDb = newMax, volumeDb = clampedVol) }
        saveSettings(_settings.value)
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
        pushLivePreDsp(preDsp)
    }

    private fun pushLivePreDsp(p: PreDspSettings) {
        if (nativeHandle == 0L) return
        val n = p.bands.size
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
            p.nosSincComp,
            p.balanceDb,
            p.invertPolarity
        )
    }

    fun updatePipelineSettings(transform: (DspSettings) -> DspSettings) {
        _settings.update(transform)
        saveSettings(_settings.value)
        // If currently playing, seamlessly apply new filter/rate/mode from current timestamp
        val st = _uiState.value
        if (st.isPlaying && st.currentIndex in st.tracks.indices) {
            playIndex(st.currentIndex, startAtSec = currentTrackPosSec.get())
        }
    }

    // ---- Transport Control ----

    fun playIndex(index: Int, startAtSec: Double = 0.0, queueIndices: List<Int>? = null) {
        val ctx = appContext ?: return
        val tracks = _uiState.value.tracks
        if (index !in tracks.indices) return
        if (queueIndices != null && queueIndices.isNotEmpty()) {
            activeQueueIndices = queueIndices.filter { it in tracks.indices }
        } else if (activeQueueIndices.isEmpty() || index !in activeQueueIndices) {
            activeQueueIndices = tracks.indices.toList()
        }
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
        pausedFlag.set(false)
        pausedByTransientFocus = false
        resetMetersFlag = true
        pendingSeekSec.set(if (startAtSec > 0.05) startAtSec else null)
        currentTrackPosSec.set(startAtSec)

        requestAudioFocus(ctx)

        _uiState.update {
            it.copy(
                currentIndex = index,
                isPlaying = true,
                isPaused = false,
                positionSec = startAtSec,
                usbUnderruns = 0L,
                usbIoDrains = 0L,
                usbIsoErrors = 0L,
                usbMaxGapMs = 0L,
                usbMinInFlight = 0L,
                usbPrimedUrbs = 0L,
                errorMessage = null
            )
        }
        startForegroundService(ctx)

        playThread = Thread({
            playbackLoop(ctx, track, index)
        }, "AurallisPlayback").apply {
            start()
        }
    }

    private fun resolveEffectiveQueue(tracksSize: Int): List<Int> {
        val q = activeQueueIndices.filter { it in 0 until tracksSize }
        return if (q.isNotEmpty()) q else (0 until tracksSize).toList()
    }

    private fun pickNextTrackIndex(currentIndex: Int, autoAdvance: Boolean): Int? {
        val st = _uiState.value
        if (st.tracks.isEmpty()) return null
        if (autoAdvance && st.repeatMode == RepeatMode.ONE) {
            return currentIndex
        }
        val queue = resolveEffectiveQueue(st.tracks.size)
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
            if (nextPaused) activeSink?.pause() else activeSink?.resume()
        } catch (_: Throwable) {}
        _uiState.update { it.copy(isPaused = nextPaused) }
        appContext?.let { updateServiceNotification(it) }
    }

    fun togglePlayPause() {
        val st = _uiState.value
        if (!st.isPlaying) {
            if (st.tracks.isNotEmpty()) {
                playIndex(if (st.currentIndex in st.tracks.indices) st.currentIndex else 0)
            }
            return
        }
        pausedByTransientFocus = false
        val nextPaused = !pausedFlag.get()
        if (!nextPaused) {
            appContext?.let { requestAudioFocus(it) }
        }
        setPausedState(nextPaused)
    }

    fun nextTrack() {
        val st = _uiState.value
        if (st.tracks.isEmpty()) return
        val next = pickNextTrackIndex(st.currentIndex, autoAdvance = false) ?: return
        playIndex(next)
    }

    fun prevTrack() {
        val st = _uiState.value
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
        val queue = resolveEffectiveQueue(st.tracks.size)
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
        keepUsbOpenForSwitch.set(false)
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
        // Do NOT hard-pause/flush DirectUsbSink before playbackLoop runs its clean 30ms fade-out + silence tail!
        if (activeSink !is DirectUsbSink) {
            pausedFlag.set(false)
            try { activeSink?.pause() } catch (_: Throwable) {}
            try { activeSink?.flush() } catch (_: Throwable) {}
        } else if (wasPaused) {
            // Wake write() immediately if paused mid-write; keep paused_=true on USB driver so it skips ring drain
            try { activeSink?.abortWrite() } catch (_: Throwable) {}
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
                    inputInfo = "停止中",
                    outputInfo = "-",
                    bitPerfectActive = false,
                    rtSpeed = 0.0,
                    usbUnderruns = 0L,
                    usbIoDrains = 0L,
                    usbIsoErrors = 0L,
                    usbMaxGapMs = 0L,
                    usbMinInFlight = 0L,
                    usbPrimedUrbs = 0L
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
        val effectiveMode: OutputMode
    )

    private fun openBestAudioTrack(
        ctx: Context,
        inputRate: Int,
        cfg: DspSettings
    ): OpenedOutput {
        val baseRate = if (inputRate % 48000 == 0) 48000 else 44100
        val audioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()

        val requestedRate = when (cfg.outputMode) {
            OutputMode.DOP_DSD64 -> baseRate * 4
            OutputMode.DOP_DSD128 -> baseRate * 8
            OutputMode.DOP_DSD256 -> baseRate * 16
            OutputMode.NATIVE_DSD64 -> baseRate * 2
            OutputMode.NATIVE_DSD128 -> baseRate * 4
            OutputMode.NATIVE_DSD256 -> baseRate * 8
            OutputMode.PCM -> if (cfg.targetRateMode == TargetRateMode.NATIVE) inputRate else baseRate * cfg.targetRateMode.mult
        }.coerceIn(44100, 768000)

        var uac2Error: String? = null

        // Seamless USB Handover: if an identical-mode, identical-rate Direct USB stream was parked
        // from the previous track, reuse it directly without tearing down Alt-Setting / DAC clock (ZERO pop!)
        val parked = parkedUsbOutput.getAndSet(null)
        if (parked != null) {
            if (cfg.useDirectUsbDriver &&
                parked.sink is DirectUsbSink &&
                parked.effectiveMode == cfg.outputMode &&
                parked.actualRate == requestedRate &&
                parked.sink.isAlive()
            ) {
                parked.sink.clearWriteAbort()
                parked.sink.setBackgroundMode(!appInForeground.get())
                Log.i(TAG, "Reusing live Direct UAC2 stream seamlessly: mode=${parked.effectiveMode} rate=${parked.actualRate}")
                return parked
            } else {
                // Rate or mode changed (or Direct USB disabled): close parked stream cleanly first!
                try { parked.sink.close() } catch (_: Throwable) {}
            }
        }

        // 1. Priority 1: Custom Direct UAC2 USB Audio Driver (bypasses Android OS mixer & 192 kHz limit completely!)
        if (cfg.useDirectUsbDriver) {
            val dac = UsbAudioManager.findAudioDac(ctx)
            if (dac != null && dac.hasPermission) {
                val conn = UsbAudioManager.openDevice(ctx, dac.device)
                if (conn != null) {
                    val raw = conn.rawDescriptors
                    if (raw != null) {
                        val params5 = IntArray(5)
                        val err1 = arrayOfNulls<String>(1)
                        val wantNativeDsd = cfg.outputMode in setOf(
                            OutputMode.NATIVE_DSD64, OutputMode.NATIVE_DSD128, OutputMode.NATIVE_DSD256
                        )
                        val wantDop = cfg.outputMode in setOf(
                            OutputMode.DOP_DSD64, OutputMode.DOP_DSD128, OutputMode.DOP_DSD256
                        )
                        val h = AurallisNative.nativeUsbOpen(
                            conn.fileDescriptor,
                            raw,
                            requestedRate,
                            wantDop,
                            wantNativeDsd,
                            params5,
                            err1
                        )
                        if (h != 0L) {
                            val subslot = params5[1]
                            val bitRes = params5[4]
                            val isRawDsd = params5[3] == 1
                            val nativeFmt = when {
                                isRawDsd -> AurallisNative.FMT_DSD_U32_BE
                                wantDop && subslot == 4 && bitRes == 24 -> AurallisNative.FMT_PCM_24_IN_32_LSB
                                subslot == 4 -> AurallisNative.FMT_PCM_32BIT
                                subslot == 3 -> AurallisNative.FMT_PCM_24BIT_PACKED
                                else -> AurallisNative.FMT_PCM_16BIT
                            }
                            val fbTag = if (params5[2] == 1) " Async" else ""
                            val encLabel = if (isRawDsd) "DSD_U32_BE$fbTag" else "${subslot * 8}b/${bitRes}b$fbTag"
                            return OpenedOutput(
                                sink = DirectUsbSink(h, conn),
                                actualRate = params5[0],
                                nativeFormatCode = nativeFmt,
                                encodingLabel = encLabel,
                                bitPerfect = true,
                                backendTag = "UAC2-Direct",
                                effectiveMode = cfg.outputMode
                            )
                        } else {
                            conn.close()
                            uac2Error = err1[0] ?: "UAC2 接続失敗"
                            Log.w(TAG, "Direct UAC2 failed: $uac2Error")
                        }
                    } else {
                        conn.close()
                    }
                }
            }
        }

        // Standard Android AudioTrack path (max 192 kHz PCM; NEVER falls back to AAudio 48 kHz mixer!)
        val effectiveModeForAudioTrack = OutputMode.PCM
        if (uac2Error != null) {
            _uiState.update { it.copy(errorMessage = "UAC2 USB: $uac2Error（標準 PCM 出力へ切替）") }
        } else if (cfg.outputMode != OutputMode.PCM) {
            _uiState.update {
                it.copy(errorMessage = "DSD 出力は独自 UAC2 USB ドライバ有効時（USB DAC 権限許可済）に動作します。現在は PCM で再生中です。")
            }
        }

        val cappedRate = requestedRate.coerceAtMost(192000)
        val candidateRates = buildList {
            add(cappedRate)
            val ladder = listOf(baseRate * 4, baseRate * 2, baseRate, 192000, 96000, 48000, 44100)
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
                                return OpenedOutput(
                                    sink = AudioTrackSink(track),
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
            val targetBuf = max(minBuf * 2, (rate / 8) * bytesPerFrame)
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

    // ---- Main Playback Thread ----

    private fun playbackLoop(ctx: Context, track: TrackItem, trackIndex: Int) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        } catch (_: Throwable) {}

        val decoder = UnifiedAudioDecoder(ctx)
        var opened: OpenedOutput? = null
        var completedNormally = false
        var hintSession: PerformanceHintManager.Session? = null

        try {
            val info = decoder.openTrack(track)
            val cfg = _settings.value
            val out = openBestAudioTrack(ctx, info.sampleRate, cfg)
            opened = out
            activeSink = out.sink
            out.sink.setBackgroundMode(!appInForeground.get())

            val actualOutRate = AurallisNative.nativeConfigure(
                nativeHandle,
                info.sampleRate,
                out.effectiveMode.id,
                out.actualRate,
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
            pushLiveAmp(cfg.organic)
            pushLivePreDsp(cfg.preDsp)

            // Android ADPF (PerformanceHintManager, API 31+): bind Playback + USB IO + Modulator threads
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
                    }.distinct().toIntArray()
                    if (phm != null && tids.isNotEmpty()) {
                        val s = phm.createHintSession(tids, 10_000_000L) // 10 ms target cycle
                        if (s != null) {
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
                                try { s.setPreferPowerEfficiency(false) } catch (_: Throwable) {}
                            }
                            hintSession = s
                            Log.i(TAG, "ADPF PerformanceHintSession active for tids=${tids.joinToString(",")}")
                        }
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "ADPF session unavailable: ${t.message}")
                }
            }

            val rateKhzIn = formatKhzCompact(info.sampleRate)
            val rateKhzOut = formatKhzCompact(actualOutRate)
            val shortCodec = when {
                info.codecLabel.startsWith("FLAC") -> "FLAC"
                info.codecLabel.startsWith("WAV") -> "WAV"
                info.codecLabel.startsWith("DSF") -> "DSD"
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
                OutputMode.NATIVE_DSD64 -> "Native DSD64 (${out.encodingLabel})"
                OutputMode.NATIVE_DSD128 -> "Native DSD128 (${out.encodingLabel})"
                OutputMode.NATIVE_DSD256 -> "Native DSD256 (${out.encodingLabel})"
                OutputMode.PCM -> "PCM $rateKhzOut ${out.encodingLabel}"
            }
            val tagSuffix = " [${out.backendTag}]"
            val isTrackHiRes = track.extension.lowercase() == "dsf" || info.sampleRate > 48000 || info.bitsPerSample >= 24
            val isNativePassthrough = (out.effectiveMode == OutputMode.PCM && actualOutRate == info.sampleRate)

            _uiState.update {
                it.copy(
                    durationSec = info.durationSec,
                    inputInfo = "$compactIn",
                    outputInfo = "$modeLabel$tagSuffix",
                    compactInputInfo = compactIn,
                    compactOutputInfo = compactOut,
                    isNativePassthrough = isNativePassthrough,
                    currentTrackHiRes = isTrackHiRes,
                    bitPerfectActive = out.bitPerfect
                )
            }
            updateServiceNotification(ctx)

            val chunkFrames = 1024
            val inFloats = FloatArray(chunkFrames * 2)
            val outBytes = ByteArray(512 * 1024) // 512 KB reusable output buffer

            var framesReadTotal = 0L
            var slowStreak = 0
            var lastUrCount = 0L
            var urBurst = 0
            var urWindowStart = System.currentTimeMillis()
            var lastAdpfReportMs = System.currentTimeMillis()
            var lastSeenMaxGapMs = 0L
            val loopDiag6 = LongArray(6)
            var safetyTripped = false

            pendingSeekSec.getAndSet(null)?.let { seekSec ->
                decoder.seek(seekSec)
                framesReadTotal = (seekSec * info.sampleRate).toLong()
                currentTrackPosSec.set(seekSec)
            }

            out.sink.start()

            while (!stopRequested.get()) {
                if (pausedFlag.get()) {
                    Thread.sleep(25)
                    continue
                }

                val seekReq = pendingSeekSec.getAndSet(null)
                if (seekReq != null) {
                    decoder.seek(seekReq)
                    framesReadTotal = (seekReq * info.sampleRate).toLong()
                    currentTrackPosSec.set(seekReq)
                    out.sink.flush()
                    if (out.effectiveMode != OutputMode.PCM) {
                        AurallisNative.nativeFadeIn(nativeHandle, 0.035)
                    }
                }

                val gotFrames = decoder.readStereoFloat(inFloats, chunkFrames)
                if (gotFrames <= 0) {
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
                val procSec = (System.nanoTime() - tProc0) / 1e9
                val chunkSec = gotFrames.toDouble() / info.sampleRate.toDouble()

                // Periodic ADPF work-duration hint (~150 ms cadence from AurallisPlayback, NEVER from io_loop!)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && hintSession != null) {
                    val nowMs = System.currentTimeMillis()
                    if (nowMs - lastAdpfReportMs >= 150L) {
                        lastAdpfReportMs = nowMs
                        val loadRatio = (procSec / chunkSec.coerceAtLeast(0.001)).coerceIn(0.15, 1.6)
                        var reportNs = (10_000_000.0 * maxOf(0.82, loadRatio)).toLong().coerceIn(6_000_000L, 18_000_000L)
                        if (out.sink is DirectUsbSink) {
                            out.sink.getDiagnostics(loopDiag6)
                            val curGap = loopDiag6[3]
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
                        stopRequested.set(true)
                        _uiState.update {
                            it.copy(
                                isPlaying = false,
                                isPaused = false,
                                errorMessage = "処理負荷の上昇を検知したため、ノイズ防止のため安全に停止しました（出力レートやフィルターを下げてお試しください）"
                            )
                        }
                        break
                    }
                }

                if (outLen > 0) {
                    var offset = 0
                    while (offset < outLen && !stopRequested.get()) {
                        if (pausedFlag.get()) {
                            Thread.sleep(25)
                            continue
                        }
                        val written = out.sink.write(outBytes, offset, outLen - offset)
                        if (written <= 0) break
                        offset += written
                    }
                }
                framesReadTotal += gotFrames
                currentTrackPosSec.set(framesReadTotal.toDouble() / info.sampleRate.toDouble())
            }

            // For DSD / DoP over Direct USB: execute a full cosine fade-out + parallel-pipeline silence flush
            // scaled to input sample rate (44.1k .. 192k) so the DAC receives a 100% ramped-to-zero DSD waveform
            // before seamless track handover or Alt-Setting teardown! (Skip if already paused & silent.)
            val autoNextIdx = if (completedNormally && !stopRequested.get()) {
                pickNextTrackIndex(trackIndex, autoAdvance = true)
            } else null
            val willHandoverUsb = (keepUsbOpenForSwitch.get() || autoNextIdx != null) &&
                !safetyTripped &&
                out.sink is DirectUsbSink &&
                out.sink.isAlive()

            if ((stopRequested.get() || safetyTripped || completedNormally) && !pausedFlag.get() &&
                out.sink is DirectUsbSink && (out.effectiveMode != OutputMode.PCM || willHandoverUsb)
            ) {
                try {
                    AurallisNative.nativeFadeOut(nativeHandle, 0.030)
                    val fadeBlocks = ceil(0.035 * info.sampleRate.toDouble() / chunkFrames.toDouble()).toInt().coerceIn(1, 8)
                    repeat(fadeBlocks) {
                        val gotFade = decoder.readStereoFloat(inFloats, chunkFrames)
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
                } catch (_: Throwable) {}
            }

            if (willHandoverUsb) {
                // Drain old track's fade-out + silence flush to pure 0x69/0x00 silence WITHOUT closing USB!
                out.sink.drainToSilence(1000)
                parkedUsbOutput.getAndSet(out)?.let { stale ->
                    try { stale.sink.close() } catch (_: Throwable) {}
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
                    errorMessage = "再生エラー: ${e.message ?: e.javaClass.simpleName}"
                )
            }
        } finally {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try { hintSession?.close() } catch (_: Throwable) {}
            }
            decoder.close()
            try { opened?.sink?.close() } catch (_: Throwable) {}
            if (opened != null && activeSink === opened.sink) activeSink = null
        }

        // Auto-advance to next track if finished naturally (honoring Shuffle & Repeat!)
        if (completedNormally && !stopRequested.get()) {
            val nextIdx = pickNextTrackIndex(trackIndex, autoAdvance = true)
            if (nextIdx != null) {
                playIndex(nextIdx)
            } else {
                _uiState.update { it.copy(isPlaying = false, isPaused = false, rtSpeed = 0.0) }
                appContext?.let {
                    abandonAudioFocus(it)
                    it.stopService(Intent(it, PlaybackService::class.java))
                }
            }
        }
    }
}
