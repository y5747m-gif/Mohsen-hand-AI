package com.handmotion.ai.data

import android.content.Context
import com.handmotion.ai.data.db.Converters
import com.handmotion.ai.data.db.GestureEntity
import com.handmotion.ai.data.db.GestureSampleEntity
import com.handmotion.ai.data.db.HandMotionDatabase
import com.handmotion.ai.ml.FeatureExtractor
import com.handmotion.ai.ml.GestureClassifier
import com.handmotion.ai.ml.GestureFeatures
import com.handmotion.ai.ml.SampleStats
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Single source of truth for the user's gesture library and the live classifier.
 *
 * Every mutation rebuilds the in-memory classifier so the recognition service always
 * uses the newest templates. Export/import produce a portable JSON document that keeps
 * the feature vectors, so a gesture can be moved between devices without re-recording.
 */
class GestureRepository(private val context: Context) {

    private val db = HandMotionDatabase.get(context)
    private val gestureDao = db.gestureDao()

    /** Current classifier, rebuilt whenever the library changes. */
    @Volatile private var classifier: GestureClassifier = GestureClassifier(emptyMap(), emptyMap())

    fun observeGestures(): Flow<List<GestureEntity>> = gestureDao.observeGestures()

    suspend fun getGesture(id: Long): GestureEntity? = gestureDao.getGesture(id)

    suspend fun getSamples(gestureId: Long): List<GestureSampleEntity> =
        gestureDao.getSamples(gestureId)

    suspend fun classifier(): GestureClassifier {
        if (classifierTemplateCount() == 0) rebuildClassifier()
        return classifier
    }

    private var cachedTemplateCount = 0
    private fun classifierTemplateCount() = cachedTemplateCount

    /** Rebuilds the classifier from all enabled gestures and their samples. */
    suspend fun rebuildClassifier() = withContext(Dispatchers.Default) {
        val gestures = gestureDao.getEnabledGestures()
        val templates = HashMap<Long, MutableList<GestureFeatures>>()
        val thresholds = HashMap<Long, Float>()
        var count = 0
        for (g in gestures) {
            thresholds[g.id] = g.confidenceThreshold
            val list = mutableListOf<GestureFeatures>()
            for (s in gestureDao.getSamples(g.id)) {
                val f = Converters().jsonToFeatures(s.featuresJson)
                if (f != null) { list.add(f); count++ }
            }
            if (list.isNotEmpty()) templates[g.id] = list
        }
        cachedTemplateCount = count
        classifier = GestureClassifier(templates, thresholds)
        classifier
    }

