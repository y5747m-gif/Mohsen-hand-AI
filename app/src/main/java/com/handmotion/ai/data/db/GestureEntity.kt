package com.handmotion.ai.data.db

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * A user-created gesture. This is the core of HandMotion AI: every gesture here was
 * invented and recorded by the user, then bound to an action.
 *
 * The recognition configuration lives in [GestureSampleEntity] (one row per recorded
 * training sample); the classifier is rebuilt from those samples on every change.
 */
@Entity(tableName = "gestures")
data class GestureEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    /** Action type, see [com.handmotion.ai.actions.ActionType]. Empty = not configured. */
    val actionType: String = "",
    /** JSON payload describing the action parameters (app package, direction, ...). */
    val actionPayload: String = "",
    /** Number of recorded training samples (3–5 recommended). */
    val sampleCount: Int = 0,
    /** Per-gesture confidence threshold (0..1). */
    val confidenceThreshold: Float = 0.85f,
    /** Milliseconds since epoch when the gesture was created. */
    val createdAt: Long = System.currentTimeMillis(),
    /** Milliseconds since epoch when the gesture was last edited (0 = never). */
    val updatedAt: Long = 0,
    val enabled: Boolean = true,
    /** Accent color used in the library UI. */
    val color: Int = 0xFF4F8CFF.toInt()
)
