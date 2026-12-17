package com.emmaneyboy.multdnstt.engine

import com.emmaneyboy.multdnstt.core.Core
import com.emmaneyboy.multdnstt.core.Engine
import com.emmaneyboy.multdnstt.core.SocketProtector
import kotlinx.serialization.json.Json

/**
 * Owns the single gomobile Engine instance. All methods are safe to call from
 * IO dispatchers; nothing here blocks the main thread on purpose.
 */
object EngineHolder {

    private val json = Json { ignoreUnknownKeys = true }

    private val lock = Any()
    private var engine: Engine? = null

    fun current(): Engine? = synchronized(lock) { engine }

    @Throws(Exception::class)
    fun start(configJson: String, protector: SocketProtector): Engine {
        val previous = synchronized(lock) {
            val old = engine
            engine = null
            old
        }
        previous?.let { runCatching { it.stop() }; runCatching { it.close() } }

        val created = Core.newEngine(configJson)
        created.setProtector(protector)
        try {
            created.start()
        } catch (t: Throwable) {
            runCatching { created.close() }
            throw t
        }
        synchronized(lock) { engine = created }
        return created
    }

    fun stop() {
        val toStop = synchronized(lock) {
            val old = engine
            engine = null
            old
        }
        toStop ?: return
        runCatching { toStop.stop() }
        runCatching { toStop.close() }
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
        current()?.let { runCatching { it.notifyNetworkChange() } }
    }

    fun updateConfig(configJson: String): ReconcileReport? {
        val e = current() ?: return null
        return runCatching {
            val raw = e.updateConfig(configJson)
            json.decodeFromString(ReconcileReport.serializer(), raw)
        }.onFailure {
            com.emmaneyboy.multdnstt.data.LogRepository.local("error", "engine", "reconcile failed: ${it.message}")
        }.getOrNull()
    }

    fun ping(request: PingRequest): PingReport? {
        val e = current() ?: return null
        return runCatching {
            json.decodeFromString(PingReport.serializer(), e.ping(json.encodeToString(PingRequest.serializer(), request)))
        }.getOrNull()
    }

    fun recoverClone(id: String): Boolean {
        val e = current() ?: return false
        return runCatching { e.recoverClone(id) }.getOrDefault(false)
    }
}
