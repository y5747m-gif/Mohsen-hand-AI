package com.handmotion.ai.actions

import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.Settings
import android.view.KeyEvent
import com.handmotion.ai.service.HandMotionAccessibilityService

/**
 * Executes the action assigned to a gesture.
 *
 * Media/volume actions go through [AudioManager]; app launches and camera use explicit
 * intents; navigation/scroll/accessibility actions go through the app's
 * [HandMotionAccessibilityService] when it is enabled (otherwise a clear error is
 * reported to the caller so the UI can explain how to turn it on).
 */
object ActionExecutor {

    /** Result of one execution, surfaced in the feedback overlay / Testing Lab. */
    data class Result(val success: Boolean, val message: String)

    /** Last known torch state, so the same gesture can toggle the flashlight. */
    @Volatile private var torchOn = false

    /** Runs one action. [payload] semantics depend on the action type. */
    fun execute(context: Context, actionType: String, payload: String): Result {
        val type = ActionType.fromId(actionType)
        return try {
            when (type) {
                ActionType.NONE -> Result(false, "No action assigned")
                ActionType.LAUNCH_APP -> launchApp(context, payload)
                ActionType.PLAY_PAUSE -> mediaKey(context, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
                ActionType.NEXT_TRACK -> mediaKey(context, KeyEvent.KEYCODE_MEDIA_NEXT)
                ActionType.PREV_TRACK -> mediaKey(context, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                ActionType.VOLUME_UP -> adjustVolume(context, +1)
                ActionType.VOLUME_DOWN -> adjustVolume(context, -1)
                ActionType.MUTE -> mute(context)
                ActionType.BRIGHTNESS_UP -> adjustBrightness(context, +1)
                ActionType.BRIGHTNESS_DOWN -> adjustBrightness(context, -1)
                ActionType.OPEN_SETTINGS -> openSettings(context)
                ActionType.OPEN_APP_SETTINGS -> openAppSettings(context, payload)
                ActionType.TAKE_PHOTO -> takePhoto(context)
                ActionType.TAKE_SCREENSHOT -> takeScreenshot(context)
                ActionType.TOGGLE_FLASHLIGHT -> toggleFlashlight(context)
                ActionType.NAV_HOME -> globalAction(context, HandMotionAccessibilityService.GLOBAL_ACTION_HOME)
                ActionType.NAV_BACK -> globalAction(context, HandMotionAccessibilityService.GLOBAL_ACTION_BACK)
                ActionType.NAV_RECENTS -> globalAction(context, HandMotionAccessibilityService.GLOBAL_ACTION_RECENTS)
                ActionType.NAV_NOTIFICATIONS -> globalAction(context, HandMotionAccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
                ActionType.NAV_QUICK_SETTINGS -> globalAction(context, HandMotionAccessibilityService.GLOBAL_ACTION_QUICK_SETTINGS)
                ActionType.SCROLL_UP -> globalAction(context, HandMotionAccessibilityService.GLOBAL_ACTION_SCROLL_UP)
                ActionType.SCROLL_DOWN -> globalAction(context, HandMotionAccessibilityService.GLOBAL_ACTION_SCROLL_DOWN)
                ActionType.SCROLL_LEFT -> globalAction(context, HandMotionAccessibilityService.GLOBAL_ACTION_SCROLL_LEFT)
                ActionType.SCROLL_RIGHT -> globalAction(context, HandMotionAccessibilityService.GLOBAL_ACTION_SCROLL_RIGHT)
                ActionType.ACCESSIBILITY_ACTION -> accessibilityAction(context, payload)
                ActionType.ACTION_SEQUENCE -> runActionSequence(context, payload)
                ActionType.LOCK_SCREEN -> lockScreen(context)
            }
        } catch (e: Exception) {
            Result(false, e.message ?: "Action failed")
        }
    }

    /** Runs a user-defined action sequence (list of [ActionStep] in JSON). */
    fun runActionSequence(context: Context, payload: String): Result {
        val steps = ActionStep.listFromJson(payload)
        if (steps.isEmpty()) return Result(false, "Empty action sequence")
        Thread {
            for (step in steps) {
                execute(context, step.actionType, step.actionPayload)
                if (step.delayMs > 0) Thread.sleep(step.delayMs)
            }
        }.start()
        return Result(true, "Running ${steps.size} actions")
    }

    // ------------------------------------------------------------------ helpers

    private fun launchApp(context: Context, packageName: String): Result {
        if (packageName.isBlank()) return Result(false, "Choose an app first")
        val intent = context.packageManager.getLaunchIntentForPackage(packageName)
            ?: return Result(false, "App not installed")
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        return Result(true, "Launched app")
    }

    private fun mediaKey(context: Context, keyCode: Int): Result {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        return Result(true, "Media key sent")
    }

    private fun adjustVolume(context: Context, direction: Int): Result {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.adjustStreamVolume(
            AudioManager.STREAM_MUSIC,
            if (direction > 0) AudioManager.ADJUST_RAISE else AudioManager.ADJUST_LOWER,
            AudioManager.FLAG_SHOW_UI
        )
        return Result(true, "Volume ${if (direction > 0) "up" else "down"}")
    }

    private fun mute(context: Context): Result {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            am.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_TOGGLE_MUTE, 0)
        } else {
            @Suppress("DEPRECATION")
            am.isStreamMute(AudioManager.STREAM_MUSIC)
        }
        return Result(true, "Mute toggled")
    }

    private fun adjustBrightness(context: Context, direction: Int): Result {
        if (!Settings.System.canWrite(context)) {
            return Result(false, "Allow modifying system settings for brightness control")
        }
        val resolver = context.contentResolver
        val current = Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS, 128)
        val next = (current + direction * 24).coerceIn(0, 255)
        Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS, next)
        return Result(true, "Brightness ${if (direction > 0) "up" else "down"}")
    }

    private fun openSettings(context: Context): Result {
        val intent = Intent(Settings.ACTION_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return startActivity(context, intent, "Settings")
    }

    private fun openAppSettings(context: Context, packageName: String): Result {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData(Uri.fromParts("package", packageName, null))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return startActivity(context, intent, "App settings")
    }

    private fun takePhoto(context: Context): Result {
        val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            Result(true, "Camera opened")
        } catch (e: ActivityNotFoundException) {
            Result(false, "No camera app available")
        }
    }

    /**
     * Takes a system screenshot through the accessibility service (Android 11+): the
     * framework global action on Android 12+, `AccessibilityService.takeScreenshot` on
     * Android 11. No extra permission is needed beyond the accessibility service the app
     * already uses — MediaProjection would require a consent dialog on every capture.
     */
    private fun takeScreenshot(context: Context): Result {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            return Result(false, "Screenshots need Android 11 or newer")
        }
        val service = HandMotionAccessibilityService.instance
            ?: return Result(false, "Enable the HandMotion accessibility service to take screenshots")
        val ok = service.takeScreenshot()
        return if (ok) Result(true, "Screenshot taken") else Result(false, "Screenshot failed")
    }

    /** Toggles the camera torch when the device has one. */
    private fun toggleFlashlight(context: Context): Result {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return Result(false, "No camera service on this device")
        val id = try {
            manager.cameraIdList.firstOrNull { cam ->
                manager.getCameraCharacteristics(cam)
                    .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
        } catch (e: Exception) {
            null
        } ?: return Result(false, "This device has no flashlight")
        return try {
            torchOn = !torchOn
            manager.setTorchMode(id, torchOn)
            Result(true, if (torchOn) "Flashlight on" else "Flashlight off")
        } catch (e: Exception) {
            torchOn = false
            Result(false, e.message ?: "Flashlight failed")
        }
    }

    private fun globalAction(context: Context, action: Int): Result {
        val service = HandMotionAccessibilityService.instance
            ?: return Result(false, "Enable the HandMotion accessibility service for this action")
        val ok = service.runGlobalAction(action)
        return if (ok) Result(true, "System action performed") else Result(false, "System action failed")
    }

    private fun accessibilityAction(context: Context, payload: String): Result {
        val action = AccessibilityAction.fromId(payload)
            ?: return Result(false, "Unknown accessibility action")
        val service = HandMotionAccessibilityService.instance
            ?: return Result(false, "Enable the HandMotion accessibility service")
        val ok = service.performNodeAction(action)
        return if (ok) Result(true, action.label) else Result(false, "Accessibility action failed")
    }

    private fun lockScreen(context: Context): Result {
        val service = HandMotionAccessibilityService.instance
            ?: return Result(false, "Enable the HandMotion accessibility service for this action")
        val ok = service.runGlobalAction(HandMotionAccessibilityService.GLOBAL_ACTION_LOCK_SCREEN)
        return if (ok) Result(true, "Screen locked") else Result(false, "Lock failed")
    }

    private fun startActivity(context: Context, intent: Intent, label: String): Result = try {
        context.startActivity(intent)
        Result(true, label)
    } catch (e: Exception) {
        Result(false, e.message ?: "$label failed")
    }

    /** Looks up an installed launcher activity's package name (for the app picker). */
    fun launchableApps(context: Context): List<AppEntry> {
        return try {
            val pm = context.packageManager
            val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val apps = pm.queryIntentActivities(intent, 0)
            val out = ArrayList<AppEntry>()
            for (info in apps) {
                val ai = info.activityInfo ?: continue
                out.add(
                    AppEntry(
                        packageName = ai.packageName,
                        label = info.loadLabel(pm).toString()
                    )
                )
            }
            out.sortedBy { it.label.lowercase() }
        } catch (e: Exception) {
            emptyList()
        }
    }

    data class AppEntry(val packageName: String, val label: String)
}
