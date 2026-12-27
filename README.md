# HandMotion AI

> **Users don't learn how to control HandMotion AI. HandMotion AI learns how users want to control their phones.**

HandMotion AI is a native Android app whose primary feature is **user-created gestures**.
There are no predefined gestures to memorize: you invent a hand movement, record it a few
times in the Gesture Studio, and the app learns *your* version of it — then binds it to any
action on the phone.

Recognition runs **fully offline** on the device with the official Google MediaPipe hand
landmarker (21 landmarks). Your gesture library is stored in a local Room database and
survives restarts and app updates.

**🌐 Live website:** [mohsen-hand-ai.vercel.app](https://mohsen-hand-ai.vercel.app)

The website is a static site in [`website/`](website/) (`index.html`, `404.html`,
`favicon.svg`) with no build step. [`vercel.json`](vercel.json) points Vercel at that
directory (`outputDirectory: "website"`), so pushes to `main` deploy automatically and
`/` serves the landing page instead of a 404. To preview locally:
`python3 -m http.server 8000 --directory website`, then open <http://localhost:8000>.

---

## Feature overview

| Feature | Where |
|---|---|
| **1. Gesture Recording Studio** — live camera + real-time 21-landmark skeleton, record 3–5 samples, per-sample analysis (frames, duration, speed, path, energy, direction), personalized classifier configuration, live recognition preview, save | `ui/studio/StudioFragment.kt` |
| **2. Gesture-to-Action Programming** — launch app, play/pause/next/previous, volume, mute, brightness, take photo, Home/Back/Recents/Notifications/Quick Settings, scroll in four directions, open settings, accessibility actions, user-defined action sequences | `actions/ActionExecutor.kt`, `ui/action/ActionAssignmentFragment.kt` |
| **3. Gesture Sequences** — chain gestures in order, configurable max gap, required hand, per-step confidence, repetition count, cancellation gesture | `actions/SequenceEngine.kt`, `ui/sequences/` |
| **4. Personal Gesture Library** — name, recorded samples + extracted features, classifier configuration, assigned action, sample count, confidence threshold, creation date, enabled/disabled; edit, duplicate, export, import, delete | `data/`, `ui/library/` |
| **5. Gesture Testing Lab** — expected vs detected, accuracy over live test trials, false detections, latency, pass/fail, plus an honest leave-one-out check on the stored samples | `ui/lab/TestingLabFragment.kt` |
| **6. APK build & delivery** — complete Android Studio project, release signing config, GitHub Actions CI, install instructions, physical-device test checklist | `app/build.gradle.kts`, `.github/workflows/android.yml`, `docs/BUILD.md` |

---

## Recognition pipeline

```
camera frame ─▶ MediaPipe Hand Landmarker (21 landmarks, GPU, offline)
             ─▶ feature extraction: canonical pose (rotation/scale/translation invariant)
                + smoothed wrist velocity & trajectory + global stats
             ─▶ 3-channel weighted similarity against the user's recorded templates
             ─▶ argmax + per-gesture confidence threshold
             ─▶ hold-to-confirm ─▶ action / sequence step
```

The algorithm is a **template (k-NN style) classifier**: each recorded sample is a
template, and a live sequence is classified by its best match. That means a gesture is
never "locked in" to a fixed shape — re-record one sample and the classifier changes
immediately, with no training pass and no network.

Design details and validation results: [`docs/ACCURACY.md`](docs/ACCURACY.md).
Architecture and data model: [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md).

---

## Build & install

**Requirements:** Android Studio Hedgehog or newer, JDK 17, Android SDK 35, a device with
Android 8.0 (API 26) or newer.

```bash
# from the repository root
./gradlew :app:assembleDebug      # debug APK  → app/build/outputs/apk/debug/
./gradlew :app:assembleRelease    # release APK → app/build/outputs/apk/release/
```

Or open the folder in Android Studio and press **Run**.

Install on a physical device:

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
# or, for the release build:
adb install -r app/build/outputs/apk/release/app-release.apk
```

First launch asks for the **camera** permission (required). Granting
**Display over other apps**, **Accessibility**, and **Modify system settings** is optional
but unlocks the overlay feedback, the Back/Home/scroll actions, and brightness control.

Full instructions, signing setup and the physical-device test checklist:
[`docs/BUILD.md`](docs/BUILD.md) and [`docs/TESTING.md`](docs/TESTING.md).

---

## Project layout

```
app/src/main/
  assets/hand_landmarker.task          official MediaPipe hand landmarker (offline)
  java/com/handmotion/ai/
    ml/          landmark model, feature extractor, template classifier, detector
    data/        Room entities/DAOs, repositories, DataStore settings
    actions/     action types, action executor, gesture-sequence engine
    camera/      CameraX controller, 21-landmark skeleton overlay
    service/     foreground recognition service, accessibility service, overlay, boot
    ui/          Library, Studio, Action assignment, Sequences, Testing Lab, Settings
  res/           layouts, navigation, themes, vector icons, adaptive launcher icon
website/          landing page served by Vercel (index.html, 404.html, favicon.svg)
vercel.json       Vercel config: static output from website/, no build step
```

---

## Honest accuracy reporting

The classifier was validated offline (see [`tools/validate_classifier.py`](tools/validate_classifier.py)):
100% held-out accuracy and 100% leave-one-out cross-validation across 11 synthetic
gestures at realistic landmark noise, ~10 ms per sequence. That number describes the
**algorithm**, not your gesture in your lighting.

The app therefore never presents training-sample accuracy as real-world accuracy. The
**Testing Lab** measures accuracy on gestures you perform during the test, counts false
detections and latency, and reports a pass/fail verdict — and it labels the stored-sample
leave-one-out result as exactly that. A gesture that scores poorly in the Lab should be
re-recorded with more consistent samples or a higher confidence threshold.

---

## Privacy

Recognition is on-device. The bundled model never accesses the network, the gesture
library stays in the local Room database, and the accessibility service is configured
with `canRetrieveWindowContent=false` — it performs actions, it does not read the screen.
