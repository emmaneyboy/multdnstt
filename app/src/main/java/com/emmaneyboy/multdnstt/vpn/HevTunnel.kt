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
 * Thin Kotlin wrapper around hev-socks5-tunnel. hev bridges the TUN fd to the
 * Go SOCKS5 balancer on 127.0.0.1:10808 with almost zero overhead.
 */
object HevTunnel {

    @Volatile
    private var loadError: String? = null

    fun start(configPath: String, fd: Int): Boolean {
        val result = runCatching { TProxyService.TProxyStartService(configPath, fd) }
            .getOrElse { error ->
                loadError = error.message
                LogRepository.local("error", "hev", "native start failed: ${error.message}")
                false
            }
        if (!result) {
            LogRepository.local("error", "hev", "hev-socks5-tunnel refused to start (check native libs)")
        }
        return result
    }

    fun stop(): Boolean = runCatching { TProxyService.TProxyStopService() }.getOrDefault(false)

    fun isRunning(): Boolean = runCatching { TProxyService.TProxyIsRunning() }.getOrDefault(false)

    fun stats(): HevStats {
        val values = runCatching { TProxyService.TProxyGetStats() }.getOrElse {
            loadError = it.message
            return HevStats(available = false)
        } ?: return HevStats(available = false)
        if (values.size < 4) return HevStats(available = false)
        return HevStats(
            txPackets = values[0],
            txBytes = values[1],
            rxPackets = values[2],
            rxBytes = values[3],
            running = HevTunnel.isRunning(),
            available = true,
        )
    }

    fun lastError(): String? = loadError
}
