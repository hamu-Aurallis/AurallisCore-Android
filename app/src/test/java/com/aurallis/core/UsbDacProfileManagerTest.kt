package com.aurallis.core

import android.content.SharedPreferences
import org.junit.Assert.*
import org.junit.Test
import org.mockito.ArgumentMatchers.*
import org.mockito.Mockito

class UsbDacProfileManagerTest {

    @Test fun parsesQuirksJsonAndResolvesPrecedence() {
        val sampleJson = """
            {
              "schema_version": 1,
              "quirks": [
                {
                  "vid": "0x0403",
                  "pid": "0x6015",
                  "name": "Questyle M15",
                  "dsd_packing": "DSD_U32_BE",
                  "alt_setting_dsd": 4,
                  "dop_alignment": "AUTO",
                  "dop_max_rate_hz": 384000,
                  "max_pcm_rate_hz": 384000,
                  "notes": "Test note"
                }
              ]
            }
        """.trimIndent()
        val map = UsbDacQuirksRepository.parseJson(sampleJson)
        val q = map["0403:6015"]
        assertNotNull(q)
        assertEquals("Questyle M15", q!!.name)
        assertEquals(DsdPackingMode.DSD_U32_BE, q.dsdPacking)
        assertEquals(4, q.altSettingDsd)
        assertEquals(384000, q.dopMaxRateHz)

        // 1. Quirk applies when manual override is default
        val fromQuirk = UsbDacQuirksRepository.resolvePolicy(
            manual = UsbManualOverride(),
            quirk = q,
            wantNativeDsd = true,
            wantDop = false
        )
        assertEquals(4, fromQuirk.overrideAltSetting)
        assertEquals(DsdPackingMode.DSD_U32_BE, fromQuirk.dsdPacking)

        // 2. Manual override takes precedence over Quirk
        val fromManual = UsbDacQuirksRepository.resolvePolicy(
            manual = UsbManualOverride(
                altSetting = 2,
                dsdPacking = DsdPackingMode.DSD_U32_LE,
                dopAlignment = DopAlignmentMode.LSB,
                maxSampleRateHz = 192000
            ),
            quirk = q,
            wantNativeDsd = true,
            wantDop = false
        )
        assertEquals(2, fromManual.overrideAltSetting)
        assertEquals(DsdPackingMode.DSD_U32_LE, fromManual.dsdPacking)
        assertEquals(DopAlignmentMode.LSB, fromManual.dopAlignment)
        assertEquals(192000, fromManual.maxRateHz)
    }

    @Test fun persistsAndRestoresPerDacProfilesWithOverridesAndPeq() {
        val data = mutableMapOf<String, String?>()
        val prefs = Mockito.mock(SharedPreferences::class.java)
        val editor = Mockito.mock(SharedPreferences.Editor::class.java)
        Mockito.`when`(prefs.edit()).thenReturn(editor)
        Mockito.`when`(prefs.getString(anyString(), isNull())).thenAnswer { data[it.getArgument<String>(0)] }
        Mockito.`when`(editor.putString(anyString(), nullable(String::class.java))).thenAnswer {
            data[it.getArgument<String>(0)] = it.getArgument<String?>(1)
            editor
        }

        val store = UsbDacProfileStore(prefs)
        assertNull(store.get("2a35:0011"))

        val curve = quickPresets.first().curve
        val profile = UsbDacProfile(
            vidPid = "2a35:0011",
            name = "RME ADI-2 DAC",
            lastVolumeDb = -40.0,
            outputMode = OutputMode.DOP_DSD256,
            targetRateMode = TargetRateMode.X16,
            peqCurve = curve,
            peqEnabled = true,
            usbOverride = UsbManualOverride(
                altSetting = 3,
                dsdPacking = DsdPackingMode.DSD_U32_BE,
                dopAlignment = DopAlignmentMode.MSB,
                maxSampleRateHz = 768000
            )
        )
        store.upsert(profile)

        val reloaded = UsbDacProfileStore(prefs).get("2A35:0011")
        assertNotNull(reloaded)
        assertEquals(profile, reloaded)
    }
}
