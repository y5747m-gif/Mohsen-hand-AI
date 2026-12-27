# How accuracy is measured and reported

## Offline algorithm validation

`tools/validate_classifier.py` is a faithful Python mirror of the Kotlin pipeline in
`ml/FeatureExtractor.kt` and `ml/GestureClassifier.kt`. It generates synthetic 21-landmark
hand sequences for 11 gesture kinds (static holds, horizontal/vertical swipes, a circle,
open→close, pinch) and injects realistic landmark noise (σ = 0.012–0.04, i.e. 1.2–4% of
hand size) before running the exact same feature extraction, channel weighting,
still-gating and thresholding used on the device.

Results (4 training samples + 4 held-out samples per gesture, 11 gestures, 44 held-out
trials, σ = 0.012 landmark noise):

| Test | Result |
|---|---|
| Held-out accuracy (argmax + threshold) | **100%** (44/44) |
| Leave-one-out cross-validation | **100%** (44/44) |
| Accuracy at σ = 0.03 | 100% |
| Accuracy at σ = 0.04 | 97.7% |
| Runtime | ~9.5 ms per sequence (Python, single CPU core) |

Honest caveats from the same run:

* The best *cross-gesture* template similarity reaches **0.998** (Fist Hold vs Pinch
  Hold) — above the 0.85 confidence threshold. What separates them is the **argmax**
  over the user's own gestures, not the threshold. This is exactly why the classifier
  ships without a margin gate: a margin requirement rejected ~30% of correct
  predictions on near-identical rest poses.
* The same-gesture similarity floor is 0.944 (Swipe Right). Gestures that live close
  together in feature space need either more consistent recordings or a higher
  per-gesture threshold — the Testing Lab is what tells you which.

These numbers describe the **algorithm** under synthetic noise. They are not a promise
about your gesture, your lighting or your phone.

## Built-in pose validation

`tools/validate_poses.py` is a faithful Python mirror of `ml/PoseRecognizer.kt`. It builds
synthetic 21-landmark hands from the MediaPipe skeleton proportions for all seven poses
and evaluates the exact same thresholds used on the device.

| Test | Result |
|---|---|
| 7 poses × 5 variants (upright, ±12° rotation, small+corner, large+corner) | **35/35** |
| 7 poses × 25 trials with σ = 0.012 landmark noise (1.2% of hand size) | **174/175** |
| Only misread | one open palm with a lost pinky, reported as *three fingers* |

That run caught a real defect before it shipped: a closed hand with a raised thumb was
classified as a fist, because the fist score ignored the thumb. Poses are now promoted by
`thumbUpStrength`, and a fist that loses the promotion falls back to 0.4 confidence —
below the 0.55 reporting threshold — instead of guessing.

These numbers describe the **geometry of the recogniser under synthetic landmarks**, not
your hand in your lighting: real thumbs are shorter than the model, fingers curl in
different orders, and MediaPipe occasionally drops a fingertip. The live pose chip in the
Studio and the Testing Lab is what tells you how it behaves on your phone.

## What the app reports

The **Testing Lab** measures what actually matters — recognition during a live test:

* **Expected gesture** — the one you selected.
* **Detected gesture** — what the classifier returned (name, or "No match").
* **Accuracy on test samples** — correct trials / total trials, counted only for trials
  performed in that session.
* **False detections** — trials where a *different* gesture was accepted.
* **Latency** — time from feature extraction to classification, in milliseconds.
* **Verdict** — PASS when accuracy ≥ 80% and false detections = 0, otherwise FAIL.

The Lab also runs a **leave-one-out check on the stored training samples** (each sample
classified against a classifier built from all the other samples) and always labels the
result as "measured on stored training samples only". It is a sanity check on the
recordings, not a real-world accuracy claim — a gesture recorded 3 times in the same
position will trivially score 100% on its own samples and may still fail in the Lab.

## Failure modes and mitigations

| Failure mode | Mitigation |
|---|---|
| Two gestures with a similar rest pose | Motion channel + still-gating separate holds from swipes; per-gesture threshold |
| Sloppy, inconsistent recordings | Studio consistency score after "Analyze samples" |
| Slow performance vs fast recording | 32-frame time resampling |
| Accidental triggers while just gesturing casually | Hold-to-confirm (`minHoldMs`, default 600 ms) |
| Hand too small / too far | Studio "No hand detected" hint; front camera at 640×480 |
| Similar gestures in the library | Lab cross-check against all enabled gestures |

## Known limits

* The classifier is a template matcher. It is excellent for "does this sequence look like
  the ones I recorded?" and deliberately simple enough to run on-device with no training
  step. It does not generalize to gestures that were never recorded.
* The front camera at 640×480 with GPU inference is tuned for a hand roughly 30–60 cm
  from the phone.
* Brightness/Back/scroll actions require the corresponding optional permissions.
