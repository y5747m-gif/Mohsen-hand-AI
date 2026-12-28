package com.handmotion.ai.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.handmotion.ai.R
import com.handmotion.ai.actions.ActionExecutor
import com.handmotion.ai.actions.ActionType
import com.handmotion.ai.actions.SequenceEngine
import com.handmotion.ai.actions.SequenceStep
import com.handmotion.ai.camera.CameraCoordinator
import com.handmotion.ai.camera.HandCameraController
import com.handmotion.ai.data.GestureRepository
import com.handmotion.ai.data.QuickAssignment
import com.handmotion.ai.data.QuickGesture
import com.handmotion.ai.data.QuickGestures
import com.handmotion.ai.data.SequenceRepository
import com.handmotion.ai.data.SettingsRepository
import com.handmotion.ai.data.db.GestureEntity
import com.handmotion.ai.data.db.GestureSequenceEntity
import com.handmotion.ai.ml.FeatureExtractor
import com.handmotion.ai.ml.HandFrame
import com.handmotion.ai.ml.HandPose
import com.handmotion.ai.ml.PoseReading
import com.handmotion.ai.ml.RecognitionResult
import com.handmotion.ai.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * Always-on gesture recognition.
 *
 * Runs the front camera + offline hand landmarker in a foreground service and reacts to
 * two independent kinds of input:
 *
 * 1. **Built-in quick gestures** ([QuickPoseEngine]) — open palm, fist, peace, thumbs up,
 *    pinch, ... plus the "open palm → close fist" combo that ships bound to the
 *    screenshot action. These need no recording, so they work on the very first launch.
 * 2. **The user's own gestures** — the rolling buffer is segmented, classified against
 *    the personal template library and executed after the hold-to-confirm delay.
 *
 * The camera is shared with the UI through [CameraCoordinator]: whenever the Gesture
 * Studio or the Testing Lab opens its own preview, this service releases the camera and
 * takes it back when the screen goes away.
 */
class RecognitionService : LifecycleService(), HandCameraController.Listener {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private lateinit var gestures: GestureRepository
    private lateinit var sequences: SequenceRepository
    private lateinit var settings: SettingsRepository

    private var camera: HandCameraController? = null
    private var overlay: FeedbackOverlay? = null

    /** Rolling buffer of the current hand appearance. */
    private val buffer = ArrayList<HandFrame>(MAX_BUFFER)
    private var handPresent = false
    private var lastFrameAt = 0L

    private val mainHandler = Handler(Looper.getMainLooper())
    private var classifierThread: HandlerThread? = null
    private var classifierHandler: Handler? = null

    private var enabledGestures: List<GestureEntity> = emptyList()
    private var enabledSequences: List<GestureSequenceEntity> = emptyList()

    // ---------------------------------------------------------------- quick gestures

    private var quickEnabled = true
    private var quickHoldMs = 450L
    private var quickAssignments: Map<String, QuickAssignment> = QuickGestures.DEFAULT_ASSIGNMENTS

    private val quickEngine = QuickPoseEngine(
        holdMs = { quickHoldMs },
        assignments = { quickAssignments },
        enabled = { quickEnabled },
        onTrigger = { gesture, assignment -> runQuickGesture(gesture, assignment) },
        onPose = { reading -> publishPose(reading) }
    )

    private val sequenceEngine = SequenceEngine(
        onCompleted = { seq -> onSequenceCompleted(seq) },
        onProgress = { seqId, step, name ->
            RecognitionBus.update { it.copy(sequenceProgress = "$seqId:$step:$name") }
        },
        onCancelled = { seqId, reason -> Log.d(TAG, "Sequence $seqId cancelled: $reason") }
    )

    /** Hold-to-confirm: a gesture must be detected this long before it fires. */
    private var pendingGestureId: Long? = null
    private var pendingSince = 0L
    private var minHoldMs = 600L

    /** Gestures that start a sequence get a short grace window before their own action. */
    private val pendingSingleAction = HashMap<Long, Runnable>()

    /** Last classification latency, surfaced in the Testing Lab. */
    private var lastLatencyMs = 0L

    private var lastClassifyAt = 0L
    private var lastLibraryReload = 0L
    private var lastCameraAttemptAt = 0L

