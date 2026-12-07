package com.studio.camera

import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.lifecycle.lifecycleScope
import com.studio.camera.storage.ThemeMode
import com.studio.camera.ui.navigation.StudioNavHost
import com.studio.camera.ui.theme.StudioCameraTheme
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val appContainer: AppContainer
        get() = (application as StudioCameraApp).container

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        updateCameraRotation()
        observeKeepScreenOn()

        setContent {
            val prefs by appContainer.settingsRepository.settingsFlow.collectAsState(
                initial = com.studio.camera.storage.AppSettings()
            )
            val darkTheme = when (prefs.themeMode) {
                ThemeMode.DARK -> true
                ThemeMode.LIGHT -> false
                ThemeMode.SYSTEM -> isSystemInDarkTheme()
            }
            LaunchedEffect(Unit) {
                updateCameraRotation()
            }
            StudioCameraTheme(darkTheme = darkTheme) {
                StudioNavHost(container = appContainer)
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateCameraRotation()
    }

    private fun updateCameraRotation() {
        val rotation = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display?.rotation ?: android.view.Surface.ROTATION_0
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.rotation
        }
        appContainer.cameraController.updateDisplayRotation(rotation)
    }

    private fun observeKeepScreenOn() {
        lifecycleScope.launch {
            combine(
                appContainer.settingsRepository.settingsFlow,
                appContainer.cameraController.runtimeState,
                appContainer.recordingController.state,
                appContainer.streamController.streamState
            ) { prefs, cam, rec, stream ->
                prefs.keepScreenOn && (cam.isBound || rec.isRecording || stream.isStreaming)
            }.collect { keepOn ->
                if (keepOn) {
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                } else {
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                }
            }
        }
    }
}
