package com.handmotion.ai.service

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView

/**
 * Floating Eye Guard status pill drawn **over other apps** (TYPE_APPLICATION_OVERLAY).
 *
 * Shows the protection state at a glance while the user is in any other app:
 * * 🛡️ **آمن** (green) — no one is looking at the screen;
 * * ⚠️ **تنبيه** (amber) — another face is nearby but not looking at the screen;
 * * 🚨 **خطر** (red) — someone else is looking at the screen right now, including
 *   **where they are** relative to the owner (خلفك / على يمينك / على يسارك / فوقك /
 *   أسفل منك) so the owner knows which way to turn without looking away from the screen.
 *
 * Requires the "Display over other apps" permission; when it is not granted the
 * service still protects (sound + vibration) and simply skips the pill.
 */
class EyeGuardOverlay(private val context: Context) {

    enum class State { SAFE, WARN, ALERT }

    private var view: TextView? = null
    private var windowManager: WindowManager? = null
    private var currentState: State? = null

    /**
     * @param directionLabel Arabic intruder position relative to the owner
     *   (e.g. "على يمينك"); null when no direction applies.
     */
    fun show(state: State, faceCount: Int, directionLabel: String? = null) {
        if (!Settings.canDrawOverlays(context)) return
        if (state == currentState && view != null) {
            updateText(state, faceCount, directionLabel)
            return
        }
        currentState = state
        val wm = windowManager ?: context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        windowManager = wm
        try {
            if (view == null) {
                val tv = TextView(context).apply {
                    setPadding(40, 20, 40, 20)
                    textSize = 16f
                    setTextColor(0xFFFFFFFF.toInt())
                    gravity = Gravity.CENTER
                }
                val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                else
                    @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE
                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    type,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    y = 90
                }
                wm.addView(tv, params)
                view = tv
            }
            updateText(state, faceCount, directionLabel)
            view?.visibility = android.view.View.VISIBLE
        } catch (e: Exception) {
            // Overlay permission can be revoked at any time; ignore.
        }
    }

    private fun updateText(state: State, faceCount: Int, directionLabel: String?) {
        val tv = view ?: return
        val suffix = if (!directionLabel.isNullOrBlank()) " · $directionLabel" else ""
        val (text, bg) = when (state) {
            State.SAFE -> "🛡️ آمن · $faceCount وجه" to 0xCC15803D.toInt()
            State.WARN -> "⚠️ تنبيه · $faceCount وجه$suffix" to 0xCCB45309.toInt()
            State.ALERT -> if (directionLabel.isNullOrBlank()) {
                "🚨 خطر · $faceCount وجه" to 0xCCB91C1C.toInt()
            } else {
                "🚨 خطر · متطفل $directionLabel" to 0xCCB91C1C.toInt()
            }
        }
        tv.text = text
        val drawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 40f
            setColor(bg)
        }
        tv.background = drawable
    }

    fun hide() {
        try {
            view?.let { windowManager?.removeView(it) }
        } catch (e: Exception) {
            // already detached
        }
        view = null
        currentState = null
    }

    fun release() = hide()
}
