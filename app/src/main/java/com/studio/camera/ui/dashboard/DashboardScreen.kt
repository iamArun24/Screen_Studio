package com.studio.camera.ui.dashboard

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BatteryAlert
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.BatteryStd
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.SdStorage
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Thermostat
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.studio.camera.camera.BitrateMode
import com.studio.camera.camera.OrientationMode
import com.studio.camera.camera.VideoSize
import com.studio.camera.transport.ConnectionStatus
import com.studio.camera.ui.camera.CameraPreviewSurface
import com.studio.camera.ui.camera.GridOverlay
import com.studio.camera.ui.camera.ManualControlsSheet
import com.studio.camera.ui.theme.StudioAmber
import com.studio.camera.ui.theme.StudioCrimson
import com.studio.camera.ui.theme.StudioEmerald
import kotlin.math.roundToInt

@Composable
fun DashboardScreen(
    viewModel: DashboardViewModel,
    onOpenCapabilities: () -> Unit,
    onOpenConnection: () -> Unit
) {
    val state by viewModel.uiState.collectAsState()
    val lifecycleOwner = LocalLifecycleOwner.current

    var showManualSheet by remember { mutableStateOf(false) }
    var showVideoSettingsSheet by remember { mutableStateOf(false) }

    val camPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) viewModel.onScreenResumed(lifecycleOwner)
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.onScreenResumed(lifecycleOwner)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    if (!state.hasCameraPermission) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(24.dp),
            contentAlignment = Alignment.Center
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("Camera Permission Required", style = MaterialTheme.typography.titleLarge)
                Text(
                    "Studio Camera needs access to your device cameras to inspect capabilities, stream preview video, and record locally.",
                    style = MaterialTheme.typography.bodyMedium
                )
                Button(onClick = { camPermissionLauncher.launch(Manifest.permission.CAMERA) }) {
                    Text("Grant Camera Permission")
                }
            }
        }
        return
    }

    val activeLens = state.activeLens

    if (showManualSheet && activeLens != null) {
        ManualControlsSheet(
            caps = activeLens.manualControls,
            state = state.manualControls,
            gridMode = state.settings.gridMode,
            onUpdateControls = viewModel::updateManualControls,
            onGridModeChange = viewModel::selectGridMode,
            onDismiss = { showManualSheet = false }
        )
    }

    if (showVideoSettingsSheet && activeLens != null) {
        VideoConfigSheet(
            state = state,
            onToggleAutoBest = viewModel::setAutoBest,
            onSelectResolution = viewModel::selectResolution,
            onSelectFps = viewModel::selectFps,
            onSelectCodec = viewModel::selectCodec,
            onSelectBitrateMode = viewModel::selectBitrateMode,
            onChangeManualBitrate = viewModel::setManualBitrate,
            onSelectOrientation = viewModel::selectOrientation,
            onToggleStabilization = viewModel::toggleStabilization,
            onSelectPreviewSize = viewModel::selectPreviewSize,
            onDismiss = { showVideoSettingsSheet = false }
        )
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Top Telemetry Bar
        TelemetryBar(
            state = state,
            onConnectionClick = onOpenConnection,
            onCapabilitiesClick = onOpenCapabilities
        )

        // Active Transfer Banner
        state.transfer?.takeIf { it.active }?.let { transfer ->
            Surface(color = MaterialTheme.colorScheme.primaryContainer) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Text(
                        "Sending ${transfer.fileName} to PC: ${(transfer.progress * 100).roundToInt()}%",
                        style = MaterialTheme.typography.labelMedium
                    )
                    LinearProgressIndicator(
                        progress = { transfer.progress },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }

        // Warnings & Fallback Banners
        state.runtime.fallbackMessage?.let { msg ->
            WarningBanner(
                text = msg,
                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                onDismiss = viewModel::dismissFallbackBanner
            )
        }
        state.stream.adaptiveNotice?.let { msg ->
            WarningBanner(
                text = msg,
                containerColor = MaterialTheme.colorScheme.surfaceVariant,
                onDismiss = null
            )
        }
        state.thermalNotice?.let { msg ->
            WarningBanner(
                text = msg,
                containerColor = StudioAmber.copy(alpha = 0.25f),
                actionLabel = if (!state.recording.isRecording) "Lower Quality" else null,
                onAction = { viewModel.applyThermalStepDown() },
                onDismiss = viewModel::dismissThermalNotice
            )
        }
        if (state.storageStats.isLowStorage) {
            WarningBanner(
                text = "Low storage: ${formatBytes(state.storageStats.freeBytes)} free. Free up space or use stream-only.",
                containerColor = StudioCrimson.copy(alpha = 0.22f),
                onDismiss = null
            )
        }
        state.runtime.errorMessage?.let { err ->
            WarningBanner(
                text = err,
                containerColor = MaterialTheme.colorScheme.errorContainer,
                onDismiss = null
            )
        }

        // Camera Viewport
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(Color.Black)
        ) {
            CameraPreviewSurface(
                modifier = Modifier.fillMaxSize(),
                currentZoomRatio = state.manualControls.zoomRatio,
                minZoomRatio = activeLens?.manualControls?.minZoomRatio ?: 1f,
                maxZoomRatio = activeLens?.manualControls?.maxZoomRatio ?: 1f,
                onSurfaceProviderReady = viewModel::setSurfaceProvider,
                onTapToFocus = viewModel::onTapToFocus,
                onPinchZoom = viewModel::onPinchZoom
            )

            GridOverlay(gridMode = state.settings.gridMode)

            if (state.isScanningCapabilities) {
                Box(
                    modifier = Modifier
                        .align(Alignment.Center)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.Black.copy(alpha = 0.7f))
                        .padding(16.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                        Text("Inspecting device cameras...", color = Color.White)
                    }
                }
            }

            // Stream & Recording Status Overlay Pills
            Row(
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (state.recording.isRecording) {
                    StatusPill(
                        text = "REC ${formatDuration(state.recording.elapsedMs)}",
                        color = StudioCrimson
                    )
                }
                if (state.stream.isStreaming) {
                    StatusPill(
                        text = "LIVE ${state.runtime.effectivePreviewSize.shortLabel} • ${state.stream.streamBitrateBps / 1000}k",
                        color = StudioEmerald
                    )
                }
                StatusPill(
                    text = "${state.runtime.effectiveRecordSize.shortLabel} ${state.runtime.effectiveRecordFps}fps ${state.runtime.effectiveCodec.label}",
                    color = Color.Black.copy(alpha = 0.65f)
                )
            }

            // Lens Selector Overlay (bottom of viewport)
            Row(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(Color.Black.copy(alpha = 0.45f))
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                state.openableLenses.forEach { lens ->
                    val selected = lens.cameraId == activeLens?.cameraId
                    FilterChip(
                        selected = selected,
                        onClick = { viewModel.selectLens(lens.cameraId) },
                        label = {
                            Text(
                                text = if (lens.facing == "FRONT") "Front" else "${lens.zoomEquivalent}x (${lens.cameraId})",
                                style = MaterialTheme.typography.labelMedium
                            )
                        }
                    )
                }
            }
        }

        // Bottom Studio Controls Deck
        Surface(
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 4.dp
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Switch Front/Rear
                IconButton(
                    onClick = viewModel::switchFacing,
                    enabled = state.hasFrontAndRear && !state.recording.isRecording
                ) {
                    Icon(Icons.Default.Cameraswitch, contentDescription = "Switch Front/Rear")
                }

                // Video Format Config Sheet Button
                OutlinedButton(onClick = { showVideoSettingsSheet = true }) {
                    Text(
                        if (state.settings.autoBest) "Auto Best" else "${state.settings.resolution.shortLabel} ${state.settings.fps}p"
                    )
                }

                // Main Record Button
                Button(
                    onClick = viewModel::toggleRecording,
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (state.recording.isRecording) StudioCrimson else MaterialTheme.colorScheme.primary
                    ),
                    modifier = Modifier.size(64.dp)
                ) {
                    Icon(
                        imageVector = if (state.recording.isRecording) Icons.Default.Stop else Icons.Default.FiberManualRecord,
                        contentDescription = if (state.recording.isRecording) "Stop Recording" else "Start Recording",
                        tint = Color.White,
                        modifier = Modifier.size(28.dp)
                    )
                }

                // Live Stream Toggle
                OutlinedButton(
                    onClick = viewModel::toggleStreaming,
                    colors = if (state.stream.isStreaming) {
                        ButtonDefaults.outlinedButtonColors(contentColor = StudioEmerald)
                    } else {
                        ButtonDefaults.outlinedButtonColors()
                    }
                ) {
                    Icon(Icons.Default.Cast, contentDescription = null, modifier = Modifier.size(18.dp))
                    Text(
                        text = if (state.stream.isStreaming) " Live" else " Stream",
                        style = MaterialTheme.typography.labelMedium
                    )
                }

                // Pro Controls Sheet
                IconButton(
                    onClick = { showManualSheet = true },
                    enabled = activeLens != null
                ) {
                    Icon(Icons.Default.Tune, contentDescription = "Manual Controls")
                }
            }
        }
    }
}

