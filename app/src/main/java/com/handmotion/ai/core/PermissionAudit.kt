package com.handmotion.ai.core

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.handmotion.ai.R
import com.handmotion.ai.service.HandMotionAccessibilityService

/** Every permission the protection engine can need, in the order they matter. */
enum class GuardPermission { CAMERA, NOTIFICATIONS, OVERLAY, BATTERY, ACCESSIBILITY }

/**
 * One row of the permission checklist.
 *
 * @param required  the engine cannot protect without it.
 * @param titleRes  short label.
 * @param whyRes    one line explaining what it unlocks (shown under the label).
 */
data class PermissionStatus(
    val id: GuardPermission,
    val titleRes: Int,
    val whyRes: Int,
    val granted: Boolean,
    val required: Boolean
)

/**
 * Audits the permission state instead of asking for things at random moments.
 *
 * The previous build requested overlay/notification/battery permissions inline in the
 * middle of "turn protection on", so a user who backed out of a system screen ended up
 * with protection silently off and no way to see why. The dashboard now renders this
 * list and every row can be fixed with one tap.
 */
object PermissionAudit {

    fun snapshot(context: Context): List<PermissionStatus> = listOf(
        PermissionStatus(
            id = GuardPermission.CAMERA,
            titleRes = R.string.perm_camera_title,
            whyRes = R.string.perm_camera_why,
            granted = hasCamera(context),
            required = true
        ),
        PermissionStatus(
            id = GuardPermission.NOTIFICATIONS,
            titleRes = R.string.perm_notifications_title,
            whyRes = R.string.perm_notifications_why,
            granted = hasNotifications(context),
            required = false
        ),
        PermissionStatus(
            id = GuardPermission.OVERLAY,
            titleRes = R.string.perm_overlay_title,
            whyRes = R.string.perm_overlay_why,
            granted = Settings.canDrawOverlays(context),
            required = false
        ),
        PermissionStatus(
            id = GuardPermission.BATTERY,
            titleRes = R.string.perm_battery_title,
            whyRes = R.string.perm_battery_why,
            granted = ignoresBatteryOptimizations(context),
            required = false
        ),
        PermissionStatus(
            id = GuardPermission.ACCESSIBILITY,
            titleRes = R.string.perm_accessibility_title,
            whyRes = R.string.perm_accessibility_why,
            granted = accessibilityEnabled(context),
            required = false
        )
    )

    /** True when every *required* permission is in place (camera is the only one). */
    fun canProtect(context: Context): Boolean = hasCamera(context)

    fun hasCamera(context: Context): Boolean = ContextCompat.checkSelfPermission(
        context, Manifest.permission.CAMERA
    ) == PackageManager.PERMISSION_GRANTED

    fun hasNotifications(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return true
        return ContextCompat.checkSelfPermission(
            context, Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    }

    fun ignoresBatteryOptimizations(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    fun accessibilityEnabled(context: Context): Boolean {
        val expected = "${context.packageName}/${HandMotionAccessibilityService::class.java.name}"
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
    }

    /**
     * The intent that fixes [id]; null when the platform has no such screen (the caller
     * then just tells the user what to do).
     */
    fun fixIntent(context: Context, id: GuardPermission): Intent? = when (id) {
        GuardPermission.CAMERA -> null // handled with the runtime-permission launcher
        GuardPermission.NOTIFICATIONS -> null // idem (Android 13+)
        GuardPermission.OVERLAY -> Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:${context.packageName}")
        )
        GuardPermission.BATTERY -> Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:${context.packageName}")
        )
        GuardPermission.ACCESSIBILITY -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
    }
}
