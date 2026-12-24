package com.aurallis.core

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Calendar
import java.util.concurrent.Executors

data class TrackPlayStats(
    val trackKey: String,
    val playCount: Int = 0,
    val completedCount: Int = 0,
    val skipCount: Int = 0,
    val lastPlayedAtMs: Long = 0L,
    val hourBuckets: List<Int> = listOf(0, 0, 0, 0) // 0:朝(5-10), 1:昼(11-16), 2:夜(17-22), 3:深夜(23-4)
)

data class RecentPlayEntry(
    val trackKey: String,
    val albumKey: String,
    val playedAtMs: Long
)

data class PlaybackHistorySnapshot(
    val statsByKey: Map<String, TrackPlayStats> = emptyMap(),
    val recentPlays: List<RecentPlayEntry> = emptyList(),
    val firstSeenAlbumAtMs: Map<String, Long> = emptyMap()
)

/**
 * Lightweight on-device playback history & discovery store powering the Aurallis HOME tab.
 * 100% local/offline, persisted as a compact JSON file without blocking audio playback.
 */
object PlaybackHistoryStore {
    private const val FILE_NAME = "playback_history_v1.json"
    private const val MAX_RECENT_ENTRIES = 120

    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "AurallisHistoryIO").apply { isDaemon = true }
    }
    private val lock = Any()
    @Volatile private var appContext: Context? = null
    @Volatile private var initialized = false

    private val _snapshot = MutableStateFlow(PlaybackHistorySnapshot())
    val snapshot: StateFlow<PlaybackHistorySnapshot> = _snapshot.asStateFlow()

    fun init(context: Context) {
        appContext = context.applicationContext
        if (initialized) return
        synchronized(lock) {
            if (initialized) return
            initialized = true
            val loaded = loadFromDisk(context.applicationContext)
            _snapshot.value = loaded
        }
    }

    fun currentTimeBucket(nowMs: Long = System.currentTimeMillis()): Int {
        val cal = Calendar.getInstance().apply { timeInMillis = nowMs }
        val h = cal.get(Calendar.HOUR_OF_DAY)
        return when (h) {
            in 5..10 -> 0
            in 11..16 -> 1
            in 17..22 -> 2
            else -> 3
        }
    }

    fun albumKeyOf(track: TrackItem): String =
        track.album.ifBlank { track.folderName.ifBlank { "Single / Unknown" } }

    fun registerLibraryAlbums(tracks: List<TrackItem>) {
        if (tracks.isEmpty()) return
        val now = System.currentTimeMillis()
        var changed = false
        val nextSnap = synchronized(lock) {
            val cur = _snapshot.value
            val map = LinkedHashMap(cur.firstSeenAlbumAtMs)
            val existingSize = map.size
            // Give slightly staggered timestamps to preserve discovery order on initial load
            var offset = 0L
            for (t in tracks) {
                val ak = albumKeyOf(t)
                if (!map.containsKey(ak)) {
                    map[ak] = if (existingSize == 0) (now - (tracks.size - offset)) else (now + offset)
                    offset++
                    changed = true
                }
            }
            if (changed) cur.copy(firstSeenAlbumAtMs = map) else cur
        }
        if (changed) {
            _snapshot.value = nextSnap
            scheduleSave(nextSnap)
        }
    }

    fun recordPlayStart(track: TrackItem) {
        val now = System.currentTimeMillis()
        val bucket = currentTimeBucket(now)
        val ak = albumKeyOf(track)
        val nextSnap = synchronized(lock) {
            val cur = _snapshot.value
            val nextStats = HashMap(cur.statsByKey)
            val prev = nextStats[track.stableKey] ?: TrackPlayStats(track.stableKey)
            val buckets = prev.hourBuckets.toMutableList().apply {
                while (size < 4) add(0)
                this[bucket] = this[bucket] + 1
            }
            nextStats[track.stableKey] = prev.copy(
                playCount = prev.playCount + 1,
                lastPlayedAtMs = now,
                hourBuckets = buckets
            )
            val recent = ArrayList<RecentPlayEntry>(cur.recentPlays.size + 1)
            recent.add(RecentPlayEntry(track.stableKey, ak, now))
            for (e in cur.recentPlays) {
                if (recent.size >= MAX_RECENT_ENTRIES) break
                recent.add(e)
            }
            val albums = if (cur.firstSeenAlbumAtMs.containsKey(ak)) {
                cur.firstSeenAlbumAtMs
            } else {
                LinkedHashMap(cur.firstSeenAlbumAtMs).apply { put(ak, now) }
            }
            cur.copy(statsByKey = nextStats, recentPlays = recent, firstSeenAlbumAtMs = albums)
        }
        _snapshot.value = nextSnap
        scheduleSave(nextSnap)
    }

    fun recordPlayComplete(track: TrackItem) {
        val now = System.currentTimeMillis()
        val nextSnap = synchronized(lock) {
            val cur = _snapshot.value
            val nextStats = HashMap(cur.statsByKey)
            val prev = nextStats[track.stableKey] ?: TrackPlayStats(track.stableKey, playCount = 1)
            nextStats[track.stableKey] = prev.copy(
                completedCount = prev.completedCount + 1,
                lastPlayedAtMs = maxOf(prev.lastPlayedAtMs, now)
            )
            cur.copy(statsByKey = nextStats)
        }
        _snapshot.value = nextSnap
        scheduleSave(nextSnap)
    }

    fun recordSkip(track: TrackItem) {
        val nextSnap = synchronized(lock) {
            val cur = _snapshot.value
            val nextStats = HashMap(cur.statsByKey)
            val prev = nextStats[track.stableKey] ?: TrackPlayStats(track.stableKey, playCount = 1)
            nextStats[track.stableKey] = prev.copy(skipCount = prev.skipCount + 1)
            cur.copy(statsByKey = nextStats)
        }
        _snapshot.value = nextSnap
        scheduleSave(nextSnap)
    }

    private fun scheduleSave(snap: PlaybackHistorySnapshot) {
        val ctx = appContext ?: return
        ioExecutor.execute {
            saveToDisk(ctx, snap)
        }
    }

    private fun loadFromDisk(context: Context): PlaybackHistorySnapshot {
        return try {
            val f = File(context.filesDir, FILE_NAME)
            if (!f.exists()) return PlaybackHistorySnapshot()
            val root = JSONObject(f.readText(Charsets.UTF_8))

            val statsMap = HashMap<String, TrackPlayStats>()
            val statsArr = root.optJSONArray("stats")
            if (statsArr != null) {
                for (i in 0 until statsArr.length()) {
                    val o = statsArr.optJSONObject(i) ?: continue
                    val key = o.optString("k", "")
                    if (key.isBlank()) continue
                    val bArr = o.optJSONArray("b")
                    val buckets = List(4) { idx -> bArr?.optInt(idx, 0) ?: 0 }
                    statsMap[key] = TrackPlayStats(
                        trackKey = key,
                        playCount = o.optInt("p", 0),
                        completedCount = o.optInt("c", 0),
                        skipCount = o.optInt("s", 0),
                        lastPlayedAtMs = o.optLong("t", 0L),
                        hourBuckets = buckets
                    )
                }
            }

            val recentList = ArrayList<RecentPlayEntry>()
            val recentArr = root.optJSONArray("recent")
            if (recentArr != null) {
                for (i in 0 until recentArr.length()) {
                    val o = recentArr.optJSONObject(i) ?: continue
                    val k = o.optString("k", "")
                    if (k.isBlank()) continue
                    recentList.add(
                        RecentPlayEntry(
                            trackKey = k,
                            albumKey = o.optString("a", ""),
                            playedAtMs = o.optLong("t", 0L)
                        )
                    )
                }
            }

            val firstSeen = LinkedHashMap<String, Long>()
            val seenObj = root.optJSONObject("albumsSeen")
            if (seenObj != null) {
                val it = seenObj.keys()
                while (it.hasNext()) {
                    val ak = it.next()
                    firstSeen[ak] = seenObj.optLong(ak, 0L)
                }
            }

            PlaybackHistorySnapshot(
                statsByKey = statsMap,
                recentPlays = recentList,
                firstSeenAlbumAtMs = firstSeen
            )
        } catch (_: Throwable) {
            PlaybackHistorySnapshot()
        }
    }

    private fun saveToDisk(context: Context, snap: PlaybackHistorySnapshot) {
        try {
            val root = JSONObject()
            val statsArr = JSONArray()
            for (st in snap.statsByKey.values) {
                val bArr = JSONArray()
                for (i in 0 until 4) bArr.put(st.hourBuckets.getOrElse(i) { 0 })
                statsArr.put(
                    JSONObject()
                        .put("k", st.trackKey)
                        .put("p", st.playCount)
                        .put("c", st.completedCount)
                        .put("s", st.skipCount)
                        .put("t", st.lastPlayedAtMs)
                        .put("b", bArr)
                )
            }
            root.put("stats", statsArr)

            val recentArr = JSONArray()
            for (r in snap.recentPlays) {
                recentArr.put(
                    JSONObject()
                        .put("k", r.trackKey)
                        .put("a", r.albumKey)
                        .put("t", r.playedAtMs)
                )
            }
            root.put("recent", recentArr)

            val seenObj = JSONObject()
            for ((ak, ts) in snap.firstSeenAlbumAtMs) {
                seenObj.put(ak, ts)
            }
            root.put("albumsSeen", seenObj)

            val dst = File(context.filesDir, FILE_NAME)
            val tmp = File(context.filesDir, "$FILE_NAME.tmp")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(dst)) {
                dst.writeText(root.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        } catch (_: Throwable) {
        }
    }
}
