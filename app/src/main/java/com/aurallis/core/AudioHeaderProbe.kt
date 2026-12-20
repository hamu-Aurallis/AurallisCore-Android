package com.aurallis.core

import android.content.Context
import android.net.Uri
import kotlin.math.pow

/**
 * Fast, allocation-light audio header parser for accurate Hi-Res badge detection across
 * local SAF, MediaStore, and SMB/NAS files.
 *
 * Supports:
 * - DSF / DFF (1-bit DSD -> always Hi-Res)
 * - FLAC (both plain "fLaC" and ID3v2-prefixed FLAC)
 * - WAV / WAVE (walks arbitrary pre-fmt chunks such as JUNK / bext / LIST / pad)
 * - AIFF / AIFC (walks FORM chunks to COMM and decodes 80-bit IEEE 754 extended sample rate)
 * - M4A / MP4 ALAC (scans for 'alac' specific config atom -> sample rate & bit depth)
 */
object AudioHeaderProbe {
    val PROBABLE_HIRES_EXTS = setOf("flac", "wav", "wave", "aif", "aiff", "aifc", "m4a", "mp4")
    val DSD_EXTS = setOf("dsf", "dff")

    fun probeUri(context: Context, uri: Uri, extLower: String): Pair<Int, Int> {
        if (extLower in DSD_EXTS) return 88200 to 1
        if (extLower !in PROBABLE_HIRES_EXTS) return 0 to 0
        return try {
            context.contentResolver.openInputStream(uri)?.use { stream ->
                if (extLower == "flac") {
                    probeFlacStream(stream)
                } else {
                    val bufSize = when (extLower) {
                        "m4a", "mp4" -> 16384
                        else -> 4096
                    }
                    val buf = ByteArray(bufSize)
                    val got = readUpTo(stream, buf, bufSize)
                    parseHeaderBytes(buf, got, extLower)
                }
            } ?: (0 to 0)
        } catch (_: Throwable) {
            0 to 0
        }
    }

    private fun readUpTo(stream: java.io.InputStream, dst: ByteArray, maxBytes: Int): Int {
        var total = 0
        while (total < maxBytes) {
            val n = stream.read(dst, total, maxBytes - total)
            if (n <= 0) break
            total += n
        }
        return total
    }

    private fun probeFlacStream(stream: java.io.InputStream): Pair<Int, Int> {
        val head = ByteArray(64)
        val n = readUpTo(stream, head, head.size)
        if (n < 26) return 0 to 0

        // Fast path: plain FLAC starting at offset 0
        if (isFourCc(head, 0, 'f', 'L', 'a', 'C')) {
            return parseFlacAt(head, n, 0)
        }

        // ID3v2-prefixed FLAC (very common on Hi-Res purchases from mora/e-onkyo/OTOTOY/JRiver)
        if (head[0] == 'I'.code.toByte() && head[1] == 'D'.code.toByte() && head[2] == '3'.code.toByte()) {
            val tagSize = ((head[6].toInt() and 0x7F) shl 21) or
                ((head[7].toInt() and 0x7F) shl 14) or
                ((head[8].toInt() and 0x7F) shl 7) or
                (head[9].toInt() and 0x7F)
            val footer = if ((head[5].toInt() and 0x10) != 0) 10 else 0
            val flacOffset = 10L + tagSize.toLong() + footer.toLong()
            if (flacOffset in 10L..(8L * 1024L * 1024L)) {
                val alreadyRead = n.toLong()
                if (flacOffset + 26L <= alreadyRead) {
                    return parseFlacAt(head, n, flacOffset.toInt())
                }
                var toSkip = flacOffset - alreadyRead
                while (toSkip > 0L) {
                    val skipped = stream.skip(toSkip)
                    if (skipped <= 0L) {
                        val sink = ByteArray(minOf(4096L, toSkip).toInt())
                        val r = stream.read(sink)
                        if (r <= 0) return 0 to 0
                        toSkip -= r
                    } else {
                        toSkip -= skipped
                    }
                }
                val flacHdr = ByteArray(32)
                val fn = readUpTo(stream, flacHdr, flacHdr.size)
                return parseFlacAt(flacHdr, fn, 0)
            }
        }
        return 0 to 0
    }

    fun parseHeaderBytes(buf: ByteArray, len: Int, extLower: String): Pair<Int, Int> {
        if (extLower in DSD_EXTS) return 88200 to 1
        if (len < 16) return 0 to 0
        return when (extLower) {
            "flac" -> {
                if (isFourCc(buf, 0, 'f', 'L', 'a', 'C')) {
                    parseFlacAt(buf, len, 0)
                } else if (buf[0] == 'I'.code.toByte() && buf[1] == 'D'.code.toByte() && buf[2] == '3'.code.toByte()) {
                    val tagSize = ((buf[6].toInt() and 0x7F) shl 21) or
                        ((buf[7].toInt() and 0x7F) shl 14) or
                        ((buf[8].toInt() and 0x7F) shl 7) or
                        (buf[9].toInt() and 0x7F)
                    val footer = if ((buf[5].toInt() and 0x10) != 0) 10 else 0
                    val off = 10 + tagSize + footer
                    if (off >= 0 && off + 26 <= len) parseFlacAt(buf, len, off) else (0 to 0)
                } else {
                    0 to 0
                }
            }
            "wav", "wave" -> parseWav(buf, len)
            "aif", "aiff", "aifc" -> parseAiff(buf, len)
            "m4a", "mp4" -> parseAlacM4a(buf, len)
            else -> 0 to 0
        }
    }

