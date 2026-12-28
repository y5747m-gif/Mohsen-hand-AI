package com.handmotion.ai.ml

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.util.Log
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarkerResult

/**
 * Thin wrapper around the MediaPipe Hand Landmarker, running **fully offline** on the
 * bundled `assets/hand_landmarker.task` model.
 *
 * Robustness is the whole point of this class, because "the app does not see my hand" is
 * almost always one of these four things:
 *
 * 1. the **GPU delegate** cannot be created on that device (very common on older or
 *    heavily customised Android builds) — we retry with the CPU delegate instead of
 *    leaving hand tracking dead;
 * 2. the **timestamp** handed to `detectAsync` is not strictly increasing, which makes
 *    MediaPipe throw and silently stop producing results — the timestamp is bumped here;
 * 3. the model **fails repeatedly** at runtime — after a few errors the landmarker is
 *    rebuilt with the CPU delegate;
 * 4. detection thresholds are too strict for a hand at arm's length — lowered to 0.4.
 *
 * Detection runs asynchronously on MediaPipe's own thread; results arrive through
 * [onResult] and the delegate in use is reported through [delegateName].
 */
class HandLandmarkDetector(
    private val context: Context,
    private val onResult: (HandFrame?) -> Unit,
    private val onDelegateChanged: (String) -> Unit = {}
) {

    private var landmarker: HandLandmarker? = null

    /** "GPU" or "CPU" — shown in the camera status line of the Studio / Settings. */
    @Volatile var delegateName: String = "CPU"
        private set

    /**
     * Timestamp of the most recently submitted frame. MediaPipe 0.10.14's `MPImage`
     * does not expose its timestamp publicly, so we track the value we pass to
     * [HandLandmarker.detectAsync] and reuse it in the result listener.
     */
    @Volatile private var lastTimestampMs: Long = 0L

    @Volatile private var consecutiveErrors = 0

    init {
        // GPU first (fast, low battery), CPU as a guaranteed fallback.
        landmarker = create(Delegate.GPU)?.also {
            delegateName = "GPU"
            onDelegateChanged("GPU")
        } ?: create(Delegate.CPU)?.also {
            delegateName = "CPU"
            onDelegateChanged("CPU")
        }
        if (landmarker == null) {
            Log.e(TAG, "HandLandmarker could not be created with GPU or CPU")
        }
    }

    /** True when a landmarker exists and can be fed frames. */
    val isReady: Boolean get() = landmarker != null

    private fun create(delegate: Delegate): HandLandmarker? = try {
        val baseOptions = BaseOptions.builder()
            .setModelAssetPath(MODEL_ASSET)
            .setDelegate(delegate)
            .build()

        val options = HandLandmarker.HandLandmarkerOptions.builder()
            .setBaseOptions(baseOptions)
            .setRunningMode(RunningMode.LIVE_STREAM)
            .setNumHands(1)
            .setMinHandDetectionConfidence(MIN_CONFIDENCE)
            .setMinHandPresenceConfidence(MIN_CONFIDENCE)
            .setMinTrackingConfidence(MIN_CONFIDENCE)
            .setResultListener { result: HandLandmarkerResult, _: com.google.mediapipe.framework.image.MPImage ->
                consecutiveErrors = 0
                publish(result)
            }
            .setErrorListener { error ->
                Log.w(TAG, "Landmarker error on $delegate delegate", error)
                consecutiveErrors++
                if (consecutiveErrors >= MAX_ERRORS) rebuildWithCpu()
                onResult(null)
            }
            .build()

        HandLandmarker.createFromOptions(context, options)
    } catch (t: Throwable) {
        // GPU delegate creation can throw MissingLibraryException, NPEs from the GL
        // context, or IllegalArgumentExceptions on unsupported devices: never fatal.
        Log.w(TAG, "Cannot create HandLandmarker with $delegate delegate", t)
        null
    }

    private fun publish(result: HandLandmarkerResult) {
        val hands = try {
            result.landmarks()
        } catch (t: Throwable) {
            Log.w(TAG, "landmarks() failed", t)
            onResult(null)
            return
        }
        val frame = if (hands.isEmpty()) {
            null
        } else {
            val lm = hands[0]
            if (lm.size != 21) {
                onResult(null)
                return
            }
            HandFrame(
                landmarks = lm.map { LandmarkPoint(it.x(), it.y(), it.z()) },
                handedness = try {
                    result.handedness().firstOrNull()?.firstOrNull()?.categoryName() ?: ""
                } catch (t: Throwable) {
                    ""
                },
                timestampMs = lastTimestampMs
            )
        }
        onResult(frame)
    }

    /** Drops the current landmarker and rebuilds it on the CPU delegate. */
    @Synchronized
    private fun rebuildWithCpu() {
        if (delegateName == "CPU" && landmarker != null) {
            // Already on CPU: recycle it anyway, an error storm usually means a stuck
            // task.
            Log.w(TAG, "Rebuilding CPU landmarker after errors")
        }
        consecutiveErrors = 0
        try {
            landmarker?.close()
        } catch (t: Throwable) {
            Log.w(TAG, "close failed", t)
        }
        landmarker = null
        landmarker = create(Delegate.CPU)?.also {
            delegateName = "CPU"
            onDelegateChanged("CPU")
        }
    }

    /** Feed one camera frame (already rotated to match sensor orientation). */
    fun detect(bitmap: Bitmap, timestampMs: Long) {
        val detector = landmarker ?: return
        // MediaPipe requires strictly increasing timestamps; a duplicate or a backwards
        // step makes detectAsync throw and the pipeline stops producing results.
        val ts = if (timestampMs <= lastTimestampMs) lastTimestampMs + 1L else timestampMs
        lastTimestampMs = ts
        try {
            val image = BitmapImageBuilder(bitmap).build()
            detector.detectAsync(image, ts)
        } catch (t: Throwable) {
            Log.w(TAG, "detectAsync failed", t)
            consecutiveErrors++
            if (consecutiveErrors >= MAX_ERRORS) rebuildWithCpu()
        }
    }

    /** Feed a static bitmap through the live-stream pipeline (same running mode). */
    fun detectStatic(bitmap: Bitmap) {
        detect(bitmap, lastTimestampMs + 1L)
    }

    fun close() {
        try {
            landmarker?.close()
        } catch (t: Throwable) {
            Log.w(TAG, "close failed", t)
        }
        landmarker = null
    }

    companion object {
        private const val TAG = "HandLandmarkDetector"
        const val MODEL_ASSET = "hand_landmarker.task"

        /** Loose enough for a hand at arm's length, strict enough to avoid false fronts. */
        const val MIN_CONFIDENCE = 0.4f

        /** Consecutive inference errors before the landmarker is rebuilt on the CPU. */
        const val MAX_ERRORS = 8

        /** Rotates a bitmap by the given quarter turns (sensor -> display orientation). */
        fun rotate(bitmap: Bitmap, degrees: Int): Bitmap {
            if (degrees == 0) return bitmap
            val normalized = ((degrees % 360) + 360) % 360
            if (normalized == 0) return bitmap
            val matrix = Matrix().apply { postRotate(normalized.toFloat()) }
            return try {
                Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
            } catch (t: Throwable) {
                Log.w(TAG, "rotate failed", t)
                bitmap
            }
        }
    }
}
