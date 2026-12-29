package com.handmotion.ai.ml

/**
 * One face seen by the on-device detector, in **normalized** image coordinates
 * (0..1 across the frame), mirroring what the Eye Guard web app receives from the
 * MediaPipe JS face detection solution.
 *
 * Keypoints follow the MediaPipe face-detection order:
 * 0 = right eye, 1 = left eye, 2 = nose tip, 3 = mouth, 4 = right ear, 5 = left ear.
 */
data class FaceInfo(
    /** Bounding-box centre, normalized. */
    val cx: Float,
    val cy: Float,
    /** Bounding-box size, normalized. */
    val w: Float,
    val h: Float,
    /** Normalized keypoints (x, y) — same order as the JS solution. */
    val keypoints: List<Pair<Float, Float>>,
    /** Detection confidence 0..1. */
    val confidence: Float
) {
    val area: Float get() = w * h

    /**
     * True when the face is turned toward the screen, using the same geometry as the
     * web app: the nose tip must sit close to the midpoint of the two eyes, relative
     * to the eye-to-eye distance. The ratio is scale-invariant, so it works for a face
     * close to the lens and one far away.
     */
    fun isLookingAtScreen(yawLimit: Float): Boolean {
        if (keypoints.size < 3) return true // cautious default, same as the web app
        val eyeMidX = (keypoints[0].first + keypoints[1].first) / 2f
        val eyeDist = kotlin.math.abs(keypoints[0].first - keypoints[1].first)
        if (eyeDist < 0.005f) return false
        val noseOffset = kotlin.math.abs(keypoints[2].first - eyeMidX) / eyeDist
        return noseOffset <= yawLimit
    }
}

/** All faces detected in one camera frame (empty list = no face in frame). */
data class FaceFrame(
    val faces: List<FaceInfo>,
    val timestampMs: Long
)
