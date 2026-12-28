package com.handmotion.ai.ml

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Converts raw 21-landmark hand sequences into fixed-size, comparable feature vectors.
 *
 * Design (validated offline against synthetic landmark sequences — see
 * `tools/validate_classifier.py` in the repo):
 *
 * 1. **Canonical pose channel** — each frame is translated (wrist at origin), scaled
 *    (wrist→middle-knuckle distance = 1) and rotated (that axis points up). This makes
 *    hand *shape* invariant to where the hand is, how big it appears and how it is
 *    oriented, while the motion channel separately preserves direction.
 * 2. **Motion channel** — wrist velocity + wrist trajectory in image space, smoothed
 *    with a 5-frame moving average to suppress landmark jitter.
 * 3. **Global channel** — duration, path length, displacement, speeds.
 * 4. Sequences are resampled to [SEQUENCE_FRAMES] frames so fast and slow performances
 *    of the same gesture produce comparable vectors.
 *
 * Channels are unit-normalized separately and combined with fixed weights, so a
 * swipe (mostly motion) and a hold (mostly pose) are both discriminative.
 */
object FeatureExtractor {

    const val SEQUENCE_FRAMES = 32

    /** Channel weights for the weighted similarity (pose / motion / global). */
    const val W_POSE = 0.50f
    const val W_MOTION = 0.35f
    const val W_GLOBAL = 0.15f

    /** Wrist excursion (hand-size units) below which a gesture counts as "still". */
    const val STILL_PATH = 0.25f

    private val TIPS = intArrayOf(4, 8, 12, 16, 20)

    /** Angle at joint b formed by points a-b-c, in radians. */
    private fun angle(ax: Float, ay: Float, bx: Float, by: Float, cx: Float, cy: Float): Float {
        val v1x = ax - bx; val v1y = ay - by
        val v2x = cx - bx; val v2y = cy - by
        val n1 = hypot(v1x, v1y).toDouble().coerceAtLeast(1e-9)
        val n2 = hypot(v2x, v2y).toDouble().coerceAtLeast(1e-9)
        val cosv = ((v1x * v2x + v1y * v2y) / (n1 * n2)).coerceIn(-1.0, 1.0)
        return acos(cosv).toFloat()
    }

    /**
     * Per-frame feature vector: 64 pose dims + 3 motion dims (velocity).
     * Pose dims are weighted so discriminative scalars (distances, angles) are not
     * diluted by the 42 raw joint coordinates.
     */
    private fun frameFeatures(
        frame: List<LandmarkPoint>,
        prevWrist: LandmarkPoint?,
        dtSeconds: Float
    ): FloatArray {
        val wrist = frame[0]
        val middleMcp = frame[9]
        val axisLen = hypot(middleMcp.x - wrist.x, middleMcp.y - wrist.y).coerceAtLeast(1e-9f)

        // Canonical rotation: wrist -> middle-knuckle axis points up (0, -1).
        val ang = atan2(middleMcp.y - wrist.y, middleMcp.x - wrist.x) - atan2(-1f, 0f)
        val c = cos(-ang); val s = sin(-ang)

        val canonX = FloatArray(21); val canonY = FloatArray(21)
        for (i in 0 until 21) {
            val dx = (frame[i].x - wrist.x) / axisLen
            val dy = (frame[i].y - wrist.y) / axisLen
            canonX[i] = dx * c - dy * s
            canonY[i] = dx * s + dy * c
        }

        val f = FloatArray(67)
        var k = 0
        for (i in 0 until 21) { f[k++] = canonX[i]; f[k++] = canonY[i] }            // 42 joints (w=1)
        for (t in TIPS) f[k++] = 2f * hypot(canonX[t], canonY[t])                    // 5 tip distances (w=2)
        for (i in 0 until 5) for (j in i + 1 until 5) {                              // 10 pairwise (w=2)
            val a = TIPS[i]; val b = TIPS[j]
            f[k++] = 2f * hypot(canonX[a] - canonX[b], canonY[a] - canonY[b])
        }
        val flex = intArrayOf(1, 2, 3, 5, 6, 7, 9, 10, 11, 13, 14, 15, 17, 18, 19)  // 5 angles (w=1.5)
        for (g in 0 until 5) {
            val a = flex[g * 3]; val b = flex[g * 3 + 1]; val cc = flex[g * 3 + 2]
            f[k++] = 1.5f * angle(canonX[a], canonY[a], canonX[b], canonY[b], canonX[cc], canonY[cc])
        }
        f[k++] = 3f * hypot(canonX[4] - canonX[8], canonY[4] - canonY[8])            // thumb-index (w=3)
        f[k++] = 3f * hypot(canonX[4] - canonX[12], canonY[4] - canonY[12])          // thumb-middle (w=3)

        // Motion: wrist velocity in image space, normalized by hand scale.
        val vx: Float; val vy: Float
        if (prevWrist != null && dtSeconds > 0f) {
            vx = (wrist.x - prevWrist.x) / axisLen / dtSeconds
            vy = (wrist.y - prevWrist.y) / axisLen / dtSeconds
        } else { vx = 0f; vy = 0f }
        f[k++] = vx; f[k++] = vy; f[k++] = hypot(vx, vy)
        return f
    }

