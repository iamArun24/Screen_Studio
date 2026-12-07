package com.studio.camera.recording

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import androidx.camera.video.FileOutputOptions
import androidx.camera.video.Recording
import androidx.camera.video.VideoRecordEvent
import androidx.core.content.ContextCompat
import com.studio.camera.camera.CameraController
import com.studio.camera.camera.StreamMode
import com.studio.camera.storage.SessionMetadata
import com.studio.camera.storage.StorageLocation
import com.studio.camera.sync.SyncController
import com.studio.camera.transport.FileReadyPayload
import com.studio.camera.transport.RecordingStartedPayload
import com.studio.camera.util.MediaMetadataInspector
import com.studio.camera.util.PermissionHelper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

data class RecordingState(
    val isRecording: Boolean = false,
    val activeSessionId: String? = null,
    val elapsedMs: Long = 0L,
    val lastCompletedSession: SessionMetadata? = null,
    val statusMessage: String? = null,
    val errorMessage: String? = null
)

/**
 * Owns local original-quality video recording independently of network transport state so a
 * USB/Wi-Fi drop never loses an active local recording.
 *
 * Uses CameraX [Recording] in Dual-Stream and Record-Only modes, and falls back to [MediaMuxer]
 * fed by the shared [VideoEncoder] when a device only permits a 2-surface camera session.
 */
