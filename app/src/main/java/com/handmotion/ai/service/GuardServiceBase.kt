package com.handmotion.ai.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import androidx.lifecycle.LifecycleService
import com.handmotion.ai.core.GuardRuntime

/**
 * Shared skeleton for every always-on guard service.
 *
 * A foreground service on modern Android is a minefield: the notification channel must
 * exist before the first `startForeground`, the call needs a foreground-service *type*
 * from API 29, it can legitimately throw from API 31+ when the app is in the background,
 * and the process still gets killed by aggressive OEM battery managers. Every one of
 * those cases used to be handled (or forgotten) separately in each service.
 *
 * [GuardServiceBase] centralises them:
 * * channel creation, idempotent;
 * * [enterForeground] — never throws, returns false and lets the caller stop cleanly;
 * * wake-lock handling with automatic renewal (a partial lock alone expires, and a lock
 *   that leaks drains the battery — both are handled here);
 * * a **heartbeat** every [HEARTBEAT_MS] that [GuardWatchdog] uses to tell "running" from
 *   "was killed by the system".
 */
abstract class GuardServiceBase : LifecycleService() {

    /** Notification channel id of the concrete service. */
    protected abstract val channelId: String

    /** Stable notification id of the concrete service. */
    protected abstract val notificationId: Int

    /**
     * `ServiceInfo.FOREGROUND_SERVICE_TYPE_*` the manifest declares for this service.
     * Named `declaredForegroundServiceType` on purpose: `foregroundServiceType` would
     * clash with `Service.getForegroundServiceType()` (API 29+).
     */
    protected abstract val declaredForegroundServiceType: Int

    /** Channel name / description shown in the system settings. */
    protected abstract fun channelName(): String
    protected abstract fun channelDescription(): String

    /** Builds the ongoing notification with the given status line. */
    protected abstract fun buildNotification(text: String): Notification

    private var wakeLock: PowerManager.WakeLock? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var beating = false
    private var lastNotificationText: String? = null

    private val heartbeatTask = object : Runnable {
        override fun run() {
            beat()
            mainHandler.postDelayed(this, HEARTBEAT_MS)
        }
    }

    protected fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(channelId) != null) return
        val channel = NotificationChannel(
            channelId,
            channelName(),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = channelDescription()
            setShowBadge(false)
            enableVibration(false)
        }
        manager.createNotificationChannel(channel)
    }

    /**
     * Enters the foreground state.
     *
     * Returns `false` instead of throwing when the platform refuses (e.g. a camera
     * foreground service started from the background on Android 12+); the caller should
     * then stop itself rather than keep a half-started service alive.
     */
    protected fun enterForeground(text: String): Boolean = try {
        ensureChannel()
        val notification = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(notificationId, notification, declaredForegroundServiceType)
        } else {
            startForeground(notificationId, notification)
        }
        lastNotificationText = text
        true
    } catch (t: Throwable) {
        Log.e(TAG, "startForeground failed for ${javaClass.simpleName}", t)
        false
    }

    /** Updates the ongoing notification, skipping no-op updates. */
    protected fun updateNotificationText(text: String) {
        if (text == lastNotificationText) return
        lastNotificationText = text
        try {
            val manager = getSystemService(NotificationManager::class.java) ?: return
            manager.notify(notificationId, buildNotification(text))
        } catch (t: Throwable) {
            Log.w(TAG, "Notification update failed", t)
        }
    }

    /** Starts the periodic heartbeat used by [GuardWatchdog]. Idempotent. */
    protected fun startHeartbeat() {
        if (beating) return
        beating = true
        beat()
        mainHandler.postDelayed(heartbeatTask, HEARTBEAT_MS)
    }

    protected fun stopHeartbeat() {
        beating = false
        mainHandler.removeCallbacks(heartbeatTask)
    }

    private fun beat() {
        try {
            GuardRuntime(this).heartbeatAt = System.currentTimeMillis()
        } catch (t: Throwable) {
            Log.w(TAG, "Heartbeat failed", t)
        }
    }

    /**
     * Keeps the CPU awake for camera work while the screen is off.
     *
     * Acquired **with a timeout** and renewed, so a crash can never leave a permanent
     * wake lock behind (the classic "this app drained my battery overnight" bug).
     */
    protected fun acquireWakeLock(tag: String) {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            val lock = wakeLock ?: pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "YallaYaHashari:$tag"
            ).apply { setReferenceCounted(false) }
            wakeLock = lock
            if (!lock.isHeld) lock.acquire(WAKE_LOCK_TIMEOUT_MS)
        } catch (t: Throwable) {
            Log.w(TAG, "Wake lock failed", t)
        }
    }

    protected fun releaseWakeLock() {
        try {
            val lock = wakeLock ?: return
            if (lock.isHeld) lock.release()
        } catch (t: Throwable) {
            Log.w(TAG, "Wake lock release failed", t)
        } finally {
            wakeLock = null
        }
    }

    /**
     * The task was swiped away. A camera foreground service must survive that (the user
     * expects protection to continue), and if the platform does kill us the watchdog is
     * already armed to bring the engine back.
     */
    override fun onTaskRemoved(rootIntent: android.content.Intent?) {
        GuardWatchdog.schedule(this)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        stopHeartbeat()
        releaseWakeLock()
        mainHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    companion object {
        private const val TAG = "GuardServiceBase"

        /** Heartbeat period; the watchdog tolerates [GuardRuntime.STALL_AFTER_MS]. */
        const val HEARTBEAT_MS = 30_000L

        private const val WAKE_LOCK_TIMEOUT_MS = 10L * 60L * 1000L
    }
}
