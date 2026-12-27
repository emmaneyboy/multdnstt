package com.emmaneyboy.multdnstt.engine

import com.emmaneyboy.multdnstt.core.Core
import com.emmaneyboy.multdnstt.core.Engine
import com.emmaneyboy.multdnstt.core.MappedDNSResolver
import com.emmaneyboy.multdnstt.core.SocketProtector
import com.emmaneyboy.multdnstt.data.LogRepository
import com.emmaneyboy.multdnstt.vpn.HevTunnel
import kotlinx.serialization.json.Json
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Owns the single gomobile Engine instance. All lifecycle transitions are
 * serialised; read-only telemetry calls use the volatile current reference so
 * UI polling never blocks a start/stop on the main thread.
 */
object EngineHolder {

    private val json = Json { ignoreUnknownKeys = true }
    private val lifecycle = ReentrantLock()

    @Volatile
    private var engine: Engine? = null

    private val mappedDNSResolver = object : MappedDNSResolver {
        override fun lookupMappedDNS(ip: String): String = HevTunnel.lookupMappedDNS(ip)
    }

    fun current(): Engine? = engine

    private fun dispose(target: Engine) {
        runCatching { target.stop() }
        runCatching { target.close() }
    }

    /**
     * Deliberate full engine start/restart. The replacement Engine object and
     * its socket protector are constructed before the old engine is stopped, so
     * an invalid configuration never drops a running tunnel. The old engine
     * releases its fixed SOCKS/hev listener ports immediately before the
     * replacement starts binding them, and is restarted if the replacement
     * cannot come up. Normal clone reconnects use [reconnectAll] instead.
     */
    @Throws(Exception::class)
    fun start(configJson: String, protector: SocketProtector): Engine = lifecycle.withLock {
        val created = Core.newEngine(configJson)
        try {
            created.setProtector(protector)
            created.setMappedDNSResolver(mappedDNSResolver)
        } catch (t: Throwable) {
            runCatching { created.close() }
            throw t
        }
        val previous = engine
        if (previous != null) {
            // Both engines bind the same fixed SOCKS port, so the old one must
            // release it first. It stays reachable for rollback until the new
            // engine has started successfully.
            runCatching { previous.stop() }
        }
        try {
            created.start()
        } catch (t: Throwable) {
            runCatching { created.close() }
            if (previous != null) {
                runCatching { previous.start() }
            }
            throw t
        }
        engine = created
        previous?.let { old ->
            runCatching { old.close() }
        }
        created
    }

    fun stop() {
        lifecycle.withLock {
            val old = engine
            engine = null
            old?.let { dispose(it) }
        }
    }

    /**
     * Rebuilds clone transports inside the existing engine. This never stops
     * the engine, the VPN service or the Android TUN device.
     */
    fun reconnectAll(): Boolean = lifecycle.withLock {
        val e = engine ?: return@withLock false
        return@withLock runCatching { e.reconnectAll() }
            .onFailure { LogRepository.local("warn", "engine", "clone reconnect request failed: ${it.message}") }
            .isSuccess
    }

    fun isRunning(): Boolean = current()?.isRunning() ?: false

    fun snapshot(): EngineSnapshot? {
        val e = current() ?: return null
        return runCatching { json.decodeFromString(EngineSnapshot.serializer(), e.snapshot()) }
            .getOrNull()
    }

    fun drainLogs(): List<LogLine> {
        val e = current() ?: return emptyList()
        return runCatching {
            json.decodeFromString(kotlinx.serialization.builtins.ListSerializer(LogLine.serializer()), e.drainLogs())
        }.getOrDefault(emptyList())
    }

    fun resetStats() {
        current()?.let { runCatching { it.resetStats() } }
    }

    fun notifyNetworkChange() {
        lifecycle.withLock {
            current()?.let { runCatching { it.notifyNetworkChange() } }
        }
    }

    fun updateConfig(configJson: String): ReconcileReport? = lifecycle.withLock {
        val e = engine ?: return@withLock null
        return@withLock runCatching {
            val raw = e.updateConfig(configJson)
            json.decodeFromString(ReconcileReport.serializer(), raw)
        }.onFailure {
            LogRepository.local("error", "engine", "reconcile failed: ${it.message}")
        }.getOrNull()
    }

    fun ping(request: PingRequest): PingReport? {
        val e = current() ?: return null
        return runCatching {
            json.decodeFromString(PingReport.serializer(), e.ping(json.encodeToString(PingRequest.serializer(), request)))
        }.getOrNull()
    }

    fun recoverClone(id: String): Boolean = lifecycle.withLock {
        val e = engine ?: return@withLock false
        return@withLock runCatching { e.recoverClone(id) }.getOrDefault(false)
    }
}
