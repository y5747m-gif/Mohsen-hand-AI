# Changelog

## 2.0.0 — restructure, redesign, recalibration

### Added
- **Native control centre** (`MainActivity`): live protection state, faces / FPS / alerts /
  uptime metrics, permission checklist with one-tap fixes, calibration panel and engine
  diagnostics.
- `core/` package: `GuardBus` (single observable state), `GuardCalibration` +
  `GuardSensitivity` presets, `GuardRuntime` (heartbeat), `GuardController` (start/stop),
  `PermissionAudit`, `AppContainer`.
- `GuardServiceBase`: one correct implementation of channel creation, typed
  `startForeground`, duration-limited wake lock and the 30 s heartbeat.
- `GuardWatchdog`: AlarmManager self-healing that restarts protection after an OEM task
  killer or a crash, and re-arms after reboot and task removal.
- **Fully offline web UI**: MediaPipe face detection (JS + WASM + model) and the Cairo
  font are bundled in `assets/web/` and served from a secure virtual origin.
- Sensitivity / sound / vibration / overlay / threat-notification settings, stored in
  DataStore and applied live.
- `GuardWebActivity` for the full Eye Guard UI (blur styles, alert bubbles, language).
- Design tokens (`dimens.xml`, new colours, card/button styles) and Arabic + English
  strings for every new surface.

### Changed
- `MainActivity` is no longer a WebView with a two-widget bar; the web UI now lives in
  its own activity behind the "open the full UI" button.
- The Eye Guard service reads its thresholds from the calibration model instead of a
  hardcoded yaw limit, and publishes state to `GuardBus`.
- Alert sound/vibration/notification can be switched off independently.
- `BootReceiver` restores protection through the same runtime flag + watchdog path.

### Fixed
- One malformed frame can no longer kill background protection.
- Protection no longer dies silently: a stale heartbeat is detected and the service is
  restarted.
- The web UI no longer needs internet on first run (CDN dependency removed).
- Wake lock is released on destroy, so the service cannot drain the battery after a stop.

## 1.3.1
- Stable APK signing key in CI, monotonic `versionCode`, `apksigner` verification gate.
