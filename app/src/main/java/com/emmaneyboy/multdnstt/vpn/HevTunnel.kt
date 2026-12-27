package com.emmaneyboy.multdnstt.vpn

import com.emmaneyboy.multdnstt.data.LogRepository
import hev.htproxy.TProxyService

data class HevStats(
    val txPackets: Long = 0,
    val txBytes: Long = 0,
    val rxPackets: Long = 0,
    val rxBytes: Long = 0,
    val running: Boolean = false,
    val available: Boolean = true,
)

/**
 * Thin Kotlin wrapper around hev-socks5-tunnel.
 *
 * `TProxyService` is a Kotlin object in the `hev.htproxy` package so it is
 * always compiled together with the app (no mixed Java/Kotlin source-set
 * surprises) while still matching the class name hev's JNI_OnLoad expects.
 */
object HevTunnel {

    @Volatile
    private var loadError: String? = null

    fun start(configPath: String, fd: Int): Boolean =
        runCatching { TProxyService.TProxyStartService(configPath, fd) }
            .onFailure { error ->
                loadError = error.message
                LogRepository.local("error", "hev", "native start failed: ${error.message}")
            }
            .getOrDefault(false)

    fun stop(): Boolean =
        runCatching { TProxyService.TProxyStopService() }.getOrDefault(false)

    fun isRunning(): Boolean =
        runCatching { TProxyService.TProxyIsRunning() }.getOrDefault(false)

    fun stats(): HevStats {
        val values = runCatching { TProxyService.TProxyGetStats() }.getOrElse { error ->
            loadError = error.message
            return HevStats(available = false)
        }
        if (values.size < 4) return HevStats(available = false)

        return HevStats(
            txPackets = values[0],
            txBytes = values[1],
            rxPackets = values[2],
            rxBytes = values[3],
            running = isRunning(),
            available = true,
        )
    }

    fun lookupMappedDNS(ip: String): String =
        runCatching { TProxyService.TProxyLookupMappedDNS(ip) }.getOrNull().orEmpty()

    fun lastError(): String? = loadError
}
