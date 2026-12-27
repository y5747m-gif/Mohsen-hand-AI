package com.handmotion.ai.service

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Observable bridge between the recognition service and the UI.
 *
 * The Studio / Testing Lab / Library screens subscribe to this to show live detection
 * state, latency and the last executed action without touching the service directly.
 */
object RecognitionBus {

    data class State(
        val serviceRunning: Boolean = false,
        val cameraActive: Boolean = false,
        val handPresent: Boolean = false,
        val handedness: String = "",
        /** Gesture id currently detected (null = none). */
        val detectedGestureId: Long? = null,
        val detectedGestureName: String = "",
        /** Similarity score of the current detection. */
        val score: Float = 0f,
        /** Recognition latency of the last classification, in ms. */
        val latencyMs: Long = 0,
        /** Confidence required by the winning gesture. */
        val threshold: Float = 0.85f,
        val accepted: Boolean = false,
        /** Name of the last executed action, for the feedback overlay. */
        val lastAction: String = "",
        val lastActionAt: Long = 0,
        /** Sequence progress: "sequenceId:stepIndex:stepName" or "". */
        val sequenceProgress: String = "",
        val errorMessage: String = "",
        /** Built-in pose currently held: id, label and confidence (empty = none). */
        val detectedPose: String = "",
        val detectedPoseLabel: String = "",
        val poseConfidence: Float = 0f,
        /** "GPU" / "CPU" — which MediaPipe delegate is in use. */
        val detectorDelegate: String = "",
        /** Camera analysis frame rate, for the diagnostics line. */
        val cameraFps: Float = 0f,
        /** Last built-in quick gesture that fired (its key), for the UI. */
        val lastQuickGesture: String = ""
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    fun update(transform: (State) -> State) {
        _state.value = transform(_state.value)
    }

    fun reset() {
        _state.value = State()
    }
}