    /**
     * Extracts the full feature representation of a recorded sequence.
     * Returns null for sequences that are too short to be meaningful.
     */
    fun extract(frames: List<HandFrame>): GestureFeatures? {
        if (frames.size < 5) return null
        if (frames.any { it.landmarks.size != 21 }) return null
        val n = frames.size
        val t = SEQUENCE_FRAMES

        // Resample to T frames by normalized time (linear interpolation).
        val resampled = ArrayList<List<LandmarkPoint>>(t)
        for (k in 0 until t) {
            val pos = if (t > 1) k * (n - 1) / (t - 1).toFloat() else 0f
            val i0 = floor(pos).toInt().coerceIn(0, n - 1)
            val i1 = min(n - 1, i0 + 1)
            val frac = pos - i0
            val a = frames[i0].landmarks; val b = frames[i1].landmarks
            val fr = ArrayList<LandmarkPoint>(21)
            for (lm in 0 until 21) {
                fr.add(
                    LandmarkPoint(
                        a[lm].x + (b[lm].x - a[lm].x) * frac,
                        a[lm].y + (b[lm].y - a[lm].y) * frac,
                        a[lm].z + (b[lm].z - a[lm].z) * frac
                    )
                )
            }
            resampled.add(fr)
        }

        val pose = FloatArray(64 * t)
        val vel = FloatArray(3 * t)
        val traj = FloatArray(2 * t)
        val w0 = resampled[0][0]
        val scale0 = hypot(resampled[0][9].x - w0.x, resampled[0][9].y - w0.y).coerceAtLeast(1e-9f)

        var prev: LandmarkPoint? = null
        for (k in 0 until t) {
            val fr = resampled[k]
            val dt = if (k > 0) {
                val iNow = min(n - 1, Math.round(k * (n - 1) / (t - 1f).toFloat()).toInt())
                val iPrev = max(0, Math.round((k - 1) * (n - 1) / (t - 1f).toFloat()).toInt())
                ((frames[iNow].timestampMs - frames[iPrev].timestampMs) / 1000f).coerceAtLeast(0.001f)
            } else 0.033f
            val fv = frameFeatures(fr, prev, dt)
            System.arraycopy(fv, 0, pose, k * 64, 64)
            System.arraycopy(fv, 64, vel, k * 3, 3)
            traj[k * 2] = (fr[0].x - w0.x) / scale0
            traj[k * 2 + 1] = (fr[0].y - w0.y) / scale0
            prev = fr[0]
        }

        val motion = smooth(vel, 3, t) + smooth(traj, 2, t)

        // Global features from the original (unresampled) frames.
        val duration = (frames.last().timestampMs - frames.first().timestampMs) / 1000f
        var path = 0f
        var sumSpeed = 0f; var maxSpeed = 0f; var steps = 0
        for (i in 1 until n) {
            val d = hypot(frames[i].landmarks[0].x - frames[i - 1].landmarks[0].x,
                          frames[i].landmarks[0].y - frames[i - 1].landmarks[0].y)
            path += d; sumSpeed += d; if (d > maxSpeed) maxSpeed = d; steps++
        }
        val dx = frames.last().landmarks[0].x - frames.first().landmarks[0].x
        val dy = frames.last().landmarks[0].y - frames.first().landmarks[0].y
        val global = floatArrayOf(
            duration, path, dx, dy,
            if (steps > 0) sumSpeed / steps else 0f,
            maxSpeed, hypot(dx, dy)
        )

        // Motion energy: max wrist excursion from start (hand-size units).
        val trajS = smooth(traj, 2, t)
        var energy = 0f
        for (k in 0 until t) {
            val e = hypot(trajS[k * 2], trajS[k * 2 + 1])
            if (e > energy) energy = e
        }

        return GestureFeatures(unit(pose), unit(motion), unit(global), energy)
    }

