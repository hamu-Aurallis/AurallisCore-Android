package com.aurallis.core

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.hierynomus.msdtyp.AccessMask
import com.hierynomus.mssmb2.SMB2CreateDisposition
import com.hierynomus.mssmb2.SMB2ShareAccess
import com.hierynomus.smbj.share.DiskShare
import com.hierynomus.smbj.share.File as SmbFile
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.EnumSet
import kotlin.math.pow
import kotlin.math.roundToLong

data class AudioMetadataTags(
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val albumArtist: String = "",
    val trackNumber: Int = 0,
    val discNumber: Int = 0,
    val year: String = "",
    val genre: String = "",
    val sampleRate: Int = 0,
    val bitsPerSample: Int = 0,
    val durationMs: Long = 0L,
    val embeddedCueSheet: String = "",
    val embeddedLyrics: String = ""
) {
    val hasAnyTag: Boolean
        get() = title.isNotBlank() || artist.isNotBlank() || album.isNotBlank() ||
            albumArtist.isNotBlank() || trackNumber > 0 || discNumber > 0 ||
            year.isNotBlank() || genre.isNotBlank() || embeddedCueSheet.isNotBlank()
}

/**
 * Random-access byte source abstraction so the exact same fast header-only tag parser
 * works seamlessly over SMB2/SMB3 files, Android SAF / MediaStore file descriptors, and byte arrays (tests).
 */
interface SeekableTagSource {
    val size: Long
    fun readAt(offset: Long, dst: ByteArray, dstOff: Int = 0, len: Int = dst.size - dstOff): Int
}

class ByteArrayTagSource(private val data: ByteArray) : SeekableTagSource {
    override val size: Long = data.size.toLong()
    override fun readAt(offset: Long, dst: ByteArray, dstOff: Int, len: Int): Int {
        if (offset < 0L || offset >= data.size || len <= 0) return 0
        val avail = minOf(len, data.size - offset.toInt())
        System.arraycopy(data, offset.toInt(), dst, dstOff, avail)
        return avail
    }
}

class SmbTagSource(private val file: SmbFile, override val size: Long) : SeekableTagSource {
    // Small 16 KB rolling read-ahead cache avoids multiple SMB round-trips for adjacent header reads
    private val cache = ByteArray(16384)
    private var cacheStart = -1L
    private var cacheLen = 0

    override fun readAt(offset: Long, dst: ByteArray, dstOff: Int, len: Int): Int {
        if (offset < 0L || len <= 0) return 0
        if (size > 0L && offset >= size) return 0
        val want = if (size > 0L) minOf(len.toLong(), size - offset).toInt() else len
        if (want <= 0) return 0

        // Fast hit inside rolling header cache
        if (cacheStart >= 0L && offset >= cacheStart && offset + want <= cacheStart + cacheLen) {
            System.arraycopy(cache, (offset - cacheStart).toInt(), dst, dstOff, want)
            return want
        }

        // For small reads (<= 8 KB), refill rolling 16 KB window in one SMB2 READ
        if (want <= 8192) {
            val fillCap = if (size > 0L) minOf(cache.size.toLong(), size - offset).toInt() else cache.size
            val got = readExactSmb(offset, cache, 0, fillCap)
            if (got <= 0) return 0
            cacheStart = offset
            cacheLen = got
            val copy = minOf(want, got)
            System.arraycopy(cache, 0, dst, dstOff, copy)
            return copy
        }

        return readExactSmb(offset, dst, dstOff, want)
    }

    private fun readExactSmb(offset: Long, dst: ByteArray, dstOff: Int, want: Int): Int {
        var total = 0
        while (total < want) {
            val n = try {
                file.read(dst, offset + total, dstOff + total, want - total)
            } catch (_: Throwable) {
                break
            }
            if (n <= 0) break
            total += n
        }
        return total
    }
}

class PfdTagSource(pfd: ParcelFileDescriptor) : SeekableTagSource, AutoCloseable {
    private val fis = FileInputStream(pfd.fileDescriptor)
    private val channel = fis.channel
    override val size: Long = try { channel.size() } catch (_: Throwable) { -1L }
    private val cache = ByteArray(16384)
    private var cacheStart = -1L
    private var cacheLen = 0

    override fun readAt(offset: Long, dst: ByteArray, dstOff: Int, len: Int): Int {
        if (offset < 0L || len <= 0) return 0
        if (size > 0L && offset >= size) return 0
        val want = if (size > 0L) minOf(len.toLong(), size - offset).toInt() else len
        if (want <= 0) return 0

        if (cacheStart >= 0L && offset >= cacheStart && offset + want <= cacheStart + cacheLen) {
            System.arraycopy(cache, (offset - cacheStart).toInt(), dst, dstOff, want)
            return want
        }
        if (want <= 8192) {
            val fillCap = if (size > 0L) minOf(cache.size.toLong(), size - offset).toInt() else cache.size
            val got = readChannel(offset, cache, 0, fillCap)
            if (got <= 0) return 0
            cacheStart = offset
            cacheLen = got
            val copy = minOf(want, got)
            System.arraycopy(cache, 0, dst, dstOff, copy)
            return copy
        }
        return readChannel(offset, dst, dstOff, want)
    }

    private fun readChannel(offset: Long, dst: ByteArray, dstOff: Int, want: Int): Int {
        val bb = ByteBuffer.wrap(dst, dstOff, want)
        var pos = offset
        var total = 0
        while (total < want) {
            val n = try {
                channel.read(bb, pos)
            } catch (_: Throwable) {
                break
            }
            if (n <= 0) break
            total += n
            pos += n
        }
        return total
    }

    override fun close() {
        try { fis.close() } catch (_: Throwable) {}
    }
}

/**
 * Fast header-only embedded audio metadata reader supporting:
 * - FLAC (plain & ID3v2-prefixed): STREAMINFO + VORBIS_COMMENT (case-insensitive, multi-value ARTIST, CUESHEET)
 *   while seeking right past PICTURE/PADDING blocks without reading artwork bytes.
 * - MP3: ID3v2.2 / v2.3 / v2.4 (skipping APIC/GEOB) + ID3v1 fallback.
 * - WAV / RF64: fmt + data duration + LIST/INFO + id3/ID3 chunks (skipping data payload).
 * - AIFF / AIFC: COMM (80-bit IEEE sample rate) + NAME/AUTH + ID3 chunks (skipping SSND).
 * - DSF: DSD header + fmt + trailing ID3v2 at metadataOffset.
 * - M4A / MP4 / ALAC / AAC: moov -> mvhd / alac / udta.meta.ilst (skipping mdat & covr).
 * - OGG / OPUS: OpusHead/Vorbis ID + OpusTags/VorbisComment (skipping METADATA_BLOCK_PICTURE).
 */
object AudioTagReader {
    private val shiftJisCharset: Charset by lazy {
        try { Charset.forName("MS932") } catch (_: Throwable) {
            try { Charset.forName("Shift_JIS") } catch (_: Throwable) { Charsets.ISO_8859_1 }
        }
    }

