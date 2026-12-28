package com.handmotion.ai.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import com.handmotion.ai.data.SettingsRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Re-starts the recognition service after a reboot when the user had it enabled, so
 * gestures keep working across restarts without manual setup.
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
                    try {
                        ContextCompat.startForegroundService(
                            appContext, Intent(appContext, RecognitionService::class.java)
                        )
                    } catch (t: Throwable) {
                        // If the start itself is blocked, keep the watchdog armed so
                        // the service is retried on the next wake-up.
                        Log.w(TAG, "Boot start blocked, arming watchdog", t)
                        RecognitionWatchdog.arm(appContext)
                    }
                    // Belt and braces: make sure the watchdog is running even if the
                    // service start above succeeds.
                    RecognitionWatchdog.arm(appContext)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Could not restart recognition after boot", t)
            } finally {
                pending.finish()
            }
        }
    }
}
