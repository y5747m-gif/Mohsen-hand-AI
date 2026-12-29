package com.handmotion.ai.core

import android.content.Context
import android.util.Log
import com.handmotion.ai.service.EyeGuardService
import com.handmotion.ai.service.GuardWatchdog

/**
 * The only supported way to start or stop background protection.
 *
 * Keeping this in one place is what makes the engine's life cycle trustworthy:
 * the foreground service, the persisted "should be running" flag, the runtime heartbeat
 * and the watchdog alarm are always changed together. The old build flipped a DataStore
 * boolean from the activity and called the service separately, so those two could drift
 * apart (service running with the switch off — or switch on with nothing running).
 */
object GuardController {

    private const val TAG = "GuardController"

    /** Starts protection and remembers that it should stay on (boot / watchdog restore it). */
    fun start(context: Context): Boolean {
        if (!PermissionAudit.canProtect(context)) {
            Log.w(TAG, "Refusing to start protection without the camera permission")
            return false
        }
        val app = context.applicationContext
        GuardRuntime(app).apply {
            enabled = true
            heartbeatAt = System.currentTimeMillis()
        }
        val started = EyeGuardService.start(app)
        if (started) {
            GuardWatchdog.schedule(app)
        } else {
            // The system refused a camera foreground service (rare, Android 12+ background
            // start). The watchdog retries as soon as the app is in the foreground again.
            GuardWatchdog.schedule(app)
        }
        return started
    }

    /** Stops protection for good: no watchdog resurrection until the user asks again. */
    fun stop(context: Context) {
        val app = context.applicationContext
        GuardRuntime(app).markStopped()
        GuardWatchdog.cancel(app)
        EyeGuardService.stop(app)
        GuardBus.clear()
    }

    fun isEnabled(context: Context): Boolean = GuardRuntime(context).enabled

    /** Restarts the engine (used after a calibration change and by the watchdog). */
    fun restart(context: Context) {
        if (!GuardRuntime(context).enabled) return
        EyeGuardService.stop(context.applicationContext)
        EyeGuardService.start(context.applicationContext)
    }
}
