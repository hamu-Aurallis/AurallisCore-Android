package com.aurallis.core

import kotlin.math.max
import kotlin.math.roundToLong

/**
 * CUE sheet parser modeled directly on Windows Aurallis Core (`audio_tags.hpp`),
 * supporting external `.cue` files (Local SAF & SMB) and embedded FLAC `CUESHEET` comments.
 *
 * Features:
 * - Smart UTF-8 BOM / strict UTF-8 / Shift-JIS (MS932) text decoding.
 * - Handles `REM ALBUM/ALBUMARTIST/ARTIST/DATE/GENRE/DISCNUMBER`, `FILE`, `TRACK AUDIO`,
 *   `TITLE`, `PERFORMER`, and `INDEX 01` (with `INDEX 00` fallback) in `mm:ss:ff` (75 fps).
 * - Resolves backing audio files even when an EAC `.cue` references `"Album.wav"` while the
 *   actual file in the folder was compressed to `Album.flac` / `.m4a` / `.wv` etc.
 */
object CueSheetParser {
    private val audioExtPriority = listOf(
        "flac", "wav", "wave", "aiff", "aif", "aifc", "m4a", "mp4", "dsf", "dff", "mp3", "ogg", "opus"
    )

    private data class RawCueTrack(
        val number: Int,
        val isAudio: Boolean,
        var title: String = "",
        var performer: String = "",
        var audioFileRef: String = "",
        var hasIdx01: Boolean = false,
        var idx01Sec: Double = 0.0,
        var hasIdx00: Boolean = false,
        var idx00Sec: Double = 0.0
    )

    data class CueExpansionResult(
        val cueTracks: List<TrackItem>,
        val claimedFileNamesLower: Set<String>
    )

    fun parseBytes(
        bytes: ByteArray,
        cueFileName: String,
        cueSourceId: String,
        folderAudioTracks: List<TrackItem>,
        forcedBackingTrack: TrackItem? = null
    ): CueExpansionResult {
        val text = AudioTagReader.decodeSmartBytes(bytes, 0, bytes.size)
        if (text.isBlank()) return CueExpansionResult(emptyList(), emptySet())
        return parseText(text, cueFileName, cueSourceId, folderAudioTracks, forcedBackingTrack)
    }

