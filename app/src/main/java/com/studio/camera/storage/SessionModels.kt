package com.studio.camera.storage

import kotlinx.serialization.Serializable

@Serializable
data class SessionMetadata(
    val sessionId: String,
    val recordingDirectory: String,
    val videoFileName: String = "phone-camera-original.mp4",
    val wallClockStartMs: Long,
    val wallClockEndMs: Long = 0L,
    val monotonicStartNs: Long,
    val monotonicEndNs: Long = 0L,
    val cameraId: String,
    val lensLabel: String,
    val requestedWidth: Int,
    val requestedHeight: Int,
    val requestedFps: Int,
    val actualWidth: Int = 0,
    val actualHeight: Int = 0,
    val actualFps: Double = 0.0,
    val durationMs: Long = 0L,
    val codec: String,
    val actualCodec: String = "",
    val bitrateBps: Int,
    val fileSizeBytes: Long = 0L,
    val sha256: String? = null,
    val deviceManufacturer: String,
    val deviceModel: String,
    val androidVersion: String,
    val sdkInt: Int,
    val clockOffsetNs: Long = 0L,
    val rttMs: Double = 0.0,
    val micSyncTrackIncluded: Boolean = false,
    val streamModeUsed: String = "DUAL_STREAM",
    val transferredToPc: Boolean = false
)

data class RecordingItem(
    val metadata: SessionMetadata,
    val sessionDirPath: String,
    val videoFilePath: String,
    val exists: Boolean,
    val sizeBytes: Long
)

data class CleanupSuggestion(
    val title: String,
    val description: String,
    val reclaimableBytes: Long,
    val targetSessionIds: List<String>
)

data class TransferProgressState(
    val transferId: String,
    val recordingSessionId: String,
    val fileName: String,
    val bytesSent: Long,
    val totalBytes: Long,
    val bytesPerSecond: Long,
    val active: Boolean,
    val error: String? = null,
    val completed: Boolean = false
) {
    val progress: Float
        get() = if (totalBytes > 0L) (bytesSent.toDouble() / totalBytes.toDouble()).toFloat().coerceIn(0f, 1f) else 0f
}