@Composable
private fun TelemetryBar(
    state: DashboardUiState,
    onConnectionClick: () -> Unit,
    onCapabilitiesClick: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                val batIcon = when {
                    state.battery.isCharging -> Icons.Default.BatteryChargingFull
                    state.battery.percent <= 15 -> Icons.Default.BatteryAlert
                    else -> Icons.Default.BatteryStd
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(batIcon, contentDescription = null, modifier = Modifier.size(15.dp))
                    Text(
                        " ${state.battery.percent}% ${"%.0f".format(state.battery.temperatureC)}°C",
                        style = MaterialTheme.typography.labelSmall
                    )
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        Icons.Default.Thermostat,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp),
                        tint = if (state.thermal.shouldWarn) StudioAmber else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(" ${state.thermal.severity.label}", style = MaterialTheme.typography.labelSmall)
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.SdStorage, contentDescription = null, modifier = Modifier.size(15.dp))
                    Text(" ${formatBytes(state.storageStats.freeBytes)}", style = MaterialTheme.typography.labelSmall)
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                val (connText, connColor) = when (state.connection.status) {
                    ConnectionStatus.CONNECTED -> {
                        val rtt = if (state.sync.synced) " ${"%.0f".format(state.sync.bestRttMs)}ms" else ""
                        "${state.connection.kind.name}$rtt" to StudioEmerald
                    }
                    ConnectionStatus.CONNECTING -> "Connecting" to StudioAmber
                    ConnectionStatus.RECONNECTING -> "Reconn #${state.connection.reconnectAttempt}" to StudioAmber
                    ConnectionStatus.DISCONNECTED -> "Offline" to MaterialTheme.colorScheme.onSurfaceVariant
                }
                Text(
                    text = connText,
                    style = MaterialTheme.typography.labelSmall,
                    color = connColor,
                    modifier = Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { onConnectionClick() }
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                )
                IconButton(onClick = onCapabilitiesClick, modifier = Modifier.size(28.dp)) {
                    Icon(Icons.Default.Info, contentDescription = "Capabilities", modifier = Modifier.size(18.dp))
                }
            }
        }
    }
}

