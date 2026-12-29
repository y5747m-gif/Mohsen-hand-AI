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

/**
 * Where an intruder sits **relative to the owner**, from the owner's own point of view
 * (what the owner would say out loud: "ورايا على يميني" — "behind me, on my right").
 *
 * The camera frame is a raw front-sensor image (upright, **not** mirrored), so the
 * image axes map to the owner like this:
 * * image +x (right side of the picture) = owner's **left**;
 * * image −x = owner's **right**;
 * * image −y (higher in the picture) = **above** the owner;
 * * image +y = **below** the owner;
 * * a face centred on the owner and noticeably smaller/farther reads as **behind**.
 */
enum class IntruderDirection(val labelAr: String, val labelEn: String) {
    BEHIND("خلفك", "behind you"),
    RIGHT("على يمينك", "on your right"),
    LEFT("على يسارك", "on your left"),
    ABOVE("فوقك", "above you"),
    BELOW("أسفل منك", "below you");

    /** Arabic phrase for the overlay / alert, e.g. "🚨 متطفل على يمينك". */
    fun alertAr(): String = "متطفل $labelAr"
}

/**
 * Computes the [IntruderDirection] of this face relative to [owner].
 *
 * @param areaRatio this face's area ÷ the owner's area. A much smaller face centred
 *   on the owner is almost certainly behind them (peeking over a shoulder), while a
 *   smaller face off to one side is someone standing farther away on that side.
 */
fun FaceInfo.directionFrom(owner: FaceInfo, areaRatio: Float): IntruderDirection {
    val dx = cx - owner.cx // image coords: +x = picture right = owner's left
    val dy = cy - owner.cy // image coords: +y = picture down
    val adx = kotlin.math.abs(dx)
    val ady = kotlin.math.abs(dy)

    // Centred on the owner → directly behind them.
    if (adx < BEHIND_CENTER_X && ady < BEHIND_CENTER_Y) return IntruderDirection.BEHIND
    // Smaller (farther) face near the owner's centre-line, not below → behind /
    // over-the-shoulder, even if slightly higher in the picture.
    if (areaRatio < FAR_RATIO && adx < BEHIND_OFFAXIS_X && dy < 0.02f) {
        return IntruderDirection.BEHIND
    }
    return if (adx >= ady) {
        if (dx > 0f) IntruderDirection.LEFT else IntruderDirection.RIGHT
    } else {
        if (dy < 0f) IntruderDirection.ABOVE else IntruderDirection.BELOW
    }
}

/** |dx| below this (normalized) counts as "centred on the owner". */
private const val BEHIND_CENTER_X = 0.08f

/** |dy| below this (normalized) counts as "centred on the owner". */
private const val BEHIND_CENTER_Y = 0.10f

/** Off-axis tolerance for the farther-face-is-behind heuristic. */
private const val BEHIND_OFFAXIS_X = 0.13f

/** Area ratio below which a face counts as noticeably farther than the owner. */
private const val FAR_RATIO = 0.45f
