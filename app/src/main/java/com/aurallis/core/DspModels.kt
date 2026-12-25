package com.aurallis.core

import android.net.Uri

data class TrackItem(
    val uri: Uri,
    val title: String,
    val artist: String = "",
    val album: String = "",
    val albumArtist: String = "",
    val fileName: String = title,
    val extension: String = "",
    val albumId: Long = 0L,
    val folderName: String = "",
    val relativePath: List<String> = emptyList(), // Folder hierarchy relative to root folder
    val trackNumber: Int = 0,
    val discNumber: Int = 0,
    val year: String = "",
    val genre: String = "",
    val durationMs: Long = 0L,
    val sampleRate: Int = 0,
    val bitsPerSample: Int = 0,
    val smbServerId: String? = null,
    val smbPath: String? = null, // Path relative to share root (backslash or slash normalized)
    val smbFileSize: Long = 0L,
    val smbCoverPath: String? = null, // Optional folder artwork (cover.jpg/folder.jpg/etc.) in same SMB directory
    val localCoverUri: String? = null, // Optional folder artwork URI in same local SAF directory
    val cueSheetUri: String? = null, // External .cue URI/SMB path or backing file path for embedded CUESHEET
    val cueStartSec: Double = 0.0,
    val cueEndSec: Double = 0.0, // <= 0.0 means play until physical EOF
    val tagsLoaded: Boolean = false,
    val sourceId: String = "" // Owning local folder / SMB server / mediastore source id
) {
    val isSmb: Boolean
        get() = !smbServerId.isNullOrBlank() && !smbPath.isNullOrBlank()

    val isCueTrack: Boolean
        get() = !cueSheetUri.isNullOrBlank() || cueStartSec > 0.0 || cueEndSec > 0.0

    val isDsd: Boolean
        get() = extension.lowercase() in setOf("dsf", "dff")
    val isHiRes: Boolean
        get() = isDsd ||
            sampleRate > 48000 ||
            bitsPerSample >= 24

    val stableKey: String
        get() {
            val base = if (isSmb) {
                "smb:$smbServerId/$smbPath"
            } else if (relativePath.isNotEmpty()) {
                relativePath.joinToString("/") + "/" + fileName
            } else {
                uri.toString()
            }
            return if (isCueTrack) {
                "$base#cue=$trackNumber@${(cueStartSec * 1000.0).toLong()}"
            } else {
                base
            }
        }
}

data class LocalFolderConfig(
    val id: String,
    val uriString: String,
    val label: String,
    val enabled: Boolean = true
)

data class SmbServerConfig(
    val id: String,
    val label: String,
    val host: String,
    val port: Int = 445,
    val shareName: String,
    val subPath: String = "",
    val username: String = "",
    val password: String = "",
    val domain: String = "",
    val guest: Boolean = false,
    val enabled: Boolean = true
) {
    val displayTitle: String
        get() = label.ifBlank {
            val base = "$host/$shareName"
            if (subPath.isNotBlank()) "$base/$subPath" else base
        }
}

const val FAVORITES_PLAYLIST_ID = "__favorites__"

enum class RepeatMode(val id: Int, private val labelJa: String, private val labelEn: String) {
    OFF(0, "リピート OFF", "Repeat Off"),
    ALL(1, "全曲リピート", "Repeat All"),
    ONE(2, "1曲リピート", "Repeat One");

    val label: String get() = tr(labelJa, labelEn)
}

data class UserPlaylist(
    val id: String,
    val name: String,
    val trackKeys: List<String>,
    val isFavorites: Boolean = false,
    val linkedM3uUri: String? = null
)

data class UndoBannerState(
    val message: String,
    val token: Long = System.currentTimeMillis()
)

data class AlbumGroup(
    val name: String,
    val artist: String,
    val coverTrack: TrackItem,
    val trackIndices: List<Int>,
    val isHiRes: Boolean = false,
    val isDsd: Boolean = false
)

