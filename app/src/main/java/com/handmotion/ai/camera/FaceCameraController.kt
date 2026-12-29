package com.handmotion.ai.camera

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Size
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.handmotion.ai.ml.FaceDetector
import com.handmotion.ai.ml.FaceFrame
import com.handmotion.ai.ml.HandLandmarkDetector
import java.nio.ByteBuffer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Front-camera face tracking for the **background Eye Guard service**.
 *
 * Analysis-only (no preview): the service never draws anything, it just needs frames.
 * Frames are analysed at 640×480 (~10 fps, every other camera frame), rotated upright,
 * converted to an ARGB bitmap and handed to the offline MediaPipe face detector. The
 * most recent result is delivered through [Listener.onFaceFrame] **on the main thread**.
 *
 * The same failure modes as the hand pipeline are handled here:
 * * the camera permission is checked up front (no silent SecurityException);
 * * a phone without a front camera uses the back camera instead of failing;
 * * a busy camera (the WebView preview while the app is open, or another app) is
 *   retried a few times before reporting an error;
 * * an unsupported image format falls back to a manual YUV conversion instead of
 *   silently producing no frames.
 *
 * The controller owns its executor and analysis thread, so it can be created and
 * destroyed with the service. [stop] is idempotent.
 */
class FaceCameraController(private val context: Context) {

    /** Callbacks are always delivered on the main thread. */
    interface Listener {
        /** Faces detected in one frame (empty list = no face in frame). */
        fun onFaceFrame(frame: FaceFrame)

        /** Camera failed to start. */
        fun onError(message: String)

        /** Camera health, for the service notification / diagnostics. */
        fun onStatus(status: CameraStatus) {}
    }

    data class CameraStatus(
        val running: Boolean,
        val delegate: String,
        val fps: Float,
        val faceCount: Int,
        val facingFront: Boolean,
        val message: String = ""
    )

    var listener: Listener? = null

    @Volatile var isRunning: Boolean = false
        private set

    /** Set by [stop] so pending camera retries never touch a released executor. */
    @Volatile private var closed = false

    @Volatile var delegateName: String = "CPU"

    /** Detection confidence floor for the face detector (from the sensitivity preset). */
    @Volatile private var minConfidence: Float = FaceDetector.MIN_CONFIDENCE
        private set

    private val mainHandler = Handler(Looper.getMainLooper())

    /** Created per start so a stopped controller can be started again safely. */
    private var analysisExecutor: ExecutorService? = null

    /** Guards against two concurrent start requests. */
    @Volatile private var requested = false

    private var provider: ProcessCameraProvider? = null
    private var analysis: ImageAnalysis? = null
    private var detector: FaceDetector? = null
    private var analysisThread: HandlerThread? = null

    private var facingFront = true
    private var frameCounter = 0
    private var fpsFrames = 0
    private var fpsStartedAt = 0L
    private var fps = 0f
    private var lastFaceCount = 0
    private var lastStatusAt = 0L

    /** Reused scratch buffers — [process] always runs on the single analysis thread. */
    private var byteScratch: ByteArray? = null
    private var pixelScratch: IntArray? = null

    // ------------------------------------------------------------------ start / stop

    /** Starts the camera and face tracking (analysis only, no preview). */
    fun start(lifecycleOwner: LifecycleOwner) {
        if (isRunning || requested) return
        closed = false
        requested = true
        bind(lifecycleOwner, attempt = 0)
    }

