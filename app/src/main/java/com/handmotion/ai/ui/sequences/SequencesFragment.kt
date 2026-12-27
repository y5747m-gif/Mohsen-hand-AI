package com.handmotion.ai.ui.sequences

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
import com.handmotion.ai.data.db.GestureSequenceEntity
import com.handmotion.ai.databinding.FragmentSequencesBinding
import com.handmotion.ai.ui.HandMotionViewModel
import kotlinx.coroutines.launch

/** List of user-defined gesture sequences (multi-gesture commands). */
class SequencesFragment : Fragment(), SequenceAdapter.Listener {

    private var _binding: FragmentSequencesBinding? = null
    private val binding get() = _binding!!
    private val vm: HandMotionViewModel by activityViewModels()
    private lateinit var adapter: SequenceAdapter

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        _binding = FragmentSequencesBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        adapter = SequenceAdapter(stepNames = { id -> vm.gestureNames.value[id] ?: "" }, listener = this)
        binding.sequenceList.layoutManager = LinearLayoutManager(requireContext())
        binding.sequenceList.adapter = adapter

        binding.fabCreate.setOnClickListener {
            val args = Bundle().apply { putLong("sequenceId", 0L) }
            findNavController().navigate(R.id.sequenceEditorFragment, args)
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                vm.sequences.observeSequences().collect { list ->
                    adapter.submitList(list)
                    binding.emptyView.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
                }
            }
        }
    }

    override fun onToggle(s: GestureSequenceEntity, enabled: Boolean) {
        vm.setSequenceEnabled(s.id, enabled)
    }

    override fun onEdit(s: GestureSequenceEntity) {
        val args = Bundle().apply { putLong("sequenceId", s.id) }
        findNavController().navigate(R.id.sequenceEditorFragment, args)
    }

    override fun onDelete(s: GestureSequenceEntity) {
        com.google.android.material.dialog.MaterialAlertDialogBuilder(requireContext())
            .setTitle("Delete \"${s.name}\"?")
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("Delete") { _, _ ->
                vm.deleteSequence(s)
                Toast.makeText(requireContext(), "Deleted", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
