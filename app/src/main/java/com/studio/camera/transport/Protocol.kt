package com.studio.camera.transport

import android.net.Uri
import android.os.SystemClock
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Defines the complete wire protocol shared across USB (adb reverse TCP) and Wi-Fi (local TCP).
 *
 * Wire Multiplexing Framing:
 * Every packet on the TCP socket starts with a 1-byte channel discriminator:
 * - [CHANNEL_CONTROL] (0x01): `[1B channel][4B payloadLength BE][UTF-8 JSON]`
 * - [CHANNEL_MEDIA]   (0x02): `[1B channel][1B frameType][1B flags][1B reserved=0][8B ptsUs BE][4B payloadSize BE][H.264/HEVC Annex-B payload]`
 * - [CHANNEL_FILE]    (0x03): `[1B channel][4B transferIdLen BE][transferId UTF-8][8B offsetBytes BE][8B totalBytes BE][4B crc32 BE][4B chunkSize BE][raw MP4 bytes]`
 */
object Protocol {
    const val DEFAULT_USB_HOST = "127.0.0.1"
    const val DEFAULT_USB_PORT = 8765
    const val PROTOCOL_VERSION = 1

    const val CHANNEL_CONTROL: Byte = 0x01
    const val CHANNEL_MEDIA: Byte = 0x02
    const val CHANNEL_FILE: Byte = 0x03

    const val FRAME_TYPE_H264: Byte = 0x01
    const val FRAME_TYPE_HEVC: Byte = 0x02

    const val FLAG_KEYFRAME: Int = 0x01
    const val FLAG_CODEC_CONFIG: Int = 0x02
    const val FLAG_END_OF_STREAM: Int = 0x04

    const val MAX_CONTROL_PAYLOAD_BYTES = 8 * 1024 * 1024
    const val MAX_MEDIA_FRAME_BYTES = 16 * 1024 * 1024
    const val MAX_FILE_CHUNK_BYTES = 2 * 1024 * 1024

