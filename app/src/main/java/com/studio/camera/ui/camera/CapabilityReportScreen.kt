package com.studio.camera.ui.camera

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.studio.camera.camera.CameraLensCapability
import com.studio.camera.camera.DeviceCapabilities
import com.studio.camera.camera.EncoderCapability
import java.io.File

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CapabilityReportScreen(
    capabilities: DeviceCapabilities?,
    onRescan: () -> Unit,
    onBack: () -> Unit
) {
    val context = LocalContext.current

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Device Capability Report") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    IconButton(onClick = onRescan) {
                        Icon(Icons.Default.Refresh, contentDescription = "Rescan")
                    }
                }
            )
        }
    ) { padding ->
        if (capabilities == null) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(20.dp),
                verticalArrangement = Arrangement.Center
            ) {
                Text("Scanning device cameras and encoders...")
            }
            return@Scaffold
        }

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            "${capabilities.manufacturer} ${capabilities.model} (${capabilities.device})",
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            "Android ${capabilities.androidVersion} (API ${capabilities.sdkInt}) • ${capabilities.cameras.size} cameras • ${capabilities.encoders.size} video encoders",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            OutlinedButton(
                                onClick = {
                                    shareExport(
                                        context,
                                        "studio-capabilities.json",
                                        "application/json",
                                        capabilities.toJsonReport()
                                    )
                                }
                            ) {
                                Icon(Icons.Default.Share, contentDescription = null)
                                Text(" Share JSON", modifier = Modifier.padding(start = 6.dp))
                            }
                            OutlinedButton(
                                onClick = {
                                    shareExport(
                                        context,
                                        "studio-capabilities.txt",
                                        "text/plain",
                                        capabilities.toReadableReport()
                                    )
                                }
                            ) {
                                Icon(Icons.Default.Share, contentDescription = null)
                                Text(" Share Text", modifier = Modifier.padding(start = 6.dp))
                            }
                        }
                    }
                }
            }

            item {
                Text("Cameras", style = MaterialTheme.typography.titleLarge)
            }
            items(capabilities.cameras, key = { it.cameraId }) { cam ->
                CameraCapCard(cam)
            }

            item {
                Text("Video Encoders (MediaCodec)", style = MaterialTheme.typography.titleLarge)
            }
            items(capabilities.encoders, key = { "${it.codecName}_${it.mimeType}" }) { enc ->
                EncoderCapCard(enc)
            }
        }
    }
}

@Composable
private fun CameraCapCard(cam: CameraLensCapability) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(cam.lensLabel, style = MaterialTheme.typography.titleMedium)
            Text(
                "Hardware Level: ${cam.hardwareLevel} • Dual Stream: ${if (cam.supportsDualStream) "Yes" else "No"} • Openable: ${cam.canOpen}",
                style = MaterialTheme.typography.labelMedium,
                color = if (cam.canOpen) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
            )
            if (cam.openFailureReason != null) {
                Text("Reason: ${cam.openFailureReason}", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            }
            if (cam.isLogicalMultiCamera) {
                Text("Logical multi-camera -> physical IDs: ${cam.physicalCameraIds.joinToString()}", style = MaterialTheme.typography.bodyMedium)
            }
            Text(
                "CameraX Qualities: ${cam.cameraXQualities.joinToString().ifEmpty { "None" }}",
                style = MaterialTheme.typography.bodyMedium
            )
            Text(
                "Sizes: ${cam.supportedVideoSizes.take(8).joinToString { it.label }}",
                style = MaterialTheme.typography.labelSmall
            )
            Text(
                "FPS Ranges: ${cam.supportedFpsRanges.joinToString { it.label }}",
                style = MaterialTheme.typography.labelSmall
            )
            Text(
                "Stabilization: ${cam.stabilizationModes.joinToString()}",
                style = MaterialTheme.typography.bodyMedium
            )
            Text(
                "Streams: ${cam.maxStreamCombinations.joinToString(" | ")}",
                style = MaterialTheme.typography.bodyMedium
            )
            val mc = cam.manualControls
            Text(
                "Manual: ISO=${mc.isoRange?.let { "${it.min}..${it.max}" } ?: "Auto"}, " +
                    "Shutter=${mc.exposureTimeRangeNs?.let { "${it.min}..${it.max}ns" } ?: "Auto"}, " +
                    "Focus=${if (mc.supportsManualFocus) "Manual" else "AF"}, " +
                    "Zoom=${"%.1f".format(mc.minZoomRatio)}x..${"%.1f".format(mc.maxZoomRatio)}x",
                style = MaterialTheme.typography.labelSmall
            )
        }
    }
}

@Composable
private fun EncoderCapCard(enc: EncoderCapability) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                "${enc.codecLabel} — ${enc.codecName}",
                style = MaterialTheme.typography.titleMedium
            )
            Text(
                "${if (enc.isHardwareAccelerated) "Hardware" else "Software"} • Max ${enc.maxWidth}x${enc.maxHeight} @ ${enc.maxFrameRate}fps • ${enc.minBitrateBps / 1000}kbps..${enc.maxBitrateBps / 1_000_000}Mbps",
                style = MaterialTheme.typography.bodyMedium
            )
        }
    }
}

private fun shareExport(context: Context, fileName: String, mimeType: String, content: String) {
    val exportDir = File(context.cacheDir, "exports").apply { mkdirs() }
    val outFile = File(exportDir, fileName)
    outFile.writeText(content)
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", outFile)
    val shareIntent = Intent(Intent.ACTION_SEND).apply {
        type = mimeType
        putExtra(Intent.EXTRA_STREAM, uri)
        putExtra(Intent.EXTRA_SUBJECT, "Studio Camera Capability Report")
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(shareIntent, "Export Capability Report"))
}
