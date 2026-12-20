package com.aurallis.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.io.ByteArrayOutputStream

class AudioHeaderProbeAndLoudnessTest {

    private fun buildFlacStreamInfo(sampleRate: Int, bitsPerSample: Int): ByteArray {
        val out = ByteArray(42)
        out[0] = 'f'.code.toByte()
        out[1] = 'L'.code.toByte()
        out[2] = 'a'.code.toByte()
        out[3] = 'C'.code.toByte()
        out[4] = 0x80.toByte() // last=1, type=0 (STREAMINFO)
        out[7] = 34 // length 34
        val bpsMinus1 = bitsPerSample - 1
        out[18] = ((sampleRate ushr 12) and 0xFF).toByte()
        out[19] = ((sampleRate ushr 4) and 0xFF).toByte()
        out[20] = (((sampleRate and 0x0F) shl 4) or (1 shl 1) or ((bpsMinus1 ushr 4) and 0x01)).toByte()
        out[21] = ((bpsMinus1 and 0x0F) shl 4).toByte()
        return out
    }

    @Test
    fun parsesPlainAndId3PrefixedFlacHiRes() {
        val plain = buildFlacStreamInfo(96000, 24)
        assertEquals(96000 to 24, AudioHeaderProbe.parseHeaderBytes(plain, plain.size, "flac"))

        // Prepend a 24-byte ID3v2.3 header (10-byte header + 14-byte payload)
        val id3 = ByteArray(24)
        id3[0] = 'I'.code.toByte()
        id3[1] = 'D'.code.toByte()
        id3[2] = '3'.code.toByte()
        id3[3] = 3
        id3[9] = 14 // synchsafe size = 14
        val combined = id3 + buildFlacStreamInfo(192000, 24)
        assertEquals(192000 to 24, AudioHeaderProbe.parseHeaderBytes(combined, combined.size, "flac"))
    }

    @Test
    fun parsesWavWithJunkChunkBeforeFmt() {
        val out = ByteArrayOutputStream()
        fun str(s: String) = out.write(s.toByteArray(Charsets.ISO_8859_1))
        fun u32le(v: Int) {
            out.write(v and 0xFF)
            out.write((v ushr 8) and 0xFF)
            out.write((v ushr 16) and 0xFF)
            out.write((v ushr 24) and 0xFF)
        }
        fun u16le(v: Int) {
            out.write(v and 0xFF)
            out.write((v ushr 8) and 0xFF)
        }
        str("RIFF"); u32le(100); str("WAVE")
        str("JUNK"); u32le(16); out.write(ByteArray(16))
        str("fmt "); u32le(16)
        u16le(1) // PCM
        u16le(2) // stereo
        u32le(96000) // sampleRate
        u32le(96000 * 6)
        u16le(6)
        u16le(24) // bitsPerSample
        val bytes = out.toByteArray()
        assertEquals(96000 to 24, AudioHeaderProbe.parseHeaderBytes(bytes, bytes.size, "wav"))
    }

    @Test
    fun parsesAiffCommChunkIeee80() {
        val out = ByteArrayOutputStream()
        fun str(s: String) = out.write(s.toByteArray(Charsets.ISO_8859_1))
        fun u32be(v: Int) {
            out.write((v ushr 24) and 0xFF)
            out.write((v ushr 16) and 0xFF)
            out.write((v ushr 8) and 0xFF)
            out.write(v and 0xFF)
        }
        fun u16be(v: Int) {
            out.write((v ushr 8) and 0xFF)
            out.write(v and 0xFF)
        }
        str("FORM"); u32be(46); str("AIFF")
        str("COMM"); u32be(18)
        u16be(2) // channels
        u32be(1000) // numSampleFrames
        u16be(24) // sampleSize
        // 96000.0 in 80-bit IEEE 754 extended: exp = 16383 + 16 = 0x400F, mantissa = 0xBB80000000000000
        out.write(byteArrayOf(0x40, 0x0F, 0xBB.toByte(), 0x80.toByte(), 0, 0, 0, 0, 0, 0))
        val bytes = out.toByteArray()
        assertEquals(96000 to 24, AudioHeaderProbe.parseHeaderBytes(bytes, bytes.size, "aiff"))
    }

    @Test
    fun parsesAlacM4aAtom() {
        val buf = ByteArray(64)
        // Box size 36 at offset 8, 'alac' at offset 12
        buf[11] = 36
        buf[12] = 'a'.code.toByte()
        buf[13] = 'l'.code.toByte()
        buf[14] = 'a'.code.toByte()
        buf[15] = 'c'.code.toByte()
        // verFlags at 16..19 = 0
        // bitDepth at 12 + 13 = 25
        buf[25] = 24
        // sampleRate at 12 + 28 = 40..43 (96000 = 0x00017700)
        buf[40] = 0x00
        buf[41] = 0x01
        buf[42] = 0x77
        buf[43] = 0x00
        assertEquals(96000 to 24, AudioHeaderProbe.parseHeaderBytes(buf, buf.size, "m4a"))
    }

    @Test
    fun parsesFlacReplayGainAndComputesPeakSafeGain() {
        val out = ByteArrayOutputStream()
        fun u32le(v: Int) {
            out.write(v and 0xFF)
            out.write((v ushr 8) and 0xFF)
            out.write((v ushr 16) and 0xFF)
            out.write((v ushr 24) and 0xFF)
        }
        out.write("fLaC".toByteArray(Charsets.ISO_8859_1))
        // STREAMINFO (non-last, len 34)
        out.write(byteArrayOf(0x00, 0x00, 0x00, 34))
        out.write(ByteArray(34))
        // VORBIS_COMMENT (last=1, type=4)
        val vc = ByteArrayOutputStream()
        val vendor = "test".toByteArray()
        vc.write(byteArrayOf(vendor.size.toByte(), 0, 0, 0))
        vc.write(vendor)
        val tags = listOf("REPLAYGAIN_TRACK_GAIN=-7.50 dB", "REPLAYGAIN_TRACK_PEAK=0.98")
        vc.write(byteArrayOf(tags.size.toByte(), 0, 0, 0))
        for (t in tags) {
            val tb = t.toByteArray(Charsets.UTF_8)
            vc.write(byteArrayOf(tb.size.toByte(), 0, 0, 0))
            vc.write(tb)
        }
        val vcBytes = vc.toByteArray()
        out.write(byteArrayOf(0x84.toByte(), 0x00, 0x00, vcBytes.size.toByte()))
        out.write(vcBytes)

        val full = out.toByteArray()
        val parsed = TrackLoudnessAnalyzer.parseReplayGainFromBytes(full, full.size, "flac")
        assertNotNull(parsed)
        // RG -7.5 dB relative to -18 LUFS => -10.5 LUFS track loudness
        assertEquals(-10.5, parsed!!.integratedLufs, 0.05)
        // Target -14 LUFS => -3.5 dB attenuation
        assertEquals(-3.5, TrackLoudnessAnalyzer.computeTrackGainDb(parsed, -14.0), 0.05)

        // Quiet track with high peak (0.85 linear): boost must be capped so peak stays <= -1.0 dBFS (~0.891)
        val quietDynamic = TrackLoudnessInfo(integratedLufs = -24.0, peakLinear = 0.85, source = "test")
        val cappedGain = TrackLoudnessAnalyzer.computeTrackGainDb(quietDynamic, -14.0)
        assertEquals(0.41, cappedGain, 0.05)
    }
}
