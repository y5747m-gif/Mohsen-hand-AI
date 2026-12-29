package com.handmotion.ai.service

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.lifecycle.lifecycleScope
import com.handmotion.ai.R
import com.handmotion.ai.camera.CameraCoordinator
import com.handmotion.ai.camera.FaceCameraController
import com.handmotion.ai.core.GuardBus
import com.handmotion.ai.core.GuardCalibration
import com.handmotion.ai.core.GuardLevel
import com.handmotion.ai.core.GuardRuntime
import com.handmotion.ai.core.GuardSnapshot
import com.handmotion.ai.data.SettingsRepository
import com.handmotion.ai.ml.FaceFrame
import com.handmotion.ai.ml.FaceInfo
import com.handmotion.ai.ml.IntruderDirection
import com.handmotion.ai.ml.directionFrom
import com.handmotion.ai.ui.MainActivity
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Always-on Eye Guard protection.
 *
 * Runs the front camera + the offline MediaPipe face detector inside a foreground
 * service, so protection keeps working after the app is closed and over other apps.
 *
 * v2.0 restructure — what changed under the hood:
 * * extends [GuardServiceBase]: notification, wake lock and heartbeat are handled once,
 *   correctly, instead of being copy-pasted per service;
 * * **calibrated**: every threshold comes from [GuardCalibration] (the sensitivity the
 *   user picked) and is re-read live — no more hardcoded yaw limit;
 * * **observable**: it publishes a [GuardSnapshot] to [GuardBus] on every frame, so the
 *   dashboard, the pill and the notification always tell the same story;
 * * **self-healing**: heartbeat + [GuardWatchdog] bring the engine back if an OEM task
 *   killer takes the process down;
 * * **defensive**: frame analysis is wrapped, so one malformed detection can never take
 *   the whole protection down.
 */
class EyeGuardService : GuardServiceBase(), FaceCameraController.Listener {

    private var camera: FaceCameraController? = null
    private var overlay: EyeGuardOverlay? = null
    private var toneGenerator: ToneGenerator? = null
    private var vibrator: Vibrator? = null
    private var settings: SettingsRepository? = null
    private var runtime: GuardRuntime? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    /** Live calibration, replaced whenever the user changes a setting. */
    @Volatile private var calibration: GuardCalibration = GuardCalibration.DEFAULT

    private var lastThreatAt = 0L
    private var lastAlertBeepAt = 0L
    private var lastCameraAttemptAt = 0L
    private var lastAlertNotificationAt = 0L
    private var lastAlertDirection: IntruderDirection? = null
    private var lastBusPublishAt = 0L
    private var startedAtMs = 0L

    private val cameraSync = object : Runnable {
        override fun run() {
            syncCameraWithUi()
            mainHandler.postDelayed(this, CAMERA_SYNC_MS)
        }
    }

    // ------------------------------------------------------------ GuardServiceBase

    override val channelId: String get() = CHANNEL_ID
    override val notificationId: Int get() = NOTIFICATION_ID
    override val declaredForegroundServiceType: Int
        get() = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA

    override fun channelName(): String = getString(R.string.eyeguard_channel_name)
    override fun channelDescription(): String = getString(R.string.eyeguard_channel_description)

