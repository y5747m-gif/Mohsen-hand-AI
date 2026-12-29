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

## v2.0 — the protection engine (what ships in the APK)

The installed app is **يلا يا حِشَري / Yalla Ya Hashari — Eye Guard**: it watches the front
camera on-device and tells you the moment somebody else is looking at your screen.

| Area | v1.x | v2.0 |
|---|---|---|
| Home screen | two widgets above a WebView | **native control centre**: live state, faces / FPS / alerts / uptime, permission checklist, calibration, engine diagnostics |
| State | each surface guessed from preferences | **one `GuardBus` snapshot** drives dashboard, notification and floating pill |
| Detection thresholds | hardcoded yaw limit in the service | **`GuardSensitivity` presets** (Low/Medium/High) stored in DataStore and applied live |
| Background survival | `START_STICKY` and hope | **heartbeat + `GuardWatchdog`** alarm (survives Doze, task killers, reboot), wake lock with timeout |
| Web UI | MediaPipe from a CDN — needed internet | **fully offline**: JS + WASM + model + font bundled in `assets/web/`, served from a secure virtual origin |
| Robustness | one bad frame could kill protection | analysis wrapped, camera retries, non-throwing `startForeground` |

New code lives in `core/` (`GuardState`, `GuardCalibration`, `GuardRuntime`,
`GuardController`, `PermissionAudit`, `AppContainer`), `service/GuardServiceBase.kt`,
`service/GuardWatchdog.kt` and `ui/GuardWebActivity.kt`. Details and the preset table:
[`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md); release notes:
[`CHANGELOG.md`](CHANGELOG.md).

---

## Feature overview

| Feature | Where |
|---|---|
| **1. Gesture Recording Studio** — live camera + real-time 21-landmark skeleton, record 3–5 samples, per-sample analysis (frames, duration, speed, path, energy, direction), personalized classifier configuration, live recognition preview, save | `ui/studio/StudioFragment.kt` |
| **2. Gesture-to-Action Programming** — launch app, play/pause/next/previous, volume, mute, brightness, take photo, Home/Back/Recents/Notifications/Quick Settings, scroll in four directions, open settings, accessibility actions, user-defined action sequences | `actions/ActionExecutor.kt`, `ui/action/ActionAssignmentFragment.kt` |
| **2b. Built-in Quick Gestures** — open palm, closed fist, peace, three fingers, thumbs up, point, pinch recognised geometrically with no recording, plus the **open palm → close fist** combo bound to **Take screenshot**; each one is enabled and assigned independently | `ml/PoseRecognizer.kt`, `service/QuickPoseEngine.kt`, `ui/quick/` |
| **3. Gesture Sequences** — chain gestures in order, configurable max gap, required hand, per-step confidence, repetition count, cancellation gesture | `actions/SequenceEngine.kt`, `ui/sequences/` |
| **4. Personal Gesture Library** — name, recorded samples + extracted features, classifier configuration, assigned action, sample count, confidence threshold, creation date, enabled/disabled; edit, duplicate, export, import, delete | `data/`, `ui/library/` |
| **5. Gesture Testing Lab** — expected vs detected, accuracy over live test trials, false detections, latency, pass/fail, plus an honest leave-one-out check on the stored samples | `ui/lab/TestingLabFragment.kt` |
| **6. APK build & delivery** — complete Android Studio project, release signing config, GitHub Actions CI, install instructions, physical-device test checklist | `app/build.gradle.kts`, `.github/workflows/android.yml`, `docs/BUILD.md` |

---

## Recognition pipeline

```
camera frame ─▶ MediaPipe Hand Landmarker (21 landmarks, GPU → CPU fallback, offline)
             ├─▶ built-in pose recogniser (finger geometry)  ─▶ held pose / open→fist combo ─▶ action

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

### Built-in quick gestures

Recording your own gesture is the point of the app, but it is not the only way to get
started. Seven hand poses are recognised **geometrically** — no recording, no training,
no database entry — from the 21 landmarks alone:

| Pose | Recognised by |
|---|---|
| Open palm | all five fingers extended |
| Closed fist | the four long fingers curled |
| Peace / V | index + middle extended, ring + pinky curled |
| Three fingers | index, middle, ring extended |
| Thumbs up | closed hand with the thumb pointing up |
| Point up | only the index extended |
| Pinch / OK | thumb tip on the index tip, other fingers extended |

Plus one combo: **open palm → close fist** within two seconds. That combo ships bound to
the new **Take screenshot** action, so the fastest possible demo of the app is: open your
hand, close it, get a screenshot.

Each pose is armed or disarmed individually and can be bound to any action (screenshot,
flashlight, media, an app, Home/Back, scrolling, a custom sequence…), exactly like a
recorded gesture. Recognition runs in the same foreground service and the same camera
pipeline as everything else.

* Screenshots use the Android 12+ accessibility global action, so the HandMotion
  accessibility service must be enabled; on older releases the app says so instead of
  silently failing.
* A pose must be held briefly (450 ms by default) and fires **once per hold** — release
  it before it can fire again.
* Geometry, not templates: the same thresholds work for a large hand close to the lens
  and a small one far away. `tools/validate_poses.py` mirrors the Kotlin recogniser and
  checks 35/35 synthetic poses across rotation, scale and position, plus 174/175 under
  1.2% landmark noise.

---

## When the camera does not see your hand

Hand tracking fails for a handful of well-known reasons, and each one is handled
explicitly instead of leaving a black preview:

| Problem | What the app does |
|---|---|
| The device cannot create MediaPipe's **GPU** delegate | retries automatically with the **CPU** delegate; the delegate in use is shown in the Studio and in Settings |
| The camera is **busy** (another app, or the recognition service while a screen is open) | the service releases the camera to the Studio / Testing Lab and takes it back afterwards; a busy camera is retried 3× before an error is shown |
| A **frame timestamp** repeats or goes backwards | MediaPipe silently stops producing results — timestamps are converted to ms and forced strictly increasing |
| The detector **errors repeatedly** at runtime | it is rebuilt on the CPU delegate after 8 consecutive errors |
| No **front camera** | falls back to the back camera |
| **Camera permission** missing | reported up front instead of a `SecurityException` |
| The **skeleton is drawn upside down / offset** from the preview | landmarks are mapped with the same FILL_CENTER transform as the `PreviewView`, with no vertical flip |
| A screen is reopened and the camera stays black | the controller owns its executor and threads, so it can be created and destroyed with the screen |
| Detection thresholds too strict at arm's length | lowered to 0.4 for detection, presence and tracking |

Both the Studio and the Testing Lab show a **live pose chip** (e.g. "✊ Closed fist · 87%")
and a status line ("Camera: front · GPU delegate · 14 fps"), so it is obvious whether the
camera sees the hand at all. Settings → *Camera diagnostics* shows the same information
for the background service.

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

The website download must be a **real APK** (about 20–35 MB) from GitHub Releases. A tiny HTML file saved as `.apk` makes Android refuse the package (*problem parsing the package* / *app not compatible*). If Play Protect warns on sideload, choose **Install anyway**.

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
    ml/          landmark model, feature extractor, template classifier, detector,
                 geometric pose recogniser (built-in quick gestures)
    data/        Room entities/DAOs, repositories, DataStore settings
    actions/     action types, action executor, gesture-sequence engine
    camera/      CameraX controller (delegate fallback, retries, camera sharing),
                 21-landmark skeleton overlay
    service/     foreground recognition service, accessibility service, overlay, boot
    ui/          Library, Studio, Quick gestures, Action assignment, Sequences,
                 Testing Lab, Settings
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
