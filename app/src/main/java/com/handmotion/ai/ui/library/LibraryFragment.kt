package com.handmotion.ai.ui.library

import android.content.Intent
import android.os.Bundle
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
import androidx.recyclerview.widget.LinearLayoutManager
import com.handmotion.ai.R
import com.handmotion.ai.data.db.GestureEntity
import com.handmotion.ai.databinding.FragmentLibraryBinding
import com.handmotion.ai.service.RecognitionBus
import com.handmotion.ai.service.RecognitionService
import com.handmotion.ai.ui.HandMotionViewModel
import kotlinx.coroutines.launch

/**
 * The personal gesture library: every user-created gesture with its assigned action,
 * sample count, confidence threshold and enabled state. Entry point to the Studio.
 */
class LibraryFragment : Fragment(), GestureAdapter.Listener {

    private var _binding: FragmentLibraryBinding? = null
    private val binding get() = _binding!!
    private val vm: HandMotionViewModel by activityViewModels()

    private lateinit var adapter: GestureAdapter

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        _binding = FragmentLibraryBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        adapter = GestureAdapter(this)
        binding.gestureList.layoutManager = LinearLayoutManager(requireContext())
        binding.gestureList.adapter = adapter

        binding.fabCreate.setOnClickListener {
            findNavController().navigate(R.id.studioFragment)
        }

        binding.quickCard.setOnClickListener {
            findNavController().navigate(R.id.quickGesturesFragment)
        }

        binding.serviceSwitch.setOnCheckedChangeListener { btn, checked ->
            if (!btn.isPressed) return@setOnCheckedChangeListener
            viewLifecycleOwner.lifecycleScope.launch {
                vm.settings.setServiceEnabled(checked)
                if (checked) RecognitionService.start(requireContext())
                else RecognitionService.stop(requireContext())
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    vm.gestures.observeGestures().collect { list ->
                        adapter.submitList(list)
                        binding.emptyView.visibility =
                            if (list.isEmpty()) View.VISIBLE else View.GONE
                    }
                }
                launch {
                    vm.settings.quickAssignments.collect { map ->
                        val enabled = map.values.count { it.enabled && it.hasAction }
                        binding.quickSummary.text = if (enabled == 0)
                            getString(R.string.library_quick_subtitle)
                        else
                            getString(R.string.library_quick_enabled_fmt, enabled)
                    }
                }
                launch {
                    RecognitionBus.state.collect { state ->
                        binding.serviceStatus.text = if (state.serviceRunning)
                            "Listening for your gestures" else "Recognition is off"
                        if (binding.serviceSwitch.isChecked != state.serviceRunning) {
                            binding.serviceSwitch.isChecked = state.serviceRunning
                        }
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------ adapter

    override fun onToggle(g: GestureEntity, enabled: Boolean) {
        vm.setGestureEnabled(g.id, enabled)
    }

    override fun onEdit(g: GestureEntity) {
        val args = Bundle().apply { putLong("gestureId", g.id) }
        findNavController().navigate(R.id.studioFragment, args)
    }

    override fun onDuplicate(g: GestureEntity) {
        vm.duplicateGesture(g.id) { newId ->
            Toast.makeText(
                requireContext(),
                if (newId != null) "Duplicated" else "Duplicate failed",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    override fun onExport(g: GestureEntity) {
        viewLifecycleOwner.lifecycleScope.launch {
            val json = vm.exportGesture(g.id)
            if (json == null) {
                Toast.makeText(requireContext(), "Export failed", Toast.LENGTH_SHORT).show()
                return@launch
            }
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "application/json"
                putExtra(Intent.EXTRA_TEXT, json)
                putExtra(Intent.EXTRA_TITLE, "${g.name}.handmotion.json")
            }
            startActivity(Intent.createChooser(send, "Export gesture"))
        }
    }

    override fun onDelete(g: GestureEntity) {
        com.google.android.material.dialog.MaterialAlertDialogBuilder(requireContext())
            .setTitle("Delete \"${g.name}\"?")
            .setMessage("This removes the gesture and all its recorded samples. This cannot be undone.")
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("Delete") { _, _ -> vm.deleteGesture(g) }
            .show()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
