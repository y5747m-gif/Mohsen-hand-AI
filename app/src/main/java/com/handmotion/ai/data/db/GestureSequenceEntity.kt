package com.handmotion.ai.data.db

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * A user-defined command made of several gestures performed in order.
 *
 * Example: Open Palm → Point → Swipe Left → Launch Camera.
 * Stored as a JSON list of [com.handmotion.ai.actions.SequenceStep] plus the shared
 * constraints (max gap, required hand, repetition count, cancellation gesture).
 */
@Entity(tableName = "gesture_sequences")
data class GestureSequenceEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    /** JSON list of [com.handmotion.ai.actions.SequenceStep]. */
    val stepsJson: String,
    val maxGapMs: Long = 3000,
    /** "Any" | "Left" | "Right". */
    val requiredHand: String = "Any",
    /** Minimum recognition confidence for each step (0..1). */
    val minConfidence: Float = 0.85f,
    /** How many times the whole sequence must repeat to trigger. */
    val repetitionCount: Int = 1,
    /** Gesture id that cancels the sequence while it is in progress (0 = none). */
    val cancelGestureId: Long = 0,
    /** Action executed when the sequence completes. */
    val actionType: String = "",
    val actionPayload: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = 0,
    val enabled: Boolean = true,
    val color: Int = 0xFFD6D6D6.toInt()
)
