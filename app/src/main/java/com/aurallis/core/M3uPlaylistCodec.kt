package com.aurallis.core

import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.text.Normalizer

data class M3uEntry(
    val location: String,
    val extDurationSec: Int = -1,
    val extArtist: String = "",
    val extTitle: String = ""
)

data class M3uParsedPlaylist(
    val playlistTitle: String? = null,
    val entries: List<M3uEntry> = emptyList()
)

data class M3uMatchResult(
    val matchedTracks: List<TrackItem>,
    val totalEntries: Int,
    val unmatchedLocations: List<String>
)

/**
 * Pure Kotlin M3U / M3U8 playlist codec & intelligent library track matcher.
 * Supports UTF-8 (with/without BOM), UTF-16 BOM, and Shift_JIS (MS932) fallback for legacy .m3u files,
 * Windows/Unix/SMB/file:// path formats, Unicode NFC normalization, and multi-tier fallback matching.
 */
object M3uPlaylistCodec {

    fun decodeBytes(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        // UTF-8 BOM
        if (bytes.size >= 3 &&
            bytes[0] == 0xEF.toByte() &&
            bytes[1] == 0xBB.toByte() &&
            bytes[2] == 0xBF.toByte()
        ) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        // UTF-16 LE BOM
        if (bytes.size >= 2 &&
            bytes[0] == 0xFF.toByte() &&
            bytes[1] == 0xFE.toByte()
        ) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        }
        // UTF-16 BE BOM
        if (bytes.size >= 2 &&
            bytes[0] == 0xFE.toByte() &&
            bytes[1] == 0xFF.toByte()
        ) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        }
        // Strict UTF-8 first
        try {
            val decoder = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            return decoder.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: Throwable) {
            // Fall back to Windows-31J (Shift_JIS) for legacy Japanese M3U files
            val sjis = runCatching { Charset.forName("Windows-31J") }
                .getOrElse { runCatching { Charset.forName("Shift_JIS") }.getOrDefault(Charsets.UTF_8) }
            return String(bytes, sjis)
        }
    }

    fun parse(rawText: String): M3uParsedPlaylist {
        val text = rawText.removePrefix("\uFEFF")
        val entries = mutableListOf<M3uEntry>()
        var playlistTitle: String? = null
        var pendingDuration = -1
        var pendingArtist = ""
        var pendingTitle = ""

        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#")) {
                when {
                    line.startsWith("#PLAYLIST:", ignoreCase = true) -> {
                        val t = line.substring(10).trim()
                        if (t.isNotBlank()) playlistTitle = t
                    }
                    line.startsWith("#EXTINF:", ignoreCase = true) -> {
                        val payload = line.substring(8).trim()
                        val comma = payload.indexOf(',')
                        val durPart = if (comma >= 0) payload.substring(0, comma).trim() else payload
                        pendingDuration = durPart.substringBefore(' ').toDoubleOrNull()?.toInt() ?: -1
                        val label = if (comma >= 0) payload.substring(comma + 1).trim() else ""
                        val sep = label.indexOf(" - ")
                        if (sep > 0) {
                            pendingArtist = label.substring(0, sep).trim()
                            pendingTitle = label.substring(sep + 3).trim()
                        } else {
                            pendingArtist = ""
                            pendingTitle = label
                        }
                    }
                }
                continue
            }

            entries.add(
                M3uEntry(
                    location = line,
                    extDurationSec = pendingDuration,
                    extArtist = pendingArtist,
                    extTitle = pendingTitle
                )
            )
            pendingDuration = -1
            pendingArtist = ""
            pendingTitle = ""
        }
        return M3uParsedPlaylist(playlistTitle = playlistTitle, entries = entries)
    }

    fun formatM3u8(playlistName: String, tracks: List<TrackItem>): String {
        val sb = StringBuilder(256 + tracks.size * 96)
        sb.append("#EXTM3U\n")
        val cleanName = playlistName.replace('\r', ' ').replace('\n', ' ').trim()
        if (cleanName.isNotBlank()) {
            sb.append("#PLAYLIST:").append(cleanName).append('\n')
        }
        for (t in tracks) {
            val sec = if (t.durationMs > 0L) (t.durationMs / 1000L).toInt() else -1
            val label = buildString {
                if (t.artist.isNotBlank()) {
                    append(t.artist.replace('\r', ' ').replace('\n', ' ').trim())
                    append(" - ")
                }
                append(t.title.ifBlank { t.fileName }.replace('\r', ' ').replace('\n', ' ').trim())
            }
            sb.append("#EXTINF:").append(sec).append(',').append(label).append('\n')
            sb.append(exportLocationForTrack(t)).append('\n')
        }
        return sb.toString()
    }

    fun exportLocationForTrack(track: TrackItem): String {
        if (track.isSmb && !track.smbPath.isNullOrBlank()) {
            return track.smbPath.replace('\\', '/').trimStart('/')
        }
        if (track.relativePath.isNotEmpty() && track.fileName.isNotBlank()) {
            return (track.relativePath + track.fileName).joinToString("/")
        }
        if (track.folderName.isNotBlank() && track.fileName.isNotBlank()) {
            return "${track.folderName}/${track.fileName}"
        }
        if (track.fileName.isNotBlank()) {
            return track.fileName
        }
        return track.uri.toString()
    }

    fun sanitizePlaylistFileName(name: String): String {
        val cleaned = name
            .replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .trim()
            .ifBlank { "playlist" }
        return if (cleaned.endsWith(".m3u8", ignoreCase = true)) cleaned else "$cleaned.m3u8"
    }

    fun stripM3uExtension(fileName: String): String {
        return fileName
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .replace(Regex("\\.(m3u8|m3u)$", RegexOption.IGNORE_CASE), "")
            .trim()
            .ifBlank { "インポートされたプレイリスト" }
    }

    fun matchEntries(entries: List<M3uEntry>, library: List<TrackItem>): M3uMatchResult {
        if (entries.isEmpty()) return M3uMatchResult(emptyList(), 0, emptyList())
        if (library.isEmpty()) {
            return M3uMatchResult(emptyList(), entries.size, entries.map { it.location })
        }

        // Precompute fast normalized indices over the library
        val byStableKey = HashMap<String, TrackItem>(library.size * 2)
        val byUri = HashMap<String, TrackItem>(library.size * 2)
        val byRelPath = HashMap<String, TrackItem>(library.size * 2)
        val byParentAndFile = HashMap<String, MutableList<TrackItem>>(library.size * 2)
        val byFileName = HashMap<String, MutableList<TrackItem>>(library.size * 2)
        val byStem = HashMap<String, MutableList<TrackItem>>(library.size * 2)
        val byArtistTitle = HashMap<String, TrackItem>(library.size * 2)
        val byTitle = HashMap<String, MutableList<TrackItem>>(library.size * 2)
        val trackSegmentsList = ArrayList<Pair<List<String>, TrackItem>>(library.size)

        for (t in library) {
            byStableKey.putIfAbsent(t.stableKey, t)
            byUri.putIfAbsent(t.uri.toString(), t)

            val segs = normalizedTrackSegments(t)
            if (segs.isNotEmpty()) {
                trackSegmentsList.add(segs to t)
                byRelPath.putIfAbsent(segs.joinToString("/"), t)
                val fileNorm = segs.last()
                byFileName.getOrPut(fileNorm) { mutableListOf() }.add(t)
                val stem = fileNorm.substringBeforeLast('.', fileNorm)
                if (stem.isNotBlank()) {
                    byStem.getOrPut(stem) { mutableListOf() }.add(t)
                }
                if (segs.size >= 2) {
                    val parentFile = "${segs[segs.size - 2]}/$fileNorm"
                    byParentAndFile.getOrPut(parentFile) { mutableListOf() }.add(t)
                }
            }
            val normTitle = normalizeText(t.title)
            if (normTitle.isNotBlank()) {
                byTitle.getOrPut(normTitle) { mutableListOf() }.add(t)
                val normArtist = normalizeText(t.artist)
                if (normArtist.isNotBlank()) {
                    byArtistTitle.putIfAbsent("$normArtist|$normTitle", t)
                }
            }
        }

        val matched = mutableListOf<TrackItem>()
        val seenKeys = HashSet<String>()
        val unmatched = mutableListOf<String>()

        for (entry in entries) {
            val found = findBestMatch(
                entry = entry,
                byStableKey = byStableKey,
                byUri = byUri,
                byRelPath = byRelPath,
                byParentAndFile = byParentAndFile,
                byFileName = byFileName,
                byStem = byStem,
                byArtistTitle = byArtistTitle,
                byTitle = byTitle,
                trackSegmentsList = trackSegmentsList
            )
            if (found != null) {
                if (seenKeys.add(found.stableKey)) {
                    matched.add(found)
                }
            } else {
                unmatched.add(entry.location)
            }
        }

        return M3uMatchResult(
            matchedTracks = matched,
            totalEntries = entries.size,
            unmatchedLocations = unmatched
        )
    }

    private fun findBestMatch(
        entry: M3uEntry,
        byStableKey: Map<String, TrackItem>,
        byUri: Map<String, TrackItem>,
        byRelPath: Map<String, TrackItem>,
        byParentAndFile: Map<String, List<TrackItem>>,
        byFileName: Map<String, List<TrackItem>>,
        byStem: Map<String, List<TrackItem>>,
        byArtistTitle: Map<String, TrackItem>,
        byTitle: Map<String, List<TrackItem>>,
        trackSegmentsList: List<Pair<List<String>, TrackItem>>
    ): TrackItem? {
        val loc = entry.location.trim()
        if (loc.isEmpty()) return null

        // 1. Exact stableKey or content URI
        byStableKey[loc]?.let { return it }
        byUri[loc]?.let { return it }

        val entrySegs = normalizeLocationSegments(loc)
        if (entrySegs.isNotEmpty()) {
            // 2. Exact relative path match
            byRelPath[entrySegs.joinToString("/")]?.let { return it }

            // 3. Longest multi-segment suffix match (e.g. D:/Music/Artist/Album/01.flac -> Artist/Album/01.flac)
            if (entrySegs.size >= 2) {
                val parentFile = "${entrySegs[entrySegs.size - 2]}/${entrySegs.last()}"
                val pfCandidates = byParentAndFile[parentFile]
                if (!pfCandidates.isNullOrEmpty()) {
                    if (pfCandidates.size == 1) return pfCandidates[0]
                    return pickBestCandidate(pfCandidates, entrySegs, entry)
                }

                // Suffix matching against full track segments (handles differing root folder depths)
                var bestTrack: TrackItem? = null
                var bestMatchDepth = 1
                for ((tSegs, track) in trackSegmentsList) {
                    if (tSegs.last() != entrySegs.last()) continue
                    var depth = 1
                    var i = tSegs.size - 2
                    var j = entrySegs.size - 2
                    while (i >= 0 && j >= 0 && tSegs[i] == entrySegs[j]) {
                        depth++
                        i--
                        j--
                    }
                    if (depth > bestMatchDepth) {
                        bestMatchDepth = depth
                        bestTrack = track
                    }
                }
                if (bestTrack != null) return bestTrack
            }

            // 4. Exact filename match (disambiguated by folder/artist/title if multiple)
            val fileCandidates = byFileName[entrySegs.last()]
            if (!fileCandidates.isNullOrEmpty()) {
                return pickBestCandidate(fileCandidates, entrySegs, entry)
            }

            // 5. Filename stem match (format-agnostic, e.g. .wav <-> .flac)
            val stem = entrySegs.last().substringBeforeLast('.', entrySegs.last())
            val stemCandidates = byStem[stem]
            if (!stemCandidates.isNullOrEmpty()) {
                return pickBestCandidate(stemCandidates, entrySegs, entry)
            }
        }

        // 6. #EXTINF metadata fallback (artist + title, or unique title)
        val normTitle = normalizeText(entry.extTitle)
        if (normTitle.isNotBlank()) {
            val normArtist = normalizeText(entry.extArtist)
            if (normArtist.isNotBlank()) {
                byArtistTitle["$normArtist|$normTitle"]?.let { return it }
            }
            val titleMatches = byTitle[normTitle]
            if (titleMatches != null && titleMatches.size == 1) {
                return titleMatches[0]
            }
        }
        return null
    }

    private fun pickBestCandidate(
        candidates: List<TrackItem>,
        entrySegs: List<String>,
        entry: M3uEntry
    ): TrackItem {
        if (candidates.size == 1) return candidates[0]
        val entryParent = if (entrySegs.size >= 2) entrySegs[entrySegs.size - 2] else ""
        val normArtist = normalizeText(entry.extArtist)
        val normTitle = normalizeText(entry.extTitle)

        var best = candidates[0]
        var bestScore = -1
        for (c in candidates) {
            var score = 0
            val tSegs = normalizedTrackSegments(c)
            if (entryParent.isNotBlank()) {
                if (tSegs.size >= 2 && tSegs[tSegs.size - 2] == entryParent) score += 6
                if (normalizeText(c.album) == entryParent || normalizeText(c.folderName) == entryParent) score += 4
            }
            if (normArtist.isNotBlank() && normalizeText(c.artist) == normArtist) score += 5
            if (normTitle.isNotBlank() && normalizeText(c.title) == normTitle) score += 5
            if (score > bestScore) {
                bestScore = score
                best = c
            }
        }
        return best
    }

    private fun normalizedTrackSegments(track: TrackItem): List<String> {
        val raw = when {
            track.isSmb && !track.smbPath.isNullOrBlank() -> track.smbPath
            track.relativePath.isNotEmpty() -> (track.relativePath + track.fileName).joinToString("/")
            track.folderName.isNotBlank() && track.fileName.isNotBlank() -> "${track.folderName}/${track.fileName}"
            track.fileName.isNotBlank() -> track.fileName
            else -> track.uri.toString()
        }
        return normalizeLocationSegments(raw)
    }

    internal fun normalizeLocationSegments(rawLocation: String): List<String> {
        var s = rawLocation.trim()
        // Strip file:// or smb:// scheme prefixes
        when {
            s.startsWith("file:///", ignoreCase = true) -> s = s.substring(8)
            s.startsWith("file://", ignoreCase = true) -> s = s.substring(7)
            s.startsWith("smb://", ignoreCase = true) -> s = s.substring(6)
        }
        // Decode percent-escapes safely (preserve literal '%' like "100% Love")
        if (s.contains('%')) {
            s = safePercentDecode(s)
        }
        s = s.replace('\\', '/')
        // Strip Windows drive prefix like "D:/" or UNC leading slashes
        if (s.length >= 2 && s[0].isLetter() && s[1] == ':') {
            s = s.substring(2)
        }
        val segs = mutableListOf<String>()
        for (part in s.split('/')) {
            val p = part.trim()
            if (p.isEmpty() || p == ".") continue
            if (p == "..") {
                if (segs.isNotEmpty()) segs.removeAt(segs.lastIndex)
                continue
            }
            segs.add(normalizeText(p))
        }
        return segs
    }

    private fun safePercentDecode(input: String): String {
        return try {
            // URLDecoder turns '+' into space; protect '+' first
            URLDecoder.decode(input.replace("+", "%2B"), "UTF-8")
        } catch (_: Throwable) {
            input
        }
    }

    private fun normalizeText(s: String): String {
        if (s.isBlank()) return ""
        return Normalizer.normalize(s.trim(), Normalizer.Form.NFC).lowercase()
    }
}
