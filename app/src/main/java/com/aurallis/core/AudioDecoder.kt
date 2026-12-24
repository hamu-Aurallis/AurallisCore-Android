package com.aurallis.core

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min
import kotlin.math.roundToInt

data class DecodedTrackInfo(
    val sampleRate: Int,
    val channels: Int,
    val bitsPerSample: Int,
    val durationSec: Double,
    val codecLabel: String,
    val bitrateKbps: Int = 0
)

/**
 * Unified high-precision audio file decoder:
 * - Native C++ bit-exact FP64 reader for WAV (8/16/24/32 PCM & 32/64 Float), AIFF/AIFC, and DSF (DSD64..256).
 * - Android MediaExtractor + MediaCodec (requesting ENCODING_PCM_FLOAT on API 31+) for FLAC, MP3, M4A (ALAC/AAC), OGG, OPUS.
 */
class UnifiedAudioDecoder(private val context: Context) {
    private var pfd: ParcelFileDescriptor? = null
    private var smbSource: SmbBufferedSource? = null
    private var httpSource: HttpBufferedSource? = null
    private var nativeFileHandle: Long = 0L

    private var extractor: MediaExtractor? = null
    private var codec: MediaCodec? = null
    private var inputEos = false
    private var outputEos = false
    private var codecPcmEncoding = AudioFormat.ENCODING_PCM_16BIT
    private var codecChannels = 2
    private val leftoverFloats = FloatArray(65536)
    private var leftoverCount = 0
    private var leftoverOffset = 0

    var info: DecodedTrackInfo = DecodedTrackInfo(44100, 2, 16, 0.0, "")
        private set

    private fun computeBitrateKbps(
        codecLabel: String,
        sampleRate: Int,
        channels: Int,
        bitsPerSample: Int,
        durationSec: Double,
        totalFileBytes: Long,
        formatBitrateBps: Int = 0
    ): Int {
        if (formatBitrateBps > 0) {
            return ((formatBitrateBps + 500) / 1000).coerceAtLeast(1)
        }
        val ch = channels.coerceAtLeast(1)
        if (codecLabel.startsWith("DSF") || codecLabel.startsWith("DFF")) {
            // Native 1-bit DSD bitrate: e.g. DSD64 (88.2k decimated * 32 * 2ch = 5645 kbps)
            val dsdFactor = if (sampleRate == 88200 || sampleRate == 96000) 32L else 32L
            return ((sampleRate.toLong() * dsdFactor * ch + 500L) / 1000L).toInt().coerceAtLeast(1)
        }
        if (codecLabel.startsWith("WAV") || codecLabel == "AIFF") {
            val bits = bitsPerSample.coerceAtLeast(16)
            return ((sampleRate.toLong() * ch * bits + 500L) / 1000L).toInt().coerceAtLeast(1)
        }
        if (totalFileBytes > 0L && durationSec > 0.5) {
            val bps = (totalFileBytes.toDouble() * 8.0) / durationSec
            return (bps / 1000.0).roundToInt().coerceAtLeast(1)
        }
        return 0
    }

    fun openTrack(track: TrackItem): DecodedTrackInfo {
        if (track.isSmb) {
            val cfg = AudioPlaybackEngine.getSmbServer(track.smbServerId)
                ?: throw IllegalStateException("SMB サーバー設定が見つかりません")
            return openSmb(cfg, track.smbPath!!, track.extension)
        }
        return open(track.uri, track.extension)
    }

