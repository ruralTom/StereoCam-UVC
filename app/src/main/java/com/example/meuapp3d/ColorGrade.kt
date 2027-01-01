package com.example.meuapp3d

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/**
 * App-side color grade. The Novatek UVC camera exposes no processing unit at all, so
 * brightness/contrast/saturation/white-balance over USB are no-ops. Everything in here is
 * applied in the fragment shader, which means preview, photo captures and video recordings
 * all get the same look for free.
 *
 * Ranges:
 *   exposure     -2.0 .. 2.0   (stops, EV)
 *   contrast      0.0 .. 2.0   (1.0 = neutral)
 *   saturation    0.0 .. 2.0   (1.0 = neutral)
 *   vibrance     -1.0 .. 1.0   (protects already-saturated colors)
 *   temperature  -1.0 .. 1.0   (- cool / + warm)
 *   tint         -1.0 .. 1.0   (- magenta / + green)
 *   gamma         0.5 .. 2.0   (1.0 = neutral)
 *   highlights   -1.0 .. 1.0
 *   shadows      -1.0 .. 1.0
 *   grain         0.0 .. 1.0
 *   look          0 .. 7       (procedural looks, see LOOK_NAMES)
 */
data class ColorGrade(
    var exposure: Float = 0f,
    var contrast: Float = 1f,
    var saturation: Float = 1f,
    var vibrance: Float = 0f,
    var temperature: Float = 0f,
    var tint: Float = 0f,
    var gamma: Float = 1f,
    var highlights: Float = 0f,
    var shadows: Float = 0f,
    var grain: Float = 0f,
    var look: Int = LOOK_NEUTRAL
) {
    fun copyValues(): ColorGrade = copy()
    fun isNeutral(): Boolean =
        exposure == 0f && contrast == 1f && saturation == 1f && vibrance == 0f &&
            temperature == 0f && tint == 0f && gamma == 1f && highlights == 0f &&
            shadows == 0f && grain == 0f && look == LOOK_NEUTRAL

    fun toJson(): String = JSONObject().apply {
        put("exposure", exposure.toDouble())
        put("contrast", contrast.toDouble())
        put("saturation", saturation.toDouble())
        put("vibrance", vibrance.toDouble())
        put("temperature", temperature.toDouble())
        put("tint", tint.toDouble())
        put("gamma", gamma.toDouble())
        put("highlights", highlights.toDouble())
        put("shadows", shadows.toDouble())
        put("grain", grain.toDouble())
        put("look", look)
    }.toString()

    companion object {
        const val LOOK_NEUTRAL = 0
        const val LOOK_BLEACH = 1
        const val LOOK_TEAL_ORANGE = 2
        const val LOOK_NOIR = 3
        const val LOOK_SEPIA = 4
        const val LOOK_FADED = 5
        const val LOOK_COLD = 6
        const val LOOK_CYANOTYPE = 7

        val LOOK_NAMES = arrayOf(
            "Neutral", "Bleach Bypass", "Teal & Orange", "Noir",
            "Sepia", "Faded", "Cold", "Cyanotype"
        )

        fun fromJson(s: String?): ColorGrade {
            if (s.isNullOrBlank()) return ColorGrade()
            return try {
                val o = JSONObject(s)
                ColorGrade(
                    exposure = o.optDouble("exposure", 0.0).toFloat(),
                    contrast = o.optDouble("contrast", 1.0).toFloat(),
                    saturation = o.optDouble("saturation", 1.0).toFloat(),
                    vibrance = o.optDouble("vibrance", 0.0).toFloat(),
                    temperature = o.optDouble("temperature", 0.0).toFloat(),
                    tint = o.optDouble("tint", 0.0).toFloat(),
                    gamma = o.optDouble("gamma", 1.0).toFloat(),
                    highlights = o.optDouble("highlights", 0.0).toFloat(),
                    shadows = o.optDouble("shadows", 0.0).toFloat(),
                    grain = o.optDouble("grain", 0.0).toFloat(),
                    look = o.optInt("look", 0)
                )
            } catch (e: Exception) {
                ColorGrade()
            }
        }
    }
}

/** Named color presets, stored in SharedPreferences as JSON. */
object ColorPresets {
    private const val PREFS = "ColorPrefs"
    private const val KEY_GRADE = "grade"
    private const val KEY_PRESETS = "presets"
    private const val KEY_ACTIVE = "active_preset"

    private fun prefs(c: Context): SharedPreferences = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun saveGrade(c: Context, g: ColorGrade) {
        prefs(c).edit().putString(KEY_GRADE, g.toJson()).apply()
    }

    fun loadGrade(c: Context): ColorGrade = ColorGrade.fromJson(prefs(c).getString(KEY_GRADE, null))

    fun loadPresets(c: Context): MutableList<Pair<String, ColorGrade>> {
        val out = mutableListOf<Pair<String, ColorGrade>>()
        val raw = prefs(c).getString(KEY_PRESETS, null) ?: return out
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(o.optString("name") to ColorGrade.fromJson(o.optJSONObject("grade")?.toString()))
            }
        } catch (e: Exception) {
            // ignore corrupt JSON
        }
        return out
    }

    private fun writePresets(c: Context, list: List<Pair<String, ColorGrade>>) {
        val arr = JSONArray()
        list.forEach { (name, g) ->
            arr.put(JSONObject().apply {
                put("name", name)
                put("grade", JSONObject(g.toJson()))
            })
        }
        prefs(c).edit().putString(KEY_PRESETS, arr.toString()).apply()
    }

    fun savePreset(c: Context, name: String, g: ColorGrade) {
        val list = loadPresets(c)
        val idx = list.indexOfFirst { it.first == name }
        if (idx >= 0) list[idx] = name to g.copyValues() else list.add(name to g.copyValues())
        writePresets(c, list)
        prefs(c).edit().putString(KEY_ACTIVE, name).apply()
    }

    fun deletePreset(c: Context, name: String) {
        val list = loadPresets(c)
        list.removeAll { it.first == name }
        writePresets(c, list)
        if (prefs(c).getString(KEY_ACTIVE, null) == name) {
            prefs(c).edit().remove(KEY_ACTIVE).apply()
        }
    }

    fun activePreset(c: Context): String? = prefs(c).getString(KEY_ACTIVE, null)

    fun setActivePreset(c: Context, name: String?) {
        prefs(c).edit().apply {
            if (name == null) remove(KEY_ACTIVE) else putString(KEY_ACTIVE, name)
        }.apply()
    }
}
