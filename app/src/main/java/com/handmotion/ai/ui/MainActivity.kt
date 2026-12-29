package com.handmotion.ai.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.handmotion.ai.camera.CameraCoordinator
import com.handmotion.ai.data.SettingsRepository
import com.handmotion.ai.service.EyeGuardService
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Single-activity host for يلا يا حِشَري - Yalla Ya Hashari (Eye Guard).
 *
 * Loads the bundled RTL web app from assets/eyeguard.html inside a full-screen
 * hardware-accelerated WebView and grants front-camera permission for on-device
 * MediaPipe face detection.
 *
 * On top of the WebView sits a small control bar for the **background protection**:
 * a foreground service ([EyeGuardService]) that keeps the offline face detector
 * running after the app is closed and shows the status pill over other apps — the
 * part a WebView alone can never do. The camera is handed over between the WebView
 * preview and the service through [CameraCoordinator].
 */
class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var protectionButton: Button
    private lateinit var statusText: TextView
    private lateinit var settings: SettingsRepository

    private var pendingPermissionRequest: PermissionRequest? = null
    private var protectionOn = false

    /**
     * True while the user asked for background protection but a permission round-trip
     * (overlay settings screen / notification dialog) is still in flight. The start
     * is completed from [onResume] / the notification callback once every permission
     * is in place — without this, returning from the overlay settings screen would
     * silently drop the user's request.
     */
    private var pendingProtectionStart = false

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val req = pendingPermissionRequest
        pendingPermissionRequest = null
        if (granted && req != null) {
            req.grant(req.resources)
        } else {
            req?.deny()
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        // The foreground-service notification is required on Android 13+; if the user
        // refuses, the service still runs but the system may kill it sooner. Either way
        // the pending protection start (if any) continues from here.
        if (pendingProtectionStart) {
            pendingProtectionStart = false
            finishProtectionStart()
        } else {
            refreshProtectionUi()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.statusBarColor = Color.parseColor("#0F1115")
        window.navigationBarColor = Color.parseColor("#0F1115")

        settings = SettingsRepository(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0F1115"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // ---- Background-protection control bar -----------------------------------
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(24, 16, 24, 16)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        statusText = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#9CA3AF"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        protectionButton = Button(this).apply {
            textSize = 14f
            setOnClickListener { onProtectionToggle() }
        }
        bar.addView(statusText)
        bar.addView(protectionButton)
        root.addView(bar)

        // ---- WebView (the Eye Guard web app) ------------------------------------
        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#0F1115"))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.allowFileAccess = true
            settings.allowContentAccess = true
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            webViewClient = WebViewClient()
            webChromeClient = object : WebChromeClient() {
                override fun onPermissionRequest(request: PermissionRequest) {
                    runOnUiThread {
                        val needsCamera = request.resources.contains(
                            PermissionRequest.RESOURCE_VIDEO_CAPTURE
                        )
                        if (needsCamera && ContextCompat.checkSelfPermission(
                                this@MainActivity,
                                Manifest.permission.CAMERA
                            ) != PackageManager.PERMISSION_GRANTED
                        ) {
                            pendingPermissionRequest = request
                            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                        } else {
                            request.grant(request.resources)
                        }
                    }
                }
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        root.addView(webView)
        setContentView(root)

        if (ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.CAMERA
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }

        lifecycleScope.launch {
            protectionOn = settings.eyeGuardEnabled.first()
            refreshProtectionUi()
            // Resume a protection the user had enabled before the app was closed.
            if (protectionOn) EyeGuardService.start(this@MainActivity)
        }

        webView.loadUrl("file:///android_asset/eyeguard.html")
    }

    // ------------------------------------------------------- background protection

    private fun onProtectionToggle() {
        if (protectionOn) {
            protectionOn = false
            EyeGuardService.stop(this)
            lifecycleScope.launch { settings.setEyeGuardEnabled(false) }
            refreshProtectionUi()
            return
        }
        // Turning protection on needs: camera (already asked), overlay permission,
        // the notification permission (Android 13+) and a battery-optimization
        // exemption so the system does not kill the service when the app is closed.
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            return
        }
        if (!Settings.canDrawOverlays(this)) {
            // Remember the request: onResume completes the start once the user grants
            // the "display over other apps" permission in system settings.
            pendingProtectionStart = true
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION).apply {
                    data = Uri.parse("package:$packageName")
                }
            )
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            pendingProtectionStart = true
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        finishProtectionStart()
    }

    /** Final step of turning protection on: every permission is in place. */
    private fun finishProtectionStart() {
        requestBatteryExemption()
        protectionOn = true
        EyeGuardService.start(this)
        lifecycleScope.launch { settings.setEyeGuardEnabled(true) }
        refreshProtectionUi()
    }

    /** Completes a permission-deferred protection start when everything is granted. */
    private fun tryPendingProtectionStart() {
        if (!pendingProtectionStart) return
        val cameraOk = ContextCompat.checkSelfPermission(
            this, Manifest.permission.CAMERA
        ) == PackageManager.PERMISSION_GRANTED
        if (!cameraOk || !Settings.canDrawOverlays(this)) {
            // Still missing something (user backed out of system settings): drop the
            // deferred request so protection never starts by surprise later.
            pendingProtectionStart = false
            refreshProtectionUi()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        pendingProtectionStart = false
        finishProtectionStart()
    }

    /** Asks the system to ignore battery optimizations for this app (best effort). */
    private fun requestBatteryExemption() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        try {
            val pm = getSystemService(PowerManager::class.java) ?: return
            if (pm.isIgnoringBatteryOptimizations(packageName)) return
            startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
            )
        } catch (t: Throwable) {
            // Some OEMs do not resolve this intent; the service still runs.
        }
    }

    private fun refreshProtectionUi() {
        protectionButton.text = if (protectionOn) "⏹ إيقاف الحماية" else "🛡️ تفعيل الحماية في الخلفية"
        statusText.text = if (protectionOn) {
            "الحماية تعمل في الخلفية وفوق التطبيقات"
        } else {
            "الحماية تعمل داخل التطبيق فقط — فعّل الحماية في الخلفية عشان تشتغل بعد ما تقفل التطبيق"
        }
    }

    // ------------------------------------------------------------ camera hand-over

    override fun onResume() {
        super.onResume()
        try {
            webView.onResume()
        } catch (t: Throwable) {
            // Never let a WebView hiccup block the permission/camera hand-over below.
        }
        // The WebView preview owns the camera while this screen is open; the
        // background service releases it so getUserMedia does not fail.
        CameraCoordinator.acquireUiCamera()
        // Returning from the overlay-permission settings screen (or re-opening the
        // app) completes a deferred protection start.
        tryPendingProtectionStart()
    }

    override fun onPause() {
        // Stop the WebView camera stream and hand the camera back to the service so
        // background protection starts the moment the user leaves the app.
        try {
            webView.evaluateJavascript(
                "if (typeof stopProtection === 'function') stopProtection(false);", null
            )
            // Pause JS timers / rendering now that the stop call is dispatched, so the
            // page stops burning CPU (and holding the camera) in the background.
            webView.onPause()
        } catch (t: Throwable) {
            // WebView may already be gone; the service retries the camera anyway.
        }
        CameraCoordinator.releaseUiCamera()
        super.onPause()
    }

    // Compatibility stubs for legacy SettingsFragment references
    @Suppress("UNUSED_PARAMETER")
    fun pickExportFile(suggestedName: String) {}
    fun pickImportFile() {}

    override fun onDestroy() {
        webView.destroy()
        super.onDestroy()
    }
}
