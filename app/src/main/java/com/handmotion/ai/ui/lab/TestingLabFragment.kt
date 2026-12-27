package com.handmotion.ai.ui.lab

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.lifecycleScope
import com.handmotion.ai.R
import com.handmotion.ai.camera.CameraCoordinator
import com.handmotion.ai.camera.HandCameraController
import com.handmotion.ai.data.db.Converters
import com.handmotion.ai.data.db.GestureEntity
import com.handmotion.ai.databinding.FragmentTestingLabBinding
import com.handmotion.ai.ml.FeatureExtractor
import com.handmotion.ai.ml.HandFrame
import com.handmotion.ai.ml.HandPose
import com.handmotion.ai.ml.PoseRecognizer
import com.handmotion.ai.ui.HandMotionViewModel
import com.handmotion.ai.ui.common.SimpleSpinnerListener
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Gesture Testing Lab.
 *
 * Measures recognition on gestures the user performs *right now*: expected vs detected,
 * accuracy over the recorded test trials, false detections, latency and an overall
 * pass/fail verdict. It also runs a leave-one-out check over the stored training samples
 * and reports it separately — the app never presents training-sample accuracy as
 * real-world accuracy.
 *
 * A live pose read-out under the preview shows what the camera currently sees, so a test
 * that fails because the hand is not detected is immediately distinguishable from one
 * that fails because the gesture differs.
 */
class TestingLabFragment : Fragment(), HandCameraController.Listener {

    private var _binding: FragmentTestingLabBinding? = null
    private val binding get() = _binding!!
    private val vm: HandMotionViewModel by activityViewModels()

    private var camera: HandCameraController? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private val buffer = ArrayList<HandFrame>()
    private var handPresent = false
    private var testing = false
    private var expectedId: Long = 0L
    private var expectedName: String = ""

    /** Snapshot of the gestures currently shown in the spinner (index -> gesture). */
    private var spinnerGestures: List<GestureEntity> = emptyList()

    private var trials = 0
    private var correct = 0
    private var falseDetections = 0
    private var lastLatencyMs = 0L
    private var testSessionId = 0
    private var lastTrialAt = 0L

