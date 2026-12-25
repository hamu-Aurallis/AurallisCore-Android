package com.aurallis.core

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.min

/**
 * Bounded stereo float32 ring buffer decoupling blocking file/SAF/SMB/HTTP decoding
 * from the real-time DSP + USB write loop (~500 ms buffer).
 */
class DecodeRingBuffer(val capacityFrames: Int) {
    private val buf = FloatArray(capacityFrames * 2)
    private val lock = ReentrantLock()
    private val notEmpty = lock.newCondition()
    private val notFull = lock.newCondition()

    private var readPos = 0 // stereo frame index [0, capacityFrames)
    private var writePos = 0
    private var count = 0
    private var totalWrittenFrames = 0L
    private var totalReadFrames = 0L
    private val boundaries = ArrayDeque<Pair<Long, Any>>()
    private var eof = false
    private var closed = false
    private var error: Throwable? = null

    fun availableFrames(): Int = lock.withLock { count }

    fun fillMs(sampleRate: Int): Int {
        if (sampleRate <= 0) return 0
        return ((availableFrames().toLong() * 1000L) / sampleRate.toLong()).toInt()
    }

    /**
     * Records a sample-exact gapless track boundary at the current write position.
     * [readBlocking] will never return samples spanning past this boundary in a single read,
     * and [pollBoundaryIfReached] pops [payload] at exact sample 0 of the next track.
     */
    fun markBoundary(payload: Any) {
        lock.withLock {
            boundaries.addLast(totalWrittenFrames to payload)
            notEmpty.signalAll()
        }
    }

    /**
     * Pops and returns the next gapless boundary payload once the consumer has read all frames
     * preceding it, or null if not yet reached.
     */
    fun pollBoundaryIfReached(): Any? = lock.withLock {
        val first = boundaries.firstOrNull() ?: return null
        if (totalReadFrames >= first.first) {
            boundaries.removeFirst().second
        } else {
            null
        }
    }

    /**
     * Producer pushes [frames] interleaved stereo floats from [src].
     * Returns false if closed/aborted before all frames were written.
     */
    fun writeBlocking(src: FloatArray, frames: Int, shouldAbort: () -> Boolean = { false }): Boolean {
        var srcFrameOff = 0
        var remaining = frames
        lock.withLock {
            while (remaining > 0) {
                if (closed || shouldAbort()) return false
                val free = capacityFrames - count
                if (free <= 0) {
                    try {
                        notFull.awaitNanos(5_000_000L) // 5 ms poll so abort/seek wakes promptly
                    } catch (_: InterruptedException) {
                        return false
                    }
                    continue
                }
                val take = min(free, remaining)
                val first = min(take, capacityFrames - writePos)
                System.arraycopy(src, srcFrameOff * 2, buf, writePos * 2, first * 2)
                if (take > first) {
                    System.arraycopy(src, (srcFrameOff + first) * 2, buf, 0, (take - first) * 2)
                }
                writePos = (writePos + take) % capacityFrames
                count += take
                totalWrittenFrames += take.toLong()
                srcFrameOff += take
                remaining -= take
                notEmpty.signal()
            }
            return true
        }
    }

    /**
     * Consumer pops up to [maxFrames] interleaved stereo floats into [dst].
     * Never crosses a queued gapless track boundary in a single call.
     * Returns >0 frames read, 0 on reached boundary / clean EOF / abort / close,
     * or throws producer error if one occurred.
     */
    fun readBlocking(dst: FloatArray, maxFrames: Int, shouldAbort: () -> Boolean = { false }): Int {
        if (maxFrames <= 0) return 0
        lock.withLock {
            while (count == 0) {
                val nextBoundary = boundaries.firstOrNull()?.first
                if (nextBoundary != null && totalReadFrames >= nextBoundary) return 0
                error?.let { throw it }
                if (eof || closed || shouldAbort()) return 0
                try {
                    notEmpty.awaitNanos(5_000_000L) // 5 ms poll so pause/seek/stop stay responsive
                } catch (_: InterruptedException) {
                    return 0
                }
            }
            val nextBoundary = boundaries.firstOrNull()?.first
            val maxBeforeBoundary = if (nextBoundary != null) {
                val dist = nextBoundary - totalReadFrames
                if (dist <= 0L) return 0
                min(maxFrames.toLong(), dist).toInt()
            } else {
                maxFrames
            }
            val take = min(count, maxBeforeBoundary)
            val first = min(take, capacityFrames - readPos)
            System.arraycopy(buf, readPos * 2, dst, 0, first * 2)
            if (take > first) {
                System.arraycopy(buf, 0, dst, first * 2, (take - first) * 2)
            }
            readPos = (readPos + take) % capacityFrames
            count -= take
            totalReadFrames += take.toLong()
            notFull.signal()
            return take
        }
    }

    /**
     * Non-blocking read used during clean end-of-track / stop fade-out so playback never stalls waiting on decoder.
     */
    fun readNonBlocking(dst: FloatArray, maxFrames: Int): Int {
        if (maxFrames <= 0) return 0
        lock.withLock {
            if (count == 0) return 0
            val take = min(count, maxFrames)
            val first = min(take, capacityFrames - readPos)
            System.arraycopy(buf, readPos * 2, dst, 0, first * 2)
            if (take > first) {
                System.arraycopy(buf, 0, dst, first * 2, (take - first) * 2)
            }
            readPos = (readPos + take) % capacityFrames
            count -= take
            totalReadFrames += take.toLong()
            notFull.signal()
            return take
        }
    }

    /**
     * Clears buffered samples, pending gapless boundaries & EOF state (e.g. on seek)
     * and wakes both producer & consumer.
     */
    fun clearForSeek() {
        lock.withLock {
            readPos = 0
            writePos = 0
            count = 0
            totalWrittenFrames = 0L
            totalReadFrames = 0L
            boundaries.clear()
            eof = false
            notFull.signalAll()
            notEmpty.signalAll()
        }
    }

    fun markEof() {
        lock.withLock {
            eof = true
            notEmpty.signalAll()
        }
    }

    fun markError(t: Throwable) {
        lock.withLock {
            if (error == null) error = t
            eof = true
            notEmpty.signalAll()
            notFull.signalAll()
        }
    }

    fun close() {
        lock.withLock {
            closed = true
            notEmpty.signalAll()
            notFull.signalAll()
        }
    }
}
