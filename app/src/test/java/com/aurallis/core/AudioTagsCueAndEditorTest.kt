package com.aurallis.core

import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.mock
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.Charset

class AudioTagsCueAndEditorTest {

    private fun buildSyntheticFlac(
        sampleRate: Int = 96000,
        bitsPerSample: Int = 24,
        totalSamples: Long = 96000L * 180L,
        pictureBytes: Int = 0,
        comments: List<String> = emptyList(),
        audioTail: ByteArray = byteArrayOf(0xFF.toByte(), 0xF8.toByte(), 0x69, 0x02, 0x11, 0x22, 0x33, 0x44)
    ): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("fLaC".toByteArray(Charsets.ISO_8859_1))

        val si = ByteArray(34)
        si[10] = ((sampleRate ushr 12) and 0xFF).toByte()
        si[11] = ((sampleRate ushr 4) and 0xFF).toByte()
        val bpsMinus1 = bitsPerSample - 1
        si[12] = (((sampleRate and 0x0F) shl 4) or (1 shl 1) or ((bpsMinus1 ushr 4) and 0x01)).toByte()
        si[13] = (((bpsMinus1 and 0x0F) shl 4) or ((totalSamples ushr 32).toInt() and 0x0F)).toByte()
        si[14] = ((totalSamples ushr 24) and 0xFF).toByte()
        si[15] = ((totalSamples ushr 16) and 0xFF).toByte()
        si[16] = ((totalSamples ushr 8) and 0xFF).toByte()
        si[17] = (totalSamples and 0xFF).toByte()

        val blocks = ArrayList<Pair<Int, ByteArray>>()
        blocks.add(0 to si)
        if (pictureBytes > 0) {
            blocks.add(6 to ByteArray(pictureBytes) { 0x5A })
        }
        if (comments.isNotEmpty()) {
            val vc = ByteArrayOutputStream()
            val vendor = "reference libFLAC 1.4.3".toByteArray(Charsets.UTF_8)
            writeU32Le(vc, vendor.size)
            vc.write(vendor)
            writeU32Le(vc, comments.size)
            for (c in comments) {
                val cb = c.toByteArray(Charsets.UTF_8)
                writeU32Le(vc, cb.size)
                vc.write(cb)
            }
            blocks.add(4 to vc.toByteArray())
        }

