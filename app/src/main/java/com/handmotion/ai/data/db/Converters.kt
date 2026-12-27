package com.handmotion.ai.data.db

import androidx.room.TypeConverter
import com.handmotion.ai.ml.GestureFeatures
import org.json.JSONArray
import org.json.JSONObject

/** Room converters: feature vectors <-> JSON, and simple primitives. */
class Converters {

    @TypeConverter
    fun featuresToJson(f: GestureFeatures): String {
        val o = JSONObject()
        o.put("pose", JSONArray(f.pose.toList()))
        o.put("motion", JSONArray(f.motion.toList()))
        o.put("global", JSONArray(f.global.toList()))
        o.put("energy", f.energy.toDouble())
        return o.toString()
    }

    @TypeConverter
    fun jsonToFeatures(json: String?): GestureFeatures? {
        if (json.isNullOrBlank()) return null
        return try {
            val o = JSONObject(json)
            GestureFeatures(
                pose = o.getJSONArray("pose").toFloatArray(),
                motion = o.getJSONArray("motion").toFloatArray(),
                global = o.getJSONArray("global").toFloatArray(),
                energy = o.optDouble("energy", 0.0).toFloat()
            )
        } catch (e: Exception) {
            null
        }
    }

    @TypeConverter
    fun floatArrayToJson(v: FloatArray): String = JSONArray(v.toList()).toString()

    @TypeConverter
    fun jsonToFloatArray(json: String?): FloatArray =
        try { JSONArray(json).toFloatArray() } catch (e: Exception) { FloatArray(0) }

    @TypeConverter
    fun boolToInt(v: Boolean): Int = if (v) 1 else 0

    @TypeConverter
    fun intToBool(v: Int): Boolean = v != 0

    private fun JSONArray.toFloatArray(): FloatArray {
        val a = FloatArray(length())
        for (i in 0 until length()) a[i] = getDouble(i).toFloat()
        return a
    }
}
