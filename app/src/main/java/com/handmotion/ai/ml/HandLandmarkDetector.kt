package com.handmotion.ai.ml

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.SystemClock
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
 * The model is the official Google MediaPipe hand landmarker (21 landmarks, GPU
 * delegate). Detection runs on a background thread; results are posted back through
 * [onResult] on the same thread that created the detector.
 */
class HandLandmarkDetector(
    context: Context,
    private val onResult: (HandFrame?) -> Unit
) {
    private var landmarker: HandLandmarker? = null

    /**
     * Timestamp of the most recently submitted frame. MediaPipe 0.10.14's `MPImage`
     * does not expose its timestamp publicly, so we track the value we pass to
     * [HandLandmarker.detectAsync] and reuse it in the result listener.
     */
    @Volatile private var lastTimestampMs: Long = 0L

    init {
        val baseOptions = BaseOptions.builder()
            .setModelAssetPath("hand_landmarker.task")
            .setDelegate(Delegate.GPU)
            .build()

        val options = HandLandmarker.HandLandmarkerOptions.builder()
            .setBaseOptions(baseOptions)
            .setRunningMode(RunningMode.LIVE_STREAM)
            .setNumHands(1)
            .setMinHandDetectionConfidence(0.5f)
            .setMinHandPresenceConfidence(0.5f)
            .setMinTrackingConfidence(0.5f)
            .setResultListener { result: HandLandmarkerResult, _ ->
                val hands = result.landmarks()
                val frame = if (hands.isEmpty()) {
                    null
                } else {
                    val lm = hands[0]
                    HandFrame(
                        landmarks = lm.map { LandmarkPoint(it.x(), it.y(), it.z()) },
                        handedness = result.handedness().firstOrNull()?.firstOrNull()?.categoryName() ?: "",
                        timestampMs = lastTimestampMs
                    )
                }
                onResult(frame)
            }
            .setErrorListener { onResult(null) }
            .build()

        landmarker = HandLandmarker.createFromOptions(context, options)
    }

    /** Feed one camera frame (already rotated to match sensor orientation). */
    fun detect(bitmap: Bitmap, timestampMs: Long) {
        lastTimestampMs = timestampMs
        val image = BitmapImageBuilder(bitmap).build()
        landmarker?.detectAsync(image, timestampMs)
    }

    /** Feed a static bitmap (used by the Testing Lab import path). */
    fun detectStatic(bitmap: Bitmap) {
        val image = BitmapImageBuilder(bitmap).build()
        landmarker?.detect(image)
    }

    fun close() {
        landmarker?.close()
        landmarker = null
    }

    companion object {
        /** Rotates a bitmap by the given quarter turns (sensor -> display orientation). */
        fun rotate(bitmap: Bitmap, degrees: Int): Bitmap {
            if (degrees == 0) return bitmap
            val matrix = Matrix().apply { postRotate(degrees.toFloat()) }
            return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        }
    }
}
