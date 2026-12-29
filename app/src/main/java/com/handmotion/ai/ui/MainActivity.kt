package com.handmotion.ai.ui

import android.Manifest
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.handmotion.ai.R
import com.handmotion.ai.core.AppContainer
import com.handmotion.ai.core.GuardBus
import com.handmotion.ai.core.GuardCalibration
import com.handmotion.ai.core.GuardController
import com.handmotion.ai.core.GuardLevel
import com.handmotion.ai.core.GuardRuntime
import com.handmotion.ai.core.GuardSensitivity
import com.handmotion.ai.core.GuardSnapshot
import com.handmotion.ai.core.PermissionAudit
import com.handmotion.ai.core.PermissionStatus
import com.handmotion.ai.core.GuardPermission
import com.handmotion.ai.databinding.ActivityMainBinding
import com.handmotion.ai.databinding.ItemPermissionBinding
import com.handmotion.ai.service.GuardWatchdog
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Control centre for يلا يا حِشَري (Yalla Ya Hashari).
 *
 * v2.0 replaces the old "two widgets above a WebView" screen with a real dashboard:
 *
 * * **live engine state** from [GuardBus] — the same snapshot the service publishes, so
 *   what the user sees here is what is actually running (not a guess from a preference);
 * * **permission checklist** — every permission the engine can use, why it matters, and a
 *   one-tap fix, instead of requesting things mid-flow and hoping;
 * * **calibration** — the three sensitivity presets plus alert switches, stored in
 *   DataStore and applied live by the service;
 * * **diagnostics** — camera, MediaPipe delegate and watchdog heartbeat, for the times a
 *   phone decides to kill background work.
 *
 * The gesture/lab/studio screens of the HandMotion AI project remain available through
 * [GuardWebActivity] for the full Eye Guard UI.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private val settings by lazy { AppContainer.settings(this) }
    private val runtime by lazy { AppContainer.runtime(this) }

    /** Guards against listeners firing while the UI is being populated. */
    private var bindingControls = false

    /** Last calibration rendered, so edits are always a copy of the stored state. */
    private var currentCalibration: GuardCalibration = GuardCalibration.DEFAULT

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startProtection()
        } else {
            toast(getString(R.string.camera_permission_required))
            refreshPermissions()
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        // Protection keeps working either way (best effort) — the checklist shows the state.
        startProtection()
        refreshPermissions()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.toggleProtectionButton.setOnClickListener { onToggleProtection() }
        binding.openWebUiButton.setOnClickListener {
            startActivity(Intent(this, GuardWebActivity::class.java))
        }
        binding.resetCalibrationButton.setOnClickListener { onResetCalibration() }
        setupCalibrationControls()
        observeEngine()
    }

    override fun onResume() {
        super.onResume()
        refreshPermissions()
        // The dashboard is useful only if it reflects reality: re-read the persisted
        // calibration and the runtime heartbeat every time the user comes back.
        renderDiagnostics(GuardBus.state.value)
    }

    // ------------------------------------------------------------------ engine state

    private fun observeEngine() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                GuardBus.state.collectLatest { snapshot -> render(snapshot) }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                settings.guardCalibration.collectLatest { calibration ->
                    renderCalibration(calibration)
                }
            }
        }
    }

    private fun render(snapshot: GuardSnapshot) {
        val enabled = GuardController.isEnabled(this)
        // "enabled but not running" is a real state: the service was killed and the
        // watchdog is bringing it back. Showing it as "off" would be a lie.
        val waking = enabled && !snapshot.running
        val level = when {
            !enabled && !snapshot.running -> GuardLevel.STOPPED
            snapshot.running -> snapshot.level
            else -> GuardLevel.STOPPED
        }

        if (waking) {
            binding.statusEmoji.text = "🔄"
            binding.statusTitle.text = getString(R.string.guard_status_waking_title)
            binding.statusTitle.setTextColor(getColorCompat(R.color.guard_warn))
            binding.statusSubtitle.text = getString(R.string.guard_status_waking_sub)
            binding.metricFaces.text = "—"
            binding.metricFps.text = "—"
            binding.metricAlerts.text = runtime.alertsToday.toString()
            binding.metricUptime.text = formatUptime(snapshot.uptimeMs())
            binding.toggleProtectionButton.text = getString(R.string.guard_action_stop)
            renderDiagnostics(snapshot)
            return
        }

        val (emoji, title, subtitle, color) = when (level) {
            GuardLevel.STOPPED -> Quad(
                "🛡️",
                getString(R.string.guard_status_stopped_title),
                getString(R.string.guard_status_stopped_sub),
                R.color.text_secondary
            )
            GuardLevel.SAFE -> Quad(
                "✅",
                getString(R.string.guard_status_safe_title),
                getString(R.string.guard_status_running_sub),
                R.color.guard_safe
            )
            GuardLevel.WARN -> Quad(
                "⚠️",
                getString(R.string.guard_status_warn_title),
                snapshot.directionLabel ?: getString(R.string.guard_status_running_sub),
                R.color.guard_warn
            )
            GuardLevel.ALERT -> Quad(
                "🚨",
                getString(R.string.guard_status_alert_title),
                snapshot.directionLabel ?: getString(R.string.guard_status_running_sub),
                R.color.guard_alert
            )
        }

        binding.statusEmoji.text = emoji
        binding.statusTitle.text = title
        binding.statusTitle.setTextColor(getColorCompat(color))
        binding.statusSubtitle.text = subtitle

        binding.metricFaces.text = if (snapshot.running) snapshot.faceCount.toString() else "—"
        binding.metricFps.text =
            if (snapshot.running) snapshot.fps.toInt().toString() else "—"
        binding.metricAlerts.text = runtime.alertsToday.toString()
        binding.metricUptime.text = formatUptime(snapshot.uptimeMs())

        binding.toggleProtectionButton.text = if (enabled) {
            getString(R.string.guard_action_stop)
        } else {
            getString(R.string.guard_action_start)
        }

        renderDiagnostics(snapshot)
    }

    private fun renderDiagnostics(snapshot: GuardSnapshot) {
        val heartbeatAge = runtime.heartbeatAt.let {
            if (it == 0L) -1L else System.currentTimeMillis() - it
        }
        binding.diagEngine.text = getString(
            R.string.diag_service_value,
            if (snapshot.running) getString(R.string.diag_on) else getString(R.string.diag_off)
        )
        binding.diagCamera.text = getString(
            R.string.diag_camera_value,
            if (snapshot.cameraReady) getString(R.string.diag_on) else getString(R.string.diag_off),
            snapshot.faceCount,
            snapshot.fps.toInt()
        )
        binding.diagDelegate.text = getString(R.string.diag_delegate_value, snapshot.delegate)
        binding.diagWatchdog.text = getString(
            R.string.diag_watchdog_value,
            if (GuardWatchdog.INTERVAL_MS > 0) getString(R.string.diag_on) else getString(R.string.diag_off),
            if (heartbeatAge < 0L) "—" else "${heartbeatAge / 1000}s"
        )
    }

    // -------------------------------------------------------------------- toggling

    private fun onToggleProtection() {
        if (GuardController.isEnabled(this)) {
            GuardController.stop(this)
            render(GuardBus.state.value.copy(running = false, level = GuardLevel.STOPPED))
            toast(getString(R.string.guard_stopped_toast))
            return
        }
        if (!PermissionAudit.hasCamera(this)) {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            !PermissionAudit.hasNotifications(this)
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        startProtection()
    }

    private fun startProtection() {
        val started = GuardController.start(this)
        if (started) {
            toast(getString(R.string.guard_started_toast))
            if (!android.provider.Settings.canDrawOverlays(this)) {
                toast(getString(R.string.perm_overlay_hint))
            }
        } else {
            toast(getString(R.string.guard_start_failed))
        }
        refreshPermissions()
        render(GuardBus.state.value)
    }

    // ----------------------------------------------------------------- permissions

    private fun refreshPermissions() {
        val items = PermissionAudit.snapshot(this)
        binding.permissionContainer.removeAllViews()
        val inflater = LayoutInflater.from(this)
        items.forEach { status ->
            val row = ItemPermissionBinding.inflate(inflater, binding.permissionContainer, false)
            row.permissionState.text = if (status.granted) "✅" else "⚠️"
            row.permissionTitle.text = getString(status.titleRes)
            row.permissionWhy.text = getString(status.whyRes)
            row.permissionFix.isEnabled = !status.granted
            row.permissionFix.alpha = if (status.granted) 0.4f else 1f
            row.permissionFix.setOnClickListener { fixPermission(status) }
            binding.permissionContainer.addView(row.root)
        }
    }

    private fun fixPermission(status: PermissionStatus) {
        when (status.id) {
            GuardPermission.CAMERA -> cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            GuardPermission.NOTIFICATIONS -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    toast(getString(R.string.perm_notifications_ok))
                }
            }
            else -> {
                val intent = PermissionAudit.fixIntent(this, status.id)
                if (intent != null) {
                    try {
                        startActivity(intent)
                    } catch (t: Throwable) {
                        toast(getString(R.string.perm_fix_failed))
                    }
                }
            }
        }
    }

    // ----------------------------------------------------------------- calibration

    private fun setupCalibrationControls() {
        binding.sensitivityGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked || bindingControls) return@addOnButtonCheckedListener
            val preset = when (checkedId) {
                R.id.sensitivityLow -> GuardSensitivity.LOW
                R.id.sensitivityHigh -> GuardSensitivity.HIGH
                else -> GuardSensitivity.MEDIUM
            }
            applyCalibration { copy(sensitivity = preset) }
            // The detector confidence lives inside the camera pipeline: restart it so the
            // new preset is active immediately instead of after the next app launch.
            GuardController.restart(this)
        }

        binding.switchSound.setOnCheckedChangeListener { _, checked ->
            if (bindingControls) return@setOnCheckedChangeListener
            applyCalibration { copy(soundEnabled = checked) }
        }
        binding.switchVibration.setOnCheckedChangeListener { _, checked ->
            if (bindingControls) return@setOnCheckedChangeListener
            applyCalibration { copy(vibrationEnabled = checked) }
        }
        binding.switchOverlay.setOnCheckedChangeListener { _, checked ->
            if (bindingControls) return@setOnCheckedChangeListener
            applyCalibration { copy(overlayEnabled = checked) }
        }
        binding.switchThreatNotification.setOnCheckedChangeListener { _, checked ->
            if (bindingControls) return@setOnCheckedChangeListener
            applyCalibration { copy(threatNotificationEnabled = checked) }
        }
    }

    private fun renderCalibration(calibration: GuardCalibration) {
        currentCalibration = calibration
        bindingControls = true
        binding.sensitivityGroup.check(
            when (calibration.sensitivity) {
                GuardSensitivity.LOW -> R.id.sensitivityLow
                GuardSensitivity.MEDIUM -> R.id.sensitivityMedium
                GuardSensitivity.HIGH -> R.id.sensitivityHigh
            }
        )
        binding.switchSound.isChecked = calibration.soundEnabled
        binding.switchVibration.isChecked = calibration.vibrationEnabled
        binding.switchOverlay.isChecked = calibration.overlayEnabled
        binding.switchThreatNotification.isChecked = calibration.threatNotificationEnabled
        bindingControls = false
    }

    /** Applies a calibration change to the stored settings (live for the service). */
    private fun applyCalibration(transform: GuardCalibration.() -> GuardCalibration) {
        val updated = currentCalibration.transform()
        currentCalibration = updated
        lifecycleScope.launch {
            settings.setGuardSensitivity(updated.sensitivity)
            settings.setGuardSound(updated.soundEnabled)
            settings.setGuardVibration(updated.vibrationEnabled)
            settings.setGuardOverlay(updated.overlayEnabled)
            settings.setGuardThreatNotification(updated.threatNotificationEnabled)
        }
    }

    private fun onResetCalibration() {
        lifecycleScope.launch {
            settings.resetGuardCalibration()
            GuardController.restart(this@MainActivity)
            toast(getString(R.string.calib_reset_done))
        }
    }

    // ---------------------------------------------------------------------- helpers

    private fun formatUptime(ms: Long): String {
        if (ms <= 0L) return "—"
        val totalMinutes = ms / 60_000L
        val hours = totalMinutes / 60
        val minutes = totalMinutes % 60
        return when {
            hours > 0 -> "${hours}h ${minutes}m"
            minutes > 0 -> "${minutes}m"
            else -> "${ms / 1000}s"
        }
    }

    private fun getColorCompat(resId: Int): Int = androidx.core.content.ContextCompat.getColor(this, resId)

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    // --- compatibility stubs -------------------------------------------------------
    // SettingsFragment (the legacy gesture library settings screen) still calls these;
    // export/import of the gesture library is unchanged and stays in that screen.
    @Suppress("UNUSED_PARAMETER")
    fun pickExportFile(suggestedName: String) {}

    fun pickImportFile() {}

    /** Tiny local tuple so the status mapping stays readable. */
    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)
}