    fun readFromUri(context: Context, uri: Uri, extLower: String): AudioMetadataTags {
        return try {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                PfdTagSource(pfd).use { src ->
                    read(src, extLower)
                }
            } ?: AudioMetadataTags()
        } catch (_: Throwable) {
            AudioMetadataTags()
        }
    }

    fun readFromSmbFile(share: DiskShare, smbPath: String, extLower: String, knownSize: Long = 0L): AudioMetadataTags {
        return try {
            share.openFile(
                smbPath,
                EnumSet.of(AccessMask.GENERIC_READ),
                null,
                EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_WRITE, SMB2ShareAccess.FILE_SHARE_DELETE),
                SMB2CreateDisposition.FILE_OPEN,
                null
            ).use { f ->
                val sz = if (knownSize > 0L) knownSize else {
                    try { f.fileInformation.standardInformation.endOfFile } catch (_: Throwable) { 0L }
                }
                read(SmbTagSource(f, sz), extLower)
            }
        } catch (_: Throwable) {
            AudioMetadataTags()
        }
    }

    fun read(src: SeekableTagSource, extLower: String): AudioMetadataTags {
        val ext = extLower.lowercase().trimStart('.')
        return try {
            when (ext) {
                "flac" -> parseFlac(src)
                "mp3" -> parseMp3(src)
                "wav", "wave" -> parseWav(src)
                "aif", "aiff", "aifc" -> parseAiff(src)
                "dsf" -> parseDsf(src)
                "dff" -> parseDff(src)
                "m4a", "mp4", "aac" -> parseMp4(src)
                "ogg", "opus" -> parseOgg(src)
                else -> AudioMetadataTags()
            }
        } catch (_: Throwable) {
            AudioMetadataTags()
        }
    }

    // ---- Shared mutable accumulator ----

    private class TagAcc {
        var title = ""
        val artists = ArrayList<String>(2)
        var album = ""
        var albumArtist = ""
        var trackNumber = 0
        var discNumber = 0
        var year = ""
        var genre = ""
        var sampleRate = 0
        var bitsPerSample = 0
        var durationMs = 0L
        var embeddedCueSheet = ""
        var embeddedLyrics = ""

        val hasAnyTag: Boolean
            get() = title.isNotBlank() || artists.isNotEmpty() || album.isNotBlank() || albumArtist.isNotBlank()

        fun addArtist(v: String) {
            val s = cleanTagValue(v)
            if (s.isNotEmpty() && artists.none { it.equals(s, ignoreCase = true) }) {
                artists.add(s)
            }
        }

        fun setTitleIfEmpty(v: String) {
            val s = cleanTagValue(v)
            if (title.isEmpty() && s.isNotEmpty()) title = s
        }

        fun setAlbumIfEmpty(v: String) {
            val s = cleanTagValue(v)
            if (album.isEmpty() && s.isNotEmpty()) album = s
        }

        fun setAlbumArtistIfEmpty(v: String) {
            val s = cleanTagValue(v)
            if (albumArtist.isEmpty() && s.isNotEmpty()) albumArtist = s
        }

        fun setTrackIfEmpty(v: String) {
            if (trackNumber <= 0) {
                val n = parseLeadingInt(v)
                if (n > 0) trackNumber = n
            }
        }

        fun setDiscIfEmpty(v: String) {
            if (discNumber <= 0) {
                val n = parseLeadingInt(v)
                if (n > 0) discNumber = n
            }
        }

        fun setYearIfEmpty(v: String) {
            val s = cleanTagValue(v)
            if (year.isEmpty() && s.isNotEmpty()) year = s.take(10)
        }

        fun setGenreIfEmpty(v: String) {
            val s = cleanTagValue(v)
            if (genre.isEmpty() && s.isNotEmpty()) genre = s
        }

        fun build(): AudioMetadataTags = AudioMetadataTags(
            title = title,
            artist = artists.joinToString(", "),
            album = album,
            albumArtist = albumArtist,
            trackNumber = trackNumber,
            discNumber = discNumber,
            year = year,
            genre = genre,
            sampleRate = sampleRate,
            bitsPerSample = bitsPerSample,
            durationMs = durationMs,
            embeddedCueSheet = embeddedCueSheet,
            embeddedLyrics = embeddedLyrics
        )
    }

    // ---- FLAC (plain & ID3v2-prefixed) ----

    private fun parseFlac(src: SeekableTagSource): AudioMetadataTags {
        val acc = TagAcc()
        val head = ByteArray(16)
        if (src.readAt(0L, head, 0, 10) < 10) return AudioMetadataTags()

        var pos = 0L
        var id3Fallback: TagAcc? = null
        if (head[0] == 'I'.code.toByte() && head[1] == 'D'.code.toByte() && head[2] == '3'.code.toByte()) {
            val tagSize = syncSafe32(head, 6)
            val footer = if ((head[5].toInt() and 0x10) != 0) 10 else 0
            val nextOff = 10L + tagSize.toLong() + footer.toLong()
            if (nextOff in 10L..(16L * 1024L * 1024L)) {
                val tmp = TagAcc()
                parseId3v2At(src, 0L, tmp)
                id3Fallback = tmp
                pos = nextOff
            }
        }

        val magic = ByteArray(4)
        if (src.readAt(pos, magic, 0, 4) < 4 || !isFourCc(magic, 0, 'f', 'L', 'a', 'C')) {
            return id3Fallback?.build() ?: AudioMetadataTags()
        }
        pos += 4L

        val blkHdr = ByteArray(4)
        var guard = 0
        while (guard++ < 64) {
            if (src.readAt(pos, blkHdr, 0, 4) < 4) break
            val b0 = blkHdr[0].toInt() and 0xFF
            val isLast = (b0 and 0x80) != 0
            val blkType = b0 and 0x7F
            val blkLen = ((blkHdr[1].toInt() and 0xFF) shl 16) or
                ((blkHdr[2].toInt() and 0xFF) shl 8) or
                (blkHdr[3].toInt() and 0xFF)
            val bodyOff = pos + 4L

            if (blkType == 0 && blkLen >= 34) {
                // STREAMINFO
                val si = ByteArray(34)
                if (src.readAt(bodyOff, si, 0, 34) >= 18) {
                    val b10 = si[10].toInt() and 0xFF
                    val b11 = si[11].toInt() and 0xFF
                    val b12 = si[12].toInt() and 0xFF
                    val b13 = si[13].toInt() and 0xFF
                    val sr = (b10 shl 12) or (b11 shl 4) or (b12 ushr 4)
                    val bps = (((b12 and 0x01) shl 4) or (b13 ushr 4)) + 1
                    val totalSamples = ((b13.toLong() and 0x0FL) shl 32) or
                        ((si[14].toLong() and 0xFFL) shl 24) or
                        ((si[15].toLong() and 0xFFL) shl 16) or
                        ((si[16].toLong() and 0xFFL) shl 8) or
                        (si[17].toLong() and 0xFFL)
                    if (sr in 8000..768000) {
                        acc.sampleRate = sr
                        if (totalSamples > 0L) {
                            acc.durationMs = ((totalSamples.toDouble() / sr.toDouble()) * 1000.0).roundToLong()
                        }
                    }
                    if (bps in 4..64) acc.bitsPerSample = bps
                }
            } else if (blkType == 4 && blkLen in 8..(512 * 1024)) {
                // VORBIS_COMMENT — read only this tiny metadata block (PICTURE blocks are skipped by offset!)
                val vc = ByteArray(blkLen)
                val got = src.readAt(bodyOff, vc, 0, blkLen)
                parseVorbisCommentBlock(vc, got, acc)
            }

            pos = bodyOff + blkLen.toLong()
            if (isLast) break
        }

        // Merge any ID3v2 fallback fields if VorbisComment lacked them
        if (id3Fallback != null) {
            acc.setTitleIfEmpty(id3Fallback.title)
            if (acc.artists.isEmpty()) id3Fallback.artists.forEach { acc.addArtist(it) }
            acc.setAlbumIfEmpty(id3Fallback.album)
            acc.setAlbumArtistIfEmpty(id3Fallback.albumArtist)
            if (acc.trackNumber <= 0) acc.trackNumber = id3Fallback.trackNumber
            if (acc.discNumber <= 0) acc.discNumber = id3Fallback.discNumber
            acc.setYearIfEmpty(id3Fallback.year)
            acc.setGenreIfEmpty(id3Fallback.genre)
            if (acc.embeddedLyrics.isEmpty() && id3Fallback.embeddedLyrics.isNotBlank()) {
                acc.embeddedLyrics = id3Fallback.embeddedLyrics
            }
        }
        return acc.build()
    }

    private fun parseVorbisCommentBlock(buf: ByteArray, len: Int, acc: TagAcc) {
        if (len < 8) return
        val vendorLen = u32le(buf, 0)
        if (vendorLen < 0 || 4L + vendorLen.toLong() + 4L > len.toLong()) return
        var pos = 4 + vendorLen
        val count = u32le(buf, pos).coerceIn(0, 1024)
        pos += 4
        for (i in 0 until count) {
            if (pos + 4 > len) break
            val clen = u32le(buf, pos)
            pos += 4
            if (clen < 0 || pos.toLong() + clen.toLong() > len.toLong()) break
            // Skip gigantic base64 METADATA_BLOCK_PICTURE comments without allocating Strings
            if (clen > 65536) {
                pos += clen
                continue
            }
            val raw = String(buf, pos, clen, Charsets.UTF_8)
            pos += clen
            val eq = raw.indexOf('=')
            if (eq <= 0) continue
            val key = raw.substring(0, eq).trim().uppercase()
            val value = raw.substring(eq + 1)
            when (key) {
                "TITLE" -> acc.setTitleIfEmpty(value)
                "ARTIST", "PERFORMER" -> acc.addArtist(value)
                "ALBUMARTIST", "ALBUM ARTIST", "ALBUM_ARTIST", "ENSEMBLE" -> acc.setAlbumArtistIfEmpty(value)
                "ALBUM" -> acc.setAlbumIfEmpty(value)
                "TRACKNUMBER", "TRACK" -> acc.setTrackIfEmpty(value)
                "DISCNUMBER", "DISC" -> acc.setDiscIfEmpty(value)
                "DATE", "YEAR", "ORIGINALDATE" -> acc.setYearIfEmpty(value)
                "GENRE" -> acc.setGenreIfEmpty(value)
                "CUESHEET" -> if (acc.embeddedCueSheet.isEmpty() && value.isNotBlank()) acc.embeddedCueSheet = value
                "LYRICS", "UNSYNCEDLYRICS", "SYNCEDLYRICS" -> if (acc.embeddedLyrics.isEmpty() && value.isNotBlank()) acc.embeddedLyrics = value.trim()
            }
        }
    }

    // ---- MP3 (ID3v2 + ID3v1 fallback) ----

    private fun parseMp3(src: SeekableTagSource): AudioMetadataTags {
        val acc = TagAcc()
        parseId3v2At(src, 0L, acc)
        if (!acc.hasAnyTag && src.size >= 128L) {
            parseId3v1AtTail(src, acc)
        }
        return acc.build()
    }

    private fun parseId3v1AtTail(src: SeekableTagSource, acc: TagAcc) {
        val buf = ByteArray(128)
        if (src.readAt(src.size - 128L, buf, 0, 128) < 128) return
        if (buf[0] != 'T'.code.toByte() || buf[1] != 'A'.code.toByte() || buf[2] != 'G'.code.toByte()) return
        acc.setTitleIfEmpty(decodeSmartBytes(buf, 3, 30))
        acc.addArtist(decodeSmartBytes(buf, 33, 30))
        acc.setAlbumIfEmpty(decodeSmartBytes(buf, 63, 30))
        acc.setYearIfEmpty(decodeSmartBytes(buf, 93, 4))
        // ID3v1.1 track number
        if (buf[125] == 0.toByte() && buf[126] != 0.toByte()) {
            val tn = buf[126].toInt() and 0xFF
            if (tn in 1..255) acc.trackNumber = tn
        }
    }

    // ---- ID3v2.2 / v2.3 / v2.4 (random-access frame walker that skips APIC/GEOB!) ----

    private fun parseId3v2At(src: SeekableTagSource, baseOff: Long, acc: TagAcc) {
        val hdr = ByteArray(10)
        if (src.readAt(baseOff, hdr, 0, 10) < 10) return
        if (hdr[0] != 'I'.code.toByte() || hdr[1] != 'D'.code.toByte() || hdr[2] != '3'.code.toByte()) return
        val verMajor = hdr[3].toInt() and 0xFF
        val flags = hdr[5].toInt() and 0xFF
        val tagSize = syncSafe32(hdr, 6)
        if (tagSize <= 0 || tagSize > 32 * 1024 * 1024) return

        var pos = baseOff + 10L
        val end = baseOff + 10L + tagSize.toLong()

        // Skip optional extended header
        if ((flags and 0x40) != 0 && verMajor >= 3) {
            val extHdr = ByteArray(4)
            if (src.readAt(pos, extHdr, 0, 4) == 4) {
                val extSz = if (verMajor == 4) syncSafe32(extHdr, 0) else u32be(extHdr, 0)
                if (extSz in 4..65536) {
                    pos += if (verMajor == 4) extSz.toLong() else (extSz.toLong() + 4L)
                }
            }
        }

        val frameHdrSize = if (verMajor == 2) 6 else 10
        val fhdr = ByteArray(10)
        var guard = 0
        while (pos + frameHdrSize <= end && guard++ < 128) {
            if (src.readAt(pos, fhdr, 0, frameHdrSize) < frameHdrSize) break
            if (fhdr[0] == 0.toByte()) break

            val frameId = if (verMajor == 2) {
                String(fhdr, 0, 3, Charsets.ISO_8859_1)
            } else {
                String(fhdr, 0, 4, Charsets.ISO_8859_1)
            }
            val frameSize = when (verMajor) {
                2 -> ((fhdr[3].toInt() and 0xFF) shl 16) or ((fhdr[4].toInt() and 0xFF) shl 8) or (fhdr[5].toInt() and 0xFF)
                4 -> syncSafe32(fhdr, 4)
                else -> u32be(fhdr, 4)
            }
            if (frameSize <= 0 || pos + frameHdrSize + frameSize.toLong() > end + 16L) break

            val bodyOff = pos + frameHdrSize
            val isTextInterest = frameId in setOf(
                "TIT2", "TT2", "TPE1", "TP1", "TPE2", "TP2", "TALB", "TAL",
                "TRCK", "TRK", "TPOS", "TPA", "TDRC", "TYER", "TYE", "TCON", "TCO", "TXXX", "USLT", "ULT"
            )
            if (isTextInterest && frameSize <= 65536) {
                val body = ByteArray(frameSize)
                val got = src.readAt(bodyOff, body, 0, frameSize)
                if (got >= 2) {
                    when (frameId) {
                        "USLT", "ULT" -> {
                            val lyr = decodeId3Uslt(body, got)
                            if (lyr.isNotBlank() && acc.embeddedLyrics.isEmpty()) acc.embeddedLyrics = lyr
                        }
                        "TXXX" -> {
                            val parts = decodeId3Txxx(body, got)
                            if (parts != null) {
                                val k = parts.first.trim().uppercase()
                                val v = parts.second
                                if (k == "ALBUMARTIST" || k == "ALBUM ARTIST") acc.setAlbumArtistIfEmpty(v)
                                else if (k == "CUESHEET" && acc.embeddedCueSheet.isEmpty()) acc.embeddedCueSheet = v
                                else if ((k == "LYRICS" || k == "UNSYNCEDLYRICS" || k == "SYNCEDLYRICS") && acc.embeddedLyrics.isEmpty() && v.isNotBlank()) {
                                    acc.embeddedLyrics = v.trim()
                                }
                            }
                        }
                        else -> {
                            val text = decodeId3TextFrame(body, got)
                            when (frameId) {
                                "TIT2", "TT2" -> acc.setTitleIfEmpty(text)
                                "TPE1", "TP1" -> splitId3MultiValue(text).forEach { acc.addArtist(it) }
                                "TPE2", "TP2" -> acc.setAlbumArtistIfEmpty(text)
                                "TALB", "TAL" -> acc.setAlbumIfEmpty(text)
                                "TRCK", "TRK" -> acc.setTrackIfEmpty(text)
                                "TPOS", "TPA" -> acc.setDiscIfEmpty(text)
                                "TDRC", "TYER", "TYE" -> acc.setYearIfEmpty(text)
                                "TCON", "TCO" -> acc.setGenreIfEmpty(cleanId3Genre(text))
                            }
                        }
                    }
                }
            }
            pos = bodyOff + frameSize.toLong()
        }
    }

    private fun decodeId3TextFrame(body: ByteArray, len: Int): String {
        if (len <= 1) return ""
        val enc = body[0].toInt() and 0xFF
        return decodeId3Payload(enc, body, 1, len - 1)
    }

    private fun decodeId3Uslt(body: ByteArray, len: Int): String {
        if (len <= 5) return ""
        val enc = body[0].toInt() and 0xFF
        // Bytes 1..3 are ISO-639-2 language code, followed by null-terminated content descriptor
        val isWide = (enc == 1 || enc == 2)
        var pos = 4
        if (isWide) {
            while (pos + 1 < len && !(body[pos] == 0.toByte() && body[pos + 1] == 0.toByte())) pos += 2
            pos += 2
        } else {
            while (pos < len && body[pos] != 0.toByte()) pos++
            pos += 1
        }
        if (pos >= len) return ""
        return decodeId3Payload(enc, body, pos, len - pos).replace("\u0000", "").trim()
    }

    private fun decodeId3Txxx(body: ByteArray, len: Int): Pair<String, String>? {
        if (len <= 2) return null
        val enc = body[0].toInt() and 0xFF
        val isWide = (enc == 1 || enc == 2)
        var split = -1
        if (isWide) {
            var i = 1
            while (i + 1 < len) {
                if (body[i] == 0.toByte() && body[i + 1] == 0.toByte()) {
                    split = i
                    break
                }
                i += 2
            }
            if (split < 0) return null
            val desc = decodeId3Payload(enc, body, 1, split - 1)
            val valOff = split + 2
            val value = if (valOff < len) decodeId3Payload(enc, body, valOff, len - valOff) else ""
            return desc to value
        } else {
            for (i in 1 until len) {
                if (body[i] == 0.toByte()) {
                    split = i
                    break
                }
            }
            if (split < 0) return null
            val desc = decodeId3Payload(enc, body, 1, split - 1)
            val valOff = split + 1
            val value = if (valOff < len) decodeId3Payload(enc, body, valOff, len - valOff) else ""
            return desc to value
        }
    }

    private fun decodeId3Payload(enc: Int, buf: ByteArray, off: Int, len: Int): String {
        if (len <= 0 || off >= buf.size) return ""
        val safeLen = minOf(len, buf.size - off)
        return when (enc) {
            1 -> {
                // UTF-16 with BOM
                if (safeLen >= 2) {
                    val b0 = buf[off].toInt() and 0xFF
                    val b1 = buf[off + 1].toInt() and 0xFF
                    when {
                        b0 == 0xFF && b1 == 0xFE -> String(buf, off + 2, safeLen - 2, Charsets.UTF_16LE)
                        b0 == 0xFE && b1 == 0xFF -> String(buf, off + 2, safeLen - 2, Charsets.UTF_16BE)
                        else -> String(buf, off, safeLen, Charsets.UTF_16)
                    }
                } else ""
            }
            2 -> String(buf, off, safeLen, Charsets.UTF_16BE)
            3 -> String(buf, off, safeLen, Charsets.UTF_8)
            else -> decodeSmartBytes(buf, off, safeLen) // Handles Shift-JIS written in Latin1 ID3v2.3!
        }.trim('\u0000', ' ', '\t', '\r', '\n')
    }

    private fun splitId3MultiValue(s: String): List<String> =
        s.split('\u0000').map { it.trim() }.filter { it.isNotEmpty() }

    private fun cleanId3Genre(raw: String): String {
        val t = raw.trim()
        // Strip numeric ID3v1 genre prefix like "(17)Rock" -> "Rock"
        val m = Regex("^\\(\\d+\\)(.+)$").find(t)
        return m?.groupValues?.get(1)?.trim() ?: t
    }

    // ---- WAV / RF64 ----

    private fun parseWav(src: SeekableTagSource): AudioMetadataTags {
        val acc = TagAcc()
        val hdr = ByteArray(12)
        if (src.readAt(0L, hdr, 0, 12) < 12) return AudioMetadataTags()
        val isRiff = isFourCc(hdr, 0, 'R', 'I', 'F', 'F') || isFourCc(hdr, 0, 'R', 'F', '6', '4')
        if (!isRiff || !isFourCc(hdr, 8, 'W', 'A', 'V', 'E')) return AudioMetadataTags()

        var pos = 12L
        var byteRate = 0
        var dataSize = 0L
        val chHdr = ByteArray(8)
        var guard = 0
        while ((src.size <= 0L || pos + 8L <= src.size) && guard++ < 48) {
            if (src.readAt(pos, chHdr, 0, 8) < 8) break
            val chSize = u32leLong(chHdr, 4)
            val body = pos + 8L
            when {
                isFourCc(chHdr, 0, 'f', 'm', 't', ' ') && chSize >= 16L -> {
                    val fmt = ByteArray(16)
                    if (src.readAt(body, fmt, 0, 16) >= 16) {
                        val sr = u32le(fmt, 4)
                        byteRate = u32le(fmt, 8)
                        val bps = u16le(fmt, 14)
                        if (sr in 8000..768000) acc.sampleRate = sr
                        if (bps in 4..64) acc.bitsPerSample = bps
                    }
                }
                isFourCc(chHdr, 0, 'd', 'a', 't', 'a') -> {
                    dataSize = chSize
                }
                isFourCc(chHdr, 0, 'L', 'I', 'S', 'T') && chSize in 12L..(256L * 1024L) -> {
                    val listType = ByteArray(4)
                    if (src.readAt(body, listType, 0, 4) == 4 && isFourCc(listType, 0, 'I', 'N', 'F', 'O')) {
                        val infoLen = (chSize - 4L).toInt()
                        val infoBuf = ByteArray(infoLen)
                        val got = src.readAt(body + 4L, infoBuf, 0, infoLen)
                        parseRiffInfo(infoBuf, got, acc)
                    }
                }
                (isFourCc(chHdr, 0, 'i', 'd', '3', ' ') || isFourCc(chHdr, 0, 'I', 'D', '3', ' ')) && chSize >= 10L -> {
                    parseId3v2At(src, body, acc)
                }
            }
            val padded = chSize + (chSize and 1L)
            val next = body + padded
            if (next <= pos) break
            pos = next
        }
        if (byteRate > 0 && dataSize > 0L) {
            acc.durationMs = ((dataSize.toDouble() / byteRate.toDouble()) * 1000.0).roundToLong()
        }
        return acc.build()
    }

    private fun parseRiffInfo(buf: ByteArray, len: Int, acc: TagAcc) {
        var pos = 0
        while (pos + 8 <= len) {
            val id = String(buf, pos, 4, Charsets.ISO_8859_1)
            val sz = u32le(buf, pos + 4)
            val body = pos + 8
            if (sz < 0 || body + sz > len) break
            val v = decodeSmartBytes(buf, body, sz)
            when (id) {
                "INAM" -> acc.setTitleIfEmpty(v)
                "IART" -> acc.addArtist(v)
                "IPRD" -> acc.setAlbumIfEmpty(v)
                "ITRK", "IPRT" -> acc.setTrackIfEmpty(v)
                "ICRD" -> acc.setYearIfEmpty(v)
                "IGNR" -> acc.setGenreIfEmpty(v)
                "TPE2" -> acc.setAlbumArtistIfEmpty(v)
            }
            pos = body + sz + (sz and 1)
        }
    }

    // ---- AIFF / AIFC ----

    private fun parseAiff(src: SeekableTagSource): AudioMetadataTags {
        val acc = TagAcc()
        val hdr = ByteArray(12)
        if (src.readAt(0L, hdr, 0, 12) < 12) return AudioMetadataTags()
        if (!isFourCc(hdr, 0, 'F', 'O', 'R', 'M')) return AudioMetadataTags()
        if (!isFourCc(hdr, 8, 'A', 'I', 'F', 'F') && !isFourCc(hdr, 8, 'A', 'I', 'F', 'C')) return AudioMetadataTags()

        var pos = 12L
        val chHdr = ByteArray(8)
        var guard = 0
        while ((src.size <= 0L || pos + 8L <= src.size) && guard++ < 48) {
            if (src.readAt(pos, chHdr, 0, 8) < 8) break
            val chSize = u32beLong(chHdr, 4)
            val body = pos + 8L
            when {
                isFourCc(chHdr, 0, 'C', 'O', 'M', 'M') && chSize >= 18L -> {
                    val comm = ByteArray(18)
                    if (src.readAt(body, comm, 0, 18) >= 18) {
                        val numFrames = u32beLong(comm, 2)
                        val bps = u16be(comm, 6)
                        val sr = decodeIeee80(comm, 8).toInt()
                        if (sr in 8000..768000) {
                            acc.sampleRate = sr
                            if (numFrames > 0L) {
                                acc.durationMs = ((numFrames.toDouble() / sr.toDouble()) * 1000.0).roundToLong()
                            }
                        }
                        if (bps in 4..64) acc.bitsPerSample = bps
                    }
                }
                isFourCc(chHdr, 0, 'N', 'A', 'M', 'E') && chSize in 1L..4096L -> {
                    val b = ByteArray(chSize.toInt())
                    val g = src.readAt(body, b, 0, b.size)
                    acc.setTitleIfEmpty(decodeSmartBytes(b, 0, g))
                }
                isFourCc(chHdr, 0, 'A', 'U', 'T', 'H') && chSize in 1L..4096L -> {
                    val b = ByteArray(chSize.toInt())
                    val g = src.readAt(body, b, 0, b.size)
                    acc.addArtist(decodeSmartBytes(b, 0, g))
                }
                isFourCc(chHdr, 0, 'I', 'D', '3', ' ') && chSize >= 10L -> {
                    parseId3v2At(src, body, acc)
                }
            }
            val padded = chSize + (chSize and 1L)
            val next = body + padded
            if (next <= pos) break
            pos = next
        }
        return acc.build()
    }

    // ---- DSF ----

    private fun parseDsf(src: SeekableTagSource): AudioMetadataTags {
        val acc = TagAcc()
        acc.bitsPerSample = 1
        val hdr = ByteArray(80)
        val got = src.readAt(0L, hdr, 0, 80)
        if (got < 28 || !isFourCc(hdr, 0, 'D', 'S', 'D', ' ')) {
            acc.sampleRate = 88200
            return acc.build()
        }
        val metaOffset = u64le(hdr, 20)
        if (got >= 76 && isFourCc(hdr, 28, 'f', 'm', 't', ' ')) {
            val dsdFreq = u32le(hdr, 56) // e.g., 2822400 (DSD64)
            val sampleCount = u64le(hdr, 64)
            if (dsdFreq >= 2822400) {
                acc.sampleRate = (dsdFreq / 32).coerceAtLeast(88200)
                if (sampleCount > 0L) {
                    acc.durationMs = ((sampleCount.toDouble() / dsdFreq.toDouble()) * 1000.0).roundToLong()
                }
            } else {
                acc.sampleRate = 88200
            }
        } else {
            acc.sampleRate = 88200
        }
        if (metaOffset > 28L && (src.size <= 0L || metaOffset < src.size)) {
            parseId3v2At(src, metaOffset, acc)
        }
        return acc.build()
    }

    // ---- DFF (DSDIFF) ----

    private fun parseDff(src: SeekableTagSource): AudioMetadataTags {
        val acc = TagAcc()
        acc.bitsPerSample = 1
        val frm = ByteArray(16)
        if (src.readAt(0L, frm, 0, 16) < 16 ||
            !isFourCc(frm, 0, 'F', 'R', 'M', '8') ||
            !isFourCc(frm, 12, 'D', 'S', 'D', ' ')
        ) {
            acc.sampleRate = 88200
            return acc.build()
        }
        val formSize = u64be(frm, 4)
        val fileLimit = if (src.size > 0L) src.size else Long.MAX_VALUE / 4
        val formEnd = minOf(fileLimit, if (formSize > 4L) 12L + formSize else fileLimit)

        var dsdRate = 0L
        var channels = 2
        var dsdDataBytes = 0L
        var pos = 16L
        val chdr = ByteArray(12)
        var guard = 0

        while (pos + 12L <= formEnd && guard++ < 64) {
            if (src.readAt(pos, chdr, 0, 12) < 12) break
            val csz = u64be(chdr, 4)
            val cdata = pos + 12L
            if (csz < 0L || cdata > formEnd) break

            when {
                isFourCc(chdr, 0, 'P', 'R', 'O', 'P') && csz >= 4L -> {
                    val ptype = ByteArray(4)
                    if (src.readAt(cdata, ptype, 0, 4) == 4 && isFourCc(ptype, 0, 'S', 'N', 'D', ' ')) {
                        var sp = cdata + 4L
                        val pend = minOf(formEnd, cdata + csz)
                        val shdr = ByteArray(12)
                        var sguard = 0
                        while (sp + 12L <= pend && sguard++ < 32) {
                            if (src.readAt(sp, shdr, 0, 12) < 12) break
                            val ssz = u64be(shdr, 4)
                            val sdata = sp + 12L
                            if (isFourCc(shdr, 0, 'F', 'S', ' ', ' ') && ssz >= 4L) {
                                val b = ByteArray(4)
                                if (src.readAt(sdata, b, 0, 4) == 4) dsdRate = u32beLong(b, 0)
                            } else if (isFourCc(shdr, 0, 'C', 'H', 'N', 'L') && ssz >= 2L) {
                                val b = ByteArray(2)
                                if (src.readAt(sdata, b, 0, 2) == 2) {
                                    val c = ((b[0].toInt() and 0xFF) shl 8) or (b[1].toInt() and 0xFF)
                                    if (c in 1..8) channels = c
                                }
                            }
                            val nextSp = sdata + ssz + (ssz and 1L)
                            if (nextSp <= sp) break
                            sp = nextSp
                        }
                    }
                }
                isFourCc(chdr, 0, 'D', 'S', 'D', ' ') && csz > 0L -> {
                    dsdDataBytes = csz
                }
                isFourCc(chdr, 0, 'D', 'I', 'I', 'N') && csz >= 12L -> {
                    var sp = cdata
                    val dend = minOf(formEnd, cdata + csz)
                    val shdr = ByteArray(12)
                    var sguard = 0
                    while (sp + 12L <= dend && sguard++ < 32) {
                        if (src.readAt(sp, shdr, 0, 12) < 12) break
                        val ssz = u64be(shdr, 4)
                        val sdata = sp + 12L
                        if ((isFourCc(shdr, 0, 'D', 'I', 'A', 'R') || isFourCc(shdr, 0, 'D', 'I', 'T', 'I')) && ssz in 5L..1024L) {
                            val b = ByteArray(ssz.toInt())
                            if (src.readAt(sdata, b, 0, b.size) == b.size) {
                                val strLen = u32beLong(b, 0).toInt().coerceIn(0, b.size - 4)
                                val txt = String(b, 4, strLen, Charsets.UTF_8).trim()
                                if (txt.isNotBlank()) {
                                    if (isFourCc(shdr, 0, 'D', 'I', 'A', 'R')) acc.addArtist(txt)
                                    if (isFourCc(shdr, 0, 'D', 'I', 'T', 'I')) acc.setTitleIfEmpty(txt)
                                }
                            }
                        }
                        val nextSp = sdata + ssz + (ssz and 1L)
                        if (nextSp <= sp) break
                        sp = nextSp
                    }
                }
                isFourCc(chdr, 0, 'I', 'D', '3', ' ') && csz >= 10L -> {
                    parseId3v2At(src, cdata, acc)
                }
            }
            val nextPos = cdata + csz + (csz and 1L)
            if (nextPos <= pos) break
            pos = nextPos
        }

        if (dsdRate >= 2822400L) {
            acc.sampleRate = (dsdRate / 32L).toInt().coerceAtLeast(88200)
            if (dsdDataBytes > 0L && channels > 0) {
                val bitsPerCh = (dsdDataBytes / channels) * 8L
                acc.durationMs = ((bitsPerCh.toDouble() / dsdRate.toDouble()) * 1000.0).roundToLong()
            }
        } else {
            acc.sampleRate = 88200
        }
        return acc.build()
    }

    // ---- M4A / MP4 / ALAC / AAC ----

    private fun parseMp4(src: SeekableTagSource): AudioMetadataTags {
        val acc = TagAcc()
        val end = if (src.size > 0L) src.size else Long.MAX_VALUE / 4
        walkMp4Boxes(src, 0L, end, 0, acc)
        return acc.build()
    }

    private fun walkMp4Boxes(src: SeekableTagSource, start: Long, end: Long, depth: Int, acc: TagAcc) {
        if (depth > 8) return
        var pos = start
        val hdr = ByteArray(16)
        var guard = 0
        while (pos + 8L <= end && guard++ < 64) {
            if (src.readAt(pos, hdr, 0, 8) < 8) break
            var boxSize = u32beLong(hdr, 0)
            val type = String(hdr, 4, 4, Charsets.ISO_8859_1)
            var hdrLen = 8L
            if (boxSize == 1L) {
                if (src.readAt(pos + 8L, hdr, 8, 8) < 8) break
                boxSize = u64be(hdr, 8)
                hdrLen = 16L
            } else if (boxSize == 0L) {
                boxSize = end - pos
            }
            if (boxSize < hdrLen) break
            val body = pos + hdrLen
            val boxEnd = minOf(end, pos + boxSize)

            when (type) {
                "moov", "udta", "trak", "mdia", "minf", "stbl", "ilst" -> {
                    walkMp4Boxes(src, body, boxEnd, depth + 1, acc)
                }
                "meta" -> {
                    // FullBox: 4-byte version/flags before child boxes
                    if (body + 4L <= boxEnd) {
                        walkMp4Boxes(src, body + 4L, boxEnd, depth + 1, acc)
                    }
                }
                "stsd" -> {
                    if (body + 8L <= boxEnd) {
                        walkMp4Boxes(src, body + 8L, boxEnd, depth + 1, acc)
                    }
                }
                "mvhd" -> {
                    val b = ByteArray(32)
                    val g = src.readAt(body, b, 0, minOf(32L, boxEnd - body).toInt())
                    if (g >= 20) {
                        val ver = b[0].toInt() and 0xFF
                        if (ver == 0 && g >= 20) {
                            val ts = u32beLong(b, 12)
                            val dur = u32beLong(b, 16)
                            if (ts > 0L && dur > 0L) acc.durationMs = ((dur.toDouble() / ts.toDouble()) * 1000.0).roundToLong()
                        } else if (ver == 1 && g >= 32) {
                            val ts = u32beLong(b, 20)
                            val dur = u64be(b, 24)
                            if (ts > 0L && dur > 0L) acc.durationMs = ((dur.toDouble() / ts.toDouble()) * 1000.0).roundToLong()
                        }
                    }
                }
                "alac" -> {
                    val sz = (boxEnd - body).toInt().coerceIn(0, 128)
                    if (sz >= 28) {
                        val b = ByteArray(sz)
                        val g = src.readAt(body, b, 0, sz)
                        // Check nested 'alac' AudioSampleEntry (28-byte audio sample entry + child alac box)
                        if (g >= 60 && isFourCc(b, 32, 'a', 'l', 'a', 'c')) {
                            val bps = b[45].toInt() and 0xFF
                            val sr = u32be(b, 60 - 0) // checked below safely
                            if (bps in setOf(16, 20, 24, 32)) acc.bitsPerSample = bps
                            if (sr in 8000..768000) acc.sampleRate = sr
                        }
                        // Also scan inside the buffer using AudioHeaderProbe's proven ALAC layout
                        val full = ByteArray(sz + 8)
                        System.arraycopy(hdr, 0, full, 0, 8)
                        System.arraycopy(b, 0, full, 8, g)
                        val (sr, bps) = AudioHeaderProbe.parseHeaderBytes(full, g + 8, "m4a")
                        if (sr > 0) acc.sampleRate = sr
                        if (bps > 0) acc.bitsPerSample = bps
                    }
                }
                "\u00A9nam", "\u00A9ART", "aART", "\u00A9alb", "\u00A9day", "\u00A9gen", "trkn", "disk" -> {
                    parseMp4IlstItem(src, type, body, boxEnd, acc)
                }
                // Explicitly skip 'mdat', 'covr', 'free', 'wide', 'skip' by advancing pos = boxEnd!
            }
            pos = boxEnd
        }
    }

    private fun parseMp4IlstItem(src: SeekableTagSource, key: String, start: Long, end: Long, acc: TagAcc) {
        var pos = start
        val hdr = ByteArray(16)
        while (pos + 16L <= end) {
            if (src.readAt(pos, hdr, 0, 16) < 16) break
            val sz = u32beLong(hdr, 0)
            if (sz < 16L || pos + sz > end) break
            if (isFourCc(hdr, 4, 'd', 'a', 't', 'a')) {
                val payloadLen = (sz - 16L).toInt().coerceIn(0, 8192)
                if (payloadLen > 0) {
                    val buf = ByteArray(payloadLen)
                    val g = src.readAt(pos + 16L, buf, 0, payloadLen)
                    when (key) {
                        "\u00A9nam" -> acc.setTitleIfEmpty(String(buf, 0, g, Charsets.UTF_8))
                        "\u00A9ART" -> acc.addArtist(String(buf, 0, g, Charsets.UTF_8))
                        "aART" -> acc.setAlbumArtistIfEmpty(String(buf, 0, g, Charsets.UTF_8))
                        "\u00A9alb" -> acc.setAlbumIfEmpty(String(buf, 0, g, Charsets.UTF_8))
                        "\u00A9day" -> acc.setYearIfEmpty(String(buf, 0, g, Charsets.UTF_8))
                        "\u00A9gen" -> acc.setGenreIfEmpty(String(buf, 0, g, Charsets.UTF_8))
                        "\u00A9lyr" -> {
                            val lyr = String(buf, 0, g, Charsets.UTF_8).replace("\u0000", "").trim()
                            if (lyr.isNotBlank() && acc.embeddedLyrics.isEmpty()) acc.embeddedLyrics = lyr
                        }
                        "trkn" -> if (g >= 4) {
                            val n = u16be(buf, 2)
                            if (n > 0 && acc.trackNumber <= 0) acc.trackNumber = n
                        }
                        "disk" -> if (g >= 4) {
                            val n = u16be(buf, 2)
                            if (n > 0 && acc.discNumber <= 0) acc.discNumber = n
                        }
                    }
                }
                break
            }
            pos += sz
        }
    }

    // ---- OGG / OPUS ----

    private fun parseOgg(src: SeekableTagSource): AudioMetadataTags {
        val acc = TagAcc()
        val buf = ByteArray(32768)
        val got = src.readAt(0L, buf, 0, buf.size)
        if (got < 64 || !isFourCc(buf, 0, 'O', 'g', 'g', 'S')) return AudioMetadataTags()

        // Find OpusHead / Vorbis ID and OpusTags / VorbisComment packets across first ~2 pages
        val packets = ArrayList<ByteArray>(3)
        var pos = 0
        var curPacket = java.io.ByteArrayOutputStream(2048)
        var pages = 0
        while (pos + 27 <= got && pages < 8 && packets.size < 2) {
            if (!isFourCc(buf, pos, 'O', 'g', 'g', 'S')) break
            pages++
            val segCount = buf[pos + 26].toInt() and 0xFF
            val segTableOff = pos + 27
            var dataOff = segTableOff + segCount
            if (dataOff > got) break
            for (i in 0 until segCount) {
                val segLen = buf[segTableOff + i].toInt() and 0xFF
                if (dataOff + segLen > got) break
                if (curPacket.size() < 65536) {
                    curPacket.write(buf, dataOff, segLen)
                }
                dataOff += segLen
                if (segLen < 255) {
                    packets.add(curPacket.toByteArray())
                    curPacket = java.io.ByteArrayOutputStream(2048)
                    if (packets.size >= 2) break
                }
            }
            pos = dataOff
        }

        if (packets.isNotEmpty()) {
            val p0 = packets[0]
            if (p0.size >= 16 && isFourCc(p0, 0, 'O', 'p', 'u', 's')) {
                acc.sampleRate = 48000
            } else if (p0.size >= 16 && p0[0] == 1.toByte() && isFourCc(p0, 1, 'v', 'o', 'r', 'b')) {
                val sr = u32le(p0, 12)
                if (sr in 8000..384000) acc.sampleRate = sr
            }
        }
        if (packets.size >= 2) {
            val p1 = packets[1]
            val commentStart = when {
                p1.size >= 16 && String(p1, 0, 8, Charsets.ISO_8859_1) == "OpusTags" -> 8
                p1.size >= 15 && p1[0] == 3.toByte() && String(p1, 1, 6, Charsets.ISO_8859_1) == "vorbis" -> 7
                else -> -1
            }
            if (commentStart >= 0) {
                val sliced = ByteArray(p1.size - commentStart)
                System.arraycopy(p1, commentStart, sliced, 0, sliced.size)
                parseVorbisCommentBlock(sliced, sliced.size, acc)
            }
        }
        return acc.build()
    }

    // ---- Helpers ----

    fun decodeSmartBytes(buf: ByteArray, off: Int = 0, len: Int = buf.size - off): String {
        if (len <= 0 || off >= buf.size) return ""
        val safeLen = minOf(len, buf.size - off)
        // Trim trailing NULs
        var actualLen = safeLen
        while (actualLen > 0 && buf[off + actualLen - 1] == 0.toByte()) actualLen--
        if (actualLen <= 0) return ""

        // UTF-8 BOM
        if (actualLen >= 3 &&
            (buf[off].toInt() and 0xFF) == 0xEF &&
            (buf[off + 1].toInt() and 0xFF) == 0xBB &&
            (buf[off + 2].toInt() and 0xFF) == 0xBF
        ) {
            return String(buf, off + 3, actualLen - 3, Charsets.UTF_8).trim()
        }

        // Strict UTF-8 check first
        try {
            val dec = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            return dec.decode(ByteBuffer.wrap(buf, off, actualLen)).toString().trim()
        } catch (_: Throwable) {
            // Fallback to Shift-JIS (MS932) — very common for Japanese EAC/ID3/CUE files!
            return try {
                String(buf, off, actualLen, shiftJisCharset).trim()
            } catch (_: Throwable) {
                String(buf, off, actualLen, Charsets.ISO_8859_1).trim()
            }
        }
    }

    private val discFolderRegex = Regex("""^(?:disc|disk|cd)\s*\d+[a-z]?$""", RegexOption.IGNORE_CASE)
    private val leadingTrackNumRegex = Regex("""^\s*\d{1,3}\s*[.\-_\s]+\s*(.+)$""")

    /**
     * Detects tags whose non-ASCII characters (e.g. Japanese) were destroyed into literal '?' (0x3F)
     * during ISO-8859-1 / ANSI ID3v2/ID3v1 ripping (e.g. "????" or "???!????? (BGM Version)"),
     * while preserving legitimate single-'?' titles such as "Why Don't You Be a Cinderella? (M33A)".
     */
    fun isCorruptedQuestionTag(value: String): Boolean {
        val s = value.trim()
        if (s.isEmpty()) return false
        if (s.contains('\uFFFD')) return true
        val qCount = s.count { it == '?' }
        if (qCount == 0) return false
        val hasNonQuestionWordChar = s.any { ch ->
            ch != '?' && !ch.isWhitespace() && ch !in setOf('/', '-', '_', '.', ',', '!', '(', ')', '[', ']', ':', ';', '~', '・')
        }
        if (!hasNonQuestionWordChar && qCount >= 2) return true
        if (s.contains("???")) return true
        if (s.contains("??") && qCount >= 3) return true
        return false
    }

    fun cleanFilenameTitle(fileName: String): String {
        val stem = fileName.substringBeforeLast('.').trim()
        if (stem.isBlank()) return ""
        val stripped = leadingTrackNumRegex.find(stem)?.groupValues?.getOrNull(1)?.trim()
        return if (!stripped.isNullOrBlank()) stripped else stem
    }

    /**
     * Infers (album, artist) from a track's folder hierarchy, skipping multi-disc subfolders
     * such as "DISC 1" / "CD 2" so "田中秀和 / ALBUM / DISC 1" accurately resolves artist="田中秀和".
     */
    fun inferAlbumAndArtistFromPath(
        relSegs: List<String>,
        fallbackRoot: String = "",
        knownAlbum: String = ""
    ): Pair<String, String> {
        val cleaned = relSegs.map { it.trim() }.filter { it.isNotBlank() }.toMutableList()
        while (cleaned.isNotEmpty() && discFolderRegex.matches(cleaned.last())) {
            cleaned.removeAt(cleaned.lastIndex)
        }
        val inferredAlbum = knownAlbum.takeIf { it.isNotBlank() && !isCorruptedQuestionTag(it) }
            ?: cleaned.lastOrNull()
            ?: fallbackRoot
        val artistCandidates = cleaned.filterNot { seg ->
            seg.equals(inferredAlbum, ignoreCase = true) ||
                seg.equals("Music", ignoreCase = true) ||
                seg.equals("端末ライブラリ", ignoreCase = true) ||
                seg.startsWith("NAS:", ignoreCase = true)
        }
        val inferredArtist = artistCandidates.lastOrNull().orEmpty()
        return inferredAlbum to inferredArtist
    }

    /**
     * Self-heals already-cached or scanned TrackItems whose embedded tags contain '????' corruption.
     */
    fun healCorruptedTrackMetadata(track: TrackItem): TrackItem {
        val badTitle = isCorruptedQuestionTag(track.title)
        val badArtist = isCorruptedQuestionTag(track.artist)
        val badAlbumArtist = isCorruptedQuestionTag(track.albumArtist)
        val badAlbum = isCorruptedQuestionTag(track.album)
        if (!badTitle && !badArtist && !badAlbumArtist && !badAlbum) return track

        val (inferredAlbum, inferredArtist) = inferAlbumAndArtistFromPath(
            relSegs = track.relativePath,
            fallbackRoot = track.folderName,
            knownAlbum = if (badAlbum) "" else track.album
        )
        val fixedTitle = if (badTitle && !track.isCueTrack) {
            cleanFilenameTitle(track.fileName).ifBlank { track.title }
        } else track.title
        val fixedAlbum = if (badAlbum) inferredAlbum.ifBlank { track.folderName } else track.album
        val fixedAlbumArtist = if (badAlbumArtist) inferredArtist else track.albumArtist
        val fixedArtist = if (badArtist) {
            fixedAlbumArtist.ifBlank { inferredArtist }
        } else track.artist

        return track.copy(
            title = fixedTitle,
            artist = fixedArtist,
            album = fixedAlbum,
            albumArtist = fixedAlbumArtist
        )
    }

    private fun cleanTagValue(v: String): String {
        val s = v.replace("\u0000", "").trim()
        if (s.equals("<unknown>", ignoreCase = true)) return ""
        if (isCorruptedQuestionTag(s)) return ""
        return s
    }

    private fun parseLeadingInt(s: String): Int {
        val m = Regex("^\\s*(\\d{1,4})").find(s) ?: return 0
        return m.groupValues[1].toIntOrNull() ?: 0
    }

    private fun syncSafe32(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0x7F) shl 21) or
            ((b[off + 1].toInt() and 0x7F) shl 14) or
            ((b[off + 2].toInt() and 0x7F) shl 7) or
            (b[off + 3].toInt() and 0x7F)

    private fun isFourCc(b: ByteArray, off: Int, c0: Char, c1: Char, c2: Char, c3: Char): Boolean =
        off >= 0 && off + 4 <= b.size &&
            b[off] == c0.code.toByte() &&
            b[off + 1] == c1.code.toByte() &&
            b[off + 2] == c2.code.toByte() &&
            b[off + 3] == c3.code.toByte()

    private fun u16le(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or ((b[off + 1].toInt() and 0xFF) shl 8)

    private fun u32le(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)

    private fun u32leLong(b: ByteArray, off: Int): Long = u32le(b, off).toLong() and 0xFFFFFFFFL

    private fun u64le(b: ByteArray, off: Int): Long =
        (b[off].toLong() and 0xFFL) or
            ((b[off + 1].toLong() and 0xFFL) shl 8) or
            ((b[off + 2].toLong() and 0xFFL) shl 16) or
            ((b[off + 3].toLong() and 0xFFL) shl 24) or
            ((b[off + 4].toLong() and 0xFFL) shl 32) or
            ((b[off + 5].toLong() and 0xFFL) shl 40) or
            ((b[off + 6].toLong() and 0xFFL) shl 48) or
            ((b[off + 7].toLong() and 0xFFL) shl 56)

    private fun u16be(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 8) or (b[off + 1].toInt() and 0xFF)

    private fun u32be(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 24) or
            ((b[off + 1].toInt() and 0xFF) shl 16) or
            ((b[off + 2].toInt() and 0xFF) shl 8) or
            (b[off + 3].toInt() and 0xFF)

    private fun u32beLong(b: ByteArray, off: Int): Long = u32be(b, off).toLong() and 0xFFFFFFFFL

    private fun u64be(b: ByteArray, off: Int): Long =
        ((b[off].toLong() and 0xFFL) shl 56) or
            ((b[off + 1].toLong() and 0xFFL) shl 48) or
            ((b[off + 2].toLong() and 0xFFL) shl 40) or
            ((b[off + 3].toLong() and 0xFFL) shl 32) or
            ((b[off + 4].toLong() and 0xFFL) shl 24) or
            ((b[off + 5].toLong() and 0xFFL) shl 16) or
            ((b[off + 6].toLong() and 0xFFL) shl 8) or
            (b[off + 7].toLong() and 0xFFL)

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
}
