package com.handmotion.ai.ui.sequences

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.lifecycleScope
import androidx.navigation.fragment.findNavController
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.handmotion.ai.R
import com.handmotion.ai.actions.ActionType
import com.handmotion.ai.actions.SequenceStep
import com.handmotion.ai.data.db.GestureSequenceEntity
import com.handmotion.ai.databinding.FragmentSequenceEditorBinding
import com.handmotion.ai.ui.HandMotionViewModel
import com.handmotion.ai.ui.common.SimpleSpinnerListener
import com.handmotion.ai.ui.common.configureRange
import kotlinx.coroutines.launch

/**
 * Sequence editor: choose the gesture steps and their order, the maximum time between
 * gestures, the required hand, the per-step confidence, the repetition count, a
 * cancellation gesture, and the action that runs when the sequence completes.
 */
class SequenceEditorFragment : Fragment() {

    private var _binding: FragmentSequenceEditorBinding? = null
    private val binding get() = _binding!!
    private val vm: HandMotionViewModel by activityViewModels()

    private var sequenceId: Long = 0L
    private val steps = ArrayList<SequenceStep>()
    private var cancelGestureId: Long = 0L
    private var selectedAction: ActionType = ActionType.LAUNCH_APP
    private var actionPayload: String = ""

    private val handOptions = listOf("Any", "Left", "Right")

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        _binding = FragmentSequenceEditorBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        sequenceId = arguments?.getLong("sequenceId", 0L) ?: 0L

        binding.stepList.layoutManager = LinearLayoutManager(requireContext())
        binding.stepList.adapter = StepAdapter()

        binding.requiredHand.adapter = ArrayAdapter(
            requireContext(), android.R.layout.simple_spinner_dropdown_item, handOptions
        )
        binding.requiredHand.setOnItemSelectedListener(SimpleSpinnerListener { })

        binding.cancelGesture.adapter = ArrayAdapter(
            requireContext(), android.R.layout.simple_spinner_dropdown_item, listOf("None")
        )

        val actions = ActionType.entries.filter { it != ActionType.NONE }
        binding.actionSpinner.adapter = ArrayAdapter(
            requireContext(), android.R.layout.simple_spinner_dropdown_item, actions.map { it.label }
        )
        binding.actionSpinner.setOnItemSelectedListener(SimpleSpinnerListener { index ->
            selectedAction = actions[index]
            if (selectedAction == ActionType.LAUNCH_APP && actionPayload.isBlank()) {
                promptForAppPackage()
            }
        })

        binding.minConfidence.configureRange(0.5f, 0.99f, 0.01f, 0.85f)
        binding.addStepButton.setOnClickListener { showAddStepDialog() }
        binding.saveButton.setOnClickListener { save() }

