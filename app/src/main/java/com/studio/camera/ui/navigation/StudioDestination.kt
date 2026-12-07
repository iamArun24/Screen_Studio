package com.studio.camera.ui.navigation

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cable
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.ui.graphics.vector.ImageVector

enum class TopTab(
    val route: String,
    val label: String,
    val icon: ImageVector
) {
    DASHBOARD("dashboard", "Camera", Icons.Default.Videocam),
    CONNECTION("connection", "Connect", Icons.Default.Cable),
    RECORDINGS("recordings", "Recordings", Icons.Default.VideoLibrary),
    SETTINGS("settings", "Settings", Icons.Default.Settings)
}

object Routes {
    const val ONBOARDING = "onboarding"
    const val CAPABILITIES = "capabilities"
    const val QR_SCANNER = "qr_scanner"
}
