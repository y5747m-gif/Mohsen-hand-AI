package com.handmotion.ai.core

import android.content.Context

/**
 * Small, **synchronous** store for the protection engine's runtime state.
 *
 * Deliberately not DataStore: [GuardWatchdog] and [BootReceiver] run inside broadcast
 * receivers that must decide within a couple of milliseconds whether the service is
 * supposed to be up, and whether it is still alive. A prefs file is the right tool for
 * "is the engine running and when did it last check in"; user-facing settings stay in
 * DataStore ([com.handmotion.ai.data.SettingsRepository]).
 */
class GuardRuntime(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** The user asked for protection; the service should be running (survives process death). */
    var enabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_ENABLED, value).apply()

    /** Last moment the service proved it was alive (heartbeat). */
    var heartbeatAt: Long
        get() = prefs.getLong(KEY_HEARTBEAT, 0L)
        set(value) = prefs.edit().putLong(KEY_HEARTBEAT, value).apply()

    /** When the current protection session started. */
    var startedAt: Long
        get() = prefs.getLong(KEY_STARTED_AT, 0L)
        set(value) = prefs.edit().putLong(KEY_STARTED_AT, value).apply()

    /** Alerts raised today (day bucket + counter, so the dashboard can show a real number). */
    var alertsToday: Int
        get() = if (prefs.getLong(KEY_ALERT_DAY, 0L) == todayKey()) {
            prefs.getInt(KEY_ALERTS, 0)
        } else {
            0
        }
        private set(value) = prefs.edit()
            .putLong(KEY_ALERT_DAY, todayKey())
            .putInt(KEY_ALERTS, value)
            .apply()

    fun incrementAlerts() {
        alertsToday = alertsToday + 1
    }

    fun resetAlerts() {
        alertsToday = 0
    }

    /**
     * True when the engine claims to be enabled but has not checked in recently — the
     * case the watchdog exists for (OEM task killers, low-memory kills, crash).
     */
    fun looksStalled(nowMs: Long = System.currentTimeMillis()): Boolean =
        enabled && (heartbeatAt == 0L || nowMs - heartbeatAt > STALL_AFTER_MS)

    /** Called on a clean stop so the watchdog does not resurrect a disabled engine. */
    fun markStopped() {
        enabled = false
        heartbeatAt = 0L
        startedAt = 0L
    }

    fun markStarted() {
        enabled = true
        startedAt = System.currentTimeMillis()
        heartbeatAt = System.currentTimeMillis()
    }

    private fun todayKey(): Long = System.currentTimeMillis() / DAY_MS

    companion object {
        private const val FILE = "guard_runtime"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_HEARTBEAT = "heartbeat_at"
        private const val KEY_STARTED_AT = "started_at"
        private const val KEY_ALERTS = "alerts"
        private const val KEY_ALERT_DAY = "alerts_day"
        private const val DAY_MS = 24L * 60L * 60L * 1000L

        /** The service heartbeats every 30 s; three missed beats means it is gone. */
        const val STALL_AFTER_MS = 90_000L
    }
}