class RecordingController(
    private val context: Context,
    private val cameraController: CameraController,
    private val storage: RecordingStorage,
    private val syncController: SyncController
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var activeCameraXRecording: Recording? = null
    private var recordingFinalizeDeferred: CompletableDeferred<Unit>? = null

    // Fallback MediaMuxer state
    private val muxerLock = Any()
    private var mediaMuxer: MediaMuxer? = null
    private var muxerVideoTrackIndex: Int = -1
    private var muxerAudioTrackIndex: Int = -1
    private var muxerStarted: Boolean = false
    private var muxerGotKeyframe: Boolean = false
    private val useMuxerFallback = AtomicBoolean(false)

    // Optional AAC sync audio track for MediaMuxer fallback mode
    private var audioRecord: AudioRecord? = null
    private var audioCodec: MediaCodec? = null
    private var audioThread: Thread? = null
    private val audioRunning = AtomicBoolean(false)

    private var activeMetadata: SessionMetadata? = null
    private var activeSessionDir: File? = null
    private var activeVideoFile: File? = null

    private val _state = MutableStateFlow(RecordingState())
    val state: StateFlow<RecordingState> = _state.asStateFlow()

    private val _fileReadyEvents = MutableSharedFlow<FileReadyPayload>(extraBufferCapacity = 4)
    val fileReadyEvents: SharedFlow<FileReadyPayload> = _fileReadyEvents.asSharedFlow()

    /**
     * Invoked with `true` when a shared-muxer recording starts (the stream encoder must be running
     * to produce frames even if live streaming is off) and with `false` once it has finished.
     * Wired up by StreamController, which owns the encoder.
     */
    var muxerEncoderRequest: ((Boolean) -> Unit)? = null

    @SuppressLint("MissingPermission")
    fun startRecording(
        storageLocation: StorageLocation,
        includeMicSyncTrack: Boolean,
        customSessionId: String? = null
    ): RecordingStartedPayload? {
        if (_state.value.isRecording) return null

        val stats = storage.getStorageStats(storageLocation)
        if (stats.isCriticalStorage) {
            _state.value = _state.value.copy(
                errorMessage = "Critically low storage (${stats.freeBytes / (1024 * 1024)} MB free). Cannot start local recording."
            )
            return null
        }

        val runtime = cameraController.runtimeState.value
        val settings = cameraController.settings.value
        val lens = cameraController.currentLensCapabilities()

        val (autoId, sessionDir) = storage.allocateSessionFolder(storageLocation)
        val sessionId = customSessionId?.takeIf { it.isNotBlank() } ?: autoId
        val videoFile = File(sessionDir, "phone-camera-original.mp4")

        val monoStartNs = SystemClock.elapsedRealtimeNanos()
        val wallStartMs = System.currentTimeMillis()
        val syncSnapshot = syncController.snapshot()

        val micEnabled = includeMicSyncTrack && PermissionHelper.hasMicrophonePermission(context)

        val meta = SessionMetadata(
            sessionId = sessionId,
            recordingDirectory = sessionDir.absolutePath,
            wallClockStartMs = wallStartMs,
            monotonicStartNs = monoStartNs,
            cameraId = runtime.activeCameraId ?: lens?.cameraId ?: "unknown",
            lensLabel = lens?.lensLabel ?: "Camera",
            requestedWidth = runtime.effectiveRecordSize.width,
            requestedHeight = runtime.effectiveRecordSize.height,
            requestedFps = runtime.effectiveRecordFps,
            codec = runtime.effectiveCodec.label,
            bitrateBps = settings.effectiveRecordBitrateBps,
            deviceManufacturer = Build.MANUFACTURER.orEmpty(),
            deviceModel = Build.MODEL.orEmpty(),
            androidVersion = Build.VERSION.RELEASE.orEmpty(),
            sdkInt = Build.VERSION.SDK_INT,
            clockOffsetNs = syncSnapshot.clockOffsetNs,
            rttMs = syncSnapshot.bestRttMs,
            micSyncTrackIncluded = micEnabled,
            streamModeUsed = runtime.activeStreamMode.name
        )

        activeMetadata = meta
        activeSessionDir = sessionDir
        activeVideoFile = videoFile
        storage.writeSessionMetadata(sessionDir, meta)

        val videoCapture = cameraController.getActiveVideoCapture()
        if (videoCapture != null &&
            (runtime.activeStreamMode == StreamMode.DUAL_STREAM ||
                runtime.activeStreamMode == StreamMode.SINGLE_STREAM_RECORD_ONLY)
        ) {
            useMuxerFallback.set(false)
            val deferred = CompletableDeferred<Unit>()
            recordingFinalizeDeferred = deferred

            val outputOptions = FileOutputOptions.Builder(videoFile).build()
            var pending = videoCapture.output.prepareRecording(context, outputOptions)
            if (micEnabled) {
                pending = pending.withAudioEnabled()
            }
            activeCameraXRecording = pending.start(ContextCompat.getMainExecutor(context)) { event ->
                when (event) {
                    is VideoRecordEvent.Status -> {
                        val elapsed = event.recordingStats.recordedDurationNanos / 1_000_000L
                        _state.value = _state.value.copy(elapsedMs = elapsed)
                    }

                    is VideoRecordEvent.Finalize -> {
                        if (event.hasError()) {
                            _state.value = _state.value.copy(
                                errorMessage = "Recording ended with error (${event.error}): ${event.cause?.message ?: "unknown"}"
                            )
                        }
                        deferred.complete(Unit)
                    }
                }
            }
        } else {
            // Shared MediaMuxer mode (Preview + ImageAnalysis -> VideoEncoder -> Stream + MediaMuxer)
            useMuxerFallback.set(true)
            synchronized(muxerLock) {
                mediaMuxer = MediaMuxer(videoFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                muxerVideoTrackIndex = -1
                muxerAudioTrackIndex = -1
                muxerStarted = false
                muxerGotKeyframe = false
            }
            if (micEnabled && !startMuxerAudioTrack()) {
                // Mic unavailable: record video-only instead of waiting forever for an audio track.
                activeMetadata = activeMetadata?.copy(micSyncTrackIncluded = false)
                activeMetadata?.let { storage.writeSessionMetadata(sessionDir, it) }
            }
        }

        _state.value = _state.value.copy(
            isRecording = true,
            activeSessionId = sessionId,
            elapsedMs = 0L,
            statusMessage = "Recording locally to ${sessionDir.name}",
            errorMessage = null
        )
        // Only now ask for encoder output, so the requested keyframe is not dropped.
        if (useMuxerFallback.get()) muxerEncoderRequest?.invoke(true)

        return RecordingStartedPayload(
            recordingSessionId = sessionId,
            cameraId = meta.cameraId,
            width = meta.requestedWidth,
            height = meta.requestedHeight,
            fps = meta.requestedFps,
            codec = meta.codec,
            bitrateBps = meta.bitrateBps,
            streamMode = runtime.activeStreamMode.name,
            startMonotonicNs = monoStartNs,
            startWallClockMs = wallStartMs,
            clockOffsetNs = syncSnapshot.clockOffsetNs,
            rttMs = syncSnapshot.bestRttMs
        )
    }

    fun onMuxerVideoFormat(format: MediaFormat) {
        if (!useMuxerFallback.get()) return
        synchronized(muxerLock) {
            val muxer = mediaMuxer ?: return
            if (muxerVideoTrackIndex < 0) {
                muxerVideoTrackIndex = muxer.addTrack(format)
                maybeStartMuxerLocked()
            }
        }
    }

    fun onMuxerVideoFrame(frame: EncodedVideoFrame) {
        if (!useMuxerFallback.get() || !_state.value.isRecording) return
        if ((frame.flags and com.studio.camera.transport.Protocol.FLAG_CODEC_CONFIG) != 0) return
        synchronized(muxerLock) {
            val muxer = mediaMuxer ?: return
            if (!muxerStarted || muxerVideoTrackIndex < 0) return
            // An MP4 must begin on a sync frame; drop P-frames until the first keyframe arrives.
            if (!muxerGotKeyframe) {
                if ((frame.flags and com.studio.camera.transport.Protocol.FLAG_KEYFRAME) == 0) return
                muxerGotKeyframe = true
            }
            val buf = java.nio.ByteBuffer.wrap(frame.data)
            runCatching { muxer.writeSampleData(muxerVideoTrackIndex, buf, frame.bufferInfo) }
            val startNs = activeMetadata?.monotonicStartNs ?: SystemClock.elapsedRealtimeNanos()
            val elapsed = ((SystemClock.elapsedRealtimeNanos() - startNs) / 1_000_000L).coerceAtLeast(0L)
            _state.value = _state.value.copy(elapsedMs = elapsed)
        }
    }

    private val stopping = AtomicBoolean(false)

    fun stopRecording() {
        if (!_state.value.isRecording) return
        // PC STOP_RECORDING and a UI tap can race; only one stop may run (one FILE_READY).
        if (!stopping.compareAndSet(false, true)) return
        val sessionDir = activeSessionDir
        val videoFile = activeVideoFile
        val baseMeta = activeMetadata

        scope.launch {
            if (useMuxerFallback.get()) {
                stopMuxerAudioTrack()
                synchronized(muxerLock) {
                    if (muxerStarted) {
                        runCatching { mediaMuxer?.stop() }
                    }
                    runCatching { mediaMuxer?.release() }
                    mediaMuxer = null
                    muxerStarted = false
                    muxerVideoTrackIndex = -1
                    muxerAudioTrackIndex = -1
                    muxerGotKeyframe = false
                }
                useMuxerFallback.set(false)
                muxerEncoderRequest?.invoke(false)
            } else {
                val rec = activeCameraXRecording
                val deferred = recordingFinalizeDeferred
                activeCameraXRecording = null
                runCatching { rec?.stop() }
                runCatching { deferred?.await() }
                recordingFinalizeDeferred = null
            }

            val monoEndNs = SystemClock.elapsedRealtimeNanos()
            val wallEndMs = System.currentTimeMillis()
            val syncSnapshot = syncController.snapshot()

            if (sessionDir != null && videoFile != null && baseMeta != null) {
                val inspected = MediaMetadataInspector.inspect(videoFile)
                val sha256 = if (videoFile.exists() && videoFile.length() > 0L) {
                    runCatching { MediaMetadataInspector.computeSha256(videoFile) }.getOrNull()
                } else null

                val finalized = baseMeta.copy(
                    wallClockEndMs = wallEndMs,
                    monotonicEndNs = monoEndNs,
                    actualWidth = inspected.width,
                    actualHeight = inspected.height,
                    actualFps = inspected.fps,
                    durationMs = if (inspected.durationMs > 0L) inspected.durationMs else ((monoEndNs - baseMeta.monotonicStartNs) / 1_000_000L),
                    actualCodec = inspected.codecMime,
                    fileSizeBytes = inspected.fileSizeBytes,
                    sha256 = sha256,
                    clockOffsetNs = syncSnapshot.clockOffsetNs,
                    rttMs = syncSnapshot.bestRttMs
                )
                storage.writeSessionMetadata(sessionDir, finalized)

                _state.value = RecordingState(
                    isRecording = false,
                    activeSessionId = null,
                    elapsedMs = finalized.durationMs,
                    lastCompletedSession = finalized,
                    statusMessage = "Saved ${videoFile.name} (${finalized.actualWidth}x${finalized.actualHeight} @ ${"%.1f".format(finalized.actualFps)}fps)",
                    errorMessage = null
                )

                _fileReadyEvents.tryEmit(
                    FileReadyPayload(
                        recordingSessionId = finalized.sessionId,
                        fileName = finalized.videoFileName,
                        relativePath = "Studio/${sessionDir.name}/${finalized.videoFileName}",
                        fileSizeBytes = finalized.fileSizeBytes,
                        durationMs = finalized.durationMs,
                        requestedWidth = finalized.requestedWidth,
                        requestedHeight = finalized.requestedHeight,
                        requestedFps = finalized.requestedFps,
                        actualWidth = finalized.actualWidth,
                        actualHeight = finalized.actualHeight,
                        actualFps = finalized.actualFps,
                        codec = finalized.codec,
                        bitrateBps = finalized.bitrateBps,
                        sha256 = finalized.sha256,
                        clockOffsetNs = finalized.clockOffsetNs,
                        rttMs = finalized.rttMs
                    )
                )
            } else {
                _state.value = _state.value.copy(isRecording = false, activeSessionId = null)
            }

            activeMetadata = null
            activeSessionDir = null
            activeVideoFile = null
            stopping.set(false)
        }
    }

    private fun maybeStartMuxerLocked() {
        val muxer = mediaMuxer ?: return
        if (muxerStarted) return
        val needAudio = activeMetadata?.micSyncTrackIncluded == true
        val videoReady = muxerVideoTrackIndex >= 0
        val audioReady = !needAudio || muxerAudioTrackIndex >= 0
        if (videoReady && audioReady) {
            muxer.start()
            muxerStarted = true
        }
    }

    @SuppressLint("MissingPermission")
    private fun startMuxerAudioTrack(): Boolean {
        val sampleRate = 48_000
        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4096)

        val rec = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.CAMCORDER,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
        }.getOrNull() ?: return false

        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            return false
        }

        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 96_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, minBuf * 2)
        }
        val enc = runCatching {
            MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }
        }.getOrNull()
        if (enc == null) {
            rec.release()
            return false
        }

        audioRecord = rec
        audioCodec = enc
        audioRunning.set(true)
        rec.startRecording()

        audioThread = Thread({
            val pcmBuf = ByteArray(2048)
            val info = MediaCodec.BufferInfo()
            while (audioRunning.get()) {
                val read = rec.read(pcmBuf, 0, pcmBuf.size)
                if (read > 0) {
                    val inIdx = enc.dequeueInputBuffer(5_000L)
                    if (inIdx >= 0) {
                        val inBuf = enc.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            inBuf.clear()
                            inBuf.put(pcmBuf, 0, read)
                            enc.queueInputBuffer(inIdx, 0, read, SystemClock.elapsedRealtimeNanos() / 1000L, 0)
                        }
                    }
                }
                while (true) {
                    val outIdx = enc.dequeueOutputBuffer(info, 0L)
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        synchronized(muxerLock) {
                            val muxer = mediaMuxer
                            if (muxer != null && muxerAudioTrackIndex < 0) {
                                muxerAudioTrackIndex = muxer.addTrack(enc.outputFormat)
                                maybeStartMuxerLocked()
                            }
                        }
                    } else if (outIdx >= 0) {
                        val outBuf = enc.getOutputBuffer(outIdx)
                        if (outBuf != null && info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                            synchronized(muxerLock) {
                                val muxer = mediaMuxer
                                if (muxer != null && muxerStarted && muxerAudioTrackIndex >= 0) {
                                    outBuf.position(info.offset)
                                    outBuf.limit(info.offset + info.size)
                                    runCatching { muxer.writeSampleData(muxerAudioTrackIndex, outBuf, info) }
                                }
                            }
                        }
                        enc.releaseOutputBuffer(outIdx, false)
                    } else {
                        break
                    }
                }
            }
        }, "StudioAudioSyncEncoder").apply {
            isDaemon = true
            start()
        }
        return true
    }

    private fun stopMuxerAudioTrack() {
        audioRunning.set(false)
        runCatching { audioThread?.join(500L) }
        audioThread = null
        runCatching { audioRecord?.stop() }
        runCatching { audioRecord?.release() }
        audioRecord = null
        runCatching { audioCodec?.stop() }
        runCatching { audioCodec?.release() }
        audioCodec = null
    }
}
