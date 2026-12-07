package com.studio.camera.ui.dashboard

import android.content.Context
import androidx.camera.core.MeteringPointFactory
import androidx.camera.core.Preview
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.studio.camera.AppContainer
import com.studio.camera.camera.AutoBestResolver
import com.studio.camera.camera.BitrateMode
import com.studio.camera.camera.CameraController
import com.studio.camera.camera.CameraLensCapability
import com.studio.camera.camera.CameraRuntimeState
import com.studio.camera.camera.CameraSettingsState
import com.studio.camera.camera.CapabilityInspector
import com.studio.camera.camera.DeviceCapabilities
import com.studio.camera.camera.GridMode
import com.studio.camera.camera.ManualControlsState
import com.studio.camera.camera.OrientationMode
import com.studio.camera.camera.VideoCodec
import com.studio.camera.camera.VideoSize
import com.studio.camera.recording.RecordingController
import com.studio.camera.recording.RecordingState
import com.studio.camera.recording.RecordingStorage
import com.studio.camera.recording.StorageStats
import com.studio.camera.service.CameraForegroundService
import com.studio.camera.storage.AppSettings
import com.studio.camera.storage.QualityMode
import com.studio.camera.storage.SettingsRepository
import com.studio.camera.storage.TransferProgressState
import com.studio.camera.sync.SyncController
import com.studio.camera.sync.SyncState
import com.studio.camera.transport.StreamController
import com.studio.camera.transport.StreamState
import com.studio.camera.transport.TransportConnectionState
import com.studio.camera.transport.TransportManager
import com.studio.camera.util.BatteryInfo
import com.studio.camera.util.BatteryMonitor
import com.studio.camera.util.PermissionHelper
import com.studio.camera.util.ThermalMonitor
import com.studio.camera.util.ThermalState
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class DashboardUiState(
    val hasCameraPermission: Boolean = false,
    val capabilities: DeviceCapabilities? = null,
    val activeLens: CameraLensCapability? = null,
    val settings: CameraSettingsState = CameraSettingsState(),
    val manualControls: ManualControlsState = ManualControlsState(),
    val runtime: CameraRuntimeState = CameraRuntimeState(),
    val recording: RecordingState = RecordingState(),
    val stream: StreamState = StreamState(),
    val connection: TransportConnectionState = TransportConnectionState(),
    val sync: SyncState = SyncState(),
    val battery: BatteryInfo = BatteryInfo(),
    val thermal: ThermalState = ThermalState(),
    val storageStats: StorageStats = StorageStats("", 0L, 0L, 0L),
    val transfer: TransferProgressState? = null,
    val appSettings: AppSettings = AppSettings(),
    val thermalNotice: String? = null,
    val isScanningCapabilities: Boolean = false
) {
    val openableLenses: List<CameraLensCapability>
        get() = capabilities?.openableCameras.orEmpty()

    val hasFrontAndRear: Boolean
        get() {
            val facings = openableLenses.map { it.facing }.toSet()
            return "BACK" in facings && "FRONT" in facings
        }

    val supportedFpsChoices: List<Int>
        get() {
            val lens = activeLens ?: return listOf(30)
            val max = lens.supportedFpsRanges.maxOfOrNull { it.max } ?: 30
            val choices = mutableListOf(24, 30)
            if (lens.supports60Fps || max >= 60) choices += 60
            return choices.filter { it <= max.coerceAtLeast(30) }.distinct()
        }

    val supportedCodecChoices: List<VideoCodec>
        get() {
            val list = mutableListOf(VideoCodec.H264)
            if (capabilities?.supportsHevcHardwareOrAny == true) {
                list += VideoCodec.HEVC
            }
            return list
        }
}

