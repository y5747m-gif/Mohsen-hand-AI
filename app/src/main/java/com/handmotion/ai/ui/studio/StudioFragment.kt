package com.handmotion.ai.ui.studio

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.handmotion.ai.R
import com.handmotion.ai.camera.CameraCoordinator
import com.handmotion.ai.camera.HandCameraController
import com.handmotion.ai.databinding.FragmentStudioBinding
import com.handmotion.ai.ml.FeatureExtractor
import com.handmotion.ai.ml.GestureClassifier
import com.handmotion.ai.ml.GestureFeatures
import com.handmotion.ai.ml.HandFrame
import com.handmotion.ai.ml.HandPose
import com.handmotion.ai.ml.PoseRecognizer
import com.handmotion.ai.ml.SampleStats
import com.handmotion.ai.ui.HandMotionViewModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Gesture Recording Studio — the core of HandMotion AI.
 *
 * Workflow: name the gesture -> live camera with the 21-landmark skeleton and a live
 * pose read-out (so it is immediately obvious that the camera sees the hand) -> record
 * 3–5 samples -> analyze them -> recognition preview -> save -> assign an action.
 *
 * There are no predefined gestures in this flow: you record it and the app learns it.
 * The built-in poses shown in the read-out are only feedback (and, in the Quick
 * gestures screen, optional ready-made triggers).
 */
class StudioFragment : Fragment(), HandCameraController.Listener {

    private var _binding: FragmentStudioBinding? = null
    private val binding get() = _binding!!
    private val vm: HandMotionViewModel by activityViewModels()

    private var camera: HandCameraController? = null

    private val mainHandler = Handler(Looper.getMainLooper())
    private var recording = false

    /** Frames captured during a recording. */
    private val buffer = ArrayList<HandFrame>()

    /** Always-on rolling buffer, used by the live recognition preview. */
    private val liveBuffer = ArrayList<HandFrame>()

    private var handPresent = false

    private val samples = ArrayList<GestureFeatures>()
    private val sampleStats = ArrayList<SampleStats>()
    private var previewClassifier: GestureClassifier? = null
    private var editGestureId: Long = 0L
    private var editSampleOffset = 0

