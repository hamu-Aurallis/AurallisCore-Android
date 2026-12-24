package com.aurallis.core

import android.content.Context
import android.net.Uri
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.min
import kotlin.math.pow

data class TrackLoudnessInfo(
    val integratedLufs: Double,
    val peakLinear: Double,
    val source: String
)

/**
 * Computes and caches per-track loudness (ITU-R BS.1770-4 / ReplayGain / R128)
 * so "曲ごと（一定）" loudness normalization applies a clean, constant, peak-safe gain
 * from sample 0 to the end of the track with zero pumping.
 */
object TrackLoudnessAnalyzer {
    private const val PREFS_NAME = "aurallis_loudness_cache_v1"
    private const val PEAK_CEILING_LIN = 0.8912509381337456 // -1.0 dBFS
    private const val MAX_BOOST_DB = 6.0
    private const val MAX_CUT_DB = -18.0
    private const val REPLAYGAIN_REF_LUFS = -18.0
    private const val R128_REF_LUFS = -23.0

    private val memCache = java.util.concurrent.ConcurrentHashMap<String, TrackLoudnessInfo>()

    fun computeTrackGainDb(info: TrackLoudnessInfo, targetLufs: Double): Double {
        val clampedTarget = targetLufs.coerceIn(-23.0, -10.0)
        val rawGainDb = clampedTarget - info.integratedLufs
        val peakSafeMaxDb = if (info.peakLinear > 1e-6) {
            20.0 * log10(PEAK_CEILING_LIN / info.peakLinear)
        } else {
            MAX_BOOST_DB
        }
        return min(rawGainDb, peakSafeMaxDb).coerceIn(MAX_CUT_DB, MAX_BOOST_DB)
    }

    fun getCached(context: Context, trackKey: String): TrackLoudnessInfo? {
        memCache[trackKey]?.let { return it }
        val raw = try {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(trackKey, null)
        } catch (_: Throwable) {
            null
        } ?: return null
        val parts = raw.split(',')
        if (parts.size < 2) return null
        val lufs = parts[0].toDoubleOrNull() ?: return null
        val peak = parts[1].toDoubleOrNull() ?: return null
        val src = parts.getOrNull(2)?.ifBlank { "cache" } ?: "cache"
        return TrackLoudnessInfo(lufs.coerceIn(-60.0, 0.0), peak.coerceIn(0.0, 1.0), src).also {
            memCache[trackKey] = it
        }
    }

    private fun putCached(context: Context, trackKey: String, info: TrackLoudnessInfo) {
        memCache[trackKey] = info
        try {
            val encoded = "${String.format(java.util.Locale.US, "%.2f", info.integratedLufs)},${String.format(java.util.Locale.US, "%.4f", info.peakLinear)},${info.source}"
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putString(trackKey, encoded)
                .apply()
        } catch (_: Throwable) {}
    }

    fun analyzeTrack(context: Context, track: TrackItem): TrackLoudnessInfo? {
        val key = track.stableKey
        getCached(context, key)?.let { return it }

        val ext = track.extension.lowercase()
        val nativeExts = setOf("flac", "wav", "wave", "aif", "aiff", "aifc", "dsf", "dff")

        // 0. CUE virtual tracks share a monolithic album file — sample strictly inside [cueStartSec, cueEndSec]!
        if (track.isCueTrack) {
            val decoded = analyzeViaDecoder(context, track)
            if (decoded != null) {
                putCached(context, key, decoded)
                return decoded
            }
            return null
        }

        // 1. Fast header tag probe (ReplayGain / R128) for local files (< 3 ms!)
        if (!track.isSmb) {
            parseReplayGainFromUri(context, track.uri, ext)?.let { info ->
                putCached(context, key, info)
                return info
            }
        }

        // 2. Fast C++ native ITU-R BS.1770-4 multi-point K-weighted scan
        if (ext in nativeExts) {
            val res = if (track.isSmb) {
                analyzeSmbNative(context, track, ext)
            } else {
                analyzeLocalNative(context, track.uri, ext)
            }
            if (res != null) {
                putCached(context, key, res)
                return res
            }
        }

        // 3. Fallback for MP3 / M4A / OGG / OPUS via UnifiedAudioDecoder (fast 3-point sample, 350ms budget)
        val decoded = analyzeViaDecoder(context, track)
        if (decoded != null) {
            putCached(context, key, decoded)
            return decoded
        }
        return null
    }

