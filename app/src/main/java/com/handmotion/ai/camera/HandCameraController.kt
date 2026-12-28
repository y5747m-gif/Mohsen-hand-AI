package com.handmotion.ai.camera

import android.Manifest
import android.annotation.SuppressLint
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
import androidx.camera.core.Preview
import androidx.camera.core.UseCase
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import com.handmotion.ai.ml.HandFrame
import com.handmotion.ai.ml.HandLandmarkDetector
import com.handmotion.ai.ml.LandmarkPoint
import java.nio.ByteBuffer
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * Front-camera hand tracking used by the Gesture Studio, the Testing Lab and the
 * background recognition service.
 *
 * Frames are analysed at 640×480 (~15 fps, every other camera frame), rotated upright,
 * converted to an ARGB bitmap and handed to the offline MediaPipe hand landmarker.
 * The most recent result is exposed through [Listener.onHandFrame] **on the main
 * thread**.
 *
 * Everything that can make "the app does not see my hand" happen is handled here:
 *
 * * the camera permission is checked up front (no silent SecurityException);
 * * a phone without a front camera uses the back camera instead of failing;
 * * a busy camera (another app, or the recognition service while a screen is open) is
 *   retried a few times before reporting an error;
 * * the preview is mirrored with [mirror] and the landmarks are mirrored to match;
 * * an unsupported image format falls back to a manual YUV conversion instead of
 *   silently producing no frames;
 * * a status line (delegate, fps, hand visibility) is published for diagnostics.
 *
 * The controller owns its executor and its analysis thread, so it can be created and
 * destroyed with a screen. [stop] is idempotent.
 */
class HandCameraController(private val context: Context) {

    /** Callbacks are always delivered on the main thread. */
    interface Listener {
        /** A hand was detected in this frame (null when the hand left the frame). */
        fun onHandFrame(frame: HandFrame?)

        /** Camera failed to start. */
        fun onError(message: String)

        /** Camera health, for the diagnostic line under the preview. */
        fun onStatus(status: CameraStatus) {}
    }

    data class CameraStatus(
        val running: Boolean,
        val delegate: String,
        val fps: Float,
        val handPresent: Boolean,
        val facingFront: Boolean,
        val message: String = ""
    )

    var listener: Listener? = null

    /** Mirror the preview and landmarks horizontally (selfie mode). */
    var mirror: Boolean = true

    @Volatile var isRunning: Boolean = false
        private set

    /** Set by [stop] so pending camera retries never touch a released executor. */
    @Volatile private var closed = false

    @Volatile var delegateName: String = "CPU"
        private set

    private val mainHandler = Handler(Looper.getMainLooper())

    /** Created per start so a stopped controller can be started again safely. */
    private var analysisExecutor: ExecutorService? = null

    /** Guards against two concurrent start requests (e.g. onViewCreated + onResume). */
    @Volatile private var requested = false

    private var provider: ProcessCameraProvider? = null
    private var analysis: ImageAnalysis? = null
    private var previewUseCase: Preview? = null
    private var detector: HandLandmarkDetector? = null
    private var analysisThread: HandlerThread? = null
    private var analysisHandler: Handler? = null

    private var facingFront = true
    private var frameCounter = 0
    private var fpsFrames = 0
    private var fpsStartedAt = 0L
    private var fps = 0f
    private var handPresent = false
    private var lastStatusAt = 0L

    /** Reused scratch buffers — [process] always runs on the single analysis thread. */
    private var byteScratch: ByteArray? = null
    private var pixelScratch: IntArray? = null

    // ------------------------------------------------------------------ start / stop

    /** Starts the camera and hand tracking with a live preview. */
    fun start(lifecycleOwner: LifecycleOwner, previewView: PreviewView) {
        if (isRunning || requested) return
        closed = false
        requested = true
        bind(lifecycleOwner, previewView, attempt = 0)
    }

    /**
     * Starts only the analysis pipeline (no preview) — used by the background
     * recognition service, where nothing is drawn on screen.
     */
    fun startAnalysisOnly(lifecycleOwner: LifecycleOwner) {
        if (isRunning || requested) return
        closed = false
        requested = true
        bind(lifecycleOwner, null, attempt = 0)
    }

