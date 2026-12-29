package com.handmotion.ai.core

import android.content.Context
import com.handmotion.ai.data.SettingsRepository

/**
 * Minimal dependency container.
 *
 * One [SettingsRepository] (and therefore one DataStore) per process, created from the
 * application context. Before v2.0 every activity, fragment and the service built their
 * own repository; nothing crashed, but each of them could observe a different snapshot
 * of the settings while they were being edited.
 */
object AppContainer {

    @Volatile
    private var settingsRepository: SettingsRepository? = null

    fun settings(context: Context): SettingsRepository {
        val existing = settingsRepository
        if (existing != null) return existing
        return synchronized(this) {
            settingsRepository ?: SettingsRepository(context.applicationContext)
                .also { settingsRepository = it }
        }
    }

    fun runtime(context: Context): GuardRuntime = GuardRuntime(context.applicationContext)
}
