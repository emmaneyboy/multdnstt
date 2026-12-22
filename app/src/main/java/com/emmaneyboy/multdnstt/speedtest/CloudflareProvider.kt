package com.emmaneyboy.multdnstt.speedtest

import java.io.IOException
import java.net.Socket
import java.util.Random
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Cloudflare speedtest backend.
 *
 * Endpoints (documented in Cloudflare's Network Quality reference):
 *  - GET  /__down?bytes=0            latency probe
 *  - GET  /__down?bytes=250000000    download payload
 *  - POST /__up?bytes=50000000       upload sink
 *
 * Cloudflare rate-limits large requests from clients that look like
 * non-browser automation (HTTP 429). Native clients must send the speedtest
 * page as `Referer` (and `Origin` on the POST). The parallel workers are
 * spread over the documented `t0`..`t3.speed.cloudflare.com` hosts instead of
 * opening every connection to the same hostname.
 */
class CloudflareProvider(
    override val host: String = "speed.cloudflare.com",
    override val port: Int = 443,
) : SpeedTestProvider {

    override val name: String = "Cloudflare"

    private val userAgent = "multdnstt-speedtest/1.0"

    override suspend fun ping(
        factory: ConnectionFactory,
        probes: Int,
        timeoutMs: Int,
        onProbe: (done: Int, total: Int) -> Unit,
    ): PingResult = withContext(Dispatchers.IO) {
        tracked { tracker ->
            val rtts = mutableListOf<Double>()
            val hosts = pingHosts()
            var hostIndex = 0
            var socket: Socket? = null
            var wire: HttpWire? = null
            var lastError: String? = null

            fun closeConnection() {
                val current = socket
                socket = null
                wire = null
                if (current != null) tracker.release(current)
            }

            try {
                val total = probes.coerceIn(1, 20)
                for (index in 0 until total) {
                    var rtt: Double? = null
                    var attempt = 0
                    while (rtt == null && attempt < hosts.size) {
                        attempt++
                        coroutineContext.ensureActive()
                        try {
                            if (socket == null || socket?.isClosed == true || wire == null) {
                                closeConnection()
                                val targetHost = hosts[hostIndex]
                                val opened = factory.openTls(targetHost, port, timeoutMs, tracker)
                                socket = opened
                                wire = HttpWire(opened)
                            }
                            val activeHost = hosts[hostIndex]
                            val activeWire = wire ?: throw IOException("No connection")
                            val started = System.nanoTime()
                            activeWire.beginRequest(
                                "GET",
                                LATENCY_PATH,
                                baseHeaders(activeHost, keepAlive = true),
                            )
                            val head = activeWire.readHead()
                            if (head.status !in 200..299) {
                                throw statusError(head)
                            }
                            activeWire.drainBody(head)
                            rtt = (System.nanoTime() - started) / 1_000_000.0
                            if (head.wantsClose()) closeConnection()
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (e: Exception) {
                            lastError = e.message ?: e.javaClass.simpleName
                            closeConnection()
                            if (hosts.size > 1) {
                                hostIndex = (hostIndex + 1) % hosts.size
                            }
                        }
                    }
                    val measured = rtt
                    if (measured == null) break
                    rtts.add(measured)
                    onProbe(index + 1, total)
                }
            } finally {
                closeConnection()
            }

            if (rtts.isEmpty()) {
                throw IOException(lastError ?: "No latency probe succeeded")
            }
            PingResult(rtts)
        }
    }

    override suspend fun download(
        factory: ConnectionFactory,
        streams: Int,
        durationMs: Long,
        warmupMs: Long,
        timeoutMs: Int,
        onProgress: (TransferProgress) -> Unit,
    ): ThroughputResult = withContext(Dispatchers.IO) {
        tracked { tracker ->
            runTransfer(tracker, factory, streams, durationMs, warmupMs, timeoutMs, onProgress) { workerIndex, workerTracker, workerFactory, totalBytes, connectTimeout ->
                downloadWorker(workerIndex, workerFactory, workerTracker, totalBytes, connectTimeout)
            }
        }
    }

    override suspend fun upload(
        factory: ConnectionFactory,
        streams: Int,
        durationMs: Long,
        warmupMs: Long,
        timeoutMs: Int,
        onProgress: (TransferProgress) -> Unit,
    ): ThroughputResult = withContext(Dispatchers.IO) {
        tracked { tracker ->
            runTransfer(tracker, factory, streams, durationMs, warmupMs, timeoutMs, onProgress) { workerIndex, workerTracker, workerFactory, totalBytes, connectTimeout ->
                uploadWorker(workerIndex, workerFactory, workerTracker, totalBytes, connectTimeout)
            }
        }
    }

    private fun downloadWorker(
        workerIndex: Int,
        factory: ConnectionFactory,
        tracker: SocketTracker,
        totalBytes: AtomicLong,
        timeoutMs: Int,
    ) {
        val workerHost = workerHost(workerIndex)
        val buffer = ByteArray(64 * 1024)
        while (!tracker.isClosed) {
            val socket = factory.openTls(workerHost, port, timeoutMs, tracker)
            try {
                socket.soTimeout = 0
                val wire = HttpWire(socket)
                wire.beginRequest(
                    "GET",
                    DOWNLOAD_PATH,
                    baseHeaders(workerHost, keepAlive = false),
                )
                val head = wire.readHead()
                if (head.status !in 200..299) {
                    throw statusError(head)
                }
                val body = wire.bodyStream(head)
                var connectionBytes = 0L
                while (!tracker.isClosed) {
                    val n = body.read(buffer)
                    if (n < 0) break
                    if (n > 0) {
                        totalBytes.addAndGet(n.toLong())
                        connectionBytes += n
                    }
                }
                if (connectionBytes == 0L && !tracker.isClosed) {
                    throw IOException("Speed test server returned no download data")
                }
            } finally {
                tracker.release(socket)
            }
        }
    }

    private fun uploadWorker(
        workerIndex: Int,
        factory: ConnectionFactory,
        tracker: SocketTracker,
        totalBytes: AtomicLong,
        timeoutMs: Int,
    ) {
        val workerHost = workerHost(workerIndex)
        val block = ByteArray(64 * 1024)
        Random(0x5EED1234L + workerIndex).nextBytes(block)
        while (!tracker.isClosed) {
            val socket = factory.openTls(workerHost, port, timeoutMs, tracker)
            try {
                socket.soTimeout = 0
                val wire = HttpWire(socket)
                wire.beginRequest(
                    "POST",
                    UPLOAD_PATH,
                    baseHeaders(
                        workerHost,
                        keepAlive = false,
                        method = "POST",
                        extra = listOf(
                            "Content-Type" to "application/octet-stream",
                            "Content-Length" to UPLOAD_BYTES.toString(),
                        ),
                    ),
                )
                var remaining = UPLOAD_BYTES
                while (remaining > 0L && !tracker.isClosed) {
                    val count = minOf(remaining, block.size.toLong()).toInt()
                    wire.write(block, 0, count)
                    totalBytes.addAndGet(count.toLong())
                    remaining -= count
                }
                if (remaining == 0L && !tracker.isClosed) {
                    val head = wire.readHead()
                    wire.drainBody(head)
                    if (head.status !in 200..299) {
                        throw statusError(head)
                    }
                }
            } finally {
                tracker.release(socket)
            }
        }
    }

    private suspend fun runTransfer(
        tracker: SocketTracker,
        factory: ConnectionFactory,
        streams: Int,
        durationMs: Long,
        warmupMs: Long,
        timeoutMs: Int,
        onProgress: (TransferProgress) -> Unit,
        worker: (Int, SocketTracker, ConnectionFactory, AtomicLong, Int) -> Unit,
    ): ThroughputResult = coroutineScope {
        val totalBytes = AtomicLong(0L)
        val firstError = AtomicReference<String?>(null)
        val count = streams.coerceIn(1, 8)
        val startNs = System.nanoTime()
        val durationNs = durationMs.coerceAtLeast(1000L) * 1_000_000L
        val warmupNs = warmupMs.coerceIn(0L, durationMs.coerceAtLeast(1000L) - 500L)
            .coerceAtLeast(0L) * 1_000_000L

        val workers = List(count) { workerIndex ->
            async(Dispatchers.IO) {
                try {
                    worker(workerIndex, tracker, factory, totalBytes, timeoutMs)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (e: Exception) {
                    if (!tracker.isClosed) {
                        firstError.compareAndSet(null, e.message ?: e.javaClass.simpleName)
                    }
                }
            }
        }

        val samples = mutableListOf<SpeedTestSample>()
        var measuring = warmupNs <= 0L
        var measuredStartNs = startNs
        var measuredStartBytes = 0L
        var lastTickNs = startNs
        var lastTickBytes = 0L
        var endedNs = 0L

        try {
            while (true) {
                val now = System.nanoTime()
                val elapsedNs = now - startNs
                if (elapsedNs >= durationNs) {
                    endedNs = now
                    break
                }
                if (workers.all { it.isCompleted }) {
                    endedNs = now
                    break
                }
                if (!measuring && elapsedNs >= warmupNs) {
                    measuring = true
                    measuredStartNs = now
                    measuredStartBytes = totalBytes.get()
                    lastTickNs = now
                    lastTickBytes = measuredStartBytes
                }

                delay(200)

                val tickNs = System.nanoTime()
                val tickElapsedNs = tickNs - startNs
                val tickBytes = totalBytes.get()
                if (!measuring && tickElapsedNs >= warmupNs) {
                    measuring = true
                    measuredStartNs = tickNs
                    measuredStartBytes = tickBytes
                    lastTickNs = tickNs
                    lastTickBytes = tickBytes
                }
                val fraction = (tickElapsedNs.toDouble() / durationNs.toDouble())
                    .toFloat().coerceIn(0f, 1f)
                if (measuring) {
                    val dt = ((tickNs - lastTickNs) / 1_000_000_000.0).coerceAtLeast(0.001)
                    val bps = (tickBytes - lastTickBytes).coerceAtLeast(0L) / dt
                    samples.add(SpeedTestSample(elapsedMs = tickElapsedNs / 1_000_000L, bps = bps))
                    lastTickNs = tickNs
                    lastTickBytes = tickBytes
                    onProgress(
                        TransferProgress(
                            elapsedMs = tickElapsedNs / 1_000_000L,
                            fraction = fraction,
                            liveBps = bps,
                            bytes = tickBytes - measuredStartBytes,
                        ),
                    )
                } else {
                    onProgress(
                        TransferProgress(
                            elapsedMs = tickElapsedNs / 1_000_000L,
                            fraction = fraction,
                            liveBps = 0.0,
                            bytes = tickBytes,
                        ),
                    )
                }
            }
        } finally {
            tracker.closeAll()
        }

        workers.awaitAll()

        val finalBytes = totalBytes.get()
        val effectiveEnd = if (endedNs > 0L) endedNs else System.nanoTime()
        val windowStartNs = if (measuring) measuredStartNs else startNs
        val windowStartBytes = if (measuring) measuredStartBytes else 0L
        val windowSec = ((effectiveEnd - windowStartNs) / 1_000_000_000.0).coerceAtLeast(0.001)
        val measuredBytes = (finalBytes - windowStartBytes).coerceAtLeast(0L)
        val bps = measuredBytes / windowSec
        val error = if (measuredBytes <= 0L || bps <= 0.0) firstError.get().orEmpty() else ""

        ThroughputResult(
            bytes = finalBytes,
            bps = bps,
            durationMs = ((effectiveEnd - startNs) / 1_000_000L).coerceAtLeast(1L),
            samples = samples.toList(),
            error = error,
        )
    }

    private fun baseHeaders(
        requestHost: String,
        keepAlive: Boolean,
        method: String = "GET",
        extra: List<Pair<String, String>> = emptyList(),
    ): List<Pair<String, String>> {
        val headers = ArrayList<Pair<String, String>>(7 + extra.size)
        headers.add("Host" to requestHost)
        headers.add("User-Agent" to userAgent)
        headers.add("Accept" to "*/*")
        headers.add("Referer" to REFERER)
        if (method != "GET") headers.add("Origin" to ORIGIN)
        headers.add("Cache-Control" to "no-store")
        headers.add("Connection" to if (keepAlive) "keep-alive" else "close")
        headers.addAll(extra)
        return headers
    }

    private fun pingHosts(): List<String> =
        if (host == DEFAULT_HOST) listOf(DEFAULT_HOST) + PARALLEL_HOSTS else listOf(host)

    private fun workerHost(workerIndex: Int): String =
        if (host == DEFAULT_HOST) {
            PARALLEL_HOSTS[workerIndex % PARALLEL_HOSTS.size]
        } else {
            host
        }

    private fun statusError(head: HttpResponseHead): IOException = when (head.status) {
        429 -> IOException("HTTP 429: speed test server rate-limited this connection")
        else -> IOException("HTTP ${head.status} from speed test server")
    }

    /**
     * Closes every socket registered in [SocketTracker] when the calling
     * coroutine is cancelled, unblocking pending socket reads on IO threads.
     */
    private suspend fun <T> tracked(block: suspend (SocketTracker) -> T): T = coroutineScope {
        val tracker = SocketTracker()
        val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                tracker.closeAll()
            }
        }
        try {
            block(tracker)
        } finally {
            tracker.closeAll()
            watcher.cancel()
        }
    }

    private companion object {
        const val DEFAULT_HOST = "speed.cloudflare.com"
        const val REFERER = "https://speed.cloudflare.com/"
        const val ORIGIN = "https://speed.cloudflare.com"
        val PARALLEL_HOSTS = listOf(
            "t0.speed.cloudflare.com",
            "t1.speed.cloudflare.com",
            "t2.speed.cloudflare.com",
            "t3.speed.cloudflare.com",
        )
        const val LATENCY_PATH = "/__down?bytes=0"
        const val DOWNLOAD_PATH = "/__down?bytes=250000000"
        const val UPLOAD_BYTES = 50_000_000L
        const val UPLOAD_PATH = "/__up?bytes=50000000"
    }
}