data class ArtistGroup(
    val name: String,
    val coverTrack: TrackItem,
    val trackIndices: List<Int>
)

data class FolderGroup(
    val name: String,
    val coverTrack: TrackItem,
    val trackIndices: List<Int>
)

enum class OutputMode(val id: Int, val label: String) {
    PCM(AurallisNative.MODE_PCM, "PCM (FP64)"),
    DOP_DSD64(AurallisNative.MODE_DOP_DSD64, "DoP DSD64 (176.4/192k)"),
    DOP_DSD128(AurallisNative.MODE_DOP_DSD128, "DoP DSD128 (352.8/384k)"),
    DOP_DSD256(AurallisNative.MODE_DOP_DSD256, "DoP DSD256 (705.6/768k)"),
    NATIVE_DSD64(AurallisNative.MODE_NATIVE_DSD64, "Native DSD64 [UAC2 RAW]"),
    NATIVE_DSD128(AurallisNative.MODE_NATIVE_DSD128, "Native DSD128 [UAC2 RAW]"),
    NATIVE_DSD256(AurallisNative.MODE_NATIVE_DSD256, "Native DSD256 [UAC2 RAW]")
}

enum class TargetRateMode(val mult: Int, val label: String) {
    NATIVE(0, "Native (1x)"),
    X2(2, "2x (88.2 / 96 kHz)"),
    X4(4, "4x (176.4 / 192 kHz) ★Organic"),
    X8(8, "8x (352.8 / 384 kHz) [USB UAC2]"),
    X16(16, "16x (705.6 / 768 kHz) [USB UAC2]")
}

enum class DsdBaseFamily(val code: Int, private val labelJa: String, private val labelEn: String) {
    AUTO(0, "自動 (音源に合わせる: 44.1k / 48k)", "Auto (Match Source: 44.1k / 48k)"),
    FIXED_44K(1, "44.1 kHz 系固定 (標準 DSD・互換性優先)", "Fixed 44.1 kHz Family (Standard DSD)"),
    FIXED_48K(2, "48 kHz 系固定 (48k / 96k 系)", "Fixed 48 kHz Family (48k / 96k)");

    val label: String get() = tr(labelJa, labelEn)
}

enum class OrganicTopology(
    val id: String,
    private val labelJa: String,
    private val labelEn: String,
    val pcTitle: String,
    val shortBadge: String,
    private val descJa: String,
    private val descEn: String,
    val recDrive: Double,
    val recIron: Double,
    val recHarmonic: Double,
    val sweetDrive: IntRange,
    val sweetIron: IntRange,
    val sweetHarmonic: IntRange
) {
    WARM(
        id = "aura-tube-warm",
        labelJa = "SET 真空管 (Warm)",
        labelEn = "SET Tube (Warm)",
        pcTitle = "aura-tube-warm",
        shortBadge = "SET",
        descJa = "直熱三極管風・豊かなH2の艶と温かみ",
        descEn = "DHT triode-inspired warmth with rich H2 sheen",
        recDrive = 45.0,
        recIron = 40.0,
        recHarmonic = 45.0,
        sweetDrive = 30..65,
        sweetIron = 25..60,
        sweetHarmonic = 35..55
    ),
    RICH(
        id = "aura-tube-rich",
        labelJa = "POWER 真空管 (Rich)",
        labelEn = "POWER Tube (Rich)",
        pcTitle = "aura-tube-rich",
        shortBadge = "POWER",
        descJa = "A級パワー管＋大型鉄芯トランス風・立体感と太さ",
        descEn = "Class-A power tube & iron transformer weight and depth",
        recDrive = 50.0,
        recIron = 55.0,
        recHarmonic = 55.0,
        sweetDrive = 35..70,
        sweetIron = 35..75,
        sweetHarmonic = 45..65
    ),
    CLASS_A(
        id = "aura-classa-pure",
        labelJa = "純A級半導体 (Pure)",
        labelEn = "Pure Class-A (Pure)",
        pcTitle = "aura-classa-pure",
        shortBadge = "CLASS A",
        descJa = "ディスクリート純A級・超低IMDと高透明感",
        descEn = "Discrete pure Class-A transparency with ultra-low IMD",
        recDrive = 50.0,
        recIron = 35.0,
        recHarmonic = 45.0,
        sweetDrive = 35..70,
        sweetIron = 20..55,
        sweetHarmonic = 35..55
    );

    val label: String get() = tr(labelJa, labelEn)
    val desc: String get() = tr(descJa, descEn)
}

