package com.handmotion.ai.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.handmotion.ai.R
import com.handmotion.ai.camera.CameraCoordinator
import com.handmotion.ai.databinding.ActivityGuardWebBinding
import java.io.ByteArrayInputStream

/**
 * Hosts the full Eye Guard web UI (blur styles, alert bubbles, language picker).
 *
 * **Offline first.** v1.x loaded the page from `file:///android_asset` and pulled the
 * MediaPipe runtime from a CDN, so the UI needed internet on first run and the WASM
 * loader was blocked by the file:// origin. The page is now served from a virtual
 * `https://appassets.local/` origin that is answered straight out of `assets/`
 * ([LocalAssetClient]) — a real secure origin (required for `getUserMedia`), no network,
 * no CORS, no CDN.
 *
 * The WebView owns the camera only while this screen is visible; the background service
 * takes it back through [CameraCoordinator] the moment the user leaves.
 */
class GuardWebActivity : AppCompatActivity() {

    private lateinit var binding: ActivityGuardWebBinding
    private var pendingPermissionRequest: PermissionRequest? = null

    private val cameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val request = pendingPermissionRequest
        pendingPermissionRequest = null
        if (granted && request != null) {
            request.grant(request.resources)
        } else {
            request?.deny()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityGuardWebBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.webCloseButton.setOnClickListener { finish() }

        val webView = binding.webView
        webView.setBackgroundColor(ContextCompat.getColor(this, R.color.bg))
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false           // everything goes through LocalAssetClient
            allowContentAccess = false
            cacheMode = WebSettings.LOAD_DEFAULT
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            setSupportZoom(false)
        }
        webView.webViewClient = LocalAssetClient(this) { reason ->
            binding.webProgress.visibility = android.view.View.GONE
            Log.w(TAG, "Web UI load problem: $reason")
        }
        webView.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                runOnUiThread {
                    val needsCamera = request.resources.contains(
                        PermissionRequest.RESOURCE_VIDEO_CAPTURE
                    )
                    val granted = ContextCompat.checkSelfPermission(
                        this@GuardWebActivity, Manifest.permission.CAMERA
                    ) == PackageManager.PERMISSION_GRANTED
                    if (!needsCamera || granted) {
                        request.grant(request.resources)
                    } else {
                        pendingPermissionRequest = request
                        cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                    }
                }
            }

            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                binding.webProgress.visibility =
                    if (newProgress >= 100) android.view.View.GONE else android.view.View.VISIBLE
            }
        }

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            != PackageManager.PERMISSION_GRANTED
        ) {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }

        webView.loadUrl(LOCAL_URL)
    }

    override fun onResume() {
        super.onResume()
        try {
            binding.webView.onResume()
        } catch (t: Throwable) {
            Log.w(TAG, "WebView resume failed", t)
        }
        // The page needs the camera; the background service yields it while we are visible.
        CameraCoordinator.acquireUiCamera()
    }

    override fun onPause() {
        try {
            binding.webView.evaluateJavascript(
                "if (typeof stopProtection === 'function') stopProtection(false);", null
            )
            binding.webView.onPause()
        } catch (t: Throwable) {
            Log.w(TAG, "Could not pause the web UI", t)
        }
        CameraCoordinator.releaseUiCamera()
        super.onPause()
    }

    override fun onDestroy() {
        try {
            binding.webView.destroy()
        } catch (t: Throwable) {
            Log.w(TAG, "WebView destroy failed", t)
        }
        super.onDestroy()
    }

    /**
     * Serves `https://appassets.local/<path>` from the APK's assets.
     *
     * This is what makes the whole UI — HTML, Cairo font, the MediaPipe WASM runtime and
     * the face model — work with the network switched off, while still giving the page a
     * proper secure origin (`getUserMedia` refuses `file://` on many WebView versions).
     */
    private class LocalAssetClient(
        private val activity: GuardWebActivity,
        private val onProblem: (String) -> Unit
    ) : WebViewClient() {

        override fun shouldInterceptRequest(
            view: WebView,
            request: WebResourceRequest
        ): WebResourceResponse? {
            val url = request.url ?: return null
            if (!url.host.equals(ASSET_HOST, ignoreCase = true)) return null
            val path = url.path?.trimStart('/')?.takeIf { it.isNotEmpty() } ?: "eyeguard.html"
            return try {
                val stream = activity.assets.open(path)
                WebResourceResponse(
                    mimeFor(path),
                    null,
                    200,
                    "OK",
                    mapOf(
                        "Access-Control-Allow-Origin" to "*",
                        "Cache-Control" to "no-cache"
                    ),
                    stream
                )
            } catch (t: Throwable) {
                Log.w(TAG, "Missing asset: $path", t)
                WebResourceResponse(
                    "text/plain",
                    "utf-8",
                    404,
                    "Not Found",
                    mapOf("Access-Control-Allow-Origin" to "*"),
                    ByteArrayInputStream(ByteArray(0))
                )
            }
        }

        override fun onReceivedError(
            view: WebView,
            request: WebResourceRequest,
            error: android.webkit.WebResourceError
        ) {
            if (request.isForMainFrame) {
                onProblem(error.description?.toString() ?: "error")
                // Last-resort fallback so the user is never left with a white screen.
                view.loadUrl("file:///android_asset/eyeguard.html")
            }
        }

        private fun mimeFor(path: String): String = when {
            path.endsWith(".js") -> "application/javascript"
            path.endsWith(".wasm") -> "application/wasm"
            path.endsWith(".html") -> "text/html"
            path.endsWith(".woff2") -> "font/woff2"
            path.endsWith(".json") -> "application/json"
            path.endsWith(".svg") -> "image/svg+xml"
            else -> "application/octet-stream"
        }
    }

    companion object {
        private const val TAG = "GuardWebActivity"

        /** Virtual origin answered from `assets/` — never resolved over the network. */
        private const val ASSET_HOST = "appassets.local"
        private const val LOCAL_URL = "https://appassets.local/eyeguard.html"
    }
}
