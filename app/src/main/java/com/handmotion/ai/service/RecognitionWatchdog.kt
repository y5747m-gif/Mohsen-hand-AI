package com.handmotion.ai.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.handmotion.ai.data.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Keeps the background recognition service alive across process kills.
 *
 * Android (and the aggressive battery optimizers on many phones) can stop an app's
 * process while it is in the background, which kills the foreground recognition
 * service with it. `START_STICKY` alone does not guarantee a restart, so this
 * watchdog schedules a periodic system alarm instead: the alarm fires in the
 * system process, wakes the app up, and the receiver re-starts the recognition
 * service whenever the user still has it enabled.
 *
 * The alarm is a one-shot chain: each wake-up re-arms the next one, so the
 * watchdog keeps running until the service is stopped deliberately
 * ([RecognitionService] disarms it then).
 */
object RecognitionWatchdog {

    private const val TAG = "RecognitionWatchdog"

    /** How often the watchdog checks whether recognition is still running. */
    const val WATCHDOG_INTERVAL_MS = 60_000L

    /** Action of the internal alarm intent. */
    const val ACTION_WATCHDOG = "com.handmotion.ai.WATCHDOG"

    /** Request code used for the pending intent. */
    private const val REQUEST_CODE = 7311

    /** Arms the periodic watchdog alarm (idempotent). */
    fun arm(context: Context) {
        val appContext = context.applicationContext
        val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val triggerAt = System.currentTimeMillis() + WATCHDOG_INTERVAL_MS
        val pendingIntent = pendingIntent(appContext)
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                alarmManager.setExactAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent
                )
            } else {
                @Suppress("DEPRECATION")
                alarmManager.set(AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent)
            }
            Log.d(TAG, "Watchdog armed, next check in ${WATCHDOG_INTERVAL_MS / 1000}s")
        } catch (t: Throwable) {
            // Some OEMs block exact alarms without the SCHEDULE_EXACT_ALARM
            // permission; fall back to an inexact alarm, which still fires.
            Log.w(TAG, "Exact watchdog alarm rejected, falling back to inexact", t)
            try {
                alarmManager.setAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP, triggerAt, pendingIntent
                )
            } catch (t2: Throwable) {
                Log.e(TAG, "Could not arm watchdog at all", t2)
            }
        }
    }

    /** Cancels the watchdog alarm. Safe to call when it is not armed. */
    fun disarm(context: Context) {
        val appContext = context.applicationContext
        val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        try {
            alarmManager.cancel(pendingIntent(appContext))
            Log.d(TAG, "Watchdog disarmed")
        } catch (t: Throwable) {
            Log.w(TAG, "Could not disarm watchdog", t)
        }
    }

    private fun pendingIntent(context: Context): PendingIntent {
        val intent = Intent(context, WatchdogReceiver::class.java)
            .setAction(ACTION_WATCHDOG)
        return PendingIntent.getBroadcast(
            context, REQUEST_CODE, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }
}

/**
 * Receives the watchdog alarm and restarts the recognition service when the user
 * still has it enabled. Runs even after the app process was killed, because the
 * alarm is delivered by the system.
 */
class WatchdogReceiver : android.content.BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != RecognitionWatchdog.ACTION_WATCHDOG) return

        val appContext = context.applicationContext
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            var keepAlive = false
            try {
                val settings = SettingsRepository(appContext)
                if (settings.serviceEnabled.first()) {
                    // The process may have been killed while in the background:
                    // startForegroundService is allowed from an alarm wake-up.
                    Log.d(TAG, "Watchdog: restarting recognition service")
                    RecognitionService.start(appContext)
                    keepAlive = true
                } else {
                    Log.d(TAG, "Watchdog: recognition disabled, stopping watchdog")
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Watchdog could not restart recognition", t)
                keepAlive = true
            } finally {
                pending.finish()
                // Only keep the watchdog armed while recognition is enabled, so a
                // deliberately stopped service does not waste battery on alarms.
                if (keepAlive) RecognitionWatchdog.arm(appContext)
                else RecognitionWatchdog.disarm(appContext)
            }
        }
    }

    private companion object {
        const val TAG = "WatchdogReceiver"
    }
}
