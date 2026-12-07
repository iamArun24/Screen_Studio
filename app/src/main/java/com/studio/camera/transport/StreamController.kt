package com.studio.camera.transport

import android.content.Context
import android.media.MediaFormat
import android.os.Build
import com.studio.camera.BuildConfig
import com.studio.camera.camera.CameraController
import com.studio.camera.camera.VideoCodec
import com.studio.camera.recording.EncodedVideoFrame
import com.studio.camera.recording.RecordingController
import com.studio.camera.recording.RecordingStorage
import com.studio.camera.storage.SettingsRepository
import com.studio.camera.storage.TransferProgressState
import com.studio.camera.sync.SyncController
import com.studio.camera.util.BatteryMonitor
import com.studio.camera.util.MediaMetadataInspector
import com.studio.camera.util.ThermalMonitor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import java.util.zip.CRC32

data class StreamState(
    val isStreaming: Boolean = false,
    val streamBitrateBps: Int = 3_000_000,
    val targetBitrateBps: Int = 3_000_000,
    val activeCodec: VideoCodec = VideoCodec.H264,
    val adaptiveNotice: String? = null
)

/**
 * Orchestrates live MediaCodec preview streaming, adaptive bitrate control, remote control
 * message handling, periodic DEVICE_STATUS telemetry, and chunked file transfers.
 */