    private fun analyzeLocalNative(context: Context, uri: Uri, ext: String): TrackLoudnessInfo? {
        return try {
            val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: return null
            val fd = pfd.detachFd()
            val arr = AurallisNative.nativeAnalyzeFileLoudness(fd, ext, 450)
            if (arr != null && arr.size >= 2) {
                TrackLoudnessInfo(arr[0].coerceIn(-60.0, 0.0), arr[1].coerceIn(0.0, 1.0), "bs1770")
            } else null
        } catch (_: Throwable) {
            null
        }
    }

    private fun analyzeSmbNative(context: Context, track: TrackItem, ext: String): TrackLoudnessInfo? {
        val serverId = track.smbServerId ?: return null
        val smbPath = track.smbPath ?: return null
        val srv = SmbClientManager.loadSavedServers(context).firstOrNull { it.id == serverId } ?: return null
        var src: SmbBufferedSource? = null
        return try {
            src = SmbBufferedSource(srv, smbPath, enablePrefetch = false)
            val totalSize = src.size.coerceAtLeast(track.smbFileSize)
            val arr = AurallisNative.nativeAnalyzeStreamLoudness(src, totalSize, ext, 450)
            if (arr != null && arr.size >= 2) {
                TrackLoudnessInfo(arr[0].coerceIn(-60.0, 0.0), arr[1].coerceIn(0.0, 1.0), "bs1770-smb")
            } else null
        } catch (_: Throwable) {
            null
        } finally {
            try { src?.close() } catch (_: Throwable) {}
        }
    }

    private fun analyzeViaDecoder(context: Context, track: TrackItem): TrackLoudnessInfo? {
        val dec = UnifiedAudioDecoder(context)
        return try {
            val info = dec.openTrack(track)
            val fs = info.sampleRate
            if (fs < 8000) return null
            val cueStart = if (track.isCueTrack) track.cueStartSec.coerceAtLeast(0.0) else 0.0
            val cueEnd = if (track.isCueTrack && track.cueEndSec > cueStart + 0.5) track.cueEndSec else info.durationSec
            val sliceDur = (cueEnd - cueStart).coerceAtLeast(0.0)
            val starts = if (sliceDur <= 15.0) {
                listOf(cueStart)
            } else {
                listOf(cueStart + sliceDur * 0.20, cueStart + sliceDur * 0.48, cueStart + sliceDur * 0.72)
            }
            val deadline = System.currentTimeMillis() + 350L
            val buf = FloatArray(4096 * 2)
            val blockPowers = ArrayList<Double>(24)
            var peak = 0.0
            val blockFrames = (0.4 * fs).toInt().coerceAtLeast(256)

            for (s in starts) {
                if (System.currentTimeMillis() >= deadline) break
                if (s > 0.1) dec.seek(s)
                var readTotal = 0
                val wantTotal = (1.6 * fs).toInt()
                var acc = 0.0
                var cnt = 0
                while (readTotal < wantTotal && System.currentTimeMillis() < deadline) {
                    val got = dec.readStereoFloat(buf, minOf(4096, wantTotal - readTotal))
                    if (got <= 0) break
                    readTotal += got
                    for (i in 0 until got) {
                        val l = buf[2 * i].toDouble().coerceIn(-1.0, 1.0)
                        val r = buf[2 * i + 1].toDouble().coerceIn(-1.0, 1.0)
                        peak = maxOf(peak, abs(l), abs(r))
                        acc += l * l + r * r
                        if (++cnt >= blockFrames) {
                            blockPowers.add(acc / cnt.toDouble())
                            acc = 0.0
                            cnt = 0
                        }
                    }
                }
                if (cnt >= blockFrames / 2) blockPowers.add(acc / cnt.toDouble())
            }
            if (blockPowers.isEmpty()) return null
            val gated1 = blockPowers.filter { it > 1.17e-7 }
            if (gated1.isEmpty()) return null
            val mean1 = gated1.average()
            val gated2 = gated1.filter { it > mean1 * 0.1 }
            val pwr = if (gated2.isNotEmpty()) gated2.average() else mean1
            // RMS approximation with ~+0.8 dB K-weighting offset for typical music
            val lufs = (-0.691 + 10.0 * log10(pwr.coerceAtLeast(1e-12)) + 0.8).coerceIn(-60.0, 0.0)
            TrackLoudnessInfo(lufs, peak.coerceIn(0.0, 1.0), "scan")
        } catch (_: Throwable) {
            null
        } finally {
            try { dec.close() } catch (_: Throwable) {}
        }
    }

