package com.handmotion.ai.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import com.handmotion.ai.core.GuardRuntime
import com.handmotion.ai.data.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Restores both engines after a reboot.
 *
 * v2.0: the Eye Guard path now goes through the same runtime flag + watchdog as the rest
 * of the app, so "enabled" and "actually running" can no longer disagree after a restart.
 */
class BootReceiver : BroadcastReceiver() {

    private companion object {
        const val TAG = "BootReceiver"
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != "android.intent.action.QUICKBOOT_POWERON"
        ) return
        val appContext = context.applicationContext
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            try {
                val settings = SettingsRepository(appContext)
                if (settings.serviceEnabled.first()) {
                    // Android 12+ may refuse a camera foreground service from the
                    // background (right after boot). Never let that crash the app.
                    ContextCompat.startForegroundService(
                        appContext, Intent(appContext, RecognitionService::class.java)
                    )
                }
                if (settings.eyeGuardEnabled.first()) {
                    val runtime = GuardRuntime(appContext)
                    runtime.markStarted()
                    EyeGuardService.start(appContext)
                    GuardWatchdog.schedule(appContext)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Could not restart services after boot", t)
            } finally {
                pending.finish()
            }
        }
    }
}
