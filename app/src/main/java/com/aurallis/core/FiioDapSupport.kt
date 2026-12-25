package com.aurallis.core

import android.os.Build

/**
 * FiiO HiFi Player Third-Party App DSD Native Adaptation Guide support.
 *
 * Official system properties:
 *  - persist.sys.fiio.config=FiiODPA
 *  - persist.sys.fiio.dpa.dsd.native=true
 *  - persist.sys.fiio.config.dsd.native=64|128|256|512
 *  - persist.sys.fiio.config.pcm.sample=384000|768000
 *
 * AudioTrack encoding format:
 *  - Android 12+ (API 31+): 254
 *  - Below Android 12 (API < 31): 21
 *
 * Sample rates (44.1 kHz base, 8 bytes/frame):
 *  - DSD64:  88200 Hz
 *  - DSD128: 176400 Hz
 *  - DSD256: 352800 Hz
 *  - DSD512: 705600 Hz
 */
data class FiioDapCapabilities(
    val isFiioPlayer: Boolean = false,
    val dsdNativeSupported: Boolean = false,
    val maxDsdRate: Int = 0, // 0, 64, 128, 256, 512
    val maxPcmSampleRate: Int = 0, // 0, 384000, 768000
    val audioTrackDsdFormat: Int = FiioDapSupport.FORMAT_ANDROID_12_PLUS,
    val rawConfig: String = "",
    val rawDsdNativeFlag: String = "",
    val rawMaxDsd: String = "",
    val rawMaxPcm: String = ""
) {
    val effectiveMaxAppDsdRate: Int
        get() = maxDsdRate.coerceAtMost(256)

    fun supportsOutputMode(mode: OutputMode): Boolean {
        if (!dsdNativeSupported) return false
        val req = FiioDapSupport.dsdRateForMode(mode) ?: return false
        return req <= maxDsdRate
    }

    fun deviceDisplayLabel(): String {
        if (!isFiioPlayer) return tr("本体・標準オーディオ出力", "Built-in Audio Output")
        val parts = buildList {
            if (dsdNativeSupported && maxDsdRate > 0) add("DSD${effectiveMaxAppDsdRate}")
            if (maxPcmSampleRate > 0) add("PCM ${maxPcmSampleRate / 1000}kHz")
        }
        val dacTag = tr("FiiO 内蔵 DAC", "FiiO Internal DAC")
        return if (parts.isNotEmpty()) {
            "$dacTag (${parts.joinToString(" / ")})"
        } else {
            dacTag
        }
    }

    fun diagnosticSummary(): String = buildString {
        appendLine("  isFiioPlayer       : $isFiioPlayer (persist.sys.fiio.config=\"$rawConfig\")")
        appendLine("  dsdNativeSupported : $dsdNativeSupported (persist.sys.fiio.dpa.dsd.native=\"$rawDsdNativeFlag\")")
        appendLine("  maxDsdNative       : ${if (maxDsdRate > 0) "DSD$maxDsdRate" else "none"} (persist.sys.fiio.config.dsd.native=\"$rawMaxDsd\")")
        appendLine("  maxPcmSampleRate   : ${if (maxPcmSampleRate > 0) "${maxPcmSampleRate}Hz" else "default"} (persist.sys.fiio.config.pcm.sample=\"$rawMaxPcm\")")
        appendLine("  audioTrackFormat   : $audioTrackDsdFormat (API ${Build.VERSION.SDK_INT})")
    }

    companion object {
        val NONE = FiioDapCapabilities()
    }
}

object FiioDapSupport {
    const val PROP_CONFIG = "persist.sys.fiio.config"
    const val PROP_DSD_NATIVE_SUPPORT = "persist.sys.fiio.dpa.dsd.native"
    const val PROP_MAX_DSD_NATIVE = "persist.sys.fiio.config.dsd.native"
    const val PROP_MAX_PCM_SAMPLE = "persist.sys.fiio.config.pcm.sample"

    const val EXPECTED_CONFIG_VALUE = "FiiODPA"

    // Android 12+ (API 31+): 254 (format 21 is ENCODING_PCM_24BIT_PACKED on A12+)
    // Below Android 12 (API < 31): 21
    const val FORMAT_ANDROID_12_PLUS = 254
    const val FORMAT_PRE_ANDROID_12 = 21

    // 8 bytes per AudioTrack frame (two 16-bit L/R pairs = 32 DSD bits per channel per frame)
    const val BYTES_PER_FRAME = 8

    // Neutral DSD silence byte (01101001b -> zero DC offset in both MSB/LSB & swapped byte order)
    const val DSD_SILENCE_BYTE: Byte = 0x69.toByte()

