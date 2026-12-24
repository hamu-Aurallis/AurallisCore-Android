package com.aurallis.core

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.roundToInt

data class LyricLine(
    val timeSec: Double,
    val text: String
)

data class TrackLyrics(
    val syncedLines: List<LyricLine>,
    val plainText: String,
    val isSynced: Boolean,
    val sourceLabel: String = "LRCLIB"
)

/**
 * Online lyrics fetcher (LRCLIB) with persistent on-device disk + memory caching.
 * Supports synced LRC timestamps (with tap-to-seek) and plain-text fallback.
 */
object LyricsRepository {
    private const val CACHE_DIR_NAME = "lyrics_cache_v2"
    private const val USER_AGENT = "AurallisCoreAndroid/1.3.0 (https://github.com/hamu-Aurallis/AurallisCore-Android)"
    private val memCache = ConcurrentHashMap<String, TrackLyrics>()
    private val lrcTimestampRegex = Regex("""\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?]""")
    private val lrcOffsetRegex = Regex("""\[offset:\s*([+-]?\d+)\s*]""", RegexOption.IGNORE_CASE)
    private val leadingTrackNumRegex = Regex("""^\s*\d{1,3}\s*[-._)]\s*""")

    fun peekCached(context: Context, track: TrackItem, durationSec: Double): TrackLyrics? {
        val key = cacheKey(track, durationSec)
        memCache[key]?.let { return it }
        return readDiskCache(context, key)?.also { memCache[key] = it }
    }

    suspend fun fetchLyrics(
        context: Context,
        track: TrackItem,
        durationSec: Double,
        forceRefresh: Boolean = false
    ): TrackLyrics? = withContext(Dispatchers.IO) {
        val key = cacheKey(track, durationSec)

        // Priority 1: Local sibling .lrc file (SAF folder or NAS/SMB) — always preferred over online lyrics!
        loadLocalLrcFile(context, track)?.let { local ->
            memCache[key] = local
            return@withContext local
        }

        // Priority 2: Embedded lyrics inside the audio file itself (FLAC LYRICS / ID3v2 USLT / MP4 ©lyr / OGG LYRICS)
        loadEmbeddedLyrics(context, track)?.let { embedded ->
            memCache[key] = embedded
            return@withContext embedded
        }

        if (!forceRefresh) {
            memCache[key]?.let { return@withContext it }
            readDiskCache(context, key)?.let { cached ->
                memCache[key] = cached
                return@withContext cached
            }
        }

        val cleanTitle = cleanQueryTitle(track.title)
        val cleanArtist = cleanQueryArtist(track.artist)
        val cleanAlbum = track.album.trim()
        val dur = if (durationSec > 1.0) durationSec else (track.durationMs / 1000.0)
        if (cleanTitle.isBlank()) return@withContext null

        var found: TrackLyrics? = null
        var fallbackShort: TrackLyrics? = null

        // 1. Exact lookup via LRCLIB /api/get
        if (cleanArtist.isNotBlank()) {
            val params = buildString {
                append("track_name=").append(enc(cleanTitle))
                append("&artist_name=").append(enc(cleanArtist))
                if (cleanAlbum.isNotBlank()) append("&album_name=").append(enc(cleanAlbum))
                if (dur > 5.0) append("&duration=").append(dur.roundToInt())
            }
            val body = httpGet("https://lrclib.net/api/get?$params")
            if (body != null) {
                val cand = parseSingleJson(body)
                if (cand != null) {
                    if (isLikelyTruncated(cand, dur)) {
                        // Keep as fallback, but search for a complete full-length version!
                        fallbackShort = cand
                    } else {
                        found = cand
                    }
                }
            }
        }

        // 2. Structured search via LRCLIB /api/search?track_name=...&artist_name=...
        if (found == null) {
            val params = buildString {
                append("track_name=").append(enc(cleanTitle))
                if (cleanArtist.isNotBlank()) append("&artist_name=").append(enc(cleanArtist))
            }
            val body = httpGet("https://lrclib.net/api/search?$params")
            if (body != null) {
                val cand = pickBestSearchMatch(body, cleanTitle, cleanArtist, dur)
                if (cand != null) {
                    if (isLikelyTruncated(cand, dur)) {
                        if (fallbackShort == null) fallbackShort = cand
                    } else {
                        found = cand
                    }
                }
            }
        }

        // 3. Title-only search fallback (critical for Japanese/CJK tracks whose artist is indexed in Romaji on LRCLIB, e.g. "Hoshimachi Suisei" vs "星街すいせい")
        if (found == null) {
            val body = httpGet("https://lrclib.net/api/search?track_name=${enc(cleanTitle)}")
            if (body != null) {
                val cand = pickBestSearchMatch(body, cleanTitle, cleanArtist, dur, requireDurationOrExact = true)
                if (cand != null) {
                    if (isLikelyTruncated(cand, dur)) {
                        if (fallbackShort == null) fallbackShort = cand
                    } else {
                        found = cand
                    }
                }
            }
        }

        // 4. Broad query fallback via LRCLIB /api/search?q=...
        if (found == null) {
            val body = httpGet("https://lrclib.net/api/search?q=${enc(cleanTitle)}")
            if (body != null) {
                found = pickBestSearchMatch(body, cleanTitle, cleanArtist, dur, requireDurationOrExact = true)
            }
        }

        val resolved = found ?: fallbackShort
        if (resolved != null) {
            memCache[key] = resolved
            writeDiskCache(context, key, resolved)
        }
        resolved
    }

