package com.aurallis.core

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

enum class DsdPackingMode(val code: Int, val id: String, private val labelJa: String, private val labelEn: String) {
    AUTO(0, "AUTO", "自動 (DAC/Quirk)", "Auto (DAC/Quirk)"),
    DSD_U32_BE(1, "DSD_U32_BE", "DSD_U32_BE", "DSD_U32_BE"),
    DSD_U32_LE(2, "DSD_U32_LE", "DSD_U32_LE", "DSD_U32_LE"),
    DSD_U16_LE(3, "DSD_U16_LE", "DSD_U16_LE", "DSD_U16_LE");

    val label: String get() = tr(labelJa, labelEn)

    companion object {
        fun fromId(raw: String?): DsdPackingMode {
            if (raw.isNullOrBlank()) return AUTO
            return entries.firstOrNull { it.id.equals(raw.trim(), ignoreCase = true) } ?: AUTO
        }
    }
}

enum class DopAlignmentMode(val code: Int, val id: String, private val labelJa: String, private val labelEn: String) {
    AUTO(0, "AUTO", "自動", "Auto"),
    MSB(1, "MSB", "MSB 寄せ (32b)", "MSB-aligned (32b)"),
    LSB(2, "LSB", "LSB 寄せ (24-in-32)", "LSB-aligned (24-in-32)");

    val label: String get() = tr(labelJa, labelEn)

    companion object {
        fun fromId(raw: String?): DopAlignmentMode {
            if (raw.isNullOrBlank()) return AUTO
            return entries.firstOrNull { it.id.equals(raw.trim(), ignoreCase = true) } ?: AUTO
        }
    }
}

data class UsbManualOverride(
    val altSetting: Int = 0, // 0 = Auto, 1..8 = manual AltSetting number
    val dsdPacking: DsdPackingMode = DsdPackingMode.AUTO,
    val dopAlignment: DopAlignmentMode = DopAlignmentMode.AUTO,
    val maxSampleRateHz: Int = 0 // 0 = Auto (no cap), else e.g. 192000 / 384000 / 768000
) {
    val isDefault: Boolean
        get() = altSetting == 0 &&
            dsdPacking == DsdPackingMode.AUTO &&
            dopAlignment == DopAlignmentMode.AUTO &&
            maxSampleRateHz == 0

    fun toJson(): JSONObject = JSONObject()
        .put("alt", altSetting)
        .put("dsdPack", dsdPacking.id)
        .put("dopAlign", dopAlignment.id)
        .put("maxRate", maxSampleRateHz)

    fun summaryText(): String {
        if (isDefault) return tr("すべて自動", "All Auto")
        val parts = mutableListOf<String>()
        if (altSetting > 0) parts.add("Alt=$altSetting")
        if (dsdPacking != DsdPackingMode.AUTO) parts.add("DSD=${dsdPacking.id}")
        if (dopAlignment != DopAlignmentMode.AUTO) parts.add("DoP=${dopAlignment.id}")
        if (maxSampleRateHz > 0) parts.add("Max=${maxSampleRateHz / 1000}kHz")
        return parts.joinToString(" • ")
    }

    companion object {
        fun fromJson(o: JSONObject?): UsbManualOverride {
            if (o == null) return UsbManualOverride()
            return UsbManualOverride(
                altSetting = o.optInt("alt", 0).coerceIn(0, 16),
                dsdPacking = DsdPackingMode.fromId(o.optString("dsdPack", "AUTO")),
                dopAlignment = DopAlignmentMode.fromId(o.optString("dopAlign", "AUTO")),
                maxSampleRateHz = o.optInt("maxRate", 0).coerceIn(0, 768000)
            )
        }
    }
}

data class UsbDacQuirk(
    val vid: Int,
    val pid: Int,
    val name: String,
    val dsdPacking: DsdPackingMode = DsdPackingMode.AUTO,
    val altSettingDsd: Int? = null,
    val dopAlignment: DopAlignmentMode = DopAlignmentMode.AUTO,
    val dopMaxRateHz: Int? = null,
    val maxPcmRateHz: Int? = null,
    val notes: String = ""
) {
    val vidPidKey: String
        get() = formatVidPid(vid, pid)
}

data class UsbDacProfile(
    val vidPid: String,
    val name: String,
    val lastVolumeDb: Double,
    val outputMode: OutputMode = OutputMode.PCM,
    val targetRateMode: TargetRateMode = TargetRateMode.X4,
    val dsdBaseFamily: DsdBaseFamily = DsdBaseFamily.AUTO,
    val peqCurve: PeqCurve? = null,
    val peqEnabled: Boolean? = null,
    val usbOverride: UsbManualOverride = UsbManualOverride()
)