    private val cameraPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) startCamera() else {
            Toast.makeText(requireContext(), "Camera permission is required", Toast.LENGTH_LONG)
                .show()
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        _binding = FragmentStudioBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        editGestureId = arguments?.getLong("gestureId", 0L) ?: 0L

        binding.sampleList.layoutManager = LinearLayoutManager(requireContext())
        binding.sampleList.adapter = SampleAdapter()

        binding.recordButton.setOnClickListener { if (recording) stopRecording() else startRecording() }
        binding.analyzeButton.setOnClickListener { analyzeSamples() }
        binding.saveButton.setOnClickListener { saveGesture() }
        binding.assignButton.setOnClickListener { goToAssign() }
        binding.testButton.setOnClickListener { findNavController().navigate(R.id.testingLabFragment) }
        binding.poseChip.text = getString(R.string.studio_pose_waiting)
        binding.cameraStatus.text = ""

        updateSampleCount()
        ensureCameraPermission()
    }

    private fun ensureCameraPermission() {
        if (ContextCompat.checkSelfPermission(requireContext(), Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED
        ) startCamera()
        else cameraPermission.launch(Manifest.permission.CAMERA)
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
        binding.skeleton.setHand(null)
    }

    // ------------------------------------------------------------------ recording

    private fun startRecording() {
        if (!handPresent) {
            Toast.makeText(requireContext(), R.string.studio_no_hand, Toast.LENGTH_LONG).show()
            return
        }
        recording = true
        buffer.clear()
        binding.recordButton.text = getString(R.string.stop_recording)
        binding.recordButton.setIconResource(R.drawable.ic_stop)
        binding.recordingBadge.visibility = View.VISIBLE
    }

    private fun stopRecording(auto: Boolean = false) {
        if (!recording) return
        recording = false
        binding.recordButton.text = getString(R.string.start_recording)
        binding.recordButton.setIconResource(R.drawable.ic_camera)
        binding.recordingBadge.visibility = View.GONE

        val frames = buffer.toList()
        if (frames.size < MIN_SAMPLE_FRAMES) {
            Toast.makeText(
                requireContext(),
                if (auto) "Hand lost — keep it in the frame while recording"
                else "Movement too short — try a slower, fuller gesture",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        val features = FeatureExtractor.extract(frames) ?: return
        val stats = FeatureExtractor.stats(frames)
        samples.add(features)
        sampleStats.add(stats)
        rebuildPreviewClassifier()
        updateSampleCount()
        binding.sampleList.adapter?.notifyItemInserted(samples.size - 1)
        Toast.makeText(requireContext(), "Sample ${samples.size} recorded", Toast.LENGTH_SHORT).show()
    }

    private fun rebuildPreviewClassifier() {
        val templates = mapOf(NEW_GESTURE_ID to samples.toList())
        previewClassifier = GestureClassifier(templates, mapOf(NEW_GESTURE_ID to 0.85f))
    }

    private fun updateSampleCount() {
        val total = editSampleOffset + samples.size
        binding.sampleCount.text = getString(R.string.sample_count_fmt, total)
        binding.analyzeButton.isEnabled = samples.isNotEmpty()
        binding.saveButton.isEnabled = total >= 3
        binding.assignButton.visibility = if (editGestureId > 0) View.VISIBLE else View.GONE
        binding.testButton.visibility = if (editGestureId > 0) View.VISIBLE else View.GONE
    }

    private fun analyzeSamples() {
        if (samples.size < 2) {
            Toast.makeText(
                requireContext(), "Record at least 2 samples to analyze consistency",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        var sum = 0f
        var count = 0
        for (i in samples.indices) for (j in i + 1 until samples.size) {
            sum += FeatureExtractor.similarity(samples[i], samples[j])
            count++
        }
        val consistency = if (count > 0) sum / count else 0f
        binding.analysisTitle.visibility = View.VISIBLE
        binding.analysisTitle.text =
            "Sample analysis — consistency ${"%.0f".format(consistency * 100)}%"
        Toast.makeText(
            requireContext(),
            "Consistency ${"%.0f".format(consistency * 100)}%: " +
                if (consistency > 0.85f) "your samples are very similar — good."
                else "your samples vary a lot; record them the same way each time.",
            Toast.LENGTH_LONG
        ).show()
    }

    private fun saveGesture() {
        val name = binding.gestureName.text?.toString()?.trim().orEmpty()
        if (name.isEmpty()) {
            binding.gestureName.error = "Give your gesture a name"
            return
        }
        val total = editSampleOffset + samples.size
        if (total < 3) {
            Toast.makeText(requireContext(), R.string.studio_need_samples, Toast.LENGTH_LONG).show()
            return
        }
        if (editGestureId > 0) {
            vm.appendSamples(editGestureId, samples.toList(), sampleStats.toList()) {
                val trimmed = name
                val original = vm.allGestures.value.firstOrNull { it.id == editGestureId }?.name
                if (original != null && original != trimmed) {
                    vm.renameGesture(editGestureId, trimmed)
                }
                Toast.makeText(
                    requireContext(),
                    getString(R.string.studio_saved, trimmed),
                    Toast.LENGTH_SHORT
                ).show()
                findNavController().popBackStack()
            }
            return
        }
        vm.createGesture(
            name = name,
            sampleFeatures = samples.toList(),
            stats = sampleStats.toList(),
            actionType = "",
            actionPayload = "",
            threshold = 0.85f
        ) { id ->
            Toast.makeText(requireContext(), getString(R.string.studio_saved, name), Toast.LENGTH_SHORT)
                .show()
            val args = Bundle().apply { putLong("gestureId", id) }
            findNavController().navigate(R.id.actionAssignmentFragment, args)
        }
    }

    private fun goToAssign() {
        if (editGestureId <= 0) return
        val args = Bundle().apply { putLong("gestureId", editGestureId) }
        findNavController().navigate(R.id.actionAssignmentFragment, args)
    }

    // ------------------------------------------------------------------ camera

    override fun onHandFrame(frame: HandFrame?) {
        if (_binding == null) return
        if (frame == null) {
            handPresent = false
            binding.skeleton.setHand(null)
            binding.poseChip.text = getString(R.string.studio_pose_waiting)
            liveBuffer.clear()
            if (recording) {
                if (buffer.size >= MIN_SAMPLE_FRAMES) stopRecording(auto = true)
                binding.recordingBadge.visibility = View.GONE
            }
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

        liveBuffer.add(frame)
        if (liveBuffer.size > MAX_LIVE_FRAMES) liveBuffer.removeAt(0)

        if (recording) {
            buffer.add(frame)
            if (buffer.size > MAX_RECORD_FRAMES) buffer.removeAt(0)
        }
    }

    override fun onStatus(status: HandCameraController.CameraStatus) {
        if (_binding == null) return
        binding.cameraStatus.text = if (status.running) {
            getString(
                R.string.studio_camera_status_fmt,
                if (status.facingFront) "front" else "back",
                status.delegate,
                status.fps.toInt()
            )
        } else if (status.message.isNotBlank()) {
            status.message
        } else {
            ""
        }
    }

    override fun onError(message: String) {
        if (_binding == null) return
        Toast.makeText(requireContext(), message, Toast.LENGTH_LONG).show()
        binding.cameraStatus.text = message
    }

    /** Live recognition preview against the recorded samples. */
    private val previewRunnable = object : Runnable {
        override fun run() {
            if (_binding == null) return
            val classifier = previewClassifier
            val frames = liveBuffer.toList()
            if (classifier != null && handPresent && frames.size >= 12) {
                val features = FeatureExtractor.extract(frames)
                if (features != null) {
                    val result = classifier.classify(features)
                    val text = if (result.accepted)
                        getString(R.string.preview_match_fmt, "This gesture", result.score * 100)
                    else getString(R.string.preview_no_match)
                    binding.previewMatch.text = text
                    binding.previewMatch.setTextColor(
                        if (result.accepted) 0xFF4ADE80.toInt() else 0xFF9AA4B2.toInt()
                    )
                }
            }
            mainHandler.postDelayed(this, PREVIEW_INTERVAL_MS)
        }
    }

    override fun onResume() {
        super.onResume()
        // Take the camera over from the background recognition service (if it runs).
        CameraCoordinator.acquireUiCamera()
        startCamera()
        mainHandler.post(previewRunnable)
        viewLifecycleOwner.lifecycleScope.launch { refreshEditState() }
    }

    /** In edit mode, counts the samples already stored for this gesture. */
    private suspend fun refreshEditState() {
        if (editGestureId <= 0) return
        val g = vm.gestures.observeGestures().first().firstOrNull { it.id == editGestureId } ?: return
        if (_binding == null) return
        binding.gestureName.setText(g.name)
        editSampleOffset = g.sampleCount
        updateSampleCount()
    }

    override fun onPause() {
        super.onPause()
        mainHandler.removeCallbacks(previewRunnable)
        if (recording) stopRecording()
        releaseCamera()
        CameraCoordinator.releaseUiCamera()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        mainHandler.removeCallbacks(previewRunnable)
        camera?.stop()
        camera = null
        CameraCoordinator.releaseUiCamera()
        _binding = null
    }

    // ------------------------------------------------------------------ adapter

    /** Shows the per-sample analysis table (frames, duration, speed, path, energy). */
    private inner class SampleAdapter : RecyclerView.Adapter<SampleAdapter.VH>() {
        inner class VH(val view: View) : RecyclerView.ViewHolder(view)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_sample, parent, false)
            return VH(v)
        }

        override fun getItemCount(): Int = sampleStats.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val s = sampleStats[position]
            holder.view.findViewById<android.widget.TextView>(R.id.sample_index).text =
                "#${position + 1}"
            holder.view.findViewById<android.widget.TextView>(R.id.sample_frames).text =
                "${s.frameCount} fr"
            holder.view.findViewById<android.widget.TextView>(R.id.sample_duration).text =
                "${s.durationMs} ms"
            holder.view.findViewById<android.widget.TextView>(R.id.sample_speed).text =
                "%.3f".format(s.meanSpeed)
            holder.view.findViewById<android.widget.TextView>(R.id.sample_energy).text =
                "%.2f".format(s.energy)
        }
    }

    companion object {
        const val MIN_SAMPLE_FRAMES = 10
        const val MAX_RECORD_FRAMES = 90
        const val MAX_LIVE_FRAMES = 90
        const val PREVIEW_INTERVAL_MS = 250L
        const val NEW_GESTURE_ID = -1L
    }
}
