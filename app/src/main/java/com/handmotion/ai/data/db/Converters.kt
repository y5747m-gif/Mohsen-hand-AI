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
            val pose = o.getJSONArray("pose").toFloatArray()
            val motion = o.getJSONArray("motion").toFloatArray()
            val global = o.getJSONArray("global").toFloatArray()
            // Reject samples that do not match this version's feature layout (corrupt
            // file, or an export from a different release) instead of feeding
            // mismatched vectors to the classifier.
            if (!PoseLayout.matches(pose, motion, global)) return null
            GestureFeatures(
                pose = pose,
                motion = motion,
                global = global,
                energy = o.optDouble("energy", 0.0).toFloat()
            )
        } catch (e: Exception) {
            null
        }
    }

    /** Expected sizes of the three feature channels for the current algorithm. */
    private object PoseLayout {
        private const val SEQUENCE_FRAMES = 32
        private const val POSE_DIMS = 64
        private const val VELOCITY_DIMS = 3
        private const val TRAJECTORY_DIMS = 2
        private const val GLOBAL_DIMS = 7

        fun matches(pose: FloatArray, motion: FloatArray, global: FloatArray): Boolean =
            pose.size == POSE_DIMS * SEQUENCE_FRAMES &&
                motion.size == (VELOCITY_DIMS + TRAJECTORY_DIMS) * SEQUENCE_FRAMES &&
                global.size == GLOBAL_DIMS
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
