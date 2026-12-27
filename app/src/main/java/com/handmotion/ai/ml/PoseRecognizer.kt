package com.handmotion.ai.ml

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.hypot
import kotlin.math.min

/**
 * The built-in hand poses the app can recognise **without any recording**.
 *
 * These complement the user-created gestures: they are recognised by direct geometry
 * (finger extension, tip distances), not by template matching, so they work on the very
 * first launch, on every hand size, and they give the user an immediate, visible proof
 * that the camera really sees the hand.
 */
enum class HandPose(val id: String, val label: String, val emoji: String) {
    NONE("none", "No pose", "·"),
    OPEN_PALM("open_palm", "Open palm", "\uD83D\uDD90"),
    FIST("fist", "Closed fist", "\u270A"),
    PEACE("peace", "Peace sign", "\u270C"),
    THREE_UP("three_up", "Three fingers", "\u0033\uFE0F\u20E3"),
    THUMBS_UP("thumbs_up", "Thumbs up", "\uD83D\uDC4D"),
    POINT_UP("point_up", "Point up", "\u261D"),
    PINCH("pinch", "Pinch / OK", "\uD83D\uDC4C");

    companion object {
        fun fromId(id: String?): HandPose =
            entries.firstOrNull { it.id == id } ?: NONE
    }
}

/** One pose reading for a single frame. */
data class PoseReading(
    /** Best matching pose, [HandPose.NONE] when nothing is recognised confidently. */
    val pose: HandPose,
    /** Confidence of [pose], 0..1. */
    val confidence: Float,
    /** Per-finger extension 0..1, in the order thumb, index, middle, ring, pinky. */
    val fingers: FloatArray = FloatArray(5)
) {
    val isHandVisible: Boolean get() = confidence > 0f

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PoseReading) return false
        return pose == other.pose && confidence == other.confidence
    }

    override fun hashCode(): Int = pose.hashCode() * 31 + confidence.hashCode()

    companion object {
        val NONE_READING = PoseReading(HandPose.NONE, 0f)
    }
}

/**
 * Geometric, template-free hand pose recogniser.
 *
 * For each finger it measures two orientation-independent signals:
 *
 * * **reach** — `dist(wrist, tip) / dist(wrist, pip)`. ~1.9 for a straight finger,
 *   ~0.75 for a curled one. Translation, scale and rotation invariant.
 * * **straightness** — the angle at the PIP joint. ~175° straight, ~90° curled.
 *
 * Thumb extension uses the distance from the thumb tip to the index MCP plus the
 * thumb-tip ↔ pinky-MCP span, which separates "thumb tucked into a fist" from
 * "thumb sticking out".
 *
 * The five finger scores are then matched against pose patterns. Because everything is
 * relative to the hand itself, the same thresholds work for a big hand close to the
 * camera and a small one far away.
 */
object PoseRecognizer {

    /** A finger counts as extended above this score. */
    const val EXTENDED = 0.5f

    /** Minimum confidence for a pose to be reported at all. */
    const val MIN_CONFIDENCE = 0.55f

    /** Landmark indices of the five fingers: MCP, PIP, DIP, TIP. */
    private val FINGERS = arrayOf(
        intArrayOf(1, 2, 3, 4),      // thumb
        intArrayOf(5, 6, 7, 8),      // index
        intArrayOf(9, 10, 11, 12),   // middle
        intArrayOf(13, 14, 15, 16),  // ring
        intArrayOf(17, 18, 19, 20)   // pinky
    )

    private fun dist(a: LandmarkPoint, b: LandmarkPoint): Float = hypot(a.x - b.x, a.y - b.y)

    /** Angle (0..1, 1 = straight) at joint [b] formed by a-b-c. */
    private fun straightness(a: LandmarkPoint, b: LandmarkPoint, c: LandmarkPoint): Float {
        val v1x = a.x - b.x; val v1y = a.y - b.y
        val v2x = c.x - b.x; val v2y = c.y - b.y
        val n1 = hypot(v1x, v1y).coerceAtLeast(1e-6f)
        val n2 = hypot(v2x, v2y).coerceAtLeast(1e-6f)
        val cosv = ((v1x * v2x + v1y * v2y) / (n1 * n2)).coerceIn(-1f, 1f)
        return (acos(cosv.toDouble()) / PI).toFloat()
    }

    /** Maps [v] from [lo]..[hi] onto 0..1 with clamping. */
    private fun ramp(v: Float, lo: Float, hi: Float): Float =
        ((v - lo) / (hi - lo)).coerceIn(0f, 1f)