data class OrganicSettings(
    val enabled: Boolean = false,
    val topology: OrganicTopology = OrganicTopology.WARM,
    val drive: Double = 45.0,
    val iron: Double = 40.0,
    val harmonic: Double = 45.0,
    val voicing: Boolean = true
)

enum class LoudnessNormMode(val code: Int, private val labelJa: String, private val labelEn: String) {
    TRACK(0, "曲ごと（一定）", "Per Track (Fixed)"),
    DYNAMIC(1, "動的（リアルタイム）", "Dynamic (Real-Time)");

    val label: String get() = tr(labelJa, labelEn)
}

data class PeqBandState(
    val enabled: Boolean = true,
    val type: Int = 0, // 0=Peak, 1=LowShelf, 2=HighShelf, 3=LowPass, 4=HighPass
    val freqHz: Double = 1000.0,
    val gainDb: Double = 0.0,
    val q: Double = 1.0
)

data class PreDspSettings(
    val peqEnabled: Boolean = false,
    val peqPreampDb: Double = 0.0,
    val bands: List<PeqBandState> = defaultPeqBands(),
    val crossfeedMode: Int = 1, // 0=BS2B, 1=ITD
    val crossfeedLevel: Int = 0, // 0..10
    val loudnessEnabled: Boolean = false,
    val loudnessBassDb: Double = 6.0,
    val loudnessTrebleDb: Double = 4.0,
    val loudnessVolRefDb: Double = -5.0,
    val loudnessNormEnabled: Boolean = false,
    val loudnessNormMode: LoudnessNormMode = LoudnessNormMode.TRACK,
    val loudnessNormTargetLufs: Double = -16.0,
    val nosSincComp: Boolean = false,
    val balanceDb: Double = 0.0,
    val invertPolarity: Boolean = false
) {
    companion object {
        fun defaultPeqBands(): List<PeqBandState> = listOf(
            PeqBandState(true, 1, 32.0, 0.0, 0.71),
            PeqBandState(true, 0, 63.0, 0.0, 1.0),
            PeqBandState(true, 0, 125.0, 0.0, 1.0),
            PeqBandState(true, 0, 250.0, 0.0, 1.0),
            PeqBandState(true, 0, 500.0, 0.0, 1.0),
            PeqBandState(true, 0, 1000.0, 0.0, 1.0),
            PeqBandState(true, 0, 2000.0, 0.0, 1.0),
            PeqBandState(true, 0, 4000.0, 0.0, 1.0),
            PeqBandState(true, 0, 8000.0, 0.0, 1.0),
            PeqBandState(true, 2, 12000.0, 0.0, 0.71),
            PeqBandState(false, 0, 6000.0, 0.0, 2.0),
            PeqBandState(false, 0, 16000.0, 0.0, 1.0)
        )
    }
}

enum class AppLanguage(val code: String) {
    SYSTEM("system"),
    JAPANESE("ja"),
    ENGLISH("en");

    companion object {
        fun fromCode(code: String?): AppLanguage = entries.firstOrNull { it.code == code } ?: SYSTEM
    }
}

