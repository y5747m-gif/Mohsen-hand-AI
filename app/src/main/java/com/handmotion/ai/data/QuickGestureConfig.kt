package com.handmotion.ai.data

import com.handmotion.ai.ml.HandPose
import org.json.JSONObject

/**
 * Action assigned to one of the built-in quick gestures.
 *
 * @param actionType an [com.handmotion.ai.actions.ActionType] id, or "" when unassigned.
 * @param payload action payload (package name, accessibility action id, step JSON, ...).
 * @param enabled whether this quick gesture may trigger its action.
 */
data class QuickAssignment(
    val actionType: String = "",
    val payload: String = "",
    val enabled: Boolean = false
) {
    /** True when there is something to run. */
    val hasAction: Boolean
        get() = actionType.isNotBlank() && actionType != "none"

    fun toJson(): JSONObject = JSONObject().apply {
        put("actionType", actionType)
        put("payload", payload)
        put("enabled", enabled)
    }

    companion object {
        fun fromJson(o: JSONObject) = QuickAssignment(
            actionType = o.optString("actionType", ""),
            payload = o.optString("payload", ""),
            enabled = o.optBoolean("enabled", false)
        )
    }
}

/**
 * One built-in gesture. Static poses follow [HandPose]; the combo
 * (`open_then_fist`) is a short sequence: open the hand, then close it.
 */
data class QuickGesture(
    val key: String,
    val title: String,
    val emoji: String,
    val hint: String,
    val pose: HandPose?,
    val defaultAssignment: QuickAssignment
) {
    val isCombo: Boolean get() = pose == null
}

/**
 * The built-in quick gestures. They need no recording and no training: the pose
 * recogniser reads them straight from the 21 landmarks, so they work on the first
 * launch and can be bound to any action (screenshot, flashlight, media, ...).
 */
object QuickGestures {

    /** Open palm, then close the hand into a fist — the default screenshot gesture. */
    const val KEY_OPEN_THEN_FIST = "open_then_fist"

    /** Action id of the screenshot action, used as the default combo action. */
    const val ACTION_SCREENSHOT = "take_screenshot"

    val ALL: List<QuickGesture> = buildList {
        add(
            QuickGesture(
                key = KEY_OPEN_THEN_FIST,
                title = "Open palm → close fist",
                emoji = "\u270B\u2192\u270A",
                hint = "Open your hand, then close it into a fist within two seconds.",
                pose = null,
                defaultAssignment = QuickAssignment(ACTION_SCREENSHOT, "", true)
            )
        )
        for (pose in HandPose.entries) {
            if (pose == HandPose.NONE) continue
            add(
                QuickGesture(
                    key = pose.id,
                    title = pose.label,
                    emoji = pose.emoji,
                    hint = "Hold the pose steady in front of the camera.",
                    pose = pose,
                    defaultAssignment = QuickAssignment()
                )
            )
        }
    }

    fun byKey(key: String?): QuickGesture? = ALL.firstOrNull { it.key == key }

    val DEFAULT_ASSIGNMENTS: Map<String, QuickAssignment> =
        ALL.associate { it.key to it.defaultAssignment }

    fun defaultFor(key: String): QuickAssignment =
        DEFAULT_ASSIGNMENTS[key] ?: QuickAssignment()
}

/** JSON (de)serialisation of the quick-gesture assignments stored in DataStore. */
object QuickGestureConfig {

    /**
     * Parses the stored JSON, always overlaying it on the built-in defaults so a new
     * quick gesture added by an app update is immediately available.
     */
    fun parse(json: String?): Map<String, QuickAssignment> {
        val out = LinkedHashMap<String, QuickAssignment>()
        out.putAll(QuickGestures.DEFAULT_ASSIGNMENTS)
        if (json.isNullOrBlank()) return out
        try {
            val o = JSONObject(json)
            for (key in o.keys()) {
                val value = o.optJSONObject(key) ?: continue
                out[key] = QuickAssignment.fromJson(value)
            }
        } catch (e: Exception) {
            // Corrupt preference: fall back to the defaults.
        }
        return out
    }

    fun encode(map: Map<String, QuickAssignment>): String {
        val o = JSONObject()
        for ((key, value) in map) o.put(key, value.toJson())
        return o.toString()
    }
}