    /**
     * Detects TV-size / short-cut synced LRC entries mistakenly attached to full-length songs
     * (e.g. a 3:45 track whose synced LRC stops at 1:14).
     */
    private fun isLikelyTruncated(lyrics: TrackLyrics, targetDurationSec: Double): Boolean {
        if (!lyrics.isSynced || lyrics.syncedLines.isEmpty() || targetDurationSec < 90.0) return false
        val lastTimeSec = lyrics.syncedLines.last().timeSec
        return lastTimeSec < targetDurationSec * 0.58
    }

    fun parseLrc(raw: String): List<LyricLine> {
        if (raw.isBlank()) return emptyList()
        var offsetSec = 0.0
        lrcOffsetRegex.find(raw)?.groupValues?.getOrNull(1)?.toDoubleOrNull()?.let { ms ->
            offsetSec = ms / 1000.0
        }

        val out = ArrayList<LyricLine>()
        for (rawLine in raw.lineSequence()) {
            val matches = lrcTimestampRegex.findAll(rawLine).toList()
            if (matches.isEmpty()) continue
            val text = rawLine.replace(lrcTimestampRegex, "").trim()
            if (text.isEmpty()) continue
            for (m in matches) {
                val min = m.groupValues[1].toIntOrNull() ?: continue
                val sec = m.groupValues[2].toIntOrNull() ?: continue
                val fracStr = m.groupValues.getOrNull(3).orEmpty()
                val frac = when (fracStr.length) {
                    1 -> (fracStr.toIntOrNull() ?: 0) / 10.0
                    2 -> (fracStr.toIntOrNull() ?: 0) / 100.0
                    3 -> (fracStr.toIntOrNull() ?: 0) / 1000.0
                    else -> 0.0
                }
                val timeSec = (min * 60.0 + sec + frac - offsetSec).coerceAtLeast(0.0)
                out.add(LyricLine(timeSec = timeSec, text = text))
            }
        }
        return out.sortedBy { it.timeSec }
    }

    private fun parseSingleJson(body: String): TrackLyrics? {
        return try {
            val obj = JSONObject(body)
            jsonToTrackLyrics(obj)
        } catch (_: Throwable) {
            null
        }
    }

