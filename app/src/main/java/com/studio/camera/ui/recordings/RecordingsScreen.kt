package com.studio.camera.ui.recordings

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import com.studio.camera.storage.RecordingItem
import com.studio.camera.ui.theme.StudioAmber
import com.studio.camera.ui.theme.StudioEmerald
import kotlin.math.roundToInt

@Composable
fun RecordingsScreen(
    viewModel: RecordingsViewModel
) {
    val state by viewModel.uiState.collectAsState()
    var query by rememberSaveable { mutableStateOf("") }
    val matchingItems = remember(state.items, query) {
        state.items.filter { it.metadata.sessionId.contains(query.trim(), ignoreCase = true) }
    }
    var playingItem by remember { mutableStateOf<RecordingItem?>(null) }
    var deleteCandidate by remember { mutableStateOf<RecordingItem?>(null) }

    LaunchedEffect(Unit) {
        viewModel.refresh()
    }

    playingItem?.let { item ->
        VideoPlayerDialog(item = item, onDismiss = { playingItem = null })
    }

    deleteCandidate?.let { item ->
        AlertDialog(
            onDismissRequest = { deleteCandidate = null },
            title = { Text("Delete Recording?") },
            text = { Text("Delete ${item.metadata.sessionId} (${formatSize(item.sizeBytes)}) permanently?") },
            confirmButton = {
                Button(onClick = {
                    viewModel.deleteSession(item.metadata.sessionId)
                    deleteCandidate = null
                }) {
                    Text("Delete")
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteCandidate = null }) {
                    Text("Cancel")
                }
            }
        )
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Recordings", style = MaterialTheme.typography.headlineSmall)
                IconButton(onClick = viewModel::refresh) {
                    Icon(Icons.Default.Refresh, contentDescription = "Refresh")
                }
            }
        }

        // Storage Summary Card
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text("Storage Usage", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Recordings: ${formatSize(state.storageStats.recordingsUsedBytes)} • Free: ${formatSize(state.storageStats.freeBytes)}",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    val total = state.storageStats.totalBytes.coerceAtLeast(1L)
                    val usedRatio = ((total - state.storageStats.freeBytes).toDouble() / total.toDouble()).toFloat().coerceIn(0f, 1f)
                    LinearProgressIndicator(
                        progress = { usedRatio },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }

        // Active File Transfer Progress
        state.transfer?.let { transfer ->
            if (transfer.active || transfer.error != null || transfer.completed) {
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = when {
                                    transfer.active -> "Sending ${transfer.recordingSessionId} (${(transfer.progress * 100).roundToInt()}%)"
                                    transfer.completed -> "Transfer complete: ${transfer.recordingSessionId}"
                                    else -> "Transfer error: ${transfer.error}"
                                },
                                style = MaterialTheme.typography.titleMedium
                            )
                            if (transfer.active) {
                                LinearProgressIndicator(
                                    progress = { transfer.progress },
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Text(
                                    "${formatSize(transfer.bytesSent)} / ${formatSize(transfer.totalBytes)} • ${formatSize(transfer.bytesPerSecond)}/s",
                                    style = MaterialTheme.typography.labelSmall
                                )
                            }
                        }
                    }
                }
            }
        }

        // Automatic Cleanup Suggestions
        items(state.suggestions, key = { it.title }) { suggestion ->
            Card(
                colors = CardDefaults.cardColors(containerColor = StudioAmber.copy(alpha = 0.14f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(suggestion.title, style = MaterialTheme.typography.titleMedium)
                        Text(
                            "${suggestion.description} (Frees ${formatSize(suggestion.reclaimableBytes)})",
                            style = MaterialTheme.typography.bodyMedium
                        )
                    }
                    OutlinedButton(onClick = { viewModel.applyCleanupSuggestion(suggestion) }) {
                        Text("Clean")
                    }
                }
            }
        }

        if (state.items.isNotEmpty() || query.isNotEmpty()) {
            item {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text("Search by session ID") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }
        if (matchingItems.isEmpty() && query.isNotBlank()) {
            item { Text("No matching sessions", style = MaterialTheme.typography.bodyLarge) }
        } else if (state.items.isEmpty()) {
            item {
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text("No recordings yet", style = MaterialTheme.typography.titleMedium)
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            "Captured original-quality MP4 sessions and session.json metadata will appear here.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        } else {
            items(matchingItems, key = { it.metadata.sessionId }) { item ->
                RecordingRowCard(
                    item = item,
                    thumbnail = state.thumbnails[item.metadata.sessionId],
                    canSendToPc = state.isConnectedToPc && item.exists,
                    onPlay = { playingItem = item },
                    onShare = { viewModel.shareRecording(item) },
                    onSendToPc = { viewModel.sendToPc(item.metadata.sessionId) },
                    onDelete = { deleteCandidate = item }
                )
            }
        }
    }
}

@Composable
private fun RecordingRowCard(
    item: RecordingItem,
    thumbnail: android.graphics.Bitmap?,
    canSendToPc: Boolean,
    onPlay: () -> Unit,
    onShare: () -> Unit,
    onSendToPc: () -> Unit,
    onDelete: () -> Unit
) {
    val m = item.metadata
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(width = 96.dp, height = 64.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                    contentAlignment = Alignment.Center
                ) {
                    if (thumbnail != null) {
                        Image(
                            bitmap = thumbnail.asImageBitmap(),
                            contentDescription = "Thumbnail",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize()
                        )
                    } else {
                        Icon(Icons.Default.Videocam, contentDescription = null)
                    }
                }

                Column(modifier = Modifier.weight(1f)) {
                    Text(m.sessionId, style = MaterialTheme.typography.titleMedium)
                    Text(
                        "${formatSize(item.sizeBytes)} • ${formatDuration(m.durationMs)} • ${m.codec}",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    Text(
                        "Requested: ${m.requestedWidth}x${m.requestedHeight}@${m.requestedFps} -> Actual: ${m.actualWidth}x${m.actualHeight}@${"%.1f".format(m.actualFps)}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                    if (m.transferredToPc) {
                        Text(
                            "Transferred to PC",
                            style = MaterialTheme.typography.labelSmall,
                            color = StudioEmerald
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row {
                    IconButton(onClick = onPlay, enabled = item.exists) {
                        Icon(Icons.Default.PlayArrow, contentDescription = "Play")
                    }
                    IconButton(onClick = onShare, enabled = item.exists) {
                        Icon(Icons.Default.Share, contentDescription = "Share")
                    }
                    IconButton(onClick = onDelete) {
                        Icon(Icons.Default.Delete, contentDescription = "Delete")
                    }
                }
                OutlinedButton(onClick = onSendToPc, enabled = canSendToPc) {
                    Icon(Icons.Default.CloudUpload, contentDescription = null, modifier = Modifier.size(16.dp))
                    Text(" Send to PC", modifier = Modifier.padding(start = 6.dp))
                }
            }
        }
    }
}

private fun formatSize(bytes: Long): String {
    if (bytes <= 0L) return "0 MB"
    val gb = bytes / (1024.0 * 1024.0 * 1024.0)
    if (gb >= 1.0) return "%.2f GB".format(gb)
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1.0) "%.1f MB".format(mb) else "${bytes / 1024L} KB"
}

private fun formatDuration(ms: Long): String {
    val sec = (ms / 1000L).coerceAtLeast(0L)
    return "%02d:%02d".format(sec / 60L, sec % 60L)
}
