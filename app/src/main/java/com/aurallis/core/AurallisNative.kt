package com.aurallis.core

object AurallisNative {
    init {
        System.loadLibrary("aurallis_android")
    }

    const val MODE_PCM = 0
    const val MODE_DOP_DSD64 = 1
    const val MODE_DOP_DSD128 = 2
    const val MODE_DOP_DSD256 = 3
    const val MODE_NATIVE_DSD64 = 4
    const val MODE_NATIVE_DSD128 = 5
    const val MODE_NATIVE_DSD256 = 6

    const val FMT_PCM_FLOAT = 0
    const val FMT_PCM_32BIT = 1
    const val FMT_PCM_24BIT_PACKED = 2
    const val FMT_PCM_16BIT = 3
    const val FMT_PCM_24_IN_32_LSB = 4
    const val FMT_DSD_U32_BE = 5
    const val FMT_DSD_U32_LE = 6
    const val FMT_DSD_U16_LE = 7
    const val FMT_FIIO_DSD_NATIVE = 8

    external fun nativeCreate(): Long
    external fun nativeDestroy(handle: Long)

    external fun nativeConfigure(
        handle: Long,
        inputRate: Int,
        outputMode: Int,
        pcmTargetRate: Int,
        dsdBaseFamily: Int,
        filterName: String,
        modulatorName: String,
        pcmShaperName: String,
        volumeDb: Double,
        muted: Boolean,
        safeHeadroom: Boolean
    ): Int

    external fun nativeSetVolume(handle: Long, volumeDb: Double, muted: Boolean)
    external fun nativeSetMaxVolume(handle: Long, maxVolumeDb: Double)
    external fun nativeFadeOut(handle: Long, durationSec: Double)
    external fun nativeFadeIn(handle: Long, durationSec: Double)

    external fun nativeSetAmp(
        handle: Long,
        enabled: Boolean,
        topology: String,
        drive: Double,
        iron: Double,
        harmonic: Double,
        voicing: Boolean
    )

    external fun nativeSetPreDsp(
        handle: Long,
        peqEnabled: Boolean,
        peqPreampDb: Double,
        bandEnabled: BooleanArray,
        bandTypes: IntArray,
        bandFreqs: DoubleArray,
        bandGains: DoubleArray,
        bandQs: DoubleArray,
        crossfeedMode: Int,
        crossfeedLevel: Int,
        loudnessEnabled: Boolean,
        loudnessBass: Double,
        loudnessTreble: Double,
        loudnessVolRef: Double,
        loudnessNormEnabled: Boolean,
        loudnessNormMode: Int,
        loudnessNormTargetLufs: Double,
        loudnessNormTrackGainDb: Double,
        nosComp: Boolean,
        balanceDb: Double,
        invertPolarity: Boolean
    )

    external fun nativeProcessFloat(
        handle: Long,
        inInterleaved: FloatArray,
        frameCount: Int,
        outBytes: ByteArray,
        outFormat: Int
    ): Int

    external fun nativeSetForeground(handle: Long, foreground: Boolean)
    external fun nativeGetWorkerTid(handle: Long): Int
    external fun nativeGetLoudnessNormGainDb(handle: Long): Double
    external fun nativeGetActiveShaperOrder(handle: Long): Int
    external fun nativeGetLastQoSStatus(): String

    external fun nativePollTelemetry(
        handle: Long,
        spec38: IntArray,
        stats4: DoubleArray
    ): Boolean

    // Native WAV / AIFF / DSF / FLAC reader via POSIX fd OR random-access SMB stream callback
    external fun nativeFileOpen(fd: Int, extLower: String): Long
    external fun nativeFileOpenStream(source: Any, totalSize: Long, extLower: String): Long
    external fun nativeFileGetInfo(fileHandle: Long): DoubleArray?
    external fun nativeFileReadFloat(fileHandle: Long, outInterleaved: FloatArray, maxFrames: Int): Int
    external fun nativeFileSeek(fileHandle: Long, seconds: Double)
    external fun nativeFileClose(fileHandle: Long)
    external fun nativeAnalyzeFileLoudness(fd: Int, extLower: String, budgetMs: Int): DoubleArray?
    external fun nativeAnalyzeStreamLoudness(source: Any, totalSize: Long, extLower: String, budgetMs: Int): DoubleArray?

    // Native NDK AAudio high-rate output & probe
    external fun nativeAAudioOpen(sampleRate: Int, formatCode: Int, exclusive: Boolean, deviceId: Int): Long
    external fun nativeAAudioWrite(streamHandle: Long, data: ByteArray, byteOffset: Int, byteCount: Int, bytesPerFrame: Int): Int
    external fun nativeAAudioPause(streamHandle: Long)
    external fun nativeAAudioResume(streamHandle: Long)
    external fun nativeAAudioFlush(streamHandle: Long)
    external fun nativeAAudioClose(streamHandle: Long)
    external fun nativeProbeAAudio(deviceId: Int): String

    // Native Direct UAC2 USB Audio Driver (usbfs)
    external fun nativeUsbProbe(usbfsFd: Int, rawDescriptors: ByteArray): String
    external fun nativeUsbOpen(
        usbfsFd: Int,
        rawDescriptors: ByteArray,
        requestedRate: Int,
        wantDop: Boolean,
        wantNativeDsd: Boolean,
        overrideAltSetting: Int,
        maxRateHz: Int,
        dsdPackingCode: Int,
        dopAlignmentCode: Int,
        outParams7: IntArray,
        outErr1: Array<String?>
    ): Long
    external fun nativeUsbWrite(usbHandle: Long, data: ByteArray, offset: Int, len: Int): Int
    external fun nativeUsbSetPaused(usbHandle: Long, paused: Boolean)
    external fun nativeUsbSetBackground(usbHandle: Long, background: Boolean)
    external fun nativeUsbAbortWrite(usbHandle: Long)
    external fun nativeUsbClearWriteAbort(usbHandle: Long)
    external fun nativeUsbDrainToSilence(usbHandle: Long, maxWaitMs: Int)
    external fun nativeUsbIsOpen(usbHandle: Long): Boolean
    external fun nativeUsbConsumeNeedFadeIn(usbHandle: Long): Boolean
    external fun nativeUsbFlush(usbHandle: Long)
    external fun nativeUsbGetIoTid(usbHandle: Long): Int
    external fun nativeUsbUnderruns(usbHandle: Long): Long
    external fun nativeUsbGetDiag(usbHandle: Long, out8: LongArray)
    external fun nativeUsbGetLastTelemetryHistory(): String
    external fun nativeUsbClose(usbHandle: Long, reattachKernel: Boolean)

    // ALSA /dev/snd probe (DAP internal DAC capability check)
    external fun nativeProbeAlsa(): String

    // Android system property reader via NDK __system_property_get (no hidden API restrictions)
    external fun nativeGetSystemProperty(key: String): String

    // On-device FP64 ARM64 NEON DSP self-test
    external fun nativeSelfTest(): String
}
