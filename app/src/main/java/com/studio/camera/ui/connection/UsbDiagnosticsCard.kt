package com.studio.camera.ui.connection

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.studio.camera.transport.UsbDiagnostics
import com.studio.camera.ui.theme.StudioAmber
import com.studio.camera.ui.theme.StudioEmerald

@Composable
fun UsbDiagnosticsCard(
    diagnostics: UsbDiagnostics,
    isRunning: Boolean,
    onRefresh: () -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("USB Connection Diagnostics", style = MaterialTheme.typography.titleMedium)
                IconButton(onClick = onRefresh, enabled = !isRunning) {
                    Icon(Icons.Default.Refresh, contentDescription = "Re-run diagnostics")
                }
            }

            DiagRow("USB Cable Attached", diagnostics.usbCablePlugged)
            DiagRow("USB Debugging (ADB) Enabled", diagnostics.adbDebuggingEnabled)
            DiagRow("localhost:8765 Port Reachable", diagnostics.portReachable)

            if (diagnostics.lastError != null && !diagnostics.portReachable) {
                Text(
                    text = "Last probe error: ${diagnostics.lastError}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            Text(
                text = "PC command: adb reverse tcp:8765 tcp:8765",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun DiagRow(label: String, ok: Boolean) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Icon(
            imageVector = if (ok) Icons.Default.CheckCircle else Icons.Default.Error,
            contentDescription = null,
            tint = if (ok) StudioEmerald else StudioAmber
        )
        Text(
            text = "$label: ${if (ok) "Yes" else "No"}",
            style = MaterialTheme.typography.bodyMedium
        )
    }
}