data class ResolvedUsbPolicy(
    val overrideAltSetting: Int,
    val dsdPacking: DsdPackingMode,
    val dopAlignment: DopAlignmentMode,
    val maxRateHz: Int,
    val matchedQuirk: UsbDacQuirk?,
    val sourceSummary: String
)

fun formatVidPid(vendorId: Int, productId: Int): String =
    String.format("%04x:%04x", vendorId and 0xFFFF, productId and 0xFFFF)

/**
 * Loads ALSA-inspired USB DAC compatibility quirks from assets/usb_dac_quirks.json
 * and resolves effective USB negotiation policy with precedence:
 *   Manual Override -> Quirk Table -> Auto Descriptor Detection.
 */
object UsbDacQuirksRepository {
    private const val ASSET_NAME = "usb_dac_quirks.json"
    @Volatile private var cachedQuirks: Map<String, UsbDacQuirk>? = null

    fun loadFromContext(context: Context): Map<String, UsbDacQuirk> {
        cachedQuirks?.let { return it }
        val loaded = try {
            context.assets.open(ASSET_NAME).bufferedReader(Charsets.UTF_8).use { parseJson(it.readText()) }
        } catch (t: Throwable) {
            DiagnosticLogger.log("USB", "Failed to load $ASSET_NAME: ${t.message}")
            emptyMap()
        }
        cachedQuirks = loaded
        return loaded
    }

    fun parseJson(raw: String): Map<String, UsbDacQuirk> {
        val result = LinkedHashMap<String, UsbDacQuirk>()
        val root = JSONObject(raw)
        val arr = root.optJSONArray("quirks") ?: JSONArray()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val vid = parseHexOrInt(o.optString("vid", "")) ?: continue
            val pid = parseHexOrInt(o.optString("pid", "")) ?: continue
            val altDsd = if (o.isNull("alt_setting_dsd")) null else o.optInt("alt_setting_dsd", 0).takeIf { it > 0 }
            val dopMax = if (o.isNull("dop_max_rate_hz")) null else o.optInt("dop_max_rate_hz", 0).takeIf { it > 0 }
            val pcmMax = if (o.isNull("max_pcm_rate_hz")) null else o.optInt("max_pcm_rate_hz", 0).takeIf { it > 0 }
            val quirk = UsbDacQuirk(
                vid = vid,
                pid = pid,
                name = o.optString("name", formatVidPid(vid, pid)),
                dsdPacking = DsdPackingMode.fromId(o.optString("dsd_packing", "AUTO")),
                altSettingDsd = altDsd,
                dopAlignment = DopAlignmentMode.fromId(o.optString("dop_alignment", "AUTO")),
                dopMaxRateHz = dopMax,
                maxPcmRateHz = pcmMax,
                notes = o.optString("notes", "")
            )
            result[quirk.vidPidKey] = quirk
        }
        return result
    }

    fun findQuirk(context: Context, vidPid: String?): UsbDacQuirk? {
        if (vidPid.isNullOrBlank()) return null
        return loadFromContext(context)[vidPid.lowercase()]
    }

    fun resolvePolicy(
        manual: UsbManualOverride,
        quirk: UsbDacQuirk?,
        wantNativeDsd: Boolean,
        wantDop: Boolean
    ): ResolvedUsbPolicy {
        val alt = when {
            manual.altSetting > 0 -> manual.altSetting
            wantNativeDsd && (quirk?.altSettingDsd ?: 0) > 0 -> quirk!!.altSettingDsd!!
            else -> 0
        }
        val packing = when {
            manual.dsdPacking != DsdPackingMode.AUTO -> manual.dsdPacking
            quirk != null && quirk.dsdPacking != DsdPackingMode.AUTO -> quirk.dsdPacking
            else -> DsdPackingMode.AUTO
        }
        val dopAlign = when {
            manual.dopAlignment != DopAlignmentMode.AUTO -> manual.dopAlignment
            quirk != null && quirk.dopAlignment != DopAlignmentMode.AUTO -> quirk.dopAlignment
            else -> DopAlignmentMode.AUTO
        }
        val maxRate = when {
            manual.maxSampleRateHz > 0 -> manual.maxSampleRateHz
            wantDop && (quirk?.dopMaxRateHz ?: 0) > 0 -> quirk!!.dopMaxRateHz!!
            !wantNativeDsd && !wantDop && (quirk?.maxPcmRateHz ?: 0) > 0 -> quirk!!.maxPcmRateHz!!
            else -> 0
        }
        val src = buildList {
            if (!manual.isDefault) add("Manual(${manual.summaryText()})")
            if (quirk != null) add("Quirk(${quirk.name})")
            if (isEmpty()) add("Auto(UAC2 Descriptor)")
        }.joinToString(" + ")

        return ResolvedUsbPolicy(
            overrideAltSetting = alt,
            dsdPacking = packing,
            dopAlignment = dopAlign,
            maxRateHz = maxRate,
            matchedQuirk = quirk,
            sourceSummary = src
        )
    }

    private fun parseHexOrInt(text: String): Int? {
        val s = text.trim().lowercase()
        if (s.isEmpty()) return null
        return try {
            if (s.startsWith("0x")) s.substring(2).toInt(16) else s.toInt(10)
        } catch (_: Throwable) {
            null
        }
    }
}