    private fun bind(lifecycleOwner: LifecycleOwner, attempt: Int) {
        if (!hasCameraPermission()) {
            requested = false
            notifyError("Camera permission is required")
            return
        }
        if (closed) return
        val future = ProcessCameraProvider.getInstance(context)
        future.addListener({
            if (closed) return@addListener
            val cameraProvider = try {
                future.get()
            } catch (t: Throwable) {
                Log.e(TAG, "Camera provider unavailable", t)
                requested = false
                notifyError("Camera unavailable: ${t.message ?: "unknown error"}")
                return@addListener
            }
            provider = cameraProvider
            try {
                startInternal(cameraProvider, lifecycleOwner)
            } catch (t: Throwable) {
                Log.e(TAG, "Camera start failed (attempt ${attempt + 1})", t)
                if (attempt < MAX_ATTEMPTS - 1) {
                    mainHandler.postDelayed({
                        if (!isRunning && !closed) bind(lifecycleOwner, attempt + 1)
                    }, RETRY_DELAY_MS)
                } else {
                    requested = false
                    notifyError(
                        "Camera could not be started: ${t.message ?: "it may be used by another app"}"
                    )
                }
            }
        }, ContextCompat.getMainExecutor(context))
    }

    private fun startInternal(
        cameraProvider: ProcessCameraProvider,
        lifecycleOwner: LifecycleOwner
    ) {
        ensureDetector()

        val resolutionSelector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(
                ResolutionStrategy(
                    Size(ANALYSIS_WIDTH, ANALYSIS_HEIGHT),
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                )
            )
            .build()

        val executor = analysisExecutor
            ?: Executors.newSingleThreadExecutor().also { analysisExecutor = it }

        val analysisUseCase = ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
            .setResolutionSelector(resolutionSelector)
            .build()
            .also { useCase ->
                useCase.setAnalyzer(executor) { image -> process(image) }
            }

        val selector = chooseCameraSelector(cameraProvider)
            ?: throw IllegalStateException("No camera found on this device")

        // Rebind only OUR previous use case if a retry re-enters here — never
        // unbindAll(), which would tear down another client's session.
        val previous = analysis
        if (previous != null) {
            try {
                cameraProvider.unbind(previous)
            } catch (t: Throwable) {
                Log.w(TAG, "unbind of previous use case failed", t)
            }
        }
        cameraProvider.bindToLifecycle(
            lifecycleOwner,
            selector,
            analysisUseCase
        )

        analysis = analysisUseCase
        isRunning = true
        frameCounter = 0
        fpsFrames = 0
        fpsStartedAt = SystemClock.elapsedRealtime()
        postStatus(force = true)
    }

    /** Front camera when available, otherwise the back camera. */
    private fun chooseCameraSelector(cameraProvider: ProcessCameraProvider): CameraSelector? {
        val front = CameraSelector.DEFAULT_FRONT_CAMERA
        val back = CameraSelector.DEFAULT_BACK_CAMERA
        val hasFront = try {
            cameraProvider.hasCamera(front)
        } catch (t: Throwable) {
            false
        }
        val hasBack = try {
            cameraProvider.hasCamera(back)
        } catch (t: Throwable) {
            false
        }
        facingFront = hasFront
        return when {
            hasFront -> front
            hasBack -> back
            else -> null
        }
    }

    /**
     * Sets the detector confidence floor before/while starting.
     *
     * Called by the guard service with the user's sensitivity preset. Applied to the
     * detector that is created on the next start, so a calibration change is picked up
     * by restarting the camera controller (see EyeGuardService.restartCamera()).
     */
    fun setMinDetectionConfidence(value: Float) {
        val coerced = value.coerceIn(0.1f, 0.95f)
        if (minConfidence == coerced) return
        minConfidence = coerced
        detector?.close()
        detector = null
    }

    private fun ensureDetector() {
        if (analysisThread == null) {
            analysisThread = HandlerThread("FaceDetector").also { it.start() }
        }
        if (detector == null) {
            detector = FaceDetector(
                context = context,
                onResult = { frame -> dispatchFrame(frame) },
                onDelegateChanged = { name ->
                    delegateName = name
                    postStatus(force = true)
                },
                minConfidence = minConfidence
            )
        }
        if (detector?.isReady != true) {
            Log.e(TAG, "Face detector could not be created")
            mainHandler.post {
                listener?.onError(
                    "Face tracker failed to start on this device. Update the app or reboot the phone."
                )
            }
        }
    }

