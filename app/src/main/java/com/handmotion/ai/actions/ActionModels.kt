package com.handmotion.ai.actions

import org.json.JSONArray
import org.json.JSONObject

/**
 * Every action a gesture can trigger. This is the "Gesture-to-Action Programming" layer:
 * launch apps, media keys, volume, brightness, camera, system navigation, scrolling,
 * accessibility actions, opening settings and user-defined action sequences.
 */
enum class ActionType(val id: String, val label: String, val category: Category) {
    NONE("none", "No action", Category.NONE),
    LAUNCH_APP("launch_app", "Launch app", Category.PHONE),
    PLAY_PAUSE("play_pause", "Play / pause music", Category.MEDIA),
    NEXT_TRACK("next_track", "Next track", Category.MEDIA),
    PREV_TRACK("prev_track", "Previous track", Category.MEDIA),
    VOLUME_UP("volume_up", "Volume up", Category.MEDIA),
    VOLUME_DOWN("volume_down", "Volume down", Category.MEDIA),
    MUTE("mute", "Mute / unmute", Category.MEDIA),
    BRIGHTNESS_UP("brightness_up", "Brightness up", Category.DISPLAY),
    BRIGHTNESS_DOWN("brightness_down", "Brightness down", Category.DISPLAY),
    OPEN_SETTINGS("open_settings", "Open settings", Category.SYSTEM),
    OPEN_APP_SETTINGS("open_app_settings", "Open app settings", Category.SYSTEM),
    TAKE_PHOTO("take_photo", "Take photo", Category.CAMERA),
    TAKE_SCREENSHOT("take_screenshot", "Take screenshot", Category.CAMERA),
    TOGGLE_FLASHLIGHT("toggle_flashlight", "Flashlight on / off", Category.CAMERA),
    NAV_HOME("nav_home", "Home", Category.NAVIGATION),
    NAV_BACK("nav_back", "Back", Category.NAVIGATION),
    NAV_RECENTS("nav_recents", "Recents", Category.NAVIGATION),
    NAV_NOTIFICATIONS("nav_notifications", "Notifications", Category.NAVIGATION),
    NAV_QUICK_SETTINGS("nav_quick_settings", "Quick settings", Category.NAVIGATION),
    SCROLL_UP("scroll_up", "Scroll up", Category.SCROLL),
    SCROLL_DOWN("scroll_down", "Scroll down", Category.SCROLL),
    SCROLL_LEFT("scroll_left", "Scroll left", Category.SCROLL),
    SCROLL_RIGHT("scroll_right", "Scroll right", Category.SCROLL),
    ACCESSIBILITY_ACTION("accessibility_action", "Accessibility action", Category.ACCESSIBILITY),
    ACTION_SEQUENCE("action_sequence", "Run action sequence", Category.ADVANCED),
    LOCK_SCREEN("lock_screen", "Lock screen", Category.SYSTEM);

    enum class Category { NONE, PHONE, MEDIA, DISPLAY, SYSTEM, CAMERA, NAVIGATION, SCROLL, ACCESSIBILITY, ADVANCED }

    companion object {
        fun fromId(id: String): ActionType = entries.firstOrNull { it.id == id } ?: NONE
    }
}

/** One step of a user-defined action sequence (assigned to a gesture). */
data class ActionStep(
    val actionType: String,
    val actionPayload: String = "",
    val delayMs: Long = 250
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("actionType", actionType)
        put("actionPayload", actionPayload)
        put("delayMs", delayMs)
    }

    companion object {
        fun fromJson(o: JSONObject) = ActionStep(
            actionType = o.optString("actionType", ""),
            actionPayload = o.optString("actionPayload", ""),
            delayMs = o.optLong("delayMs", 250)
        )

        fun listToJson(steps: List<ActionStep>): String {
            val a = JSONArray()
            steps.forEach { a.put(it.toJson()) }
            return a.toString()
        }

        fun listFromJson(json: String?): List<ActionStep> {
            if (json.isNullOrBlank()) return emptyList()
            return try {
                val a = JSONArray(json)
                (0 until a.length()).map { ActionStep.fromJson(a.getJSONObject(it)) }
            } catch (e: Exception) {
                emptyList()
            }
        }
    }
}

/** One step of a gesture sequence (multiple gestures forming one command). */
data class SequenceStep(
    val gestureId: Long,
    val name: String,
    val threshold: Float = 0.85f
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("gestureId", gestureId)
        put("name", name)
        put("threshold", threshold.toDouble())
    }

    companion object {
        fun fromJson(o: JSONObject) = SequenceStep(
            gestureId = o.optLong("gestureId", 0),
            name = o.optString("name", ""),
            threshold = o.optDouble("threshold", 0.85).toFloat()
        )

        fun listToJson(steps: List<SequenceStep>): String {
            val a = JSONArray()
            steps.forEach { a.put(it.toJson()) }
            return a.toString()
        }

        fun listFromJson(json: String?): List<SequenceStep> {
            if (json.isNullOrBlank()) return emptyList()
            return try {
                val a = JSONArray(json)
                (0 until a.length()).map { SequenceStep.fromJson(a.getJSONObject(it)) }
            } catch (e: Exception) {
                emptyList()
            }
        }
    }
}

/** Accessibility actions exposed to the user (executed by the accessibility service). */
enum class AccessibilityAction(val id: String, val label: String) {
    CLICK("click", "Tap"),
    LONG_PRESS("long_press", "Long press"),
    FOCUS("focus", "Focus"),
    SELECT("select", "Select"),
    DISMISS("dismiss", "Dismiss"),
    COLLAPSE("collapse", "Collapse"),
    COPY("copy", "Copy"),
    CUT("cut", "Cut"),
    PASTE("paste", "Paste"),
    SCROLL_FORWARD("scroll_forward", "Scroll forward"),
    SCROLL_BACKWARD("scroll_backward", "Scroll backward");

    companion object {
        fun fromId(id: String): AccessibilityAction? = entries.firstOrNull { it.id == id }
    }
}
