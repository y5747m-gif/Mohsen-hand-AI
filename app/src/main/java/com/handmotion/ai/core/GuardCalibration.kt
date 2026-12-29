package com.handmotion.ai.core

/**
 * One of the three detection presets, exposed in the app as a simple "حساسية" control.
 *
 * The numbers are the *only* place detection behaviour is tuned. The native service
 * (Kotlin, [com.handmotion.ai.ml.FaceInfo.isLookingAtScreen]) and the web UI
 * (`assets/eyeguard.html`, `getSensitivityConfig()`) both read the same semantic level,
 * so "عالية" means the same thing on every surface — that consistency is what the old
 * build was missing (the service had a hardcoded 0.45 yaw limit).
 *
 * * [yawLimit]        — how far the nose may drift from the eye midpoint while the face
 *                       still counts as "looking at your screen". Higher = stricter
 *                       protection (an intruder looking slightly away is still caught).
 * * [smallFaceRatio]  — a second face smaller than this fraction of the owner's face is
 *                       only a warning (passer-by filter).
 * * [minConfidence]   — MediaPipe detection confidence floor.
 * * [cooldownMs]      — how long an alert stays up after the threat leaves the frame.
 */
enum class GuardSensitivity(
    val id: String,
    val yawLimit: Float,
    val smallFaceRatio: Float,
    val minConfidence: Float,
    val cooldownMs: Long
) {
    /** Only reacts to a clear, close second person. Fewest false alerts. */
    LOW("low", yawLimit = 0.32f, smallFaceRatio = 0.07f, minConfidence = 0.65f, cooldownMs = 1200L),

    /** Balanced default. */
    MEDIUM("medium", yawLimit = 0.45f, smallFaceRatio = 0.10f, minConfidence = 0.52f, cooldownMs = 2000L),

    /** Catches people further away and turned slightly away. Most alerts. */
    HIGH("high", yawLimit = 0.60f, smallFaceRatio = 0.15f, minConfidence = 0.42f, cooldownMs = 2800L);

    companion object {
        fun from(id: String?): GuardSensitivity = entries.firstOrNull { it.id == id } ?: MEDIUM
    }
}

/**
 * Everything the user can tune, in one immutable object.
 *
 * Persisted by [com.handmotion.ai.data.SettingsRepository]; read once by the service and
 * re-read whenever the user changes something, so a calibration change takes effect
 * without restarting protection.
 */
data class GuardCalibration(
    val sensitivity: GuardSensitivity = GuardSensitivity.MEDIUM,
    val soundEnabled: Boolean = true,
    val vibrationEnabled: Boolean = true,
    val overlayEnabled: Boolean = true,
    val threatNotificationEnabled: Boolean = true,
    val watchdogEnabled: Boolean = true
) {
    companion object {
        val DEFAULT = GuardCalibration()
    }
}
