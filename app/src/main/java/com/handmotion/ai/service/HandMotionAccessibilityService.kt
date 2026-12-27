package com.handmotion.ai.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityService.ScreenshotResult
import android.accessibilityservice.AccessibilityService.TakeScreenshotCallback
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Path
import android.os.Build
import android.provider.MediaStore
import android.util.Log
import android.view.Display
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
        private const val TAG = "HandMotionA11y"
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
        // Mutate the info the system parsed from accessibility_service_config.xml
        // instead of replacing it: a brand-new AccessibilityServiceInfo drops the
        // capabilities (canPerformGestures / canTakeScreenshot), which silently broke
        // the scroll actions and would break screenshots.
        val info = serviceInfo ?: AccessibilityServiceInfo()
        info.eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        info.feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
        info.notificationTimeout = 50
        info.capabilities = info.capabilities or
            AccessibilityServiceInfo.CAPABILITY_CAN_PERFORM_GESTURES
        serviceInfo = info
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
     * Takes a screenshot.
     *
     * * Android 12+ uses the framework's own screenshot global action, which behaves
     *   exactly like the system shortcut.
     * * Android 11 uses `AccessibilityService.takeScreenshot` (the capability is declared
     *   in accessibility_service_config.xml) and saves the PNG to
     *   `Pictures/HandMotion`.
     *
     * Returns false when the platform is too old or the request is refused.
     */
    fun takeScreenshot(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return try {
                performGlobalAction(GLOBAL_ACTION_TAKE_SCREENSHOT)
            } catch (t: Throwable) {
                Log.w(TAG, "Screenshot global action failed", t)
                false
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return takeScreenshotApi30()
        }
        return false
    }

    private fun takeScreenshotApi30(): Boolean = try {
        takeScreenshot(
            Display.DEFAULT_DISPLAY,
            mainExecutor,
            object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    saveScreenshot(result)
                }

                override fun onFailure(errorCode: Int) {
                    Log.w(TAG, "Screenshot refused by the system: $errorCode")
                }
            }
        )
        true
    } catch (t: Throwable) {
        Log.w(TAG, "Screenshot request failed", t)
        false
    }

    /** Writes a framework screenshot into Pictures/HandMotion (no storage permission). */
    private fun saveScreenshot(result: ScreenshotResult) {
        try {
            val buffer = result.hardwareBuffer
            val bitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                ?.copy(Bitmap.Config.ARGB_8888, false)
            buffer.close()
            if (bitmap == null) return
            val values = ContentValues().apply {
                put(
                    MediaStore.Images.Media.DISPLAY_NAME,
                    "HandMotion_" + System.currentTimeMillis() + ".png"
                )
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/HandMotion")
            }
            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                ?: return
            contentResolver.openOutputStream(uri)?.use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            bitmap.recycle()
        } catch (t: Throwable) {
            Log.w(TAG, "Cannot save the screenshot", t)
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
