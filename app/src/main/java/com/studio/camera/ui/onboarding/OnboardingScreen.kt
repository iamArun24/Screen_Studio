package com.studio.camera.ui.onboarding

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner

@Composable
fun OnboardingScreen(
    viewModel: OnboardingViewModel,
    onContinue: () -> Unit
) {
    val state by viewModel.uiState.collectAsState()
    var showOemGuide by remember { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions()
    ) {
        viewModel.refreshStatus()
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refreshStatus()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    if (showOemGuide) {
        OemAutostartGuideDialog(
            onOpenBatterySettings = { viewModel.requestBatteryExemption() },
            onOpenAppSettings = { viewModel.openAppDetails() },
            onDismiss = {
                viewModel.markOemGuideShown()
                showOemGuide = false
            }
        )
    }

    Scaffold { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(20.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = "Welcome to Studio Camera",
                style = MaterialTheme.typography.headlineSmall
            )
            Text(
                text = "Turn any Android phone into a synchronized external camera for Studio Recorder on Windows.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(modifier = Modifier.height(4.dp))

            PermissionCard(
                icon = Icons.Default.CameraAlt,
                title = "Camera (Required)",
                subtitle = "Inspect lenses, capture original video, and stream live preview.",
                granted = state.permissions.cameraGranted,
                actionLabel = "Grant Camera",
                onAction = { permissionLauncher.launch(arrayOf(Manifest.permission.CAMERA)) }
            )

            PermissionCard(
                icon = Icons.Default.Mic,
                title = "Microphone (Optional)",
                subtitle = "Used only if you enable the optional sync-reference audio track.",
                granted = state.permissions.microphoneGranted,
                actionLabel = "Grant Mic",
                onAction = { permissionLauncher.launch(arrayOf(Manifest.permission.RECORD_AUDIO)) }
            )

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                PermissionCard(
                    icon = Icons.Default.Notifications,
                    title = "Notifications (Recommended)",
                    subtitle = "Shows live status and Stop button while recording in the background.",
                    granted = state.permissions.notificationsGranted,
                    actionLabel = "Allow",
                    onAction = { permissionLauncher.launch(arrayOf(Manifest.permission.POST_NOTIFICATIONS)) }
                )
            }

            PermissionCard(
                icon = Icons.Default.BatteryChargingFull,
                title = "Ignore Battery Optimization",
                subtitle = "Prevents the system from suspending USB/Wi-Fi streaming during long recordings.",
                granted = state.permissions.batteryOptimizationIgnored,
                actionLabel = "Configure",
                onAction = { viewModel.requestBatteryExemption() }
            )

            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "How Connection Works",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Usb, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Text(
                            text = "USB: Enable USB Debugging, connect cable, and Studio Recorder runs adb reverse tcp:8765 tcp:8765.",
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Wifi, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Text(
                            text = "Wi-Fi: Scan the QR code shown in Studio Recorder (same local network, zero cloud).",
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                    TextButton(onClick = { showOemGuide = true }) {
                        Text("View Background / Autostart Tips")
                    }
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            Button(
                onClick = { viewModel.completeOnboarding(onContinue) },
                enabled = state.permissions.cameraGranted,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(if (state.permissions.cameraGranted) "Start Studio Camera" else "Grant Camera Permission to Continue")
            }

            if (!state.permissions.cameraGranted) {
                OutlinedButton(
                    onClick = {
                        val perms = buildList {
                            add(Manifest.permission.CAMERA)
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                add(Manifest.permission.POST_NOTIFICATIONS)
                            }
                        }.toTypedArray()
                        permissionLauncher.launch(perms)
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Request Required Permissions")
                }
            }
        }
    }
}

@Composable
private fun PermissionCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
    granted: Boolean,
    actionLabel: String,
    onAction: () -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Icon(
                imageVector = if (granted) Icons.Default.CheckCircle else icon,
                contentDescription = null,
                tint = if (granted) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(text = title, style = MaterialTheme.typography.titleMedium)
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (!granted) {
                OutlinedButton(onClick = onAction) {
                    Text(actionLabel)
                }
            } else {
                Text(
                    text = "Ready",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.tertiary
                )
            }
        }
    }
}
