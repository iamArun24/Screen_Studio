package com.studio.camera.sync

import android.os.SystemClock
import com.studio.camera.transport.SyncPingPayload
import com.studio.camera.transport.SyncPongPayload
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

data class SyncState(
    val synced: Boolean = false,
    val clockOffsetNs: Long = 0L,
    val bestRttMs: Double = 0.0,
    val lastSyncWallMs: Long = 0L,
    val samplesCollected: Int = 0
)

/**
 * NTP-style clock offset estimation over SYNC_PING / SYNC_PONG using [SystemClock.elapsedRealtimeNanos].
 * Runs multi-round bursts, picks the lowest-RTT sample to minimize network jitter bias, and re-syncs
 * periodically to track clock drift between phone and PC.
 */
class SyncController {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pendingPings = ConcurrentHashMap<String, Long>()
    private val burstSamples = mutableListOf<Pair<Long, Long>>() // rttNs to offsetNs

    private val _state = MutableStateFlow(SyncState())
    val state: StateFlow<SyncState> = _state.asStateFlow()

    private var periodicJob: Job? = null
    private var sendPingFn: ((SyncPingPayload) -> Unit)? = null

    fun attachSender(sender: (SyncPingPayload) -> Unit) {
        sendPingFn = sender
        startPeriodicSync()
    }

    fun detach() {
        periodicJob?.cancel()
        periodicJob = null
        sendPingFn = null
        pendingPings.clear()
    }

    fun snapshot(): SyncState = _state.value

    fun triggerSyncBurst(rounds: Int = 6) {
        val sender = sendPingFn ?: return
        scope.launch {
            synchronized(burstSamples) { burstSamples.clear() }
            repeat(rounds) {
                val pingId = UUID.randomUUID().toString().take(12)
                val t1 = SystemClock.elapsedRealtimeNanos()
                pendingPings[pingId] = t1
                sender(SyncPingPayload(pingId = pingId, clientSendMonoNs = t1))
                delay(80L)
            }
        }
    }

    fun onSyncPong(pong: SyncPongPayload) {
        val t4 = SystemClock.elapsedRealtimeNanos()
        val t1 = pendingPings.remove(pong.pingId) ?: pong.clientSendMonoNs
        val t2 = pong.serverReceiveNs
        val t3 = pong.serverSendNs

        val rttNs = ((t4 - t1) - (t3 - t2)).coerceAtLeast(0L)
        val offsetNs = ((t2 - t1) + (t3 - t4)) / 2L

        val best = synchronized(burstSamples) {
            burstSamples += (rttNs to offsetNs)
            if (burstSamples.size > 16) {
                burstSamples.removeAt(0)
            }
            burstSamples.minByOrNull { it.first }
        } ?: (rttNs to offsetNs)

        _state.value = SyncState(
            synced = true,
            clockOffsetNs = best.second,
            bestRttMs = (best.first / 1_000_000.0 * 100.0).toLong() / 100.0,
            lastSyncWallMs = System.currentTimeMillis(),
            samplesCollected = _state.value.samplesCollected + 1
        )
    }

    private fun startPeriodicSync() {
        periodicJob?.cancel()
        periodicJob = scope.launch {
            triggerSyncBurst(rounds = 6)
            while (true) {
                delay(15_000L)
                triggerSyncBurst(rounds = 4)
            }
        }
    }
}
