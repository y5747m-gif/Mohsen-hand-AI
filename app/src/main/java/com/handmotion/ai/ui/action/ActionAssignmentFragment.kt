package com.handmotion.ai.ui.action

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
import com.handmotion.ai.actions.ActionExecutor
import com.handmotion.ai.actions.ActionStep
import com.handmotion.ai.actions.ActionType
import com.handmotion.ai.actions.AccessibilityAction
import com.handmotion.ai.data.QuickGestures
import com.handmotion.ai.data.db.GestureEntity
import com.handmotion.ai.databinding.FragmentActionAssignmentBinding
import com.handmotion.ai.ui.HandMotionViewModel
import com.handmotion.ai.ui.common.SimpleSpinnerListener
import com.handmotion.ai.ui.common.SimpleTextWatcher
import com.handmotion.ai.ui.common.configureRange
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Gesture-to-Action Programming: binds the just-recorded gesture to any supported
 * action — launch an app, media playback, volume, brightness, camera, system
 * navigation, scrolling, accessibility actions or a user-defined action sequence.
 */
class ActionAssignmentFragment : Fragment() {

    private var _binding: FragmentActionAssignmentBinding? = null
    private val binding get() = _binding!!
    private val vm: HandMotionViewModel by activityViewModels()

    private var gesture: GestureEntity? = null
    private var gestureId: Long = 0L

    /** When set, this screen assigns an action to a built-in quick gesture. */
    private var quickKey: String = ""

    private val categories = ActionType.Category.entries
    private var selectedCategory: ActionType.Category = ActionType.Category.PHONE
    private var selectedAction: ActionType = ActionType.LAUNCH_APP
    private var selectedAppPackage: String = ""
    private var selectedAccessibility: AccessibilityAction = AccessibilityAction.CLICK
    private val actionSteps = ArrayList<ActionStep>()
    private var apps: List<ActionExecutor.AppEntry> = emptyList()

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        _binding = FragmentActionAssignmentBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        gestureId = arguments?.getLong("gestureId", 0L) ?: 0L
        quickKey = arguments?.getString("quickKey").orEmpty()

        binding.categorySpinner.adapter = spinnerAdapter(categories.map { it.name })
        binding.actionSpinner.adapter = spinnerAdapter(emptyList())
        binding.accessibilitySpinner.adapter = spinnerAdapter(AccessibilityAction.entries.map { it.label })
        binding.actionStepList.layoutManager = LinearLayoutManager(requireContext())
        binding.actionStepList.adapter = ActionStepAdapter()

        binding.categorySpinner.setOnItemSelectedListener(SimpleSpinnerListener {
            selectedCategory = categories[it]
            rebuildActionSpinner()
        })
        binding.actionSpinner.setOnItemSelectedListener(SimpleSpinnerListener { index ->
            val actions = actionsFor(selectedCategory)
            if (index in actions.indices) {
                selectedAction = actions[index]
                onActionChanged()
            }
        })
        binding.accessibilitySpinner.setOnItemSelectedListener(SimpleSpinnerListener { index ->
            selectedAccessibility = AccessibilityAction.entries[index]
        })

        binding.thresholdSlider.configureRange(0.5f, 0.99f, 0.01f, 0.85f)
        binding.thresholdSlider.addOnChangeListener { _, value, _ ->
            binding.thresholdValue.text = "Threshold ${"%.2f".format(value)}"
        }

        binding.appSearch.addTextChangedListener(SimpleTextWatcher { filterApps(it) })

        binding.addActionStep.setOnClickListener { showAddActionStepDialog() }
        binding.testActionButton.setOnClickListener { testAction() }
        binding.saveButton.setOnClickListener { save() }

        apps = ActionExecutor.launchableApps(requireContext())
        filterApps("")

