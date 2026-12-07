package com.studio.camera.ui.connection

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.studio.camera.AppContainer
import com.studio.camera.service.CameraForegroundService
import com.studio.camera.storage.SettingsRepository
import com.studio.camera.sync.SyncController
import com.studio.camera.sync.SyncState
import com.studio.camera.transport.Protocol
import com.studio.camera.transport.TransportConnectionState
import com.studio.camera.transport.TransportManager
import com.studio.camera.transport.UsbDiagnostics
import com.studio.camera.transport.UsbTransport
import com.studio.camera.transport.WifiTransport
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.UUID

data class ConnectionUiState(
    val connection: TransportConnectionState = TransportConnectionState(),
    val sync: SyncState = SyncState(),
    val usbDiagnostics: UsbDiagnostics = UsbDiagnostics(),
    val isRunningDiagnostics: Boolean = false,
    val wifiHostInput: String = "",
    val wifiPortInput: String = Protocol.DEFAULT_USB_PORT.toString(),
    val pairingTokenInput: String = "",
    val sessionIdInput: String = "",
    val qrParseError: String? = null
)

class ConnectionViewModel(
    private val appContext: Context,
    private val settingsRepository: SettingsRepository,
    private val transportManager: TransportManager,
    private val usbTransport: UsbTransport,
    private val wifiTransport: WifiTransport,
    private val syncController: SyncController
) : ViewModel() {

    private val diagnosticsFlow = MutableStateFlow(UsbDiagnostics())
    private val runningDiagFlow = MutableStateFlow(false)
    private val hostFlow = MutableStateFlow("")
    private val portFlow = MutableStateFlow(Protocol.DEFAULT_USB_PORT.toString())
    private val tokenFlow = MutableStateFlow("")
    private val sessionFlow = MutableStateFlow("")
    private val qrErrorFlow = MutableStateFlow<String?>(null)

    val uiState: StateFlow<ConnectionUiState> = combine(
        transportManager.state,
        syncController.state,
        diagnosticsFlow,
        runningDiagFlow,
        hostFlow,
        portFlow,
        tokenFlow,
        sessionFlow,
        qrErrorFlow
    ) { arr ->
        ConnectionUiState(
            connection = arr[0] as TransportConnectionState,
            sync = arr[1] as SyncState,
            usbDiagnostics = arr[2] as UsbDiagnostics,
            isRunningDiagnostics = arr[3] as Boolean,
            wifiHostInput = arr[4] as String,
            wifiPortInput = arr[5] as String,
            pairingTokenInput = arr[6] as String,
            sessionIdInput = arr[7] as String,
            qrParseError = arr[8] as String?
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000L), ConnectionUiState())

    init {
        viewModelScope.launch {
            val prefs = settingsRepository.settingsFlow.first()
            hostFlow.value = prefs.lastWifiHost
            portFlow.value = prefs.lastWifiPort.toString()
            tokenFlow.value = prefs.lastPairingToken
            sessionFlow.value = prefs.lastSessionId.ifBlank { "sess-${UUID.randomUUID().toString().take(8)}" }
            runUsbDiagnostics()
        }
    }

    fun updateHost(v: String) { hostFlow.value = v }
    fun updatePort(v: String) { portFlow.value = v }
    fun updateToken(v: String) { tokenFlow.value = v }
    fun updateSessionId(v: String) { sessionFlow.value = v }
    fun clearQrError() { qrErrorFlow.value = null }

    fun runUsbDiagnostics() {
        viewModelScope.launch {
            runningDiagFlow.value = true
            diagnosticsFlow.value = usbTransport.runDiagnostics()
            runningDiagFlow.value = false
        }
    }

    fun connectUsb() {
        CameraForegroundService.start(appContext)
        val sessionId = sessionFlow.value.ifBlank { "usb-${UUID.randomUUID().toString().take(8)}" }
        sessionFlow.value = sessionId
        usbTransport.connect(
            sessionId = sessionId,
            pairingToken = tokenFlow.value.ifBlank { "usb-local" }
        )
    }

    fun connectWifiManual() {
        val host = hostFlow.value.trim()
        if (host.isBlank()) {
            qrErrorFlow.value = "Enter the PC IP address shown by Studio Recorder."
            return
        }
        val port = portFlow.value.toIntOrNull() ?: Protocol.DEFAULT_USB_PORT
        val token = tokenFlow.value.trim()
        val sessionId = sessionFlow.value.trim().ifBlank { "wifi-${UUID.randomUUID().toString().take(8)}" }
        sessionFlow.value = sessionId

        CameraForegroundService.start(appContext)
        viewModelScope.launch {
            settingsRepository.saveLastWifiPairing(host, port, token, sessionId)
        }
        wifiTransport.connect(host, port, sessionId, token)
    }

    fun handleQrScanned(rawContent: String): Boolean {
        val parsed = Protocol.parseQrPairing(rawContent)
        if (parsed == null) {
            qrErrorFlow.value = "Unrecognized QR format. Expected Studio Recorder pairing JSON or URI."
            return false
        }
        qrErrorFlow.value = null
        hostFlow.value = parsed.host
        portFlow.value = parsed.port.toString()
        tokenFlow.value = parsed.pairingToken
        if (parsed.sessionId.isNotBlank()) {
            sessionFlow.value = parsed.sessionId
        }
        connectWifiManual()
        return true
    }

    fun triggerSyncNow() {
        syncController.triggerSyncBurst()
    }

    fun disconnect() {
        transportManager.disconnect()
    }

    class Factory(private val container: AppContainer) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return ConnectionViewModel(
                appContext = container.appContext,
                settingsRepository = container.settingsRepository,
                transportManager = container.transportManager,
                usbTransport = container.usbTransport,
                wifiTransport = container.wifiTransport,
                syncController = container.syncController
            ) as T
        }
    }
}
