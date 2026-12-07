package com.studio.camera.ui.connection

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.studio.camera.transport.ConnectionStatus
import com.studio.camera.ui.theme.StudioAmber
import com.studio.camera.ui.theme.StudioCrimson
import com.studio.camera.ui.theme.StudioEmerald

@Composable
fun ConnectionScreen(
    viewModel: ConnectionViewModel,
    onOpenQrScanner: () -> Unit
) {
    val state by viewModel.uiState.collectAsState()
    val conn = state.connection

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text("PC Connection", style = MaterialTheme.typography.headlineSmall)

        // Status Card
        Card(
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                val statusColor = when (conn.status) {
                    ConnectionStatus.CONNECTED -> StudioEmerald
                    ConnectionStatus.CONNECTING, ConnectionStatus.RECONNECTING -> StudioAmber
                    ConnectionStatus.DISCONNECTED -> MaterialTheme.colorScheme.onSurfaceVariant
                }
                Text(
                    text = "Status: ${conn.status.name} (${conn.kind.name})",
                    style = MaterialTheme.typography.titleMedium,
                    color = statusColor
                )
                if (conn.host.isNotBlank()) {
                    Text(
                        text = "Endpoint: ${conn.host}:${conn.port} • Session: ${conn.sessionId}",
                        style = MaterialTheme.typography.labelSmall
                    )
                }
                if (state.sync.synced) {
                    Text(
                        text = "Clock Sync: offset ${state.sync.clockOffsetNs / 1_000_000.0} ms • RTT ${"%.2f".format(state.sync.bestRttMs)} ms",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                conn.lastError?.let {
                    Text("Last error: $it", style = MaterialTheme.typography.bodyMedium, color = StudioCrimson)
                }
                if (conn.status != ConnectionStatus.DISCONNECTED) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (conn.status == ConnectionStatus.CONNECTED) {
                            OutlinedButton(onClick = viewModel::triggerSyncNow) {
                                Icon(Icons.Default.Sync, contentDescription = null)
                                Text(" Re-sync Clock", modifier = Modifier.padding(start = 6.dp))
                            }
                        }
                        Button(
                            onClick = viewModel::disconnect,
                            colors = ButtonDefaults.buttonColors(containerColor = StudioCrimson)
                        ) {
                            Text("Disconnect")
                        }
                    }
                }
            }
        }

        // USB Section
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Default.Usb, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Text("USB Connection (ADB Reverse)", style = MaterialTheme.typography.titleMedium)
                }
                Text(
                    "Connects to localhost:8765 over USB when Studio Recorder runs adb reverse tcp:8765 tcp:8765.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Button(
                    onClick = viewModel::connectUsb,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Connect over USB (127.0.0.1:8765)")
                }
            }
        }

        UsbDiagnosticsCard(
            diagnostics = state.usbDiagnostics,
            isRunning = state.isRunningDiagnostics,
            onRefresh = viewModel::runUsbDiagnostics
        )

        // Wi-Fi Section
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Default.Wifi, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Text("Wi-Fi Local Network Pairing", style = MaterialTheme.typography.titleMedium)
                }

                Button(
                    onClick = onOpenQrScanner,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Default.QrCodeScanner, contentDescription = null)
                    Text("  Scan QR Code from Studio Recorder")
                }

                state.qrParseError?.let { err ->
                    Text(err, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                }

                Text("Manual Fallback", style = MaterialTheme.typography.labelMedium)

                OutlinedTextField(
                    value = state.wifiHostInput,
                    onValueChange = viewModel::updateHost,
                    label = { Text("PC Host IP") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = state.wifiPortInput,
                        onValueChange = viewModel::updatePort,
                        label = { Text("Port") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedTextField(
                        value = state.pairingTokenInput,
                        onValueChange = viewModel::updateToken,
                        label = { Text("Pairing Token") },
                        singleLine = true,
                        modifier = Modifier.weight(2f)
                    )
                }
                OutlinedTextField(
                    value = state.sessionIdInput,
                    onValueChange = viewModel::updateSessionId,
                    label = { Text("Session ID") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedButton(
                    onClick = viewModel::connectWifiManual,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("Connect via Wi-Fi TCP")
                }
            }
        }
    }
}
