package com.studio.camera.ui.camera

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.studio.camera.camera.GridMode
import com.studio.camera.camera.ManualControlCapabilities
import com.studio.camera.camera.ManualControlsApplier
import com.studio.camera.camera.ManualControlsState
import com.studio.camera.camera.WhiteBalancePreset
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ManualControlsSheet(
    caps: ManualControlCapabilities,
    state: ManualControlsState,
    gridMode: GridMode,
    onUpdateControls: ((ManualControlsState) -> ManualControlsState) -> Unit,
    onGridModeChange: (GridMode) -> Unit,
    onDismiss: () -> Unit
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Pro Camera Controls", style = MaterialTheme.typography.titleLarge)
                TextButton(onClick = { onUpdateControls { ManualControlsState() } }) {
                    Text("Reset Auto")
                }
            }

            // Zoom Slider
            if (caps.maxZoomRatio > caps.minZoomRatio) {
                ControlSliderRow(
                    title = "Zoom",
                    valueLabel = "%.2fx".format(state.zoomRatio),
                    value = state.zoomRatio,
                    valueRange = caps.minZoomRatio..caps.maxZoomRatio,
                    onValueChange = { z -> onUpdateControls { it.copy(zoomRatio = z) } }
                )
            } else {
                DisabledReasonRow("Zoom", "Fixed focal lens on this camera")
            }

            // Exposure Compensation (only when Auto AE is active)
            val aeRange = caps.aeCompensationRange
            if (aeRange != null && state.iso == null && state.shutterSpeedNs == null) {
                val evSteps = aeRange.min.toFloat()..aeRange.max.toFloat()
                val evVal = state.exposureCompensationIndex * caps.aeCompensationStep
                ControlSliderRow(
                    title = "Exposure Compensation (EV)",
                    valueLabel = "%+.1f EV".format(evVal),
                    value = state.exposureCompensationIndex.toFloat(),
                    valueRange = evSteps,
                    onValueChange = { v ->
                        onUpdateControls { it.copy(exposureCompensationIndex = v.roundToInt()) }
                    }
                )
            } else if (aeRange == null) {
                DisabledReasonRow("Exposure Compensation", "Not reported by camera HAL")
            }

            // AE Lock & AF Lock & Torch
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                if (caps.supportsAeLock) {
                    LockChip(
                        label = "AE Lock",
                        checked = state.aeLock,
                        onCheckedChange = { locked -> onUpdateControls { it.copy(aeLock = locked) } }
                    )
                }
                if (caps.supportsFocusLock) {
                    LockChip(
                        label = "AF Lock",
                        checked = state.afLock,
                        onCheckedChange = { locked -> onUpdateControls { it.copy(afLock = locked) } }
                    )
                }
                if (caps.hasFlash) {
                    LockChip(
                        label = "Torch",
                        checked = state.torchEnabled,
                        onCheckedChange = { on -> onUpdateControls { it.copy(torchEnabled = on) } }
                    )
                }
            }

            // Manual Focus
            if (caps.supportsManualFocus) {
                val isManualFocus = state.manualFocusNormalized != null
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Manual Focus", style = MaterialTheme.typography.titleMedium)
                    Switch(
                        checked = isManualFocus,
                        onCheckedChange = { on ->
                            onUpdateControls {
                                it.copy(
                                    manualFocusNormalized = if (on) 0.35f else null,
                                    afLock = false
                                )
                            }
                        }
                    )
                }
                if (isManualFocus) {
                    val norm = state.manualFocusNormalized ?: 0f
                    ControlSliderRow(
                        title = "Focus Distance (Infinity -> Macro)",
                        valueLabel = "${(norm * 100).roundToInt()}%",
                        value = norm,
                        valueRange = 0f..1f,
                        onValueChange = { f -> onUpdateControls { it.copy(manualFocusNormalized = f) } }
                    )
                }
            } else {
                DisabledReasonRow("Manual Focus", "Camera reports fixed focus or no AF_OFF support")
            }

            // Manual ISO & Shutter Speed (requires MANUAL_SENSOR)
            if (caps.hasManualSensor && caps.isoRange != null && caps.exposureTimeRangeNs != null) {
                val isManualExp = state.iso != null || state.shutterSpeedNs != null
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Manual ISO & Shutter", style = MaterialTheme.typography.titleMedium)
                    Switch(
                        checked = isManualExp,
                        onCheckedChange = { on ->
                            onUpdateControls {
                                if (on) {
                                    it.copy(
                                        iso = caps.isoRange.min.coerceAtLeast(100),
                                        shutterSpeedNs = 16_666_666L.coerceIn(
                                            caps.exposureTimeRangeNs.min,
                                            caps.exposureTimeRangeNs.max
                                        ),
                                        aeLock = false
                                    )
                                } else {
                                    it.copy(iso = null, shutterSpeedNs = null)
                                }
                            }
                        }
                    )
                }
                if (isManualExp) {
                    val curIso = (state.iso ?: caps.isoRange.min).toFloat()
                    ControlSliderRow(
                        title = "ISO Sensitivity",
                        valueLabel = "ISO ${curIso.roundToInt()}",
                        value = curIso,
                        valueRange = caps.isoRange.min.toFloat()..caps.isoRange.max.toFloat().coerceAtMost(6400f),
                        onValueChange = { v -> onUpdateControls { it.copy(iso = v.roundToInt()) } }
                    )

                    val shutterPresets = listOf(
                        500_000L,      // 1/2000
                        1_000_000L,    // 1/1000
                        2_000_000L,    // 1/500
                        4_000_000L,    // 1/250
                        8_333_333L,    // 1/120
                        16_666_666L,   // 1/60
                        20_000_000L,   // 1/50
                        33_333_333L,   // 1/30
                        66_666_666L    // 1/15
                    ).filter { it in caps.exposureTimeRangeNs.min..caps.exposureTimeRangeNs.max }

                    if (shutterPresets.isNotEmpty()) {
                        Text("Shutter Speed", style = MaterialTheme.typography.labelMedium)
                        Row(
                            modifier = Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            shutterPresets.forEach { ns ->
                                FilterChip(
                                    selected = state.shutterSpeedNs == ns,
                                    onClick = { onUpdateControls { it.copy(shutterSpeedNs = ns) } },
                                    label = { Text(ManualControlsApplier.formatShutterSpeed(ns)) }
                                )
                            }
                        }
                    }
                }
            } else {
                DisabledReasonRow("Manual ISO & Shutter", "Camera lacks MANUAL_SENSOR capability")
            }

            // White Balance Presets
            if (caps.awbModes.isNotEmpty()) {
                Text("White Balance", style = MaterialTheme.typography.titleMedium)
                val availablePresets = WhiteBalancePreset.entries.filter { preset ->
                    when (preset) {
                        WhiteBalancePreset.MANUAL_TEMP -> caps.supportsManualWbColorTemp
                        WhiteBalancePreset.AUTO -> true
                        WhiteBalancePreset.DAYLIGHT -> "DAYLIGHT" in caps.awbModes
                        WhiteBalancePreset.CLOUDY -> "CLOUDY" in caps.awbModes
                        WhiteBalancePreset.INCANDESCENT -> "INCANDESCENT" in caps.awbModes
                        WhiteBalancePreset.FLUORESCENT -> "FLUORESCENT" in caps.awbModes
                    }
                }
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    availablePresets.forEach { preset ->
                        FilterChip(
                            selected = state.whiteBalancePreset == preset,
                            onClick = { onUpdateControls { it.copy(whiteBalancePreset = preset) } },
                            label = { Text(preset.label) }
                        )
                    }
                }
                if (state.whiteBalancePreset == WhiteBalancePreset.MANUAL_TEMP && caps.supportsManualWbColorTemp) {
                    ControlSliderRow(
                        title = "Color Temperature",
                        valueLabel = "${state.whiteBalanceKelvin} K",
                        value = state.whiteBalanceKelvin.toFloat(),
                        valueRange = 2500f..8500f,
                        onValueChange = { k ->
                            onUpdateControls { it.copy(whiteBalanceKelvin = (k / 100f).roundToInt() * 100) }
                        }
                    )
                }
            }

            // Grid Overlay
            Text("Grid Overlay", style = MaterialTheme.typography.titleMedium)
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                GridMode.entries.forEach { mode ->
                    FilterChip(
                        selected = gridMode == mode,
                        onClick = { onGridModeChange(mode) },
                        label = { Text(mode.label) }
                    )
                }
            }

            Spacer(modifier = Modifier.height(6.dp))
        }
    }
}

@Composable
private fun ControlSliderRow(
    title: String,
    valueLabel: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    onValueChange: (Float) -> Unit
) {
    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(title, style = MaterialTheme.typography.labelMedium)
            Text(
                valueLabel,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary
            )
        }
        Slider(
            value = value.coerceIn(valueRange.start, valueRange.endInclusive),
            onValueChange = onValueChange,
            valueRange = valueRange
        )
    }
}

@Composable
private fun LockChip(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    FilterChip(
        selected = checked,
        onClick = { onCheckedChange(!checked) },
        label = { Text(label) }
    )
}

@Composable
private fun DisabledReasonRow(title: String, reason: String) {
    Column {
        Text(title, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(reason, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
