package com.handmotion.ai.data.db

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * One recorded training sample of a gesture: the extracted feature vector plus the
 * analysis statistics shown in the Studio (duration, speed, path, energy).
 *
 * Storing the *extracted features* (not raw landmark frames) keeps the database small
 * and makes recognition instant, while still allowing the classifier to be retrained
 * from the same data if the algorithm improves.
 */
@Entity(
    tableName = "gesture_samples",
    foreignKeys = [
        ForeignKey(
            entity = GestureEntity::class,
            parentColumns = ["id"],
            childColumns = ["gestureId"],
            onDelete = ForeignKey.CASCADE
        )
    ],
    indices = [Index("gestureId")]
)
data class GestureSampleEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val gestureId: Long,
    /** Serialized [com.handmotion.ai.ml.GestureFeatures] (pose/motion/global + energy). */
    val featuresJson: String,
    val frameCount: Int,
    val durationMs: Long,
    val meanSpeed: Float,
    val maxSpeed: Float,
    val pathLength: Float,
    val displacement: Float,
    val energy: Float
)
