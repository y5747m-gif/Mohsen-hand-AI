package com.handmotion.ai.service

import com.handmotion.ai.data.QuickAssignment
import com.handmotion.ai.data.QuickGesture
import com.handmotion.ai.data.QuickGestures
import com.handmotion.ai.ml.HandFrame
import com.handmotion.ai.ml.HandPose
import com.handmotion.ai.ml.PoseReading
import com.handmotion.ai.ml.PoseRecognizer

/**
 * Turns a stream of hand frames into built-in quick-gesture triggers.
 *
 * Two things can fire:
 *
 * * a **static pose** (open palm, fist, peace, ...) held for the configured hold time;
 * * the **combo** "open palm → closed fist", which is detected when the hand goes from
 *   an open palm to a fist within two seconds. That is the gesture that ships bound to
 *   the screenshot action.
 *
 * Every trigger fires once per hold: the pose has to be released (or changed) before it
 * can fire again, and a short cooldown protects against landmark jitter around the
 * threshold.
 *
 * All callbacks run on the thread that calls [onFrame] (the main thread in the
 * recognition service), so no locking is needed.
 */
class QuickPoseEngine(
    private val holdMs: () -> Long,
    private val assignments: () -> Map<String, QuickAssignment>,
    private val enabled: () -> Boolean,
    private val onTrigger: (QuickGesture, QuickAssignment) -> Unit,
    private val onPose: (PoseReading) -> Unit
) {

    private var pose: HandPose = HandPose.NONE
    private var poseSince = 0L
    private var misses = 0
    private var fired = false

    private var openSeenAt = 0L
    private var comboPending = false
    private var comboBlockedUntil = 0L
    private var lastFireAt = 0L

    /** Feeds one frame (null when no hand is visible). */
    fun onFrame(frame: HandFrame?, now: Long) {
        if (frame == null) {
            misses++
            if (misses >= MISS_LIMIT) reset()
            else onPose(PoseReading.NONE_READING)
            return
        }
        misses = 0
        val reading = PoseRecognizer.recognize(frame)
        onPose(reading)
        if (!enabled()) {
            pose = HandPose.NONE
            fired = false
            comboPending = false
            return
        }
        val detected = reading.pose
        if (detected == HandPose.NONE) {
            // Tolerate single-frame dropouts so a held pose is not reset by jitter.
            misses++
            if (misses >= MISS_LIMIT) {
                pose = HandPose.NONE
                fired = false
                comboPending = false
            }
            return
        }
        if (detected != pose) {
            pose = detected
            poseSince = now
            fired = false
            when (detected) {
                HandPose.OPEN_PALM -> {
                    openSeenAt = now
                    comboPending = false
                }
                // Both a fist and a thumbs-up are a "closed hand", which is what the
                // screenshot combo looks for after the open palm.
                HandPose.FIST, HandPose.THUMBS_UP -> {
                    comboPending = comboEnabled() &&
                        now - openSeenAt in COMBO_MIN_GAP_MS..COMBO_WINDOW_MS
                }
                else -> comboPending = false
            }
            return
        }
        if (fired) return

        val held = now - poseSince
        val hold = holdMs().coerceIn(150L, 2000L)

        if (comboPending) {
            val comboHold = minOf(hold, COMBO_HOLD_MS)
            if (held >= comboHold && now >= comboBlockedUntil) {
                comboPending = false
                fired = true
                lastFireAt = now
                comboBlockedUntil = now + COMBO_BLOCK_MS
                val combo = QuickGestures.byKey(QuickGestures.KEY_OPEN_THEN_FIST)
                val assignment = assignments()[QuickGestures.KEY_OPEN_THEN_FIST]
                if (combo != null && assignment != null && assignment.enabled && assignment.hasAction) {
                    onTrigger(combo, assignment)
                }
                return
            }
        }

        if (held >= hold && now - lastFireAt > COOLDOWN_MS) {
            fired = true
            lastFireAt = now
            val assignment = assignments()[pose.id]
            val gesture = QuickGestures.byKey(pose.id)
            if (assignment != null && gesture != null && assignment.enabled && assignment.hasAction) {
                onTrigger(gesture, assignment)
            }
        }
    }

    /** Forgets the current pose (hand left the frame / recognition restarted). */
    fun reset() {
        pose = HandPose.NONE
        poseSince = 0L
        fired = false
        misses = 0
        openSeenAt = 0L
        comboPending = false
        onPose(PoseReading.NONE_READING)
    }

    private fun comboEnabled(): Boolean {
        val a = assignments()[QuickGestures.KEY_OPEN_THEN_FIST] ?: return false
        return a.enabled && a.hasAction
    }

    companion object {
        /** Frames without a recognisable pose before the held pose is considered lost. */
        const val MISS_LIMIT = 3

        /** Minimum time between an open palm and the closing fist. */
        const val COMBO_MIN_GAP_MS = 100L

        /** Maximum time between an open palm and the closing fist. */
        const val COMBO_WINDOW_MS = 2200L

        /** The combo fires as soon as the fist is briefly held. */
        const val COMBO_HOLD_MS = 220L

        /** Plain fist triggers are ignored for this long after a combo fired. */
        const val COMBO_BLOCK_MS = 1500L

        /** Minimum time between two triggers of the same hold. */
        const val COOLDOWN_MS = 700L
    }
}
