package com.handmotion.ai.ml

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facedetector.FaceDetector

/**
 * Thin wrapper around the MediaPipe Tasks Vision **Face Detector**, running fully
 * offline on the bundled `assets/face_detection_short_range.tflite` (BlazeFace short
 * range — the same model the Eye Guard web app loads from the MediaPipe JS solution).
 *
 * This is what lets face detection keep running in the background foreground service
 * after the app is closed: no WebView, no network, no page lifecycle.
 *
 * Robustness mirrors [HandLandmarkDetector]:
 * 1. the **GPU delegate** is tried first and the CPU delegate is the fallback;
 * 2. timestamps are forced strictly increasing (MediaPipe throws otherwise);
 * 3. after a storm of inference errors the detector is rebuilt on the CPU delegate;
 * 4. the detection confidence is loose enough for a face at arm's length.
 *
 * Results arrive asynchronously on MediaPipe's own thread through [onResult].
 */
class FaceDetector(
    private val context: Context,
    private val onResult: (FaceFrame) -> Unit,
    private val onDelegateChanged: (String) -> Unit = {},
    /** Detection confidence floor — comes from the user's sensitivity preset. */
    private val minConfidence: Float = MIN_CONFIDENCE
) {

    private var detector: FaceDetector? = null

    /** "GPU" or "CPU" — surfaced in the service notification / diagnostics. */
    @Volatile var delegateName: String = "CPU"
        private set

    @Volatile private var lastTimestampMs: Long = 0L
    @Volatile private var consecutiveErrors = 0

    init {
        detector = create(Delegate.GPU)?.also {
            delegateName = "GPU"
            onDelegateChanged("GPU")
        } ?: create(Delegate.CPU)?.also {
            delegateName = "CPU"
            onDelegateChanged("CPU")
        }
        if (detector == null) {
            Log.e(TAG, "FaceDetector could not be created with GPU or CPU")
        }
    }

    /** True when a detector exists and can be fed frames. */
    val isReady: Boolean get() = detector != null

    private fun create(delegate: Delegate): FaceDetector? = try {
        val baseOptions = BaseOptions.builder()
            .setModelAssetPath(MODEL_ASSET)
            .setDelegate(delegate)
            .build()

        val options = FaceDetector.FaceDetectorOptions.builder()
            .setBaseOptions(baseOptions)
            .setRunningMode(RunningMode.LIVE_STREAM)
            .setMinDetectionConfidence(minConfidence)
            .setResultListener { result, _ ->
                consecutiveErrors = 0
                publish(result)
            }
            .setErrorListener { error ->
                Log.w(TAG, "FaceDetector error on $delegate delegate", error)
                consecutiveErrors++
                if (consecutiveErrors >= MAX_ERRORS) rebuildWithCpu()
            }
            .build()

        FaceDetector.createFromOptions(context, options)
    } catch (t: Throwable) {
        Log.w(TAG, "Cannot create FaceDetector with $delegate delegate", t)
        null
    }

    private fun publish(result: com.google.mediapipe.tasks.vision.facedetector.FaceDetectorResult) {
        val detections = try {
            result.detections()
        } catch (t: Throwable) {
            Log.w(TAG, "detections() failed", t)
            return
        }
        // The Tasks Vision API (`components.containers.Detection`) already reports
        // bounding boxes (android.graphics.RectF) and keypoints
        // (Optional<List<NormalizedKeypoint>>) in **normalized** coordinates (0..1 of
        // the image size) — the official Android samples multiply them by the image
        // size only to draw on a canvas. Dividing by the pixel dimensions here would
        // crush every face to a point at the origin and break area ratios, gaze
        // geometry and intruder direction.
        val faces = detections.mapNotNull { detection ->
            val box = try {
                detection.boundingBox()
            } catch (t: Throwable) {
                null
            } ?: return@mapNotNull null
            val boxW = box.width()
            val boxH = box.height()
            if (boxW <= 0f || boxH <= 0f) return@mapNotNull null
            val keypoints = try {
                detection.keypoints().orElse(emptyList()).map { kp ->
                    kp.x().coerceIn(0f, 1f) to kp.y().coerceIn(0f, 1f)
                }
            } catch (t: Throwable) {
                emptyList()
            }
            val confidence = try {
                detection.categories().firstOrNull()?.score() ?: 0f
            } catch (t: Throwable) {
                0f
            }
            FaceInfo(
                cx = box.centerX().coerceIn(0f, 1f),
                cy = box.centerY().coerceIn(0f, 1f),
                w = boxW,
                h = boxH,
                keypoints = keypoints,
                confidence = confidence
            )
        }
        onResult(FaceFrame(faces = faces, timestampMs = lastTimestampMs))
    }

    /** Feed one camera frame (already rotated upright). */
    fun detect(bitmap: Bitmap, timestampMs: Long) {
        val det = detector ?: return
        // MediaPipe requires strictly increasing timestamps; a duplicate or backwards
        // step makes detectAsync throw and the pipeline stops producing results.
        val ts = if (timestampMs <= lastTimestampMs) lastTimestampMs + 1L else timestampMs
        lastTimestampMs = ts
        try {
            val image = BitmapImageBuilder(bitmap).build()
            det.detectAsync(image, ts)
        } catch (t: Throwable) {
            Log.w(TAG, "detectAsync failed", t)
            consecutiveErrors++
            if (consecutiveErrors >= MAX_ERRORS) rebuildWithCpu()
        }
    }

    /** Drops the current detector and rebuilds it on the CPU delegate. */
    @Synchronized
    private fun rebuildWithCpu() {
        consecutiveErrors = 0
        try {
            detector?.close()
        } catch (t: Throwable) {
            Log.w(TAG, "close failed", t)
        }
        detector = null
        detector = create(Delegate.CPU)?.also {
            delegateName = "CPU"
            onDelegateChanged("CPU")
        }
    }

    fun close() {
        try {
            detector?.close()
        } catch (t: Throwable) {
            Log.w(TAG, "close failed", t)
        }
        detector = null
    }

    companion object {
        private const val TAG = "FaceDetector"
        const val MODEL_ASSET = "face_detection_short_range.tflite"

        /** Loose enough for a face at arm's length, strict enough to avoid ghosts. */
        const val MIN_CONFIDENCE = 0.5f

        /** Consecutive inference errors before the detector is rebuilt on the CPU. */
        const val MAX_ERRORS = 8
    }
}
