package com.handmotion.ai.actions

import com.handmotion.ai.data.db.GestureSequenceEntity
import com.handmotion.ai.ml.RecognitionResult

/**
 * Turns a stream of gesture recognitions into completed gesture *sequences*.
 *
 * Example: user records "Open palm" → "Point" → "Swipe left" and assigns "Launch camera"
 * to the sequence. This engine tracks the current step, enforces the maximum time between
 * gestures, the required hand, the per-step confidence and the repetition count, and
 * supports a cancellation gesture that aborts an in-progress sequence.
 *
 * All timing is driven by explicit timestamps so the engine can be unit-tested without
 * a camera.
 */
class SequenceEngine(
    private val onCompleted: (GestureSequenceEntity) -> Unit,
    private val onProgress: (sequenceId: Long, stepIndex: Int, stepName: String) -> Unit,
    private val onCancelled: (sequenceId: Long, reason: String) -> Unit
) {

    /** A sequence currently being performed. */
    private data class Active(
        val entity: GestureSequenceEntity,
        val steps: List<SequenceStep>,
        var stepIndex: Int,
        var repetitionsDone: Int,
        var lastGestureAt: Long,
        var startedAt: Long
    )

    private val active = ArrayList<Active>()

    /** Sequences must be (re)loaded whenever the library changes. */
    fun setSequences(sequences: List<GestureSequenceEntity>, stepResolver: (Long) -> String) {
        active.clear()
        // Re-arming active sequences is not possible after a reload; they simply restart.
    }

    /**
     * Feed one recognition event.
     * @param result classification result (must be [RecognitionResult.accepted] to count).
     * @param handedness "Left" / "Right" / "" as reported by the landmarker.
     * @param now monotonic timestamp in ms.
     */
    fun onRecognition(
        result: RecognitionResult?,
        handedness: String,
        now: Long,
        sequences: List<GestureSequenceEntity>
    ) {
        expire(now, sequences)

        val gestureId = result?.gestureId ?: return
        if (!result.accepted) return

        // 1. Continue or cancel an in-progress sequence.
        val current = active.firstOrNull()
        if (current != null) {
            val step = current.steps.getOrNull(current.stepIndex)
            if (step != null && step.gestureId == gestureId &&
                scoreOk(result.score, step.threshold) && handOk(current.entity.requiredHand, handedness)
            ) {
                current.stepIndex++
                current.lastGestureAt = now
                if (current.stepIndex >= current.steps.size) {
                    current.repetitionsDone++
                    if (current.repetitionsDone >= current.entity.repetitionCount) {
                        active.remove(current)
                        onCompleted(current.entity)
                    } else {
                        current.stepIndex = 0
                        onProgress(current.entity.id, 0, current.steps.getOrNull(0)?.name ?: "")
                    }
                } else {
                    onProgress(current.entity.id, current.stepIndex, current.steps[current.stepIndex].name)
                }
                return
            }
            // Cancellation gesture?
            if (current.entity.cancelGestureId != 0L && current.entity.cancelGestureId == gestureId) {
                val e = current.entity
                active.remove(current)
                onCancelled(e.id, "Cancelled by gesture")
                return
            }
        }

        // 2. Start a new sequence from its first step.
        for (seq in sequences) {
            if (!seq.enabled) continue
            val steps = SequenceStep.listFromJson(seq.stepsJson)
            if (steps.isEmpty()) continue
            val first = steps[0]
            if (first.gestureId != gestureId) continue
            if (!scoreOk(result.score, first.threshold)) continue
            if (!handOk(seq.requiredHand, handedness)) continue
            if (active.any { it.entity.id == seq.id }) continue
            active.add(
                Active(
                    entity = seq,
                    steps = steps,
                    stepIndex = 1,
                    repetitionsDone = 0,
                    lastGestureAt = now,
                    startedAt = now
                )
            )
            onProgress(seq.id, 1, steps.getOrNull(1)?.name ?: "")
            return
        }
    }

    /** Drops sequences whose inter-gesture gap has been exceeded. */
    fun expire(now: Long, sequences: List<GestureSequenceEntity>) {
        val it = active.iterator()
        while (it.hasNext()) {
            val a = it.next()
            if (now - a.lastGestureAt > a.entity.maxGapMs) {
                it.remove()
                onCancelled(a.entity.id, "Timed out")
            }
        }
    }

    fun activeSequences(): List<GestureSequenceEntity> = active.map { it.entity }

    private fun scoreOk(score: Float, threshold: Float): Boolean = score >= threshold

    private fun handOk(required: String, actual: String): Boolean {
        if (required.equals("Any", ignoreCase = true)) return true
        if (actual.isBlank()) return false
        return required.equals(actual, ignoreCase = true)
    }
}
