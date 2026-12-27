package com.handmotion.ai.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import android.util.Log
import com.handmotion.ai.ml.HandFrame
import com.handmotion.ai.ml.HandLandmarkDetector
import java.nio.ByteBuffer
import java.util.concurrent.Executor

/**
 * Front-camera hand tracking used by the Gesture Studio, the Testing Lab and the
 * background recognition service.
 *
 * Frames are analyzed at a modest resolution (keeps MediaPipe's GPU delegate fast and
 * the battery cost low), converted to a bitmap and handed to the offline hand landmarker.
 * The most recent result is exposed through [listener] for drawing / recording.
 */
class HandCameraController(
    private val context: Context,
    private val executor: Executor
) {

    interface Listener {
        /** A hand was detected in this frame (null when the hand left the frame). */
        fun onHandFrame(frame: HandFrame?)
        /** Camera failed to start. */
        fun onError(message: String)
    }

    var listener: Listener? = null

    private var provider: ProcessCameraProvider? = null
    private var detector: HandLandmarkDetector? = null
    private var analysisThread: HandlerThread? = null
    private var analysisHandler: Handler? = null

    @Volatile var isRunning = false
        private set

    /** Mirror the preview and landmarks horizontally (selfie mode). */
    var mirror: Boolean = true

    /**
     * Starts the camera and hand tracking bound to [lifecycleOwner].
     * [previewView] shows the live preview (mirrored when [mirror] is true).
     */
    @SuppressLint("UnsafeOptInUsageError")
    fun start(lifecycleOwner: LifecycleOwner, previewView: PreviewView) {
        if (isRunning) return
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            try {
                val cameraProvider = future.get()
                provider = cameraProvider

                val preview = Preview.Builder()
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setResolutionStrategy(
                                ResolutionStrategy(Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
                            )
                            .build()
                    )
                    .build()
                    .also { it.setSurfaceProvider(previewView.surfaceProvider) }

                previewView.scaleType = PreviewView.ScaleType.FILL_CENTER
                previewView.implementationMode = PreviewView.ImplementationMode.COMPATIBLE

                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .build()

                analysisThread = HandlerThread("HandLandmarker").also { it.start() }
                analysisHandler = Handler(analysisThread!!.looper)

                detector = HandLandmarkDetector(context) { frame ->
                    analysisHandler?.post {
                        val f = if (frame != null && mirror) mirrorFrame(frame) else frame
                        listener?.onHandFrame(f)
                    }
                }

                analysis.setAnalyzer(executor) { image ->
                    process(image)
                }

                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(
                    lifecycleOwner,
                    CameraSelector.DEFAULT_FRONT_CAMERA,
                    preview,
                    analysis
                )
                isRunning = true
            } catch (e: Exception) {
                Log.e(TAG, "Camera start failed", e)
                listener?.onError(e.message ?: "Camera unavailable")
            }
        }, ContextCompat.getMainExecutor(context))
    }

    /**
     * Starts only the analysis pipeline (no preview) — used by the background
     * recognition service, where nothing is drawn on screen.
     */
    fun startAnalysisOnly(lifecycleOwner: LifecycleOwner) {
        if (isRunning) return
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            try {
                val cameraProvider = future.get()
                provider = cameraProvider

                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .build()

                analysisThread = HandlerThread("HandLandmarker").also { it.start() }
                analysisHandler = Handler(analysisThread!!.looper)

                detector = HandLandmarkDetector(context) { frame ->
                    analysisHandler?.post {
                        val f = if (frame != null && mirror) mirrorFrame(frame) else frame
                        listener?.onHandFrame(f)
                    }
                }

                analysis.setAnalyzer(executor) { image -> process(image) }

                cameraProvider.unbindAll()
                cameraProvider.bindToLifecycle(
                    lifecycleOwner,
                    CameraSelector.DEFAULT_FRONT_CAMERA,
                    analysis
                )
                isRunning = true
            } catch (e: Exception) {
                Log.e(TAG, "Analysis start failed", e)
                listener?.onError(e.message ?: "Camera unavailable")
            }
        }, ContextCompat.getMainExecutor(context))
    }

    private var frameCounter = 0

    private fun process(image: ImageProxy) {
        try {
            // Analyse at ~half the camera frame rate: the landmarker is the expensive
            // part and gesture recognition does not need 30 fps.
            frameCounter++
            if (frameCounter % 2 != 0) return
            val bitmap = image.toBitmapCompat() ?: return
            val rotated = HandLandmarkDetector.rotate(bitmap, image.imageInfo.rotationDegrees)
            detector?.detect(rotated, image.imageInfo.timestamp)
        } catch (e: Exception) {
            Log.w(TAG, "Frame processing failed", e)
        } finally {
            image.close()
        }
    }

    fun stop() {
        try {
            provider?.unbindAll()
        } catch (e: Exception) {
            Log.w(TAG, "unbind failed", e)
        }
        provider = null
        detector?.close()
        detector = null
        analysisThread?.quitSafely()
        analysisThread = null
        analysisHandler = null
        isRunning = false
    }

    private fun mirrorFrame(frame: HandFrame): HandFrame = HandFrame(
        landmarks = frame.landmarks.map { LandmarkPointCompat.mirror(it) },
        handedness = when (frame.handedness.lowercase()) {
            "left" -> "Right"
            "right" -> "Left"
            else -> frame.handedness
        },
        timestampMs = frame.timestampMs
    )

    /** Converts an RGBA_8888 ImageProxy into a Bitmap, honoring row padding. */
    private fun ImageProxy.toBitmapCompat(): Bitmap? {
        if (format != ImageFormat.RGBA_8888 && format != ImageFormat.FLEX_RGBA_8888) return null
        val plane = planes.getOrNull(0) ?: return null
        val buffer: ByteBuffer = plane.buffer
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val width = this.width
        val height = this.height
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        if (rowStride == width * pixelStride) {
            bitmap.copyPixelsFromBuffer(buffer)
        } else {
            val rowBuffer = ByteArray(rowStride * height)
            buffer.rewind()
            buffer.get(rowBuffer)
            val pixels = IntArray(width * height)
            var rowStart = 0
            for (row in 0 until height) {
                var colStart = rowStart
                for (col in 0 until width) {
                    val idx = colStart
                    pixels[row * width + col] =
                        (rowBuffer[idx].toInt() and 0xFF) or
                            ((rowBuffer[idx + 1].toInt() and 0xFF) shl 8) or
                            ((rowBuffer[idx + 2].toInt() and 0xFF) shl 16) or
                            ((rowBuffer[idx + 3].toInt() and 0xFF) shl 24)
                    colStart += pixelStride
                }
                rowStart += rowStride
            }
            bitmap.setPixels(pixels, 0, width, 0, 0, width, height)
        }
        return bitmap
    }

    private object LandmarkPointCompat {
        fun mirror(p: com.handmotion.ai.ml.LandmarkPoint) =
            com.handmotion.ai.ml.LandmarkPoint(1f - p.x, p.y, p.z)
    }

    companion object {
        private const val TAG = "HandCameraController"
    }
}
