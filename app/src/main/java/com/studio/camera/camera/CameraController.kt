package com.studio.camera.camera

import android.content.Context
import android.hardware.camera2.CaptureRequest
import android.os.Build
import android.util.Range
import android.util.Size
import android.view.Surface
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.Camera2Interop
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.CameraState
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.MeteringPointFactory
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.FallbackStrategy
import androidx.camera.video.Quality
import androidx.camera.video.QualitySelector
import androidx.camera.video.Recorder
import androidx.camera.video.VideoCapture
import androidx.concurrent.futures.await
import androidx.lifecycle.LifecycleOwner
import com.studio.camera.transport.SetCameraSettingsPayload
import com.studio.camera.util.PermissionHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

data class CameraRuntimeState(
    val isBound: Boolean = false,
    val activeCameraId: String? = null,
    val activeStreamMode: StreamMode = StreamMode.DUAL_STREAM,
    val effectiveRecordSize: VideoSize = VideoSize(1920, 1080),
    val effectiveRecordFps: Int = 30,
    val effectiveCodec: VideoCodec = VideoCodec.H264,
    val effectivePreviewSize: VideoSize = VideoSize(1280, 720),
    val effectivePreviewFps: Int = 30,
    /** True when an ImageAnalysis stream is bound, i.e. live streaming to the PC is possible. */
    val hasAnalysisStream: Boolean = false,
    val fallbackMessage: String? = null,
    val errorMessage: String? = null
)

data class CameraErrorEvent(
    val code: String,
    val message: String,
    val recoverable: Boolean = true,
    val fallbackApplied: String? = null
)

/**
 * Coordinates CameraX lifecycle binding, Camera2 manual control interop, and the device-agnostic
 * automatic fallback ladder when a requested stream combination cannot bind on a given phone.
 */