    private fun bind(lifecycleOwner: LifecycleOwner, previewView: PreviewView?, attempt: Int) {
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
                startInternal(cameraProvider, lifecycleOwner, previewView)
            } catch (t: Throwable) {
                Log.e(TAG, "Camera start failed (attempt ${attempt + 1})", t)
                if (attempt < MAX_ATTEMPTS - 1) {
                    mainHandler.postDelayed({
                        if (!isRunning && !closed) bind(lifecycleOwner, previewView, attempt + 1)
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

    @SuppressLint("UnsafeOptInUsageError")
    private fun startInternal(
        cameraProvider: ProcessCameraProvider,
        lifecycleOwner: LifecycleOwner,
        previewView: PreviewView?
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

        val useCases = ArrayList<UseCase>(2)
        var newPreview: Preview? = null
        if (previewView != null) {
            val preview = Preview.Builder()
                .setResolutionSelector(resolutionSelector)
                .build()
            previewView.scaleType = PreviewView.ScaleType.FILL_CENTER
            previewView.implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            previewView.scaleX = if (mirror) -1f else 1f
            preview.setSurfaceProvider(previewView.surfaceProvider)
            useCases.add(preview)
            newPreview = preview
        }
        useCases.add(analysisUseCase)

        val selector = chooseCameraSelector(cameraProvider)
            ?: throw IllegalStateException("No camera found on this device")

        // Rebind only OUR previous use cases if a retry re-enters here — never
        // unbindAll(), which would tear down the recognition service's session
        // while the UI binds (and vice versa) and make the two fight forever.
        val previous = listOfNotNull(analysis, previewUseCase)
        if (previous.isNotEmpty()) {
            try {
                cameraProvider.unbind(*previous.toTypedArray())
            } catch (t: Throwable) {
                Log.w(TAG, "unbind of previous use cases failed", t)
            }
        }
        cameraProvider.bindToLifecycle(
            lifecycleOwner,
            selector,
            *useCases.toTypedArray()
        )

        analysis = analysisUseCase
        previewUseCase = newPreview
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

    private fun ensureDetector() {
        if (analysisThread == null) {
            analysisThread = HandlerThread("HandLandmarker").also { it.start() }
            analysisHandler = Handler(analysisThread!!.looper)
        }
        if (detector == null) {
            detector = HandLandmarkDetector(
                context = context,
                onResult = { frame -> dispatchFrame(frame) },
                onDelegateChanged = { name ->
                    delegateName = name
                    postStatus(force = true)
                }
            )
        }
        if (detector?.isReady != true) {
            Log.e(TAG, "Hand landmarker could not be created")
            mainHandler.post {
                listener?.onError(
                    "Hand tracker failed to start on this device. Update the app or reboot the phone."
                )
            }
        }
    }

    private fun dispatchFrame(frame: HandFrame?) {
        val valid = frame?.takeIf { it.isValid }
        val mirrored = if (valid != null && mirror) mirrorFrame(valid) else valid
        handPresent = mirrored != null
        mainHandler.post { listener?.onHandFrame(mirrored) }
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
        // Unbind ONLY this controller's use cases. unbindAll() here was the root of
        // the camera tug-of-war: when the background service released the camera for
        // a foreground screen, it also unbound the screen's brand-new session (and
        // the other way around), leaving the preview black on every device.
        val ownUseCases = listOfNotNull(analysis, previewUseCase)
        analysis = null
        previewUseCase = null
        if (ownUseCases.isNotEmpty()) {
            try {
                provider?.unbind(*ownUseCases.toTypedArray())
            } catch (t: Throwable) {
                Log.w(TAG, "unbind failed", t)
            }
        }
        provider = null
        detector?.close()
        detector = null
        analysisThread?.quitSafely()
        analysisThread = null
        analysisHandler = null
        try {
            analysisExecutor?.shutdown()
        } catch (t: Throwable) {
            Log.w(TAG, "executor shutdown failed", t)
        }
        analysisExecutor = null
        requested = false
        handPresent = false
        postStatus(force = true)
    }

    // ------------------------------------------------------------------ frames

    private fun process(image: ImageProxy) {
        try {
            frameCounter++
            // Analyse every other frame: ~15 fps is plenty for gesture recognition and
            // keeps the GPU delegate and the battery happy.
            if (frameCounter % FRAME_STEP != 0) return
            val bitmap = image.toBitmapCompat()
            if (bitmap == null) {
                Log.w(TAG, "Cannot convert frame with format ${image.format}")
                return
            }
            val upright = HandLandmarkDetector.rotate(bitmap, image.imageInfo.rotationDegrees)
            // MediaPipe live-stream timestamps are milliseconds, and the recorder uses
            // the same value for durations: convert the camera's nanoseconds here.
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
            handPresent = handPresent,
            facingFront = facingFront
        )
        mainHandler.post { listener?.onStatus(status) }
    }

    private fun notifyError(message: String) {
        isRunning = false
        requested = false
        // Release everything the failed attempt allocated: a caller that retries later
        // must not leak a handler thread + landmarker per attempt.
        detector?.close()
        detector = null
        analysisThread?.quitSafely()
        analysisThread = null
        analysisHandler = null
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
                    handPresent = false,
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
     *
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

    private fun mirrorFrame(frame: HandFrame): HandFrame = HandFrame(
        landmarks = frame.landmarks.map { LandmarkPoint(1f - it.x, it.y, it.z) },
        handedness = when (frame.handedness.lowercase()) {
            "left" -> "Right"
            "right" -> "Left"
            else -> frame.handedness
        },
        timestampMs = frame.timestampMs
    )

    companion object {
        private const val TAG = "HandCameraController"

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