        if (quickKey.isNotBlank()) {
            viewLifecycleOwner.lifecycleScope.launch { loadQuickGesture() }
        } else {
            viewLifecycleOwner.lifecycleScope.launch { loadGestureForAssignment() }
        }
    }

    private suspend fun loadGestureForAssignment() {
        val g = vm.gestures.observeGestures().first().firstOrNull { it.id == gestureId }
        gesture = g
        if (g == null) {
            binding.targetGesture.text = "Gesture not found"
            return
        }
        binding.targetGesture.text = "Gesture: ${g.name}"
        binding.thresholdSlider.value = g.confidenceThreshold.coerceIn(0.5f, 0.99f)
        binding.thresholdValue.text = "Threshold ${"%.2f".format(g.confidenceThreshold)}"
        if (g.actionType.isNotBlank()) {
            applyExistingAction(g.actionType, g.actionPayload)
        }
    }

    /** Loads the current assignment of a built-in quick gesture (open palm, fist, ...). */
    private suspend fun loadQuickGesture() {
        val definition = QuickGestures.byKey(quickKey)
        binding.targetGesture.text = if (definition != null)
            getString(R.string.action_assignment_quick_fmt, definition.emoji, definition.title)
        else
            getString(R.string.action_assignment_title)
        val assignment = vm.settings.quickAssignments.first()[quickKey]
        if (assignment == null || !assignment.hasAction) {
            // Suggest the default (the combo ships bound to the screenshot action).
            val fallback = QuickGestures.defaultFor(quickKey)
            if (fallback.hasAction) applyExistingAction(fallback.actionType, fallback.payload)
            return
        }
        applyExistingAction(assignment.actionType, assignment.payload)
    }

    /**
     * Restores the category, the action and its payload of an action that is already
     * assigned. The wanted action is captured *before* the spinners are rebuilt,
     * because rebuilding them selects their first entry.
     */
    private fun applyExistingAction(actionType: String, payload: String) {
        if (actionType.isBlank()) return
        val wanted = ActionType.fromId(actionType)
        if (wanted == ActionType.NONE) return
        selectedCategory = wanted.category
        selectedAction = wanted

        val categoryIndex = categories.indexOf(selectedCategory)
        if (categoryIndex >= 0) binding.categorySpinner.setSelection(categoryIndex)
        rebuildActionSpinner()

        val actions = actionsFor(selectedCategory)
        val index = actions.indexOf(wanted)
        if (index >= 0) {
            binding.actionSpinner.setSelection(index)
            selectedAction = wanted
        }

        when (wanted) {
            ActionType.LAUNCH_APP -> {
                if (payload.isNotBlank()) {
                    selectedAppPackage = payload
                    binding.appSearch.setText(payload)
                }
            }
            ActionType.ACCESSIBILITY_ACTION -> {
                val action = AccessibilityAction.fromId(payload)
                if (action != null) {
                    selectedAccessibility = action
                    val a11yIndex = AccessibilityAction.entries.indexOf(action)
                    if (a11yIndex >= 0) binding.accessibilitySpinner.setSelection(a11yIndex)
                }
            }
            ActionType.ACTION_SEQUENCE -> {
                val steps = ActionStep.listFromJson(payload)
                actionSteps.clear()
                actionSteps.addAll(steps)
                binding.actionStepList.adapter?.notifyDataSetChanged()
            }
            else -> Unit
        }
        onActionChanged()
    }

    private fun actionsFor(category: ActionType.Category): List<ActionType> =
        ActionType.entries.filter { it.category == category }

    private fun rebuildActionSpinner() {
        val actions = actionsFor(selectedCategory)
        binding.actionSpinner.adapter = spinnerAdapter(actions.map { it.label })
        if (actions.isNotEmpty()) {
            selectedAction = actions[0]
            onActionChanged()
        }
    }

    private fun onActionChanged() {
        val a = selectedAction
        binding.payloadLabel.visibility = if (a == ActionType.LAUNCH_APP) View.VISIBLE else View.GONE
        binding.appSearch.visibility = if (a == ActionType.LAUNCH_APP) View.VISIBLE else View.GONE
        binding.appList.visibility = if (a == ActionType.LAUNCH_APP) View.VISIBLE else View.GONE
        binding.accessibilitySpinner.visibility =
            if (a == ActionType.ACCESSIBILITY_ACTION) View.VISIBLE else View.GONE
        binding.actionSequenceSection.visibility =
            if (a == ActionType.ACTION_SEQUENCE) View.VISIBLE else View.GONE
    }

    private fun currentPayload(): String = when (selectedAction) {
        ActionType.LAUNCH_APP -> selectedAppPackage
        ActionType.ACCESSIBILITY_ACTION -> selectedAccessibility.id
        ActionType.ACTION_SEQUENCE -> ActionStep.listToJson(actionSteps)
        else -> ""
    }

    private fun testAction() {
        val result = ActionExecutor.execute(requireContext(), selectedAction.id, currentPayload())
        Toast.makeText(requireContext(), result.message, Toast.LENGTH_LONG).show()
    }

    private fun save() {
        if (quickKey.isNotBlank()) {
            if (selectedAction == ActionType.NONE) {
                Toast.makeText(requireContext(), "Pick an action first", Toast.LENGTH_SHORT).show()
                return
            }
            if (selectedAction == ActionType.LAUNCH_APP && selectedAppPackage.isBlank()) {
                Toast.makeText(requireContext(), "Choose an app", Toast.LENGTH_SHORT).show()
                return
            }
            vm.saveQuickAssignment(quickKey, selectedAction.id, currentPayload())
            Toast.makeText(requireContext(), R.string.action_saved, Toast.LENGTH_SHORT).show()
            findNavController().popBackStack()
            return
        }
        val g = gesture ?: return
        if (selectedAction == ActionType.NONE) {
            Toast.makeText(requireContext(), "Pick an action first", Toast.LENGTH_SHORT).show()
            return
        }
        if (selectedAction == ActionType.LAUNCH_APP && selectedAppPackage.isBlank()) {
            Toast.makeText(requireContext(), "Choose an app", Toast.LENGTH_SHORT).show()
            return
        }
        vm.assignAction(
            id = g.id,
            actionType = selectedAction.id,
            actionPayload = currentPayload(),
            threshold = binding.thresholdSlider.value.coerceIn(0.5f, 0.99f)
        )
        Toast.makeText(requireContext(), R.string.action_saved, Toast.LENGTH_SHORT).show()
        findNavController().popBackStack()
    }

    // ------------------------------------------------------------------ apps

    private fun filterApps(query: String) {
        val q = query.trim().lowercase()
        val filtered = if (q.isEmpty()) apps else apps.filter {
            it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q)
        }
        binding.appList.adapter = AppAdapter(filtered) { entry ->
            selectedAppPackage = entry.packageName
            binding.appSearch.setText(entry.label)
        }
    }

    private inner class AppAdapter(
        val items: List<ActionExecutor.AppEntry>,
        val onClick: (ActionExecutor.AppEntry) -> Unit
    ) : RecyclerView.Adapter<AppAdapter.VH>() {
        inner class VH(val view: View) : RecyclerView.ViewHolder(view)
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_app, parent, false))
        override fun getItemCount(): Int = items.size
        override fun onBindViewHolder(holder: VH, position: Int) {
            val e = items[position]
            holder.view.findViewById<android.widget.TextView>(R.id.app_label).text = e.label
            holder.view.findViewById<android.widget.TextView>(R.id.app_package).text = e.packageName
            holder.view.setOnClickListener { onClick(e) }
        }
    }

    // ------------------------------------------------------------------ action steps

    private fun showAddActionStepDialog() {
        val types = ActionType.entries.filter { it != ActionType.NONE }
        val labels = types.map { it.label }.toTypedArray()
        var chosen = types[0]
        val spinner = android.widget.Spinner(requireContext()).apply {
            adapter = spinnerAdapter(labels.toList())
            setOnItemSelectedListener(SimpleSpinnerListener { chosen = types[it] })
        }
        val input = android.widget.EditText(requireContext()).apply {
            hint = "Delay after this step (ms)"
            setText("250")
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
        }
        val container = android.widget.LinearLayout(requireContext()).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(48, 24, 48, 0)
            addView(spinner)
            addView(input)
        }
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(getString(com.handmotion.ai.R.string.add_action_step))
            .setView(container)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val delay = input.text.toString().toLongOrNull() ?: 250L
                actionSteps.add(ActionStep(chosen.id, payloadForStep(chosen), delay))
                binding.actionStepList.adapter?.notifyItemInserted(actionSteps.size - 1)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun payloadForStep(type: ActionType): String = when (type) {
        ActionType.LAUNCH_APP -> selectedAppPackage
        ActionType.ACCESSIBILITY_ACTION -> selectedAccessibility.id
        else -> ""
    }

    private inner class ActionStepAdapter : RecyclerView.Adapter<ActionStepAdapter.VH>() {
        inner class VH(val view: View) : RecyclerView.ViewHolder(view)
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_action_step, parent, false))
        override fun getItemCount(): Int = actionSteps.size
        override fun onBindViewHolder(holder: VH, position: Int) {
            val step = actionSteps[position]
            holder.view.findViewById<android.widget.TextView>(R.id.step_index).text = "${position + 1}"
            holder.view.findViewById<android.widget.TextView>(R.id.step_label).text =
                ActionType.fromId(step.actionType).label
            holder.view.findViewById<View>(R.id.step_delete).setOnClickListener {
                actionSteps.removeAt(position)
                notifyItemRemoved(position)
            }
        }
    }

    private fun spinnerAdapter(items: List<String>): ArrayAdapter<String> =
        ArrayAdapter(requireContext(), android.R.layout.simple_spinner_dropdown_item, items)

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