    private val cameraPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> if (granted) startCamera() }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        _binding = FragmentTestingLabBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        binding.gestureSpinner.adapter = ArrayAdapter(
            requireContext(), android.R.layout.simple_spinner_dropdown_item, listOf("Select a gesture")
        )
        binding.gestureSpinner.setOnItemSelectedListener(SimpleSpinnerListener { index ->
            val gestures = spinnerGestures
            if (index in gestures.indices) {
                expectedId = gestures[index].id
                expectedName = gestures[index].name
            } else {
                expectedId = 0L
                expectedName = ""
            }
        })

        binding.testButton.setOnClickListener { toggleTest() }
        binding.crossValidationButton.setOnClickListener { runCrossValidation() }

        binding.expectedValue.text = "—"
        binding.detectedValue.text = "—"
        binding.accuracyValue.text = "—"
        binding.falseValue.text = "0"
        binding.latencyValue.text = "—"
        binding.verdict.text = getString(R.string.test_idle)
        binding.poseChip.text = getString(R.string.studio_pose_waiting)

        refreshGestureSpinner()

        viewLifecycleOwner.lifecycleScope.launch {
            vm.gestures.observeGestures().collect { refreshGestureSpinner() }
        }

        if (ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        ) startCamera()
        else cameraPermission.launch(Manifest.permission.CAMERA)
    }

    private fun refreshGestureSpinner() {
        val gestures = vm.allGestures.value
        spinnerGestures = gestures
        val names = gestures.map { it.name }
        binding.gestureSpinner.adapter = ArrayAdapter(
            requireContext(), android.R.layout.simple_spinner_dropdown_item,
            if (names.isEmpty()) listOf("No gestures yet") else names
        )
        if (expectedId > 0) {
            val idx = gestures.indexOfFirst { it.id == expectedId }
            if (idx >= 0) binding.gestureSpinner.setSelection(idx)
        }
    }

    private fun startCamera() {
        if (_binding == null) return
        // Claim the camera BEFORE binding so the background recognition service
        // starts releasing it (it polls every 250 ms); binding first would make our
        // session race the service's and the camera would "conflict" again.
        CameraCoordinator.acquireUiCamera()
        // One controller per view: reusing it keeps start() idempotent across
        // onViewCreated / onResume / permission-callback without rebinding races.
        val controller = camera ?: HandCameraController(requireContext()).also {
            it.mirror = true
            it.listener = this
            camera = it
        }
        controller.start(viewLifecycleOwner, binding.preview)
    }

    private fun releaseCamera() {
        camera?.stop()
        camera = null
    }

    private fun toggleTest() {
        if (expectedId <= 0) {
            Toast.makeText(requireContext(), "Choose a gesture to test first", Toast.LENGTH_SHORT)
                .show()
            return
        }
        testing = !testing
        if (testing) {
            trials = 0; correct = 0; falseDetections = 0; lastLatencyMs = 0
            testSessionId++
            lastTrialAt = 0L
            buffer.clear()
            binding.testButton.text = getString(R.string.stop_test)
            binding.testButton.setIconResource(R.drawable.ic_stop)
            binding.expectedValue.text = expectedName
            binding.detectedValue.text = "—"
            binding.verdict.text = "Testing…"
            binding.verdict.setTextColor(0xFF9AA4B2.toInt())
            binding.falseValue.text = "0"
            binding.latencyValue.text = "—"
            binding.accuracyValue.text = "—"
        } else {
            binding.testButton.text = getString(R.string.start_test)
            binding.testButton.setIconResource(R.drawable.ic_play)
            updateResults()
        }
    }

    private fun updateResults() {
        if (trials == 0) {
            binding.accuracyValue.text = "—"
            binding.verdict.text = getString(R.string.test_idle)
            return
        }
        val accuracy = correct.toFloat() / trials
        binding.accuracyValue.text = getString(R.string.test_result_fmt, correct, trials)
        binding.falseValue.text = falseDetections.toString()
        binding.latencyValue.text = getString(R.string.latency_fmt, lastLatencyMs)
        val pass = accuracy >= 0.8f && falseDetections == 0
        binding.verdict.text =
            if (pass) getString(R.string.test_success) else getString(R.string.test_fail)
        binding.verdict.setTextColor(if (pass) 0xFF4ADE80.toInt() else 0xFFFF6B6B.toInt())
    }

    /** Classifies the last appearance of the hand as one test trial. */
    private fun onTrial() {
        val frames = buffer.toList()
        if (frames.size < MIN_TRIAL_FRAMES) return
        // The buffer is consumed: one appearance of the hand = one trial.
        buffer.clear()
        lastTrialAt = System.currentTimeMillis()
        val sessionId = testSessionId
        viewLifecycleOwner.lifecycleScope.launch {
            val result = withContext(Dispatchers.Default) {
                val features = FeatureExtractor.extract(frames) ?: return@withContext null
                val classifier = vm.gestures.classifier()
                val t0 = android.os.SystemClock.elapsedRealtime()
                val r = classifier.classify(features)
                val latency = android.os.SystemClock.elapsedRealtime() - t0
                r to latency
            } ?: return@launch
            if (sessionId != testSessionId) return@launch
            val r = result.first
            lastLatencyMs = result.second
            trials++
            if (r.accepted && r.gestureId == expectedId) {
                correct++
                binding.detectedValue.text = expectedName
                binding.detectedValue.setTextColor(0xFF4ADE80.toInt())
            } else if (r.accepted) {
                falseDetections++
                val name = vm.allGestures.value.firstOrNull { it.id == r.gestureId }?.name
                    ?: "Unknown"
                binding.detectedValue.text = name
                binding.detectedValue.setTextColor(0xFFFFD166.toInt())
            } else {
                binding.detectedValue.text = "No match"
                binding.detectedValue.setTextColor(0xFFFF6B6B.toInt())
            }
            updateResults()
        }
    }

    /**
     * Leave-one-out check over the stored training samples: for every sample, classify
     * it against a classifier built from all *other* samples. Reported separately from
     * the live test accuracy.
     */
    private fun runCrossValidation() {
        if (expectedId <= 0) {
            Toast.makeText(requireContext(), "Choose a gesture first", Toast.LENGTH_SHORT).show()
            return
        }
        binding.crossValidationValue.text = "Running…"
        viewLifecycleOwner.lifecycleScope.launch {
            val outcome = withContext(Dispatchers.Default) {
                val all = vm.gestures.getSamples(expectedId).mapNotNull {
                    Converters().jsonToFeatures(it.featuresJson)
                }
                if (all.size < 3) return@withContext -1 to all.size
                var ok = 0
                for (i in all.indices) {
                    val templates = mapOf(expectedId to all.filterIndexed { idx, _ -> idx != i })
                    val classifier = com.handmotion.ai.ml.GestureClassifier(
                        templates, mapOf(expectedId to 0.85f)
                    )
                    val r = classifier.classify(all[i])
                    if (r.accepted && r.gestureId == expectedId) ok++
                }
                ok to all.size
            }
            if (outcome.first < 0) {
                binding.crossValidationValue.text =
                    "Leave-one-out needs at least 3 stored samples (found ${outcome.second})."
            } else {
                binding.crossValidationValue.text =
                    getString(R.string.cross_validation_result, outcome.first, outcome.second) +
                        " — measured on stored training samples only."
            }
        }
    }

    // ------------------------------------------------------------------ camera

    override fun onHandFrame(frame: HandFrame?) {
        if (_binding == null) return
        if (frame == null) {
            handPresent = false
            binding.skeleton.setHand(null)
            binding.poseChip.text = getString(R.string.studio_pose_waiting)
            if (testing && buffer.size >= MIN_TRIAL_FRAMES) onTrial()
            return
        }
        handPresent = true
        binding.skeleton.setHand(frame.landmarks)
        val reading = PoseRecognizer.recognize(frame)
        binding.poseChip.text = if (reading.pose == HandPose.NONE) {
            getString(R.string.studio_pose_unknown)
        } else {
            getString(
                R.string.studio_pose_fmt,
                reading.pose.emoji,
                reading.pose.label,
                reading.confidence * 100
            )
        }
        if (testing) {
            buffer.add(frame)
            if (buffer.size > MAX_TRIAL_FRAMES) buffer.removeAt(0)
        }
    }

    override fun onStatus(status: HandCameraController.CameraStatus) {
        if (_binding == null) return
        if (!status.running && status.message.isNotBlank()) {
            binding.poseChip.text = status.message
        }
    }

    override fun onError(message: String) {
        if (_binding == null) return
        Toast.makeText(requireContext(), message, Toast.LENGTH_LONG).show()
    }

    override fun onResume() {
        super.onResume()
        CameraCoordinator.acquireUiCamera()
        startCamera()
    }

    override fun onPause() {
        super.onPause()
        if (testing) toggleTest()
        releaseCamera()
        CameraCoordinator.releaseUiCamera()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        camera?.stop()
        camera = null
        CameraCoordinator.releaseUiCamera()
        _binding = null
    }

    companion object {
        const val MIN_TRIAL_FRAMES = 10
        const val MAX_TRIAL_FRAMES = 90
    }
}
