package com.handmotion.ai.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * What the protection engine is doing right now.
 *
 * [STOPPED]  — the background service is not running.
 * [SAFE]     — running, nobody but the owner is in the frame.
 * [WARN]     — somebody is nearby (small/second face) but not looking at the screen.
 * [ALERT]    — somebody else is looking at the screen right now.
 */
enum class GuardLevel { STOPPED, SAFE, WARN, ALERT }

/**
 * One immutable snapshot of the protection engine.
 *
 * This is the **single source of truth** for every surface in the app (dashboard,
 * live cards, diagnostics). Before v2.0 each screen re-derived the state from its own
 * preferences and broadcasts, which is how the notification, the floating pill and the
 * dashboard used to disagree with each other.
 */
data class GuardSnapshot(
    val level: GuardLevel = GuardLevel.STOPPED,
    val running: Boolean = false,
    val faceCount: Int = 0,
    val fps: Float = 0f,
    val delegate: String = "CPU",
    val directionLabel: String? = null,
    val startedAtMs: Long = 0L,
    val lastAlertAtMs: Long = 0L,
    val cameraReady: Boolean = false,
    val alertsToday: Int = 0,
    val message: String? = null
) {
    /** How long the current protection session has been running (0 when stopped). */
    fun uptimeMs(nowMs: Long = System.currentTimeMillis()): Long =
        if (running && startedAtMs > 0L) (nowMs - startedAtMs).coerceAtLeast(0L) else 0L
}

/**
 * Process-wide state bus for the protection engine.
 *
 * The native dashboard observes [state]; the foreground service publishes into it.
 * Deliberately dependency-free (no Android imports) so it can be used from the service,
 * the activities and unit tests alike.
 */
object GuardBus {

    private val _state = MutableStateFlow(GuardSnapshot())

    val state: StateFlow<GuardSnapshot> = _state.asStateFlow()

    fun publish(snapshot: GuardSnapshot) {
        _state.value = snapshot
    }

    fun update(transform: (GuardSnapshot) -> GuardSnapshot) {
        _state.update(transform)
    }

    /** Called when the service stops: everything goes back to the "not protecting" state. */
    fun clear() {
        _state.value = GuardSnapshot()
    }
}