    fun parseText(
        cueText: String,
        cueFileName: String,
        cueSourceId: String,
        folderAudioTracks: List<TrackItem>,
        forcedBackingTrack: TrackItem? = null
    ): CueExpansionResult {
        var discTitle = ""
        var discPerformer = ""
        var discYear = ""
        var discGenre = ""
        var discNumber = 0
        var currentFileRef = forcedBackingTrack?.fileName ?: ""
        val rawTracks = ArrayList<RawCueTrack>(16)
        var inTrack = false

        for (rawLine in cueText.split('\n')) {
            val line = trimCue(rawLine)
            if (line.isEmpty()) continue
            val sp = line.indexOfFirst { it == ' ' || it == '\t' }
            val cmd = (if (sp < 0) line else line.substring(0, sp)).uppercase()
            val rest = if (sp < 0) "" else trimCue(line.substring(sp + 1))

            when (cmd) {
                "REM" -> {
                    val sp2 = rest.indexOfFirst { it == ' ' || it == '\t' }
                    if (sp2 > 0) {
                        val rk = rest.substring(0, sp2).uppercase()
                        val rv = unquoteCueArg(rest.substring(sp2 + 1))
                        if (!inTrack && rv.isNotEmpty()) {
                            when (rk) {
                                "ALBUM" -> if (discTitle.isEmpty()) discTitle = rv
                                "ALBUMARTIST", "ARTIST" -> if (discPerformer.isEmpty()) discPerformer = rv
                                "DATE", "YEAR" -> if (discYear.isEmpty()) discYear = rv.take(10)
                                "GENRE" -> if (discGenre.isEmpty()) discGenre = rv
                                "DISCNUMBER" -> if (discNumber <= 0) discNumber = rv.toIntOrNull() ?: 0
                            }
                        }
                    }
                }
                "FILE" -> {
                    if (forcedBackingTrack == null) {
                        currentFileRef = extractCueFileArg(rest)
                    }
                }
                "TRACK" -> {
                    val sp2 = rest.indexOfFirst { it == ' ' || it == '\t' }
                    val numStr = if (sp2 < 0) rest else rest.substring(0, sp2)
                    val modeStr = (if (sp2 < 0) "AUDIO" else trimCue(rest.substring(sp2 + 1))).uppercase()
                    val num = numStr.toIntOrNull()?.takeIf { it > 0 } ?: (rawTracks.size + 1)
                    rawTracks.add(
                        RawCueTrack(
                            number = num,
                            isAudio = modeStr.isEmpty() || modeStr == "AUDIO",
                            audioFileRef = currentFileRef
                        )
                    )
                    inTrack = true
                }
                "TITLE" -> {
                    val v = unquoteCueArg(rest)
                    if (!inTrack) {
                        if (v.isNotEmpty()) discTitle = v
                    } else if (rawTracks.isNotEmpty() && v.isNotEmpty()) {
                        rawTracks.last().title = v
                    }
                }
                "PERFORMER" -> {
                    val v = unquoteCueArg(rest)
                    if (!inTrack) {
                        if (v.isNotEmpty()) discPerformer = v
                    } else if (rawTracks.isNotEmpty() && v.isNotEmpty()) {
                        rawTracks.last().performer = v
                    }
                }
                "INDEX" -> {
                    if (inTrack && rawTracks.isNotEmpty()) {
                        val sp2 = rest.indexOfFirst { it == ' ' || it == '\t' }
                        if (sp2 > 0) {
                            val idxNum = rest.substring(0, sp2).toIntOrNull() ?: -1
                            val sec = parseCueTimeToSeconds(rest.substring(sp2 + 1))
                            if (sec != null) {
                                val last = rawTracks.last()
                                if (idxNum == 1) {
                                    last.hasIdx01 = true
                                    last.idx01Sec = sec
                                } else if (idxNum == 0) {
                                    last.hasIdx00 = true
                                    last.idx00Sec = sec
                                }
                            }
                        }
                    }
                }
            }
        }

        val byExactLower = HashMap<String, TrackItem>(folderAudioTracks.size * 2)
        val byStemLower = HashMap<String, MutableList<TrackItem>>(folderAudioTracks.size * 2)
        for (t in folderAudioTracks) {
            val lower = t.fileName.lowercase()
            byExactLower[lower] = t
            val stem = lower.substringBeforeLast('.')
            byStemLower.getOrPut(stem) { ArrayList() }.add(t)
        }

        val cueStemLower = cueFileName.lowercase().substringBeforeLast('.')

        fun resolveBacking(fileRef: String): TrackItem? {
            if (forcedBackingTrack != null) return forcedBackingTrack
            val baseName = fileRef.replace('\\', '/').substringAfterLast('/').trim()
            if (baseName.isNotEmpty()) {
                byExactLower[baseName.lowercase()]?.let { return it }
                val refStem = baseName.lowercase().substringBeforeLast('.')
                pickPreferredExt(byStemLower[refStem])?.let { return it }
            }
            if (cueStemLower.isNotEmpty()) {
                pickPreferredExt(byStemLower[cueStemLower])?.let { return it }
            }
            // If folder has only a single audio file (very common single-album folder), match it cleanly
            if (folderAudioTracks.size == 1) {
                return folderAudioTracks[0]
            }
            return null
        }

        data class ResolvedEntry(val raw: RawCueTrack, val backing: TrackItem)

        val valid = ArrayList<ResolvedEntry>(rawTracks.size)
        val claimed = LinkedHashSet<String>()
        for (rt in rawTracks) {
            if (!rt.isAudio) continue
            if (!rt.hasIdx01 && !rt.hasIdx00) continue
            val backing = resolveBacking(rt.audioFileRef) ?: continue
            valid.add(ResolvedEntry(rt, backing))
            claimed.add(backing.fileName.lowercase())
        }
        if (valid.isEmpty()) return CueExpansionResult(emptyList(), emptySet())

        val fallbackAlbum = cueFileName.substringBeforeLast('.').ifBlank { valid.first().backing.album }
        val out = ArrayList<TrackItem>(valid.size)
        for (i in valid.indices) {
            val (rt, base) = valid[i]
            val startSec = if (rt.hasIdx01) rt.idx01Sec else rt.idx00Sec
            val nextSameBacking = (i + 1 < valid.size) &&
                valid[i + 1].backing.fileName.equals(base.fileName, ignoreCase = true)

            val baseDurSec = base.durationMs / 1000.0
            val endSec: Double
            val durMs: Long
            if (nextSameBacking) {
                val nextRt = valid[i + 1].raw
                val nextStart = if (nextRt.hasIdx01) nextRt.idx01Sec else nextRt.idx00Sec
                if (nextStart > startSec) {
                    endSec = nextStart
                    durMs = ((nextStart - startSec) * 1000.0).roundToLong()
                } else {
                    endSec = 0.0
                    durMs = if (baseDurSec > startSec) ((baseDurSec - startSec) * 1000.0).roundToLong() else 0L
                }
            } else {
                endSec = 0.0
                durMs = if (baseDurSec > startSec) (max(0.0, baseDurSec - startSec) * 1000.0).roundToLong() else 0L
            }

            val trackTitle = rt.title.ifBlank { String.format(java.util.Locale.US, "Track %02d", rt.number) }
            val trackArtist = rt.performer.ifBlank { discPerformer.ifBlank { base.artist } }
            val trackAlbumArtist = discPerformer.ifBlank { base.albumArtist }
            val trackAlbum = discTitle.ifBlank { base.album.ifBlank { fallbackAlbum } }
            val trackYear = discYear.ifBlank { base.year }
            val trackGenre = discGenre.ifBlank { base.genre }
            val trackDisc = if (discNumber > 0) discNumber else base.discNumber

            out.add(
                base.copy(
                    title = trackTitle,
                    artist = trackArtist,
                    album = trackAlbum,
                    albumArtist = trackAlbumArtist,
                    trackNumber = rt.number,
                    discNumber = trackDisc,
                    year = trackYear,
                    genre = trackGenre,
                    durationMs = durMs,
                    cueSheetUri = cueSourceId,
                    cueStartSec = startSec,
                    cueEndSec = endSec,
                    tagsLoaded = true
                )
            )
        }
        return CueExpansionResult(out, claimed)
    }