class DashboardViewModel(
    private val appContext: Context,
    private val settingsRepository: SettingsRepository,
    private val capabilityInspector: CapabilityInspector,
    private val cameraController: CameraController,
    private val recordingController: RecordingController,
    private val recordingStorage: RecordingStorage,
    private val streamController: StreamController,
    private val transportManager: TransportManager,
    private val syncController: SyncController,
    private val batteryMonitor: BatteryMonitor,
    private val thermalMonitor: ThermalMonitor
) : ViewModel() {

    private var activeLifecycleOwner: LifecycleOwner? = null
    private val thermalNoticeFlow = MutableStateFlow<String?>(null)
    private val scanningFlow = MutableStateFlow(false)
    private val storageStatsFlow = MutableStateFlow(StorageStats("", 0L, 0L, 0L))
    private val hasPermFlow = MutableStateFlow(PermissionHelper.hasCameraPermission(appContext))
    private var thermalAutoApplied = false

    val uiState: StateFlow<DashboardUiState> = combine(
        hasPermFlow,
        cameraController.capabilities,
        cameraController.settings,
        cameraController.manualControls,
        cameraController.runtimeState,
        recordingController.state,
        streamController.streamState,
        transportManager.state,
        syncController.state,
        batteryMonitor.batteryInfo,
        thermalMonitor.thermalState,
        storageStatsFlow,
        streamController.transferState,
        settingsRepository.settingsFlow,
        thermalNoticeFlow,
        scanningFlow
    ) { arr ->
        val hasPerm = arr[0] as Boolean
        val caps = arr[1] as DeviceCapabilities?
        val camSettings = arr[2] as CameraSettingsState
        val manual = arr[3] as ManualControlsState
        val runtime = arr[4] as CameraRuntimeState
        val rec = arr[5] as RecordingState
        val stream = arr[6] as StreamState
        val conn = arr[7] as TransportConnectionState
        val sync = arr[8] as SyncState
        val bat = arr[9] as BatteryInfo
        val therm = arr[10] as ThermalState
        val stor = arr[11] as StorageStats
        val transfer = arr[12] as TransferProgressState?
        val appPrefs = arr[13] as AppSettings
        val thermNote = arr[14] as String?
        val scanning = arr[15] as Boolean

        DashboardUiState(
            hasCameraPermission = hasPerm,
            capabilities = caps,
            activeLens = caps?.findLens(camSettings.selectedCameraId),
            settings = camSettings,
            manualControls = manual,
            runtime = runtime,
            recording = rec,
            stream = stream,
            connection = conn,
            sync = sync,
            battery = bat,
            thermal = therm,
            storageStats = stor,
            transfer = transfer,
            appSettings = appPrefs,
            thermalNotice = thermNote,
            isScanningCapabilities = scanning
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), DashboardUiState())

    init {
        startTelemetryRefreshLoop()
    }

    fun onScreenResumed(fallbackLifecycleOwner: LifecycleOwner) {
        hasPermFlow.value = PermissionHelper.hasCameraPermission(appContext)
        if (!hasPermFlow.value) return

        CameraForegroundService.start(appContext)
        viewModelScope.launch {
            var serviceOwner = CameraForegroundService.serviceLifecycleOwner.value
            var tries = 0
            while (serviceOwner == null && tries < 15) {
                delay(80L)
                serviceOwner = CameraForegroundService.serviceLifecycleOwner.value
                tries++
            }
            activeLifecycleOwner = serviceOwner ?: fallbackLifecycleOwner
            activeLifecycleOwner?.let { cameraController.attachLifecycleOwner(it) }

            if (cameraController.capabilities.value == null) {
                scanAndBind(probeOpen = true)
            } else if (!cameraController.runtimeState.value.isBound) {
                rebindCamera()
            }
            maybeAutoConnectUsb()
        }
    }

    /**
     * With USB as the preferred link, keep trying 127.0.0.1:8765 in the background. As soon as
     * Studio Recorder on the PC runs `adb reverse`, the phone pairs with zero taps.
     */
    private suspend fun maybeAutoConnectUsb() {
        val prefs = settingsRepository.settingsFlow.first()
        if (prefs.defaultConnection != com.studio.camera.storage.PreferredConnection.USB) return
        if (transportManager.state.value.status != com.studio.camera.transport.ConnectionStatus.DISCONNECTED) return
        transportManager.connect(
            kind = com.studio.camera.transport.TransportKind.USB,
            host = com.studio.camera.transport.Protocol.DEFAULT_USB_HOST,
            port = com.studio.camera.transport.Protocol.DEFAULT_USB_PORT,
            sessionId = "usb-auto",
            pairingToken = "usb-local"
        )
    }

    fun rescanCapabilities() {
        viewModelScope.launch {
            val wasStreaming = streamController.streamState.value.isStreaming
            if (!recordingController.state.value.isRecording && !wasStreaming) {
                cameraController.unbind()
                scanAndBind(probeOpen = true)
            } else {
                scanAndBind(probeOpen = false)
            }
        }
    }

    private suspend fun scanAndBind(probeOpen: Boolean) {
        scanningFlow.value = true
        try {
            val caps = capabilityInspector.inspectDevice(probeCameraOpen = probeOpen)
            cameraController.updateCapabilities(caps)
            val appPrefs = settingsRepository.settingsFlow.first()
            val lens = caps.findLens(cameraController.settings.value.selectedCameraId)
            if (lens != null) {
                val resolved = AutoBestResolver.resolveAutoBest(
                    lens = lens,
                    encoders = caps.encoders,
                    codecPreference = appPrefs.codecPreference,
                    thermalSeverity = thermalMonitor.thermalState.value.severity,
                    previewResolutionPref = appPrefs.previewResolution,
                    previewFpsPref = appPrefs.previewFps,
                    existingGrid = cameraController.settings.value.gridMode,
                    existingOrientation = cameraController.settings.value.orientationMode
                ).copy(autoBest = appPrefs.defaultQualityMode == QualityMode.AUTO_BEST)
                cameraController.updateSettings { resolved }
            }
            rebindCamera()
        } finally {
            scanningFlow.value = false
        }
    }

    fun setSurfaceProvider(provider: Preview.SurfaceProvider?) {
        cameraController.setSurfaceProvider(provider)
    }

    fun onTapToFocus(factory: MeteringPointFactory, x: Float, y: Float) {
        cameraController.triggerTapToFocus(factory, x, y)
    }

    fun onPinchZoom(ratio: Float) {
        cameraController.updateManualControls { it.copy(zoomRatio = ratio) }
    }

    fun updateManualControls(transform: (ManualControlsState) -> ManualControlsState) {
        cameraController.updateManualControls(transform)
    }

    fun selectGridMode(mode: GridMode) {
        cameraController.updateSettings { it.copy(gridMode = mode) }
    }

    fun switchFacing() {
        val caps = cameraController.capabilities.value ?: return
        val currentFacing = cameraController.settings.value.facing
        val targetFacing = if (currentFacing == "BACK") "FRONT" else "BACK"
        val lens = caps.openableCameras.firstOrNull { it.facing == targetFacing } ?: return
        selectLens(lens.cameraId)
    }

    fun selectLens(cameraId: String) {
        val caps = cameraController.capabilities.value ?: return
        val lens = caps.findLens(cameraId) ?: return
        viewModelScope.launch {
            val appPrefs = settingsRepository.settingsFlow.first()
            val next = if (cameraController.settings.value.autoBest) {
                AutoBestResolver.resolveAutoBest(
                    lens = lens,
                    encoders = caps.encoders,
                    codecPreference = appPrefs.codecPreference,
                    thermalSeverity = thermalMonitor.thermalState.value.severity,
                    previewResolutionPref = appPrefs.previewResolution,
                    previewFpsPref = appPrefs.previewFps,
                    existingGrid = cameraController.settings.value.gridMode,
                    existingOrientation = cameraController.settings.value.orientationMode
                )
            } else {
                cameraController.settings.value.copy(
                    selectedCameraId = lens.cameraId,
                    facing = lens.facing,
                    resolution = lens.supportedVideoSizes.firstOrNull {
                        it == cameraController.settings.value.resolution
                    } ?: lens.supportedVideoSizes.firstOrNull() ?: VideoSize(1280, 720)
                )
            }
            cameraController.updateSettings { next }
            cameraController.updateManualControls { ManualControlsState() }
            rebindCamera()
        }
    }

    fun setAutoBest(enabled: Boolean) {
        val caps = cameraController.capabilities.value ?: return
        val lens = caps.findLens(cameraController.settings.value.selectedCameraId) ?: return
        viewModelScope.launch {
            if (enabled) {
                val appPrefs = settingsRepository.settingsFlow.first()
                val resolved = AutoBestResolver.resolveAutoBest(
                    lens = lens,
                    encoders = caps.encoders,
                    codecPreference = appPrefs.codecPreference,
                    thermalSeverity = thermalMonitor.thermalState.value.severity,
                    previewResolutionPref = appPrefs.previewResolution,
                    previewFpsPref = appPrefs.previewFps,
                    existingGrid = cameraController.settings.value.gridMode,
                    existingOrientation = cameraController.settings.value.orientationMode
                )
                cameraController.updateSettings { resolved }
                rebindCamera()
            } else {
                cameraController.updateSettings { it.copy(autoBest = false) }
            }
        }
    }

    fun selectResolution(size: VideoSize) {
        cameraController.updateSettings { it.copy(autoBest = false, resolution = size) }
        viewModelScope.launch { rebindCamera() }
    }

    fun selectFps(fps: Int) {
        cameraController.updateSettings { it.copy(autoBest = false, fps = fps) }
        viewModelScope.launch { rebindCamera() }
    }

    fun selectCodec(codec: VideoCodec) {
        cameraController.updateSettings { it.copy(autoBest = false, codec = codec) }
        viewModelScope.launch { rebindCamera() }
    }

    fun selectBitrateMode(mode: BitrateMode) {
        cameraController.updateSettings { it.copy(autoBest = false, bitrateMode = mode) }
        viewModelScope.launch { rebindCamera() }
    }

    fun setManualBitrate(bps: Int) {
        cameraController.updateSettings {
            it.copy(autoBest = false, bitrateMode = BitrateMode.MANUAL, manualBitrateBps = bps)
        }
    }

    fun selectOrientation(mode: OrientationMode) {
        cameraController.updateSettings { it.copy(orientationMode = mode) }
    }

    fun toggleStabilization() {
        val lens = cameraController.currentLensCapabilities() ?: return
        if (lens.stabilizationModes.all { it == "OFF" }) return
        cameraController.updateSettings { it.copy(stabilizationEnabled = !it.stabilizationEnabled) }
        cameraController.updateManualControls { it } // triggers applyToCamera
    }

    fun selectPreviewSize(size: VideoSize) {
        cameraController.updateSettings {
            it.copy(
                previewResolution = size,
                previewBitrateBps = AutoBestResolver.recommendedPreviewBitrate(size, it.previewFps)
            )
        }
        viewModelScope.launch { rebindCamera() }
    }

    fun toggleRecording() {
        if (recordingController.state.value.isRecording) {
            recordingController.stopRecording()
        } else {
            viewModelScope.launch {
                val prefs = settingsRepository.settingsFlow.first()
                recordingController.startRecording(
                    storageLocation = prefs.storageLocation,
                    includeMicSyncTrack = prefs.micSyncTrackEnabled
                )
            }
        }
    }

    fun toggleStreaming() {
        if (streamController.streamState.value.isStreaming) {
            streamController.stopLiveStream()
        } else {
            streamController.startLiveStream()
        }
    }

    fun applyThermalStepDown() {
        val lens = cameraController.currentLensCapabilities() ?: return
        val stepped = AutoBestResolver.stepDownForThermal(cameraController.settings.value, lens)
        cameraController.updateSettings { stepped }
        thermalNoticeFlow.value = "Quality lowered to ${stepped.resolution.shortLabel} ${stepped.fps}fps due to thermal load."
        viewModelScope.launch { rebindCamera() }
    }

    fun dismissThermalNotice() {
        thermalNoticeFlow.value = null
    }

    fun dismissFallbackBanner() {
        cameraController.dismissFallbackBanner()
    }

    private suspend fun rebindCamera() {
        if (activeLifecycleOwner == null) return
        streamController.rebindCamera()
    }

    private fun startTelemetryRefreshLoop() {
        viewModelScope.launch {
            while (true) {
                val bat = batteryMonitor.refresh()
                thermalMonitor.updateFromBatteryTemperature(bat.temperatureC)
                val prefs = settingsRepository.settingsFlow.first()
                storageStatsFlow.value = recordingStorage.getStorageStats(prefs.storageLocation)

                val therm = thermalMonitor.thermalState.value
                if (therm.shouldThrottleQuality && !thermalAutoApplied) {
                    thermalAutoApplied = true
                    if (prefs.autoThermalProtection && !recordingController.state.value.isRecording) {
                        applyThermalStepDown()
                    } else {
                        thermalNoticeFlow.value = "Device thermal throttling is ${therm.severity.label}. Tap to step down quality."
                    }
                } else if (!therm.shouldThrottleQuality) {
                    thermalAutoApplied = false
                }
                delay(3_000L)
            }
        }
    }

    class Factory(private val container: AppContainer) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return DashboardViewModel(
                appContext = container.appContext,
                settingsRepository = container.settingsRepository,
                capabilityInspector = container.capabilityInspector,
                cameraController = container.cameraController,
                recordingController = container.recordingController,
                recordingStorage = container.recordingStorage,
                streamController = container.streamController,
                transportManager = container.transportManager,
                syncController = container.syncController,
                batteryMonitor = container.batteryMonitor,
                thermalMonitor = container.thermalMonitor
            ) as T
        }
    }
}