    fun openSmb(config: SmbServerConfig, smbPath: String, extensionHint: String): DecodedTrackInfo {
        close()
        val ext = extensionHint.lowercase().trimStart('.')
        val src = SmbBufferedSource(config, smbPath, enablePrefetch = true)
        val totalSize = try {
            src.open()
        } catch (t: Throwable) {
            try { src.close() } catch (_: Throwable) {}
            throw IllegalStateException("SMB ファイルを開けませんでした: ${t.message ?: t.javaClass.simpleName}", t)
        }
        if (totalSize <= 0L) {
            try { src.close() } catch (_: Throwable) {}
            throw IllegalStateException("SMB ファイルが空です")
        }
        smbSource = src

        // Try native C++ bit-exact FP64 reader first for FLAC, WAV, AIFF, DSF, DFF over 8 MB read-ahead RAM cache
        if (ext in setOf("flac", "wav", "wave", "aif", "aiff", "aifc", "dsf", "dff") || ext.isEmpty()) {
            val h = AurallisNative.nativeFileOpenStream(src, totalSize, ext)
            if (h != 0L) {
                val arr = AurallisNative.nativeFileGetInfo(h)
                if (arr != null && arr.size >= 5) {
                    nativeFileHandle = h
                    val codecName = when (arr[4].toInt()) {
                        1 -> "WAV PCM"
                        2 -> "WAV Float"
                        3 -> "AIFF"
                        4 -> "DSF (Native DSD)"
                        5 -> "FLAC (Native FP64)"
                        6 -> "DFF (Native DSD)"
                        else -> "Native"
                    }
                    val sr = arr[0].toInt()
                    val ch = arr[1].toInt()
                    val bps = arr[2].toInt()
                    val dur = arr[3]
                    info = DecodedTrackInfo(
                        sampleRate = sr,
                        channels = ch,
                        bitsPerSample = bps,
                        durationSec = dur,
                        codecLabel = codecName,
                        bitrateKbps = computeBitrateKbps(codecName, sr, ch, bps, dur, totalSize)
                    )
                    return info
                } else {
                    AurallisNative.nativeFileClose(h)
                }
            }
        }

        // Fallback to Android MediaExtractor + MediaCodec via MediaDataSource (MP3, M4A/AAC/ALAC, OGG, OPUS)
        val ex = MediaExtractor()
        ex.setDataSource(src)
        return openMediaExtractorTrack(ex, totalSize)
    }

    fun openHttpStream(url: String, protocolInfoHint: String = ""): DecodedTrackInfo {
        close()
        val src = HttpBufferedSource(context, url, protocolInfoHint = protocolInfoHint)
        val totalSize = try {
            src.open()
        } catch (t: Throwable) {
            try { src.close() } catch (_: Throwable) {}
            throw IllegalStateException("UPnP ストリームを開けませんでした: ${t.message ?: t.javaClass.simpleName}", t)
        }
        httpSource = src
        val ext = src.detectedExtension

        // Try native C++ bit-exact FP64 reader first for FLAC, WAV, AIFF, DSF, DFF
        if (ext in setOf("flac", "wav", "wave", "aif", "aiff", "aifc", "dsf", "dff") || ext.isEmpty()) {
            val streamSize = if (totalSize > 0L) totalSize else Long.MAX_VALUE / 4
            val h = AurallisNative.nativeFileOpenStream(src, streamSize, ext)
            if (h != 0L) {
                val arr = AurallisNative.nativeFileGetInfo(h)
                if (arr != null && arr.size >= 5) {
                    nativeFileHandle = h
                    val codecName = when (arr[4].toInt()) {
                        1 -> "WAV PCM"
                        2 -> "WAV Float"
                        3 -> "AIFF"
                        4 -> "DSF (Native DSD)"
                        5 -> "FLAC (Native FP64)"
                        6 -> "DFF (Native DSD)"
                        else -> "Native"
                    }
                    val sr = arr[0].toInt()
                    val ch = arr[1].toInt()
                    val bps = arr[2].toInt()
                    val dur = arr[3]
                    info = DecodedTrackInfo(
                        sampleRate = sr,
                        channels = ch,
                        bitsPerSample = bps,
                        durationSec = dur,
                        codecLabel = codecName,
                        bitrateKbps = computeBitrateKbps(codecName, sr, ch, bps, dur, totalSize)
                    )
                    return info
                } else {
                    AurallisNative.nativeFileClose(h)
                }
            }
        }

        val ex = MediaExtractor()
        ex.setDataSource(src)
        return openMediaExtractorTrack(ex, totalSize)
    }

    fun open(uri: Uri, extensionHint: String): DecodedTrackInfo {
        close()
        val ext = extensionHint.lowercase().trimStart('.')
        val descriptor = context.contentResolver.openFileDescriptor(uri, "r")
            ?: throw IllegalStateException("ファイルを開けませんでした")
        pfd = descriptor
        val totalSize = try { descriptor.statSize } catch (_: Throwable) { -1L }

        // Try native C++ bit-exact reader first for FLAC, WAV, AIFF, DSF, DFF (immune to Android vendor MediaCodec quirks)
        if (ext in setOf("flac", "wav", "wave", "aif", "aiff", "aifc", "dsf", "dff") || ext.isEmpty()) {
            val h = AurallisNative.nativeFileOpen(descriptor.fd, ext)
            if (h != 0L) {
                val arr = AurallisNative.nativeFileGetInfo(h)
                if (arr != null && arr.size >= 5) {
                    nativeFileHandle = h
                    val codecName = when (arr[4].toInt()) {
                        1 -> "WAV PCM"
                        2 -> "WAV Float"
                        3 -> "AIFF"
                        4 -> "DSF (Native DSD)"
                        5 -> "FLAC (Native FP64)"
                        6 -> "DFF (Native DSD)"
                        else -> "Native"
                    }
                    val sr = arr[0].toInt()
                    val ch = arr[1].toInt()
                    val bps = arr[2].toInt()
                    val dur = arr[3]
                    info = DecodedTrackInfo(
                        sampleRate = sr,
                        channels = ch,
                        bitsPerSample = bps,
                        durationSec = dur,
                        codecLabel = codecName,
                        bitrateKbps = computeBitrateKbps(codecName, sr, ch, bps, dur, totalSize)
                    )
                    return info
                } else {
                    AurallisNative.nativeFileClose(h)
                }
            }
        }

        // Fallback to Android MediaExtractor + MediaCodec (FLAC, MP3, M4A/AAC/ALAC, OGG, OPUS, etc.)
        val ex = MediaExtractor()
        ex.setDataSource(descriptor.fileDescriptor)
        return openMediaExtractorTrack(ex, totalSize)
    }