data class DspSettings(
    val outputMode: OutputMode = OutputMode.PCM,
    val targetRateMode: TargetRateMode = TargetRateMode.X4,
    val dsdBaseFamily: DsdBaseFamily = DsdBaseFamily.AUTO,
    val filterName: String = "aura-dpss-gauss-medium",
    val modulatorName: String = "sdm7-balanced",
    val pcmShaperName: String = "shaper-5",
    val volumeDb: Double = -6.0,
    val maxVolumeDb: Double = -3.0, // Blast protection ceiling (-40.0 .. 0.0 dB)
    val muted: Boolean = false,
    val safeHeadroom: Boolean = true,
    val useDirectUsbDriver: Boolean = true,
    val firstConnectSafetyVolumeEnabled: Boolean = true,
    val firstConnectSafetyVolumeDb: Double = -40.0,
    val usbOverride: UsbManualOverride = UsbManualOverride(),
    val autoRequestUsbPermission: Boolean = true,
    val gaplessPlaybackEnabled: Boolean = true,
    val appLanguage: AppLanguage = AppLanguage.SYSTEM,
    val upnpRendererEnabled: Boolean = false,
    val drawerSwipeEnabled: Boolean = true, // Enabled by default for quick drawer access from left edge
    val albumGridColumns: Int = 2, // User-adjustable 2..6 columns via pinch zoom or drawer setting
    val lightMode: Boolean = true, // Airy Sky-Mist Frosted-Glass Light Mode (default from v1.2.0)
    val lockScreenArtEnabled: Boolean = false, // Full-screen lock screen artwork overlay (default OFF)
    val organic: OrganicSettings = OrganicSettings(),
    val preDsp: PreDspSettings = PreDspSettings()
)

data class PlaybackUiState(
    val tracks: List<TrackItem> = emptyList(),
    val activeQueueKeys: List<String> = emptyList(),
    val currentIndex: Int = -1,
    val isPlaying: Boolean = false,
    val isPaused: Boolean = false,
    val positionSec: Double = 0.0,
    val durationSec: Double = 0.0,
    val inputInfo: String = "停止中",
    val inputBitrateInfo: String = "",
    val outputInfo: String = "-",
    val compactInputInfo: String = "",
    val compactOutputInfo: String = "",
    val isNativePassthrough: Boolean = false,
    val currentTrackHiRes: Boolean = false,
    val currentTrackDsd: Boolean = false,
    val bitPerfectActive: Boolean = false,
    val repeatMode: RepeatMode = RepeatMode.OFF,
    val shuffleEnabled: Boolean = false,
    val playlists: List<UserPlaylist> = listOf(
        UserPlaylist(FAVORITES_PLAYLIST_ID, "お気に入り", emptyList(), isFavorites = true)
    ),
    val favoriteKeys: Set<String> = emptySet(),
    val undoBanner: UndoBannerState? = null,
    val rtSpeed: Double = 0.0,
    val peakDbtp: Double = -120.0,
    val grDb: Double = 0.0,
    val loudnessNormGainDb: Double = 0.0,
    val firTaps: Int = 0,
    val activeShaperOrder: Int = 0,
    val usbUnderruns: Long = 0L,
    val usbShallowUnderruns: Long = 0L,
    val usbIoDrains: Long = 0L,
    val usbIsoErrors: Long = 0L,
    val usbMaxGapMs: Long = 0L,
    val usbMinInFlight: Long = 0L,
    val usbPrimedUrbs: Long = 0L,
    val usbRingFillMinMs: Long = 0L,
    val errorMessage: String? = null,
    val selfTestReport: String? = null,
    val audioDiagReport: String? = null,
    val usbDacName: String? = null,
    val usbDacVidPid: String? = null,
    val usbDacQuirkName: String? = null,
    val usbDacQuirkNotes: String? = null,
    val usbDacHasAssignedPeq: Boolean = false,
    val usbNegotiationSummary: String? = null,
    val usbPermissionGranted: Boolean = false,
    val fiioDapCapabilities: FiioDapCapabilities = FiioDapCapabilities.NONE,
    val safetyNoticeMessage: String? = null,
    val upnpEnabled: Boolean = false,
    val upnpEndpoint: String = "",
    val upnpTrack: UpnpTrackMetadata? = null,
    val savedFolderLabel: String? = null,
    val isScanning: Boolean = false,
    val scanStatusMessage: String? = null,
    val localFolders: List<LocalFolderConfig> = emptyList(),
    val mediaStoreEnabled: Boolean = false,
    val smbServers: List<SmbServerConfig> = emptyList(),
    val activeSmbServerId: String? = null
)