    private fun parseFlacAt(buf: ByteArray, len: Int, off: Int): Pair<Int, Int> {
        if (off < 0 || off + 22 > len) return 0 to 0
        if (!isFourCc(buf, off, 'f', 'L', 'a', 'C')) return 0 to 0
        // Metadata block 0 MUST be STREAMINFO (type 0)
        val blockType = buf[off + 4].toInt() and 0x7F
        if (blockType != 0) return 0 to 0
        val b18 = buf[off + 18].toInt() and 0xFF
        val b19 = buf[off + 19].toInt() and 0xFF
        val b20 = buf[off + 20].toInt() and 0xFF
        val b21 = buf[off + 21].toInt() and 0xFF
        val sr = (b18 shl 12) or (b19 shl 4) or (b20 ushr 4)
        val bps = (((b20 and 0x01) shl 4) or (b21 ushr 4)) + 1
        return if (sr in 8000..768000 && bps in 4..64) (sr to bps) else (0 to 0)
    }

    private fun parseWav(buf: ByteArray, len: Int): Pair<Int, Int> {
        if (len < 36) return 0 to 0
        val isRiff = isFourCc(buf, 0, 'R', 'I', 'F', 'F') || isFourCc(buf, 0, 'R', 'F', '6', '4')
        if (!isRiff || !isFourCc(buf, 8, 'W', 'A', 'V', 'E')) return 0 to 0
        var pos = 12
        var chunks = 0
        while (pos + 8 <= len && chunks < 24) {
            chunks++
            val chunkSize = u32le(buf, pos + 4)
            val body = pos + 8
            if (isFourCc(buf, pos, 'f', 'm', 't', ' ')) {
                if (body + 16 > len) return 0 to 0
                val sr = u32le(buf, body + 4)
                val bps = u16le(buf, body + 14)
                return if (sr in 8000..768000 && bps in 4..64) (sr to bps) else (0 to 0)
            }
            if (chunkSize < 0 || chunkSize > len) break
            val padded = chunkSize + (chunkSize and 1)
            val next = body + padded
            if (next <= pos || next > len) break
            pos = next
        }
        return 0 to 0
    }

    private fun parseAiff(buf: ByteArray, len: Int): Pair<Int, Int> {
        if (len < 36) return 0 to 0
        if (!isFourCc(buf, 0, 'F', 'O', 'R', 'M')) return 0 to 0
        if (!isFourCc(buf, 8, 'A', 'I', 'F', 'F') && !isFourCc(buf, 8, 'A', 'I', 'F', 'C')) return 0 to 0
        var pos = 12
        var chunks = 0
        while (pos + 8 <= len && chunks < 24) {
            chunks++
            val chunkSize = u32be(buf, pos + 4)
            val body = pos + 8
            if (isFourCc(buf, pos, 'C', 'O', 'M', 'M')) {
                if (body + 18 > len) return 0 to 0
                val bps = u16be(buf, body + 6)
                val sr = decodeIeee80(buf, body + 8).toInt()
                return if (sr in 8000..768000 && bps in 4..64) (sr to bps) else (0 to 0)
            }
            if (chunkSize < 0 || chunkSize > len) break
            val padded = chunkSize + (chunkSize and 1)
            val next = body + padded
            if (next <= pos || next > len) break
            pos = next
        }
        return 0 to 0
    }

    private fun parseAlacM4a(buf: ByteArray, len: Int): Pair<Int, Int> {
        // Locate ALACSpecificConfig ('alac' box containing 4-byte version/flags + 24-byte config):
        //   +0..3  : 'alac'
        //   +4..7  : version/flags (0)
        //   +8..11 : frameLength (e.g. 4096)
        //   +13    : bitDepth (16, 20, 24, 32)
        //   +28..31: sampleRate (big-endian uint32)
        var i = 4
        while (i + 32 <= len) {
            if (isFourCc(buf, i, 'a', 'l', 'a', 'c')) {
                val boxSize = u32be(buf, i - 4)
                val verFlags = u32be(buf, i + 4)
                if (boxSize in 32..64 && verFlags == 0) {
                    val bps = buf[i + 13].toInt() and 0xFF
                    val sr = u32be(buf, i + 28)
                    if (sr in 8000..768000 && bps in setOf(16, 20, 24, 32)) {
                        return sr to bps
                    }
                }
            }
            i++
        }
        return 0 to 0
    }

    private fun decodeIeee80(buf: ByteArray, off: Int): Double {
        val exp = ((buf[off].toInt() and 0x7F) shl 8) or (buf[off + 1].toInt() and 0xFF)
        var hiMant = 0L
        for (i in 2..5) hiMant = (hiMant shl 8) or (buf[off + i].toLong() and 0xFFL)
        var loMant = 0L
        for (i in 6..9) loMant = (loMant shl 8) or (buf[off + i].toLong() and 0xFFL)
        if (exp == 0 && hiMant == 0L && loMant == 0L) return 0.0
        val e = exp - 16383
        val v = hiMant.toDouble() * 2.0.pow(e - 31) + loMant.toDouble() * 2.0.pow(e - 63)
        return if ((buf[off].toInt() and 0x80) != 0) -v else v
    }

    private fun isFourCc(b: ByteArray, off: Int, c0: Char, c1: Char, c2: Char, c3: Char): Boolean {
        return off >= 0 && off + 4 <= b.size &&
            b[off] == c0.code.toByte() &&
            b[off + 1] == c1.code.toByte() &&
            b[off + 2] == c2.code.toByte() &&
            b[off + 3] == c3.code.toByte()
    }

    private fun u16le(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    private fun u32le(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)

    private fun u16be(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)

    private fun u32be(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 24) or
            ((b[off + 1].toInt() and 0xFF) shl 16) or
            ((b[off + 2].toInt() and 0xFF) shl 8) or
            (b[off + 3].toInt() and 0xFF)
}
