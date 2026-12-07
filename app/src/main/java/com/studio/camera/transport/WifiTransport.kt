package com.studio.camera.transport

class WifiTransport(private val transportManager: TransportManager) {

    fun connect(
        host: String,
        port: Int,
        sessionId: String,
        pairingToken: String
    ) {
        transportManager.connect(
            kind = TransportKind.WIFI,
            host = host.trim(),
            port = port,
            sessionId = sessionId,
            pairingToken = pairingToken
        )
    }

    fun disconnect() {
        transportManager.disconnect()
    }
}