    private fun dispatchFrame(frame: FaceFrame) {
        lastFaceCount = frame.faces.size
        mainHandler.post { listener?.onFaceFrame(frame) }
    }

    /** Stops the camera, the detector and the analysis thread. Safe to call twice. */
    fun stop() {
        closed = true
        isRunning = false
        try {
            analysis?.clearAnalyzer()
        } catch (t: Throwable) {
            Log.w(TAG, "clearAnalyzer failed", t)
        }
        // Unbind ONLY this controller's use case.
        val ownUseCase = analysis
        analysis = null
        if (ownUseCase != null) {
            try {
                provider?.unbind(ownUseCase)
            } catch (t: Throwable) {
                Log.w(TAG, "unbind failed", t)
            }
        }
        provider = null
        detector?.close()
        detector = null
        analysisThread?.quitSafely()
        analysisThread = null
        try {
            analysisExecutor?.shutdown()
        } catch (t: Throwable) {
            Log.w(TAG, "executor shutdown failed", t)
        }
        analysisExecutor = null
        requested = false
        lastFaceCount = 0
        postStatus(force = true)
    }

    // ------------------------------------------------------------------ frames

    private fun process(image: ImageProxy) {
        try {
            frameCounter++
            // Analyse every other frame: ~10 fps is plenty for gaze checks and keeps
            // the battery happy.
            if (frameCounter % FRAME_STEP != 0) return
            val bitmap = image.toBitmapCompat()
            if (bitmap == null) {
                Log.w(TAG, "Cannot convert frame with format ${image.format}")
                return
            }
            val upright = HandLandmarkDetector.rotate(bitmap, image.imageInfo.rotationDegrees)
            detector?.detect(upright, image.imageInfo.timestamp / 1_000_000L)
            countFrame()
        } catch (t: Throwable) {
            Log.w(TAG, "Frame processing failed", t)
        } finally {
            image.close()
        }
    }

    private fun countFrame() {
        fpsFrames++
        val now = SystemClock.elapsedRealtime()
        if (fpsStartedAt == 0L) fpsStartedAt = now
        val elapsed = now - fpsStartedAt
        if (elapsed >= 1000L) {
            fps = fpsFrames * 1000f / elapsed.coerceAtLeast(1L)
            fpsFrames = 0
            fpsStartedAt = now
            postStatus(force = false)
        }
    }

