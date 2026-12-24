package com.aurallis.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FiioDapSupportTest {

    @Test
    fun parseDetectsFiioAndroid12PlusWithDsd256AndPcm768() {
        val caps = FiioDapSupport.parse(
            rawConfig = "FiiODPA",
            rawDsdNativeFlag = "true",
            rawMaxDsd = "256",
            rawMaxPcm = "768000",
            sdkInt = 31 // Android 12
        )
        assertTrue(caps.isFiioPlayer)
        assertTrue(caps.dsdNativeSupported)
        assertEquals(256, caps.maxDsdRate)
        assertEquals(768000, caps.maxPcmSampleRate)
        assertEquals(254, caps.audioTrackDsdFormat)
        assertTrue(caps.supportsOutputMode(OutputMode.NATIVE_DSD64))
        assertTrue(caps.supportsOutputMode(OutputMode.NATIVE_DSD128))
        assertTrue(caps.supportsOutputMode(OutputMode.NATIVE_DSD256))
        assertFalse(caps.supportsOutputMode(OutputMode.DOP_DSD64))
        assertFalse(caps.supportsOutputMode(OutputMode.PCM))
    }

    @Test
    fun parseUsesFormat21BelowAndroid12AndEnforcesMaxDsdLimit() {
        val caps = FiioDapSupport.parse(
            rawConfig = "FiiODPA",
            rawDsdNativeFlag = "true",
            rawMaxDsd = "128",
            rawMaxPcm = "384000",
            sdkInt = 30 // Android 11
        )
        assertTrue(caps.isFiioPlayer)
        assertTrue(caps.dsdNativeSupported)
        assertEquals(128, caps.maxDsdRate)
        assertEquals(384000, caps.maxPcmSampleRate)
        assertEquals(21, caps.audioTrackDsdFormat)
        assertTrue(caps.supportsOutputMode(OutputMode.NATIVE_DSD64))
        assertTrue(caps.supportsOutputMode(OutputMode.NATIVE_DSD128))
        assertFalse(caps.supportsOutputMode(OutputMode.NATIVE_DSD256))
    }

    @Test
    fun parseRejectsNonFiioDeviceEvenIfOtherPropsPresent() {
        val caps = FiioDapSupport.parse(
            rawConfig = "",
            rawDsdNativeFlag = "true",
            rawMaxDsd = "256",
            rawMaxPcm = "768000",
            sdkInt = 35
        )
        assertFalse(caps.isFiioPlayer)
        assertFalse(caps.dsdNativeSupported)
        assertEquals(0, caps.maxDsdRate)
        assertEquals(0, caps.maxPcmSampleRate)
        assertFalse(caps.supportsOutputMode(OutputMode.NATIVE_DSD64))
    }

    @Test
    fun parseHandlesDsd512DeviceCleanlyWithinAppCap() {
        val caps = FiioDapSupport.parse(
            rawConfig = "FiiODPA",
            rawDsdNativeFlag = "true",
            rawMaxDsd = "512",
            rawMaxPcm = "768000",
            sdkInt = 34
        )
        assertTrue(caps.dsdNativeSupported)
        assertEquals(512, caps.maxDsdRate)
        assertEquals(256, caps.effectiveMaxAppDsdRate)
        assertTrue(caps.supportsOutputMode(OutputMode.NATIVE_DSD256))
    }

    @Test
    fun sampleRateMappingMatchesFiioSpecificationTable() {
        assertEquals(88200, FiioDapSupport.audioTrackSampleRateForDsd(64))
        assertEquals(176400, FiioDapSupport.audioTrackSampleRateForDsd(128))
        assertEquals(352800, FiioDapSupport.audioTrackSampleRateForDsd(256))
        assertEquals(705600, FiioDapSupport.audioTrackSampleRateForDsd(512))
        assertNull(FiioDapSupport.audioTrackSampleRateForDsd(32))
    }

    @Test
    fun byteOrderTransformMatchesFiioReferenceCodeExactly() {
        // Input: [L0, L1, L2, L3, R0, R1, R2, R3]
        val pDsd = byteArrayOf(0x10, 0x11, 0x12, 0x13, 0x20, 0x21, 0x22, 0x23)
        val pDsdOutput = ByteArray(8)
        FiioDapSupport.convertDsdU32BeToFiioNative(pDsd, pDsdOutput, 1)

        // FiiO spec p.2-3:
        // [0]=pDsd[1], [1]=pDsd[0], [2]=pDsd[5], [3]=pDsd[4],
        // [4]=pDsd[3], [5]=pDsd[2], [6]=pDsd[7], [7]=pDsd[6]
        val expected = byteArrayOf(0x11, 0x10, 0x21, 0x20, 0x13, 0x12, 0x23, 0x22)
        assertArrayEquals(expected, pDsdOutput)

        // Verify C++ packing formula equivalence (reverseBits + quad packing):
        // Simulate dsd_pending[0..3] with LSB-first bytes whose bit-reversal equals L0..L3 / R0..R3
        fun rev(b: Byte): Byte {
            var v = b.toInt() and 0xFF
            v = ((v and 0x55) shl 1) or ((v and 0xAA) ushr 1)
            v = ((v and 0x33) shl 2) or ((v and 0xCC) ushr 2)
            v = ((v shl 4) or (v ushr 4)) and 0xFF
            return v.toByte()
        }
        val pendL = byteArrayOf(rev(0x10), rev(0x11), rev(0x12), rev(0x13))
        val pendR = byteArrayOf(rev(0x20), rev(0x21), rev(0x22), rev(0x23))
        val cppPacked = byteArrayOf(
            rev(pendL[1]), rev(pendL[0]),
            rev(pendR[1]), rev(pendR[0]),
            rev(pendL[3]), rev(pendL[2]),
            rev(pendR[3]), rev(pendR[2])
        )
        assertArrayEquals(expected, cppPacked)
    }
}
