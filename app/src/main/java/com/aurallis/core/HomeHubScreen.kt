package com.aurallis.core

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Calendar
import kotlin.math.abs

private data class QuickResumeEntry(
    val id: String,
    val title: String,
    val subtitle: String,
    val coverTrack: TrackItem?,
    val trackIndices: List<Int>,
    val isActive: Boolean,
    val isPlaylist: Boolean = false,
    val albumGroup: AlbumGroup? = null,
    val playlistId: String? = null
)

/**
 * Subscription-inspired local music discovery & quick-resume hub (Leftmost HOME tab).
 * Powered 100% by on-device PlaybackHistoryStore + library metadata (offline & privacy-preserving).
 */
@Composable
fun HomeHubScreen(
    uiState: PlaybackUiState,
    scrollState: ScrollState,
    onOpenDrawer: () -> Unit,
    onOpenSettings: (SettingsPage) -> Unit,
    onOpenAlbumInPlayer: (AlbumGroup) -> Unit,
    onOpenPlaylistInPlayer: (String) -> Unit,
    onScanLibrary: () -> Unit,
    onPickFolder: () -> Unit,
    onOpenSmb: () -> Unit
) {
    val context = LocalContext.current
    val history by PlaybackHistoryStore.snapshot.collectAsState()
    val tracks = uiState.tracks
    val currentTrackKey = tracks.getOrNull(uiState.currentIndex)?.stableKey

    fun addTracksToQueueWithToast(items: List<TrackItem>, label: String) {
        val added = AudioPlaybackEngine.addTracksToQueue(items)
        val msg = when {
            added <= 0 -> tr("すでに再生リストに含まれています", "Already in the playback queue")
            items.size == 1 -> tr("「$label」を再生リストに追加しました", "Added \"$label\" to queue")
            else -> tr("${added} 曲を再生リストに追加しました", "Added $added tracks to queue")
        }
        android.widget.Toast.makeText(context, msg, android.widget.Toast.LENGTH_SHORT).show()
    }

    // Build unified album list (exact same grouping & track sorting as PLAYER tab)
    val albums = remember(tracks) {
        tracks.mapIndexed { idx, t -> idx to t }
            .groupBy { (_, t) -> PlaybackHistoryStore.albumKeyOf(t) }
            .map { (albumName, entries) ->
                val sorted = entries.sortedWith(
                    compareBy<Pair<Int, TrackItem>> {
                        if (it.second.discNumber > 0) it.second.discNumber else 0
                    }.thenBy {
                        if (it.second.trackNumber > 0) it.second.trackNumber else Int.MAX_VALUE
                    }.thenBy {
                        it.second.cueStartSec
                    }.thenBy {
                        it.second.fileName.lowercase()
                    }
                )
                val first = sorted.first().second
                val albumArtists = sorted.mapNotNull { it.second.albumArtist.takeIf { a -> a.isNotBlank() } }
                val distinctArtists = sorted.mapNotNull { it.second.artist.takeIf { a -> a.isNotBlank() } }.distinctBy { it.lowercase() }
                val resolvedArtist = when {
                    albumArtists.isNotEmpty() -> albumArtists.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key ?: albumArtists.first()
                    distinctArtists.size == 1 -> distinctArtists.first()
                    distinctArtists.size > 1 -> "Various Artists"
                    else -> "Unknown Artist"
                }
                AlbumGroup(
                    name = albumName,
                    artist = resolvedArtist,
                    coverTrack = first,
                    trackIndices = sorted.map { it.first },
                    isHiRes = sorted.any { it.second.isHiRes },
                    isDsd = sorted.any { it.second.isDsd }
                )
            }
    }
    val albumByName = remember(albums) { albums.associateBy { it.name } }
    val indexByKey = remember(tracks) {
        HashMap<String, Int>(tracks.size * 2).apply {
            for (i in tracks.indices) putIfAbsent(tracks[i].stableKey, i)
        }
    }

    val hasAnyHistory = history.statsByKey.isNotEmpty() || history.recentPlays.isNotEmpty()

    // 1. Quick Resume (up to 6 compact 2-column tiles: recently played albums + favorites/recent playlists, backfilled by albums)
    val quickResumeItems = remember(albums, albumByName, uiState.playlists, indexByKey, history, currentTrackKey) {
        val out = ArrayList<QuickResumeEntry>(6)
        val seenAlbumNames = HashSet<String>()

        // Recently played albums (newest first)
        for (recent in history.recentPlays) {
            if (out.size >= 4) break
            val alb = albumByName[recent.albumKey] ?: continue
            if (!seenAlbumNames.add(alb.name)) continue
            out.add(
                QuickResumeEntry(
                    id = "alb:${alb.name}",
                    title = alb.name,
                    subtitle = alb.artist,
                    coverTrack = alb.coverTrack,
                    trackIndices = alb.trackIndices,
                    isActive = currentTrackKey != null && alb.trackIndices.any { tracks.getOrNull(it)?.stableKey == currentTrackKey },
                    albumGroup = alb
                )
            )
        }

        // Favorites playlist if non-empty
        val favPl = uiState.playlists.firstOrNull { it.isFavorites }
        if (favPl != null && favPl.trackKeys.isNotEmpty() && out.size < 6) {
            val q = favPl.trackKeys.mapNotNull { indexByKey[it] }
            if (q.isNotEmpty()) {
                out.add(
                    QuickResumeEntry(
                        id = "pl:${favPl.id}",
                        title = favPl.name,
                        subtitle = tr("${q.size} 曲", "${q.size} tracks"),
                        coverTrack = tracks.getOrNull(q.first()),
                        trackIndices = q,
                        isActive = false,
                        isPlaylist = true,
                        playlistId = favPl.id
                    )
                )
            }
        }

        // Fill remaining slots up to 6 with recently discovered / top albums
        val sortedByNewest = albums.sortedByDescending { history.firstSeenAlbumAtMs[it.name] ?: 0L }
        for (alb in sortedByNewest) {
            if (out.size >= 6) break
            if (!seenAlbumNames.add(alb.name)) continue
            out.add(
                QuickResumeEntry(
                    id = "alb:${alb.name}",
                    title = alb.name,
                    subtitle = alb.artist,
                    coverTrack = alb.coverTrack,
                    trackIndices = alb.trackIndices,
                    isActive = currentTrackKey != null && alb.trackIndices.any { tracks.getOrNull(it)?.stableKey == currentTrackKey },
                    albumGroup = alb
                )
            )
        }
        out
    }

    // 2. Frequently Played Tracks (last 30 days heavy rotation, or Cold-Start Library Picks)
    val frequentTracks = remember(tracks, history) {
        if (tracks.isEmpty()) return@remember emptyList<Pair<Int, TrackItem>>()
        val now = System.currentTimeMillis()
        val thirtyDaysMs = 30L * 24L * 60L * 60L * 1000L
        val played = tracks.mapIndexedNotNull { idx, t ->
            val st = history.statsByKey[t.stableKey] ?: return@mapIndexedNotNull null
            if (st.playCount <= 0) return@mapIndexedNotNull null
            val recencyBonus = if (now - st.lastPlayedAtMs <= thirtyDaysMs) 1.5 else 0.7
            val score = (st.playCount * 10.0 + st.completedCount * 8.0 - st.skipCount * 4.0) * recencyBonus
            Triple(idx, t, score)
        }.sortedByDescending { it.third }

        if (played.isNotEmpty()) {
            played.take(12).map { it.first to it.second }
        } else {
            // Cold start: pick up to 12 diverse tracks across albums using daily seed
            val daySeed = Calendar.getInstance().let { it.get(Calendar.YEAR) * 1000 + it.get(Calendar.DAY_OF_YEAR) }
            tracks.mapIndexed { idx, t -> idx to t }
                .sortedBy { (_, t) -> abs((t.stableKey.hashCode() * 31) xor daySeed) }
                .take(12)
        }
    }

    // 3. History-Based Recommendations ("あなたへのおすすめ" + 25-track smart mix)
    val recommendedTracks = remember(tracks, history, uiState.favoriteKeys) {
        if (tracks.isEmpty()) return@remember emptyList<Pair<Int, TrackItem>>()
        val now = System.currentTimeMillis()
        val bucketNow = PlaybackHistoryStore.currentTimeBucket(now)
        val oneDayMs = 24L * 60L * 60L * 1000L
        val fourteenDaysMs = 14L * oneDayMs
        val daySeed = Calendar.getInstance().let { it.get(Calendar.YEAR) * 1000 + it.get(Calendar.DAY_OF_YEAR) }

        // Build affinity maps from favorites + playback history
        val artistAffinity = HashMap<String, Double>()
        val genreAffinity = HashMap<String, Double>()
        for (t in tracks) {
            val st = history.statsByKey[t.stableKey]
            val isFav = t.stableKey in uiState.favoriteKeys || t.uri.toString() in uiState.favoriteKeys
            val weight = (if (isFav) 12.0 else 0.0) +
                ((st?.playCount ?: 0) * 3.0) +
                ((st?.completedCount ?: 0) * 4.0)
            if (weight > 0.0) {
                val art = t.artist.ifBlank { t.albumArtist }.lowercase()
                if (art.isNotBlank() && art != "unknown artist" && art != "various artists") {
                    artistAffinity[art] = (artistAffinity[art] ?: 0.0) + weight
                }
                val g = t.genre.trim().lowercase()
                if (g.isNotBlank()) {
                    genreAffinity[g] = (genreAffinity[g] ?: 0.0) + weight
                }
            }
        }

        val frequentKeys = frequentTracks.take(4).map { it.second.stableKey }.toSet()

        tracks.mapIndexed { idx, t ->
            val st = history.statsByKey[t.stableKey]
            val isFav = t.stableKey in uiState.favoriteKeys || t.uri.toString() in uiState.favoriteKeys
            val art = t.artist.ifBlank { t.albumArtist }.lowercase()
            val g = t.genre.trim().lowercase()

            var score = 0.0
            // Artist & genre affinity
            score += (artistAffinity[art] ?: 0.0).coerceAtMost(40.0) * 0.85
            score += (genreAffinity[g] ?: 0.0).coerceAtMost(30.0) * 0.65
            if (isFav) score += 14.0

            // Time-of-day affinity
            if (st != null && st.hourBuckets.getOrElse(bucketNow) { 0 } > 0) {
                score += (st.hourBuckets[bucketNow] * 5.0).coerceAtMost(18.0)
            }

            // Forgotten gem boost (loved before, not played in 14+ days)
            if (st != null && st.playCount >= 2 && (now - st.lastPlayedAtMs) >= fourteenDaysMs) {
                score += 26.0
            }

            // Freshness / rediscovery boost (not just played in last 24h)
            if (st == null || (now - st.lastPlayedAtMs) > oneDayMs) {
                score += 12.0
            } else if (t.stableKey in frequentKeys && tracks.size > 8) {
                score -= 10.0 // avoid duplicating top frequent songs verbatim
            }

            // Skip penalty
            if (st != null && st.skipCount > 0) {
                score -= (st.skipCount * 12.0).coerceAtMost(36.0)
            }

            // Subtle Hi-Res quality bonus & deterministic daily variety
            if (t.isHiRes) score += 4.0
            val dailyJitter = (abs((t.stableKey.hashCode() * 17) xor (daySeed * 131)) % 1000) / 100.0
            score += dailyJitter

            Triple(idx, t, score)
        }
            .sortedByDescending { it.third }
            .take(25)
            .map { it.first to it.second }
    }

    // 4. Recently Added Albums
    val recentlyAddedAlbums = remember(albums, history.firstSeenAlbumAtMs) {
        albums.sortedByDescending { history.firstSeenAlbumAtMs[it.name] ?: 0L }.take(12)
    }

    // 5. Hi-Res / DSD Selection
    val hiResAlbums = remember(albums) {
        albums.filter { it.isHiRes }
            .sortedByDescending { alb ->
                val isDsd = alb.coverTrack.extension.lowercase() in setOf("dsf", "dff")
                if (isDsd) 2 else 1
            }
            .take(12)
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Unified Top Header Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(AurallisColors.BgHeader)
                .statusBarsPadding()
                .padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(AurallisColors.BgControl)
                        .border(1.dp, AurallisColors.BorderSubtle, RoundedCornerShape(10.dp))
                        .clickable { onOpenDrawer() },
                    contentAlignment = Alignment.Center
                ) {
                    Text("≡", color = AurallisColors.GoldBright, fontSize = 19.sp)
                }
                Spacer(modifier = Modifier.width(12.dp))
                Text(
                    text = tr("ホーム", "Home"),
                    color = AurallisColors.TextPrimary,
                    fontSize = 16.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 0.4.sp
                )
            }
            Box(
                modifier = Modifier
                    .size(36.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(AurallisColors.BgControl)
                    .border(1.dp, AurallisColors.BorderSubtle, RoundedCornerShape(10.dp))
                    .clickable { onOpenSettings(SettingsPage.ROOT) },
                contentAlignment = Alignment.Center
            ) {
                SettingsGearIcon(color = AurallisColors.TextSecondary, modifier = Modifier.size(18.dp))
            }
        }
        HorizontalDivider(color = AurallisColors.BorderSubtle)

        if (tracks.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(18.dp),
                contentAlignment = Alignment.Center
            ) {
                AurallisCard(title = "Aurallis Core") {
                    Text(
                        text = tr(
                            "音楽ファイルがまだ読み込まれていません。\nフォルダまたは NAS を登録すると、再生履歴やおすすめがここに表示されます。",
                            "No music files loaded yet.\nAdd a local folder or NAS share to see your listening history and picks here."
                        ),
                        color = AurallisColors.TextSecondary,
                        fontSize = 13.sp,
                        lineHeight = 20.sp
                    )
                    Spacer(modifier = Modifier.height(14.dp))
                    Button(
                        onClick = onPickFolder,
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = AurallisColors.Gold,
                            contentColor = AurallisColors.BgChassis
                        )
                    ) {
                        Text(tr("音楽フォルダを選択（microSD / 内蔵）", "Select Music Folder (SD / Internal)"), fontWeight = FontWeight.Bold)
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = onOpenSmb,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            ServerIcon(color = AurallisColors.IceBlue, modifier = Modifier.size(16.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(tr("NAS / SMB 共有フォルダに接続", "Connect NAS / SMB Share"), color = AurallisColors.IceBlue, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    Spacer(modifier = Modifier.height(8.dp))
                    OutlinedButton(
                        onClick = onScanLibrary,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(tr("端末ライブラリを自動スキャン", "Scan Device Media Library"), color = AurallisColors.TextPrimary)
                    }
                }
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(scrollState)
                    .padding(vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(20.dp)
            ) {
                // 1. QUICK RESUME (2-column compact horizontal tiles)
                if (quickResumeItems.isNotEmpty()) {
                    Column(
                        modifier = Modifier.padding(horizontal = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        HomeHubSectionHeader(
                            title = if (hasAnyHistory) tr("クイック再開", "Quick Resume") else tr("すぐ聴く", "Jump Back In")
                        )
                        quickResumeItems.chunked(2).forEach { rowItems ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                rowItems.forEach { item ->
                                    QuickResumeTile(
                                        entry = item,
                                        onClick = {
                                            item.trackIndices.firstOrNull()?.let { firstIdx ->
                                                AudioPlaybackEngine.playIndex(firstIdx, queueIndices = item.trackIndices)
                                            }
                                        },
                                        onOpenDestination = {
                                            when {
                                                item.albumGroup != null -> onOpenAlbumInPlayer(item.albumGroup)
                                                item.playlistId != null -> onOpenPlaylistInPlayer(item.playlistId)
                                            }
                                        },
                                        onAddToQueue = {
                                            val list = item.trackIndices.mapNotNull { tracks.getOrNull(it) }
                                            addTracksToQueueWithToast(list, item.title)
                                        },
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                                if (rowItems.size == 1) {
                                    Spacer(modifier = Modifier.weight(1f))
                                }
                            }
                        }
                    }
                }

                // 2. FREQUENTLY PLAYED / LIBRARY PICKS (YouTube Music-inspired compact track columns)
                if (frequentTracks.isNotEmpty()) {
                    val freqQueue = remember(frequentTracks) { frequentTracks.map { it.first } }
                    val columns = remember(frequentTracks) { frequentTracks.chunked(3) }
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(modifier = Modifier.padding(horizontal = 12.dp)) {
                            HomeHubSectionHeader(
                                title = if (hasAnyHistory) tr("最近よく聴く曲", "Heavy Rotation") else tr("ピックアップ", "Picked Tracks"),
                                trailing = {
                                    HomeActionPill(
                                        label = tr("すべて再生", "Play All"),
                                        onClick = {
                                            freqQueue.firstOrNull()?.let {
                                                AudioPlaybackEngine.playIndex(it, queueIndices = freqQueue)
                                            }
                                        }
                                    )
                                }
                            )
                        }
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            items(columns.withIndex().toList(), key = { "freqCol:${it.index}" }) { (_, colTracks) ->
                                Column(
                                    modifier = Modifier
                                        .width(if (columns.size == 1) 336.dp else 292.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(AurallisColors.BgCard)
                                        .border(1.dp, AurallisColors.BorderSubtle, RoundedCornerShape(12.dp))
                                        .padding(horizontal = 8.dp, vertical = 6.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    colTracks.forEach { (idx, tr) ->
                                        val isPlayingTrack = idx == uiState.currentIndex
                                        val plays = history.statsByKey[tr.stableKey]?.playCount ?: 0
                                        val targetAlbum = albumByName[PlaybackHistoryStore.albumKeyOf(tr)]
                                        HomeCompactTrackRow(
                                            track = tr,
                                            active = isPlayingTrack,
                                            playCount = plays,
                                            onOpenAlbum = targetAlbum?.let { alb -> { onOpenAlbumInPlayer(alb) } },
                                            onAddToQueue = { addTracksToQueueWithToast(listOf(tr), tr.title) },
                                            onClick = {
                                                AudioPlaybackEngine.playIndex(idx, queueIndices = freqQueue)
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // 3. HISTORY-BASED RECOMMENDATIONS ("あなたへのおすすめ" + 1-tap Mix Play)
                if (recommendedTracks.isNotEmpty()) {
                    val recQueue = remember(recommendedTracks) { recommendedTracks.map { it.first } }
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(modifier = Modifier.padding(horizontal = 12.dp)) {
                            HomeHubSectionHeader(
                                title = tr("あなたへのおすすめ", "Recommended for You"),
                                trailing = {
                                    HomeActionPill(
                                        label = tr("ミックスを再生", "Play Mix"),
                                        highlight = true,
                                        onClick = {
                                            recQueue.firstOrNull()?.let {
                                                AudioPlaybackEngine.playIndex(it, queueIndices = recQueue)
                                            }
                                        }
                                    )
                                }
                            )
                        }
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            items(recommendedTracks.take(15), key = { "rec:${it.second.stableKey}" }) { (idx, tr) ->
                                val active = idx == uiState.currentIndex
                                val targetAlbum = albumByName[PlaybackHistoryStore.albumKeyOf(tr)]
                                var recMenuOpen by remember(tr.stableKey) { mutableStateOf(false) }
                                Column(
                                    modifier = Modifier
                                        .width(128.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(AurallisColors.BgCard)
                                        .border(
                                            1.dp,
                                            if (active) AurallisColors.Gold else AurallisColors.BorderSubtle,
                                            RoundedCornerShape(12.dp)
                                        )
                                        .clickable {
                                            AudioPlaybackEngine.playIndex(idx, queueIndices = recQueue)
                                        }
                                        .padding(7.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .aspectRatio(1f)
                                    ) {
                                        TrackArtwork(
                                            track = tr,
                                            cornerRadius = 8.dp,
                                            modifier = Modifier.fillMaxSize()
                                        )
                                        if (targetAlbum != null) {
                                            Box(
                                                modifier = Modifier
                                                    .align(Alignment.TopEnd)
                                                    .padding(4.dp)
                                            ) {
                                                Box(
                                                    modifier = Modifier
                                                        .size(24.dp)
                                                        .clip(CircleShape)
                                                        .background(AurallisColors.BgOled.copy(alpha = 0.78f))
                                                        .border(0.75.dp, AurallisColors.BorderControl, CircleShape)
                                                        .clickable { recMenuOpen = true },
                                                    contentAlignment = Alignment.Center
                                                ) {
                                                    MoreVertIcon(
                                                        color = AurallisColors.TextPrimary,
                                                        modifier = Modifier.size(13.dp)
                                                    )
                                                }
                                                DropdownMenu(
                                                    expanded = recMenuOpen,
                                                    onDismissRequest = { recMenuOpen = false },
                                                    modifier = Modifier.background(AurallisColors.BgDialog)
                                                ) {
                                                    DropdownMenuItem(
                                                        text = {
                                                            Text(
                                                                tr("再生リストに追加", "Add to Queue"),
                                                                color = AurallisColors.TextPrimary,
                                                                fontSize = 13.sp
                                                            )
                                                        },
                                                        onClick = {
                                                            recMenuOpen = false
                                                            addTracksToQueueWithToast(listOf(tr), tr.title)
                                                        }
                                                    )
                                                    DropdownMenuItem(
                                                        text = {
                                                            Text(
                                                                tr("アルバムを開く", "Open Album"),
                                                                color = AurallisColors.TextPrimary,
                                                                fontSize = 13.sp
                                                            )
                                                        },
                                                        onClick = {
                                                            recMenuOpen = false
                                                            onOpenAlbumInPlayer(targetAlbum)
                                                        }
                                                    )
                                                }
                                            }
                                        }
                                        if (tr.isDsd) {
                                            DsdBadge(
                                                modifier = Modifier
                                                    .align(Alignment.BottomStart)
                                                    .padding(5.dp)
                                            )
                                        } else if (tr.isHiRes) {
                                            HiResBadge(
                                                modifier = Modifier
                                                    .align(Alignment.BottomStart)
                                                    .padding(5.dp)
                                            )
                                        }
                                    }
                                    Spacer(modifier = Modifier.height(6.dp))
                                    Text(
                                        text = tr.title,
                                        color = if (active) AurallisColors.GoldBright else AurallisColors.TextPrimary,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = tr.artist.ifBlank { tr.album },
                                        color = AurallisColors.TextSecondary,
                                        fontSize = 10.5.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }

                // 4. PLAYLISTS (Favorites + Custom Playlists)
                if (uiState.playlists.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(modifier = Modifier.padding(horizontal = 12.dp)) {
                            HomeHubSectionHeader(title = tr("プレイリスト", "Playlists"))
                        }
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            items(uiState.playlists, key = { "pl:${it.id}" }) { pl ->
                                val resolvedIndices = pl.trackKeys.mapNotNull { indexByKey[it] }
                                val cover = resolvedIndices.firstOrNull()?.let { tracks.getOrNull(it) }
                                Column(
                                    modifier = Modifier
                                        .width(126.dp)
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(AurallisColors.BgCard)
                                        .border(
                                            1.dp,
                                            if (pl.isFavorites) AurallisColors.Gold.copy(alpha = 0.45f) else AurallisColors.BorderSubtle,
                                            RoundedCornerShape(12.dp)
                                        )
                                        .clickable { onOpenPlaylistInPlayer(pl.id) }
                                        .padding(7.dp)
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .aspectRatio(1f)
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(AurallisColors.BgOled),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        if (cover != null) {
                                            TrackArtwork(
                                                track = cover,
                                                cornerRadius = 8.dp,
                                                modifier = Modifier.fillMaxSize()
                                            )
                                        } else if (pl.isFavorites) {
                                            HeartIcon(
                                                filled = true,
                                                color = AurallisColors.GoldBright,
                                                modifier = Modifier.size(34.dp)
                                            )
                                        } else {
                                            PlaylistIcon(
                                                color = AurallisColors.Gold,
                                                modifier = Modifier.size(34.dp)
                                            )
                                        }
                                        if (pl.isFavorites && cover != null) {
                                            Box(
                                                modifier = Modifier
                                                    .align(Alignment.BottomEnd)
                                                    .padding(5.dp)
                                                    .size(24.dp)
                                                    .clip(CircleShape)
                                                    .background(AurallisColors.BgOled.copy(alpha = 0.80f)),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                HeartIcon(
                                                    filled = true,
                                                    color = AurallisColors.GoldBright,
                                                    modifier = Modifier.size(13.dp)
                                                )
                                            }
                                        }
                                    }
                                    Spacer(modifier = Modifier.height(6.dp))
                                    Text(
                                        text = pl.name,
                                        color = AurallisColors.TextPrimary,
                                        fontSize = 12.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = tr("${resolvedIndices.size} 曲", "${resolvedIndices.size} tracks"),
                                        color = AurallisColors.TextMuted,
                                        fontSize = 10.5.sp
                                    )
                                }
                            }
                        }
                    }
                }

                // 5. RECENTLY ADDED ALBUMS (shown when library has >= 2 albums to avoid redundant single-album repeat)
                if (recentlyAddedAlbums.size >= 2) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(modifier = Modifier.padding(horizontal = 12.dp)) {
                            HomeHubSectionHeader(title = tr("最近追加したアルバム", "Recently Added Albums"))
                        }
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            items(recentlyAddedAlbums, key = { "recentAlb:${it.name}" }) { alb ->
                                HomeAlbumCard(
                                    album = alb,
                                    isPlaying = currentTrackKey != null && alb.trackIndices.any { tracks.getOrNull(it)?.stableKey == currentTrackKey },
                                    onClick = { onOpenAlbumInPlayer(alb) }
                                )
                            }
                        }
                    }
                }

                // 6. HI-RES / DSD SELECTION
                if (hiResAlbums.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(modifier = Modifier.padding(horizontal = 12.dp)) {
                            HomeHubSectionHeader(title = tr("Hi-Res / DSD セレクション", "Hi-Res / DSD Selection"))
                        }
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            items(hiResAlbums, key = { "hiresAlb:${it.name}" }) { alb ->
                                HomeAlbumCard(
                                    album = alb,
                                    isPlaying = currentTrackKey != null && alb.trackIndices.any { tracks.getOrNull(it)?.stableKey == currentTrackKey },
                                    onClick = { onOpenAlbumInPlayer(alb) }
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(6.dp))
            }
        }
    }
}

@Composable
private fun HomeHubSectionHeader(
    title: String,
    trailing: (@Composable () -> Unit)? = null
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            color = AurallisColors.TextPrimary,
            fontSize = 15.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.2.sp
        )
        trailing?.invoke()
    }
}

@Composable
private fun HomeActionPill(
    label: String,
    highlight: Boolean = false,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(16.dp))
            .background(if (highlight) AurallisColors.GoldDarkBg else AurallisColors.BgControl)
            .border(
                0.75.dp,
                if (highlight) AurallisColors.Gold else AurallisColors.BorderControl,
                RoundedCornerShape(16.dp)
            )
            .clickable { onClick() }
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        PlayIcon(
            color = if (highlight) AurallisColors.GoldBright else AurallisColors.TextSecondary,
            modifier = Modifier.size(10.dp)
        )
        Text(
            text = label,
            color = if (highlight) AurallisColors.GoldBright else AurallisColors.TextPrimary,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold
        )
    }
}

@Composable
private fun QuickResumeTile(
    entry: QuickResumeEntry,
    onClick: () -> Unit,
    onOpenDestination: () -> Unit,
    onAddToQueue: () -> Unit,
    modifier: Modifier = Modifier
) {
    var menuOpen by remember(entry.id) { mutableStateOf(false) }
    Row(
        modifier = modifier
            .height(54.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(AurallisColors.BgCard)
            .border(
                1.dp,
                if (entry.isActive) AurallisColors.Gold else AurallisColors.BorderSubtle,
                RoundedCornerShape(10.dp)
            )
            .clickable { onClick() }
            .padding(end = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(54.dp)
                .clip(RoundedCornerShape(topStart = 10.dp, bottomStart = 10.dp))
                .background(AurallisColors.BgOled),
            contentAlignment = Alignment.Center
        ) {
            if (entry.coverTrack != null) {
                TrackArtwork(
                    track = entry.coverTrack,
                    cornerRadius = 0.dp,
                    borderColor = AurallisColors.BorderSubtle.copy(alpha = 0f),
                    modifier = Modifier.fillMaxSize()
                )
            } else if (entry.isPlaylist) {
                HeartIcon(filled = true, color = AurallisColors.GoldBright, modifier = Modifier.size(22.dp))
            }
        }
        Spacer(modifier = Modifier.width(8.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = entry.title,
                color = if (entry.isActive) AurallisColors.GoldBright else AurallisColors.TextPrimary,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (entry.subtitle.isNotBlank()) {
                Text(
                    text = entry.subtitle,
                    color = AurallisColors.TextSecondary,
                    fontSize = 10.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (entry.albumGroup != null || entry.playlistId != null) {
            Box {
                Box(
                    modifier = Modifier
                        .size(24.dp)
                        .clip(CircleShape)
                        .clickable { menuOpen = true },
                    contentAlignment = Alignment.Center
                ) {
                    MoreVertIcon(
                        color = AurallisColors.TextMuted,
                        modifier = Modifier.size(13.dp)
                    )
                }
                DropdownMenu(
                    expanded = menuOpen,
                    onDismissRequest = { menuOpen = false },
                    modifier = Modifier.background(AurallisColors.BgDialog)
                ) {
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = tr("再生リストに追加", "Add to Queue"),
                                color = AurallisColors.TextPrimary,
                                fontSize = 13.sp
                            )
                        },
                        onClick = {
                            menuOpen = false
                            onAddToQueue()
                        }
                    )
                    DropdownMenuItem(
                        text = {
                            Text(
                                text = if (entry.isPlaylist) tr("プレイリストを開く", "Open Playlist") else tr("アルバムを開く", "Open Album"),
                                color = AurallisColors.TextPrimary,
                                fontSize = 13.sp
                            )
                        },
                        onClick = {
                            menuOpen = false
                            onOpenDestination()
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun HomeCompactTrackRow(
    track: TrackItem,
    active: Boolean,
    playCount: Int,
    onOpenAlbum: (() -> Unit)? = null,
    onAddToQueue: (() -> Unit)? = null,
    onClick: () -> Unit
) {
    var menuOpen by remember(track.stableKey) { mutableStateOf(false) }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(if (active) AurallisColors.GoldDarkBg.copy(alpha = 0.65f) else androidx.compose.ui.graphics.Color.Transparent)
            .clickable { onClick() }
            .padding(start = 4.dp, end = 0.dp, top = 5.dp, bottom = 5.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        TrackArtwork(
            track = track,
            cornerRadius = 6.dp,
            borderColor = if (active) AurallisColors.Gold else AurallisColors.BorderOled,
            modifier = Modifier.size(42.dp)
        )
        Spacer(modifier = Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = track.title,
                color = if (active) AurallisColors.GoldBright else AurallisColors.TextPrimary,
                fontSize = 12.5.sp,
                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = track.artist.ifBlank { track.album },
                color = AurallisColors.TextSecondary,
                fontSize = 10.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(modifier = Modifier.width(6.dp))
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.widthIn(min = 38.dp)
        ) {
            if (track.isDsd) {
                DsdBadge()
            } else if (track.isHiRes) {
                HiResBadge()
            }
            if (playCount > 0) {
                if (track.isHiRes) Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = tr("${playCount}回", "${playCount}x"),
                    color = AurallisColors.TextMuted,
                    fontSize = 9.5.sp,
                    fontFamily = FontFamily.Monospace
                )
            }
        }
        if (onOpenAlbum != null || onAddToQueue != null) {
            Box {
                Box(
                    modifier = Modifier
                        .size(26.dp)
                        .clip(CircleShape)
                        .clickable { menuOpen = true },
                    contentAlignment = Alignment.Center
                ) {
                    MoreVertIcon(
                        color = AurallisColors.TextMuted,
                        modifier = Modifier.size(14.dp)
                    )
                }
                DropdownMenu(
                    expanded = menuOpen,
                    onDismissRequest = { menuOpen = false },
                    modifier = Modifier.background(AurallisColors.BgDialog)
                ) {
                    if (onAddToQueue != null) {
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = tr("再生リストに追加", "Add to Queue"),
                                    color = AurallisColors.TextPrimary,
                                    fontSize = 13.sp
                                )
                            },
                            onClick = {
                                menuOpen = false
                                onAddToQueue()
                            }
                        )
                    }
                    if (onOpenAlbum != null) {
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = tr("アルバムを開く", "Open Album"),
                                    color = AurallisColors.TextPrimary,
                                    fontSize = 13.sp
                                )
                            },
                            onClick = {
                                menuOpen = false
                                onOpenAlbum()
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HomeAlbumCard(
    album: AlbumGroup,
    isPlaying: Boolean,
    onClick: () -> Unit
) {
    Column(
        modifier = Modifier
            .width(136.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(AurallisColors.BgCard)
            .border(
                1.dp,
                if (isPlaying) AurallisColors.Gold else AurallisColors.BorderSubtle,
                RoundedCornerShape(12.dp)
            )
            .clickable { onClick() }
            .padding(7.dp)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(1f)
        ) {
            TrackArtwork(
                track = album.coverTrack,
                cornerRadius = 8.dp,
                modifier = Modifier.fillMaxSize()
            )
            if (album.isDsd) {
                DsdBadge(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(5.dp)
                )
            } else if (album.isHiRes) {
                HiResBadge(
                    modifier = Modifier
                        .align(Alignment.BottomStart)
                        .padding(5.dp)
                )
            }
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = album.name,
            color = if (isPlaying) AurallisColors.GoldBright else AurallisColors.TextPrimary,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = album.artist,
                color = AurallisColors.TextSecondary,
                fontSize = 10.5.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = tr("${album.trackIndices.size}曲", "${album.trackIndices.size} tracks"),
                color = AurallisColors.TextMuted,
                fontSize = 9.5.sp
            )
        }
    }
}
