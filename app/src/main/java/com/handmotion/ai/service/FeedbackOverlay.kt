package com.handmotion.ai.service

import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.TextView

/**
 * Small floating feedback overlay that confirms a recognized gesture and the action it
 * triggered. Requires the "Display over other apps" permission; when it is not granted
 * the service still works and simply logs to the notification instead.
 */
class FeedbackOverlay(private val context: Context) {

    private var view: TextView? = null
    private var windowManager: WindowManager? = null
    private val hideRunnable = Runnable { hide() }

    fun show(text: String, color: Int) {
        if (!Settings.canDrawOverlays(context)) return
        val wm = windowManager ?: context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        windowManager = wm
        try {
            if (view == null) {
                val tv = TextView(context).apply {
                    setPadding(48, 32, 48, 32)
                    textSize = 18f
                    setTextColor(0xFFFFFFFF.toInt())
                    this.text = text
                    setBackgroundColor(if (color == 0) 0xCC111111.toInt() else color)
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
                    y = 120
                }
                wm.addView(tv, params)
                view = tv
            } else {
                view?.text = text
                view?.setBackgroundColor(if (color == 0) 0xCC111111.toInt() else color)
            }
            view?.removeCallbacks(hideRunnable)
            view?.visibility = View.VISIBLE
            view?.postDelayed(hideRunnable, 1200)
        } catch (e: Exception) {
            // Overlay permission can be revoked at any time; ignore.
        }
    }

    fun hide() {
        view?.removeCallbacks(hideRunnable)
        view?.visibility = View.GONE
    }

    fun release() {
        try {
            view?.removeCallbacks(hideRunnable)
            view?.let { windowManager?.removeView(it) }
        } catch (e: Exception) {
            // already detached
        }
        view = null
        windowManager = null
    }
}