    private fun postStatus(force: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastStatusAt < STATUS_INTERVAL_MS) return
        lastStatusAt = now
        val status = CameraStatus(
            running = isRunning,
            delegate = detector?.delegateName ?: delegateName,
            fps = fps,
            faceCount = lastFaceCount,
            facingFront = facingFront
        )
        mainHandler.post { listener?.onStatus(status) }
    }

    private fun notifyError(message: String) {
        isRunning = false
        requested = false
        // Release everything the failed attempt allocated: a caller that retries later
        // must not leak a handler thread + detector per attempt.
        detector?.close()
        detector = null
        analysisThread?.quitSafely()
        analysisThread = null
        try {
            analysisExecutor?.shutdown()
        } catch (t: Throwable) {
            Log.w(TAG, "executor shutdown failed", t)
        }
        analysisExecutor = null
        mainHandler.post {
            listener?.onStatus(
                CameraStatus(
                    running = false,
                    delegate = delegateName,
                    fps = 0f,
                    faceCount = 0,
                    facingFront = facingFront,
                    message = message
                )
            )
            listener?.onError(message)
        }
    }

    fun hasCameraPermission(): Boolean = ContextCompat.checkSelfPermission(
        context, Manifest.permission.CAMERA
    ) == PackageManager.PERMISSION_GRANTED

    // ------------------------------------------------------------------ conversion

    /**
     * Converts an [ImageProxy] to an ARGB_8888 bitmap with correct channel order.
     * Handles both `FLEX_RGBA_8888` (the format we request) and a `YUV_420_888`
     * fallback, which some devices hand back even when an RGBA output format was
     * requested. Rows with padding are handled explicitly. Returns null only when the
     * format is truly unsupported.
     */
    private fun ImageProxy.toBitmapCompat(): Bitmap? = when (format) {
        ImageFormat.FLEX_RGBA_8888 -> rgbaToBitmap()
        ImageFormat.YUV_420_888 -> yuvToBitmap()
        else -> null
    }

    private fun ImageProxy.rgbaToBitmap(): Bitmap? {
        val plane = planes.getOrNull(0) ?: return null
        val width = this.width
        val height = this.height
        if (width <= 0 || height <= 0) return null
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        if (pixelStride < 3) return null

        val buffer: ByteBuffer = plane.buffer
        val needed = rowStride * height
        val bytes = if ((byteScratch?.size ?: 0) >= needed) byteScratch!! else ByteArray(needed).also {
            byteScratch = it
        }
        buffer.rewind()
        val copyLength = minOf(buffer.remaining(), bytes.size)
        buffer.get(bytes, 0, copyLength)

        val pixels = if ((pixelScratch?.size ?: 0) >= width * height) pixelScratch!!
        else IntArray(width * height).also { pixelScratch = it }

        for (row in 0 until height) {
            val rowStart = row * rowStride
            val outRow = row * width
            for (col in 0 until width) {
                val i = rowStart + col * pixelStride
                if (i + 3 >= copyLength) continue
                val r = bytes[i].toInt() and 0xFF
                val g = bytes[i + 1].toInt() and 0xFF
                val b = bytes[i + 2].toInt() and 0xFF
                // 0xFF alpha is required: MediaPipe rejects fully transparent bitmaps.
                pixels[outRow + col] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
    }

    private fun ImageProxy.yuvToBitmap(): Bitmap? {
        if (planes.size < 3) return null
        val width = this.width
        val height = this.height
        if (width <= 0 || height <= 0) return null
        val yPlane = planes[0]
        val uPlane = planes[1]
        val vPlane = planes[2]
        val yBuffer = yPlane.buffer
        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer
        val yRowStride = yPlane.rowStride
        val yPixelStride = yPlane.pixelStride
        val uRowStride = uPlane.rowStride
        val uPixelStride = uPlane.pixelStride
        val vRowStride = vPlane.rowStride
        val vPixelStride = vPlane.pixelStride

        val pixels = if ((pixelScratch?.size ?: 0) >= width * height) pixelScratch!!
        else IntArray(width * height).also { pixelScratch = it }

        for (row in 0 until height) {
            val yRow = row * yRowStride
            val uvRow = row / 2
            val uRow = uvRow * uRowStride
            val vRow = uvRow * vRowStride
            val outRow = row * width
            for (col in 0 until width) {
                val yValue = (yBuffer.get(yRow + col * yPixelStride).toInt() and 0xFF)
                val uValue = (uBuffer.get(uRow + (col / 2) * uPixelStride).toInt() and 0xFF) - 128
                val vValue = (vBuffer.get(vRow + (col / 2) * vPixelStride).toInt() and 0xFF) - 128
                val yScaled = (yValue - 16).coerceAtLeast(0)
                val r = ((1.164f * yScaled + 1.596f * vValue).toInt()).coerceIn(0, 255)
                val g = ((1.164f * yScaled - 0.392f * uValue - 0.813f * vValue).toInt())
                    .coerceIn(0, 255)
                val b = ((1.164f * yScaled + 2.017f * uValue).toInt()).coerceIn(0, 255)
                pixels[outRow + col] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
    }

    companion object {
        private const val TAG = "FaceCameraController"

        /** Analyse every Nth camera frame. */
        const val FRAME_STEP = 2

        const val ANALYSIS_WIDTH = 640
        const val ANALYSIS_HEIGHT = 480

        /** ~4 status updates per second. */
        const val STATUS_INTERVAL_MS = 250L

        /** How often a busy camera is retried before the user is told. */
        const val MAX_ATTEMPTS = 3
        const val RETRY_DELAY_MS = 450L
    }
}