    val json: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        prettyPrint = false
    }

    val prettyJson: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        prettyPrint = true
    }

    inline fun <reified T> encodeEnvelope(
        type: MessageType,
        sessionId: String,
        pairingToken: String,
        payload: T
    ): ControlMessage {
        return ControlMessage(
            type = type,
            sessionId = sessionId,
            pairingToken = pairingToken,
            timestampNs = SystemClock.elapsedRealtimeNanos(),
            payload = json.encodeToJsonElement(payload)
        )
    }

    fun encodeEmptyEnvelope(
        type: MessageType,
        sessionId: String,
        pairingToken: String
    ): ControlMessage {
        return ControlMessage(
            type = type,
            sessionId = sessionId,
            pairingToken = pairingToken,
            timestampNs = SystemClock.elapsedRealtimeNanos(),
            payload = null
        )
    }

    inline fun <reified T> decodePayload(message: ControlMessage): T? {
        val elem = message.payload ?: return null
        return runCatching { json.decodeFromJsonElement<T>(elem) }.getOrNull()
    }

    fun writeControlMessage(out: DataOutputStream, message: ControlMessage) {
        val bytes = json.encodeToString(message).toByteArray(Charsets.UTF_8)
        out.writeByte(CHANNEL_CONTROL.toInt())
        out.writeInt(bytes.size)
        out.write(bytes)
    }

    fun writeMediaFrame(
        out: DataOutputStream,
        frameType: Byte,
        flags: Int,
        ptsUs: Long,
        data: ByteArray,
        offset: Int = 0,
        length: Int = data.size,
        rotationDegrees: Int = 0
    ) {
        val header = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
        header.put(CHANNEL_MEDIA)
        header.put(frameType)
        header.put((flags and 0xFF).toByte())
        // Byte 3: clockwise rotation the PC must apply to display the frame upright, in quarter turns (0..3).
        header.put((((rotationDegrees % 360 + 360) % 360) / 90).toByte())
        header.putLong(ptsUs)
        header.putInt(length)
        out.write(header.array())
        out.write(data, offset, length)
    }

    fun writeFileChunk(
        out: DataOutputStream,
        transferId: String,
        offsetBytes: Long,
        totalBytes: Long,
        crc32: Int,
        data: ByteArray,
        length: Int
    ) {
        val idBytes = transferId.toByteArray(Charsets.UTF_8)
        out.writeByte(CHANNEL_FILE.toInt())
        out.writeInt(idBytes.size)
        out.write(idBytes)
        out.writeLong(offsetBytes)
        out.writeLong(totalBytes)
        out.writeInt(crc32)
        out.writeInt(length)
        out.write(data, 0, length)
    }

    fun readPacket(input: DataInputStream): IncomingPacket {
        val channel = input.readByte()
        return when (channel) {
            CHANNEL_CONTROL -> {
                val len = input.readInt()
                if (len <= 0 || len > MAX_CONTROL_PAYLOAD_BYTES) {
                    throw IllegalStateException("Invalid control payload size: $len")
                }
                val buf = ByteArray(len)
                input.readFully(buf)
                // A malformed or unknown message must not tear down the whole session.
                val msg = runCatching {
                    json.decodeFromString<ControlMessage>(buf.toString(Charsets.UTF_8))
                }.getOrNull()
                if (msg != null) IncomingPacket.Control(msg) else IncomingPacket.Ignored
            }

            CHANNEL_MEDIA -> {
                val frameType = input.readByte()
                val flags = input.readUnsignedByte()
                input.readByte() // reserved
                val ptsUs = input.readLong()
                val payloadSize = input.readInt()
                if (payloadSize < 0 || payloadSize > MAX_MEDIA_FRAME_BYTES) {
                    throw IllegalStateException("Invalid media frame size: $payloadSize")
                }
                val payload = ByteArray(payloadSize)
                input.readFully(payload)
                IncomingPacket.Media(frameType, flags, ptsUs, payload)
            }

            CHANNEL_FILE -> {
                val idLen = input.readInt()
                if (idLen <= 0 || idLen > 256) {
                    throw IllegalStateException("Invalid transferId length: $idLen")
                }
                val idBytes = ByteArray(idLen)
                input.readFully(idBytes)
                val offsetBytes = input.readLong()
                val totalBytes = input.readLong()
                val crc32 = input.readInt()
                val chunkSize = input.readInt()
                if (chunkSize < 0 || chunkSize > MAX_FILE_CHUNK_BYTES) {
                    throw IllegalStateException("Invalid file chunk size: $chunkSize")
                }
                val data = ByteArray(chunkSize)
                input.readFully(data)
                IncomingPacket.FileChunk(
                    transferId = idBytes.toString(Charsets.UTF_8),
                    offsetBytes = offsetBytes,
                    totalBytes = totalBytes,
                    crc32 = crc32,
                    data = data
                )
            }

            else -> throw EOFException("Unknown wire channel byte: $channel")
        }
    }

    fun parseQrPairing(raw: String): QrPairingPayload? {
        val trimmed = raw.trim()
        if (trimmed.startsWith("{")) {
            return runCatching { json.decodeFromString<QrPairingPayload>(trimmed) }.getOrNull()
        }
        if (trimmed.startsWith("studiocamera://", ignoreCase = true)) {
            return runCatching {
                val uri = Uri.parse(trimmed)
                val host = uri.getQueryParameter("host") ?: return@runCatching null
                val port = uri.getQueryParameter("port")?.toIntOrNull() ?: DEFAULT_USB_PORT
                val token = uri.getQueryParameter("token") ?: ""
                val sessionId = uri.getQueryParameter("sessionId") ?: ""
                QrPairingPayload(host = host, port = port, pairingToken = token, sessionId = sessionId)
            }.getOrNull()
        }
        return null
    }
}

sealed class IncomingPacket {
    data object Ignored : IncomingPacket()
    data class Control(val message: ControlMessage) : IncomingPacket()
    data class Media(val frameType: Byte, val flags: Int, val ptsUs: Long, val data: ByteArray) : IncomingPacket()
    data class FileChunk(
        val transferId: String,
        val offsetBytes: Long,
        val totalBytes: Long,
        val crc32: Int,
        val data: ByteArray
    ) : IncomingPacket()
}

@Serializable
enum class MessageType {
    DEVICE_CONNECTED,
    GET_CAPABILITIES,
    CAPABILITIES,
    SET_CAMERA_SETTINGS,
    CAMERA_PREVIEW_START,
    CAMERA_PREVIEW_STOP,
    START_RECORDING,
    RECORDING_STARTED,
    STOP_RECORDING,
    FILE_READY,
    TRANSFER_FILE,
    FILE_TRANSFER_PROGRESS,
    FILE_TRANSFER_COMPLETE,
    DEVICE_STATUS,
    DEVICE_ERROR,
    HEARTBEAT,
    SYNC_PING,
    SYNC_PONG
}

@Serializable
data class ControlMessage(
    val type: MessageType,
    val sessionId: String,
    val pairingToken: String,
    val timestampNs: Long,
    val payload: JsonElement? = null
)