    fun dsdFormatForApi(sdkInt: Int): Int =
        if (sdkInt >= Build.VERSION_CODES.S) FORMAT_ANDROID_12_PLUS else FORMAT_PRE_ANDROID_12

    fun dsdRateForMode(mode: OutputMode): Int? = when (mode) {
        OutputMode.NATIVE_DSD64 -> 64
        OutputMode.NATIVE_DSD128 -> 128
        OutputMode.NATIVE_DSD256 -> 256
        else -> null
    }

    fun audioTrackSampleRateForDsd(dsdRate: Int): Int? = when (dsdRate) {
        64 -> 88200
        128 -> 176400
        256 -> 352800
        512 -> 705600
        else -> null
    }

    fun parse(
        rawConfig: String,
        rawDsdNativeFlag: String,
        rawMaxDsd: String,
        rawMaxPcm: String,
        sdkInt: Int
    ): FiioDapCapabilities {
        val cfg = rawConfig.trim()
        val dsdFlag = rawDsdNativeFlag.trim()
        val maxDsdClean = rawMaxDsd.trim()
        val maxPcmClean = rawMaxPcm.trim()

        val isFiio = cfg.equals(EXPECTED_CONFIG_VALUE, ignoreCase = true)
        val dsdEnabled = isFiio && (dsdFlag.equals("true", ignoreCase = true) || dsdFlag == "1")
        val parsedDsd = maxDsdClean.toIntOrNull()?.takeIf { it in setOf(64, 128, 256, 512) } ?: 0
        val resolvedMaxDsd = when {
            !dsdEnabled -> 0
            parsedDsd > 0 -> parsedDsd
            else -> 64 // Conservative fallback if FiiO flag is true but max property omitted
        }
        val parsedPcm = maxPcmClean.toIntOrNull()?.takeIf { it in 192000..768000 } ?: 0
        val resolvedMaxPcm = if (isFiio) parsedPcm else 0

        return FiioDapCapabilities(
            isFiioPlayer = isFiio,
            dsdNativeSupported = dsdEnabled,
            maxDsdRate = resolvedMaxDsd,
            maxPcmSampleRate = resolvedMaxPcm,
            audioTrackDsdFormat = dsdFormatForApi(sdkInt),
            rawConfig = cfg,
            rawDsdNativeFlag = dsdFlag,
            rawMaxDsd = maxDsdClean,
            rawMaxPcm = maxPcmClean
        )
    }

    fun detect(): FiioDapCapabilities {
        return parse(
            rawConfig = readSystemProperty(PROP_CONFIG),
            rawDsdNativeFlag = readSystemProperty(PROP_DSD_NATIVE_SUPPORT),
            rawMaxDsd = readSystemProperty(PROP_MAX_DSD_NATIVE),
            rawMaxPcm = readSystemProperty(PROP_MAX_PCM_SAMPLE),
            sdkInt = Build.VERSION.SDK_INT
        )
    }

    /**
     * Reads an Android system property via NDK __system_property_get first (exempt from hidden API
     * restrictions on Android 9+), falling back to android.os.SystemProperties reflection if needed.
     */
    fun readSystemProperty(key: String): String {
        val nativeVal = try {
            AurallisNative.nativeGetSystemProperty(key)
        } catch (_: Throwable) {
            ""
        }
        if (nativeVal.isNotEmpty()) return nativeVal
        return try {
            val cls = Class.forName("android.os.SystemProperties")
            val getMethod = cls.getMethod("get", String::class.java, String::class.java)
            (getMethod.invoke(null, key, "") as? String).orEmpty()
        } catch (_: Throwable) {
            ""
        }
    }

    /**
     * Reference implementation of the FiiO DSD Native Adaptation Guide byte-order transform:
     *   input  pDsd[0..7]       = [L0, L1, L2, L3, R0, R1, R2, R3] (MSB-first chronological order)
     *   output pDsdOutput[0..7] = [L1, L0, R1, R0, L3, L2, R3, R2] (H8L8 swapped 16-bit L/R interleaved)
     */
    fun convertDsdU32BeToFiioNative(src: ByteArray, dst: ByteArray, frameCount: Int = src.size / 8) {
        for (i in 0 until frameCount) {
            val off = i * 8
            dst[off + 0] = src[off + 1]
            dst[off + 1] = src[off + 0]
            dst[off + 2] = src[off + 5]
            dst[off + 3] = src[off + 4]
            dst[off + 4] = src[off + 3]
            dst[off + 5] = src[off + 2]
            dst[off + 6] = src[off + 7]
            dst[off + 7] = src[off + 6]
        }
    }
}
