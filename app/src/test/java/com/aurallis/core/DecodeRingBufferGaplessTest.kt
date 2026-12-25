package com.aurallis.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DecodeRingBufferGaplessTest {

    @Test
    fun gaplessBoundarySplitsReadsAtExactZeroSampleOffset() {
        val ring = DecodeRingBuffer(capacityFrames = 256)

        // Track 1: 15 frames filled with +1.0f
        val track1 = FloatArray(15 * 2) { 1.0f }
        // Track 2: 20 frames filled with -2.0f
        val track2 = FloatArray(20 * 2) { -2.0f }

        assertTrue(ring.writeBlocking(track1, 15))
        ring.markBoundary("TRACK_2")
        assertTrue(ring.writeBlocking(track2, 20))
        ring.markEof()

        val dst = FloatArray(10 * 2)

        // First read: 10 frames of Track 1 (not yet at boundary)
        assertNull(ring.pollBoundaryIfReached())
        val n1 = ring.readBlocking(dst, 10)
        assertEquals(10, n1)
        for (i in 0 until n1 * 2) assertEquals(1.0f, dst[i], 0.0f)

        // Second read: capped at exact 5 remaining frames of Track 1 (never crosses into Track 2!)
        assertNull(ring.pollBoundaryIfReached())
        val n2 = ring.readBlocking(dst, 10)
        assertEquals(5, n2)
        for (i in 0 until n2 * 2) assertEquals(1.0f, dst[i], 0.0f)

        // Boundary is now reached at exact sample 0 of Track 2
        assertEquals("TRACK_2", ring.pollBoundaryIfReached())
        assertNull(ring.pollBoundaryIfReached())

        // Subsequent reads yield all 20 frames of Track 2 intact
        var totalTrack2 = 0
        while (true) {
            val n = ring.readBlocking(dst, 10)
            if (n <= 0) break
            for (i in 0 until n * 2) assertEquals(-2.0f, dst[i], 0.0f)
            totalTrack2 += n
        }
        assertEquals(20, totalTrack2)
    }

    @Test
    fun gaplessBoundaryOnExactChunkAlignmentWakesAndDoesNotEofPrematurely() {
        val ring = DecodeRingBuffer(capacityFrames = 64)
        val t1 = FloatArray(8 * 2) { 0.5f }
        val t2 = FloatArray(6 * 2) { 0.25f }

        assertTrue(ring.writeBlocking(t1, 8))
        val dst = FloatArray(8 * 2)

        // Consumer drains all 8 frames of Track 1 before producer writes boundary
        assertEquals(8, ring.readBlocking(dst, 8))
        assertNull(ring.pollBoundaryIfReached())

        // Producer now marks boundary and writes Track 2
        ring.markBoundary("NEXT")
        assertTrue(ring.writeBlocking(t2, 6))
        ring.markEof()

        // readBlocking returns 0 to force consumer to pop the reached boundary first
        assertEquals(0, ring.readBlocking(dst, 8))
        assertEquals("NEXT", ring.pollBoundaryIfReached())

        // Now consumer reads all 6 frames of Track 2
        val n2 = ring.readBlocking(dst, 8)
        assertEquals(6, n2)
        for (i in 0 until n2 * 2) assertEquals(0.25f, dst[i], 0.0f)
        assertEquals(0, ring.readBlocking(dst, 8))
    }

    @Test
    fun clearForSeekRemovesQueuedBoundaries() {
        val ring = DecodeRingBuffer(capacityFrames = 64)
        val t1 = FloatArray(10 * 2) { 1.0f }
        assertTrue(ring.writeBlocking(t1, 10))
        ring.markBoundary("STALE")
        ring.clearForSeek()

        assertNull(ring.pollBoundaryIfReached())
        assertEquals(0, ring.availableFrames())
    }
}