@Serializable
data class QrPairingPayload(
    val host: String,
    @SerialName("port") val port: Int = Protocol.DEFAULT_USB_PORT,
    @SerialName("token") val pairingToken: String = "",
    val sessionId: String = ""
)

@Serializable
data class DeviceConnectedPayload(
    val protocolVersion: Int = Protocol.PROTOCOL_VERSION,
    val manufacturer: String,
    val model: String,
    val deviceName: String,
    val androidVersion: String,
    val sdkInt: Int,
    val transportType: String,
    val appVersion: String
)

@Serializable
data class SetCameraSettingsPayload(
    val cameraId: String? = null,
    val facing: String? = null,
    val width: Int? = null,
    val height: Int? = null,
    val fps: Int? = null,
    val codec: String? = null,
    val bitrateBps: Int? = null,
    val previewWidth: Int? = null,
    val previewHeight: Int? = null,
    val previewFps: Int? = null,
    val orientationMode: String? = null,
    val stabilizationEnabled: Boolean? = null,
    val autoBest: Boolean? = null,
    val zoomRatio: Float? = null,
    val exposureCompensationIndex: Int? = null,
    val aeLock: Boolean? = null,
    val afLock: Boolean? = null,
    val manualFocusDistance: Float? = null,
    val iso: Int? = null,
    val shutterSpeedNs: Long? = null,
    val whiteBalanceMode: String? = null,
    val whiteBalanceKelvin: Int? = null,
    val gridMode: String? = null
)

@Serializable
data class CameraPreviewStartPayload(
    val width: Int? = null,
    val height: Int? = null,
    val fps: Int? = null,
    val codec: String? = null,
    val bitrateBps: Int? = null
)

@Serializable
data class StartRecordingPayload(
    val recordingSessionId: String? = null,
    val includeMicSyncTrack: Boolean? = null
)

@Serializable
data class RecordingStartedPayload(
    val recordingSessionId: String,
    val cameraId: String,
    val width: Int,
    val height: Int,
    val fps: Int,
    val codec: String,
    val bitrateBps: Int,
    val streamMode: String,
    val startMonotonicNs: Long,
    val startWallClockMs: Long,
    val clockOffsetNs: Long,
    val rttMs: Double
)

@Serializable
data class FileReadyPayload(
    val recordingSessionId: String,
    val fileName: String,
    val relativePath: String,
    val fileSizeBytes: Long,
    val durationMs: Long,
    val requestedWidth: Int,
    val requestedHeight: Int,
    val requestedFps: Int,
    val actualWidth: Int,
    val actualHeight: Int,
    val actualFps: Double,
    val codec: String,
    val bitrateBps: Int,
    val sha256: String? = null,
    val clockOffsetNs: Long,
    val rttMs: Double
)

@Serializable
data class TransferFilePayload(
    val recordingSessionId: String,
    val transferId: String? = null,
    val resumeOffsetBytes: Long = 0L,
    val chunkSizeBytes: Int = 65536
)

@Serializable
data class FileTransferProgressPayload(
    val transferId: String,
    val recordingSessionId: String,
    val bytesSent: Long,
    val totalBytes: Long,
    val progress: Float
)

@Serializable
data class FileTransferCompletePayload(
    val transferId: String,
    val recordingSessionId: String,
    val fileName: String,
    val totalBytes: Long,
    val sha256: String,
    val success: Boolean,
    val error: String? = null
)

@Serializable
data class DeviceStatusPayload(
    val batteryPercent: Int,
    val isCharging: Boolean,
    val batteryTempC: Float,
    val thermalStatus: String,
    val thermalSeverity: Int,
    val storageFreeBytes: Long,
    val storageTotalBytes: Long,
    val isPreviewStreaming: Boolean,
    val isRecording: Boolean,
    val activeStreamMode: String,
    val activeCameraId: String?,
    val streamBitrateBps: Int,
    val clockOffsetNs: Long,
    val rttMs: Double,
    val previewWidth: Int = 0,
    val previewHeight: Int = 0,
    val previewRotationDegrees: Int = 0
)

@Serializable
data class DeviceErrorPayload(
    val code: String,
    val message: String,
    val recoverable: Boolean = true,
    val fallbackApplied: String? = null
)

@Serializable
data class HeartbeatPayload(
    val uptimeMs: Long,
    val sequence: Long
)

@Serializable
data class SyncPingPayload(
    val pingId: String,
    val clientSendMonoNs: Long
)

@Serializable
data class SyncPongPayload(
    val pingId: String,
    val clientSendMonoNs: Long,
    val serverReceiveNs: Long,
    val serverSendNs: Long
)
