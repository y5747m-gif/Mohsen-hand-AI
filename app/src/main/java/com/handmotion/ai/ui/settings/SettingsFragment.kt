package com.handmotion.ai.ui.settings

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.fragment.findNavController
import com.handmotion.ai.R
import com.handmotion.ai.data.SettingsRepository
import com.handmotion.ai.databinding.FragmentSettingsBinding
import com.handmotion.ai.service.RecognitionBus
import com.handmotion.ai.service.RecognitionService
import com.handmotion.ai.ui.HandMotionViewModel
import com.handmotion.ai.ui.MainActivity
import com.handmotion.ai.ui.common.SimpleTextWatcher
import com.handmotion.ai.ui.common.configureRange
import kotlinx.coroutines.launch

/** App settings: recognition service, permissions, recognition tuning, library backup. */
class SettingsFragment : Fragment() {

    private var _binding: FragmentSettingsBinding? = null
    private val binding get() = _binding!!
    private val vm: HandMotionViewModel by activityViewModels()

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        _binding = FragmentSettingsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val activity = requireActivity() as MainActivity

        binding.serviceSwitch.setOnCheckedChangeListener { btn, checked ->
            if (!btn.isPressed) return@setOnCheckedChangeListener
            viewLifecycleOwner.lifecycleScope.launch {
                vm.settings.setServiceEnabled(checked)
                if (checked) RecognitionService.start(requireContext())
                else RecognitionService.stop(requireContext())
            }
        }

