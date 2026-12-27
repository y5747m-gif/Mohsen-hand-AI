package com.handmotion.ai.ui.library

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.handmotion.ai.data.db.GestureEntity
import com.handmotion.ai.databinding.ItemGestureBinding

/**
 * Lists the user's gestures with their assigned action, sample count, threshold and
 * enabled state. Overflow actions (edit / duplicate / export / delete) are delegated to
 * the fragment through [listener].
 */
class GestureAdapter(
    private val listener: Listener
) : ListAdapter<GestureEntity, GestureAdapter.VH>(DIFF) {

    interface Listener {
        fun onToggle(g: GestureEntity, enabled: Boolean)
        fun onEdit(g: GestureEntity)
        fun onDuplicate(g: GestureEntity)
        fun onExport(g: GestureEntity)
        fun onDelete(g: GestureEntity)
    }

    inner class VH(val binding: ItemGestureBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(ItemGestureBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: VH, position: Int) {
        val g = getItem(position)
        val b = holder.binding
        b.gestureName.text = g.name
        b.gestureAction.text = if (g.actionType.isBlank() || g.actionType == "none")
            "No action assigned"
        else
            com.handmotion.ai.actions.ActionType.fromId(g.actionType).label
        b.gestureMeta.text = "${g.sampleCount} samples · threshold ${"%.2f".format(g.confidenceThreshold)}"
        b.colorDot.setBackgroundColor(g.color)
        b.gestureEnabled.setOnCheckedChangeListener(null)
        b.gestureEnabled.isChecked = g.enabled
        b.gestureEnabled.setOnCheckedChangeListener { _, checked -> listener.onToggle(g, checked) }
        b.gestureOverflow.setOnClickListener { v ->
            val menu = android.widget.PopupMenu(v.context, v)
            menu.menu.add(0, 1, 0, "Edit")
            menu.menu.add(0, 2, 1, "Duplicate")
            menu.menu.add(0, 3, 2, "Export")
            menu.menu.add(0, 4, 3, "Delete")
            menu.setOnMenuItemClickListener {
                when (it.itemId) {
                    1 -> listener.onEdit(g)
                    2 -> listener.onDuplicate(g)
                    3 -> listener.onExport(g)
                    4 -> listener.onDelete(g)
                }
                true
            }
            menu.show()
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<GestureEntity>() {
            override fun areItemsTheSame(a: GestureEntity, b: GestureEntity) = a.id == b.id
            override fun areContentsTheSame(a: GestureEntity, b: GestureEntity) = a == b
        }
    }
}
