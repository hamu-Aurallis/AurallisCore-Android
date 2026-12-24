package com.aurallis.core

import android.content.Context
import android.net.Uri
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.RandomAccessFile

data class MetadataEditRequest(
    val title: String? = null,
    val artist: String? = null,
    val album: String? = null,
    val albumArtist: String? = null,
    val trackNumber: Int? = null,
    val discNumber: Int? = null,
    val year: String? = null,
    val genre: String? = null
)

data class TagWriteOutcome(
    val writtenToFile: Boolean,
    val message: String
)

/**
 * Safe local audio metadata tag editor:
 * - Directly writes embedded tags to local FLAC (VorbisComment), MP3 (ID3v2.3), DSF (ID3v2.3),
 *   WAV (`id3 ` ID3v2.3), and AIFF/AIFC (`ID3 ` ID3v2.3) via a verified temp file, preserving
 *   all audio frames, embedded cover art (`PICTURE` / `APIC`), ReplayGain, and CUESHEET blocks.
 * - Falls back cleanly to a persistent local metadata override store when a file is read-only
 *   (e.g., MediaStore Scoped Storage or read-only SAF grant) or in an unsupported container.
 */
object AudioTagEditor {
    private const val PREF_OVERRIDES = "aurallis_meta_overrides_v1"

    // ---- Persistent Local Metadata Override Store (for read-only SAF / MediaStore / M4A / OGG) ----

    fun saveOverride(context: Context, stableKey: String, track: TrackItem) {
        try {
            val o = JSONObject()
            o.put("title", track.title)
            o.put("artist", track.artist)
            o.put("album", track.album)
            o.put("albumArtist", track.albumArtist)
            o.put("tn", track.trackNumber)
            o.put("dn", track.discNumber)
            o.put("year", track.year)
            o.put("genre", track.genre)
            context.getSharedPreferences(PREF_OVERRIDES, Context.MODE_PRIVATE).edit()
                .putString(stableKey, o.toString())
                .apply()
        } catch (_: Throwable) {}
    }

    fun clearOverride(context: Context, stableKey: String) {
        try {
            context.getSharedPreferences(PREF_OVERRIDES, Context.MODE_PRIVATE).edit()
                .remove(stableKey)
                .apply()
        } catch (_: Throwable) {}
    }

    fun applyOverrides(context: Context, tracks: List<TrackItem>): List<TrackItem> {
        val prefs = try {
            context.getSharedPreferences(PREF_OVERRIDES, Context.MODE_PRIVATE)
        } catch (_: Throwable) {
            return tracks
        }
        val all = prefs.all
        if (all.isEmpty()) return tracks
        return tracks.map { t ->
            if (t.isSmb || t.isCueTrack) return@map t
            val raw = (all[t.stableKey] as? String) ?: (all[t.uri.toString()] as? String) ?: return@map t
            try {
                val o = JSONObject(raw)
                t.copy(
                    title = o.optString("title", t.title).ifBlank { t.title },
                    artist = o.optString("artist", t.artist),
                    album = o.optString("album", t.album).ifBlank { t.album },
                    albumArtist = o.optString("albumArtist", t.albumArtist),
                    trackNumber = o.optInt("tn", t.trackNumber),
                    discNumber = o.optInt("dn", t.discNumber),
                    year = o.optString("year", t.year),
                    genre = o.optString("genre", t.genre),
                    tagsLoaded = true
                )
            } catch (_: Throwable) {
                t
            }
        }
    }

    fun applyRequestToTrack(track: TrackItem, req: MetadataEditRequest): TrackItem {
        return track.copy(
            title = req.title?.trim()?.takeIf { it.isNotEmpty() } ?: track.title,
            artist = req.artist?.trim() ?: track.artist,
            album = req.album?.trim()?.takeIf { it.isNotEmpty() } ?: track.album,
            albumArtist = req.albumArtist?.trim() ?: track.albumArtist,
            trackNumber = req.trackNumber?.coerceAtLeast(0) ?: track.trackNumber,
            discNumber = req.discNumber?.coerceAtLeast(0) ?: track.discNumber,
            year = req.year?.trim() ?: track.year,
            genre = req.genre?.trim() ?: track.genre,
            tagsLoaded = true
        )
    }