        viewLifecycleOwner.lifecycleScope.launch {
            loadExisting()
            refreshCancelSpinner()
        }
    }

    private suspend fun loadExisting() {
        val seq = vm.allSequences().firstOrNull { it.id == sequenceId } ?: return
        binding.sequenceName.setText(seq.name)
        binding.maxGap.setText(seq.maxGapMs.toString())
        binding.repetitionCount.setText(seq.repetitionCount.toString())
        binding.minConfidence.value = seq.minConfidence.coerceIn(0.5f, 0.99f)
        binding.requiredHand.setSelection(handOptions.indexOf(seq.requiredHand).coerceAtLeast(0))
        cancelGestureId = seq.cancelGestureId
        steps.clear()
        steps.addAll(SequenceStep.listFromJson(seq.stepsJson))
        binding.stepList.adapter?.notifyDataSetChanged()
        selectedAction = ActionType.fromId(seq.actionType)
        actionPayload = seq.actionPayload
        refreshCancelSpinner()
    }

    private fun refreshCancelSpinner() {
        val names = mutableListOf("None")
        val ids = mutableListOf(0L)
        for (g in vm.allGestures.value) {
            names.add(g.name)
            ids.add(g.id)
        }
        binding.cancelGesture.adapter = ArrayAdapter(
            requireContext(), android.R.layout.simple_spinner_dropdown_item, names
        )
        val idx = ids.indexOf(cancelGestureId)
        if (idx >= 0) binding.cancelGesture.setSelection(idx)
        binding.cancelGesture.setOnItemSelectedListener(SimpleSpinnerListener { index ->
            cancelGestureId = ids.getOrElse(index) { 0L }
        })
    }

    private fun showAddStepDialog() {
        val gestures = vm.allGestures.value
        if (gestures.isEmpty()) {
            Toast.makeText(requireContext(), "Create a gesture first", Toast.LENGTH_SHORT).show()
            return
        }
        val names = gestures.map { it.name }.toTypedArray()
        var chosen = gestures[0]
        val spinner = android.widget.Spinner(requireContext()).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, names.toList())
            setOnItemSelectedListener(SimpleSpinnerListener { chosen = gestures[it] })
        }
        val threshold = android.widget.EditText(requireContext()).apply {
            hint = "Confidence for this step"
            setText("0.85")
            inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_FLAG_DECIMAL
        }
        val container = android.widget.LinearLayout(requireContext()).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(48, 24, 48, 0)
            addView(spinner)
            addView(threshold)
        }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(getString(R.string.add_gesture_step))
            .setView(container)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val t = threshold.text.toString().toFloatOrNull() ?: 0.85f
                steps.add(SequenceStep(chosen.id, chosen.name, t.coerceIn(0.5f, 0.99f)))
                binding.stepList.adapter?.notifyItemInserted(steps.size - 1)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun save() {
        val name = binding.sequenceName.text?.toString()?.trim().orEmpty()
        if (name.isEmpty()) {
            binding.sequenceName.error = "Give the sequence a name"
            return
        }
        if (steps.isEmpty()) {
            Toast.makeText(requireContext(), R.string.sequence_empty_steps, Toast.LENGTH_SHORT).show()
            return
        }
        val maxGap = binding.maxGap.text.toString().toLongOrNull() ?: 3000L
        val reps = binding.repetitionCount.text.toString().toIntOrNull() ?: 1
        viewLifecycleOwner.lifecycleScope.launch {
            val entity = GestureSequenceEntity(
                id = sequenceId,
                name = name,
                stepsJson = SequenceStep.listToJson(steps),
                maxGapMs = maxGap.coerceIn(200, 10000),
                requiredHand = handOptions[binding.requiredHand.selectedItemPosition.coerceIn(0, 2)],
                minConfidence = binding.minConfidence.value.coerceIn(0.5f, 0.99f),
                repetitionCount = reps.coerceIn(1, 5),
                cancelGestureId = cancelGestureId,
                actionType = selectedAction.id,
                actionPayload = actionPayload,
                createdAt = vm.allSequences().firstOrNull { it.id == sequenceId }?.createdAt
                    ?: System.currentTimeMillis()
            )
            vm.saveSequence(entity) {
                Toast.makeText(requireContext(), R.string.sequence_saved, Toast.LENGTH_SHORT).show()
                findNavController().popBackStack()
            }
        }
    }

    /** Sequence actions that launch an app need a package name: pick it from the list. */
    private fun promptForAppPackage() {
        val apps = com.handmotion.ai.actions.ActionExecutor.launchableApps(requireContext())
        if (apps.isEmpty()) {
            Toast.makeText(requireContext(), "No launchable apps found", Toast.LENGTH_SHORT).show()
            return
        }
        val names = apps.map { it.label }.toTypedArray()
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(getString(R.string.choose_app))
            .setItems(names) { _, which ->
                actionPayload = apps[which].packageName
                Toast.makeText(requireContext(), apps[which].label, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private inner class StepAdapter : RecyclerView.Adapter<StepAdapter.VH>() {
        inner class VH(val view: View) : RecyclerView.ViewHolder(view)
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_sequence_step, parent, false))
        override fun getItemCount(): Int = steps.size
        override fun onBindViewHolder(holder: VH, position: Int) {
            val step = steps[position]
            holder.view.findViewById<android.widget.TextView>(R.id.step_index).text = "${position + 1}"
            holder.view.findViewById<android.widget.TextView>(R.id.step_name).text =
                "${step.name}  (≥ ${"%.2f".format(step.threshold)})"
            holder.view.findViewById<View>(R.id.step_delete).setOnClickListener {
                steps.removeAt(position)
                notifyItemRemoved(position)
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