data class SpectrumTelemetry(
    val levelL: Int = 0,
    val levelR: Int = 0,
    val bands: List<Int> = List(32) { 0 },
    val dbLx10: Int = -999,
    val dbRx10: Int = -999,
    val ovrMask: Int = 0
)

object PresetCatalog {
    // Lightweight & mid-weight mobile-safe filters (4M taps excluded)
    val filters: List<Pair<String, String>>
        get() = listOf(
            "aura-dpss-gauss-medium" to tr("aura-dpss-gauss-medium (バランス・軽量)", "aura-dpss-gauss-medium (Balanced / Light)"),
            "aura-apod-minimax-Linear" to tr("aura-apod-minimax-Linear (直線位相)", "aura-apod-minimax-Linear (Linear Phase)"),
            "aura-apod-minimax-Inter" to tr("aura-apod-minimax-Inter (中間位相)", "aura-apod-minimax-Inter (Intermediate Phase)"),
            "aura-apod-minimax-Min" to tr("aura-apod-minimax-Min (最小位相)", "aura-apod-minimax-Min (Minimum Phase)"),
            "aura-dpss-gauss-long" to tr("aura-dpss-gauss-long (高精度)", "aura-dpss-gauss-long (High Precision)"),
            "aura-hires-clean-Inter" to tr("aura-hires-clean-Inter (ハイレゾ最適)", "aura-hires-clean-Inter (Hi-Res Clean)"),
            "aura-analog-asym-transient" to tr("aura-analog-asym-transient (アナログ過渡)", "aura-analog-asym-transient (Analog Transient)"),
            "aura-analog-nonring-gauss" to tr("aura-analog-nonring-gauss (ノンリンギング)", "aura-analog-nonring-gauss (Non-Ringing)"),
            "aura-analog-adaptive-transient" to tr("aura-analog-adaptive-transient (非LTI適応)", "aura-analog-adaptive-transient (Adaptive Non-LTI)"),
            "casc-sinc-short-Linear" to tr("casc-sinc-short-Linear (超軽量)", "casc-sinc-short-Linear (Ultra-Light)")
        )

    // Lightweight SDM5/SDM7 modulators (Trellis / 512x excluded)
    val modulators: List<Pair<String, String>>
        get() = listOf(
            "sdm7-balanced" to tr("SDM7 Balanced (推奨)", "SDM7 Balanced (Recommended)"),
            "sdm7-light" to tr("SDM7 Light (省電力)", "SDM7 Light (Power-Saving)"),
            "sdm7-ultra-light" to tr("SDM7 Ultra-Light (最軽量)", "SDM7 Ultra-Light (Lightest)"),
            "sdm7-precision" to tr("SDM7 Precision (高精度)", "SDM7 Precision (High Precision)"),
            "sdm5-balanced" to tr("SDM5 Balanced (5次・軽量)", "SDM5 Balanced (5th-Order Light)"),
            "sdm5-light" to tr("SDM5 Light (5次・省電力)", "SDM5 Light (5th-Order Low-Power)")
        )

    val pcmShapers = listOf(
        "shaper-9" to "9th-Order Shaper (176.4k+)",
        "shaper-15" to "15th-Order Ultra (352.8k+)",
        "shaper-5" to "5th-Order Audio-Band",
        "shaped-tpdf" to "Shaped TPDF",
        "tpdf" to "TPDF Dither",
        "none" to "None"
    )
}
