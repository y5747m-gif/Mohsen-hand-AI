package com.handmotion.ai.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "handmotion_settings")

/**
 * App settings: recognition service state, camera preview mirror, default confidence,
 * last-used action, and the "hands-onboarding completed" flag. Persisted with DataStore
 * so preferences survive restarts and updates.
 */
class SettingsRepository(private val context: Context) {

    private object Keys {
        val SERVICE_ENABLED = booleanPreferencesKey("service_enabled")
        val CAMERA_STARTED_ONCE = booleanPreferencesKey("camera_started_once")
        val MIRROR_PREVIEW = booleanPreferencesKey("mirror_preview")
        val DEFAULT_THRESHOLD = floatPreferencesKey("default_threshold")
        val MIN_HOLD_MS = longPreferencesKey("min_hold_ms")
        val LAST_ACTION_TYPE = stringPreferencesKey("last_action_type")
        val LAST_ACTION_PAYLOAD = stringPreferencesKey("last_action_payload")
        val SHOW_FEEDBACK = booleanPreferencesKey("show_feedback")
        val FEEDBACK_DURATION = intPreferencesKey("feedback_duration")
        val FIRST_RUN = booleanPreferencesKey("first_run")
    }

    val serviceEnabled: Flow<Boolean> =
        context.dataStore.data.map { it[Keys.SERVICE_ENABLED] ?: false }
    val mirrorPreview: Flow<Boolean> =
        context.dataStore.data.map { it[Keys.MIRROR_PREVIEW] ?: true }
    val defaultThreshold: Flow<Float> =
        context.dataStore.data.map { it[Keys.DEFAULT_THRESHOLD] ?: 0.85f }
    val minHoldMs: Flow<Long> =
        context.dataStore.data.map { it[Keys.MIN_HOLD_MS] ?: 600L }
    val showFeedback: Flow<Boolean> =
        context.dataStore.data.map { it[Keys.SHOW_FEEDBACK] ?: true }
    val feedbackDuration: Flow<Int> =
        context.dataStore.data.map { it[Keys.FEEDBACK_DURATION] ?: 4 }
    val firstRun: Flow<Boolean> =
        context.dataStore.data.map { it[Keys.FIRST_RUN] ?: true }

    suspend fun setServiceEnabled(v: Boolean) = context.dataStore.edit { it[Keys.SERVICE_ENABLED] = v }
    suspend fun setMirrorPreview(v: Boolean) = context.dataStore.edit { it[Keys.MIRROR_PREVIEW] = v }
    suspend fun setDefaultThreshold(v: Float) = context.dataStore.edit { it[Keys.DEFAULT_THRESHOLD] = v }
    suspend fun setMinHoldMs(v: Long) = context.dataStore.edit { it[Keys.MIN_HOLD_MS] = v }
    suspend fun setShowFeedback(v: Boolean) = context.dataStore.edit { it[Keys.SHOW_FEEDBACK] = v }
    suspend fun setFeedbackDuration(v: Int) = context.dataStore.edit { it[Keys.FEEDBACK_DURATION] = v }
    suspend fun setFirstRun(v: Boolean) = context.dataStore.edit { it[Keys.FIRST_RUN] = v }
    suspend fun setLastAction(type: String, payload: String) = context.dataStore.edit {
        it[Keys.LAST_ACTION_TYPE] = type
        it[Keys.LAST_ACTION_PAYLOAD] = payload
    }
}
