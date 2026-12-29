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
import com.handmotion.ai.core.GuardCalibration
import com.handmotion.ai.core.GuardSensitivity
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
        val QUICK_ENABLED = booleanPreferencesKey("quick_enabled")
        val QUICK_HOLD_MS = longPreferencesKey("quick_hold_ms")
        val QUICK_JSON = stringPreferencesKey("quick_assignments")
        val EYEGUARD_ENABLED = booleanPreferencesKey("eyeguard_enabled")

        // v2.0 calibration of the protection engine
        val GUARD_SENSITIVITY = stringPreferencesKey("guard_sensitivity")
        val GUARD_SOUND = booleanPreferencesKey("guard_sound")
        val GUARD_VIBRATION = booleanPreferencesKey("guard_vibration")
        val GUARD_OVERLAY = booleanPreferencesKey("guard_overlay")
        val GUARD_THREAT_NOTIFICATION = booleanPreferencesKey("guard_threat_notification")
        val GUARD_WATCHDOG = booleanPreferencesKey("guard_watchdog")
    }

    val serviceEnabled: Flow<Boolean> =
        context.dataStore.data.map { it[Keys.SERVICE_ENABLED] ?: false }

    /** Background Eye Guard protection (foreground service) state. */
    val eyeGuardEnabled: Flow<Boolean> =
        context.dataStore.data.map { it[Keys.EYEGUARD_ENABLED] ?: false }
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

    /** Built-in quick gestures (open palm, fist, ...) are enabled out of the box. */
    val quickGesturesEnabled: Flow<Boolean> =
        context.dataStore.data.map { it[Keys.QUICK_ENABLED] ?: true }

    /** How long a built-in pose must be held before it fires. */
    val quickHoldMs: Flow<Long> =
        context.dataStore.data.map { it[Keys.QUICK_HOLD_MS] ?: 450L }

    /** key (pose id) -> assigned action, always overlaid on the built-in defaults. */
    val quickAssignments: Flow<Map<String, QuickAssignment>> =
        context.dataStore.data.map { QuickGestureConfig.parse(it[Keys.QUICK_JSON]) }

    suspend fun setQuickGesturesEnabled(v: Boolean) =
        context.dataStore.edit { it[Keys.QUICK_ENABLED] = v }

    suspend fun setQuickHoldMs(v: Long) = context.dataStore.edit { it[Keys.QUICK_HOLD_MS] = v }

    /** Assigns an action to a built-in quick gesture and enables it. */
    suspend fun setQuickAssignment(key: String, actionType: String, payload: String) {
        context.dataStore.edit { prefs ->
            val map = QuickGestureConfig.parse(prefs[Keys.QUICK_JSON]).toMutableMap()
            map[key] = QuickAssignment(actionType = actionType, payload = payload, enabled = true)
            prefs[Keys.QUICK_JSON] = QuickGestureConfig.encode(map)
        }
    }

    /** Turns a single built-in quick gesture on or off, keeping its assigned action. */
    suspend fun setQuickEntryEnabled(key: String, enabled: Boolean) {
        context.dataStore.edit { prefs ->
            val map = QuickGestureConfig.parse(prefs[Keys.QUICK_JSON]).toMutableMap()
            val current = map[key] ?: QuickGestureConfig.parse(null)[key] ?: QuickAssignment()
            map[key] = current.copy(enabled = enabled)
            prefs[Keys.QUICK_JSON] = QuickGestureConfig.encode(map)
        }
    }

    suspend fun setServiceEnabled(v: Boolean) = context.dataStore.edit { it[Keys.SERVICE_ENABLED] = v }
    suspend fun setEyeGuardEnabled(v: Boolean) = context.dataStore.edit { it[Keys.EYEGUARD_ENABLED] = v }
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

    // ---------------------------------------------------------- guard calibration

    /**
     * Sensitivity, sound, vibration, overlay and watchdog switches in one object.
     * The service collects this flow, so every change takes effect immediately.
     */
    val guardCalibration: Flow<GuardCalibration> = context.dataStore.data.map { prefs ->
        GuardCalibration(
            sensitivity = GuardSensitivity.from(prefs[Keys.GUARD_SENSITIVITY]),
            soundEnabled = prefs[Keys.GUARD_SOUND] ?: true,
            vibrationEnabled = prefs[Keys.GUARD_VIBRATION] ?: true,
            overlayEnabled = prefs[Keys.GUARD_OVERLAY] ?: true,
            threatNotificationEnabled = prefs[Keys.GUARD_THREAT_NOTIFICATION] ?: true,
            watchdogEnabled = prefs[Keys.GUARD_WATCHDOG] ?: true
        )
    }

    suspend fun setGuardSensitivity(sensitivity: GuardSensitivity) =
        context.dataStore.edit { it[Keys.GUARD_SENSITIVITY] = sensitivity.id }

    suspend fun setGuardSound(v: Boolean) = context.dataStore.edit { it[Keys.GUARD_SOUND] = v }
    suspend fun setGuardVibration(v: Boolean) =
        context.dataStore.edit { it[Keys.GUARD_VIBRATION] = v }
    suspend fun setGuardOverlay(v: Boolean) = context.dataStore.edit { it[Keys.GUARD_OVERLAY] = v }
    suspend fun setGuardThreatNotification(v: Boolean) =
        context.dataStore.edit { it[Keys.GUARD_THREAT_NOTIFICATION] = v }
    suspend fun setGuardWatchdog(v: Boolean) =
        context.dataStore.edit { it[Keys.GUARD_WATCHDOG] = v }

    /** "أعد الضبط": every calibration value goes back to the factory default. */
    suspend fun resetGuardCalibration() = context.dataStore.edit { prefs ->
        prefs.remove(Keys.GUARD_SENSITIVITY)
        prefs.remove(Keys.GUARD_SOUND)
        prefs.remove(Keys.GUARD_VIBRATION)
        prefs.remove(Keys.GUARD_OVERLAY)
        prefs.remove(Keys.GUARD_THREAT_NOTIFICATION)
        prefs.remove(Keys.GUARD_WATCHDOG)
    }
}