    /** 5-frame moving average over a [dim]-channel sequence of [t] frames. */
    private fun smooth(seq: FloatArray, dim: Int, t: Int): FloatArray {
        val out = FloatArray(dim * t)
        for (k in 0 until t) {
            val lo = max(0, k - 2); val hi = min(t, k + 3)
            for (d in 0 until dim) {
                var sum = 0f; var cnt = 0
                for (i in lo until hi) { sum += seq[i * dim + d]; cnt++ }
                out[k * dim + d] = if (cnt > 0) sum / cnt else 0f
            }
        }
        return out
    }

    private fun unit(v: FloatArray): FloatArray {
        var n = 0.0
        for (x in v) n += x * x
        n = sqrt(n)
        if (n < 1e-9) return v.copyOf()
        val out = FloatArray(v.size)
        for (i in v.indices) out[i] = (v[i] / n).toFloat()
        return out
    }

    /**
     * Dot product of two unit vectors. Sizes are compared defensively: a feature vector
     * imported from another app version must never throw here (this runs on a handler
     * thread inside the recognition service, where an exception would kill the process).
     */
    private fun cosine(a: FloatArray, b: FloatArray): Float {
        val n = minOf(a.size, b.size)
        var s = 0.0
        for (i in 0 until n) s += a[i] * b[i]
        return s.toFloat()
    }

    /**
     * Weighted channel similarity in 0..1. The motion channel is gated by energy:
     * two still gestures score 1.0 on motion; still vs moving scores 0.0; two moving
     * gestures use cosine similarity of their (smoothed) motion vectors.
     */
    fun similarity(a: GestureFeatures, b: GestureFeatures): Float {
        val stillA = a.energy < STILL_PATH
        val stillB = b.energy < STILL_PATH
        val motionSim = when {
            stillA && stillB -> 1f
            stillA || stillB -> 0f
            else -> cosine(a.motion, b.motion)
        }
        return W_POSE * cosine(a.pose, b.pose) + W_MOTION * motionSim + W_GLOBAL * cosine(a.global, b.global)
    }

    /** Human-readable statistics for one recorded sample (Studio analysis step). */
    fun stats(frames: List<HandFrame>): SampleStats {
        if (frames.isEmpty() || frames.any { it.landmarks.size < 10 }) {
            return SampleStats(0, 0, 0f, 0f, 0f, 0f, 0f)
        }
        var path = 0f; var sum = 0f; var maxS = 0f
        for (i in 1 until frames.size) {
            val d = hypot(frames[i].landmarks[0].x - frames[i - 1].landmarks[0].x,
                          frames[i].landmarks[0].y - frames[i - 1].landmarks[0].y)
            path += d; sum += d; if (d > maxS) maxS = d
        }
        val dx = frames.last().landmarks[0].x - frames.first().landmarks[0].x
        val dy = frames.last().landmarks[0].y - frames.first().landmarks[0].y
        val scale = hypot(frames[0].landmarks[9].x - frames[0].landmarks[0].x,
                          frames[0].landmarks[9].y - frames[0].landmarks[0].y).coerceAtLeast(1e-9f)
        var energy = 0f
        for (f in frames) {
            val e = hypot(f.landmarks[0].x - frames[0].landmarks[0].x,
                          f.landmarks[0].y - frames[0].landmarks[0].y) / scale
            if (e > energy) energy = e
        }
        val steps = (frames.size - 1).coerceAtLeast(1)
        return SampleStats(
            frameCount = frames.size,
            durationMs = frames.last().timestampMs - frames.first().timestampMs,
            meanSpeed = sum / steps,
            maxSpeed = maxS,
            pathLength = path,
            displacement = hypot(dx, dy),
            energy = energy
        )
    }
}