    /**
     * Attempts to write tags directly into the local audio file referenced by [uri].
     * Always works on a temp copy first and validates the output before writing back to [uri].
     */
    fun writeToLocalUri(
        context: Context,
        uri: Uri,
        extLower: String,
        req: MetadataEditRequest
    ): TagWriteOutcome {
        val ext = extLower.lowercase().trimStart('.')
        if (ext !in setOf("flac", "mp3", "dsf", "wav", "wave", "aif", "aiff", "aifc")) {
            return TagWriteOutcome(false, "アプリ内ライブラリに保存しました（.$ext はファイル直接書込非対応）")
        }

        val srcTmp = File(context.cacheDir, "tag_src_${System.nanoTime()}.$ext")
        val dstTmp = File(context.cacheDir, "tag_dst_${System.nanoTime()}.$ext")
        try {
            // 1. Copy original audio file to temp
            val copied = context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(srcTmp).use { output ->
                    input.copyTo(output, 65536)
                }
                true
            } ?: false
            if (!copied || srcTmp.length() < 32L) {
                return TagWriteOutcome(false, "ファイル読込に失敗したためライブラリ表示のみ更新しました")
            }

            // 2. Rewrite embedded tags into dstTmp
            val ok = when (ext) {
                "flac" -> rewriteFlac(srcTmp, dstTmp, req)
                "mp3" -> rewriteMp3(srcTmp, dstTmp, req)
                "dsf" -> rewriteDsf(srcTmp, dstTmp, req)
                "wav", "wave" -> rewriteWav(srcTmp, dstTmp, req)
                "aif", "aiff", "aifc" -> rewriteAiff(srcTmp, dstTmp, req)
                else -> false
            }
            if (!ok || !dstTmp.exists() || dstTmp.length() < 32L) {
                return TagWriteOutcome(false, "ファイル構造保護のためライブラリ表示のみ更新しました")
            }

            // 3. Write verified dstTmp back into the user's local URI
            val wroteBack = try {
                val os = try {
                    context.contentResolver.openOutputStream(uri, "wt")
                } catch (_: Throwable) {
                    context.contentResolver.openOutputStream(uri, "w")
                }
                if (os != null) {
                    os.use { out ->
                        FileInputStream(dstTmp).use { inp ->
                            inp.copyTo(out, 65536)
                        }
                        out.flush()
                    }
                    true
                } else {
                    false
                }
            } catch (_: Throwable) {
                false
            }

            return if (wroteBack) {
                TagWriteOutcome(true, "音声ファイル本体とライブラリを更新しました")
            } else {
                TagWriteOutcome(false, "ライブラリ表示を更新しました（ファイル書込権限なし）")
            }
        } catch (_: Throwable) {
            return TagWriteOutcome(false, "ライブラリ表示を更新しました（ファイル書込不可）")
        } finally {
            try { srcTmp.delete() } catch (_: Throwable) {}
            try { dstTmp.delete() } catch (_: Throwable) {}
        }
    }

    // ---- Binary Format Rewriters (tested directly via JUnit on File!) ----

    internal fun rewriteFlac(src: File, dst: File, req: MetadataEditRequest): Boolean {
        RandomAccessFile(src, "r").use { raf ->
            val fileLen = raf.length()
            if (fileLen < 42L) return false

            // Check optional leading ID3v2 tag
            val head10 = ByteArray(10)
            raf.seek(0L)
            raf.readFully(head10)
            var flacStart = 0L
            var updatedLeadingId3: ByteArray? = null
            if (head10[0] == 'I'.code.toByte() && head10[1] == 'D'.code.toByte() && head10[2] == '3'.code.toByte()) {
                val id3Size = syncSafe32(head10, 6)
                val footer = if ((head10[5].toInt() and 0x10) != 0) 10 else 0
                val endOff = 10L + id3Size.toLong() + footer.toLong()
                if (endOff in 10L until fileLen) {
                    val oldId3 = ByteArray(endOff.toInt())
                    raf.seek(0L)
                    raf.readFully(oldId3)
                    updatedLeadingId3 = buildUpdatedId3v23(oldId3, req)
                    flacStart = endOff
                }
            }

            raf.seek(flacStart)
            val magic = ByteArray(4)
            raf.readFully(magic)
            if (String(magic, Charsets.ISO_8859_1) != "fLaC") return false

            data class FlacBlock(val type: Int, val body: ByteArray)
            val blocks = ArrayList<FlacBlock>()
            var existingVc: ByteArray? = null
            var audioOffset = flacStart + 4L
            var pos = flacStart + 4L
            val bh = ByteArray(4)
            var guard = 0
            while (pos + 4L <= fileLen && guard++ < 128) {
                raf.seek(pos)
                raf.readFully(bh)
                val b0 = bh[0].toInt() and 0xFF
                val isLast = (b0 and 0x80) != 0
                val type = b0 and 0x7F
                val len = ((bh[1].toInt() and 0xFF) shl 16) or
                    ((bh[2].toInt() and 0xFF) shl 8) or
                    (bh[3].toInt() and 0xFF)
                val bodyOff = pos + 4L
                if (bodyOff + len.toLong() > fileLen) return false
                if (type == 4) {
                    val vc = ByteArray(len)
                    raf.seek(bodyOff)
                    raf.readFully(vc)
                    existingVc = vc
                } else if (type != 1) { // Drop old PADDING, we'll add neat 1 KB padding at end
                    val body = ByteArray(len)
                    raf.seek(bodyOff)
                    raf.readFully(body)
                    blocks.add(FlacBlock(type, body))
                }
                pos = bodyOff + len.toLong()
                if (isLast) {
                    audioOffset = pos
                    break
                }
            }
            if (blocks.isEmpty() || blocks[0].type != 0) return false // STREAMINFO must be block 0

            val newVc = buildUpdatedVorbisComment(existingVc, req)
            if (newVc.size >= 0xFFFFFF) return false

            val outBlocks = ArrayList<FlacBlock>(blocks.size + 2)
            outBlocks.add(blocks[0]) // STREAMINFO first
            outBlocks.add(FlacBlock(4, newVc)) // VORBIS_COMMENT right after STREAMINFO (instant scan!)
            for (i in 1 until blocks.size) outBlocks.add(blocks[i])
            outBlocks.add(FlacBlock(1, ByteArray(512))) // Small 512-byte PADDING block

            FileOutputStream(dst).use { out ->
                if (updatedLeadingId3 != null) out.write(updatedLeadingId3)
                out.write("fLaC".toByteArray(Charsets.ISO_8859_1))
                for (i in outBlocks.indices) {
                    val blk = outBlocks[i]
                    val lastFlag = if (i == outBlocks.lastIndex) 0x80 else 0
                    val sz = blk.body.size
                    out.write(lastFlag or (blk.type and 0x7F))
                    out.write((sz ushr 16) and 0xFF)
                    out.write((sz ushr 8) and 0xFF)
                    out.write(sz and 0xFF)
                    out.write(blk.body)
                }
                // Stream remaining audio frames byte-for-byte
                raf.seek(audioOffset)
                val copyBuf = ByteArray(65536)
                while (true) {
                    val n = raf.read(copyBuf)
                    if (n <= 0) break
                    out.write(copyBuf, 0, n)
                }
                out.flush()
            }
            return true
        }
    }

    private fun buildUpdatedVorbisComment(existing: ByteArray?, req: MetadataEditRequest): ByteArray {
        var vendor = "Aurallis Core"
        val preserved = ArrayList<Pair<String, String>>()
        val editedKeys = HashSet<String>()
        if (req.title != null) editedKeys.add("TITLE")
        if (req.artist != null) { editedKeys.add("ARTIST"); editedKeys.add("PERFORMER") }
        if (req.album != null) editedKeys.add("ALBUM")
        if (req.albumArtist != null) {
            editedKeys.add("ALBUMARTIST"); editedKeys.add("ALBUM ARTIST"); editedKeys.add("ALBUM_ARTIST")
        }
        if (req.trackNumber != null) { editedKeys.add("TRACKNUMBER"); editedKeys.add("TRACK") }
        if (req.discNumber != null) { editedKeys.add("DISCNUMBER"); editedKeys.add("DISC") }
        if (req.year != null) { editedKeys.add("DATE"); editedKeys.add("YEAR") }
        if (req.genre != null) editedKeys.add("GENRE")

        if (existing != null && existing.size >= 8) {
            val vLen = u32le(existing, 0)
            if (vLen >= 0 && 4L + vLen + 4L <= existing.size) {
                vendor = String(existing, 4, vLen, Charsets.UTF_8)
                var pos = 4 + vLen
                val count = u32le(existing, pos).coerceIn(0, 2048)
                pos += 4
                for (i in 0 until count) {
                    if (pos + 4 > existing.size) break
                    val clen = u32le(existing, pos)
                    pos += 4
                    if (clen < 0 || pos.toLong() + clen > existing.size) break
                    val s = String(existing, pos, clen, Charsets.UTF_8)
                    pos += clen
                    val eq = s.indexOf('=')
                    if (eq > 0) {
                        val k = s.substring(0, eq).trim()
                        val v = s.substring(eq + 1)
                        if (k.uppercase() !in editedKeys) {
                            preserved.add(k to v)
                        }
                    }
                }
            }
        }

        val finalList = ArrayList<Pair<String, String>>(preserved.size + 8)
        req.title?.trim()?.takeIf { it.isNotEmpty() }?.let { finalList.add("TITLE" to it) }
        req.artist?.trim()?.takeIf { it.isNotEmpty() }?.let { finalList.add("ARTIST" to it) }
        req.album?.trim()?.takeIf { it.isNotEmpty() }?.let { finalList.add("ALBUM" to it) }
        req.albumArtist?.trim()?.takeIf { it.isNotEmpty() }?.let { finalList.add("ALBUMARTIST" to it) }
        req.trackNumber?.takeIf { it > 0 }?.let { finalList.add("TRACKNUMBER" to it.toString()) }
        req.discNumber?.takeIf { it > 0 }?.let { finalList.add("DISCNUMBER" to it.toString()) }
        req.year?.trim()?.takeIf { it.isNotEmpty() }?.let { finalList.add("DATE" to it) }
        req.genre?.trim()?.takeIf { it.isNotEmpty() }?.let { finalList.add("GENRE" to it) }
        finalList.addAll(preserved)

        val baos = ByteArrayOutputStream(512)
        val vendorBytes = vendor.toByteArray(Charsets.UTF_8)
        writeU32Le(baos, vendorBytes.size)
        baos.write(vendorBytes)
        writeU32Le(baos, finalList.size)
        for ((k, v) in finalList) {
            val entry = "$k=$v".toByteArray(Charsets.UTF_8)
            writeU32Le(baos, entry.size)
            baos.write(entry)
        }
        return baos.toByteArray()
    }

    internal fun rewriteMp3(src: File, dst: File, req: MetadataEditRequest): Boolean {
        RandomAccessFile(src, "r").use { raf ->
            val fileLen = raf.length()
            if (fileLen < 16L) return false
            val head10 = ByteArray(10)
            raf.seek(0L)
            raf.readFully(head10)

            var audioStart = 0L
            var oldId3: ByteArray? = null
            if (head10[0] == 'I'.code.toByte() && head10[1] == 'D'.code.toByte() && head10[2] == '3'.code.toByte()) {
                val sz = syncSafe32(head10, 6)
                val footer = if ((head10[5].toInt() and 0x10) != 0) 10 else 0
                val total = 10L + sz.toLong() + footer.toLong()
                if (total in 10L..fileLen) {
                    oldId3 = ByteArray(total.toInt())
                    raf.seek(0L)
                    raf.readFully(oldId3)
                    audioStart = total
                }
            }
            val newId3 = buildUpdatedId3v23(oldId3, req)
            FileOutputStream(dst).use { out ->
                out.write(newId3)
                raf.seek(audioStart)
                val buf = ByteArray(65536)
                while (true) {
                    val n = raf.read(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                }
                out.flush()
            }
            return true
        }
    }

    internal fun rewriteDsf(src: File, dst: File, req: MetadataEditRequest): Boolean {
        RandomAccessFile(src, "r").use { raf ->
            val fileLen = raf.length()
            if (fileLen < 92L) return false
            val dsdHdr = ByteArray(28)
            raf.seek(0L)
            raf.readFully(dsdHdr)
            if (String(dsdHdr, 0, 4, Charsets.ISO_8859_1) != "DSD ") return false

            val oldMetaOff = u64le(dsdHdr, 20)
            val audioEnd = if (oldMetaOff in 28L until fileLen) oldMetaOff else fileLen
            var oldId3: ByteArray? = null
            if (oldMetaOff in 28L until fileLen && (fileLen - oldMetaOff) <= 32L * 1024L * 1024L) {
                oldId3 = ByteArray((fileLen - oldMetaOff).toInt())
                raf.seek(oldMetaOff)
                raf.readFully(oldId3)
            }
            val newId3 = buildUpdatedId3v23(oldId3, req)
            val newMetaOff = audioEnd
            val newTotalSize = newMetaOff + newId3.size.toLong()
            putU64Le(dsdHdr, 12, newTotalSize)
            putU64Le(dsdHdr, 20, newMetaOff)

            FileOutputStream(dst).use { out ->
                out.write(dsdHdr)
                raf.seek(28L)
                var remain = audioEnd - 28L
                val buf = ByteArray(65536)
                while (remain > 0L) {
                    val n = raf.read(buf, 0, minOf(buf.size.toLong(), remain).toInt())
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    remain -= n
                }
                out.write(newId3)
                out.flush()
            }
            return true
        }
    }

    internal fun rewriteWav(src: File, dst: File, req: MetadataEditRequest): Boolean {
        RandomAccessFile(src, "r").use { raf ->
            val fileLen = raf.length()
            if (fileLen < 44L || fileLen > 0x7F000000L) return false // Guard 32-bit RIFF size limit
            val riffHdr = ByteArray(12)
            raf.seek(0L)
            raf.readFully(riffHdr)
            if (String(riffHdr, 0, 4, Charsets.ISO_8859_1) != "RIFF" ||
                String(riffHdr, 8, 4, Charsets.ISO_8859_1) != "WAVE"
            ) return false

            data class ChunkSpan(val id: String, val startOff: Long, val size: Long)
            val keepChunks = ArrayList<ChunkSpan>()
            var oldId3: ByteArray? = null
            var pos = 12L
            val ch = ByteArray(8)
            while (pos + 8L <= fileLen) {
                raf.seek(pos)
                raf.readFully(ch)
                val id = String(ch, 0, 4, Charsets.ISO_8859_1)
                val sz = u32leLong(ch, 4)
                val body = pos + 8L
                if (body + sz > fileLen) break
                if (id.equals("id3 ", ignoreCase = true)) {
                    if (sz in 10L..(32L * 1024L * 1024L)) {
                        oldId3 = ByteArray(sz.toInt())
                        raf.seek(body)
                        raf.readFully(oldId3)
                    }
                } else {
                    keepChunks.add(ChunkSpan(id, pos, sz))
                }
                val next = body + sz + (sz and 1L)
                if (next <= pos) break
                pos = next
            }
            if (keepChunks.isEmpty()) return false

            val newId3 = buildUpdatedId3v23(oldId3, req)
            var payloadBytes = 4L // "WAVE"
            for (c in keepChunks) payloadBytes += 8L + c.size + (c.size and 1L)
            payloadBytes += 8L + newId3.size.toLong() + (newId3.size and 1).toLong()
            if (payloadBytes > 0xFFFFFFFFL) return false

            FileOutputStream(dst).use { out ->
                out.write("RIFF".toByteArray(Charsets.ISO_8859_1))
                writeU32Le(out, payloadBytes.toInt())
                out.write("WAVE".toByteArray(Charsets.ISO_8859_1))
                val buf = ByteArray(65536)
                for (c in keepChunks) {
                    val total = 8L + c.size + (c.size and 1L)
                    raf.seek(c.startOff)
                    var rem = minOf(total, fileLen - c.startOff)
                    while (rem > 0L) {
                        val n = raf.read(buf, 0, minOf(buf.size.toLong(), rem).toInt())
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        rem -= n
                    }
                    if (total > fileLen - c.startOff) out.write(0) // trailing pad byte if source omitted it
                }
                out.write("id3 ".toByteArray(Charsets.ISO_8859_1))
                writeU32Le(out, newId3.size)
                out.write(newId3)
                if ((newId3.size and 1) != 0) out.write(0)
                out.flush()
            }
            return true
        }
    }

    internal fun rewriteAiff(src: File, dst: File, req: MetadataEditRequest): Boolean {
        RandomAccessFile(src, "r").use { raf ->
            val fileLen = raf.length()
            if (fileLen < 44L || fileLen > 0x7F000000L) return false
            val formHdr = ByteArray(12)
            raf.seek(0L)
            raf.readFully(formHdr)
            val formType = String(formHdr, 8, 4, Charsets.ISO_8859_1)
            if (String(formHdr, 0, 4, Charsets.ISO_8859_1) != "FORM" ||
                (formType != "AIFF" && formType != "AIFC")
            ) return false

            data class ChunkSpan(val id: String, val startOff: Long, val size: Long)
            val keepChunks = ArrayList<ChunkSpan>()
            var oldId3: ByteArray? = null
            var pos = 12L
            val ch = ByteArray(8)
            while (pos + 8L <= fileLen) {
                raf.seek(pos)
                raf.readFully(ch)
                val id = String(ch, 0, 4, Charsets.ISO_8859_1)
                val sz = u32beLong(ch, 4)
                val body = pos + 8L
                if (body + sz > fileLen) break
                if (id == "ID3 ") {
                    if (sz in 10L..(32L * 1024L * 1024L)) {
                        oldId3 = ByteArray(sz.toInt())
                        raf.seek(body)
                        raf.readFully(oldId3)
                    }
                } else {
                    keepChunks.add(ChunkSpan(id, pos, sz))
                }
                val next = body + sz + (sz and 1L)
                if (next <= pos) break
                pos = next
            }
            if (keepChunks.isEmpty()) return false

            val newId3 = buildUpdatedId3v23(oldId3, req)
            var payloadBytes = 4L
            for (c in keepChunks) payloadBytes += 8L + c.size + (c.size and 1L)
            payloadBytes += 8L + newId3.size.toLong() + (newId3.size and 1).toLong()
            if (payloadBytes > 0xFFFFFFFFL) return false

            FileOutputStream(dst).use { out ->
                out.write("FORM".toByteArray(Charsets.ISO_8859_1))
                writeU32Be(out, payloadBytes.toInt())
                out.write(formType.toByteArray(Charsets.ISO_8859_1))
                val buf = ByteArray(65536)
                for (c in keepChunks) {
                    val total = 8L + c.size + (c.size and 1L)
                    raf.seek(c.startOff)
                    var rem = minOf(total, fileLen - c.startOff)
                    while (rem > 0L) {
                        val n = raf.read(buf, 0, minOf(buf.size.toLong(), rem).toInt())
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        rem -= n
                    }
                    if (total > fileLen - c.startOff) out.write(0)
                }
                out.write("ID3 ".toByteArray(Charsets.ISO_8859_1))
                writeU32Be(out, newId3.size)
                out.write(newId3)
                if ((newId3.size and 1) != 0) out.write(0)
                out.flush()
            }
            return true
        }
    }

    // ---- ID3v2.3 Builder (UTF-16LE with BOM, preserves existing APIC & untouched frames!) ----

    private fun buildUpdatedId3v23(existingId3: ByteArray?, req: MetadataEditRequest): ByteArray {
        val replacedIds = HashSet<String>()
        if (req.title != null) replacedIds.add("TIT2")
        if (req.artist != null) replacedIds.add("TPE1")
        if (req.album != null) replacedIds.add("TALB")
        if (req.albumArtist != null) replacedIds.add("TPE2")
        if (req.trackNumber != null) replacedIds.add("TRCK")
        if (req.discNumber != null) replacedIds.add("TPOS")
        if (req.year != null) { replacedIds.add("TYER"); replacedIds.add("TDRC") }
        if (req.genre != null) replacedIds.add("TCON")

        val framesBaos = ByteArrayOutputStream(1024)

        // Write updated text frames
        req.title?.trim()?.takeIf { it.isNotEmpty() }?.let { writeId3v23TextFrame(framesBaos, "TIT2", it) }
        req.artist?.trim()?.takeIf { it.isNotEmpty() }?.let { writeId3v23TextFrame(framesBaos, "TPE1", it) }
        req.album?.trim()?.takeIf { it.isNotEmpty() }?.let { writeId3v23TextFrame(framesBaos, "TALB", it) }
        req.albumArtist?.trim()?.takeIf { it.isNotEmpty() }?.let { writeId3v23TextFrame(framesBaos, "TPE2", it) }
        req.trackNumber?.takeIf { it > 0 }?.let { writeId3v23TextFrame(framesBaos, "TRCK", it.toString()) }
        req.discNumber?.takeIf { it > 0 }?.let { writeId3v23TextFrame(framesBaos, "TPOS", it.toString()) }
        req.year?.trim()?.takeIf { it.isNotEmpty() }?.let { writeId3v23TextFrame(framesBaos, "TYER", it) }
        req.genre?.trim()?.takeIf { it.isNotEmpty() }?.let { writeId3v23TextFrame(framesBaos, "TCON", it) }

        // Preserve all untouched frames from existing ID3v2.3 / v2.4 (including APIC cover art!)
        if (existingId3 != null && existingId3.size >= 10 &&
            existingId3[0] == 'I'.code.toByte() && existingId3[1] == 'D'.code.toByte() && existingId3[2] == '3'.code.toByte()
        ) {
            val verMajor = existingId3[3].toInt() and 0xFF
            val flags = existingId3[5].toInt() and 0xFF
            val tagSize = syncSafe32(existingId3, 6)
            if (verMajor in 3..4 && tagSize > 0) {
                var pos = 10
                val end = minOf(existingId3.size, 10 + tagSize)
                if ((flags and 0x40) != 0 && pos + 4 <= end) {
                    val extSz = if (verMajor == 4) syncSafe32(existingId3, pos) else u32be(existingId3, pos)
                    if (extSz in 4..65536) pos += if (verMajor == 4) extSz else (extSz + 4)
                }
                while (pos + 10 <= end) {
                    if (existingId3[pos] == 0.toByte()) break
                    val fid = String(existingId3, pos, 4, Charsets.ISO_8859_1)
                    val fsz = if (verMajor == 4) syncSafe32(existingId3, pos + 4) else u32be(existingId3, pos + 4)
                    if (fsz <= 0 || pos + 10 + fsz > end) break
                    if (fid !in replacedIds) {
                        // Re-emit as valid ID3v2.3 frame (big-endian non-syncsafe frame size)
                        framesBaos.write(fid.toByteArray(Charsets.ISO_8859_1))
                        writeU32Be(framesBaos, fsz)
                        framesBaos.write(0)
                        framesBaos.write(0)
                        framesBaos.write(existingId3, pos + 10, fsz)
                    }
                    pos += 10 + fsz
                }
            }
        }

        val frameBytes = framesBaos.toByteArray()
        val out = ByteArrayOutputStream(10 + frameBytes.size)
        out.write("ID3".toByteArray(Charsets.ISO_8859_1))
        out.write(3) // ID3v2.3
        out.write(0) // revision
        out.write(0) // flags
        writeSyncSafe32(out, frameBytes.size)
        out.write(frameBytes)
        return out.toByteArray()
    }

    private fun writeId3v23TextFrame(out: ByteArrayOutputStream, frameId: String, text: String) {
        val utf16 = text.toByteArray(Charsets.UTF_16LE)
        val payloadLen = 1 + 2 + utf16.size // encoding(0x01) + BOM(FF FE) + UTF-16LE
        out.write(frameId.toByteArray(Charsets.ISO_8859_1))
        writeU32Be(out, payloadLen)
        out.write(0)
        out.write(0)
        out.write(0x01) // UTF-16 with BOM
        out.write(0xFF)
        out.write(0xFE)
        out.write(utf16)
    }

    // ---- Low-level binary helpers ----

    private fun syncSafe32(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0x7F) shl 21) or
            ((b[off + 1].toInt() and 0x7F) shl 14) or
            ((b[off + 2].toInt() and 0x7F) shl 7) or
            (b[off + 3].toInt() and 0x7F)

    private fun writeSyncSafe32(out: ByteArrayOutputStream, v: Int) {
        out.write((v ushr 21) and 0x7F)
        out.write((v ushr 14) and 0x7F)
        out.write((v ushr 7) and 0x7F)
        out.write(v and 0x7F)
    }

    private fun u32le(b: ByteArray, off: Int): Int =
        (b[off].toInt() and 0xFF) or
            ((b[off + 1].toInt() and 0xFF) shl 8) or
            ((b[off + 2].toInt() and 0xFF) shl 16) or
            ((b[off + 3].toInt() and 0xFF) shl 24)

    private fun u32leLong(b: ByteArray, off: Int): Long = u32le(b, off).toLong() and 0xFFFFFFFFL

    private fun u32be(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 24) or
            ((b[off + 1].toInt() and 0xFF) shl 16) or
            ((b[off + 2].toInt() and 0xFF) shl 8) or
            (b[off + 3].toInt() and 0xFF)

    private fun u32beLong(b: ByteArray, off: Int): Long = u32be(b, off).toLong() and 0xFFFFFFFFL

    private fun u64le(b: ByteArray, off: Int): Long =
        (b[off].toLong() and 0xFFL) or
            ((b[off + 1].toLong() and 0xFFL) shl 8) or
            ((b[off + 2].toLong() and 0xFFL) shl 16) or
            ((b[off + 3].toLong() and 0xFFL) shl 24) or
            ((b[off + 4].toLong() and 0xFFL) shl 32) or
            ((b[off + 5].toLong() and 0xFFL) shl 40) or
            ((b[off + 6].toLong() and 0xFFL) shl 48) or
            ((b[off + 7].toLong() and 0xFFL) shl 56)

    private fun putU64Le(b: ByteArray, off: Int, v: Long) {
        for (i in 0..7) b[off + i] = ((v ushr (i * 8)) and 0xFFL).toByte()
    }

    private fun writeU32Le(out: java.io.OutputStream, v: Int) {
        out.write(v and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 24) and 0xFF)
    }

    private fun writeU32Be(out: java.io.OutputStream, v: Int) {
        out.write((v ushr 24) and 0xFF)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write(v and 0xFF)
    }
}
