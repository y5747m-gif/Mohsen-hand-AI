package com.handmotion.ai.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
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
import androidx.lifecycle.LifecycleService
import com.handmotion.ai.R
import com.handmotion.ai.camera.CameraCoordinator
import com.handmotion.ai.camera.FaceCameraController
import com.handmotion.ai.ml.FaceFrame
import com.handmotion.ai.ml.FaceInfo
import com.handmotion.ai.ml.IntruderDirection
import com.handmotion.ai.ml.directionFrom
import com.handmotion.ai.ui.MainActivity

/**
 * Always-on Eye Guard protection.
 *
 * Runs the front camera + offline MediaPipe face detector in a **foreground service**
 * so protection keeps working after the app is closed and over other apps — the exact
 * thing the WebView UI cannot do (the page, and its camera stream, die with the
 * activity).
 *
 * What it does, frame by frame:
 * 1. detects faces with the bundled BlazeFace model (fully offline);
 * 2. treats the largest face as the owner (same rule as the web app);
 * 3. checks every other face with the same gaze geometry (nose vs. eye midpoint);
 * 4. reports the state on a floating pill over other apps (🛡️ آمن / ⚠️ تنبيه / 🚨 خطر)
 *    **including the intruder's direction relative to the owner** (خلفك · على يمينك ·
 *    على يسارك · فوقك · أسفل منك), beeps + vibrates, and posts a direction-named
 *    notification on a real threat.
 *
 * The camera is shared with the WebView UI through [CameraCoordinator]: while the app
 * screen is open the service releases the camera so the in-app preview works, and it
 * takes the camera back the moment the screen goes away.
 */
class EyeGuardService : LifecycleService(), FaceCameraController.Listener {

    private var camera: FaceCameraController? = null
    private var overlay: EyeGuardOverlay? = null
    private var toneGenerator: ToneGenerator? = null
    private var vibrator: Vibrator? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    /** Sensitivity from the web app: yaw limit for "looking at the screen". */
    private var yawLimit = 0.45f

    /** Last threat time — the alert is held for a cooldown after the threat leaves. */
    private var lastThreatAt = 0L
    private var lastAlertBeepAt = 0L
    private var lastCameraAttemptAt = 0L
    private var lastStatusText = ""
    private var lastAlertNotificationAt = 0L
    private var lastAlertDirection: IntruderDirection? = null

