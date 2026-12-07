package com.studio.camera.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import com.studio.camera.MainActivity
import com.studio.camera.R
import com.studio.camera.StudioCameraApp
import com.studio.camera.transport.ConnectionStatus
import com.studio.camera.util.PermissionHelper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/**
 * Foreground service hosting the active camera lifecycle, local original recording, and live
 * preview streaming so backgrounding, screen lock, or OEM memory pressure does not kill captures.
 */
class CameraForegroundService : LifecycleService() {

    private var wakeLock: PowerManager.WakeLock? = null
    private var isForegroundStarted = false

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        activeInstance.value = this
        observeStatusForNotification()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_STOP_ALL -> {
                stopEverythingAndExit()
                return START_NOT_STICKY
            }

            else -> {
                ensureForeground()
                acquireWakeLock()
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent): IBinder? {
        return super.onBind(intent)
    }

    override fun onDestroy() {
        releaseWakeLock()
        if (activeInstance.value === this) {
            activeInstance.value = null
        }
        isForegroundStarted = false
        super.onDestroy()
    }

    private fun ensureForeground() {
        if (!PermissionHelper.hasCameraPermission(this)) {
            stopSelf()
            return
        }
        val notification = buildNotification("Camera ready")
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            if (PermissionHelper.hasMicrophonePermission(this)) {
                type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            type
        } else {
            0
        }
        runCatching {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, fgsType)
            isForegroundStarted = true
        }.onFailure {
            stopSelf()
        }
    }

    private fun observeStatusForNotification() {
        val container = (application as? StudioCameraApp)?.container ?: return
        lifecycleScope.launch {
            combine(
                container.recordingController.state,
                container.streamController.streamState,
                container.transportManager.state,
                container.batteryMonitor.batteryInfo
            ) { rec, stream, conn, bat ->
                val parts = mutableListOf<String>()
                if (rec.isRecording) parts += "Recording"
                if (stream.isStreaming) parts += "Streaming"
                if (parts.isEmpty()) parts += "Camera Standby"
                val link = when (conn.status) {
                    ConnectionStatus.CONNECTED -> "Connected (${conn.kind.name})"
                    ConnectionStatus.CONNECTING -> "Connecting..."
                    ConnectionStatus.RECONNECTING -> "Reconnecting..."
                    ConnectionStatus.DISCONNECTED -> "Offline"
                }
                "${parts.joinToString(" + ")} • $link • ${bat.percent}% (${"%.1f".format(bat.temperatureC)}°C)"
            }.collect { summary ->
                if (isForegroundStarted) {
                    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    nm.notify(NOTIFICATION_ID, buildNotification(summary))
                }
            }
        }
    }

    private fun stopEverythingAndExit() {
        val container = (application as? StudioCameraApp)?.container
        container?.recordingController?.stopRecording()
        container?.streamController?.stopLiveStream()
        container?.transportManager?.disconnect()
        container?.cameraController?.unbind()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun buildNotification(contentText: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, CameraForegroundService::class.java).apply {
                action = ACTION_STOP_ALL
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_camera)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openIntent)
            .addAction(0, getString(R.string.notification_stop), stopIntent)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.service_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.service_channel_description)
                setShowBadge(false)
            }
            nm.createNotificationChannel(channel)
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "StudioCamera::CaptureWakeLock").apply {
            setReferenceCounted(false)
            acquire(12L * 60L * 60L * 1000L)
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        }
        wakeLock = null
    }

    companion object {
        private const val CHANNEL_ID = "studio_camera_service"
        private const val NOTIFICATION_ID = 1042
        const val ACTION_START = "com.studio.camera.action.START_SERVICE"
        const val ACTION_STOP_ALL = "com.studio.camera.action.STOP_ALL"

        private val activeInstance = MutableStateFlow<LifecycleOwner?>(null)
        val serviceLifecycleOwner: StateFlow<LifecycleOwner?> = activeInstance.asStateFlow()

        fun start(context: Context) {
            if (!PermissionHelper.hasCameraPermission(context)) return
            val intent = Intent(context, CameraForegroundService::class.java).apply {
                action = ACTION_START
            }
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, CameraForegroundService::class.java).apply {
                action = ACTION_STOP_ALL
            }
            runCatching { context.startService(intent) }
        }
    }
}
