package com.emmaneyboy.multdnstt.speedtest

import com.emmaneyboy.multdnstt.data.model.SpeedTestMode
import com.emmaneyboy.multdnstt.data.model.SpeedTestResult
import kotlinx.coroutines.CancellationException

enum class SpeedPhase(val label: String) {
    IDLE("Ready"),
    PING("Ping"),
    DOWNLOAD("Download"),
    UPLOAD("Upload"),
    DONE("Complete"),
}

data class SpeedTestLive(
    val phase: SpeedPhase = SpeedPhase.IDLE,
    val phaseProgress: Float = 0f,
    val liveBps: Double = 0.0,
    val pingMinMs: Double = 0.0,
    val pingAvgMs: Double = 0.0,
    val jitterMs: Double = 0.0,
    val downloadBps: Double = 0.0,
    val uploadBps: Double = 0.0,
    val samples: List<SpeedTestSample> = emptyList(),
    val message: String = "",
)

data class SpeedTestConfig(
    val mode: SpeedTestMode,
    val streams: Int = 4,
    val durationSec: Int = 10,
    val strategy: String = "",
    val cloneCount: Int = 0,
    val network: String = "",
    val pingProbes: Int = 8,
    val warmupMs: Long = 1000L,
    val connectTimeoutMs: Int = 15_000,
    val pingTimeoutMs: Int = 10_000,
)

class SpeedTestEngine(
    private val provider: SpeedTestProvider = CloudflareProvider(),
) {

    suspend fun run(
        config: SpeedTestConfig,
        factory: ConnectionFactory,
        onUpdate: (SpeedTestLive) -> Unit = {},
    ): SpeedTestResult {
        val startedWall = System.currentTimeMillis()
        val startedNs = System.nanoTime()
        val errors = mutableListOf<String>()
        var live = SpeedTestLive(phase = SpeedPhase.PING)
        onUpdate(live)

        var ping: PingStats? = null
        try {
            val probes = config.pingProbes.coerceIn(1, 20)
            val pingResult = provider.ping(factory, probes, config.pingTimeoutMs) { done, total ->
                live = live.copy(
                    phaseProgress = if (total <= 0) 0f else (done.toFloat() / total).coerceIn(0f, 1f),
                )
                onUpdate(live)
            }
            val stats = pingStats(pingResult.rttsMs)
            ping = stats
            live = live.copy(
                phaseProgress = 1f,
                pingMinMs = stats.minMs,
                pingAvgMs = stats.avgMs,
                jitterMs = stats.jitterMs,
            )
            onUpdate(live)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            errors.add("Ping failed: ${e.message ?: "unknown error"}")
            live = live.copy(phaseProgress = 1f, message = errors.last())
            onUpdate(live)
        }

        val durationMs = config.durationSec.coerceIn(3, 30) * 1000L

        live = live.copy(
            phase = SpeedPhase.DOWNLOAD,
            phaseProgress = 0f,
            liveBps = 0.0,
            samples = emptyList(),
            message = "",
        )
        onUpdate(live)

        var download: ThroughputResult? = null
        try {
            download = provider.download(
                factory = factory,
                streams = config.streams,
                durationMs = durationMs,
                warmupMs = config.warmupMs,
                timeoutMs = config.connectTimeoutMs,
                onProgress = { progress ->
                    live = live.copy(
                        phaseProgress = progress.fraction,
                        liveBps = progress.liveBps,
                        downloadBps = if (progress.liveBps > 0.0) progress.liveBps else live.downloadBps,
                        samples = (live.samples + SpeedTestSample(progress.elapsedMs, progress.liveBps)).takeLast(90),
                    )
                    onUpdate(live)
                },
            )
            if (download.bps > 0.0) {
                live = live.copy(
                    phaseProgress = 1f,
                    liveBps = 0.0,
                    downloadBps = download.bps,
                    samples = download.samples.takeLast(90),
                )
                onUpdate(live)
            } else {
                errors.add("Download failed: ${download.error.ifBlank { "no data received" }}")
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            errors.add("Download failed: ${e.message ?: "unknown error"}")
        }

        var upload: ThroughputResult? = null
        if (download != null && download.bps > 0.0) {
            live = live.copy(
                phase = SpeedPhase.UPLOAD,
                phaseProgress = 0f,
                liveBps = 0.0,
                samples = emptyList(),
                message = "",
            )
            onUpdate(live)
            try {
                upload = provider.upload(
                    factory = factory,
                    streams = config.streams,
                    durationMs = durationMs,
                    warmupMs = config.warmupMs,
                    timeoutMs = config.connectTimeoutMs,
                    onProgress = { progress ->
                        live = live.copy(
                            phaseProgress = progress.fraction,
                            liveBps = progress.liveBps,
                            uploadBps = if (progress.liveBps > 0.0) progress.liveBps else live.uploadBps,
                            samples = (live.samples + SpeedTestSample(progress.elapsedMs, progress.liveBps)).takeLast(90),
                        )
                        onUpdate(live)
                    },
                )
                if (upload.bps > 0.0) {
                    live = live.copy(
                        phaseProgress = 1f,
                        liveBps = 0.0,
                        uploadBps = upload.bps,
                        samples = upload.samples.takeLast(90),
                    )
                    onUpdate(live)
                } else {
                    errors.add("Upload failed: ${upload.error.ifBlank { "no data sent" }}")
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                errors.add("Upload failed: ${e.message ?: "unknown error"}")
            }
        } else if (download != null) {
            errors.add("Upload skipped: download failed")
        }

        val endedNs = System.nanoTime()
        val stats = ping ?: PingStats(0.0, 0.0, 0.0)
        val result = SpeedTestResult(
            timestamp = startedWall,
            mode = config.mode.wire,
            provider = provider.name.lowercase(),
            pingMinMs = stats.minMs,
            pingAvgMs = stats.avgMs,
            jitterMs = stats.jitterMs,
            downloadBps = download?.bps ?: 0.0,
            uploadBps = upload?.bps ?: 0.0,
            bytesDown = download?.bytes ?: 0L,
            bytesUp = upload?.bytes ?: 0L,
            durationMs = (endedNs - startedNs) / 1_000_000L,
            streams = config.streams,
            strategy = config.strategy,
            cloneCount = config.cloneCount,
            network = config.network,
            partial = errors.isNotEmpty(),
            error = errors.joinToString("; "),
        )

        live = live.copy(
            phase = SpeedPhase.DONE,
            phaseProgress = 1f,
            liveBps = 0.0,
            downloadBps = result.downloadBps,
            uploadBps = result.uploadBps,
            message = result.error,
        )
        onUpdate(live)
        return result
    }
}