    override fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, EyeGuardService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.eyeguard_notification_title))
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_hand)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .addAction(R.drawable.ic_hand, getString(R.string.eyeguard_action_stop), stop)
            .build()
    }

    // -------------------------------------------------------------------- lifecycle

    override fun onCreate() {
        super.onCreate()
        overlay = EyeGuardOverlay(this)
        vibrator = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        runtime = GuardRuntime(this)
        val repo = SettingsRepository(this)
        settings = repo
        ensureChannel()
        lifecycleScope.launch {
            repo.guardCalibration.collectLatest { calib ->
                val previous = calibration
                calibration = calib
                if (previous.sensitivity != calib.sensitivity) {
                    Log.i(TAG, "Sensitivity changed to ${calib.sensitivity.id}")
                    // A new preset changes the confidence floor of the detector.
                    restartCamera()
                }
                if (!calib.overlayEnabled) overlay?.hide()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_STOP) {
            // Stopped from the notification: forget the "should be running" flag and
            // disarm the watchdog, otherwise it would resurrect protection in 15 min.
            runtime?.markStopped()
            GuardWatchdog.cancel(this)
            GuardBus.clear()
            stopSelf()
            return START_NOT_STICKY
        }
        startProtection()
        return START_STICKY
    }

    private fun startProtection() {
        if (!PermissionAuditHasCamera()) {
            Log.w(TAG, "Camera permission missing — protection cannot start")
            stopSelf()
            return
        }
        if (!enterForeground(getString(R.string.eyeguard_notif_starting))) {
            stopSelf()
            return
        }
        startedAtMs = runtime?.startedAt?.takeIf { it > 0L } ?: System.currentTimeMillis()
        runtime?.apply {
            enabled = true
            if (startedAt == 0L) startedAt = startedAtMs
        }
        startHeartbeat()
        acquireWakeLock("eyeguard")
        GuardWatchdog.schedule(this)
        GuardBus.publish(
            GuardSnapshot(
                level = GuardLevel.SAFE,
                running = true,
                startedAtMs = startedAtMs,
                alertsToday = runtime?.alertsToday ?: 0,
                delegate = camera?.delegateName ?: "CPU"
            )
        )
        mainHandler.removeCallbacks(cameraSync)
        mainHandler.post(cameraSync)
        startCamera()
    }

    private fun PermissionAuditHasCamera(): Boolean =
        com.handmotion.ai.core.PermissionAudit.hasCamera(this)

    private fun startCamera() {
        if (camera?.isRunning == true) return
        if (CameraCoordinator.uiCameraActive) return
        val now = System.currentTimeMillis()
        if (lastCameraAttemptAt != 0L && now - lastCameraAttemptAt < CAMERA_RETRY_MS) return
        lastCameraAttemptAt = now

        val controller = FaceCameraController(this)
        controller.listener = this
        controller.setMinDetectionConfidence(calibration.sensitivity.minConfidence)
        camera = controller
        controller.start(this)
    }

    private fun restartCamera() {
        stopCamera()
        mainHandler.postDelayed({ startCamera() }, CAMERA_RETRY_MS)
    }

    private fun stopCamera() {
        camera?.stop()
        camera = null
        lastCameraAttemptAt = 0L
    }

    private fun syncCameraWithUi() {
        val uiHasCamera = CameraCoordinator.uiCameraActive
        if (uiHasCamera && camera?.isRunning == true) {
            Log.d(TAG, "Releasing the camera to the app screen")
            stopCamera()
            overlay?.hide()
            lastAlertDirection = null
        } else if (!uiHasCamera && camera?.isRunning != true) {
            startCamera()
        }
    }

    // --------------------------------------------------------------------- listener

    override fun onFaceFrame(frame: FaceFrame) {
        try {
            analyze(frame)
        } catch (t: Throwable) {
            // A single bad frame must never take protection down.
            Log.w(TAG, "Frame analysis failed", t)
        }
    }

    override fun onStatus(status: FaceCameraController.CameraStatus) {
        publishStatus(status)
        if (System.currentTimeMillis() - lastThreatAt < calibration.sensitivity.cooldownMs) return
        updateNotificationText(
            if (status.running) {
                getString(R.string.eyeguard_notif_running, status.faceCount, status.fps.toInt())
            } else {
                getString(R.string.eyeguard_notif_running_short)
            }
        )
    }

    override fun onError(message: String) {
        Log.w(TAG, "Camera error: $message")
        GuardBus.update { it.copy(message = message, cameraReady = false) }
    }

    private fun publishStatus(status: FaceCameraController.CameraStatus) {
        val now = System.currentTimeMillis()
        if (now - lastBusPublishAt < BUS_PUBLISH_MS) return
        lastBusPublishAt = now
        GuardBus.update {
            it.copy(
                running = true,
                cameraReady = status.running,
                fps = status.fps,
                faceCount = status.faceCount,
                delegate = status.delegate,
                startedAtMs = if (it.startedAtMs == 0L) startedAtMs else it.startedAtMs,
                alertsToday = runtime?.alertsToday ?: it.alertsToday,
                message = null
            )
        }
    }

    // --------------------------------------------------------------------- analysis

    private fun analyze(frame: FaceFrame) {
        val faces = frame.faces
        val now = System.currentTimeMillis()
        val active = calibration
        val cooldown = active.sensitivity.cooldownMs

        if (faces.isEmpty()) {
            if (now - lastThreatAt < cooldown) {
                showOverlay(EyeGuardOverlay.State.ALERT, 0, lastAlertDirection?.labelAr, active)
                GuardBus.update { it.copy(level = GuardLevel.ALERT, faceCount = 0) }
            } else {
                showOverlay(EyeGuardOverlay.State.SAFE, 0, null, active)
                lastAlertDirection = null
                GuardBus.update {
                    it.copy(level = GuardLevel.SAFE, faceCount = 0, directionLabel = null)
                }
            }
            return
        }

        // Owner = largest face (same rule as the web UI).
        val ownerIdx = faces.indices.maxByOrNull { faces[it].area } ?: 0
        val owner = faces[ownerIdx]
        val ownerArea = owner.area.coerceAtLeast(0.0001f)

        var threatFace: FaceInfo? = null
        var threatRatio = 0f
        var nearbyFace: FaceInfo? = null
        var nearbyRatio = 0f

        for (i in faces.indices) {
            if (i == ownerIdx) continue
            val face = faces[i]
            val ratio = face.area / ownerArea
            if (ratio < active.sensitivity.smallFaceRatio) {
                if (nearbyFace == null) {
                    nearbyFace = face
                    nearbyRatio = ratio
                }
                continue
            }
            if (face.isLookingAtScreen(active.sensitivity.yawLimit)) {
                if (threatFace == null || face.area > threatFace!!.area) {
                    threatFace = face
                    threatRatio = ratio
                }
            } else if (nearbyFace == null) {
                nearbyFace = face
                nearbyRatio = ratio
            }
        }

        fun label(face: FaceInfo, ratio: Float): Pair<IntruderDirection, String> {
            val dir = face.directionFrom(owner, ratio)
            val far = if (ratio < FAR_RATIO) getString(R.string.guard_far_suffix) else ""
            return dir to "${dir.labelAr}$far"
        }

        when {
            threatFace != null -> {
                lastThreatAt = now
                val (dir, text) = label(threatFace!!, threatRatio)
                showOverlay(EyeGuardOverlay.State.ALERT, faces.size, text, active)
                if (active.soundEnabled || active.vibrationEnabled) alertUser(now, active)
                if (active.threatNotificationEnabled) notifyThreat(dir, text, now)
                runtime?.incrementAlerts()
                GuardBus.update {
                    it.copy(
                        level = GuardLevel.ALERT,
                        faceCount = faces.size,
                        directionLabel = text,
                        lastAlertAtMs = now,
                        alertsToday = runtime?.alertsToday ?: it.alertsToday
                    )
                }
            }
            now - lastThreatAt < cooldown -> {
                val held = lastAlertDirection
                showOverlay(EyeGuardOverlay.State.ALERT, faces.size, held?.labelAr, active)
                GuardBus.update {
                    it.copy(
                        level = GuardLevel.ALERT,
                        faceCount = faces.size,
                        directionLabel = held?.labelAr
                    )
                }
            }
            nearbyFace != null -> {
                val (_, text) = label(nearbyFace!!, nearbyRatio)
                showOverlay(EyeGuardOverlay.State.WARN, faces.size, text, active)
                lastAlertDirection = null
                GuardBus.update {
                    it.copy(level = GuardLevel.WARN, faceCount = faces.size, directionLabel = text)
                }
            }
            else -> {
                showOverlay(EyeGuardOverlay.State.SAFE, faces.size, null, active)
                lastAlertDirection = null
                GuardBus.update {
                    it.copy(level = GuardLevel.SAFE, faceCount = faces.size, directionLabel = null)
                }
            }
        }
    }

    private fun showOverlay(
        state: EyeGuardOverlay.State,
        faceCount: Int,
        direction: String?,
        active: GuardCalibration
    ) {
        if (!active.overlayEnabled) return
        overlay?.show(state, faceCount, direction)
    }

    /**
     * Posts a heads-up threat notification naming the intruder's direction.
     * Throttled: at most once per [ALERT_NOTIFICATION_MS], or immediately when the
     * direction changes.
     */
    private fun notifyThreat(direction: IntruderDirection, label: String, now: Long) {
        val directionChanged = direction != lastAlertDirection
        lastAlertDirection = direction
        if (!directionChanged && now - lastAlertNotificationAt < ALERT_NOTIFICATION_MS) return
        lastAlertNotificationAt = now
        updateNotificationText(getString(R.string.eyeguard_notif_threat, label))
    }

    /** Beep + vibrate on a real threat, throttled so it does not buzz non-stop. */
    private fun alertUser(now: Long, active: GuardCalibration) {
        if (now - lastAlertBeepAt < ALERT_BEEP_MS) return
        lastAlertBeepAt = now
        if (active.soundEnabled) {
            try {
                val tone = toneGenerator ?: ToneGenerator(AudioManager.STREAM_ALARM, 70).also {
                    toneGenerator = it
                }
                tone.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 350)
            } catch (t: Throwable) {
                Log.w(TAG, "Alert tone failed", t)
            }
        }
        if (!active.vibrationEnabled) return
        try {
            val v = vibrator ?: return
            if (!v.hasVibrator()) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                v.vibrate(VibrationEffect.createOneShot(180L, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                v.vibrate(180L)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Vibration failed", t)
        }
    }

    // ---------------------------------------------------------------------- cleanup

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        stopCamera()
        overlay?.release()
        overlay = null
        try {
            toneGenerator?.release()
        } catch (t: Throwable) {
            // already released
        }
        toneGenerator = null
        GuardBus.clear()
        super.onDestroy()
    }

    override fun onBind(intent: Intent): IBinder? {
        super.onBind(intent)
        return null
    }

    companion object {
        private const val TAG = "EyeGuardService"
        const val CHANNEL_ID = "eyeguard_protection"
        const val NOTIFICATION_ID = 2001
        const val ACTION_STOP = "com.handmotion.ai.EYEGUARD_STOP"

        /** How often the service checks whether the app screen owns the camera. */
        const val CAMERA_SYNC_MS = 500L

        /** Minimum delay between camera start attempts while the service runs. */
        const val CAMERA_RETRY_MS = 3000L

        /** Minimum gap between alert beeps while a threat persists. */
        const val ALERT_BEEP_MS = 2500L

        /** A face smaller than this fraction of the owner counts as "far away". */
        const val FAR_RATIO = 0.35f

        /** Minimum gap between threat notifications with an unchanged direction. */
        const val ALERT_NOTIFICATION_MS = 8_000L

        /** At most this often is the shared state refreshed (UI only needs ~2 Hz). */
        const val BUS_PUBLISH_MS = 250L

        /** Starts the engine. Returns false when the platform refuses the start. */
        fun start(context: Context): Boolean = try {
            androidx.core.content.ContextCompat.startForegroundService(
                context, Intent(context, EyeGuardService::class.java)
            )
            true
        } catch (t: Throwable) {
            Log.e(TAG, "Cannot start the Eye Guard service", t)
            false
        }

        fun stop(context: Context) {
            try {
                context.startService(
                    Intent(context, EyeGuardService::class.java).setAction(ACTION_STOP)
                )
            } catch (t: Throwable) {
                // Service already gone: make sure the runtime flag is not left set.
                GuardRuntime(context).markStopped()
                Log.e(TAG, "Cannot stop the Eye Guard service", t)
            }
        }
    }
}
