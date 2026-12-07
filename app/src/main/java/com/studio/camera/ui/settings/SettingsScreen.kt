package com.studio.camera.ui.settings

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.studio.camera.storage.CodecPreference
import com.studio.camera.storage.PreferredConnection
import com.studio.camera.storage.QualityMode
import com.studio.camera.storage.StorageLocation
import com.studio.camera.storage.ThemeMode
import com.studio.camera.ui.onboarding.OemAutostartGuideDialog
import com.studio.camera.util.PermissionHelper

@Composable
fun SettingsScreen(
    viewModel: SettingsViewModel,
    onOpenCapabilities: () -> Unit,
    onOpenOnboarding: () -> Unit
) {
    val prefs by viewModel.settings.collectAsState()
    val context = LocalContext.current
    var showOemDialog by remember { mutableStateOf(false) }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        viewModel.setMicSyncTrack(granted)
    }

    if (showOemDialog) {
        OemAutostartGuideDialog(
            onOpenBatterySettings = viewModel::openBatterySettings,
            onOpenAppSettings = viewModel::openAppDetails,
            onDismiss = { showOemDialog = false }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("Settings", style = MaterialTheme.typography.headlineSmall)

        SettingsSectionCard("Capture & Streaming") {
            Text("Default Quality Mode", style = MaterialTheme.typography.labelMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = prefs.defaultQualityMode == QualityMode.AUTO_BEST,
                    onClick = { viewModel.setQualityMode(QualityMode.AUTO_BEST) },
                    label = { Text("Auto Best") }
                )
                FilterChip(
                    selected = prefs.defaultQualityMode == QualityMode.MANUAL,
                    onClick = { viewModel.setQualityMode(QualityMode.MANUAL) },
                    label = { Text("Manual") }
                )
            }

            Text("Default Connection", style = MaterialTheme.typography.labelMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = prefs.defaultConnection == PreferredConnection.USB,
                    onClick = { viewModel.setDefaultConnection(PreferredConnection.USB) },
                    label = { Text("USB (ADB)") }
                )
                FilterChip(
                    selected = prefs.defaultConnection == PreferredConnection.WIFI,
                    onClick = { viewModel.setDefaultConnection(PreferredConnection.WIFI) },
                    label = { Text("Wi-Fi LAN") }
                )
            }

            Text("Live Preview Stream Resolution", style = MaterialTheme.typography.labelMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("1080p", "720p", "480p").forEach { res ->
                    FilterChip(
                        selected = prefs.previewResolution == res,
                        onClick = { viewModel.setPreviewResolution(res) },
                        label = { Text(res) }
                    )
                }
            }

            Text("Codec Preference", style = MaterialTheme.typography.labelMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = prefs.codecPreference == CodecPreference.AUTO_HEVC_IF_SUPPORTED,
                    onClick = { viewModel.setCodecPreference(CodecPreference.AUTO_HEVC_IF_SUPPORTED) },
                    label = { Text("HEVC (if HW)") }
                )
                FilterChip(
                    selected = prefs.codecPreference == CodecPreference.H264_ONLY,
                    onClick = { viewModel.setCodecPreference(CodecPreference.H264_ONLY) },
                    label = { Text("H.264 Only") }
                )
            }
        }

        SettingsSectionCard("Storage & Sync") {
            Text("Storage Location", style = MaterialTheme.typography.labelMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = prefs.storageLocation == StorageLocation.APP_PRIVATE,
                    onClick = { viewModel.setStorageLocation(StorageLocation.APP_PRIVATE) },
                    label = { Text("App Studio/") }
                )
                FilterChip(
                    selected = prefs.storageLocation == StorageLocation.APP_MOVIES,
                    onClick = { viewModel.setStorageLocation(StorageLocation.APP_MOVIES) },
                    label = { Text("Movies/Studio/") }
                )
            }

            ToggleRow(
                title = "Auto-delete after PC transfer",
                subtitle = "Remove local MP4 once verified transfer completes.",
                checked = prefs.autoDeleteAfterTransfer,
                onCheckedChange = viewModel::setAutoDeleteAfterTransfer
            )

            ToggleRow(
                title = "Phone mic sync-reference track",
                subtitle = "Optional audio track in original MP4 for waveform sync (off by default).",
                checked = prefs.micSyncTrackEnabled,
                onCheckedChange = { enable ->
                    if (enable && !PermissionHelper.hasMicrophonePermission(context)) {
                        micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                    } else {
                        viewModel.setMicSyncTrack(enable)
                    }
                }
            )
        }

        SettingsSectionCard("Behavior & Appearance") {
            ToggleRow(
                title = "Keep screen on while active",
                subtitle = "Prevents screen sleep during preview, recording, or streaming.",
                checked = prefs.keepScreenOn,
                onCheckedChange = viewModel::setKeepScreenOn
            )
            ToggleRow(
                title = "Thermal protection step-down",
                subtitle = "Automatically lower quality when severe thermal throttling occurs.",
                checked = prefs.autoThermalProtection,
                onCheckedChange = viewModel::setAutoThermalProtection
            )

            Text("Theme", style = MaterialTheme.typography.labelMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ThemeMode.entries.forEach { mode ->
                    FilterChip(
                        selected = prefs.themeMode == mode,
                        onClick = { viewModel.setThemeMode(mode) },
                        label = { Text(mode.name.lowercase().replaceFirstChar { it.uppercase() }) }
                    )
                }
            }
        }

        SettingsSectionCard("Diagnostics & Setup") {
            OutlinedButton(onClick = onOpenCapabilities, modifier = Modifier.fillMaxWidth()) {
                Text("Open Device Capability Report")
            }
            OutlinedButton(onClick = { showOemDialog = true }, modifier = Modifier.fillMaxWidth()) {
                Text("Background & Battery Optimization Guide")
            }
            OutlinedButton(onClick = onOpenOnboarding, modifier = Modifier.fillMaxWidth()) {
                Text("Re-run Setup & Permissions Wizard")
            }
        }
    }
}

@Composable
private fun SettingsSectionCard(
    title: String,
    content: @Composable () -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            content()
        }
    }
}

@Composable
private fun ToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(
                subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
