package com.aurallis.core

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

// The master bypass and other DSP controls are independent of the saved EQ curve.
internal data class PeqCurve(val preampDb: Double, val bands: List<PeqBandState>) {
    fun applyTo(pre: PreDspSettings) = pre.copy(
        peqEnabled = true, peqPreampDb = preampDb, bands = bands
    )

    // Same keys as the live pre-DSP settings, including disabled bands.
    fun toJson() = JSONObject()
        .put("peqPreampDb", preampDb)
        .put("bands", JSONArray().apply {
            for (b in bands) {
                put(JSONObject()
                    .put("en", b.enabled)
                    .put("ty", b.type)
                    .put("hz", b.freqHz)
                    .put("db", b.gainDb)
                    .put("q", b.q))
            }
        })

    companion object {
        fun fromJson(o: JSONObject): PeqCurve {
            val defaults = PreDspSettings.defaultPeqBands()
            val arr = o.optJSONArray("bands")
            val bands = if (arr == null || arr.length() != defaults.size) defaults else {
                defaults.mapIndexed { i, d ->
                    val b = arr.optJSONObject(i) ?: return@mapIndexed d
                    PeqBandState(
                        enabled = b.optBoolean("en", d.enabled),
                        type = b.optInt("ty", d.type).coerceIn(0, 4),
                        freqHz = b.optDouble("hz", d.freqHz).coerceIn(10.0, 24000.0),
                        gainDb = b.optDouble("db", d.gainDb).coerceIn(-24.0, 24.0),
                        q = b.optDouble("q", d.q).coerceIn(0.1, 20.0)
                    )
                }
            }
            return PeqCurve(o.optDouble("peqPreampDb", 0.0).coerceIn(-24.0, 12.0), bands)
        }
    }
}

internal data class PeqPreset(val name: String, val curve: PeqCurve)

internal data class QuickEqPreset(
    val name: String,
    val description: String,
    val curve: PeqCurve
)

private fun quickPreset(name: String, description: String, vararg gains: Double): QuickEqPreset {
    val bands = PreDspSettings.defaultPeqBands().mapIndexed { index, band ->
        band.copy(gainDb = gains.getOrElse(index) { 0.0 })
    }
    return QuickEqPreset(
        name = name,
        description = description,
        curve = PeqCurve(PeqMath.computeAutoPreampDb(bands), bands)
    )
}

/**
 * Audiophile-calibrated Quick EQ presets for Aurallis Core.
 * Gains align to the 10 active default bands:
 *   32 (LS) / 63 / 125 / 250 / 500 / 1k / 2k / 4k / 8k / 12k (HS) Hz
 * Tuned accounting for adjacent Q=1.0 / Butterworth shelf overlap so the summed
 * transfer function remains smooth, phase-coherent, and free of muddy boom or sibilant glare.
 */
internal val quickPresets: List<QuickEqPreset> = listOf(
    quickPreset(
        name = "Harman ライク",
        description = "自然で高解像な現代リファレンス特性",
        /* 32..12k */ 2.0,  1.0,  0.0, -0.5,  0.0,  0.0,  0.5,  0.5,  0.0,  0.5
    ),
    quickPreset(
        name = "POPS",
        description = "艶やかなボーカルと軽快なリズムのバランス",
        /* 32..12k */ 1.0,  1.0,  0.0, -0.5, -0.5,  0.5,  1.0,  0.5,  0.5,  1.0
    ),
    quickPreset(
        name = "ロック",
        description = "タイトなアタックとギターのキレ・押し出し感",
        /* 32..12k */ 0.5,  1.5,  0.5, -0.5, -1.0,  0.0,  1.0,  1.0,  0.5,  0.5
    ),
    quickPreset(
        name = "ボーカル",
        description = "声の透明感と定位を引き出す中域フォーカス",
        /* 32..12k */ 0.0, -0.5, -0.5, -0.5,  0.5,  1.0,  1.5,  0.5, -0.5,  0.5
    ),
    quickPreset(
        name = "ジャズ",
        description = "ウッドベースの質感とシンバルの生々しい余韻",
        /* 32..12k */ 0.5,  1.0,  1.0,  0.0,  0.5,  0.5,  0.0, -0.5,  0.5,  1.0
    ),
    quickPreset(
        name = "クラシック",
        description = "ホールの奥行きと広大なレンジ・弦の艶",
        /* 32..12k */ 1.5,  0.5,  0.0,  0.0,  0.0,  0.0,  0.5,  0.0,  0.5,  1.5
    ),
    quickPreset(
        name = "アコースティック",
        description = "生楽器の繊細な響きとクリアな分離感",
        /* 32..12k */ 0.0,  0.5,  0.0, -0.5,  0.5,  0.5,  0.5,  1.0,  0.5,  1.0
    ),
    quickPreset(
        name = "EDM / エレクトロ",
        description = "キレのあるサブベースと鮮烈なシンセ空間",
        /* 32..12k */ 2.5,  1.5,  0.0, -1.0, -0.5,  0.0,  0.5,  0.5,  1.0,  1.5
    ),
    quickPreset(
        name = "ディープベース",
        description = "解像度を損なわない上品な低域補強",
        /* 32..12k */ 3.0,  1.5,  0.5, -0.5,  0.0,  0.0,  0.0,  0.0,  0.0,  0.5
    ),
    quickPreset(
        name = "ハイレゾ・エアリー",
        description = "透明感・見通し・空間の広がりを重視",
        /* 32..12k */ 0.0,  0.0, -0.5, -0.5,  0.0,  0.0,  0.5,  0.5,  1.0,  2.0
    ),
    quickPreset(
        name = "リラックス",
        description = "刺さりを抑えた暖色系・長時間リスニング向け",
        /* 32..12k */ 1.0,  0.5,  0.5,  0.0,  0.0,  0.0, -0.5, -1.5, -1.5, -1.0
    ),
    quickPreset(
        name = "小音量リスニング",
        description = "深夜・小音量でも厚みと鮮明さを維持",
        /* 32..12k */ 2.0,  1.5,  0.5,  0.0, -0.5,  0.0,  0.0,  0.5,  1.0,  1.5
    )
)

internal class PeqPresetStore(private val prefs: SharedPreferences) {
    companion object {
        const val SLOT_COUNT = 10
    }

    private fun key(index: Int): String {
        require(index in 0 until SLOT_COUNT)
        return "peq_preset_v1_$index"
    }

    fun load(): List<PeqPreset?> = List(SLOT_COUNT) { index ->
        val raw = prefs.getString(key(index), null) ?: return@List null
        runCatching {
            val o = JSONObject(raw)
            val name = o.getString("name")
            require(name.isNotBlank() && o.getJSONArray("bands").length() == PreDspSettings.defaultPeqBands().size)
            PeqPreset(name, PeqCurve.fromJson(o))
        }.getOrNull()
    }

    fun save(index: Int, preset: PeqPreset?) {
        val raw = preset?.curve?.toJson()?.put("name", preset.name)?.toString()
        prefs.edit().putString(key(index), raw).apply()
    }
}
