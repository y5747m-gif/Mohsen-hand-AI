package com.handmotion.ai.service

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import com.handmotion.ai.core.GuardRuntime

/**
 * Self-healing for background protection.
 *
 * Foreground services are *not* immortal: Samsung/Xiaomi/Oppo task killers, Android's
 * own low-memory handling and even a crash inside the camera pipeline can take the guard
 * down while the user believes they are protected. That silent failure was the single
 * biggest correctness gap in v1.x.
 *
 * The contract is now explicit:
 * * the service writes a heartbeat every 30 s ([GuardServiceBase]);
 * * an AlarmManager alarm re-checks every [INTERVAL_MS], even in Doze
 *   (`setAndAllowWhileIdle`), and restarts the service when the heartbeat is stale;
 * * the alarm is (re)armed when protection starts, after a reboot and on task removal.
 *
 * The runtime flag makes the check safe: if the user turned protection off — or the
 * system refused the restart — nothing is resurrected.
 */
object GuardWatchdog {

    private const val TAG = "GuardWatchdog"
    private const val REQUEST_CODE = 4107

    /** Check interval. Cheap (one prefs read) and well inside the Doze budget. */
    const val INTERVAL_MS = 15L * 60L * 1000L

    fun schedule(context: Context) {
        val app = context.applicationContext
        if (!GuardRuntime(app).enabled) return
        val alarms = app.getSystemService(AlarmManager::class.java) ?: return
        val triggerAt = System.currentTimeMillis() + INTERVAL_MS
        val operation = pendingIntent(app) ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, operation)
            } else {
                @Suppress("DEPRECATION")
                alarms.set(AlarmManager.RTC_WAKEUP, triggerAt, operation)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "Could not schedule the watchdog alarm", t)
        }
    }

    fun cancel(context: Context) {
        val app = context.applicationContext
        val alarms = app.getSystemService(AlarmManager::class.java) ?: return
        try {
            pendingIntent(app)?.let { alarms.cancel(it) }
        } catch (t: Throwable) {
            Log.w(TAG, "Could not cancel the watchdog alarm", t)
        }
    }

    /**
     * The watchdog body: restart only when protection is supposed to be on and the
     * heartbeat went stale. Always re-arms the next check.
     */
    fun checkAndRestart(context: Context) {
        val app = context.applicationContext
        val runtime = GuardRuntime(app)
        if (!runtime.enabled) return
        if (runtime.looksStalled()) {
            Log.w(TAG, "Protection looks stalled — restarting the service")
            // Claim the heartbeat before starting so a failed start is not retried in a
            // tight loop by the next alarm.
            runtime.heartbeatAt = System.currentTimeMillis()
            EyeGuardService.start(app)
        }
        schedule(app)
    }

    private fun pendingIntent(context: Context): PendingIntent? = try {
        PendingIntent.getBroadcast(
            context,
            REQUEST_CODE,
            Intent(context, GuardWatchdogReceiver::class.java)
                .setAction(ACTION_CHECK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    } catch (t: Throwable) {
        Log.w(TAG, "Could not build the watchdog PendingIntent", t)
        null
    }

    const val ACTION_CHECK = "com.handmotion.ai.action.GUARD_WATCHDOG_CHECK"
}

/** Receives the watchdog alarm (registered in the manifest, not exported). */
class GuardWatchdogReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        try {
            GuardWatchdog.checkAndRestart(context)
        } catch (t: Throwable) {
            Log.w("GuardWatchdogReceiver", "Watchdog check failed", t)
        } finally {
            pending.finish()
        }
    }
}
