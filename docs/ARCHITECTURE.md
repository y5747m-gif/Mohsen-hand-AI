# Architecture

## Modules

```
com.handmotion.ai
├── HandMotionApp                 Application: warms the classifier at startup
├── ml/
│   ├── Landmark.kt              HandFrame, GestureFeatures, RecognitionResult, SampleStats
│   ├── HandLandmarkDetector.kt   MediaPipe wrapper (LIVE_STREAM, GPU, offline asset)
│   ├── FeatureExtractor.kt       landmarks → 3-channel feature vectors
│   ├── GestureClassifier.kt      template (k-NN style) classifier + thresholds
│   └── PoseRecognizer.kt         geometric finger-extension pose recognition
├── data/
│   ├── db/                      Room: gestures, gesture_samples, gesture_sequences
│   ├── GestureRepository.kt      library CRUD, classifier rebuild, export/import
│   ├── SequenceRepository.kt     sequence CRUD
│   ├── QuickGestureConfig.kt     built-in quick gestures + their assignments
│   └── SettingsRepository.kt     DataStore preferences (incl. quick gestures)
├── actions/
│   ├── ActionModels.kt          ActionType, ActionStep, SequenceStep, AccessibilityAction
│   ├── ActionExecutor.kt         executes the assigned action
│   └── SequenceEngine.kt         multi-gesture sequence state machine
├── camera/
│   ├── HandCameraController.kt  CameraX preview + analysis, RGBA/YUV→bitmap, retries
│   ├── CameraCoordinator.kt     UI ⇄ service camera hand-over flag
│   └── HandSkeletonView.kt      21-landmark skeleton + wrist trail overlay
├── service/
│   ├── RecognitionService.kt     foreground service: buffer → segment → classify → act
│   ├── QuickPoseEngine.kt        built-in poses → hold-to-confirm triggers + combo
│   ├── HandMotionAccessibilityService.kt  global actions & synthetic scroll
│   ├── FeedbackOverlay.kt        floating confirmation overlay
│   ├── RecognitionBus.kt         StateFlow bridge between service and UI
│   └── BootReceiver.kt           restarts recognition after reboot
└── ui/                           Library, Studio, Quick gestures, Action assignment,
                                 Sequences, Testing Lab, Settings (+ shared view-model)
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

## Built-in quick gestures (no recording)

`PoseRecognizer` is deliberately *not* a template matcher. For every finger it measures
two orientation-independent signals from the 21 landmarks:

```
reach        = dist(wrist, tip) / dist(wrist, pip)      ~1.9 straight, ~0.75 curled
straightness = angle at PIP / π                          ~0.97 straight, ~0.5 curled
fingerScore  = 0.62 · ramp(reach, 1.06…1.42) + 0.38 · ramp(straightness, 0.62…0.90)
```

`ramp` is a clamped linear map, so every score is 0…1 and independent of hand size,
distance and rotation. The thumb uses the thumb-tip ↔ index-MCP distance, the
thumb-tip ↔ pinky-MCP span and the IP-joint angle instead, because a folded thumb sits
against the palm rather than towards the wrist.

Poses are then matched as conjunctions of those five scores (the *weakest* required
condition wins), which keeps the decision explainable:

| Pose | Score |
|---|---|
| Open palm | min(thumb, index, middle, ring, pinky) |
| Closed fist | min(1−index, 1−middle, 1−ring, 1−pinky) · (1 − 0.75·thumbUpStrength) |
| Peace | min(index, middle, 1−ring, 1−pinky) |
| Three fingers | min(index, middle, ring, 1−pinky) |
| Point up | min(1−middle, 1−ring, 1−pinky) · index |
| Thumbs up | min(thumb, fistCurl) · (1.0 if the thumb points up else 0.4) |
| Pinch / OK | min(ramp(0.62 − tipGap), max(middle, ring, pinky)) |

`thumbUpStrength` exists so that a raised thumb *promotes* a closed hand to thumbs-up
instead of being swallowed by the (equally confident) fist score — a bug the offline
validator caught. Anything below 0.55 confidence is reported as "no pose" rather than
guessed.

`QuickPoseEngine` turns that per-frame reading into events:

* a pose must be held for `quickHoldMs` (default 450 ms) before it fires;
* it fires **once per hold** — the pose must change or be released first;
* a 700 ms cooldown absorbs jitter around a threshold;
* up to 3 consecutive frames without a pose are tolerated, so a single dropped
  detection does not restart the hold;
* the combo `open_then_fist` fires when the pose goes from an open palm to a *closed*
  hand (fist **or** thumbs up) within 100 ms…2200 ms; plain fist triggers are then
  blocked for 1.5 s so the combo wins.

Assignments live in DataStore as JSON (`quick_assignments`), overlaid on the built-in
defaults at read time, so a new quick gesture added by an app update is available
immediately without a migration. Enabling a quick gesture and enabling its action are a
single switch: assigning an action arms it.

## Camera lifecycle and sharing

Only one process-wide client can hold the camera, and MediaPipe can fail to initialise
its GPU delegate on a given device. `HandCameraController` therefore owns everything it
needs:

* its own single-thread analysis executor and `HandlerThread` (created on start,
  released on stop), so a controller can be created and destroyed with a screen — the
  earlier shared executor made the Studio's camera die permanently after the first
  navigation;
* `start()` / `stop()` are idempotent and guarded against concurrent calls;
* the analysis pipeline is bound through the caller's `LifecycleOwner`, so a stopped
  screen releases the camera;
* `CameraCoordinator.uiCameraActive` tells the background service to release the camera
  while the Studio or Testing Lab previews it, and the service's 250 ms loop takes it
  back afterwards;
* frames are converted to ARGB with correct channel order (RGBA_8888, or a manual
  YUV_420_888 fallback), rotated upright, and timestamped in **milliseconds** —
  MediaPipe's live-stream unit, and what the recorder uses for durations;
* all callbacks are delivered on the main thread, together with a `CameraStatus`
  (delegate, fps, hand visibility) for the diagnostics lines.

`HandLandmarkDetector` tries the GPU delegate, falls back to CPU when construction
throws, bumps repeated timestamps, and rebuilds itself on the CPU delegate after 8
consecutive errors.
