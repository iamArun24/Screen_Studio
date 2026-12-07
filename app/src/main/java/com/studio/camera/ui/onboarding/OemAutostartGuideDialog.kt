package com.studio.camera.ui.onboarding

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * Generic, manufacturer-neutral guidance dialog explaining how to keep Studio Camera's
 * foreground service alive on devices with aggressive background task killers.
 */
@Composable
fun OemAutostartGuideDialog(
    onOpenBatterySettings: () -> Unit,
    onOpenAppSettings: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = "Keep Background Capture Reliable",
                style = MaterialTheme.typography.titleMedium
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Some Android devices automatically suspend background services or camera streams when the screen dims or another app is opened.",
                    style = MaterialTheme.typography.bodyMedium
                )
                Text(
                    text = "For uninterrupted long recordings and USB/Wi-Fi streaming:",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = "1. Set Battery usage for Studio Camera to \"Unrestricted\" or \"Don't optimize\".\n" +
                        "2. If your device has an \"Auto-start\" or \"Background launch\" toggle in App Info / Security settings, enable it for Studio Camera.\n" +
                        "3. Optionally lock the app in the Recent Apps switcher during multi-hour shoots.",
                    style = MaterialTheme.typography.bodyMedium
                )
                Spacer(modifier = Modifier.height(4.dp))
                OutlinedButton(
                    onClick = onOpenBatterySettings,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Open Battery Optimization Settings")
                }
                OutlinedButton(
                    onClick = onOpenAppSettings,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Open App Info Settings")
                }
            }
        },
        confirmButton = {
            Button(onClick = onDismiss) {
                Text("Got It")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Close")
            }
        }
    )
}
