package com.handmotion.ai.ui.quick

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.handmotion.ai.R
import com.handmotion.ai.actions.ActionType
import com.handmotion.ai.data.QuickAssignment
import com.handmotion.ai.data.QuickGesture
import com.handmotion.ai.data.QuickGestures
import com.handmotion.ai.databinding.FragmentQuickGesturesBinding
import com.handmotion.ai.service.RecognitionBus
import com.handmotion.ai.service.RecognitionService
import com.handmotion.ai.ui.HandMotionViewModel
import kotlinx.coroutines.launch

/**
 * Built-in "quick gestures" screen.
 *
 * These gestures work with no recording and no training: the pose recogniser reads them
 * straight from the 21 hand landmarks (open palm, closed fist, peace sign, thumbs up,
 * point, three fingers, pinch) plus the combo **open palm → close fist**, which ships
 * bound to the screenshot action.
 *
 * Each row can be enabled/disabled on its own and taps through to the normal action
 * assignment screen, so a quick gesture can trigger anything a recorded gesture can.
 */
class QuickGesturesFragment : Fragment() {

    private var _binding: FragmentQuickGesturesBinding? = null
    private val binding get() = _binding!!
    private val vm: HandMotionViewModel by activityViewModels()

    private var assignments: Map<String, QuickAssignment> = QuickGestures.DEFAULT_ASSIGNMENTS
    private lateinit var adapter: Adapter

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        _binding = FragmentQuickGesturesBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        adapter = Adapter()
        binding.quickList.layoutManager = LinearLayoutManager(requireContext())
        binding.quickList.adapter = adapter
        binding.quickList.isNestedScrollingEnabled = false

        binding.quickServiceButton.setOnClickListener {
            val running = RecognitionBus.state.value.serviceRunning
            viewLifecycleOwner.lifecycleScope.launch {
                vm.settings.setServiceEnabled(!running)
                if (running) RecognitionService.stop(requireContext())
                else RecognitionService.start(requireContext())
            }
        }

        binding.quickSwitch.setOnCheckedChangeListener { button, checked ->
            if (!button.isPressed) return@setOnCheckedChangeListener
            viewLifecycleOwner.lifecycleScope.launch {
                vm.settings.setQuickGesturesEnabled(checked)
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    vm.settings.quickGesturesEnabled.collect { enabled ->
                        if (binding.quickSwitch.isChecked != enabled) {
                            binding.quickSwitch.isChecked = enabled
                        }
                    }
                }
                launch {
                    vm.settings.quickAssignments.collect { map ->
                        assignments = map
                        adapter.notifyDataSetChanged()
                    }
                }
                launch {
                    RecognitionBus.state.collect { state ->
                        binding.quickServiceButton.text = if (state.serviceRunning)
                            getString(R.string.quick_stop_service)
                        else
                            getString(R.string.quick_start_service)
                        binding.poseLive.text = when {
                            !state.serviceRunning && !state.cameraActive ->
                                getString(R.string.quick_live_off)
                            state.detectedPose.isBlank() || state.detectedPose == "none" ->
                                getString(R.string.quick_live_waiting)
                            else -> getString(
                                R.string.quick_live_pose_fmt,
                                state.detectedPoseLabel,
                                state.poseConfidence * 100
                            )
                        }
                    }
                }
            }
        }
    }

    private fun assign(gesture: QuickGesture) {
        val args = Bundle().apply {
            putLong("gestureId", 0L)
            putString("quickKey", gesture.key)
        }
        findNavController().navigate(R.id.actionAssignmentFragment, args)
    }

    private fun actionLabel(assignment: QuickAssignment?): String {
        if (assignment == null || !assignment.hasAction) return getString(R.string.quick_no_action)
        return ActionType.fromId(assignment.actionType).label
    }

    private inner class Adapter : RecyclerView.Adapter<Adapter.VH>() {

        inner class VH(val view: View) : RecyclerView.ViewHolder(view)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_quick_gesture, parent, false)
            return VH(v)
        }

        override fun getItemCount(): Int = QuickGestures.ALL.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val gesture = QuickGestures.ALL[position]
            val assignment = assignments[gesture.key] ?: QuickGestures.defaultFor(gesture.key)
            holder.view.findViewById<android.widget.TextView>(R.id.quick_emoji).text = gesture.emoji
            holder.view.findViewById<android.widget.TextView>(R.id.quick_title).text = gesture.title
            holder.view.findViewById<android.widget.TextView>(R.id.quick_action).text =
                actionLabel(assignment)
            holder.view.findViewById<android.widget.TextView>(R.id.quick_hint).text = gesture.hint

            val switchView =
                holder.view.findViewById<com.google.android.material.switchmaterial.SwitchMaterial>(
                    R.id.quick_enabled
                )
            switchView.setOnCheckedChangeListener(null)
            switchView.isChecked = assignment.enabled
            switchView.setOnCheckedChangeListener { button, checked ->
                if (!button.isPressed) return@setOnCheckedChangeListener
                viewLifecycleOwner.lifecycleScope.launch {
                    vm.settings.setQuickEntryEnabled(gesture.key, checked)
                }
            }

            holder.view.setOnClickListener { assign(gesture) }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