        binding.permissionCamera.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                requestPermissions(arrayOf(android.Manifest.permission.CAMERA), 1001)
            }
        }
        binding.permissionNotifications.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1002)
            }
        }
        binding.permissionOverlay.setOnClickListener {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION).apply {
                data = android.net.Uri.fromParts("package", requireContext().packageName, null)
            })
        }
        binding.permissionAccessibility.setOnClickListener {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        binding.permissionWriteSettings.setOnClickListener {
            startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS).apply {
                data = android.net.Uri.fromParts("package", requireContext().packageName, null)
            })
        }

        // Background protection: battery optimization exemption + auto-start.
        binding.batteryOptimization.setOnClickListener {
            val pm = requireContext().getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            if (pm.isIgnoringBatteryOptimizations(requireContext().packageName)) {
                binding.batteryOptimizationStatus.text =
                    getString(R.string.settings_battery_optimization_on)
            } else {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = android.net.Uri.parse("package:${requireContext().packageName}")
                }
                try {
                    startActivity(intent)
                } catch (e: Exception) {
                    // Some OEMs hide the dialog; fall back to the app's battery page.
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                }
            }
        }

        binding.autostart.setOnClickListener {
            // No public API for auto-start; open the manufacturer's auto-start page
            // where one exists, otherwise the app details page (manual step).
            val context = requireContext()
            val candidates = listOf(
                "com.miui.securitycenter.MainActivity",          // Xiaomi / POCO / Redmi
                "com.coloros.safecenter.MainActivity",           // OPPO / Realme / OnePlus
                "com.vivo.safecenter.MainActivity",              // vivo
                "com.hihonor.safecenter.MainActivity"            // Honor
            )
            var opened = false
            for (activity in candidates) {
                val intent = Intent(activity).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (intent.resolveActivity(context.packageManager) != null) {
                    try {
                        startActivity(intent)
                        opened = true
                        break
                    } catch (e: Exception) {
                        // try the next candidate
                    }
                }
            }
            if (!opened) {
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = android.net.Uri.fromParts("package", context.packageName, null)
                    }
                )
            }
        }

        updateBatteryOptimizationStatus()

        binding.thresholdSlider.configureRange(0.5f, 0.99f, 0.01f, 0.85f)
        binding.thresholdSlider.addOnChangeListener { _, value, _ ->
            binding.thresholdValue.text = "Threshold ${"%.2f".format(value)}"
            viewLifecycleOwner.lifecycleScope.launch { vm.settings.setDefaultThreshold(value) }
        }

        binding.holdTime.addTextChangedListener(SimpleTextWatcher { text ->
            val v = text.toLongOrNull() ?: return@SimpleTextWatcher
            viewLifecycleOwner.lifecycleScope.launch { vm.settings.setMinHoldMs(v.coerceIn(100, 3000)) }
        })

        binding.mirrorSwitch.setOnCheckedChangeListener { _, checked ->
            viewLifecycleOwner.lifecycleScope.launch { vm.settings.setMirrorPreview(checked) }
        }
        binding.feedbackSwitch.setOnCheckedChangeListener { _, checked ->
            viewLifecycleOwner.lifecycleScope.launch { vm.settings.setShowFeedback(checked) }
        }

        binding.openQuick.setOnClickListener {
            findNavController().navigate(R.id.quickGesturesFragment)
        }

        binding.exportAll.setOnClickListener { activity.pickExportFile("handmotion-library.json") }
        binding.importAll.setOnClickListener { activity.pickImportFile() }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    vm.settings.defaultThreshold.collect { v ->
                        val clamped = v.coerceIn(0.5f, 0.99f)
                        if (Math.abs(binding.thresholdSlider.value - clamped) > 0.001f) {
                            binding.thresholdSlider.value = clamped
                        }
                        binding.thresholdValue.text = "Threshold ${"%.2f".format(clamped)}"
                    }
                }
                launch {
                    vm.settings.minHoldMs.collect { v ->
                        if (binding.holdTime.text.toString() != v.toString()) {
                            binding.holdTime.setText(v.toString())
                        }
                    }
                }
                launch {
                    vm.settings.mirrorPreview.collect { v -> binding.mirrorSwitch.isChecked = v }
                }
                launch {
                    vm.settings.showFeedback.collect { v -> binding.feedbackSwitch.isChecked = v }
                }
                launch {
                    RecognitionBus.state.collect { state ->
                        binding.serviceSwitch.isChecked = state.serviceRunning
                        binding.diagCamera.text = when {
                            !state.serviceRunning -> getString(R.string.settings_diagnostics_idle)
                            !state.cameraActive -> getString(R.string.settings_diagnostics_no_camera)
                            else -> getString(
                                R.string.settings_diagnostics_fmt,
                                if (state.handPresent) "hand detected" else "no hand",
                                if (state.detectorDelegate.isBlank()) "-" else state.detectorDelegate,
                                state.cameraFps.toInt(),
                                if (state.detectedPose.isBlank() || state.detectedPose == "none")
                                    "-" else state.detectedPoseLabel,
                                (state.poseConfidence * 100).toInt()
                            )
                        }
                        if (state.errorMessage.isNotBlank()) {
                            binding.diagCamera.text = state.errorMessage
                        }
                    }
                }
                launch {
                    vm.settings.quickAssignments.collect { map ->
                        val enabled = map.values.count { it.enabled && it.hasAction }
                        binding.diagQuick.text =
                            getString(R.string.settings_quick_status_fmt, enabled, map.size)
                    }
                }
                launch {
                    vm.gestures.observeGestures().collect { list ->
                        binding.libraryStats.text =
                            "${list.size} gesture(s), ${list.count { it.enabled }} enabled"
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Re-check after returning from the battery-optimization dialog.
        updateBatteryOptimizationStatus()
    }

    private fun updateBatteryOptimizationStatus() {
        try {
            val pm = requireContext().getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            val ignoring = pm.isIgnoringBatteryOptimizations(requireContext().packageName)
            binding.batteryOptimizationStatus.text = getString(
                if (ignoring) R.string.settings_battery_optimization_on
                else R.string.settings_battery_optimization_off
            )
        } catch (e: Exception) {
            binding.batteryOptimizationStatus.text =
                getString(R.string.settings_battery_optimization_off)
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