        for (i in blocks.indices) {
            val (type, body) = blocks[i]
            val lastFlag = if (i == blocks.lastIndex) 0x80 else 0
            out.write(lastFlag or type)
            out.write((body.size ushr 16) and 0xFF)
            out.write((body.size ushr 8) and 0xFF)
            out.write(body.size and 0xFF)
            out.write(body)
        }
        out.write(audioTail)
        return out.toByteArray()
    }

    private fun writeU32Le(out: ByteArrayOutputStream, v: Int) {
        out.write(v and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 24) and 0xFF)
    }

    @Test
    fun flacFoobarVorbisCommentsParsedEvenAfterLargePictureBlock() {
        val flac = buildSyntheticFlac(
            sampleRate = 44100,
            bitsPerSample = 16,
            totalSamples = 44100L * 215L,
            pictureBytes = 120_000, // Large embedded artwork BEFORE VorbisComment (foobar2000 common case!)
            comments = listOf(
                "TITLE=Quixote",
                "ARTIST=bond",
                "ALBUMARTIST=bond",
                "ALBUM=Born",
                "TRACKNUMBER=01",
                "DISCNUMBER=1",
                "DATE=2000",
                "GENRE=Classical Crossover"
            )
        )
        val tags = AudioTagReader.read(ByteArrayTagSource(flac), "flac")
        assertEquals("Quixote", tags.title)
        assertEquals("bond", tags.artist)
        assertEquals("bond", tags.albumArtist)
        assertEquals("Born", tags.album)
        assertEquals(1, tags.trackNumber)
        assertEquals(1, tags.discNumber)
        assertEquals("2000", tags.year)
        assertEquals("Classical Crossover", tags.genre)
        assertEquals(44100, tags.sampleRate)
        assertEquals(16, tags.bitsPerSample)
        assertEquals(215_000L, tags.durationMs)
    }

    @Test
    fun cueSheetExpandsSingleFlacBackedByWavReferenceAndShiftJis() {
        val cueText = """
            REM GENRE Anime
            REM DATE 2024
            PERFORMER "星街すいせい"
            TITLE "Still Still Stellar"
            FILE "Still Still Stellar.wav" WAVE
              TRACK 01 AUDIO
                TITLE "Stellar Stellar"
                PERFORMER "星街すいせい"
                INDEX 01 00:00:00
              TRACK 02 AUDIO
                TITLE "NEXT COLOR PLANET"
                INDEX 00 04:58:00
                INDEX 01 05:01:15
        """.trimIndent()
        val sjisBytes = cueText.toByteArray(Charset.forName("MS932"))
        val backing = TrackItem(
            uri = mock(Uri::class.java),
            title = "Still Still Stellar",
            artist = "",
            album = "Still Still Stellar",
            fileName = "Still Still Stellar.flac",
            extension = "flac",
            folderName = "Still Still Stellar",
            durationMs = 600_000L,
            sampleRate = 48000,
            bitsPerSample = 24,
            smbServerId = "nas1",
            smbPath = "Suisei\\Still Still Stellar.flac"
        )
        val res = CueSheetParser.parseBytes(
            bytes = sjisBytes,
            cueFileName = "Still Still Stellar.cue",
            cueSourceId = "smb://nas1/Suisei/Still Still Stellar.cue",
            folderAudioTracks = listOf(backing)
        )
        assertEquals(2, res.cueTracks.size)
        assertTrue("still still stellar.flac" in res.claimedFileNamesLower)

        val t1 = res.cueTracks[0]
        val t2 = res.cueTracks[1]
        assertEquals("Stellar Stellar", t1.title)
        assertEquals("星街すいせい", t1.artist)
        assertEquals("Still Still Stellar", t1.album)
        assertEquals(0.0, t1.cueStartSec, 0.001)
        assertEquals(301.2, t1.cueEndSec, 0.001)
        assertEquals(301_200L, t1.durationMs)
        assertTrue(t1.isCueTrack)
        assertTrue(t1.isHiRes)

        assertEquals("NEXT COLOR PLANET", t2.title)
        assertEquals("星街すいせい", t2.artist) // Inherited from disc PERFORMER
        assertEquals(301.2, t2.cueStartSec, 0.001)
        assertEquals(0.0, t2.cueEndSec, 0.001) // Play until EOF
        assertEquals(298_800L, t2.durationMs)
        assertTrue(t1.stableKey != t2.stableKey)
    }

    @Test
    fun flacTagEditorPreservesAudioAndPictureWhileUpdatingTags() {
        val audioPayload = byteArrayOf(0xFF.toByte(), 0xF8.toByte(), 0x12, 0x34, 0x56, 0x78, 0x9A.toByte(), 0xBC.toByte())
        val origBytes = buildSyntheticFlac(
            sampleRate = 96000,
            bitsPerSample = 24,
            pictureBytes = 64,
            comments = listOf("TITLE=Old", "ARTIST=OldArtist", "REPLAYGAIN_TRACK_GAIN=-5.20 dB"),
            audioTail = audioPayload
        )
        val src = File.createTempFile("aurallis_src_", ".flac")
        val dst = File.createTempFile("aurallis_dst_", ".flac")
        try {
            src.writeBytes(origBytes)
            val ok = AudioTagEditor.rewriteFlac(
                src,
                dst,
                MetadataEditRequest(
                    title = "新しいタイトル",
                    artist = "新しいアーティスト",
                    album = "新しいアルバム",
                    albumArtist = "Album Artist",
                    trackNumber = 3,
                    discNumber = 2,
                    year = "2026",
                    genre = "Jazz"
                )
            )
            assertTrue(ok)
            val written = dst.readBytes()
            val tags = AudioTagReader.read(ByteArrayTagSource(written), "flac")
            assertEquals("新しいタイトル", tags.title)
            assertEquals("新しいアーティスト", tags.artist)
            assertEquals("新しいアルバム", tags.album)
            assertEquals("Album Artist", tags.albumArtist)
            assertEquals(3, tags.trackNumber)
            assertEquals(2, tags.discNumber)
            assertEquals("2026", tags.year)
            assertEquals("Jazz", tags.genre)
            assertEquals(96000, tags.sampleRate)
            assertEquals(24, tags.bitsPerSample)
            // Verify ReplayGain tag was preserved!
            val rg = TrackLoudnessAnalyzer.parseReplayGainFromBytes(written, written.size, "flac")
            assertTrue(rg != null)
            // Verify exact audio frames at end of file are untouched
            val tail = written.copyOfRange(written.size - audioPayload.size, written.size)
            assertTrue(tail.contentEquals(audioPayload))
        } finally {
            src.delete()
            dst.delete()
        }
    }

    @Test
    fun mp3AndWavTagEditorRoundTripWorks() {
        // MP3 round-trip
        val mp3Payload = ByteArray(64) { i ->
            when (i) {
                0 -> 0xFF.toByte()
                1 -> 0xFB.toByte()
                2 -> 0x90.toByte()
                3 -> 0x64
                else -> (i and 0xFF).toByte()
            }
        }
        val mp3Src = File.createTempFile("aurallis_src_", ".mp3")
        val mp3Dst = File.createTempFile("aurallis_dst_", ".mp3")
        try {
            mp3Src.writeBytes(mp3Payload)
            assertTrue(
                AudioTagEditor.rewriteMp3(
                    mp3Src,
                    mp3Dst,
                    MetadataEditRequest(title = "曲名テスト", artist = "bond", album = "Born", trackNumber = 7)
                )
            )
            val tags = AudioTagReader.read(ByteArrayTagSource(mp3Dst.readBytes()), "mp3")
            assertEquals("曲名テスト", tags.title)
            assertEquals("bond", tags.artist)
            assertEquals("Born", tags.album)
            assertEquals(7, tags.trackNumber)
        } finally {
            mp3Src.delete()
            mp3Dst.delete()
        }

        // WAV round-trip
        val wavOut = ByteArrayOutputStream()
        wavOut.write("RIFF".toByteArray(Charsets.ISO_8859_1))
        writeU32Le(wavOut, 36 + 8)
        wavOut.write("WAVE".toByteArray(Charsets.ISO_8859_1))
        wavOut.write("fmt ".toByteArray(Charsets.ISO_8859_1))
        writeU32Le(wavOut, 16)
        wavOut.write(byteArrayOf(1, 0, 2, 0)) // PCM, 2ch
        writeU32Le(wavOut, 96000)
        writeU32Le(wavOut, 96000 * 6)
        wavOut.write(byteArrayOf(6, 0, 24, 0)) // blockAlign=6, 24-bit
        wavOut.write("data".toByteArray(Charsets.ISO_8859_1))
        writeU32Le(wavOut, 8)
        wavOut.write(ByteArray(8) { 0x11 })

        val wavSrc = File.createTempFile("aurallis_src_", ".wav")
        val wavDst = File.createTempFile("aurallis_dst_", ".wav")
        try {
            wavSrc.writeBytes(wavOut.toByteArray())
            assertTrue(
                AudioTagEditor.rewriteWav(
                    wavSrc,
                    wavDst,
                    MetadataEditRequest(title = "WAV Track", artist = "WAV Artist", album = "WAV Album")
                )
            )
            val tags = AudioTagReader.read(ByteArrayTagSource(wavDst.readBytes()), "wav")
            assertEquals("WAV Track", tags.title)
            assertEquals("WAV Artist", tags.artist)
            assertEquals("WAV Album", tags.album)
            assertEquals(96000, tags.sampleRate)
            assertEquals(24, tags.bitsPerSample)
        } finally {
            wavSrc.delete()
            wavDst.delete()
        }
    }
}
