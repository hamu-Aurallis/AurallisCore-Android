package com.aurallis.core

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

// The master bypass and other DSP controls are independent of the saved EQ curve.
data class PeqCurve(val preampDb: Double, val bands: List<PeqBandState>) {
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
    val nameJa: String,
    val nameEn: String,
    val descriptionJa: String,
    val descriptionEn: String,
    val curve: PeqCurve
) {
    val name: String get() = tr(nameJa, nameEn)
    val description: String get() = tr(descriptionJa, descriptionEn)
}

private fun quickPreset(
    nameJa: String,
    nameEn: String,
    descriptionJa: String,
    descriptionEn: String,
    vararg gains: Double
): QuickEqPreset {
    val bands = PreDspSettings.defaultPeqBands().mapIndexed { index, band ->
        band.copy(gainDb = gains.getOrElse(index) { 0.0 })
    }
    return QuickEqPreset(
        nameJa = nameJa,
        nameEn = nameEn,
        descriptionJa = descriptionJa,
        descriptionEn = descriptionEn,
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
        nameJa = "Harman ライク",
        nameEn = "Harman-Like",
        descriptionJa = "自然で高解像な現代リファレンス特性",
        descriptionEn = "Natural, high-resolution modern reference target",
        /* 32..12k */ 2.0,  1.0,  0.0, -0.5,  0.0,  0.0,  0.5,  0.5,  0.0,  0.5
    ),
    quickPreset(
        nameJa = "POPS",
        nameEn = "Pop",
        descriptionJa = "艶やかなボーカルと軽快なリズムのバランス",
        descriptionEn = "Lush vocals balanced with lively rhythm",
        /* 32..12k */ 1.0,  1.0,  0.0, -0.5, -0.5,  0.5,  1.0,  0.5,  0.5,  1.0
    ),
    quickPreset(
        nameJa = "ロック",
        nameEn = "Rock",
        descriptionJa = "タイトなアタックとギターのキレ・押し出し感",
        descriptionEn = "Tight punch, crisp guitars, and forward presence",
        /* 32..12k */ 0.5,  1.5,  0.5, -0.5, -1.0,  0.0,  1.0,  1.0,  0.5,  0.5
    ),
    quickPreset(
        nameJa = "ボーカル",
        nameEn = "Vocal",
        descriptionJa = "声の透明感と定位を引き出す中域フォーカス",
        descriptionEn = "Midrange focus for vocal clarity and imaging",
        /* 32..12k */ 0.0, -0.5, -0.5, -0.5,  0.5,  1.0,  1.5,  0.5, -0.5,  0.5
    ),
    quickPreset(
        nameJa = "ジャズ",
        nameEn = "Jazz",
        descriptionJa = "ウッドベースの質感とシンバルの生々しい余韻",
        descriptionEn = "Rich upright bass texture and lifelike cymbal shimmer",
        /* 32..12k */ 0.5,  1.0,  1.0,  0.0,  0.5,  0.5,  0.0, -0.5,  0.5,  1.0
    ),
    quickPreset(
        nameJa = "クラシック",
        nameEn = "Classical",
        descriptionJa = "ホールの奥行きと広大なレンジ・弦の艶",
        descriptionEn = "Hall depth, wide dynamic range, and silky strings",
        /* 32..12k */ 1.5,  0.5,  0.0,  0.0,  0.0,  0.0,  0.5,  0.0,  0.5,  1.5
    ),
    quickPreset(
        nameJa = "アコースティック",
        nameEn = "Acoustic",
        descriptionJa = "生楽器の繊細な響きとクリアな分離感",
        descriptionEn = "Delicate acoustic timbre with clean separation",
        /* 32..12k */ 0.0,  0.5,  0.0, -0.5,  0.5,  0.5,  0.5,  1.0,  0.5,  1.0
    ),
    quickPreset(
        nameJa = "EDM / エレクトロ",
        nameEn = "EDM / Electronic",
        descriptionJa = "キレのあるサブベースと鮮烈なシンセ空間",
        descriptionEn = "Tight sub-bass and vivid electronic soundstage",
        /* 32..12k */ 2.5,  1.5,  0.0, -1.0, -0.5,  0.0,  0.5,  0.5,  1.0,  1.5
    ),
    quickPreset(
        nameJa = "ディープベース",
        nameEn = "Deep Bass",
        descriptionJa = "解像度を損なわない上品な低域補強",
        descriptionEn = "Refined low-end extension without losing clarity",
        /* 32..12k */ 3.0,  1.5,  0.5, -0.5,  0.0,  0.0,  0.0,  0.0,  0.0,  0.5
    ),
    quickPreset(
        nameJa = "ハイレゾ・エアリー",
        nameEn = "Hi-Res Airy",
        descriptionJa = "透明感・見通し・空間の広がりを重視",
        descriptionEn = "Open soundstage, transparency, and airy extension",
        /* 32..12k */ 0.0,  0.0, -0.5, -0.5,  0.0,  0.0,  0.5,  0.5,  1.0,  2.0
    ),
    quickPreset(
        nameJa = "リラックス",
        nameEn = "Relaxed",
        descriptionJa = "刺さりを抑えた暖色系・長時間リスニング向け",
        descriptionEn = "Warm, fatigue-free tuning for long sessions",
        /* 32..12k */ 1.0,  0.5,  0.5,  0.0,  0.0,  0.0, -0.5, -1.5, -1.5, -1.0
    ),
    quickPreset(
        nameJa = "小音量リスニング",
        nameEn = "Low-Volume Listening",
        descriptionJa = "深夜・小音量でも厚みと鮮明さを維持",
        descriptionEn = "Preserves body and clarity at late-night levels",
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