    /** Polls the UI camera flag so the service yields/takes the camera automatically. */
    private val cameraSync = object : Runnable {
        override fun run() {
            syncCameraWithUi()
            mainHandler.postDelayed(this, CAMERA_SYNC_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        overlay = EyeGuardOverlay(this)
        vibrator = getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        startProtection()
        return START_STICKY
    }

    private fun hasCameraPermission(): Boolean =
        androidx.core.content.ContextCompat.checkSelfPermission(
            this, android.Manifest.permission.CAMERA
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED

    private fun startProtection() {
        if (!hasCameraPermission()) {
            Log.w(TAG, "Camera permission missing — protection cannot start")
            stopSelf()
            return
        }
        if (!startForegroundCompat()) {
            stopSelf()
            return
        }
        mainHandler.removeCallbacks(cameraSync)
        mainHandler.post(cameraSync)
        startCamera()
    }

    private fun startCamera() {
        if (camera?.isRunning == true) return
        // The WebView preview owns the camera while the app screen is open.
        if (CameraCoordinator.uiCameraActive) return
        // Do not spin on a permanently failing camera (busy device, policy): try at
        // most once every few seconds.
        val now = System.currentTimeMillis()
        if (lastCameraAttemptAt != 0L && now - lastCameraAttemptAt < CAMERA_RETRY_MS) return
        lastCameraAttemptAt = now

        val controller = FaceCameraController(this)
        controller.listener = this
        camera = controller
        // Analysis only — nothing is drawn on screen in the background.
        controller.start(this)
    }

    private fun stopCamera() {
        camera?.stop()
        camera = null
        lastCameraAttemptAt = 0L
    }

    /** Releases the camera while the app screen previews it, takes it back afterwards. */
    private fun syncCameraWithUi() {
        val uiHasCamera = CameraCoordinator.uiCameraActive
        if (uiHasCamera && camera?.isRunning == true) {
            Log.d(TAG, "Releasing the camera to the app screen")
            stopCamera()
            // The in-app screen shows its own status; a stale pill would lie.
            overlay?.hide()
            lastAlertDirection = null
        } else if (!uiHasCamera && camera?.isRunning != true) {
            startCamera()
        }
    }

    // ------------------------------------------------------------------ listener

    override fun onFaceFrame(frame: FaceFrame) {
        analyze(frame)
    }

    override fun onStatus(status: FaceCameraController.CameraStatus) {
        // While a threat (or its cooldown) is active the notification carries the
        // threat + direction text — don't overwrite it with the routine status line.
        if (System.currentTimeMillis() - lastThreatAt < THREAT_COOLDOWN_MS) return
        val text = if (status.running) {
            "🛡️ الحماية تعمل · ${status.faceCount} وجه · ${status.fps.toInt()} إطار/ث"
        } else {
            "🛡️ الحماية تعمل"
        }
        if (text != lastStatusText) {
            lastStatusText = text
            updateNotification(text)
        }
    }

    override fun onError(message: String) {
        Log.w(TAG, "Camera error: $message")
        // The sync loop retries the camera; nothing to do here.
    }

    // ------------------------------------------------------------------ analysis

    private fun analyze(frame: FaceFrame) {
        val faces = frame.faces
        val now = System.currentTimeMillis()

        if (faces.isEmpty()) {
            // No face in frame: keep the alert for the cooldown, then go safe.
            if (now - lastThreatAt < THREAT_COOLDOWN_MS) {
                overlay?.show(
                    EyeGuardOverlay.State.ALERT, 0,
                    lastAlertDirection?.labelAr
                )
            } else {
                overlay?.show(EyeGuardOverlay.State.SAFE, 0)
                lastAlertDirection = null
            }
            return
        }

        // Owner = largest face (same rule as the web app).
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
            // A very small/far second face is only a warning, not an alert.
            if (ratio < SMALL_FACE_RATIO) {
                if (nearbyFace == null) {
                    nearbyFace = face
                    nearbyRatio = ratio
                }
                continue
            }
            if (face.isLookingAtScreen(yawLimit)) {
                // Keep the most prominent threat (largest area) for the direction.
                if (threatFace == null || face.area > threatFace!!.area) {
                    threatFace = face
                    threatRatio = ratio
                }
            } else if (nearbyFace == null) {
                nearbyFace = face
                nearbyRatio = ratio
            }
        }

        fun directionLabel(face: FaceInfo, ratio: Float): Pair<IntruderDirection, String> {
            val dir = face.directionFrom(owner, ratio)
            val far = if (ratio < FAR_RATIO) " من بعيد" else ""
            return dir to "${dir.labelAr}$far"
        }

        when {
            threatFace != null -> {
                lastThreatAt = now
                val (dir, label) = directionLabel(threatFace!!, threatRatio)
                overlay?.show(EyeGuardOverlay.State.ALERT, faces.size, label)
                alertUser(now)
                notifyThreat(dir, label, now)
            }
            now - lastThreatAt < THREAT_COOLDOWN_MS -> {
                // Hold the alert briefly after the threat disappears (web app parity),
                // keeping the last known direction on screen.
                val held = lastAlertDirection
                overlay?.show(
                    EyeGuardOverlay.State.ALERT, faces.size,
                    held?.labelAr
                )
            }
            nearbyFace != null -> {
                val (_, label) = directionLabel(nearbyFace!!, nearbyRatio)
                overlay?.show(EyeGuardOverlay.State.WARN, faces.size, label)
                lastAlertDirection = null
            }
            else -> {
                overlay?.show(EyeGuardOverlay.State.SAFE, faces.size)
                lastAlertDirection = null
            }
        }
    }

    /**
     * Posts a heads-up threat notification naming the intruder's direction.
     * Throttled: at most once per [ALERT_NOTIFICATION_MS], or immediately when the
     * direction changes — the pill already carries the live state.
     */
    private fun notifyThreat(direction: IntruderDirection, label: String, now: Long) {
        val directionChanged = direction != lastAlertDirection
        lastAlertDirection = direction
        if (!directionChanged && now - lastAlertNotificationAt < ALERT_NOTIFICATION_MS) return
        lastAlertNotificationAt = now
        lastStatusText = ""
        updateNotification("🚨 متطفل $label ينظر إلى شاشتك — ${direction.labelEn}")
    }

    /** Beep + vibrate on a real threat, throttled so it does not buzz non-stop. */
    private fun alertUser(now: Long) {
        if (now - lastAlertBeepAt < ALERT_BEEP_MS) return
        lastAlertBeepAt = now
        try {
            val tone = toneGenerator ?: ToneGenerator(AudioManager.STREAM_ALARM, 70).also {
                toneGenerator = it
            }
            tone.startTone(ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 350)
        } catch (t: Throwable) {
            Log.w(TAG, "Alert tone failed", t)
        }
        try {
            val v = vibrator ?: return
            if (v.hasVibrator()) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    v.vibrate(VibrationEffect.createOneShot(180L, VibrationEffect.DEFAULT_AMPLITUDE))
                } else {
                    @Suppress("DEPRECATION")
                    v.vibrate(180L)
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Vibration failed", t)
        }
    }

    // ------------------------------------------------------------------ lifecycle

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
                getString(R.string.eyeguard_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply { description = getString(R.string.eyeguard_channel_description) }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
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
            .addAction(R.drawable.ic_hand, getString(R.string.eyeguard_action_stop), stop)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        try {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            nm.notify(NOTIFICATION_ID, buildNotification(text))
        } catch (t: Throwable) {
            Log.w(TAG, "Notification update failed", t)
        }
    }

    /**
     * Enters the foreground state. Returns false (instead of crashing) when the system
     * refuses — for example when a camera foreground service is started while the app
     * is in the background on Android 12+.
     */
    private fun startForegroundCompat(): Boolean = try {
        val notification = buildNotification("🛡️ الحماية تعمل")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        true
    } catch (t: Throwable) {
        Log.e(TAG, "startForeground failed", t)
        false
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

        /** Alert is held this long after the threat leaves the frame (web app parity). */
        const val THREAT_COOLDOWN_MS = 2000L

        /** Minimum gap between alert beeps while a threat persists. */
        const val ALERT_BEEP_MS = 2500L

        /** A second face smaller than this fraction of the owner is only a warning. */
        const val SMALL_FACE_RATIO = 0.10f

        /** A face smaller than this fraction of the owner counts as "far away". */
        const val FAR_RATIO = 0.35f

        /** Minimum gap between threat notifications with an unchanged direction. */
        const val ALERT_NOTIFICATION_MS = 8_000L

        fun start(context: Context) {
            val intent = Intent(context, EyeGuardService::class.java)
            try {
                androidx.core.content.ContextCompat.startForegroundService(context, intent)
            } catch (t: Throwable) {
                Log.e(TAG, "Cannot start the Eye Guard service", t)
            }
        }

        fun stop(context: Context) {
            try {
                context.startService(
                    Intent(context, EyeGuardService::class.java).setAction(ACTION_STOP)
                )
            } catch (t: Throwable) {
                Log.e(TAG, "Cannot stop the Eye Guard service", t)
            }
        }
    }
}
