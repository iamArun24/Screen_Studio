package com.studio.camera.transport

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.provider.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.InetSocketAddress
import java.net.Socket

data class UsbDiagnostics(
    val portReachable: Boolean = false,
    val adbDebuggingEnabled: Boolean = false,
    val usbCablePlugged: Boolean = false,
    val checkedAtWallMs: Long = 0L,
    val lastError: String? = null
)

class UsbTransport(
    private val context: Context,
    private val transportManager: TransportManager
) {
    fun connect(
        sessionId: String,
        pairingToken: String,
        port: Int = Protocol.DEFAULT_USB_PORT
    ) {
        transportManager.connect(
            kind = TransportKind.USB,
            host = Protocol.DEFAULT_USB_HOST,
            port = port,
            sessionId = sessionId,
            pairingToken = pairingToken
        )
    }

    fun disconnect() {
        transportManager.disconnect()
    }

    suspend fun runDiagnostics(port: Int = Protocol.DEFAULT_USB_PORT): UsbDiagnostics =
        withContext(Dispatchers.IO) {
            val adbEnabled = runCatching {
                Settings.Global.getInt(context.contentResolver, Settings.Global.ADB_ENABLED, 0) == 1
            }.getOrDefault(false)

            val usbPlugged = runCatching {
                val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                val plugged = intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
                (plugged and BatteryManager.BATTERY_PLUGGED_USB) != 0
            }.getOrDefault(false)

            var reachable = false
            var error: String? = null
            val probe = Socket()
            try {
                probe.connect(InetSocketAddress(Protocol.DEFAULT_USB_HOST, port), 1_200)
                reachable = true
            } catch (t: Throwable) {
                error = t.message ?: "Connection refused on 127.0.0.1:$port"
            } finally {
                runCatching { probe.close() }
            }

            UsbDiagnostics(
                portReachable = reachable,
                adbDebuggingEnabled = adbEnabled,
                usbCablePlugged = usbPlugged,
                checkedAtWallMs = System.currentTimeMillis(),
                lastError = error
            )
        }
}