    internal fun parseReplayGainFromBytes(bytes: ByteArray, len: Int, ext: String): TrackLoudnessInfo? {
        if (len < 32) return null
        if (ext == "flac") {
            return parseFlacVorbisReplayGain(bytes, len)
        }
        return parseId3v2ReplayGain(bytes, len)
    }

    private fun parseReplayGainFromUri(context: Context, uri: Uri, ext: String): TrackLoudnessInfo? {
        if (ext !in setOf("flac", "mp3", "aif", "aiff")) return null
        return try {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                val buf = ByteArray(65536)
                var total = 0
                while (total < buf.size) {
                    val n = stream.read(buf, total, buf.size - total)
                    if (n <= 0) break
                    total += n
                }
                parseReplayGainFromBytes(buf, total, ext)
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun parseFlacVorbisReplayGain(buf: ByteArray, len: Int): TrackLoudnessInfo? {
        var pos = 0
        if (len >= 10 && buf[0] == 'I'.code.toByte() && buf[1] == 'D'.code.toByte() && buf[2] == '3'.code.toByte()) {
            val sz = ((buf[6].toInt() and 0x7F) shl 21) or ((buf[7].toInt() and 0x7F) shl 14) or
                ((buf[8].toInt() and 0x7F) shl 7) or (buf[9].toInt() and 0x7F)
            pos = 10 + sz + if ((buf[5].toInt() and 0x10) != 0) 10 else 0
        }
        if (pos + 8 > len) return null
        if (buf[pos] != 'f'.code.toByte() || buf[pos + 1] != 'L'.code.toByte() ||
            buf[pos + 2] != 'a'.code.toByte() || buf[pos + 3] != 'C'.code.toByte()
        ) return null
        pos += 4

        var rgGainDb: Double? = null
        var r128GainDb: Double? = null
        var rgPeak: Double? = null

        var guard = 0
        while (pos + 4 <= len && guard++ < 32) {
            val header = buf[pos].toInt() and 0xFF
            val isLast = (header and 0x80) != 0
            val blockType = header and 0x7F
            val blockLen = ((buf[pos + 1].toInt() and 0xFF) shl 16) or
                ((buf[pos + 2].toInt() and 0xFF) shl 8) or
                (buf[pos + 3].toInt() and 0xFF)
            val body = pos + 4
            if (blockType == 4 && body + 8 <= len) {
                val end = minOf(len, body + blockLen)
                val vendorLen = u32le(buf, body)
                var cPos = body + 4 + vendorLen
                if (vendorLen >= 0 && cPos + 4 <= end) {
                    val count = u32le(buf, cPos).coerceIn(0, 512)
                    cPos += 4
                    for (i in 0 until count) {
                        if (cPos + 4 > end) break
                        val clen = u32le(buf, cPos)
                        cPos += 4
                        if (clen < 0 || cPos + clen > end) break
                        val s = String(buf, cPos, clen, Charsets.UTF_8)
                        cPos += clen
                        val eq = s.indexOf('=')
                        if (eq > 0) {
                            val k = s.substring(0, eq).trim().uppercase()
                            val v = s.substring(eq + 1).trim()
                            when (k) {
                                "REPLAYGAIN_TRACK_GAIN" -> rgGainDb = parseDbNumber(v)
                                "REPLAYGAIN_TRACK_PEAK" -> rgPeak = v.toDoubleOrNull()?.coerceIn(0.0, 2.0)
                                "R128_TRACK_GAIN" -> v.toIntOrNull()?.let { r128GainDb = it / 256.0 }
                            }
                        }
                    }
                }
                break
            }
            pos = body + blockLen
            if (isLast || blockLen < 0 || pos >= len) break
        }

        val lufs = when {
            r128GainDb != null -> (R128_REF_LUFS - r128GainDb!!).coerceIn(-60.0, 0.0)
            rgGainDb != null -> (REPLAYGAIN_REF_LUFS - rgGainDb!!).coerceIn(-60.0, 0.0)
            else -> return null
        }
        return TrackLoudnessInfo(lufs, (rgPeak ?: 0.95).coerceIn(0.0, 1.0), "tag")
    }

    private fun parseId3v2ReplayGain(buf: ByteArray, len: Int): TrackLoudnessInfo? {
        if (len < 20 || buf[0] != 'I'.code.toByte() || buf[1] != 'D'.code.toByte() || buf[2] != '3'.code.toByte()) {
            return null
        }
        val ver = buf[3].toInt() and 0xFF
        if (ver != 3 && ver != 4) return null
        val tagSize = ((buf[6].toInt() and 0x7F) shl 21) or ((buf[7].toInt() and 0x7F) shl 14) or
            ((buf[8].toInt() and 0x7F) shl 7) or (buf[9].toInt() and 0x7F)
        val end = minOf(len, 10 + tagSize)
        var pos = 10
        var rgGainDb: Double? = null
        var rgPeak: Double? = null
        var frames = 0
        while (pos + 10 <= end && frames++ < 200) {
            if (buf[pos] == 0.toByte()) break
            val fid = String(buf, pos, 4, Charsets.ISO_8859_1)
            val fsize = if (ver == 4) {
                ((buf[pos + 4].toInt() and 0x7F) shl 21) or ((buf[pos + 5].toInt() and 0x7F) shl 14) or
                    ((buf[pos + 6].toInt() and 0x7F) shl 7) or (buf[pos + 7].toInt() and 0x7F)
            } else {
                ((buf[pos + 4].toInt() and 0xFF) shl 24) or ((buf[pos + 5].toInt() and 0xFF) shl 16) or
                    ((buf[pos + 6].toInt() and 0xFF) shl 8) or (buf[pos + 7].toInt() and 0xFF)
            }
            val body = pos + 10
            if (fsize <= 0 || body + fsize > end) break
            if (fid == "TXXX" && fsize >= 4) {
                val enc = buf[body].toInt() and 0xFF
                val textBytes = buf.copyOfRange(body + 1, body + fsize)
                val decoded = when (enc) {
                    1, 2 -> String(textBytes, Charsets.UTF_16)
                    3 -> String(textBytes, Charsets.UTF_8)
                    else -> String(textBytes, Charsets.ISO_8859_1)
                }
                val parts = decoded.split('\u0000')
                if (parts.size >= 2) {
                    val k = parts[0].trim().uppercase()
                    val v = parts[1].trim()
                    when (k) {
                        "REPLAYGAIN_TRACK_GAIN" -> rgGainDb = parseDbNumber(v)
                        "REPLAYGAIN_TRACK_PEAK" -> rgPeak = v.toDoubleOrNull()?.coerceIn(0.0, 2.0)
                    }
                }
            }
            pos = body + fsize
        }
        val g = rgGainDb ?: return null
        val lufs = (REPLAYGAIN_REF_LUFS - g).coerceIn(-60.0, 0.0)
        return TrackLoudnessInfo(lufs, (rgPeak ?: 0.95).coerceIn(0.0, 1.0), "id3-tag")
    }

    private fun parseDbNumber(raw: String): Double? {
        val cleaned = raw.lowercase().replace("db", "").trim()
        return cleaned.toDoubleOrNull()
    }

    private fun u32le(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)
}
