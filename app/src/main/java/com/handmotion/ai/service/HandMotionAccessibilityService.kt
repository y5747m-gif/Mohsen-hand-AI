package com.handmotion.ai.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import android.view.accessibility.AccessibilityEvent
import com.handmotion.ai.actions.AccessibilityAction

/**
 * Accessibility service that executes the *system* actions a user assigns to a gesture:
 * Back, Home, Recents, Notifications, Quick Settings, scrolling and simple taps.
 *
 * It is strictly opt-in and does not read screen content (`canRetrieveWindowContent=false`),
 * so no screen data leaves the app. Without it, media/volume/app-launch gestures still
 * work; only the global navigation and scroll actions require it.
 */
class HandMotionAccessibilityService : AccessibilityService() {

    companion object {
        const val GLOBAL_ACTION_BACK = 1
        const val GLOBAL_ACTION_HOME = 2
        const val GLOBAL_ACTION_RECENTS = 3
        const val GLOBAL_ACTION_NOTIFICATIONS = 4
        const val GLOBAL_ACTION_QUICK_SETTINGS = 5
        const val GLOBAL_ACTION_LOCK_SCREEN = 8

        /** AccessibilityService.GLOBAL_ACTION_TAKE_SCREENSHOT (added in Android 12). */
        const val GLOBAL_ACTION_TAKE_SCREENSHOT = 9

        /** Custom actions used for the scroll shortcuts (not part of the framework). */
        const val GLOBAL_ACTION_SCROLL_UP = 100
        const val GLOBAL_ACTION_SCROLL_DOWN = 101
        const val GLOBAL_ACTION_SCROLL_LEFT = 102
        const val GLOBAL_ACTION_SCROLL_RIGHT = 103

        @Volatile var instance: HandMotionAccessibilityService? = null
            private set

        fun isEnabled(): Boolean = instance != null
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        serviceInfo = AccessibilityServiceInfo().apply {
            eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
            flags = 0
            notificationTimeout = 50
        }
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) { /* no screen reading */ }

    override fun onInterrupt() { /* nothing to interrupt */ }

    fun runGlobalAction(action: Int): Boolean = when (action) {
        GLOBAL_ACTION_SCROLL_UP -> swipe(0.5f, 0.75f, 0.5f, 0.3f)
        GLOBAL_ACTION_SCROLL_DOWN -> swipe(0.5f, 0.3f, 0.5f, 0.75f)
        GLOBAL_ACTION_SCROLL_LEFT -> swipe(0.75f, 0.5f, 0.3f, 0.5f)
        GLOBAL_ACTION_SCROLL_RIGHT -> swipe(0.3f, 0.5f, 0.75f, 0.5f)
        else -> super.performGlobalAction(action)
    }

    /**
     * Takes a screenshot through the framework's accessibility action (Android 12+).
     * Returns false when the platform is too old or the action is refused.
     */
    fun takeScreenshot(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return false
        return try {
            performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
        } catch (e: Exception) {
            false
        }
    }

    /** Executes a named accessibility action (tap, long press, copy, ...). */
    fun performNodeAction(action: AccessibilityAction): Boolean {
        val root = rootInActiveWindow ?: return false
        return when (action) {
            AccessibilityAction.CLICK -> clickFocused(root)
            AccessibilityAction.LONG_PRESS -> longPressFocused(root)
            AccessibilityAction.FOCUS -> root.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS)
            AccessibilityAction.SELECT -> root.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SELECT)
            AccessibilityAction.DISMISS -> root.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_DISMISS)
            AccessibilityAction.COLLAPSE -> root.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_COLLAPSE)
            AccessibilityAction.COPY -> root.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_COPY)
            AccessibilityAction.CUT -> root.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CUT)
            AccessibilityAction.PASTE -> root.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_PASTE)
            AccessibilityAction.SCROLL_FORWARD -> root.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            AccessibilityAction.SCROLL_BACKWARD -> root.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
        }
    }

    private fun clickFocused(root: android.view.accessibility.AccessibilityNodeInfo): Boolean {
        val target = root.findFocus(android.view.accessibility.AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)
            ?: root.findFocus(android.view.accessibility.AccessibilityNodeInfo.FOCUS_INPUT)
            ?: return false
        return target.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun longPressFocused(root: android.view.accessibility.AccessibilityNodeInfo): Boolean {
        val target = root.findFocus(android.view.accessibility.AccessibilityNodeInfo.FOCUS_ACCESSIBILITY)
            ?: root.findFocus(android.view.accessibility.AccessibilityNodeInfo.FOCUS_INPUT)
            ?: return false
        return target.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_LONG_CLICK)
    }

    /** Synthetic swipe used for the scroll shortcuts (works without reading content). */
    private fun swipe(x1: Float, y1: Float, x2: Float, y2: Float): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false
        val metrics = resources.displayMetrics
        val path = Path().apply {
            moveTo(x1 * metrics.widthPixels, y1 * metrics.heightPixels)
            lineTo(x2 * metrics.widthPixels, y2 * metrics.heightPixels)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 150))
            .build()
        return dispatchGesture(gesture, null, null)
    }
}
