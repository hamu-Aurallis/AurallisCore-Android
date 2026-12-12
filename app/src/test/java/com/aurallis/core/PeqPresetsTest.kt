package com.aurallis.core

import android.content.SharedPreferences
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.mockito.ArgumentMatchers.*
import org.mockito.Mockito

class PeqPresetsTest {
    @Test fun loadsExistingPreDspJsonWithoutApplyingOtherControls() {
        val defaults = PreDspSettings.defaultPeqBands()
        val stored = JSONObject("""{"peqEnabled":false,"peqPreampDb":-3,"crossfeedLevel":8}""")
        val bands = org.json.JSONArray()
        repeat(11) { bands.put(JSONObject()) }
        bands.put(JSONObject("""{"en":true,"ty":2,"hz":14500,"db":2.5,"q":1.3}"""))
        val curve = PeqCurve.fromJson(stored.put("bands", bands))
        assertEquals(defaults.take(11), curve.bands.take(11))
        assertEquals(PeqBandState(true, 2, 14500.0, 2.5, 1.3), curve.bands.last())
        assertEquals(-3.0, curve.preampDb, 0.0)
        assertEquals(0, curve.applyTo(PreDspSettings()).crossfeedLevel)
    }

    @Test fun quickPresetsReplaceCustomBandsAndAreAudiophileCalibrated() {
        val pre = PreDspSettings(
            bands = List(12) { PeqBandState(freqHz = 577.0, gainDb = -6.0) },
            crossfeedLevel = 7, loudnessEnabled = true, balanceDb = -1.0
        )
        assertTrue("Expected expanded Quick EQ catalog (>= 10 presets)", quickPresets.size >= 10)
        assertEquals(quickPresets.size, quickPresets.map { it.name }.distinct().size)
        assertEquals(quickPresets.size, quickPresets.map { it.curve }.distinct().size)
        val freq = DoubleArray(2000) { 20.0 + it * 10.0 }
        val response = DoubleArray(freq.size)
        for (preset in quickPresets) {
            assertTrue(preset.description.isNotBlank())
            val curve = preset.curve
            val applied = curve.applyTo(pre)
            assertEquals(pre.copy(peqEnabled = true, peqPreampDb = curve.preampDb, bands = curve.bands), applied)
            assertEquals(PreDspSettings.defaultPeqBands(), applied.bands.map { it.copy(gainDb = 0.0) })
            assertEquals(PeqMath.computeAutoPreampDb(applied.bands), applied.peqPreampDb, 0.0)
            PeqMath.evaluateResponseDb(applied.bands, freq, response, null, -1)
            val maxPeak = response.max()
            val minDip = response.min()
            // Audiophile restraint: no bloated +5..+8 dB boom or harsh cuts
            assertTrue("${preset.name} peak too high: $maxPeak dB", maxPeak <= 4.5)
            assertTrue("${preset.name} dip too deep: $minDip dB", minDip >= -3.5)
            // Zero clipping after auto preamp compensation
            assertTrue("${preset.name} clips after preamp: ${maxPeak + applied.peqPreampDb}", maxPeak + applied.peqPreampDb <= 0.0)
        }
    }

    @Test fun allSlotsSurviveReloadAndCanBeChangedIndependently() {
        val data = mutableMapOf<String, String?>()
        val prefs = Mockito.mock(SharedPreferences::class.java)
        val editor = Mockito.mock(SharedPreferences.Editor::class.java)
        Mockito.`when`(prefs.edit()).thenReturn(editor)
        Mockito.`when`(prefs.getString(anyString(), isNull())).thenAnswer { data[it.getArgument<String>(0)] }
        Mockito.`when`(editor.putString(anyString(), nullable(String::class.java))).thenAnswer {
            data[it.getArgument<String>(0)] = it.getArgument<String?>(1)
            editor
        }
        val store = PeqPresetStore(prefs)
        assertEquals(List<PeqPreset?>(10) { null }, store.load())
        val expected = MutableList<PeqPreset?>(10) { slot ->
            val bands = List(12) { i ->
                PeqBandState(i % 2 == 0, i % 3, 32.0 + i * 500, (slot - i) * 0.5, 0.71 + i * 0.2)
            }
            PeqPreset("音楽「$slot」", PeqCurve(-slot * 0.5, bands))
        }
        expected.forEachIndexed { i, preset -> store.save(i, preset) }
        fun reload() = PeqPresetStore(prefs).load()
        assertEquals(expected, reload())

        expected[9] = expected[9]!!.copy(name = "ライブ")
        store.save(9, reload()[9]!!.copy(name = "ライブ"))
        assertEquals(expected, reload())

        expected[0] = expected[0]!!.copy(curve = quickPresets.first().curve)
        store.save(0, reload()[0]!!.copy(curve = quickPresets.first().curve))
        expected[4] = null
        store.save(4, null)
        assertEquals(expected, reload())
        assertThrows(IllegalArgumentException::class.java) { store.save(10, null) }
        assertThrows(IllegalArgumentException::class.java) { store.save(-1, null) }
    }
}
