# Building and installing HandMotion AI

## Requirements

| Tool | Version |
|---|---|
| Android Studio | Hedgehog (2023.1.1) or newer |
| JDK | 17 |
| Android SDK | compileSdk 35, minSdk 26 |
| Gradle | 8.7 (bundled via `gradlew`) |
| Kotlin | 2.0.20 |
| AGP | 8.5.2 |

## 1. Open or build from the command line

```bash
cd Mohsen-hand-AI
./gradlew :app:assembleDebug
```

Output: `app/build/outputs/apk/debug/app-debug.apk`

```bash
./gradlew :app:assembleRelease
```

Output: `app/build/outputs/apk/release/app-release.apk`

The website download button points at GitHub Releases (`app-release.apk`), **not** at a same-origin URL with a `download` attribute. A 302 HTML body saved as `.apk` is the usual reason Android reports *There was a problem parsing the package* / *the app is not compatible*.

Android Studio: **File → Open** the repository folder, wait for Gradle sync, then
**Run → Run 'app'**.

## 2. Release signing

`app/build.gradle.kts` has a `release` signing config:

* If `KEYSTORE_FILE`, `KEYSTORE_PASSWORD`, `KEY_ALIAS` and `KEY_PASSWORD` are present
  (environment variables, or `KEYSTORE_FILE` in `local.properties`), the release build is
  signed with that keystore.
* Otherwise it falls back to the debug key so CI can always produce an installable APK.

Create a real keystore before publishing:

```bash
keytool -genkeypair -v -keystore handmotion.jks -keyalg RSA -keysize 2048 \
  -validity 10000 -alias handmotion
```

Then either export the environment variables, or put in `local.properties`
(git-ignored):

```properties
KEYSTORE_FILE=/absolute/path/handmotion.jks
```

and provide the passwords via environment variables. **Never commit the keystore.**

## 3. Install on a physical device

1. Enable **Developer options → USB debugging** on the phone.
2. `adb install -r app/build/outputs/apk/debug/app-debug.apk`
3. Open **HandMotion AI**.

Or copy the APK to the phone and open it with a file manager (enable
"Install unknown apps" for that source).

## 4. First-run permissions

| Permission | Why | Required |
|---|---|---|
| Camera | Seeing your hand | **Yes** |
| Notifications | Foreground recognition notification | Recommended |
| Display over other apps | Floating "gesture → action" feedback | Optional |
| Accessibility service | Back / Home / Recents / Notifications / scroll / tap actions | Optional |
| Modify system settings | Brightness actions | Optional |

## 5. Using the app

1. **Studio → Create** a name, hold your hand in front of the camera.
2. **Start recording**, perform the movement, **Stop**. Repeat 3–5 times.
3. **Analyze samples** — check the consistency score.
4. Watch the **recognition preview** match your live gesture.
5. **Save**, then **Assign an action** (launch app, media, volume, brightness, photo,
   navigation, scroll, accessibility, action sequence).
6. Open **Settings → Recognition service** and enable it. The service runs in the
   foreground and keeps recognizing after you leave the app.
7. Use the **Testing Lab** to measure real accuracy, false detections and latency.

## 6. Gesture sequences

**Sequences → Create**: pick the gesture steps in order, set the maximum time between
gestures, the required hand, the per-step confidence, the repetition count, a cancellation
gesture, and the action that fires when the sequence completes.

Example: `Open palm → Point → Swipe left` → *Launch camera*.

## 7. Persistence and updates

* Gestures, samples, action bindings and sequences live in the Room database
  (`handmotion.db`, version 1). They survive process death, device reboots and app
  restarts, and they are carried across compatible updates because Room migrations are
  versioned (`fallbackToDestructiveMigration` is deliberately **not** used).
* `BootReceiver` re-starts recognition after a reboot if the service was enabled.
* Export/import (Settings, or the library item menu) writes a portable JSON document with
  the extracted features, so a gesture can be moved to another device without
  re-recording.

## 8. CI

`.github/workflows/android.yml` builds both APKs on every push and pull request and
uploads them as artifacts (`handmotion-debug`, `handmotion-release`). Release signing
uses the repository secrets listed above when they are configured.
