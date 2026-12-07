package com.studio.camera

import android.app.Application
import android.content.Context
import com.studio.camera.camera.CameraController
import com.studio.camera.camera.CapabilityInspector
import com.studio.camera.recording.RecordingController
import com.studio.camera.recording.RecordingStorage
import com.studio.camera.storage.SettingsRepository
import com.studio.camera.sync.SyncController
import com.studio.camera.transport.StreamController
import com.studio.camera.transport.TransportManager
import com.studio.camera.transport.UsbTransport
import com.studio.camera.transport.WifiTransport
import com.studio.camera.util.BatteryMonitor
import com.studio.camera.util.ThermalMonitor

class AppContainer(context: Context) {
    val appContext: Context = context.applicationContext
    val settingsRepository = SettingsRepository(appContext)
    val capabilityInspector = CapabilityInspector(appContext)
    val cameraController = CameraController(appContext)
    val recordingStorage = RecordingStorage(appContext)
    val syncController = SyncController()
    val recordingController = RecordingController(
        context = appContext,
        cameraController = cameraController,
        storage = recordingStorage,
        syncController = syncController
    )
    val transportManager = TransportManager()
    val usbTransport = UsbTransport(appContext, transportManager)
    val wifiTransport = WifiTransport(transportManager)
    val batteryMonitor = BatteryMonitor(appContext)
    val thermalMonitor = ThermalMonitor(appContext)
    val streamController = StreamController(
        context = appContext,
        transportManager = transportManager,
        cameraController = cameraController,
        recordingController = recordingController,
        recordingStorage = recordingStorage,
        syncController = syncController,
        settingsRepository = settingsRepository,
        batteryMonitor = batteryMonitor,
        thermalMonitor = thermalMonitor
    )
}

class StudioCameraApp : Application() {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        container.batteryMonitor.start()
        container.thermalMonitor.start()
        container.streamController.initialize()
    }
}
