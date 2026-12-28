package com.handmotion.ai.ui.common

import android.text.Editable
import android.text.TextWatcher
import android.widget.AdapterView
import com.google.android.material.slider.Slider

/** Minimal [AdapterView.OnItemSelectedListener] that only reports the selected index. */
class SimpleSpinnerListener(private val onSelected: (Int) -> Unit) :
    AdapterView.OnItemSelectedListener {
    override fun onItemSelected(parent: AdapterView<*>?, view: android.view.View?, position: Int, id: Long) {
        onSelected(position)
    }

    override fun onNothingSelected(parent: AdapterView<*>?) {}
}

/** Minimal [TextWatcher] that only reports the final text. */
class SimpleTextWatcher(private val onChange: (String) -> Unit) : TextWatcher {
    override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
    override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
    override fun afterTextChanged(s: Editable?) {
        onChange(s?.toString().orEmpty())
    }
}

/**
 * Sets a Material [Slider]'s range and value from code. Done programmatically (rather
 * than with XML attributes) so the layout never depends on attribute-namespace
 * conventions that differ between Material versions.
 */
fun Slider.configureRange(from: Float, to: Float, step: Float, value: Float) {
    val lo = minOf(from, to)
    val hi = maxOf(from, to)
    // Expand the range first so the current value never falls outside it —
    // Material Slider throws IllegalStateException otherwise and crashes Settings.
    if (hi > valueTo) valueTo = hi
    if (lo < valueFrom) valueFrom = lo
    valueFrom = lo
    valueTo = hi
    stepSize = 0f
    this.value = value.coerceIn(lo, hi)
    if (step > 0f) stepSize = step
}
