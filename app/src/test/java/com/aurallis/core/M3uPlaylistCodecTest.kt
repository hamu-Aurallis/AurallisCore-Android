package com.aurallis.core

import android.net.Uri
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Mockito
import java.nio.charset.Charset
import java.text.Normalizer

class M3uPlaylistCodecTest {
    private fun mockUri(text: String): Uri {
        val uri = Mockito.mock(Uri::class.java)
        Mockito.`when`(uri.toString()).thenReturn(text)
        return uri
    }

    private fun sampleTrack(
        title: String,
        artist: String,
        album: String,
        fileName: String,
        relativePath: List<String> = listOf(album),
        durationMs: Long = 240_000L,
        smbPath: String? = null
    ): TrackItem = TrackItem(
        uri = mockUri("content://aurallis/${relativePath.joinToString("/")}/$fileName"),
        title = title,
        artist = artist,
        album = album,
        fileName = fileName,
        folderName = relativePath.lastOrNull() ?: "",
        relativePath = relativePath,
        durationMs = durationMs,
        smbServerId = if (smbPath != null) "nas1" else null,
        smbPath = smbPath
    )

    @Test fun roundTripFormatAndParsePreservesOrderAndMetadata() {
        val t1 = sampleTrack("Stellar Stellar", "星街すいせい", "Still Still Stellar", "01. Stellar Stellar.flac", listOf("星街すいせい", "Still Still Stellar"), 301_000L)
        val t2 = sampleTrack("NEXT COLOR PLANET", "星街すいせい", "Still Still Stellar", "02. NEXT COLOR PLANET.flac", listOf("星街すいせい", "Still Still Stellar"), 260_000L)
        val t3 = sampleTrack("Midnight Jazz", "Trio", "Blue Note", "01. Midnight.dsf", emptyList(), 315_000L, smbPath = "Jazz/Blue Note/01. Midnight.dsf")

        val m3u8 = M3uPlaylistCodec.formatM3u8("お気に入り Mix", listOf(t1, t2, t3))
        assertTrue(m3u8.startsWith("#EXTM3U\n"))
        assertTrue(m3u8.contains("#PLAYLIST:お気に入り Mix\n"))
        assertTrue(m3u8.contains("#EXTINF:301,星街すいせい - Stellar Stellar\n"))
        assertTrue(m3u8.contains("星街すいせい/Still Still Stellar/01. Stellar Stellar.flac\n"))
        assertTrue(m3u8.contains("Jazz/Blue Note/01. Midnight.dsf\n"))

        val parsed = M3uPlaylistCodec.parse(m3u8)
        assertEquals("お気に入り Mix", parsed.playlistTitle)
        assertEquals(3, parsed.entries.size)
        assertEquals(301, parsed.entries[0].extDurationSec)
        assertEquals("星街すいせい", parsed.entries[0].extArtist)
        assertEquals("Stellar Stellar", parsed.entries[0].extTitle)

        val matched = M3uPlaylistCodec.matchEntries(parsed.entries, listOf(t3, t2, t1))
        assertEquals(listOf(t1, t2, t3), matched.matchedTracks)
        assertTrue(matched.unmatchedLocations.isEmpty())
    }

    @Test fun decodesUtf8BomAndShiftJisLegacyM3u() {
        val jpText = "#EXTM3U\r\n#EXTINF:200,星街すいせい - 駆けろ\r\n星街すいせい\\01 駆けろ.flac\r\n"
        val utf8Bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + jpText.toByteArray(Charsets.UTF_8)
        assertEquals(jpText, M3uPlaylistCodec.decodeBytes(utf8Bom))

        val sjisBytes = jpText.toByteArray(Charset.forName("Windows-31J"))
        val decoded = M3uPlaylistCodec.decodeBytes(sjisBytes)
        val parsed = M3uPlaylistCodec.parse(decoded)
        assertEquals(1, parsed.entries.size)
        assertEquals("星街すいせい", parsed.entries[0].extArtist)
        assertEquals("駆けろ", parsed.entries[0].extTitle)
        assertEquals("星街すいせい\\01 駆けろ.flac", parsed.entries[0].location)
    }

    @Test fun matchesWindowsPathsPercentEncodedUrisNfdAndDisambiguatesSameFileName() {
        val a1 = sampleTrack("Intro", "Artist A", "Album A", "01.flac", listOf("Album A"))
        val b1 = sampleTrack("Opening", "Artist B", "Album B", "01.flac", listOf("Album B"))
        val jpNfc = sampleTrack("ガラクタ", "歌手", "アルバム", "03 ガラクタ.flac", listOf("アルバム"))
        val extOnly = sampleTrack("Special Song", "Singer", "Singles", "special_song.flac", listOf("Singles"))

        val nfdName = Normalizer.normalize("03 ガラクタ.flac", Normalizer.Form.NFD)
        val raw = """
            #EXTM3U
            D:\Music\Collection\Album B\01.flac
            file:///Users/test/Music/%E3%82%A2%E3%83%AB%E3%83%90%E3%83%A0/$nfdName
            ../Other/special_song.wav
            #EXTINF:180,Artist A - Intro
            Z:\Moved\unknown_name.mp3
            D:\Music\Missing\not_in_library.flac
        """.trimIndent()

        val parsed = M3uPlaylistCodec.parse(raw)
        val result = M3uPlaylistCodec.matchEntries(parsed.entries, listOf(a1, b1, jpNfc, extOnly))
        assertEquals(5, result.totalEntries)
        assertEquals(listOf(b1, jpNfc, extOnly, a1), result.matchedTracks)
        assertEquals(listOf("D:\\Music\\Missing\\not_in_library.flac"), result.unmatchedLocations)
    }

    @Test fun sanitizesAndStripsFileNamesCleanly() {
        assertEquals("My_Playlist.m3u8", M3uPlaylistCodec.sanitizePlaylistFileName("My/Playlist"))
        assertEquals("Chill.m3u8", M3uPlaylistCodec.sanitizePlaylistFileName("Chill.m3u8"))
        assertEquals("お気に入り", M3uPlaylistCodec.stripM3uExtension("お気に入り.m3u8"))
        assertEquals("Road Trip", M3uPlaylistCodec.stripM3uExtension("playlists/Road Trip.M3U"))
    }
}
