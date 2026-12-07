package com.studio.camera.transport

import android.os.SystemClock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min

enum class TransportKind { NONE, USB, WIFI }

enum class ConnectionStatus {
    DISCONNECTED,
    CONNECTING,
    CONNECTED,
    RECONNECTING
}

data class TransportConnectionState(
    val status: ConnectionStatus = ConnectionStatus.DISCONNECTED,
    val kind: TransportKind = TransportKind.NONE,
    val host: String = "",
    val port: Int = Protocol.DEFAULT_USB_PORT,
    val sessionId: String = "",
    val pairingToken: String = "",
    val reconnectAttempt: Int = 0,
    val lastError: String? = null,
    val sendQueueDepth: Int = 0,
    val lastWriteLatencyMs: Long = 0L
)

/**
 * Shared TCP transport engine used by both [UsbTransport] and [WifiTransport].
 * Provides multiplexed packet framing, bounded non-blocking media queuing (dropping oldest
 * non-config/non-key frames under congestion rather than stalling the camera thread),
 * exponential backoff reconnection, and write latency telemetry for adaptive bitrate.
 */
class TransportManager {

    private sealed class OutboundItem {
        data class Control(val message: ControlMessage) : OutboundItem()
        data class Media(
            val frameType: Byte,
            val flags: Int,
            val ptsUs: Long,
            val data: ByteArray,
            val rotationDegrees: Int
        ) : OutboundItem()

        data class FileChunk(
            val transferId: String,
            val offsetBytes: Long,
            val totalBytes: Long,
            val crc32: Int,
            val data: ByteArray,
            val length: Int
        ) : OutboundItem()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val controlQueue = LinkedBlockingQueue<OutboundItem.Control>(256)
    private val mediaQueue = ArrayBlockingQueue<OutboundItem.Media>(120)
    private val fileQueue = ArrayBlockingQueue<OutboundItem.FileChunk>(4)
    private val writerSignal = LinkedBlockingQueue<Unit>(1)
    private var handshaking = false
    private val connectedFlag = AtomicBoolean(false)
    private val wantConnected = AtomicBoolean(false)
    private val heartbeatSeq = AtomicLong(0L)

    // Incremented on every connect()/disconnect() so a stale session loop never touches the
    // socket or flags of a newer session.
    private val generation = java.util.concurrent.atomic.AtomicInteger(0)

    private var connectionJob: Job? = null
    private var activeSocket: Socket? = null

    private val _state = MutableStateFlow(TransportConnectionState())
    val state: StateFlow<TransportConnectionState> = _state.asStateFlow()

    private val _incomingControl = MutableSharedFlow<ControlMessage>(extraBufferCapacity = 32)
    val incomingControl: SharedFlow<ControlMessage> = _incomingControl.asSharedFlow()

    var onConnectedCallback: ((TransportKind, String, String) -> Unit)? = null
    var onDisconnectedCallback: ((String?) -> Unit)? = null

    @Synchronized
    fun connect(
        kind: TransportKind,
        host: String,
        port: Int,
        sessionId: String,
        pairingToken: String
    ) {
        disconnect()
        val myGen = generation.incrementAndGet()
        wantConnected.set(true)
        _state.value = TransportConnectionState(
            status = ConnectionStatus.CONNECTING,
            kind = kind,
            host = host,
            port = port,
            sessionId = sessionId,
            pairingToken = pairingToken,
            reconnectAttempt = 0,
            lastError = null
        )

        connectionJob = scope.launch {
            var backoffMs = 1000L
            var attempt = 0
            fun current() = wantConnected.get() && generation.get() == myGen
            while (isActive && current()) {
                _state.update { it.copy(
                    status = if (attempt == 0) ConnectionStatus.CONNECTING else ConnectionStatus.RECONNECTING,
                    reconnectAttempt = attempt
                ) }
                var errMsg: String? = null
                try {
                    runSession(kind, host, port, sessionId, pairingToken, myGen)
                    backoffMs = 1000L
                } catch (t: Throwable) {
                    errMsg = t.message ?: t.javaClass.simpleName
                }
                synchronized(this@TransportManager) {
                    if (generation.get() != myGen) return@launch
                    connectedFlag.set(false)
                    closeSocketQuietly()
                    if (errMsg != null) _state.update { it.copy(lastError = errMsg) }
                    onDisconnectedCallback?.invoke(errMsg)
                }

                if (!current()) break
                attempt++
                _state.update { it.copy(
                    status = ConnectionStatus.RECONNECTING,
                    reconnectAttempt = attempt
                ) }
                delay(backoffMs)
                backoffMs = min(backoffMs * 2L, 5_000L)
            }
        }
    }

