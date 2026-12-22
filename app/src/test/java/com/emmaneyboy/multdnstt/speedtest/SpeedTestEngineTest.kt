package com.emmaneyboy.multdnstt.speedtest

import com.emmaneyboy.multdnstt.data.model.SpeedTestMode
import com.emmaneyboy.multdnstt.util.formatMbps
import com.emmaneyboy.multdnstt.util.speedMbps
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeedTestEngineTest {

    private class FakeProvider(
        private val pingRtts: List<Double> = listOf(20.0, 30.0, 20.0),
        private val downBps: Double = 125_000.0,
        private val upBps: Double = 62_500.0,
        private val failDownload: Boolean = false,
        private val failPing: Boolean = false,
    ) : SpeedTestProvider {
        override val name: String = "Fake"
        override val host: String = "example.test"
        override val port: Int = 443
        var uploadCalled: Boolean = false

        override suspend fun ping(
            factory: ConnectionFactory,
            probes: Int,
            timeoutMs: Int,
            onProbe: (done: Int, total: Int) -> Unit,
        ): PingResult {
            if (failPing) error("ping unreachable")
            pingRtts.forEachIndexed { index, _ -> onProbe(index + 1, pingRtts.size) }
            return PingResult(pingRtts)
        }

        override suspend fun download(
            factory: ConnectionFactory,
            streams: Int,
            durationMs: Long,
            warmupMs: Long,
            timeoutMs: Int,
            onProgress: (TransferProgress) -> Unit,
        ): ThroughputResult {
            if (failDownload) {
                return ThroughputResult(bytes = 0L, bps = 0.0, durationMs = 0L, error = "connection refused")
            }
            onProgress(TransferProgress(elapsedMs = 500L, fraction = 1f, liveBps = downBps, bytes = 1000L))
            return ThroughputResult(
                bytes = 1000L,
                bps = downBps,
                durationMs = durationMs,
                samples = listOf(SpeedTestSample(elapsedMs = 500L, bps = downBps)),
            )
        }

        override suspend fun upload(
            factory: ConnectionFactory,
            streams: Int,
            durationMs: Long,
            warmupMs: Long,
            timeoutMs: Int,
            onProgress: (TransferProgress) -> Unit,
        ): ThroughputResult {
            uploadCalled = true
            onProgress(TransferProgress(elapsedMs = 500L, fraction = 1f, liveBps = upBps, bytes = 500L))
            return ThroughputResult(
                bytes = 500L,
                bps = upBps,
                durationMs = durationMs,
                samples = listOf(SpeedTestSample(elapsedMs = 500L, bps = upBps)),
            )
        }
    }

    private val noopFactory = object : ConnectionFactory {
        override fun openTls(host: String, port: Int, timeoutMs: Int, tracker: SocketTracker) =
            throw UnsupportedOperationException("no network in unit test")
    }

    private fun config() = SpeedTestConfig(
        mode = SpeedTestMode.TUNNEL,
        streams = 4,
        durationSec = 5,
        strategy = "adaptive",
        cloneCount = 2,
        network = "Wi-Fi",
    )

    @Test
    fun pingStatsComputesMinAverageAndJitter() {
        val stats = pingStats(listOf(20.0, 30.0, 20.0))
        assertEquals(20.0, stats.minMs, 0.001)
        assertEquals(70.0 / 3.0, stats.avgMs, 0.001)
        assertEquals(10.0, stats.jitterMs, 0.001)
        assertEquals(0.0, pingStats(emptyList()).avgMs, 0.0)
    }

    @Test
    fun formatHelpersConvertBytesPerSecondToMbps() {
        assertEquals(8.0, speedMbps(1_000_000.0), 0.001)
        assertEquals("8.00 Mbps", formatMbps(1_000_000.0))
        assertEquals("0 Mbps", formatMbps(0.0))
    }

    @Test
    fun fullRunReportsAllPhases() = runBlocking {
        val provider = FakeProvider()
        val engine = SpeedTestEngine(provider)
        val phases = mutableListOf<SpeedPhase>()

        val result = engine.run(config(), noopFactory) { live -> phases.add(live.phase) }

        assertTrue(phases.contains(SpeedPhase.PING))
        assertTrue(phases.contains(SpeedPhase.DOWNLOAD))
        assertTrue(phases.contains(SpeedPhase.UPLOAD))
        assertEquals(SpeedPhase.DONE, phases.last())
        assertTrue(provider.uploadCalled)

        assertEquals("tunnel", result.mode)
        assertEquals("fake", result.provider)
        assertEquals(125_000.0, result.downloadBps, 0.001)
        assertEquals(62_500.0, result.uploadBps, 0.001)
        assertEquals(20.0, result.pingMinMs, 0.001)
        assertEquals(70.0 / 3.0, result.pingAvgMs, 0.001)
        assertEquals(10.0, result.jitterMs, 0.001)
        assertEquals(1000L, result.bytesDown)
        assertEquals(500L, result.bytesUp)
        assertEquals(4, result.streams)
        assertEquals("adaptive", result.strategy)
        assertEquals(2, result.cloneCount)
        assertEquals("Wi-Fi", result.network)
        assertFalse(result.partial)
        assertEquals("", result.error)
    }

    @Test
    fun failedDownloadSkipsUploadAndKeepsError() = runBlocking {
        val provider = FakeProvider(failDownload = true)
        val engine = SpeedTestEngine(provider)

        val result = engine.run(config(), noopFactory) { }

        assertFalse(provider.uploadCalled)
        assertEquals(0.0, result.downloadBps, 0.0)
        assertEquals(0.0, result.uploadBps, 0.0)
        assertTrue(result.partial)
        assertTrue(result.error.contains("Download failed"))
        assertTrue(result.error.contains("Upload skipped"))
        assertEquals(70.0 / 3.0, result.pingAvgMs, 0.001)
    }

    @Test
    fun failedPingStillMeasuresThroughput() = runBlocking {
        val provider = FakeProvider(failPing = true)
        val engine = SpeedTestEngine(provider)

        val result = engine.run(config(), noopFactory) { }

        assertTrue(provider.uploadCalled)
        assertEquals(0.0, result.pingAvgMs, 0.0)
        assertEquals(125_000.0, result.downloadBps, 0.001)
        assertEquals(62_500.0, result.uploadBps, 0.001)
        assertTrue(result.partial)
        assertTrue(result.error.contains("Ping failed"))
    }
}
