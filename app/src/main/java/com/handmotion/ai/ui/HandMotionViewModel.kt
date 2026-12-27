package com.handmotion.ai.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.handmotion.ai.HandMotionApp
import com.handmotion.ai.actions.ActionType
import com.handmotion.ai.data.GestureRepository
import com.handmotion.ai.data.SequenceRepository
import com.handmotion.ai.data.SettingsRepository
import com.handmotion.ai.data.db.GestureEntity
import com.handmotion.ai.data.db.GestureSequenceEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Shared view-model for the whole app: owns the repositories, exposes the library as
 * flows, and performs the mutations that every screen needs (save / duplicate / delete /
 * export / import / sequence CRUD / settings).
 */
class HandMotionViewModel(app: Application) : AndroidViewModel(app) {

    private val handApp = app as HandMotionApp
    val gestures = handApp.gestureRepository
    val sequences = SequenceRepository(app)
    val settings = SettingsRepository(app)

    /** Gesture id -> name, cached for sequence editors and the Testing Lab. */
    val gestureNames = MutableStateFlow<Map<Long, String>>(emptyMap())
    val allGestures = MutableStateFlow<List<GestureEntity>>(emptyList())

    init {
        viewModelScope.launch {
            gestures.observeGestures().collect { list ->
                allGestures.value = list
                gestureNames.value = list.associate { it.id to it.name }
            }
        }
    }

    fun createGesture(
        name: String,
        sampleFeatures: List<com.handmotion.ai.ml.GestureFeatures>,
        stats: List<com.handmotion.ai.ml.SampleStats>,
        actionType: String,
        actionPayload: String,
        threshold: Float,
        onDone: (Long) -> Unit
    ) = viewModelScope.launch {
        val id = gestures.saveGesture(
            name = name,
            samples = sampleFeatures,
            stats = stats,
            actionType = actionType,
            actionPayload = actionPayload,
            confidenceThreshold = threshold,
            color = 0xFFFFFFFF.toInt()
        )
        onDone(id)
    }

    /** Appends samples to an existing gesture (Studio edit mode). */
    fun appendSamples(
        gestureId: Long,
        features: List<com.handmotion.ai.ml.GestureFeatures>,
        stats: List<com.handmotion.ai.ml.SampleStats>,
        onDone: () -> Unit
    ) = viewModelScope.launch {
        for (i in features.indices) {
            gestures.addSample(gestureId, features[i], stats.getOrNull(i))
        }
        onDone()
    }

    suspend fun addSamplesToGesture(
        gestureId: Long,
        features: List<com.handmotion.ai.ml.GestureFeatures>,
        stats: List<com.handmotion.ai.ml.SampleStats>
    ) {
        for (i in features.indices) {
            gestures.addSample(gestureId, features[i], stats.getOrNull(i))
        }
    }

    fun updateGestureAction(id: Long, actionType: String, actionPayload: String) =
        viewModelScope.launch {
            val g = gestures.getGesture(id) ?: return@launch
            gestures.updateGesture(g.copy(actionType = actionType, actionPayload = actionPayload))
        }

    /** Renames a gesture (Studio edit mode). */
    fun renameGesture(id: Long, name: String) = viewModelScope.launch {
        val g = gestures.getGesture(id) ?: return@launch
        gestures.updateGesture(g.copy(name = name.trim()))
    }

    /** Atomically assigns the action and confidence threshold of a gesture. */
    fun assignAction(
        id: Long,
        actionType: String,
        actionPayload: String,
        threshold: Float
    ) = viewModelScope.launch {
        val g = gestures.getGesture(id) ?: return@launch
        gestures.updateGesture(
            g.copy(
                actionType = actionType,
                actionPayload = actionPayload,
                confidenceThreshold = threshold
            )
        )
    }

    fun setThreshold(id: Long, threshold: Float) = viewModelScope.launch {
        val g = gestures.getGesture(id) ?: return@launch
        gestures.updateGesture(g.copy(confidenceThreshold = threshold))
    }

    fun setGestureEnabled(id: Long, enabled: Boolean) = viewModelScope.launch {
        gestures.setEnabled(id, enabled)
    }

    fun deleteGesture(g: GestureEntity) = viewModelScope.launch { gestures.deleteGesture(g) }

    fun duplicateGesture(id: Long, onDone: (Long?) -> Unit) = viewModelScope.launch {
        onDone(gestures.duplicate(id, "Copy"))
    }

    suspend fun exportGesture(id: Long): String? = gestures.exportGesture(id)

    /** Current sequences (used by the sequence editor when editing). */
    suspend fun allSequences(): List<GestureSequenceEntity> =
        sequences.observeSequences().first()

    fun importGesture(json: String, onDone: (Boolean) -> Unit) = viewModelScope.launch {
        try {
            gestures.importGesture(json)
            onDone(true)
        } catch (e: Exception) {
            onDone(false)
        }
    }

    fun saveSequence(s: GestureSequenceEntity, onDone: (Long) -> Unit) = viewModelScope.launch {
        onDone(sequences.save(s))
    }

    fun deleteSequence(s: GestureSequenceEntity) = viewModelScope.launch { sequences.delete(s) }

    fun setSequenceEnabled(id: Long, enabled: Boolean) = viewModelScope.launch {
        sequences.setEnabled(id, enabled)
    }

    fun exportAll(onDone: (String) -> Unit) = viewModelScope.launch {
        val list = allGestures.value
        val arr = org.json.JSONArray()
        for (g in list) {
            gestures.exportGesture(g.id)?.let { arr.put(org.json.JSONObject(it)) }
        }
        val doc = org.json.JSONObject()
        doc.put("format", "handmotion.library.v1")
        doc.put("exportedAt", System.currentTimeMillis())
        doc.put("gestures", arr)
        onDone(doc.toString())
    }

    fun importLibrary(json: String, onDone: (Int) -> Unit) = viewModelScope.launch {
        var count = 0
        try {
            val doc = org.json.JSONObject(json)
            val arr = doc.optJSONArray("gestures")
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    try {
                        gestures.importGesture(arr.getJSONObject(i).toString())
                        count++
                    } catch (e: Exception) {
                        // skip malformed entries
                    }
                }
            } else {
                gestures.importGesture(json)
                count = 1
            }
        } catch (e: Exception) {
            // try single gesture
            try {
                gestures.importGesture(json)
                count = 1
            } catch (e2: Exception) {
                count = 0
            }
        }
        onDone(count)
    }

    /** Assigns an action to a built-in quick gesture (open palm, fist, combo, ...). */
    fun saveQuickAssignment(key: String, actionType: String, payload: String) =
        viewModelScope.launch {
            settings.setQuickAssignment(key, actionType, payload)
        }

    fun actionLabel(type: String): String = ActionType.fromId(type).label
}
