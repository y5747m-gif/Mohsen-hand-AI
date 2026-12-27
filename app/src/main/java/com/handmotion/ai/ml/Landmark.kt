package com.handmotion.ai.ml

/**
 * One 3D hand landmark in normalized image coordinates (x, y in 0..1, z relative depth),
 * as produced by the MediaPipe Hand Landmarker (21 landmarks per hand).
 */
data class LandmarkPoint(val x: Float, val y: Float, val z: Float)

/**
 * A single tracked hand at one instant.
 *
 * @param landmarks exactly 21 points (0 = wrist, 4/8/12/16/20 = fingertips).
 * @param handedness "Left" or "Right" as reported by the landmarker ("" if unknown).
 * @param timestampMs monotonic capture timestamp.
 */
data class HandFrame(
    val landmarks: List<LandmarkPoint>,
    val handedness: String,
    val timestampMs: Long
) {
    init {
        require(landmarks.size == 21) { "MediaPipe hands have exactly 21 landmarks, got ${landmarks.size}" }
    }
}

/**
 * Feature representation of one recorded gesture sequence, split into three
 * independently normalized channels so that movement cannot be drowned out by pose:
 *
 * - [pose]:   64 dims/frame x 32 frames — canonical hand shape (joint positions,
 *             fingertip distances, flexion angles). Rotation/scale/translation invariant.
 * - [motion]: smoothed wrist velocity (3/frame) + wrist trajectory (2/frame) — captures
 *             direction, speed and path shape in image space.
 * - [global]: duration, path length, displacement, mean/max speed.
 * - [energy]: max wrist excursion from start, in hand-size units. Used to gate the
 *             motion channel: two still gestures match on motion, still vs moving does not.
 */
data class GestureFeatures(
    val pose: FloatArray,
    val motion: FloatArray,
    val global: FloatArray,
    val energy: Float
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is GestureFeatures) return false
        return pose.contentEquals(other.pose) &&
            motion.contentEquals(other.motion) &&
            global.contentEquals(other.global) &&
            energy == other.energy
    }

    override fun hashCode(): Int {
        var r = pose.contentHashCode()
        r = 31 * r + motion.contentHashCode()
        r = 31 * r + global.contentHashCode()
        r = 31 * r + energy.hashCode()
        return r
    }
}

/** Outcome of classifying one sequence against the gesture library. */
data class RecognitionResult(
    /** Winning gesture id, or null when nothing matched. */
    val gestureId: Long?,
    /** Weighted similarity of the best match, 0..1. */
    val score: Float,
    /** Best score minus runner-up score. Small values mean ambiguity. */
    val margin: Float,
    /** True when the winner also cleared its per-gesture confidence threshold. */
    val accepted: Boolean
)

/** Aggregate statistics computed over one recorded sample (shown in the Studio). */
data class SampleStats(
    val frameCount: Int,
    val durationMs: Long,
    val meanSpeed: Float,
    val maxSpeed: Float,
    val pathLength: Float,
    val displacement: Float,
    val energy: Float
)