class CameraController(private val context: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val analysisExecutor: ExecutorService = Executors.newSingleThreadExecutor()

    private var cameraProvider: ProcessCameraProvider? = null
    private var activeCamera: Camera? = null
    private var previewUseCase: Preview? = null
    private var videoCaptureUseCase: VideoCapture<Recorder>? = null
    private var imageAnalysisUseCase: ImageAnalysis? = null
    private var surfaceProvider: Preview.SurfaceProvider? = null
    private var lastLifecycleOwner: LifecycleOwner? = null
    private var currentRotation: Int = Surface.ROTATION_0

    private var frameListener: ((ImageProxy) -> Unit)? = null
    private var stateObserverJob: Job? = null

    private val _capabilities = MutableStateFlow<DeviceCapabilities?>(null)
    val capabilities: StateFlow<DeviceCapabilities?> = _capabilities.asStateFlow()

    private val _settings = MutableStateFlow(CameraSettingsState())
    val settings: StateFlow<CameraSettingsState> = _settings.asStateFlow()

    private val _manualControls = MutableStateFlow(ManualControlsState())
    val manualControls: StateFlow<ManualControlsState> = _manualControls.asStateFlow()

    private val _runtimeState = MutableStateFlow(CameraRuntimeState())
    val runtimeState: StateFlow<CameraRuntimeState> = _runtimeState.asStateFlow()

    private val _errorEvents = MutableSharedFlow<CameraErrorEvent>(extraBufferCapacity = 8)
    val errorEvents: SharedFlow<CameraErrorEvent> = _errorEvents.asSharedFlow()

    var onCameraUnboundOrError: ((String) -> Unit)? = null

    fun setSurfaceProvider(provider: Preview.SurfaceProvider?) {
        surfaceProvider = provider
        previewUseCase?.setSurfaceProvider(provider)
    }

    fun setFrameListener(listener: ((ImageProxy) -> Unit)?) {
        frameListener = listener
    }

    fun updateDisplayRotation(rotation: Int) {
        currentRotation = rotation
        previewUseCase?.targetRotation = rotation
        videoCaptureUseCase?.targetRotation = rotation
        imageAnalysisUseCase?.targetRotation = rotation
    }

    fun updateCapabilities(caps: DeviceCapabilities) {
        _capabilities.value = caps
    }

    fun updateSettings(transform: (CameraSettingsState) -> CameraSettingsState) {
        _settings.value = transform(_settings.value)
    }

    fun updateManualControls(transform: (ManualControlsState) -> ManualControlsState) {
        val next = transform(_manualControls.value)
        _manualControls.value = next
        applyManualControlsNow()
    }

    fun dismissFallbackBanner() {
        _runtimeState.value = _runtimeState.value.copy(fallbackMessage = null)
    }

    fun clearError() {
        _runtimeState.value = _runtimeState.value.copy(errorMessage = null)
    }

    fun getActiveVideoCapture(): VideoCapture<Recorder>? = videoCaptureUseCase

    /** Sets the lifecycle owner used by [rebind] (normally the foreground service). */
    fun attachLifecycleOwner(owner: LifecycleOwner) {
        lastLifecycleOwner = owner
    }

    /**
     * Re-binds using the last lifecycle owner (normally the foreground service). Safe to call from
     * any thread; returns false if the camera was never bound.
     */
    suspend fun rebind(preferRecordOnlyOnFallback: Boolean = false): Boolean {
        val owner = lastLifecycleOwner ?: return false
        if (owner.lifecycle.currentState == androidx.lifecycle.Lifecycle.State.DESTROYED) return false
        return withContext(Dispatchers.Main.immediate) {
            bindCamera(owner, preferRecordOnlyOnFallback)
        }
    }

    fun applyRemoteSettings(payload: SetCameraSettingsPayload): Boolean {
        val caps = _capabilities.value ?: return false
        var needsRebind = false

        updateSettings { cur ->
            var next = cur
            if (payload.autoBest != null) {
                next = next.copy(autoBest = payload.autoBest)
            }
            if (payload.cameraId != null && caps.findLens(payload.cameraId) != null) {
                val lens = caps.findLens(payload.cameraId)!!
                if (next.selectedCameraId != lens.cameraId) {
                    next = next.copy(selectedCameraId = lens.cameraId, facing = lens.facing, autoBest = false)
                    needsRebind = true
                }
            } else if (payload.facing != null) {
                val lens = caps.openableCameras.firstOrNull { it.facing.equals(payload.facing, ignoreCase = true) }
                if (lens != null && next.selectedCameraId != lens.cameraId) {
                    next = next.copy(selectedCameraId = lens.cameraId, facing = lens.facing)
                    needsRebind = true
                }
            }
            val activeLens = caps.findLens(next.selectedCameraId)
            if (payload.width != null && payload.height != null) {
                val match = activeLens?.supportedVideoSizes?.firstOrNull {
                    it.width == payload.width && it.height == payload.height
                }
                if (match != null && match != next.resolution) {
                    next = next.copy(resolution = match, autoBest = false)
                    needsRebind = true
                }
            }
            if (payload.fps != null) {
                val maxSupported = activeLens?.supportedFpsRanges?.maxOfOrNull { it.max } ?: 30
                val clamped = payload.fps.coerceIn(15, maxSupported)
                if (clamped != next.fps) {
                    next = next.copy(fps = clamped, autoBest = false)
                    needsRebind = true
                }
            }
            if (payload.codec != null) {
                val wantHevc = payload.codec.equals("HEVC", ignoreCase = true) && caps.supportsHevcHardwareOrAny
                val targetCodec = if (wantHevc) VideoCodec.HEVC else VideoCodec.H264
                if (targetCodec != next.codec) {
                    next = next.copy(codec = targetCodec, autoBest = false)
                    needsRebind = true
                }
            }
            if (payload.bitrateBps != null && payload.bitrateBps > 100_000) {
                next = next.copy(
                    bitrateMode = BitrateMode.MANUAL,
                    manualBitrateBps = payload.bitrateBps
                )
                needsRebind = true
            }
            if (payload.previewWidth != null && payload.previewHeight != null) {
                next = next.copy(previewResolution = VideoSize(payload.previewWidth, payload.previewHeight))
                needsRebind = true
            }
            if (payload.previewFps != null) {
                next = next.copy(previewFps = payload.previewFps.coerceIn(10, 60))
                needsRebind = true
            }
            if (payload.stabilizationEnabled != null && payload.stabilizationEnabled != next.stabilizationEnabled) {
                next = next.copy(stabilizationEnabled = payload.stabilizationEnabled)
            }
            if (payload.orientationMode != null) {
                val mode = OrientationMode.entries.firstOrNull {
                    it.name.equals(payload.orientationMode, ignoreCase = true)
                }
                if (mode != null) next = next.copy(orientationMode = mode)
            }
            if (payload.gridMode != null) {
                val g = GridMode.entries.firstOrNull { it.name.equals(payload.gridMode, ignoreCase = true) }
                if (g != null) next = next.copy(gridMode = g)
            }
            next
        }

        updateManualControls { cur ->
            var m = cur
            if (payload.zoomRatio != null) m = m.copy(zoomRatio = payload.zoomRatio)
            if (payload.exposureCompensationIndex != null) m = m.copy(exposureCompensationIndex = payload.exposureCompensationIndex)
            if (payload.aeLock != null) m = m.copy(aeLock = payload.aeLock)
            if (payload.afLock != null) m = m.copy(afLock = payload.afLock)
            if (payload.manualFocusDistance != null) m = m.copy(manualFocusNormalized = payload.manualFocusDistance)
            if (payload.iso != null) m = m.copy(iso = payload.iso)
            if (payload.shutterSpeedNs != null) m = m.copy(shutterSpeedNs = payload.shutterSpeedNs)
            WhiteBalancePreset.fromName(payload.whiteBalanceMode)?.let {
                m = m.copy(whiteBalancePreset = it)
            }
            if (payload.whiteBalanceKelvin != null) {
                m = m.copy(whiteBalanceKelvin = payload.whiteBalanceKelvin)
            }
            m
        }

        return needsRebind
    }

    fun triggerTapToFocus(factory: MeteringPointFactory, x: Float, y: Float) {
        val cam = activeCamera ?: return
        val caps = currentLensCapabilities()?.manualControls ?: return
        if (!caps.supportsTapToFocus) return

        // Clear manual focus override so AF can lock/focus at tapped point
        if (_manualControls.value.manualFocusNormalized != null) {
            _manualControls.value = _manualControls.value.copy(manualFocusNormalized = null, afLock = false)
            applyManualControlsNow()
        }
        val point = factory.createPoint(x, y)
        val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
            .setAutoCancelDuration(4, TimeUnit.SECONDS)
            .build()
        runCatching { cam.cameraControl.startFocusAndMetering(action) }
    }

    fun currentLensCapabilities(): CameraLensCapability? {
        val caps = _capabilities.value ?: return null
        return caps.findLens(_settings.value.selectedCameraId)
    }

    /**
     * Binds CameraX use cases for the current settings, walking down the fallback ladder if the
     * hardware rejects a stream combination:
     * 1. Dual stream at requested resolution / FPS / codec
     * 2. Reduce FPS (e.g. 60 -> 30 -> 24)
     * 3. Reduce resolution (4K -> 1080p -> 720p)
     * 4. Switch codec (HEVC -> H.264)
     * 5. Dual stream -> Single stream (Preview + ImageAnalysis shared encoder/muxer, then Record-only, then Stream-only)
     */
    suspend fun bindCamera(
        lifecycleOwner: LifecycleOwner,
        preferRecordOnlyOnFallback: Boolean = false
    ): Boolean {
        lastLifecycleOwner = lifecycleOwner
        if (!PermissionHelper.hasCameraPermission(context)) {
            val msg = "Camera permission revoked or missing."
            _runtimeState.value = _runtimeState.value.copy(isBound = false, errorMessage = msg)
            _errorEvents.tryEmit(CameraErrorEvent("PERMISSION_DENIED", msg, recoverable = true))
            return false
        }

        val caps = _capabilities.value ?: return false
        val lens = caps.findLens(_settings.value.selectedCameraId)
        if (lens == null) {
            val msg = "No openable camera lenses reported by this device."
            _runtimeState.value = _runtimeState.value.copy(isBound = false, errorMessage = msg)
            _errorEvents.tryEmit(CameraErrorEvent("NO_CAMERA", msg, recoverable = false))
            return false
        }

        val provider = runCatching {
            cameraProvider ?: ProcessCameraProvider.getInstance(context).await().also { cameraProvider = it }
        }.getOrElse { err ->
            val msg = "Failed to initialize CameraX provider: ${err.message}"
            _runtimeState.value = _runtimeState.value.copy(isBound = false, errorMessage = msg)
            _errorEvents.tryEmit(CameraErrorEvent("CAMERA_INIT_FAILED", msg, recoverable = true))
            return false
        }

        val selector = buildCameraSelector(lens)
        val plans = buildFallbackLadder(_settings.value, lens, preferRecordOnlyOnFallback)

        for ((index, plan) in plans.withIndex()) {
            val bound = tryBindPlan(provider, lifecycleOwner, selector, lens, plan)
            if (bound != null) {
                activeCamera = bound
                observeCameraErrors(lifecycleOwner, bound)
                applyManualControlsNow()

                val fallbackNote = if (index > 0) {
                    "Fallback applied: ${plan.mode.label} @ ${plan.recordSize.shortLabel} ${plan.recordFps}fps (${plan.codec.label}) — ${plan.reason}"
                } else {
                    null
                }
                // The camera may not deliver exactly the requested analysis size; report the real one
                // so the stream encoder is configured to match the frames it will receive.
                val actualPreview = imageAnalysisUseCase?.resolutionInfo?.resolution
                    ?.let { VideoSize(it.width, it.height) }
                    ?: plan.previewSize
                _runtimeState.value = CameraRuntimeState(
                    isBound = true,
                    hasAnalysisStream = imageAnalysisUseCase != null,
                    activeCameraId = lens.cameraId,
                    activeStreamMode = plan.mode,
                    effectiveRecordSize = plan.recordSize,
                    effectiveRecordFps = plan.recordFps,
                    effectiveCodec = plan.codec,
                    effectivePreviewSize = actualPreview,
                    effectivePreviewFps = plan.previewFps,
                    fallbackMessage = fallbackNote,
                    errorMessage = null
                )
                if (fallbackNote != null) {
                    _errorEvents.tryEmit(
                        CameraErrorEvent(
                            code = "FALLBACK_APPLIED",
                            message = fallbackNote,
                            recoverable = true,
                            fallbackApplied = plan.reason
                        )
                    )
                }
                return true
            }
        }

        val failMsg = "Unable to bind any supported camera stream combination on lens ${lens.lensLabel}."
        activeCamera = null
        previewUseCase = null
        videoCaptureUseCase = null
        imageAnalysisUseCase = null
        _runtimeState.value = _runtimeState.value.copy(isBound = false, hasAnalysisStream = false, errorMessage = failMsg)
        _errorEvents.tryEmit(CameraErrorEvent("CAMERA_BIND_FAILED", failMsg, recoverable = true))
        return false
    }

    fun unbind() {
        stateObserverJob?.cancel()
        runCatching { cameraProvider?.unbindAll() }
        activeCamera = null
        videoCaptureUseCase = null
        imageAnalysisUseCase = null
        previewUseCase = null
        _runtimeState.value = _runtimeState.value.copy(isBound = false, hasAnalysisStream = false)
    }

    fun release() {
        unbind()
        runCatching { analysisExecutor.shutdownNow() }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun buildCameraSelector(lens: CameraLensCapability): CameraSelector {
        return CameraSelector.Builder()
            .addCameraFilter { infos ->
                val exact = infos.filter { Camera2CameraInfo.from(it).cameraId == lens.cameraId }
                if (exact.isNotEmpty()) {
                    exact
                } else {
                    infos.filter {
                        val c2 = Camera2CameraInfo.from(it)
                        val facingVal = c2.getCameraCharacteristic(android.hardware.camera2.CameraCharacteristics.LENS_FACING)
                        val targetFacing = when (lens.facing) {
                            "FRONT" -> android.hardware.camera2.CameraCharacteristics.LENS_FACING_FRONT
                            "EXTERNAL" -> android.hardware.camera2.CameraCharacteristics.LENS_FACING_EXTERNAL
                            else -> android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK
                        }
                        facingVal == targetFacing
                    }
                }
            }
            .build()
    }

    private data class StreamPlan(
        val mode: StreamMode,
        val recordSize: VideoSize,
        val recordFps: Int,
        val codec: VideoCodec,
        val previewSize: VideoSize,
        val previewFps: Int,
        val reason: String
    )

    private fun buildFallbackLadder(
        cfg: CameraSettingsState,
        lens: CameraLensCapability,
        preferRecordOnly: Boolean
    ): List<StreamPlan> {
        val plans = mutableListOf<StreamPlan>()
        val sizes = lens.supportedVideoSizes.ifEmpty { listOf(VideoSize(1280, 720)) }
        val lowerFps = if (cfg.fps > 30) 30 else if (cfg.fps > 24) 24 else cfg.fps
        val lowerRes = sizes.firstOrNull { it.width == 1920 && it.height == 1080 }
            ?: sizes.firstOrNull { it.width < cfg.resolution.width }
            ?: sizes.last()
        val hdRes = sizes.firstOrNull { it.width == 1280 && it.height == 720 } ?: sizes.last()
        val preview720 = sizes.firstOrNull { it.width == 1280 && it.height == 720 } ?: hdRes

        // 1. Requested Dual-Stream
        if (lens.supportsDualStream) {
            plans += StreamPlan(
                StreamMode.DUAL_STREAM,
                cfg.resolution,
                cfg.fps,
                cfg.codec,
                cfg.previewResolution,
                cfg.previewFps,
                "Requested configuration"
            )
            // 2. Reduce FPS
            if (lowerFps < cfg.fps) {
                plans += StreamPlan(
                    StreamMode.DUAL_STREAM,
                    cfg.resolution,
                    lowerFps,
                    cfg.codec,
                    cfg.previewResolution,
                    cfg.previewFps.coerceAtMost(lowerFps),
                    "Reduced FPS from ${cfg.fps} to $lowerFps"
                )
            }
            // 3. Reduce resolution
            if (lowerRes != cfg.resolution) {
                plans += StreamPlan(
                    StreamMode.DUAL_STREAM,
                    lowerRes,
                    lowerFps,
                    cfg.codec,
                    preview720,
                    cfg.previewFps.coerceAtMost(30),
                    "Reduced resolution from ${cfg.resolution.shortLabel} to ${lowerRes.shortLabel}"
                )
            }
            // 4. Codec fallback HEVC -> H.264
            if (cfg.codec == VideoCodec.HEVC) {
                plans += StreamPlan(
                    StreamMode.DUAL_STREAM,
                    lowerRes,
                    lowerFps,
                    VideoCodec.H264,
                    preview720,
                    30,
                    "Switched codec HEVC -> H.264"
                )
            }
        }

        // 5. Single-stream fallbacks (Preview + YUV shared encoder/muxer, then Record-only / Stream-only)
        val singleRes = if (cfg.resolution.width > 1920) lowerRes else cfg.resolution
        val singleCodec = VideoCodec.H264
        if (preferRecordOnly) {
            plans += StreamPlan(
                StreamMode.SINGLE_STREAM_RECORD_ONLY,
                singleRes,
                30,
                singleCodec,
                preview720,
                30,
                "Device does not allow dual-stream; fell back to local Record-Only mode"
            )
        }
        plans += StreamPlan(
            StreamMode.SINGLE_STREAM_SHARED_MUXER,
            preview720,
            30,
            singleCodec,
            preview720,
            30,
            "Switched to 2-surface shared MediaCodec+MediaMuxer stream"
        )
        plans += StreamPlan(
            StreamMode.SINGLE_STREAM_RECORD_ONLY,
            hdRes,
            30,
            VideoCodec.H264,
            hdRes,
            30,
            "Switched to Record-Only single stream"
        )
        plans += StreamPlan(
            StreamMode.SINGLE_STREAM_STREAM_ONLY,
            hdRes,
            30,
            VideoCodec.H264,
            hdRes,
            30,
            "Switched to Stream-Only single stream"
        )
        return plans.distinctBy {
            listOf(it.mode, it.recordSize, it.recordFps, it.codec, it.previewSize, it.previewFps)
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun tryBindPlan(
        provider: ProcessCameraProvider,
        lifecycleOwner: LifecycleOwner,
        selector: CameraSelector,
        lens: CameraLensCapability,
        plan: StreamPlan
    ): Camera? {
        return try {
            provider.unbindAll()

            val previewBuilder = Preview.Builder()
                .setTargetRotation(currentRotation)
            val fpsRange = pickClosestFpsRange(lens.supportedFpsRanges, plan.recordFps)
            if (fpsRange != null) {
                Camera2Interop.Extender(previewBuilder)
                    .setCaptureRequestOption(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
            }
            val preview = previewBuilder.build().apply {
                surfaceProvider?.let { setSurfaceProvider(it) }
            }

            val useCases = mutableListOf<androidx.camera.core.UseCase>(preview)
            var videoCap: VideoCapture<Recorder>? = null
            var analysis: ImageAnalysis? = null

            if (plan.mode == StreamMode.DUAL_STREAM || plan.mode == StreamMode.SINGLE_STREAM_RECORD_ONLY) {
                val quality = sizeToQuality(plan.recordSize)
                val qualitySelector = QualitySelector.from(
                    quality,
                    FallbackStrategy.lowerQualityOrHigherThan(Quality.SD)
                )
                val recorder = Recorder.Builder()
                    .setQualitySelector(qualitySelector)
                    .setTargetVideoEncodingBitRate(_settings.value.effectiveRecordBitrateBps)
                    .build()
                val vcBuilder = VideoCapture.Builder(recorder)
                    .setTargetRotation(currentRotation)
                if (fpsRange != null) {
                    vcBuilder.setTargetFrameRate(fpsRange)
                }
                videoCap = vcBuilder.build()
                useCases += videoCap
            }

            if (plan.mode == StreamMode.DUAL_STREAM ||
                plan.mode == StreamMode.SINGLE_STREAM_SHARED_MUXER ||
                plan.mode == StreamMode.SINGLE_STREAM_STREAM_ONLY
            ) {
                val resSelector = ResolutionSelector.Builder()
                    .setResolutionStrategy(
                        ResolutionStrategy(
                            Size(plan.previewSize.width, plan.previewSize.height),
                            ResolutionStrategy.FALLBACK_RULE_CLOSEST_LOWER_THEN_HIGHER
                        )
                    )
                    .build()
                val iaBuilder = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                    .setResolutionSelector(resSelector)
                    .setTargetRotation(currentRotation)
                analysis = iaBuilder.build().apply {
                    setAnalyzer(analysisExecutor) { image ->
                        val listener = frameListener
                        if (listener != null) {
                            listener(image)
                        } else {
                            image.close()
                        }
                    }
                }
                useCases += analysis
            }

            val camera = provider.bindToLifecycle(
                lifecycleOwner,
                selector,
                *useCases.toTypedArray()
            )
            previewUseCase = preview
            videoCaptureUseCase = videoCap
            imageAnalysisUseCase = analysis
            camera
        } catch (_: Throwable) {
            null
        }
    }

    private fun observeCameraErrors(lifecycleOwner: LifecycleOwner, camera: Camera) {
        stateObserverJob?.cancel()
        stateObserverJob = scope.launch {
            camera.cameraInfo.cameraState.observe(lifecycleOwner) { state ->
                val err = state.error ?: return@observe
                val (code, msg, recoverable) = when (err.code) {
                    CameraState.ERROR_CAMERA_IN_USE ->
                        Triple("CAMERA_IN_USE", "Camera taken by another app.", true)
                    CameraState.ERROR_MAX_CAMERAS_IN_USE ->
                        Triple("MAX_CAMERAS_IN_USE", "Maximum concurrent cameras in use.", true)
                    CameraState.ERROR_CAMERA_DISABLED ->
                        Triple("CAMERA_DISABLED", "Camera disabled by device policy.", false)
                    CameraState.ERROR_DO_NOT_DISTURB_MODE_ENABLED ->
                        Triple("DND_ENABLED", "Do Not Disturb blocked camera open.", true)
                    CameraState.ERROR_OTHER_RECOVERABLE_ERROR ->
                        Triple("CAMERA_RECOVERABLE", "Recoverable camera interruption occurred.", true)
                    else ->
                        Triple("CAMERA_FATAL", "Camera hardware error (code ${err.code}).", false)
                }
                _runtimeState.value = _runtimeState.value.copy(errorMessage = msg)
                _errorEvents.tryEmit(CameraErrorEvent(code, msg, recoverable))
                onCameraUnboundOrError?.invoke(msg)
            }
        }
    }

    private fun applyManualControlsNow() {
        val cam = activeCamera ?: return
        val lens = currentLensCapabilities() ?: return
        ManualControlsApplier.applyToCamera(
            camera = cam,
            caps = lens.manualControls,
            state = _manualControls.value,
            stabilizationEnabled = _settings.value.stabilizationEnabled
        )
    }

    private fun pickClosestFpsRange(ranges: List<FpsRange>, targetFps: Int): Range<Int>? {
        if (ranges.isEmpty()) return null
        val exact = ranges.firstOrNull { it.min == targetFps && it.max == targetFps }
            ?: ranges.firstOrNull { it.max == targetFps }
            ?: ranges.minByOrNull { kotlin.math.abs(it.max - targetFps) }
            ?: return null
        return Range(exact.min, exact.max)
    }

    private fun sizeToQuality(size: VideoSize): Quality {
        return when {
            size.width >= 3840 -> Quality.UHD
            size.width >= 1920 -> Quality.FHD
            size.width >= 1280 -> Quality.HD
            else -> Quality.SD
        }
    }
}