    /** Creates a gesture from recorded samples (Studio save step). */
    suspend fun saveGesture(
        name: String,
        samples: List<GestureFeatures>,
        stats: List<SampleStats>,
        actionType: String,
        actionPayload: String,
        confidenceThreshold: Float,
        color: Int
    ): Long = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        val gesture = GestureEntity(
            name = name,
            actionType = actionType,
            actionPayload = actionPayload,
            sampleCount = samples.size,
            confidenceThreshold = confidenceThreshold,
            createdAt = now,
            color = color
        )
        val rows = samples.mapIndexed { i, f ->
            val s = stats.getOrNull(i)
            GestureSampleEntity(
                gestureId = 0,
                featuresJson = Converters().featuresToJson(f),
                frameCount = s?.frameCount ?: FeatureExtractor.SEQUENCE_FRAMES,
                durationMs = s?.durationMs ?: 0,
                meanSpeed = s?.meanSpeed ?: 0f,
                maxSpeed = s?.maxSpeed ?: 0f,
                pathLength = s?.pathLength ?: 0f,
                displacement = s?.displacement ?: 0f,
                energy = f.energy
            )
        }
        val id = gestureDao.insertGestureWithSamples(gesture, rows)
        rebuildClassifier()
        id
    }

    /** Appends one recorded sample to an existing gesture (Studio "add sample"). */
    suspend fun addSample(gestureId: Long, features: GestureFeatures, stats: SampleStats?) {
        gestureDao.insertSample(
            GestureSampleEntity(
                gestureId = gestureId,
                featuresJson = Converters().featuresToJson(features),
                frameCount = stats?.frameCount ?: FeatureExtractor.SEQUENCE_FRAMES,
                durationMs = stats?.durationMs ?: 0,
                meanSpeed = stats?.meanSpeed ?: 0f,
                maxSpeed = stats?.maxSpeed ?: 0f,
                pathLength = stats?.pathLength ?: 0f,
                displacement = stats?.displacement ?: 0f,
                energy = features.energy
            )
        )
        gestureDao.updateSampleCount(gestureId, gestureDao.sampleCount(gestureId))
        rebuildClassifier()
    }

    suspend fun updateGesture(g: GestureEntity) {
        gestureDao.updateGesture(g.copy(updatedAt = System.currentTimeMillis()))
        rebuildClassifier()
    }

    suspend fun setEnabled(id: Long, enabled: Boolean) {
        gestureDao.setEnabled(id, enabled)
        rebuildClassifier()
    }

    suspend fun deleteGesture(g: GestureEntity) {
        gestureDao.deleteGesture(g)
        rebuildClassifier()
    }

    suspend fun duplicate(id: Long, newName: String): Long? {
        val newId = gestureDao.duplicate(id, newName)
        if (newId != null) rebuildClassifier()
        return newId
    }

    // ------------------------------------------------------------------ export

    /** Portable JSON for one gesture (features included), used by export/import. */
    suspend fun exportGesture(id: Long): String? = withContext(Dispatchers.IO) {
        val g = gestureDao.getGesture(id) ?: return@withContext null
        val o = JSONObject()
        o.put("format", "handmotion.gesture.v1")
        o.put("id", g.id)
        o.put("name", g.name)
        o.put("actionType", g.actionType)
        o.put("actionPayload", g.actionPayload)
        o.put("sampleCount", g.sampleCount)
        o.put("confidenceThreshold", g.confidenceThreshold.toDouble())
        o.put("createdAt", g.createdAt)
        o.put("color", g.color)
        val arr = JSONArray()
        for (s in gestureDao.getSamples(id)) {
            val so = JSONObject()
            so.put("features", JSONObject(s.featuresJson))
            so.put("frameCount", s.frameCount)
            so.put("durationMs", s.durationMs)
            so.put("meanSpeed", s.meanSpeed.toDouble())
            so.put("maxSpeed", s.maxSpeed.toDouble())
            so.put("pathLength", s.pathLength.toDouble())
            so.put("displacement", s.displacement.toDouble())
            so.put("energy", s.energy.toDouble())
            arr.put(so)
        }
        o.put("samples", arr)
        o.toString()
    }

    /** Imports a gesture from an export JSON document. Returns the new gesture id. */
    suspend fun importGesture(json: String): Long = withContext(Dispatchers.IO) {
        val o = JSONObject(json)
        require(o.optString("format") == "handmotion.gesture.v1") { "Unsupported gesture file" }
        val samplesJson = o.optJSONArray("samples") ?: JSONArray()
        val features = ArrayList<GestureFeatures>()
        for (i in 0 until samplesJson.length()) {
            val so = samplesJson.getJSONObject(i)
            val f = Converters().jsonToFeatures(so.optJSONObject("features")?.toString() ?: "")
            if (f != null) features.add(f)
        }
        val now = System.currentTimeMillis()
        val g = GestureEntity(
            name = o.optString("name", "Imported gesture"),
            actionType = o.optString("actionType", ""),
            actionPayload = o.optString("actionPayload", ""),
            sampleCount = features.size,
            confidenceThreshold = o.optDouble("confidenceThreshold", 0.85).toFloat(),
            createdAt = now,
            color = o.optInt("color", 0xFF4F8CFF.toInt())
        )
        val id = gestureDao.insertGestureWithSamples(
            g,
            features.mapIndexed { index, f ->
                val so = samplesJson.optJSONObject(index)
                GestureSampleEntity(
                    gestureId = 0,
                    featuresJson = Converters().featuresToJson(f),
                    frameCount = so?.optInt("frameCount", FeatureExtractor.SEQUENCE_FRAMES)
                        ?: FeatureExtractor.SEQUENCE_FRAMES,
                    durationMs = so?.optLong("durationMs", 0L) ?: 0L,
                    meanSpeed = so?.optDouble("meanSpeed", 0.0)?.toFloat() ?: 0f,
                    maxSpeed = so?.optDouble("maxSpeed", 0.0)?.toFloat() ?: 0f,
                    pathLength = so?.optDouble("pathLength", 0.0)?.toFloat() ?: 0f,
                    displacement = so?.optDouble("displacement", 0.0)?.toFloat() ?: 0f,
                    energy = f.energy
                )
            }
        )
        rebuildClassifier()
        id
    }

    suspend fun gestureCount(): Int = gestureDao.gestureCount()
}