    private fun pickBestSearchMatch(
        body: String,
        targetTitle: String,
        targetArtist: String,
        targetDurationSec: Double,
        requireDurationOrExact: Boolean = false
    ): TrackLyrics? {
        return try {
            val arr = JSONArray(body)
            if (arr.length() == 0) return null
            val normTitle = normalizeForCompare(targetTitle)
            val normArtist = normalizeForCompare(targetArtist)

            var bestScore = Int.MIN_VALUE
            var bestLyrics: TrackLyrics? = null

            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val parsed = jsonToTrackLyrics(obj) ?: continue
                val candTitle = normalizeForCompare(obj.optString("trackName", ""))
                val candArtist = normalizeForCompare(obj.optString("artistName", ""))
                val candDur = obj.optDouble("duration", 0.0)

                val titleExact = candTitle == normTitle
                val titleLoose = titleExact || (normTitle.length >= 2 && (candTitle.contains(normTitle) || normTitle.contains(candTitle)))
                val artistMatch = normArtist.isNotBlank() && (candArtist == normArtist || candArtist.contains(normArtist) || normArtist.contains(candArtist))
                val durDiff = if (targetDurationSec > 5.0 && candDur > 5.0) abs(candDur - targetDurationSec) else Double.POSITIVE_INFINITY

                if (requireDurationOrExact && !artistMatch) {
                    // Without artist match, require title similarity AND close duration (or exact title if duration unavailable)
                    if (!titleLoose) continue
                    if (targetDurationSec > 5.0 && candDur > 5.0 && durDiff > 8.0) continue
                    if ((targetDurationSec <= 5.0 || candDur <= 5.0) && !titleExact) continue
                }

                var score = 0
                if (parsed.isSynced) {
                    score += 100
                    val effectiveDur = if (targetDurationSec > 5.0) targetDurationSec else candDur
                    if (effectiveDur >= 90.0 && parsed.syncedLines.isNotEmpty()) {
                        val coverage = parsed.syncedLines.last().timeSec / effectiveDur
                        score += when {
                            coverage >= 0.72 -> 95
                            coverage >= 0.58 -> 55
                            coverage < 0.45 -> -110
                            else -> -45
                        }
                    }
                    score += parsed.syncedLines.size.coerceAtMost(45)
                }
                if (titleExact) score += 70
                else if (titleLoose) score += 30
                if (artistMatch) score += 60
                if (durDiff.isFinite()) {
                    score += when {
                        durDiff <= 2.5 -> 55
                        durDiff <= 5.5 -> 30
                        durDiff <= 10.0 -> 10
                        else -> -40
                    }
                }
                if (score > bestScore) {
                    bestScore = score
                    bestLyrics = parsed
                }
            }
            bestLyrics
        } catch (_: Throwable) {
            null
        }
    }

    private fun jsonToTrackLyrics(obj: JSONObject): TrackLyrics? {
        val syncedRaw = obj.optString("syncedLyrics", "").takeIf { it != "null" }.orEmpty().trim()
        val plainRaw = obj.optString("plainLyrics", "").takeIf { it != "null" }.orEmpty().trim()
        if (syncedRaw.isBlank() && plainRaw.isBlank()) return null
        val synced = if (syncedRaw.isNotBlank()) parseLrc(syncedRaw) else emptyList()
        return TrackLyrics(
            syncedLines = synced,
            plainText = if (plainRaw.isNotBlank()) plainRaw else synced.joinToString("\n") { it.text },
            isSynced = synced.isNotEmpty(),
            sourceLabel = "LRCLIB"
        )
    }

    private fun httpGet(urlStr: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 7000
                readTimeout = 8000
                setRequestProperty("User-Agent", USER_AGENT)
                setRequestProperty("Accept", "application/json")
            }
            val code = conn.responseCode
            if (code !in 200..299) return null
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (_: Throwable) {
            null
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) {}
        }
    }

    private fun loadLocalLrcFile(context: Context, track: TrackItem): TrackLyrics? {
        return try {
            val baseName = track.fileName.substringBeforeLast('.', "").trim()
            if (baseName.isBlank()) return null
            val targetLrcName = "$baseName.lrc"

            val rawBytes: ByteArray? = if (track.isSmb) {
                val cfg = AudioPlaybackEngine.getSmbServer(track.smbServerId) ?: return null
                val smbPath = track.smbPath ?: return null
                val dot = smbPath.lastIndexOf('.')
                val lrcPath = if (dot > 0) smbPath.substring(0, dot) + ".lrc" else "$smbPath.lrc"
                SmbClientManager.readSmallTextFile(cfg, lrcPath)
            } else {
                val folderCfg = AudioPlaybackEngine.uiState.value.localFolders.firstOrNull { it.id == track.sourceId }
                if (folderCfg != null) {
                    var dir = DocumentFile.fromTreeUri(context, Uri.parse(folderCfg.uriString))
                    val relSegs = track.relativePath.let { rp ->
                        if (rp.isNotEmpty() && rp.first() == folderCfg.label) rp.drop(1) else rp
                    }
                    for (seg in relSegs) {
                        dir = dir?.findFile(seg)
                    }
                    val lrcDoc = dir?.findFile(targetLrcName)
                        ?: dir?.listFiles()?.firstOrNull { f ->
                            f.isFile && (f.name?.equals(targetLrcName, ignoreCase = true) == true)
                        }
                    if (lrcDoc != null) {
                        context.contentResolver.openInputStream(lrcDoc.uri)?.use { it.readBytes() }
                    } else null
                } else null
            }

            if (rawBytes == null || rawBytes.isEmpty()) return null
            val text = decodeAutoText(rawBytes).trim()
            if (text.isBlank()) return null
            rawLyricsToTrackLyrics(text, sourceLabel = if (track.isSmb) "NAS .lrc" else "ローカル .lrc")
        } catch (_: Throwable) {
            null
        }
    }

    private fun loadEmbeddedLyrics(context: Context, track: TrackItem): TrackLyrics? {
        return try {
            val ext = track.extension.lowercase()
            val tags = if (track.isSmb) {
                val cfg = AudioPlaybackEngine.getSmbServer(track.smbServerId) ?: return null
                val smbPath = track.smbPath ?: return null
                // Re-open SMB single read only when viewing lyrics
                val src = SmbBufferedSource(cfg, smbPath, enablePrefetch = false)
                try {
                    val sz = src.open()
                    if (sz <= 0L) return null
                    val tagSrc = object : SeekableTagSource {
                        override val size: Long = sz
                        override fun readAt(offset: Long, dst: ByteArray, dstOff: Int, len: Int): Int {
                            return src.readAt(offset, dst, dstOff, len)
                        }
                    }
                    AudioTagReader.read(tagSrc, ext)
                } finally {
                    try { src.close() } catch (_: Throwable) {}
                }
            } else {
                AudioTagReader.readFromUri(context, track.uri, ext)
            }
            val raw = tags.embeddedLyrics.trim()
            if (raw.isBlank()) return null
            rawLyricsToTrackLyrics(raw, sourceLabel = "埋め込み歌詞")
        } catch (_: Throwable) {
            null
        }
    }

    private fun rawLyricsToTrackLyrics(raw: String, sourceLabel: String): TrackLyrics? {
        val synced = parseLrc(raw)
        if (synced.isNotEmpty()) {
            return TrackLyrics(
                syncedLines = synced,
                plainText = synced.joinToString("\n") { it.text },
                isSynced = true,
                sourceLabel = sourceLabel
            )
        }
        val cleaned = raw.trim()
        if (cleaned.isBlank()) return null
        return TrackLyrics(
            syncedLines = emptyList(),
            plainText = cleaned,
            isSynced = false,
            sourceLabel = sourceLabel
        )
    }

    private fun decodeAutoText(bytes: ByteArray): String {
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        }
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) {
            return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        }
        return try {
            val dec = Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            dec.decode(ByteBuffer.wrap(bytes)).toString()
        } catch (_: Throwable) {
            try {
                String(bytes, Charset.forName("MS932"))
            } catch (_: Throwable) {
                String(bytes, Charsets.UTF_8)
            }
        }
    }

    private fun cleanQueryTitle(title: String): String {
        return title
            .replace(leadingTrackNumRegex, "")
            .replace(Regex("""\.(flac|wav|mp3|m4a|dsf|dff|aiff|aif|ogg|opus)$""", RegexOption.IGNORE_CASE), "")
            .trim()
    }

    private fun cleanQueryArtist(artist: String): String {
        val trimmed = artist.trim()
        if (trimmed.equals("Unknown Artist", ignoreCase = true) ||
            trimmed.equals("Various Artists", ignoreCase = true)
        ) {
            return ""
        }
        return trimmed
    }

    private fun normalizeForCompare(s: String): String {
        return s.lowercase().replace(Regex("""[\s\-_()\[\]'"’‘・/]+"""), "")
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun cacheKey(track: TrackItem, durationSec: Double): String {
        val raw = "${track.stableKey}|${track.title}|${track.artist}|${track.album}|${durationSec.roundToInt()}"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(32)
    }

    private fun cacheFile(context: Context, key: String): File {
        val dir = File(context.filesDir, CACHE_DIR_NAME)
        if (!dir.exists()) dir.mkdirs()
        return File(dir, "$key.json")
    }

    private fun readDiskCache(context: Context, key: String): TrackLyrics? {
        return try {
            val f = cacheFile(context, key)
            if (!f.exists()) return null
            val obj = JSONObject(f.readText(Charsets.UTF_8))
            val plain = obj.optString("plainText", "")
            val isSynced = obj.optBoolean("isSynced", false)
            val source = obj.optString("sourceLabel", "LRCLIB")
            val arr = obj.optJSONArray("syncedLines")
            val lines = ArrayList<LyricLine>()
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    lines.add(LyricLine(item.optDouble("t", 0.0), item.optString("s", "")))
                }
            }
            if (lines.isEmpty() && plain.isBlank()) return null
            TrackLyrics(syncedLines = lines, plainText = plain, isSynced = isSynced && lines.isNotEmpty(), sourceLabel = source)
        } catch (_: Throwable) {
            null
        }
    }

    private fun writeDiskCache(context: Context, key: String, lyrics: TrackLyrics) {
        try {
            val obj = JSONObject().apply {
                put("plainText", lyrics.plainText)
                put("isSynced", lyrics.isSynced)
                put("sourceLabel", lyrics.sourceLabel)
                val arr = JSONArray()
                for (l in lyrics.syncedLines) {
                    arr.put(JSONObject().put("t", l.timeSec).put("s", l.text))
                }
                put("syncedLines", arr)
            }
            cacheFile(context, key).writeText(obj.toString(), Charsets.UTF_8)
        } catch (_: Throwable) {
        }
    }
}
