package com.handmotion.ai

import android.app.Application
import com.handmotion.ai.data.GestureRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Application entry point. Warms up the gesture library and rebuilds the classifier at
 * startup so the first recognition after a cold boot is already using the user's data.
 */
class HandMotionApp : Application() {

    val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    lateinit var gestureRepository: GestureRepository
        private set

    override fun onCreate() {
        super.onCreate()
        gestureRepository = GestureRepository(this)
        appScope.launch { gestureRepository.rebuildClassifier() }
    }
}