    private fun fingerScore(
        p: List<LandmarkPoint>,
        wrist: LandmarkPoint,
        mcp: Int,
        pip: Int,
        tip: Int
    ): Float {
        val dPip = dist(wrist, p[pip]).coerceAtLeast(1e-4f)
        val reach = dist(wrist, p[tip]) / dPip
        val straight = straightness(p[mcp], p[pip], p[tip])
        val reachScore = ramp(reach, 1.06f, 1.42f)
        val straightScore = ramp(straight, 0.62f, 0.90f)
        return 0.62f * reachScore + 0.38f * straightScore
    }

    private fun thumbScore(p: List<LandmarkPoint>, scale: Float): Float {
        val toIndexMcp = dist(p[4], p[5]) / scale
        val toPinkyMcp = dist(p[4], p[17]) / scale
        val straight = straightness(p[2], p[3], p[4])
        return 0.45f * ramp(toIndexMcp, 0.26f, 0.60f) +
            0.35f * ramp(toPinkyMcp, 0.80f, 1.15f) +
            0.20f * ramp(straight, 0.60f, 0.86f)
    }

    /** Recognises the pose in one landmark frame. */
    fun recognize(frame: HandFrame): PoseReading = read(frame.landmarks)

    /** Recognises the pose from 21 raw landmarks. */
    fun read(landmarks: List<LandmarkPoint>): PoseReading {
        if (landmarks.size < 21) return PoseReading.NONE_READING
        val p = landmarks
        val wrist = p[0]
        val scale = dist(p[0], p[9]).coerceAtLeast(1e-4f)

        val fingers = FloatArray(5)
        fingers[0] = thumbScore(p, scale)
        for (f in 1 until 5) {
            val idx = FINGERS[f]
            fingers[f] = fingerScore(p, wrist, idx[0], idx[1], idx[3])
        }

        val t = fingers[0]; val i = fingers[1]; val m = fingers[2]
        val r = fingers[3]; val k = fingers[4]

        val curl = { s: Float -> 1f - s }

        // Candidate poses, each with the confidence of its *weakest* required condition.
        val candidates = ArrayList<Pair<HandPose, Float>>(7)

        // Open palm: all five fingers extended.
        candidates.add(HandPose.OPEN_PALM to min(min(min(t, i), min(m, r)), k))

        // A thumb that points up out of a closed hand turns a fist into a thumbs-up,
        // so the fist score gives way to it. A thumb tucked across the fingers (the
        // usual fist) leaves the fist score untouched.
        val thumbUp = p[4].y < p[0].y - 0.08f * scale &&
            abs(p[4].y - p[2].y) > 0.35f * abs(p[4].x - p[2].x)
        val thumbUpStrength = if (thumbUp) ramp(t, EXTENDED, 0.9f) else 0f

        // Closed fist: the four long fingers are curled (the thumb may be either way,
        // so a tucked thumb does not lower the score).
        val fistCurl = min(min(curl(i), curl(m)), min(curl(r), curl(k)))
        candidates.add(HandPose.FIST to fistCurl * (1f - 0.75f * thumbUpStrength))

        // Peace sign: index + middle straight, ring + pinky curled.
        candidates.add(HandPose.PEACE to min(min(i, m), min(curl(r), curl(k))))

        // Three fingers: index, middle and ring straight, pinky curled.
        candidates.add(HandPose.THREE_UP to min(min(min(i, m), r), curl(k)))

        // Point: only the index finger is extended (the thumb may rest on the side).
        candidates.add(HandPose.POINT_UP to min(min(curl(m), curl(r)), curl(k)) * i)

        // Thumbs up: closed hand with an extended thumb that points up in the image.
        candidates.add(
            HandPose.THUMBS_UP to min(t, fistCurl) * (if (thumbUp) 1f else 0.40f)
        )

        // Pinch / OK: thumb and index tips touch while at least two other fingers are out.
        val tipGap = dist(p[4], p[8]) / scale
        val others = (if (m >= EXTENDED) 1 else 0) +
            (if (r >= EXTENDED) 1 else 0) +
            (if (k >= EXTENDED) 1 else 0)
        if (others >= 1) {
            val closed = ramp(0.62f - tipGap, 0f, 0.30f)
            val support = maxOf(m, maxOf(r, k))
            candidates.add(HandPose.PINCH to min(closed, support))
        }

        var bestPose = HandPose.NONE
        var bestScore = 0f
        for ((pose, score) in candidates) {
            if (score > bestScore) {
                bestScore = score
                bestPose = pose
            }
        }
        val confidence = bestScore.coerceIn(0f, 1f)
        val result = if (confidence < MIN_CONFIDENCE) HandPose.NONE else bestPose
        return PoseReading(result, confidence, fingers)
    }

    /** Human-readable one-line summary, used by the live camera chips. */
    fun describe(reading: PoseReading?): String = when {
        reading == null || reading.pose == HandPose.NONE -> "No pose"
        else -> "${reading.pose.emoji} ${reading.pose.label}"
    }
}
