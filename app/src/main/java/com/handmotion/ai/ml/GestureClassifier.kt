package com.handmotion.ai.ml

import kotlin.math.max

/**
 * Personalized, per-user gesture classifier.
 *
 * Each user gesture is stored as a small template set: one [GestureFeatures] per
 * recorded training sample (the app records 3–5 samples in the Studio). Classification
 * of a live sequence takes the best-matching template of every gesture, then applies a
 * per-gesture confidence threshold. There is deliberately **no margin gate** — it was
 * found to reject correct predictions when two gestures share a similar rest pose.
 *
 * This is a k-NN-style template classifier rather than a trained neural net: it needs no
 * training pass, updates instantly when the user re-records a sample, and works offline.
 */
class GestureClassifier(
    private val templates: Map<Long, List<GestureFeatures>>,
    private val thresholds: Map<Long, Float>
) {

    /** Default confidence threshold for a gesture. */
    var defaultThreshold = 0.85f

    /**
     * Classify one feature vector.
     * @return the winning gesture id (or null) plus score and margin.
     */
    fun classify(features: GestureFeatures): RecognitionResult {
        var bestId: Long? = null
        var best = -1f
        var second = -1f
        for ((id, list) in templates) {
            var bestForGesture = -1f
            for (t in list) {
                val s = FeatureExtractor.similarity(features, t)
                if (s > bestForGesture) bestForGesture = s
            }
            if (bestForGesture > best) {
                second = best
                best = bestForGesture
                bestId = id
            } else if (bestForGesture > second) {
                second = bestForGesture
            }
        }
        if (bestId == null) return RecognitionResult(null, 0f, 0f, false)
        val margin = if (second < 0f) 1f else max(0f, best - second)
        val threshold = thresholds[bestId] ?: defaultThreshold
        return RecognitionResult(bestId, best, margin, best >= threshold)
    }

    companion object {
        /** Merges newly recorded samples into an existing gesture's template set. */
        fun rebuild(
            old: Map<Long, List<GestureFeatures>>,
            gestureId: Long,
            newSamples: List<GestureFeatures>
        ): Map<Long, List<GestureFeatures>> {
            val out = old.toMutableMap()
            out[gestureId] = (out[gestureId] ?: emptyList()) + newSamples
            return out
        }
    }
}
