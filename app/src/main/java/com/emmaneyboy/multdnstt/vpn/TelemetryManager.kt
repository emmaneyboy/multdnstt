package com.emmaneyboy.multdnstt.vpn

import android.os.SystemClock
import com.emmaneyboy.multdnstt.data.LogRepository
import com.emmaneyboy.multdnstt.engine.EngineHolder
import com.emmaneyboy.multdnstt.engine.EngineSnapshot
import com.emmaneyboy.multdnstt.engine.Telemetry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** One point of the Home traffic chart (bytes per second). */
data class TrafficSample(val at: Long, val txBps: Double, val rxBps: Double)

/**
 * Throttled telemetry pump (800 ms). Drains Go logs, polls the engine snapshot
 * and hev TUN counters, and derives throughput. No UI work happens here.
 */
object TelemetryManager {

    /** Samples kept for the Home chart (about a minute at the 800 ms cadence). */
    const val HISTORY_MAX = 60

    private const val INTERVAL_MS = 800L

    private val _telemetry = MutableStateFlow(Telemetry())
    val telemetry: StateFlow<Telemetry> = _telemetry.asStateFlow()

    private var job: Job? = null

    private val _history = MutableStateFlow<List<TrafficSample>>(emptyList())

    /** Recent upload/download speed, newest last, for the Home chart. Empty while disconnected. */
    val history: StateFlow<List<TrafficSample>> = _history.asStateFlow()

    /** Byte baselines so the UI can reset cumulative TUN counters. */
    @Volatile
    private var baseTx = 0L

    @Volatile
    private var baseRx = 0L

    fun start(scope: CoroutineScope) {
        if (job?.isActive == true) return
        job = scope.launch(Dispatchers.IO) { loop() }
    }

    /** Resets both engine counters and the displayed TUN cumulative totals. */
    fun resetCounters() {
        val stats = HevTunnel.stats()
        if (stats.running) {
            baseTx = stats.txBytes
            baseRx = stats.rxBytes
        } else {
            baseTx = 0L
            baseRx = 0L
        }
        EngineHolder.resetStats()
    }

    private suspend fun loop() {
        var lastTx = 0L
        var lastRx = 0L
        var lastAt = 0L
        var wasRunning = false

        while (currentCoroutineContext().isActive) {
            val snapshot = EngineHolder.snapshot()
            val newLogs = EngineHolder.drainLogs()
            if (newLogs.isNotEmpty()) LogRepository.append(newLogs)

            val stats = HevTunnel.stats()
            val now = SystemClock.elapsedRealtime()
            var txBps = 0.0
            var rxBps = 0.0

            if (stats.running) {
                if (!wasRunning || lastAt == 0L) {
                    lastTx = stats.txBytes
                    lastRx = stats.rxBytes
                    lastAt = now
                    wasRunning = true
                } else {
                    val dt = (now - lastAt).coerceAtLeast(1L) / 1000.0
                    txBps = ((stats.txBytes - lastTx).coerceAtLeast(0L)) / dt
                    rxBps = ((stats.rxBytes - lastRx).coerceAtLeast(0L)) / dt
                    lastTx = stats.txBytes
                    lastRx = stats.rxBytes
                    lastAt = now
                }
            } else {
                wasRunning = false
                lastAt = 0L
                lastTx = 0L
                lastRx = 0L
                baseTx = 0L
                baseRx = 0L
            }

            if (stats.running || snapshot != null) {
                val chartTx = if (stats.running) txBps else snapshot?.txBps ?: 0.0
                val chartRx = if (stats.running) rxBps else snapshot?.rxBps ?: 0.0
                _history.value = (_history.value + TrafficSample(System.currentTimeMillis(), chartTx, chartRx))
                    .takeLast(HISTORY_MAX)
            } else if (_history.value.isNotEmpty()) {
                _history.value = emptyList()
            }

            _telemetry.value = Telemetry(
                engine = snapshot ?: EngineSnapshot(),
                tunTxBytes = (stats.txBytes - baseTx).coerceAtLeast(0L),
                tunRxBytes = (stats.rxBytes - baseRx).coerceAtLeast(0L),
                tunTxBps = txBps,
                tunRxBps = rxBps,
                tunPacketsTx = stats.txPackets,
                tunPacketsRx = stats.rxPackets,
                tunRunning = stats.running,
                updatedAt = System.currentTimeMillis(),
            )
            delay(if (EngineHolder.current() != null || stats.running) INTERVAL_MS else 2000L)
        }
    }
}
