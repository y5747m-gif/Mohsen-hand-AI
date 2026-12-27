# Architecture

## Modules

```
com.handmotion.ai
├── HandMotionApp                 Application: warms the classifier at startup
├── ml/
│   ├── Landmark.kt              HandFrame, GestureFeatures, RecognitionResult, SampleStats
│   ├── HandLandmarkDetector.kt   MediaPipe wrapper (LIVE_STREAM, GPU, offline asset)
│   ├── FeatureExtractor.kt       landmarks → 3-channel feature vectors
│   └── GestureClassifier.kt      template (k-NN style) classifier + thresholds
├── data/
│   ├── db/                      Room: gestures, gesture_samples, gesture_sequences
│   ├── GestureRepository.kt      library CRUD, classifier rebuild, export/import
│   ├── SequenceRepository.kt     sequence CRUD
│   └── SettingsRepository.kt     DataStore preferences
├── actions/
│   ├── ActionModels.kt          ActionType, ActionStep, SequenceStep, AccessibilityAction
│   ├── ActionExecutor.kt         executes the assigned action
│   └── SequenceEngine.kt         multi-gesture sequence state machine
├── camera/
│   ├── HandCameraController.kt  CameraX preview + analysis, RGBA→bitmap, mirror/rotate
│   └── HandSkeletonView.kt       21-landmark skeleton + wrist trail overlay
├── service/
│   ├── RecognitionService.kt     foreground service: buffer → segment → classify → act
│   ├── HandMotionAccessibilityService.kt  global actions & synthetic scroll
│   ├── FeedbackOverlay.kt        floating confirmation overlay
│   ├── RecognitionBus.kt         StateFlow bridge between service and UI
│   └── BootReceiver.kt           restarts recognition after reboot
└── ui/                           Library, Studio, Action assignment, Sequences,
                                 Testing Lab, Settings (+ shared view-model)
```

## Feature extraction

Per frame, from the 21 MediaPipe landmarks:

1. **Canonical pose (64 dims)** — translate so the wrist is at the origin, scale so the
   wrist→middle-knuckle distance is 1, rotate so that axis points up. This removes
   position, hand size and in-plane rotation. Then 42 joint coordinates (weight 1),
   5 fingertip distances (×2), 10 pairwise fingertip distances (×2), 5 flexion angles
   (×1.5) and thumb-index / thumb-middle distances (×3).
2. **Motion (5 dims/frame)** — wrist velocity (2) + speed (1) plus the wrist trajectory
   (2), smoothed with a 5-frame moving average.
3. **Global (7 dims)** — duration, path length, displacement x/y, mean speed, max speed,
   total displacement.

Sequences are resampled to 32 frames by normalized time, so a slow and a fast
performance of the same gesture produce comparable vectors. Each channel is unit-normalized
separately.

## Similarity and classification

```
similarity = 0.50 · cos(pose) + 0.35 · motionSim + 0.15 · cos(global)

motionSim = 1.0            if both gestures are still
          = 0.0            if exactly one is still
          = cos(motion)    otherwise

still  :=  max wrist excursion from start < 0.25 hand-size units
```

The still-gate is what keeps a *hold* gesture from matching a *swipe* that happens to end
in the same pose. Weights favor pose because shape is the most reliable signal, while
motion still contributes a third of the score.

Classification takes the best-matching template of every enabled gesture, applies the
winner's per-gesture confidence threshold (default 0.85) and accepts it. **There is no
margin gate** — an earlier experiment rejected ~30% of correct predictions when two
gestures share a similar rest pose (fist/pinch/peace differ by only ~0.08 in the
thumb-index distance).

## Segmentation (service)

The service keeps a rolling buffer (75 frames ≈ 2.5 s at 30 fps) of the current hand
appearance. A segment is classified when the hand leaves the frame, and additionally
every 250 ms while the hand is visible. A candidate must then be detected continuously
for `minHoldMs` (default 600 ms) before it fires, which suppresses accidental triggers.

Sequences take priority: if a recognized gesture is the first step of an enabled sequence,
its single-gesture action is delayed by 900 ms and cancelled if the sequence starts.

## Persistence

Room database `handmotion.db`, version 1:

* `gestures` — id, name, actionType, actionPayload, sampleCount, confidenceThreshold,
  createdAt, updatedAt, enabled, color.
* `gesture_samples` — id, gestureId (FK, cascade), featuresJson, frameCount, durationMs,
  meanSpeed, maxSpeed, pathLength, displacement, energy.
* `gesture_sequences` — id, name, stepsJson, maxGapMs, requiredHand, minConfidence,
  repetitionCount, cancelGestureId, actionType, actionPayload, createdAt, updatedAt,
  enabled, color.

Storing the extracted features (rather than raw landmark frames) keeps the database small
(~10 KB per sample) and makes classification instant, while still allowing the classifier
to be rebuilt if the algorithm changes.

Export format `handmotion.gesture.v1` / `handmotion.library.v1` is JSON and includes the
feature vectors, so gestures are portable.

## Offline guarantee

`hand_landmarker.task` (7,819,105 bytes, SHA-256
`fbc2a30080c3c557093b5ddfc334698132eb341044ccee322ccf8bcf3607cde1`) is bundled in
`app/src/main/assets`. MediaPipe runs on the GPU delegate with no network access, and no
code path performs recognition in the cloud.
