package com.handmotion.ai.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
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
import com.handmotion.ai.actions.ActionStep
import com.handmotion.ai.actions.ActionType
import com.handmotion.ai.actions.SequenceEngine
import com.handmotion.ai.actions.SequenceStep
import com.handmotion.ai.camera.HandCameraController
import com.handmotion.ai.data.GestureRepository
import com.handmotion.ai.data.SettingsRepository
import com.handmotion.ai.data.SequenceRepository
import com.handmotion.ai.data.db.GestureEntity
import com.handmotion.ai.data.db.GestureSequenceEntity
import com.handmotion.ai.ml.FeatureExtractor
import com.handmotion.ai.ml.HandFrame
import com.handmotion.ai.ml.RecognitionResult
import com.handmotion.ai.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.util.concurrent.Executors

/**
 * Always-on gesture recognition.
 *
 * Runs the front camera + offline hand landmarker in a foreground service, segments the
 * landmark stream into gesture attempts, classifies them against the user's personal
 * gesture library, then executes the assigned action — or advances a multi-gesture
 * sequence.
 *
 * Recognition pipeline: frame buffer -> segment (hand appears/moves/leaves) ->
 * [FeatureExtractor] -> [GestureClassifier] -> hold-to-confirm -> action / sequence.
 */
class RecognitionService : LifecycleService(), HandCameraController.Listener {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val cameraExecutor = Executors.newSingleThreadExecutor()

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

    private val sequenceEngine = SequenceEngine(
        onCompleted = { seq -> onSequenceCompleted(seq) },
        onProgress = { seqId, step, name -> RecognitionBus.update { it.copy(sequenceProgress = "$seqId:$step:$name") } },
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
        mainHandler.post(periodicClassifier)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_STOP -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_TOGGLE -> {
                if (RecognitionBus.state.value.serviceRunning) stopSelf() else startRecognition()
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
            RecognitionBus.update { it.copy(errorMessage = "Camera permission is required for gesture recognition") }
            stopSelf()
            return
        }
        startForegroundCompat()
        startCamera()
        RecognitionBus.update { it.copy(serviceRunning = true, errorMessage = "") }
    }

    private fun startCamera() {
        if (camera?.isRunning == true) return
        val controller = HandCameraController(this, cameraExecutor)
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
        RecognitionBus.update { it.copy(cameraActive = false, handPresent = false) }
    }

    // ------------------------------------------------------------------ listener

    override fun onHandFrame(frame: HandFrame?) {
        // MediaPipe callbacks arrive on its own handler thread: hop to main so the
        // rolling buffer is only touched on one thread.
        mainHandler.post { handleFrame(frame) }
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
    }

    override fun onError(message: String) {
        RecognitionBus.update { it.copy(errorMessage = message) }
    }

    /** Called when the hand leaves the frame: classify the buffered appearance. */
    private fun onHandLost() {
        classifyNow(force = true)
    }

    /** Periodic classification while the hand is visible. */
    private val periodicClassifier = object : Runnable {
        override fun run() {
            if (camera?.isRunning == true) {
                classifyNow(force = false)
                // Pick up gestures recorded or edited while the service is running.
                if (System.currentTimeMillis() - lastLibraryReload > LIBRARY_RELOAD_MS) {
                    lastLibraryReload = System.currentTimeMillis()
                    reloadLibrary()
                }
                mainHandler.postDelayed(this, CLASSIFY_INTERVAL_MS)
            }
        }
    }

    private var lastLibraryReload = 0L

    private fun classifyNow(force: Boolean) {
        val snapshot = synchronized(buffer) { buffer.toList() }
        if (snapshot.size < MIN_FRAMES) return
        val sinceLast = System.currentTimeMillis() - lastClassifyAt
        if (!force && sinceLast < CLASSIFY_INTERVAL_MS) return
        lastClassifyAt = System.currentTimeMillis()

        classifierHandler?.post {
            val t0 = System.currentTimeMillis()
            val features = FeatureExtractor.extract(snapshot)
            val latency = System.currentTimeMillis() - t0
            if (features == null) return@post
            val classifier = runBlocking { gestures.classifier() }
            val result = classifier.classify(features)
            val elapsed = System.currentTimeMillis() - t0
            lastLatencyMs = elapsed
            mainHandler.post { handleResult(result, elapsed) }
        }
    }

    private var lastClassifyAt = 0L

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
                threshold = enabledGestures.firstOrNull { g -> g.id == result.gestureId }?.confidenceThreshold ?: 0.85f
            )
        }

        // Feed the sequence engine first: sequences take priority over single actions.
        sequenceEngine.onRecognition(result, state.handedness, System.currentTimeMillis(), enabledSequences)

        val now = System.currentTimeMillis()
        if (pendingGestureId == result.gestureId) {
            if (now - pendingSince >= minHoldMs) {
                fireGesture(result.gestureId!!, result.score, name)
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
            RecognitionBus.update { it.copy(lastAction = "$name (no action assigned)", lastActionAt = System.currentTimeMillis()) }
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
        val text = if (result.success) "${gesture.name} → $label" else "${gesture.name} → ${result.message}"
        overlay?.show(text, gesture.color)
        RecognitionBus.update { it.copy(lastAction = text, lastActionAt = System.currentTimeMillis()) }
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
        RecognitionBus.update { it.copy(lastAction = text, lastActionAt = System.currentTimeMillis(), sequenceProgress = "") }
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
        cameraExecutor.shutdown()
        serviceScope.cancel()
        RecognitionBus.update { it.copy(serviceRunning = false, cameraActive = false, handPresent = false) }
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

    private fun startForegroundCompat() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        private const val TAG = "RecognitionService"
        const val CHANNEL_ID = "handmotion_recognition"
        const val NOTIFICATION_ID = 1001
        const val ACTION_STOP = "com.handmotion.ai.STOP"
        const val ACTION_TOGGLE = "com.handmotion.ai.TOGGLE"

        /** Rolling buffer length (frames). At ~30 fps this is ~2.5 seconds. */
        const val MAX_BUFFER = 75
        const val MIN_FRAMES = 10
        const val CLASSIFY_INTERVAL_MS = 250L
        const val SEQUENCE_GRACE_MS = 900L
        const val LIBRARY_RELOAD_MS = 5000L

        fun start(context: Context) {
            val intent = Intent(context, RecognitionService::class.java)
            ContextCompatStartForegroundServiceCompat.start(context, intent)
        }

        fun stop(context: Context) {
            context.startService(
                Intent(context, RecognitionService::class.java).setAction(ACTION_STOP)
            )
        }

        private object ContextCompatStartForegroundServiceCompat {
            fun start(context: Context, intent: Intent) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            }
        }
    }
}
