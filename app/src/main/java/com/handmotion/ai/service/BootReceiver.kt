package com.handmotion.ai.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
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

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        val appContext = context.applicationContext
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            try {
                val settings = SettingsRepository(appContext)
                if (settings.serviceEnabled.first()) {
                    ContextCompat.startForegroundService(
                        appContext, Intent(appContext, RecognitionService::class.java)
                    )
                }
            } finally {
                pending.finish()
            }
        }
    }
}