    private fun openMediaExtractorTrack(ex: MediaExtractor, totalFileBytes: Long = -1L): DecodedTrackInfo {
        var trackIndex = -1
        var format: MediaFormat? = null
        for (i in 0 until ex.trackCount) {
            val fmt = ex.getTrackFormat(i)
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("audio/")) {
                trackIndex = i
                format = fmt
                break
            }
        }
        if (trackIndex < 0 || format == null) {
            ex.release()
            throw IllegalStateException("音声トラックが見つかりません")
        }

        ex.selectTrack(trackIndex)
        val mime = format.getString(MediaFormat.KEY_MIME)!!
        val sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L
        val bits = if (format.containsKey("bits-per-sample")) format.getInteger("bits-per-sample") else 0
        val formatBitrateBps = if (format.containsKey(MediaFormat.KEY_BIT_RATE)) {
            try { format.getInteger(MediaFormat.KEY_BIT_RATE) } catch (_: Throwable) { 0 }
        } else 0

        val mc = MediaCodec.createDecoderByType(mime)
        mc.configure(format, null, null, 0)
        mc.start()

        extractor = ex
        codec = mc
        inputEos = false
        outputEos = false
        codecChannels = channels
        codecPcmEncoding = try {
            val outFmt = mc.outputFormat
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && outFmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                outFmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
            } else {
                AudioFormat.ENCODING_PCM_16BIT
            }
        } catch (_: Throwable) {
            AudioFormat.ENCODING_PCM_16BIT
        }
        leftoverCount = 0
        leftoverOffset = 0

        val niceCodec = when {
            mime.contains("flac") -> "FLAC"
            mime.contains("mpeg") -> "MP3"
            mime.contains("mp4a") -> "AAC/M4A"
            mime.contains("alac") -> "ALAC"
            mime.contains("vorbis") -> "OGG"
            mime.contains("opus") -> "OPUS"
            else -> mime.removePrefix("audio/").uppercase()
        }
        val durSec = durationUs / 1_000_000.0
        val resolvedBits = if (bits > 0) bits else 16
        info = DecodedTrackInfo(
            sampleRate = sampleRate,
            channels = channels,
            bitsPerSample = resolvedBits,
            durationSec = durSec,
            codecLabel = niceCodec,
            bitrateKbps = computeBitrateKbps(niceCodec, sampleRate, channels, resolvedBits, durSec, totalFileBytes, formatBitrateBps)
        )
        return info
    }

    fun seek(seconds: Double) {
        val clamped = seconds.coerceIn(0.0, info.durationSec.coerceAtLeast(0.0))
        if (nativeFileHandle != 0L) {
            AurallisNative.nativeFileSeek(nativeFileHandle, clamped)
            return
        }
        val ex = extractor ?: return
        val mc = codec ?: return
        ex.seekTo((clamped * 1_000_000.0).toLong(), MediaExtractor.SEEK_TO_CLOSEST_SYNC)
        mc.flush()
        inputEos = false
        outputEos = false
        leftoverCount = 0
        leftoverOffset = 0
    }

    /**
     * Reads up to [maxFrames] stereo float32 frames into [outStereo] (length >= maxFrames * 2).
     * Returns number of frames written, or 0 on EOF.
     */
    fun readStereoFloat(outStereo: FloatArray, maxFrames: Int): Int {
        if (nativeFileHandle != 0L) {
            return AurallisNative.nativeFileReadFloat(nativeFileHandle, outStereo, maxFrames)
        }

        val ex = extractor ?: return 0
        val mc = codec ?: return 0
        var writtenFrames = 0

        // First drain any leftover decoded floats
        if (leftoverOffset < leftoverCount) {
            val availFrames = (leftoverCount - leftoverOffset) / 2
            val take = min(availFrames, maxFrames)
            System.arraycopy(leftoverFloats, leftoverOffset, outStereo, 0, take * 2)
            leftoverOffset += take * 2
            writtenFrames += take
            if (leftoverOffset >= leftoverCount) {
                leftoverOffset = 0
                leftoverCount = 0
            }
            if (writtenFrames >= maxFrames) return writtenFrames
        }

        val bufInfo = MediaCodec.BufferInfo()
        var stallCount = 0
        while (writtenFrames < maxFrames && !outputEos && stallCount < 64) {
            if (!inputEos) {
                val inIdx = mc.dequeueInputBuffer(4000)
                if (inIdx >= 0) {
                    val inBuf = mc.getInputBuffer(inIdx)!!
                    val sz = ex.readSampleData(inBuf, 0)
                    if (sz < 0) {
                        mc.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputEos = true
                    } else {
                        mc.queueInputBuffer(inIdx, 0, sz, ex.sampleTime, 0)
                        ex.advance()
                    }
                }
            }

            val outIdx = mc.dequeueOutputBuffer(bufInfo, 8000)
            when {
                outIdx >= 0 -> {
                    stallCount = 0
                    val outBuf = mc.getOutputBuffer(outIdx)
                    if (outBuf != null && bufInfo.size > 0) {
                        outBuf.position(bufInfo.offset)
                        outBuf.limit(bufInfo.offset + bufInfo.size)
                        writtenFrames += decodeMediaCodecBuffer(outBuf, outStereo, writtenFrames, maxFrames)
                    }
                    mc.releaseOutputBuffer(outIdx, false)
                    if ((bufInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        outputEos = true
                    }
                }
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val fmt = mc.outputFormat
                    if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                        codecChannels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && fmt.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                        codecPcmEncoding = fmt.getInteger(MediaFormat.KEY_PCM_ENCODING)
                    }
                }
                else -> {
                    stallCount++
                }
            }
        }
        return writtenFrames
    }

    private fun decodeMediaCodecBuffer(
        buf: ByteBuffer,
        outStereo: FloatArray,
        startFrames: Int,
        maxFrames: Int
    ): Int {
        buf.order(ByteOrder.LITTLE_ENDIAN)
        val ch = codecChannels.coerceAtLeast(1)
        val bytesPerSample = when (codecPcmEncoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> 4
            AudioFormat.ENCODING_PCM_32BIT -> 4
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
            else -> 2
        }
        val frameBytes = bytesPerSample * ch
        val totalFrames = buf.remaining() / frameBytes
        var written = 0

        fun readOneSample(): Float = when (codecPcmEncoding) {
            AudioFormat.ENCODING_PCM_FLOAT -> buf.float
            AudioFormat.ENCODING_PCM_32BIT -> buf.int / 2147483648.0f
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
                val b0 = buf.get().toInt() and 0xFF
                val b1 = buf.get().toInt() and 0xFF
                val b2 = buf.get().toInt() and 0xFF
                var v = b0 or (b1 shl 8) or (b2 shl 16)
                if ((v and 0x800000) != 0) v = v or -0x1000000
                v / 8388608.0f
            }
            else -> buf.short / 32768.0f
        }

        for (i in 0 until totalFrames) {
            val l = readOneSample()
            val r = if (ch >= 2) readOneSample() else l
            for (c in 2 until ch) readOneSample()

            if (startFrames + written < maxFrames) {
                val idx = (startFrames + written) * 2
                outStereo[idx] = l
                outStereo[idx + 1] = r
                written++
            } else if (leftoverCount + 2 <= leftoverFloats.size) {
                leftoverFloats[leftoverCount++] = l
                leftoverFloats[leftoverCount++] = r
            }
        }
        return written
    }

    fun close() {
        if (nativeFileHandle != 0L) {
            AurallisNative.nativeFileClose(nativeFileHandle)
            nativeFileHandle = 0L
        }
        try { codec?.stop() } catch (_: Throwable) {}
        try { codec?.release() } catch (_: Throwable) {}
        codec = null
        try { extractor?.release() } catch (_: Throwable) {}
        extractor = null
        try { smbSource?.close() } catch (_: Throwable) {}
        smbSource = null
        try { httpSource?.close() } catch (_: Throwable) {}
        httpSource = null
        try { pfd?.close() } catch (_: Throwable) {}
        pfd = null
        leftoverCount = 0
        leftoverOffset = 0
    }
}