    @Synchronized
    fun disconnect() {
        generation.incrementAndGet()
        wantConnected.set(false)
        connectedFlag.set(false)
        connectionJob?.cancel()
        connectionJob = null
        handshaking = false
        closeSocketQuietly()
        clearQueues()
        _state.update { it.copy(
            status = ConnectionStatus.DISCONNECTED,
            reconnectAttempt = 0,
            sendQueueDepth = 0
        ) }
    }

    @Synchronized
    fun sendControl(message: ControlMessage): Boolean {
        if (!connectedFlag.get() && !handshaking) return false
        if (!controlQueue.offer(OutboundItem.Control(message))) return false
        writerSignal.offer(Unit)
        return true
    }

    @Synchronized
    fun sendMediaFrame(
        frameType: Byte,
        flags: Int,
        ptsUs: Long,
        data: ByteArray,
        rotationDegrees: Int = 0
    ): Boolean {
        if (!connectedFlag.get()) return false
        val isImportant = (flags and (Protocol.FLAG_CODEC_CONFIG or Protocol.FLAG_KEYFRAME)) != 0
        if (mediaQueue.remainingCapacity() < 8 && !isImportant) {
            // Drop non-keyframe under backpressure to minimize latency
            return false
        }
        if (mediaQueue.remainingCapacity() == 0) {
            val oldest = mediaQueue.firstOrNull {
                (it.flags and (Protocol.FLAG_CODEC_CONFIG or Protocol.FLAG_KEYFRAME)) == 0
            } ?: return false
            mediaQueue.remove(oldest)
        }
        mediaQueue.add(OutboundItem.Media(frameType, flags, ptsUs, data, rotationDegrees))
        writerSignal.offer(Unit)
        _state.update { it.copy(sendQueueDepth = mediaQueue.size) }
        return true
    }

    suspend fun sendFileChunkBlocking(
        transferId: String,
        offsetBytes: Long,
        totalBytes: Long,
        crc32: Int,
        data: ByteArray,
        length: Int
    ): Boolean {
        val socket = synchronized(this) { if (connectedFlag.get()) activeSocket else null } ?: return false
        val item = OutboundItem.FileChunk(transferId, offsetBytes, totalBytes, crc32, data, length)
        while (true) {
            val queued = synchronized(this) {
                if (!connectedFlag.get() || activeSocket !== socket) return false
                fileQueue.offer(item).also { if (it) writerSignal.offer(Unit) }
            }
            if (queued) break
            delay(5L)
        }
        // The caller can enqueue FILE_TRANSFER_COMPLETE immediately after the final chunk.
        if (totalBytes - offsetBytes == length.toLong()) {
            while (true) {
                synchronized(this) {
                    if (!connectedFlag.get() || activeSocket !== socket) return false
                    if (!fileQueue.contains(item)) return true
                }
                delay(5L)
            }
        }
        return true
    }

    private fun clearQueues() {
        controlQueue.clear()
        mediaQueue.clear()
        fileQueue.clear()
        writerSignal.clear()
    }