    private fun pickPreferredExt(candidates: List<TrackItem>?): TrackItem? {
        if (candidates.isNullOrEmpty()) return null
        if (candidates.size == 1) return candidates[0]
        return candidates.minByOrNull { t ->
            val idx = audioExtPriority.indexOf(t.extension.lowercase())
            if (idx >= 0) idx else 999
        }
    }

    private fun trimCue(s: String): String =
        s.trim { it == ' ' || it == '\t' || it == '\r' || it == '\n' || it == '\uFEFF' }

    private fun unquoteCueArg(s: String): String {
        val t = trimCue(s)
        if (t.length >= 2 && t.startsWith('"')) {
            val close = t.indexOf('"', 1)
            return if (close > 0) t.substring(1, close) else t.substring(1)
        }
        return t
    }

    private fun extractCueFileArg(rest: String): String {
        val t = trimCue(rest)
        if (t.startsWith('"')) {
            val close = t.indexOf('"', 1)
            return if (close > 0) t.substring(1, close) else t.substring(1)
        }
        val sp = t.indexOfFirst { it == ' ' || it == '\t' }
        return if (sp > 0) t.substring(0, sp) else t
    }

    fun parseCueTimeToSeconds(s: String): Double? {
        val t = trimCue(s)
        val c1 = t.indexOf(':')
        if (c1 <= 0) return null
        val c2 = t.indexOf(':', c1 + 1)
        if (c2 <= c1 + 1) return null
        val mm = t.substring(0, c1).toIntOrNull() ?: return null
        val ss = t.substring(c1 + 1, c2).toIntOrNull() ?: return null
        val ff = t.substring(c2 + 1).toIntOrNull() ?: return null
        if (mm < 0 || ss < 0 || ff < 0) return null
        return mm * 60.0 + ss + ff / 75.0
    }
}