    override fun onCreate() {
        super.onCreate()
        gestures = GestureRepository(this)
        sequences = SequenceRepository(this)
        settings = SettingsRepository(this)
        overlay = FeedbackOverlay(this)
        createNotificationChannel()

        classifierThread = HandlerThread("GestureClassifier").also { it.start() }
        classifierHandler = Handler(classifierThread!!.looper)

        serviceScope.launch {
            minHoldMs = settings.minHoldMs.first()
            reloadLibrary()
        }
        serviceScope.launch {
            settings.quickGesturesEnabled.collect { quickEnabled = it }
        }
        serviceScope.launch {
            settings.quickHoldMs.collect { quickHoldMs = it }
        }
        serviceScope.launch {
            settings.quickAssignments.collect { quickAssignments = it }
        }
        mainHandler.post(periodicClassifier)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_STOP -> {
                RecognitionWatchdog.disarm(this)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE -> {
                if (RecognitionBus.state.value.serviceRunning) {
                    RecognitionWatchdog.disarm(this)
                    stopSelf()
                } else {
                    startRecognition()
                }
                return START_STICKY
            }
        }
        startRecognition()
        return START_STICKY
    }

    private fun hasCameraPermission(): Boolean =
        androidx.core.content.ContextCompat.checkSelfPermission(
            this, android.Manifest.permission.CAMERA
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun startRecognition() {
        if (!hasCameraPermission()) {
            RecognitionBus.update {
                it.copy(errorMessage = "Camera permission is required for gesture recognition")
            }
            RecognitionWatchdog.disarm(this)
            stopSelf()
            return
        }
        if (!startForegroundCompat()) {
            RecognitionWatchdog.disarm(this)
            stopSelf()
            return
        }
        startCamera()
        // Keep the service alive across process kills: the watchdog restarts it
        // whenever the system or a battery optimizer stops it while enabled.
        RecognitionWatchdog.arm(this)
        RecognitionBus.update { it.copy(serviceRunning = true, errorMessage = "") }
    }

    private fun startCamera() {
        if (camera?.isRunning == true) return
        // A foreground screen (Studio / Testing Lab) may own the camera right now.
        if (CameraCoordinator.uiCameraActive) {
            RecognitionBus.update { it.copy(cameraActive = false) }
            return
        }
        // Do not spin on a permanently failing camera (busy device, policy): try at
        // most once every few seconds.
        val now = System.currentTimeMillis()
        if (lastCameraAttemptAt != 0L && now - lastCameraAttemptAt < CAMERA_RETRY_MS) return
        lastCameraAttemptAt = now

        val controller = HandCameraController(this)
        controller.mirror = true
        controller.listener = this
        camera = controller
        // CameraX needs a lifecycle owner; a LifecycleService is one. No preview is
        // needed for background recognition, so only ImageAnalysis is bound.
        controller.startAnalysisOnly(this)
        RecognitionBus.update { it.copy(cameraActive = true) }
    }

    private fun stopCamera() {
        camera?.stop()
        camera = null
        lastCameraAttemptAt = 0L
        quickEngine.reset()
        RecognitionBus.update { it.copy(cameraActive = false, handPresent = false) }
    }

    /** Releases the camera while a screen previews it, and takes it back afterwards. */
    private fun syncCameraWithUi() {
        val uiHasCamera = CameraCoordinator.uiCameraActive
        if (uiHasCamera && camera?.isRunning == true) {
            Log.d(TAG, "Releasing the camera to the foreground screen")
            stopCamera()
        } else if (!uiHasCamera && camera?.isRunning != true) {
            startCamera()
        }
    }

    // ------------------------------------------------------------------ listener

    override fun onHandFrame(frame: HandFrame?) {
        // Delivered on the main thread by the camera controller.
        handleFrame(frame)
    }

    override fun onStatus(status: HandCameraController.CameraStatus) {
        RecognitionBus.update {
            it.copy(
                cameraActive = status.running,
                detectorDelegate = status.delegate,
                cameraFps = status.fps,
                handPresent = status.handPresent
            )
        }
    }

    private fun handleFrame(frame: HandFrame?) {
        val now = System.currentTimeMillis()
        lastFrameAt = now
        if (frame == null) {
            if (handPresent) {
                handPresent = false
                onHandLost()
            }
            RecognitionBus.update { it.copy(handPresent = false) }
            quickEngine.onFrame(null, now)
            return
        }
        if (!handPresent) {
            handPresent = true
            buffer.clear()
            pendingGestureId = null
            RecognitionBus.update { it.copy(handPresent = true, handedness = frame.handedness) }
        }
        buffer.add(frame)
        if (buffer.size > MAX_BUFFER) buffer.removeAt(0)

        // Built-in poses are evaluated first: they are deterministic and cheap.
        quickEngine.onFrame(frame, now)
    }

    override fun onError(message: String) {
        RecognitionBus.update { it.copy(errorMessage = message) }
    }

    /** Called when the hand leaves the frame: classify the buffered appearance. */
    private fun onHandLost() {
        classifyNow(force = true)
    }

    /** Periodic classification while the hand is visible, plus camera bookkeeping. */
    private val periodicClassifier = object : Runnable {
        override fun run() {
            if (camera?.isRunning == true) {
                classifyNow(force = false)
                // Pick up gestures recorded or edited while the service is running.
                if (System.currentTimeMillis() - lastLibraryReload > LIBRARY_RELOAD_MS) {
                    lastLibraryReload = System.currentTimeMillis()
                    reloadLibrary()
                }
            }
            syncCameraWithUi()
            mainHandler.postDelayed(this, CLASSIFY_INTERVAL_MS)
        }
    }

    private fun classifyNow(force: Boolean) {
        val snapshot = buffer.toList()
        if (snapshot.size < MIN_FRAMES) return
        val sinceLast = System.currentTimeMillis() - lastClassifyAt
        if (!force && sinceLast < CLASSIFY_INTERVAL_MS) return
        lastClassifyAt = System.currentTimeMillis()

        classifierHandler?.post {
            try {
                val t0 = System.currentTimeMillis()
                val features = FeatureExtractor.extract(snapshot) ?: return@post
                val classifier = runBlocking { gestures.classifier() }
                val result = classifier.classify(features)
                val elapsed = System.currentTimeMillis() - t0
                lastLatencyMs = elapsed
                mainHandler.post { handleResult(result, elapsed) }
            } catch (t: Throwable) {
                // An uncaught exception on this handler thread would kill the service.
                Log.e(TAG, "Classification failed", t)
            }
        }
    }

    /** Applies hold-to-confirm, then fires the action or advances a sequence. */
    private fun handleResult(result: RecognitionResult, latency: Long) {
        val state = RecognitionBus.state.value
        if (!result.accepted) {
            pendingGestureId = null
            RecognitionBus.update {
                it.copy(
                    detectedGestureId = null, detectedGestureName = "", score = result.score,
                    accepted = false, latencyMs = latency
                )
            }
            return
        }

        val name = enabledGestures.firstOrNull { it.id == result.gestureId }?.name ?: ""
        RecognitionBus.update {
            it.copy(
                detectedGestureId = result.gestureId, detectedGestureName = name,
                score = result.score, accepted = true, latencyMs = latency,
                threshold = enabledGestures.firstOrNull { g -> g.id == result.gestureId }
                    ?.confidenceThreshold ?: 0.85f
            )
        }

        // Feed the sequence engine first: sequences take priority over single actions.
        sequenceEngine.onRecognition(
            result, state.handedness, System.currentTimeMillis(), enabledSequences
        )

        val now = System.currentTimeMillis()
        if (pendingGestureId == result.gestureId) {
            if (now - pendingSince >= minHoldMs) {
                result.gestureId?.let { fireGesture(it, result.score, name) }
                pendingGestureId = null
            }
        } else {
            pendingGestureId = result.gestureId
            pendingSince = now
        }
    }

    private fun fireGesture(id: Long, score: Float, name: String) {
        val gesture = enabledGestures.firstOrNull { it.id == id } ?: return
        if (gesture.actionType.isBlank() || gesture.actionType == ActionType.NONE.id) {
            RecognitionBus.update {
                it.copy(
                    lastAction = "$name (no action assigned)",
                    lastActionAt = System.currentTimeMillis()
                )
            }
            return
        }
        val startsSequence = enabledSequences.any { seq ->
            seq.enabled && SequenceStep.listFromJson(seq.stepsJson).firstOrNull()?.gestureId == id
        }
        if (startsSequence) {
            // Give the sequence a chance to start; if it does not, run the gesture's own action.
            val runnable = Runnable { executeAction(gesture) }
            pendingSingleAction[id] = runnable
            mainHandler.postDelayed({
                if (pendingSingleAction.remove(id) != null) runnable.run()
            }, SEQUENCE_GRACE_MS)
        } else {
            executeAction(gesture)
        }
    }

    private fun executeAction(gesture: GestureEntity) {
        val result = ActionExecutor.execute(this, gesture.actionType, gesture.actionPayload)
        val label = ActionType.fromId(gesture.actionType).label
        val text = if (result.success) "${gesture.name} → $label"
        else "${gesture.name} → ${result.message}"
        overlay?.show(text, gesture.color)
        RecognitionBus.update {
            it.copy(lastAction = text, lastActionAt = System.currentTimeMillis())
        }
    }

    // ------------------------------------------------------------- quick gestures

    private fun publishPose(reading: PoseReading) {
        val pose: HandPose = reading.pose
        RecognitionBus.update {
            it.copy(
                detectedPose = pose.id,
                detectedPoseLabel = pose.label,
                poseConfidence = reading.confidence
            )
        }
    }

    /** Runs the action bound to a built-in quick gesture. */
    private fun runQuickGesture(gesture: QuickGesture, assignment: QuickAssignment) {
        // A quick gesture wins over a half-confirmed personal gesture.
        pendingGestureId = null
        val result = ActionExecutor.execute(this, assignment.actionType, assignment.payload)
        val label = ActionType.fromId(assignment.actionType).label
        val text = if (result.success) "${gesture.emoji} ${gesture.title} → $label"
        else "${gesture.emoji} ${gesture.title} → ${result.message}"
        overlay?.show(text, QUICK_GESTURE_COLOR)
        RecognitionBus.update {
            it.copy(
                lastAction = text,
                lastActionAt = System.currentTimeMillis(),
                lastQuickGesture = gesture.key
            )
        }
    }

    private fun onSequenceCompleted(seq: GestureSequenceEntity) {
        // Cancel the pending single action of the first step.
        val firstStep = SequenceStep.listFromJson(seq.stepsJson).firstOrNull()
        if (firstStep != null) pendingSingleAction.remove(firstStep.gestureId)?.let {
            mainHandler.removeCallbacks(it)
        }
        val result = ActionExecutor.execute(this, seq.actionType, seq.actionPayload)
        val label = ActionType.fromId(seq.actionType).label
        val text = if (result.success) "${seq.name} → $label" else "${seq.name} → ${result.message}"
        overlay?.show(text, seq.color)
        RecognitionBus.update {
            it.copy(
                lastAction = text,
                lastActionAt = System.currentTimeMillis(),
                sequenceProgress = ""
            )
        }
    }

    private fun reloadLibrary() {
        serviceScope.launch {
            try {
                enabledGestures = gestures.observeGestures().first().filter { it.enabled }
                enabledSequences = sequences.getEnabledSequences()
                gestures.rebuildClassifier()
            } catch (e: Exception) {
                Log.w(TAG, "Failed to reload library", e)
            }
        }
    }

    // ------------------------------------------------------------------ lifecycle

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        stopCamera()
        overlay?.release()
        overlay = null
        classifierThread?.quitSafely()
        classifierThread = null
        serviceScope.cancel()
        RecognitionBus.update {
            it.copy(serviceRunning = false, cameraActive = false, handPresent = false)
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent): IBinder? {
        super.onBind(intent)
        return null
    }

    // ------------------------------------------------------------------ notification

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply { description = getString(R.string.notification_channel_description) }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, RecognitionService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_text))
            .setSmallIcon(R.drawable.ic_hand)
            .setContentIntent(open)
            .addAction(R.drawable.ic_hand, getString(R.string.action_stop), stop)
            .setOngoing(true)
            .build()
    }

    /**
     * Enters the foreground state. Returns false (instead of crashing) when the system
     * refuses — for example when a camera foreground service is started while the app
     * is in the background on Android 12+.
     */
    private fun startForegroundCompat(): Boolean = try {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        true
    } catch (t: Throwable) {
        Log.e(TAG, "startForeground failed", t)
        RecognitionBus.update {
            it.copy(
                errorMessage = "Android blocked the camera service: open the app and start " +
                    "recognition again (${t.message ?: "background restriction"})"
            )
        }
        false
    }

    companion object {
        private const val TAG = "RecognitionService"
        const val CHANNEL_ID = "handmotion_recognition"
        const val NOTIFICATION_ID = 1001
        const val ACTION_STOP = "com.handmotion.ai.STOP"
        const val ACTION_TOGGLE = "com.handmotion.ai.TOGGLE"

        /** Rolling buffer length (frames). At ~15 fps this is ~5 seconds. */
        const val MAX_BUFFER = 75
        const val MIN_FRAMES = 8
        const val CLASSIFY_INTERVAL_MS = 250L
        const val SEQUENCE_GRACE_MS = 900L
        const val LIBRARY_RELOAD_MS = 5000L

        /** Minimum delay between camera start attempts while the service runs. */
        const val CAMERA_RETRY_MS = 3000L

        /** Colour used by the feedback overlay for built-in quick gestures. */
        const val QUICK_GESTURE_COLOR = 0xFFFFFFFF.toInt()

        fun start(context: Context) {
            val intent = Intent(context, RecognitionService::class.java)
            try {
                androidx.core.content.ContextCompat.startForegroundService(context, intent)
            } catch (t: Throwable) {
                Log.e(TAG, "Cannot start the recognition service", t)
            }
        }

        fun stop(context: Context) {
            try {
                context.startService(
                    Intent(context, RecognitionService::class.java).setAction(ACTION_STOP)
                )
            } catch (t: Throwable) {
                Log.e(TAG, "Cannot stop the recognition service", t)
            }
        }
    }
}
