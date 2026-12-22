package com.emmaneyboy.multdnstt.speedtest

import kotlin.math.abs

data class SpeedTestSample(val elapsedMs: Long, val bps: Double)

data class PingStats(val minMs: Double, val avgMs: Double, val jitterMs: Double)

fun pingStats(samples: List<Double>): PingStats {
    if (samples.isEmpty()) return PingStats(0.0, 0.0, 0.0)
    val min = samples.minOrNull() ?: 0.0
    val avg = samples.average()
    val jitter = if (samples.size < 2) {
        0.0
    } else {
        samples.zipWithNext { a, b -> abs(a - b) }.average()
    }
    return PingStats(min, avg, jitter)
}

data class PingResult(val rttsMs: List<Double>)

data class TransferProgress(
    val elapsedMs: Long,
    val fraction: Float,
    val liveBps: Double,
    val bytes: Long,
)

data class ThroughputResult(
    val bytes: Long,
    val bps: Double,
    val durationMs: Long,
    val samples: List<SpeedTestSample> = emptyList(),
    val error: String = "",
)

interface SpeedTestProvider {
    val name: String
    val host: String
    val port: Int

    suspend fun ping(
        factory: ConnectionFactory,
        probes: Int,
        timeoutMs: Int,
        onProbe: (done: Int, total: Int) -> Unit,
    ): PingResult

    suspend fun download(
        factory: ConnectionFactory,
        streams: Int,
        durationMs: Long,
        warmupMs: Long,
        timeoutMs: Int,
        onProgress: (TransferProgress) -> Unit,
    ): ThroughputResult

    suspend fun upload(
        factory: ConnectionFactory,
        streams: Int,
        durationMs: Long,
        warmupMs: Long,
        timeoutMs: Int,
        onProgress: (TransferProgress) -> Unit,
    ): ThroughputResult
}