    private suspend fun runSession(
        kind: TransportKind,
        host: String,
        port: Int,
        sessionId: String,
        pairingToken: String,
        myGen: Int
    ) {
        val socket = Socket()
        socket.tcpNoDelay = true
        socket.keepAlive = true
        // The PC must send a HEARTBEAT (or any packet) at least every 15 s, otherwise the link is
        // treated as dead and the reconnect loop kicks in.
        socket.soTimeout = 15_000
        try {
            socket.connect(InetSocketAddress(host, port), 3_500)
        } catch (t: Throwable) {
            runCatching { socket.close() }
            throw t
        }
        synchronized(this) {
            if (generation.get() != myGen) {
                runCatching { socket.close() }
                return
            }
            activeSocket = socket
        }

        val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), 65_536))
        val input = DataInputStream(BufferedInputStream(socket.getInputStream(), 65_536))

        val writerThread = Thread({
            try {
                while (!socket.isClosed) {
                    val item = synchronized(this) {
                        if (!connectedFlag.get() || activeSocket !== socket) return@Thread
                        controlQueue.poll() ?: mediaQueue.poll() ?: fileQueue.poll()
                    }
                    if (item == null) {
                        writerSignal.poll(50L, TimeUnit.MILLISECONDS)
                        continue
                    }
                    val t0 = SystemClock.elapsedRealtime()
                    when (item) {
                        is OutboundItem.Control -> Protocol.writeControlMessage(output, item.message)
                        is OutboundItem.Media -> Protocol.writeMediaFrame(
                            output,
                            item.frameType,
                            item.flags,
                            item.ptsUs,
                            item.data,
                            rotationDegrees = item.rotationDegrees
                        )
                        is OutboundItem.FileChunk -> Protocol.writeFileChunk(
                            output,
                            item.transferId,
                            item.offsetBytes,
                            item.totalBytes,
                            item.crc32,
                            item.data,
                            item.length
                        )
                    }
                    if (item !is OutboundItem.Media ||
                        (controlQueue.isEmpty() && mediaQueue.isEmpty() && fileQueue.isEmpty())) {
                        output.flush()
                    }
                    val writeMs = SystemClock.elapsedRealtime() - t0
                    _state.update { it.copy(
                        sendQueueDepth = mediaQueue.size,
                        lastWriteLatencyMs = writeMs
                    ) }
                }
            } catch (_: InterruptedException) {
                // Session ending normally.
            } catch (t: Throwable) {
                if (generation.get() == myGen) _state.update { it.copy(lastError = t.message) }
                runCatching { socket.close() }
            }
        }, "StudioTcpWriter").apply { isDaemon = true }

        synchronized(this) {
            if (generation.get() != myGen) {
                runCatching { socket.close() }
                return
            }
            clearQueues()
            handshaking = true
            try {
                onConnectedCallback?.invoke(kind, sessionId, pairingToken)
            } finally {
                handshaking = false
            }
            if (generation.get() != myGen) return
            writerThread.start()
            connectedFlag.set(true)
            _state.update { it.copy(
                status = ConnectionStatus.CONNECTED,
                reconnectAttempt = 0,
                lastError = null,
                sendQueueDepth = 0
            ) }
        }

        val heartbeatJob = scope.launch {
            while (isActive && connectedFlag.get()) {
                delay(4_000L)
                val msg = Protocol.encodeEnvelope(
                    type = MessageType.HEARTBEAT,
                    sessionId = sessionId,
                    pairingToken = pairingToken,
                    payload = HeartbeatPayload(
                        uptimeMs = SystemClock.elapsedRealtime(),
                        sequence = heartbeatSeq.incrementAndGet()
                    )
                )
                synchronized(this@TransportManager) {
                    if (activeSocket !== socket) return@launch
                    sendControl(msg)
                }
            }
        }

        try {
            while (connectedFlag.get() && !socket.isClosed) {
                val packet = Protocol.readPacket(input)
                if (packet is IncomingPacket.Control) {
                    _incomingControl.emit(packet.message)
                }
            }
        } finally {
            heartbeatJob.cancel()
            synchronized(this) {
                if (activeSocket === socket) connectedFlag.set(false)
            }
            runCatching { socket.close() }
            writerThread.interrupt()
            runCatching { writerThread.join(300L) }
        }
    }

    private fun closeSocketQuietly() {
        runCatching { activeSocket?.close() }
        activeSocket = null
    }
}