@Composable
private fun WarningBanner(
    text: String,
    containerColor: Color,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
    onDismiss: (() -> Unit)?
) {
    Surface(color = containerColor, modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(Icons.Default.Warning, contentDescription = null, modifier = Modifier.size(16.dp))
            Text(text = text, style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
            if (actionLabel != null && onAction != null) {
                TextButton(onClick = onAction) {
                    Text(actionLabel)
                }
            }
            if (onDismiss != null) {
                IconButton(onClick = onDismiss, modifier = Modifier.size(24.dp)) {
                    Icon(Icons.Default.Close, contentDescription = "Dismiss", modifier = Modifier.size(16.dp))
                }
            }
        }
    }
}

@Composable
private fun StatusPill(text: String, color: Color) {
    Surface(
        color = color,
        shape = RoundedCornerShape(999.dp)
    ) {
        Text(
            text = text,
            color = Color.White,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun VideoConfigSheet(
    state: DashboardUiState,
    onToggleAutoBest: (Boolean) -> Unit,
    onSelectResolution: (VideoSize) -> Unit,
    onSelectFps: (Int) -> Unit,
    onSelectCodec: (com.studio.camera.camera.VideoCodec) -> Unit,
    onSelectBitrateMode: (BitrateMode) -> Unit,
    onChangeManualBitrate: (Int) -> Unit,
    onSelectOrientation: (OrientationMode) -> Unit,
    onToggleStabilization: () -> Unit,
    onSelectPreviewSize: (VideoSize) -> Unit,
    onDismiss: () -> Unit
) {
    val lens = state.activeLens ?: return
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text("Video & Stream Configuration", style = MaterialTheme.typography.titleLarge)

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Auto Best", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Automatically picks highest safe resolution, FPS, and hardware codec.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(checked = state.settings.autoBest, onCheckedChange = onToggleAutoBest)
            }

            Text("Recording Resolution", style = MaterialTheme.typography.labelMedium)
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                lens.supportedVideoSizes.take(8).forEach { sz ->
                    FilterChip(
                        selected = state.settings.resolution == sz,
                        onClick = { onSelectResolution(sz) },
                        label = { Text(sz.label) }
                    )
                }
            }

            Text("Frame Rate (FPS)", style = MaterialTheme.typography.labelMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                state.supportedFpsChoices.forEach { fps ->
                    FilterChip(
                        selected = state.settings.fps == fps,
                        onClick = { onSelectFps(fps) },
                        label = { Text("$fps fps") }
                    )
                }
            }

            Text("Codec", style = MaterialTheme.typography.labelMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                state.supportedCodecChoices.forEach { codec ->
                    FilterChip(
                        selected = state.settings.codec == codec,
                        onClick = { onSelectCodec(codec) },
                        label = { Text(codec.label) }
                    )
                }
            }

            Text("Bitrate", style = MaterialTheme.typography.labelMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(
                    selected = state.settings.bitrateMode == BitrateMode.AUTO,
                    onClick = { onSelectBitrateMode(BitrateMode.AUTO) },
                    label = { Text("Auto (${state.settings.effectiveRecordBitrateBps / 1_000_000} Mbps)") }
                )
                FilterChip(
                    selected = state.settings.bitrateMode == BitrateMode.MANUAL,
                    onClick = { onSelectBitrateMode(BitrateMode.MANUAL) },
                    label = { Text("Manual") }
                )
            }
            if (state.settings.bitrateMode == BitrateMode.MANUAL) {
                Slider(
                    value = (state.settings.manualBitrateBps / 1_000_000f).coerceIn(2f, 50f),
                    onValueChange = { mbps -> onChangeManualBitrate((mbps.roundToInt()) * 1_000_000) },
                    valueRange = 2f..50f
                )
                Text("${state.settings.manualBitrateBps / 1_000_000} Mbps", style = MaterialTheme.typography.labelSmall)
            }

            Text("Live Stream Preview Size", style = MaterialTheme.typography.labelMedium)
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                lens.supportedVideoSizes.filter { it.width <= 1920 }.take(5).forEach { sz ->
                    FilterChip(
                        selected = state.settings.previewResolution == sz,
                        onClick = { onSelectPreviewSize(sz) },
                        label = { Text("${sz.shortLabel} (${sz.label})") }
                    )
                }
            }

            Text("Orientation", style = MaterialTheme.typography.labelMedium)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OrientationMode.entries.forEach { mode ->
                    FilterChip(
                        selected = state.settings.orientationMode == mode,
                        onClick = { onSelectOrientation(mode) },
                        label = { Text(mode.label) }
                    )
                }
            }

            val stabSupported = lens.stabilizationModes.any { it != "OFF" }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Video Stabilization", style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (stabSupported) "Supported: ${lens.stabilizationModes.joinToString()}" else "Not supported on this lens",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(
                    checked = state.settings.stabilizationEnabled && stabSupported,
                    enabled = stabSupported,
                    onCheckedChange = { onToggleStabilization() }
                )
            }
            Spacer(modifier = Modifier.height(4.dp))
        }
    }
}

private fun formatDuration(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val mins = totalSec / 60L
    val secs = totalSec % 60L
    return "%02d:%02d".format(mins, secs)
}

private fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 MB"
    val gb = bytes / (1024.0 * 1024.0 * 1024.0)
    return if (gb >= 1.0) "%.1f GB".format(gb) else "${bytes / (1024L * 1024L)} MB"
}
