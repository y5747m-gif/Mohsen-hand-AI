package com.handmotion.ai.ui.sequences

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.handmotion.ai.data.db.GestureSequenceEntity
import com.handmotion.ai.databinding.ItemSequenceBinding

/** Lists gesture sequences with their step chain, constraints and enabled state. */
class SequenceAdapter(
    private val stepNames: (Long) -> String,
    private val listener: Listener
) : ListAdapter<GestureSequenceEntity, SequenceAdapter.VH>(DIFF) {

    interface Listener {
        fun onToggle(s: GestureSequenceEntity, enabled: Boolean)
        fun onEdit(s: GestureSequenceEntity)
        fun onDelete(s: GestureSequenceEntity)
    }

    inner class VH(val binding: ItemSequenceBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(ItemSequenceBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: VH, position: Int) {
        val s = getItem(position)
        val b = holder.binding
        b.sequenceName.text = s.name
        val steps = com.handmotion.ai.actions.SequenceStep.listFromJson(s.stepsJson)
        b.sequenceSteps.text = if (steps.isEmpty()) "No steps"
        else steps.joinToString("  →  ") { st -> stepNames(st.gestureId).ifBlank { "?" } }
        b.sequenceMeta.text = "gap ${s.maxGapMs} ms · ${s.requiredHand} · ${"%.2f".format(s.minConfidence)} · ×${s.repetitionCount}"
        b.sequenceEnabled.setOnCheckedChangeListener(null)
        b.sequenceEnabled.isChecked = s.enabled
        b.sequenceEnabled.setOnCheckedChangeListener { _, checked -> listener.onToggle(s, checked) }
        b.sequenceOverflow.setOnClickListener { v ->
            val menu = android.widget.PopupMenu(v.context, v)
            menu.menu.add(0, 1, 0, "Edit")
            menu.menu.add(0, 2, 1, "Delete")
            menu.setOnMenuItemClickListener {
                if (it.itemId == 1) listener.onEdit(s) else listener.onDelete(s)
                true
            }
            menu.show()
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<GestureSequenceEntity>() {
            override fun areItemsTheSame(a: GestureSequenceEntity, b: GestureSequenceEntity) = a.id == b.id
            override fun areContentsTheSame(a: GestureSequenceEntity, b: GestureSequenceEntity) = a == b
        }
    }
}
