package com.handmotion.ai.camera

/**
 * Tiny shared flag that lets a foreground screen (Gesture Studio, Testing Lab) take the
 * camera over from the background recognition service.
 *
 * Only one process-wide camera client can hold the camera at a time: without this, a
 * running recognition service would keep the front camera busy and every screen that
 * opens its own preview would stay black — which looks exactly like "the app does not
 * read my hand".
 *
 * The service polls [uiCameraActive] and releases/restarts its analysis pipeline
 * accordingly, so the hand skeleton always comes back when the screen is closed.
 */
object CameraCoordinator {

    /** True while a UI screen owns the camera for its own preview. */
    @Volatile
    var uiCameraActive: Boolean = false
        private set

    fun acquireUiCamera() {
        uiCameraActive = true
    }

    fun releaseUiCamera() {
        uiCameraActive = false
    }
}
