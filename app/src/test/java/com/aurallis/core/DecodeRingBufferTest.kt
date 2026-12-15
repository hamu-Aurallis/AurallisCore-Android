package com.aurallis.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class DecodeRingBufferTest {

    @Test
    fun wraparoundPreservesExactStereoSamples() {
        val ring = DecodeRingBuffer(capacityFrames = 16)
        val totalFrames = 100
        val out = FloatArray(totalFrames * 2)
        val producer = Thread {
            val chunk = FloatArray(7 * 2)
            var idx = 0
            while (idx < totalFrames) {
                val n = minOf(7, totalFrames - idx)
                for (i in 0 until n) {
                    val v = (idx + i).toFloat()
                    chunk[i * 2] = v
                    chunk[i * 2 + 1] = -v
                }
                assertTrue(ring.writeBlocking(chunk, n))
                idx += n
            }
            ring.markEof()
        }
        producer.start()

        val tmp = FloatArray(5 * 2)
        var readTotal = 0
        while (true) {
            val got = ring.readBlocking(tmp, 5)
            if (got <= 0) break
            System.arraycopy(tmp, 0, out, readTotal * 2, got * 2)
            readTotal += got
        }
        producer.join(2000)

        assertEquals(totalFrames, readTotal)
        for (i in 0 until totalFrames) {
            assertEquals(i.toFloat(), out[i * 2], 0f)
            assertEquals(-i.toFloat(), out[i * 2 + 1], 0f)
        }
    }

    @Test
    fun clearForSeekResetsBufferAndEof() {
        val ring = DecodeRingBuffer(capacityFrames = 32)
        val data = FloatArray(10 * 2) { it.toFloat() }
        assertTrue(ring.writeBlocking(data, 10))
        ring.markEof()
        assertEquals(10, ring.availableFrames())

        ring.clearForSeek()
        assertEquals(0, ring.availableFrames())

        val after = FloatArray(4 * 2) { (100 + it).toFloat() }
        assertTrue(ring.writeBlocking(after, 4))
        ring.markEof()

        val dst = FloatArray(8 * 2)
        val got = ring.readBlocking(dst, 8)
        assertEquals(4, got)
        assertEquals(100f, dst[0], 0f)
        assertEquals(0, ring.readBlocking(dst, 8))
    }

    @Test
    fun readNonBlockingReturnsAvailableWithoutStalling() {
        val ring = DecodeRingBuffer(capacityFrames = 16)
        val dst = FloatArray(8 * 2)
        assertEquals(0, ring.readNonBlocking(dst, 8))

        val src = FloatArray(3 * 2) { (it + 1).toFloat() }
        assertTrue(ring.writeBlocking(src, 3))
        assertEquals(3, ring.readNonBlocking(dst, 8))
        assertEquals(1f, dst[0], 0f)
        assertEquals(6f, dst[5], 0f)
        assertEquals(0, ring.readNonBlocking(dst, 8))
    }

    @Test
    fun markErrorPropagatesToConsumer() {
        val ring = DecodeRingBuffer(capacityFrames = 16)
        ring.markError(IllegalStateException("decode boom"))
        try {
            ring.readBlocking(FloatArray(8), 4)
            fail("Expected exception")
        } catch (e: IllegalStateException) {
            assertEquals("decode boom", e.message)
        }
    }
}
