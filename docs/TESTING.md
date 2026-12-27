# Testing on a physical Android device

## Prerequisites

* Android 8.0 (API 26) or newer.
* Front camera.
* USB debugging enabled, or copy the APK to the device.

## Install

```bash
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Test checklist

### A. First launch and permissions

1. Open the app. Grant **camera** when prompted.
2. **Settings** → verify each permission row:
   * Camera — granted
   * Notifications — granted (needed for the foreground service)
   * Display over other apps — grant to see the floating feedback
   * Accessibility service — grant to enable Back / Home / Recents / scroll / tap
   * Modify system settings — grant to enable brightness actions

### B. Gesture Studio

1. Go to **Studio**, enter a name, e.g. "My wave".
2. Hold your hand in front of the camera: the **21-landmark skeleton** should appear and
   follow your hand, with a red wrist trail.
3. **Start recording**, perform the movement once, **Stop recording**. Expect the sample
   counter to increase and a row to appear in the analysis table.
4. Repeat until you have 3–5 samples.
5. **Analyze samples** — note the consistency percentage.
6. Perform the gesture again and watch the **recognition preview**: it should show
   "Match: This gesture (xx%)".
7. **Save gesture** → you are taken to the action assignment screen.
8. Assign e.g. **Media → Play / pause music**, **Save action**.

### C. Action execution

1. Open **Settings** and enable **Run recognition in the background**.
2. The notification "HandMotion AI is listening" appears.
3. Leave the app (go home), hold your hand in front of the camera and perform the gesture.
   Expect the overlay "My wave → Play / pause music" and the music to toggle.
4. Test the other action types: **Launch app**, **Volume up/down**, **Brightness**,
   **Take photo**, **Home / Back / Recents / Notifications**, **Scroll down**,
   **Open settings**, **Run action sequence**.

### D. Gesture library

1. **Library** → every gesture shows its action, sample count and threshold.
2. Toggle **enabled** off and on: the gesture must stop/start being recognized.
3. **Duplicate**, then **Delete** the copy.
4. **Edit** the original: add one more sample, save, verify the sample count increased.
5. **Export** the gesture (share sheet), then **import** it back from Settings — the
   gesture must still work without re-recording.

### E. Gesture sequences

1. Create two gestures.
2. **Sequences → Create**: add gesture A then gesture B.
3. Set **maximum time between gestures** to 3000 ms, **required hand** to Any,
   **repetition count** to 1, **cancellation gesture** to a third gesture.
4. Assign **Launch app → Camera**, save.
5. Perform A → B within the time limit: the camera should open.
6. Perform A → (wait > 3 s): nothing should happen.
7. Perform A → cancellation gesture: nothing should happen.

### F. Testing Lab

1. Select a gesture, press **Start test**.
2. Perform the gesture 10 times, leaving the frame between repetitions.
3. Check: expected name, detected name, accuracy out of 10, false detections, latency.
4. Verdict must be **PASS** for ≥ 8 correct and 0 false detections.
5. Press **Run leave-one-out check**: the result is reported separately and labelled as
   training-sample only.
6. Record a deliberately *bad* gesture (e.g. two very similar poses): the Lab should
   report failures and false detections — this is the intended honest behaviour.

### G. Persistence

1. Force-stop the app, reopen: all gestures, actions and settings remain.
2. Reboot the device with recognition enabled: the service restarts automatically.
3. Install a newer build over the old one (`adb install -r`): the library must survive.

## Performance expectations

* Feature extraction + classification: a few milliseconds on a mid-range phone.
* Camera analysis at 640×480 with the GPU delegate, ~30 fps.
* Recognition service keeps a 75-frame buffer (≈ 2.5 s) in memory.

## Troubleshooting

| Symptom | Fix |
|---|---|
| Skeleton does not appear | Camera permission missing; hand too far; bright backlight |
| "No match yet" in the preview | Fewer than 3 samples, or the live gesture differs from the recordings |
| Gesture fires repeatedly | Lower the confidence threshold in the gesture's action screen, or record more consistent samples |
| Back/Home/scroll does nothing | Enable the HandMotion accessibility service |
| Brightness does nothing | Grant "Modify system settings" |
| No floating feedback | Grant "Display over other apps" |
| Service stops when the app is swiped away | Disable battery optimisation for HandMotion AI |