/**
 * Persists per-USB-DAC profiles keyed by VID:PID in SharedPreferences.
 */
class UsbDacProfileStore(private val prefs: SharedPreferences) {
    companion object {
        private const val KEY_PROFILES_JSON = "usb_dac_profiles_v1"
    }

    fun loadAll(): MutableMap<String, UsbDacProfile> {
        val raw = prefs.getString(KEY_PROFILES_JSON, null) ?: return LinkedHashMap()
        val result = LinkedHashMap<String, UsbDacProfile>()
        try {
            val root = JSONObject(raw)
            val keys = root.keys()
            while (keys.hasNext()) {
                val vidPid = keys.next().lowercase()
                val o = root.optJSONObject(vidPid) ?: continue
                val modeId = o.optInt("outputMode", OutputMode.PCM.id)
                val mode = OutputMode.entries.firstOrNull { it.id == modeId } ?: OutputMode.PCM
                val rateMult = o.optInt("targetRate", TargetRateMode.X4.mult)
                val rate = TargetRateMode.entries.firstOrNull { it.mult == rateMult } ?: TargetRateMode.X4
                val dsdFamCode = o.optInt("dsdFamily", DsdBaseFamily.AUTO.code)
                val dsdFam = DsdBaseFamily.entries.firstOrNull { it.code == dsdFamCode } ?: DsdBaseFamily.AUTO
                val peqObj = o.optJSONObject("peqCurve")
                val peqCurve = if (peqObj != null) runCatching { PeqCurve.fromJson(peqObj) }.getOrNull() else null
                val peqEnabled = if (o.has("peqEnabled") && !o.isNull("peqEnabled")) o.optBoolean("peqEnabled") else null
                result[vidPid] = UsbDacProfile(
                    vidPid = vidPid,
                    name = o.optString("name", vidPid),
                    lastVolumeDb = o.optDouble("lastVol", -40.0).coerceIn(-99.0, 0.0),
                    outputMode = mode,
                    targetRateMode = rate,
                    dsdBaseFamily = dsdFam,
                    peqCurve = peqCurve,
                    peqEnabled = peqEnabled,
                    usbOverride = UsbManualOverride.fromJson(o.optJSONObject("usbOverride"))
                )
            }
        } catch (_: Throwable) {}
        return result
    }

    fun saveAll(profiles: Map<String, UsbDacProfile>) {
        val root = JSONObject()
        for ((vidPid, p) in profiles) {
            val o = JSONObject()
                .put("name", p.name)
                .put("lastVol", p.lastVolumeDb)
                .put("outputMode", p.outputMode.id)
                .put("targetRate", p.targetRateMode.mult)
                .put("dsdFamily", p.dsdBaseFamily.code)
                .put("usbOverride", p.usbOverride.toJson())
            if (p.peqCurve != null) {
                o.put("peqCurve", p.peqCurve.toJson())
            }
            if (p.peqEnabled != null) {
                o.put("peqEnabled", p.peqEnabled)
            }
            root.put(vidPid.lowercase(), o)
        }
        prefs.edit().putString(KEY_PROFILES_JSON, root.toString()).apply()
    }

    fun get(vidPid: String): UsbDacProfile? = loadAll()[vidPid.lowercase()]

    fun upsert(profile: UsbDacProfile) {
        val all = loadAll()
        all[profile.vidPid.lowercase()] = profile
        saveAll(all)
    }
}