class StreamController(
    private val context: Context,
    private val transportManager: TransportManager,
    private val cameraController: CameraController,
    private val recordingController: RecordingController,
    private val recordingStorage: RecordingStorage,
    private val syncController: SyncController,
    private val settingsRepository: SettingsRepository,
    private val batteryMonitor: BatteryMonitor,
    private val thermalMonitor: ThermalMonitor
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val videoEncoder = com.studio.camera.recording.VideoEncoder()

    private val _streamState = MutableStateFlow(StreamState())
    val streamState: StateFlow<StreamState> = _streamState.asStateFlow()

    private val _transferState = MutableStateFlow<TransferProgressState?>(null)
    val transferState: StateFlow<TransferProgressState?> = _transferState.asStateFlow()

    private var statusJob: Job? = null
    private var abrJob: Job? = null
    private var transferJob: Job? = null
    private var initialized = false

    // The single encoder feeds both the live stream and (in shared-muxer mode) the local recording.
    private val encoderLock = Any()
    @Volatile private var encoderNeededForRecording = false
    @Volatile private var pendingRebindAfterRecording = false

    // Last stream parameters requested by the PC, reused when the stream restarts after a rebind.
    private var requestedStreamFps: Int? = null
    private var requestedStreamCodec: VideoCodec? = null
    private var requestedStreamBitrate: Int? = null

    fun initialize() {
        if (initialized) return
        initialized = true

        transportManager.onConnectedCallback = { kind, sessionId, token ->
            onTransportConnected(kind, sessionId, token)
        }
        transportManager.onDisconnectedCallback = { _ ->
            syncController.detach()
            statusJob?.cancel()
        }

        scope.launch {
            transportManager.incomingControl.collect { msg ->
                handleIncomingMessage(msg)
            }
        }

        scope.launch {
            cameraController.errorEvents.collect { evt ->
                sendError(evt.code, evt.message, evt.recoverable, evt.fallbackApplied)
            }
        }

        recordingController.muxerEncoderRequest = { needed -> onMuxerEncoderRequest(needed) }

        // Apply settings changes that were deferred because a recording was in progress.
        scope.launch {
            recordingController.state.collect { rec ->
                if (!rec.isRecording && pendingRebindAfterRecording) {
                    pendingRebindAfterRecording = false
                    rebindCamera()
                }
            }
        }

        scope.launch {
            recordingController.fileReadyEvents.collect { ready ->
                val conn = transportManager.state.value
                if (conn.status == ConnectionStatus.CONNECTED) {
                    transportManager.sendControl(
                        Protocol.encodeEnvelope(
                            MessageType.FILE_READY,
                            conn.sessionId,
                            conn.pairingToken,
                            ready
                        )
                    )
                }
            }
        }
    }

    /**
     * Starts the live preview stream to the PC. Frame size always follows the actual ImageAnalysis
     * resolution chosen by CameraX, so the encoder never has to pad or crop camera frames.
     */
    fun startLiveStream(
        fpsOverride: Int? = null,
        codecOverride: VideoCodec? = null,
        bitrateOverride: Int? = null
    ): Boolean {
        fpsOverride?.let { requestedStreamFps = it }
        codecOverride?.let { requestedStreamCodec = it }
        bitrateOverride?.let { requestedStreamBitrate = it }

        val runtime = cameraController.runtimeState.value
        if (!runtime.isBound || !runtime.hasAnalysisStream) {
            val why = if (!runtime.isBound) {
                "Camera is not active on the phone. Open Studio Camera and allow camera access."
            } else {
                "This phone fell back to Record-Only mode, which cannot live-stream."
            }
            _streamState.value = _streamState.value.copy(isStreaming = false, adaptiveNotice = why)
            sendError("STREAM_UNAVAILABLE", why, recoverable = true)
            return false
        }

        val settings = cameraController.settings.value
        val fps = requestedStreamFps ?: runtime.effectivePreviewFps
        val codec = requestedStreamCodec ?: settings.codec
        val bitrate = requestedStreamBitrate ?: settings.previewBitrateBps

        val activeCodec = synchronized(encoderLock) {
            if (videoEncoder.isRunning) {
                // Already encoding for a shared-muxer recording: reuse it, just resync the PC decoder.
                sendCodecConfigAndKeyframe()
                videoEncoder.currentCodec
            } else {
                startEncoderLocked(fps, codec, bitrate) ?: return false
            }
        }

        _streamState.value = StreamState(
            isStreaming = true,
            streamBitrateBps = bitrate,
            targetBitrateBps = bitrate,
            activeCodec = activeCodec,
            adaptiveNotice = null
        )
        startAdaptiveBitrateMonitor(bitrate)
        return true
    }

    fun stopLiveStream() {
        abrJob?.cancel()
        _streamState.value = _streamState.value.copy(isStreaming = false)
        synchronized(encoderLock) {
            if (!encoderNeededForRecording) stopEncoderLocked()
        }
    }

    /**
     * Re-binds the camera with the current settings and restarts the encoder if it was running.
     * Re-binding would kill an active recording, so while recording the rebind is deferred until
     * the recording stops.
     */
    suspend fun rebindCamera(): Boolean {
        if (recordingController.state.value.isRecording) {
            pendingRebindAfterRecording = true
            sendError(
                "SETTINGS_DEFERRED",
                "Camera settings will be applied when the current recording stops.",
                recoverable = true
            )
            return false
        }
        val wasStreaming = _streamState.value.isStreaming
        synchronized(encoderLock) { stopEncoderLocked() }
        val ok = cameraController.rebind()
        if (wasStreaming) {
            _streamState.value = _streamState.value.copy(isStreaming = false)
            if (ok) startLiveStream()
        }
        return ok
    }

    /** Fire-and-forget variant of [rebindCamera] for UI callbacks. */
    fun requestRebind() {
        scope.launch { rebindCamera() }
    }

    private fun onMuxerEncoderRequest(needed: Boolean) {
        synchronized(encoderLock) {
            encoderNeededForRecording = needed
            if (needed) {
                if (videoEncoder.isRunning) {
                    val recordBitrate = cameraController.settings.value.effectiveRecordBitrateBps.coerceIn(2_000_000, 16_000_000)
                    if (videoEncoder.currentBitrateBps < recordBitrate) videoEncoder.updateBitrate(recordBitrate)
                    videoEncoder.outputFormat?.let { recordingController.onMuxerVideoFormat(it) }
                    videoEncoder.requestKeyFrame()
                } else {
                    val settings = cameraController.settings.value
                    val bitrate = settings.effectiveRecordBitrateBps.coerceIn(2_000_000, 16_000_000)
                    val started = startEncoderLocked(
                        cameraController.runtimeState.value.effectivePreviewFps,
                        VideoCodec.H264,
                        bitrate
                    )
                    if (started == null) {
                        sendError("RECORDING_ENCODER_FAILED", "Could not start encoder for recording", recoverable = true)
                    }
                }
            } else if (!_streamState.value.isStreaming) {
                stopEncoderLocked()
            }
        }
    }

    private fun startEncoderLocked(fps: Int, codec: VideoCodec, bitrate: Int): VideoCodec? {
        val size = cameraController.runtimeState.value.effectivePreviewSize
        val activeCodec = runCatching {
            videoEncoder.start(
                width = size.width,
                height = size.height,
                fps = fps,
                bitrateBps = bitrate,
                preferredCodec = codec,
                listener = object : com.studio.camera.recording.VideoEncoder.Listener {
                    override fun onOutputFormatChanged(format: MediaFormat) {
                        recordingController.onMuxerVideoFormat(format)
                    }

                    override fun onEncodedFrame(frame: EncodedVideoFrame) {
                        recordingController.onMuxerVideoFrame(frame)
                        if (_streamState.value.isStreaming) {
                            transportManager.sendMediaFrame(
                                frameType = frame.frameType,
                                flags = frame.flags,
                                ptsUs = frame.ptsUs,
                                data = frame.data,
                                rotationDegrees = videoEncoder.rotationDegrees
                            )
                        }
                    }

                    override fun onEncoderError(message: String) {
                        sendError("ENCODER_ERROR", message, recoverable = true)
                    }
                }
            )
        }.getOrElse { err ->
            sendError("ENCODER_START_FAILED", err.message ?: "Failed to start encoder", recoverable = true)
            return null
        }
        cameraController.setFrameListener { image -> videoEncoder.encodeFrame(image) }
        return activeCodec
    }

    private fun stopEncoderLocked() {
        cameraController.setFrameListener(null)
        videoEncoder.stop()
    }

    private fun sendCodecConfigAndKeyframe() {
        if (!videoEncoder.isRunning) return
        videoEncoder.getLatestCodecConfig()?.let { cfg ->
            val fType = if (videoEncoder.currentCodec == VideoCodec.HEVC) {
                Protocol.FRAME_TYPE_HEVC
            } else {
                Protocol.FRAME_TYPE_H264
            }
            transportManager.sendMediaFrame(
                frameType = fType,
                flags = Protocol.FLAG_CODEC_CONFIG,
                ptsUs = android.os.SystemClock.elapsedRealtimeNanos() / 1000L,
                data = cfg,
                rotationDegrees = videoEncoder.rotationDegrees
            )
        }
        videoEncoder.requestKeyFrame()
    }

    fun sendFileToPc(recordingSessionId: String, resumeOffset: Long = 0L, chunkSize: Int = 65_536) {
        val conn = transportManager.state.value
        if (conn.status != ConnectionStatus.CONNECTED) {
            _transferState.value = TransferProgressState(
                transferId = "",
                recordingSessionId = recordingSessionId,
                fileName = "phone-camera-original.mp4",
                bytesSent = 0L,
                totalBytes = 0L,
                bytesPerSecond = 0L,
                active = false,
                error = "Not connected to PC"
            )
            return
        }
        startFileTransfer(
            recordingSessionId = recordingSessionId,
            transferId = UUID.randomUUID().toString().take(12),
            resumeOffsetBytes = resumeOffset,
            chunkSizeBytes = chunkSize
        )
    }

    private fun onTransportConnected(kind: TransportKind, sessionId: String, token: String) {
        val connectedPayload = DeviceConnectedPayload(
            manufacturer = Build.MANUFACTURER.orEmpty(),
            model = Build.MODEL.orEmpty(),
            deviceName = Build.DEVICE.orEmpty(),
            androidVersion = Build.VERSION.RELEASE.orEmpty(),
            sdkInt = Build.VERSION.SDK_INT,
            transportType = kind.name,
            appVersion = BuildConfig.VERSION_NAME
        )
        transportManager.sendControl(
            Protocol.encodeEnvelope(
                MessageType.DEVICE_CONNECTED,
                sessionId,
                token,
                connectedPayload
            )
        )

        syncController.attachSender { ping ->
            val current = transportManager.state.value
            transportManager.sendControl(
                Protocol.encodeEnvelope(
                    MessageType.SYNC_PING,
                    current.sessionId,
                    current.pairingToken,
                    ping
                )
            )
        }

        startDeviceStatusLoop()
        // If we are streaming, force SPS/PPS + IDR so the PC decoder starts cleanly.
        if (_streamState.value.isStreaming) {
            sendCodecConfigAndKeyframe()
        }
    }

    private suspend fun handleIncomingMessage(msg: ControlMessage) {
        val conn = transportManager.state.value
        when (msg.type) {
            MessageType.GET_CAPABILITIES -> {
                val caps = cameraController.capabilities.value
                if (caps == null) {
                    sendError(
                        "CAPABILITIES_NOT_READY",
                        "Camera capabilities are not scanned yet. Open Studio Camera on the phone.",
                        recoverable = true
                    )
                    return
                }
                transportManager.sendControl(
                    Protocol.encodeEnvelope(
                        MessageType.CAPABILITIES,
                        conn.sessionId,
                        conn.pairingToken,
                        caps
                    )
                )
            }

            MessageType.SET_CAMERA_SETTINGS -> {
                val payload = Protocol.decodePayload<SetCameraSettingsPayload>(msg) ?: return
                val needsRebind = cameraController.applyRemoteSettings(payload)
                if (needsRebind) {
                    rebindCamera()
                }
            }

            MessageType.CAMERA_PREVIEW_START -> {
                val payload = Protocol.decodePayload<CameraPreviewStartPayload>(msg)
                val codec = when (payload?.codec?.uppercase()) {
                    "HEVC" -> VideoCodec.HEVC
                    "H264", "H.264" -> VideoCodec.H264
                    else -> null
                }
                val w = payload?.width
                val h = payload?.height
                val current = cameraController.settings.value.previewResolution
                if (w != null && h != null && w > 0 && h > 0 && (w != current.width || h != current.height)) {
                    // A different stream size needs a new ImageAnalysis binding first.
                    cameraController.updateSettings {
                        it.copy(previewResolution = com.studio.camera.camera.VideoSize(w, h))
                    }
                    rebindCamera()
                }
                startLiveStream(
                    fpsOverride = payload?.fps,
                    codecOverride = codec,
                    bitrateOverride = payload?.bitrateBps
                )
            }

            MessageType.CAMERA_PREVIEW_STOP -> {
                stopLiveStream()
            }

            MessageType.START_RECORDING -> {
                val payload = Protocol.decodePayload<StartRecordingPayload>(msg)
                val appPrefs = settingsRepository.settingsFlow.first()
                val started = recordingController.startRecording(
                    storageLocation = appPrefs.storageLocation,
                    includeMicSyncTrack = payload?.includeMicSyncTrack ?: appPrefs.micSyncTrackEnabled,
                    customSessionId = payload?.recordingSessionId
                )
                if (started != null) {
                    transportManager.sendControl(
                        Protocol.encodeEnvelope(
                            MessageType.RECORDING_STARTED,
                            conn.sessionId,
                            conn.pairingToken,
                            started
                        )
                    )
                } else {
                    sendError(
                        "RECORDING_START_FAILED",
                        recordingController.state.value.errorMessage ?: "Could not start recording",
                        recoverable = true
                    )
                }
            }

            MessageType.STOP_RECORDING -> {
                recordingController.stopRecording()
            }

            MessageType.TRANSFER_FILE -> {
                val payload = Protocol.decodePayload<TransferFilePayload>(msg) ?: return
                startFileTransfer(
                    recordingSessionId = payload.recordingSessionId,
                    transferId = payload.transferId ?: UUID.randomUUID().toString().take(12),
                    resumeOffsetBytes = payload.resumeOffsetBytes.coerceAtLeast(0L),
                    chunkSizeBytes = payload.chunkSizeBytes.coerceIn(8_192, Protocol.MAX_FILE_CHUNK_BYTES)
                )
            }

            MessageType.SYNC_PONG -> {
                val pong = Protocol.decodePayload<SyncPongPayload>(msg) ?: return
                syncController.onSyncPong(pong)
            }

            MessageType.HEARTBEAT -> Unit
            else -> Unit
        }
    }

    private fun startFileTransfer(
        recordingSessionId: String,
        transferId: String,
        resumeOffsetBytes: Long,
        chunkSizeBytes: Int
    ) {
        transferJob?.cancel()
        transferJob = scope.launch {
            val conn = transportManager.state.value
            val item = recordingStorage.findSessionById(recordingSessionId)
            val file = item?.let { File(it.videoFilePath) }
            if (item == null || file == null || !file.exists()) {
                val errMsg = "Recording session $recordingSessionId not found."
                _transferState.value = TransferProgressState(
                    transferId = transferId,
                    recordingSessionId = recordingSessionId,
                    fileName = "phone-camera-original.mp4",
                    bytesSent = 0L,
                    totalBytes = 0L,
                    bytesPerSecond = 0L,
                    active = false,
                    error = errMsg
                )
                transportManager.sendControl(
                    Protocol.encodeEnvelope(
                        MessageType.FILE_TRANSFER_COMPLETE,
                        conn.sessionId,
                        conn.pairingToken,
                        FileTransferCompletePayload(
                            transferId = transferId,
                            recordingSessionId = recordingSessionId,
                            fileName = "phone-camera-original.mp4",
                            totalBytes = 0L,
                            sha256 = "",
                            success = false,
                            error = errMsg
                        )
                    )
                )
                return@launch
            }

            val totalBytes = file.length()
            val sha256 = item.metadata.sha256 ?: MediaMetadataInspector.computeSha256(file)
            var offset = resumeOffsetBytes.coerceIn(0L, totalBytes)
            val buffer = ByteArray(chunkSizeBytes)
            val crc = CRC32()
            val startTimeMs = System.currentTimeMillis()

            _transferState.value = TransferProgressState(
                transferId = transferId,
                recordingSessionId = recordingSessionId,
                fileName = file.name,
                bytesSent = offset,
                totalBytes = totalBytes,
                bytesPerSecond = 0L,
                active = true
            )

            var success = false
            var failReason: String? = null
            try {
                RandomAccessFile(file, "r").use { raf ->
                    raf.seek(offset)
                    while (isActive && offset < totalBytes) {
                        val read = raf.read(buffer)
                        if (read <= 0) break
                        crc.reset()
                        crc.update(buffer, 0, read)
                        val chunkCopy = buffer.copyOf(read)
                        val sent = transportManager.sendFileChunkBlocking(
                            transferId = transferId,
                            offsetBytes = offset,
                            totalBytes = totalBytes,
                            crc32 = crc.value.toInt(),
                            data = chunkCopy,
                            length = read
                        )
                        if (!sent) {
                            failReason = "Connection lost during transfer at byte $offset"
                            break
                        }
                        offset += read
                        val elapsedSec = ((System.currentTimeMillis() - startTimeMs) / 1000.0).coerceAtLeast(0.1)
                        val speed = ((offset - resumeOffsetBytes) / elapsedSec).toLong()
                        val progressState = TransferProgressState(
                            transferId = transferId,
                            recordingSessionId = recordingSessionId,
                            fileName = file.name,
                            bytesSent = offset,
                            totalBytes = totalBytes,
                            bytesPerSecond = speed,
                            active = true
                        )
                        _transferState.value = progressState
                        if (offset == totalBytes || (offset / chunkSizeBytes) % 16L == 0L) {
                            transportManager.sendControl(
                                Protocol.encodeEnvelope(
                                    MessageType.FILE_TRANSFER_PROGRESS,
                                    conn.sessionId,
                                    conn.pairingToken,
                                    FileTransferProgressPayload(
                                        transferId = transferId,
                                        recordingSessionId = recordingSessionId,
                                        bytesSent = offset,
                                        totalBytes = totalBytes,
                                        progress = progressState.progress
                                    )
                                )
                            )
                        }
                    }
                }
                if (offset >= totalBytes && failReason == null) {
                    success = true
                }
            } catch (c: kotlinx.coroutines.CancellationException) {
                // Superseded by a newer TRANSFER_FILE: do not report a failure for this transferId.
                throw c
            } catch (t: Throwable) {
                failReason = t.message ?: "File read error"
            }

            _transferState.value = TransferProgressState(
                transferId = transferId,
                recordingSessionId = recordingSessionId,
                fileName = file.name,
                bytesSent = offset,
                totalBytes = totalBytes,
                bytesPerSecond = 0L,
                active = false,
                error = failReason,
                completed = success
            )

            transportManager.sendControl(
                Protocol.encodeEnvelope(
                    MessageType.FILE_TRANSFER_COMPLETE,
                    conn.sessionId,
                    conn.pairingToken,
                    FileTransferCompletePayload(
                        transferId = transferId,
                        recordingSessionId = recordingSessionId,
                        fileName = file.name,
                        totalBytes = totalBytes,
                        sha256 = sha256,
                        success = success,
                        error = failReason
                    )
                )
            )

            if (success) {
                recordingStorage.markTransferred(recordingSessionId)
                val prefs = settingsRepository.settingsFlow.first()
                if (prefs.autoDeleteAfterTransfer) {
                    recordingStorage.deleteSession(recordingSessionId)
                }
            }
        }
    }

    private fun startDeviceStatusLoop() {
        statusJob?.cancel()
        statusJob = scope.launch {
            // Called during the transport handshake, before the state flips to CONNECTED.
            kotlinx.coroutines.withTimeoutOrNull(5_000L) {
                transportManager.state.first { it.status == ConnectionStatus.CONNECTED }
            } ?: return@launch
            while (isActive && transportManager.state.value.status == ConnectionStatus.CONNECTED) {
                val conn = transportManager.state.value
                val bat = batteryMonitor.batteryInfo.value
                thermalMonitor.updateFromBatteryTemperature(bat.temperatureC)
                val therm = thermalMonitor.thermalState.value
                val prefs = settingsRepository.settingsFlow.first()
                val storageStats = recordingStorage.getStorageStats(prefs.storageLocation)
                val runtime = cameraController.runtimeState.value
                val sync = syncController.snapshot()

                val payload = DeviceStatusPayload(
                    batteryPercent = bat.percent,
                    isCharging = bat.isCharging,
                    batteryTempC = bat.temperatureC,
                    thermalStatus = therm.severity.label,
                    thermalSeverity = therm.severity.level,
                    storageFreeBytes = storageStats.freeBytes,
                    storageTotalBytes = storageStats.totalBytes,
                    isPreviewStreaming = _streamState.value.isStreaming,
                    isRecording = recordingController.state.value.isRecording,
                    activeStreamMode = runtime.activeStreamMode.name,
                    activeCameraId = runtime.activeCameraId,
                    streamBitrateBps = _streamState.value.streamBitrateBps,
                    clockOffsetNs = sync.clockOffsetNs,
                    rttMs = sync.bestRttMs,
                    previewWidth = runtime.effectivePreviewSize.width,
                    previewHeight = runtime.effectivePreviewSize.height,
                    previewRotationDegrees = videoEncoder.rotationDegrees
                )
                transportManager.sendControl(
                    Protocol.encodeEnvelope(
                        MessageType.DEVICE_STATUS,
                        conn.sessionId,
                        conn.pairingToken,
                        payload
                    )
                )
                delay(2_000L)
            }
        }
    }

    private fun startAdaptiveBitrateMonitor(targetBitrate: Int) {
        abrJob?.cancel()
        abrJob = scope.launch {
            var currentBitrate = targetBitrate
            var healthyStreak = 0
            while (isActive && _streamState.value.isStreaming) {
                delay(1_500L)
                val tState = transportManager.state.value
                if (tState.status != ConnectionStatus.CONNECTED) continue
                // The same encoder is writing the local recording: never trade its quality for the link.
                if (encoderNeededForRecording) continue

                val congested = tState.sendQueueDepth > 25 || tState.lastWriteLatencyMs > 120L
                if (congested && currentBitrate > 600_000) {
                    healthyStreak = 0
                    currentBitrate = (currentBitrate * 0.72f).toInt().coerceAtLeast(600_000)
                    videoEncoder.updateBitrate(currentBitrate)
                    _streamState.value = _streamState.value.copy(
                        streamBitrateBps = currentBitrate,
                        adaptiveNotice = "Link congested: lowered stream bitrate to ${currentBitrate / 1000} kbps"
                    )
                } else if (!congested && currentBitrate < targetBitrate) {
                    healthyStreak++
                    if (healthyStreak >= 4) {
                        healthyStreak = 0
                        currentBitrate = (currentBitrate * 1.18f).toInt().coerceAtMost(targetBitrate)
                        videoEncoder.updateBitrate(currentBitrate)
                        _streamState.value = _streamState.value.copy(
                            streamBitrateBps = currentBitrate,
                            adaptiveNotice = if (currentBitrate >= targetBitrate) null else _streamState.value.adaptiveNotice
                        )
                    }
                }
            }
        }
    }

    private fun sendError(code: String, message: String, recoverable: Boolean, fallbackApplied: String? = null) {
        val conn = transportManager.state.value
        if (conn.status == ConnectionStatus.CONNECTED) {
            transportManager.sendControl(
                Protocol.encodeEnvelope(
                    MessageType.DEVICE_ERROR,
                    conn.sessionId,
                    conn.pairingToken,
                    DeviceErrorPayload(
                        code = code,
                        message = message,
                        recoverable = recoverable,
                        fallbackApplied = fallbackApplied
                    )
                )
            )
        }
    }
}
