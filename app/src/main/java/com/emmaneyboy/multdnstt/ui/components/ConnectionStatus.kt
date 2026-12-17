package com.emmaneyboy.multdnstt.ui.components

import com.emmaneyboy.multdnstt.engine.Telemetry
import com.emmaneyboy.multdnstt.vpn.VpnState

data class ConnectionStatus(
    val label: String,
    val tone: StatusTone,
    val viaLink: Boolean = false,
)

/**
 * Single connection-status vocabulary shared by both apps:
 * Disconnected / Connecting… / Connected / Degraded / Error.
 *
 * "Degraded" only appears after connect when an enabled tunnel is actually
 * reporting a problem (degraded/quarantined/error/stopped) or when no tunnel
 * is healthy and none are still connecting. Tunnels that are merely connecting
 * during startup are not treated as a failed diagnosis.
 */
fun connectionStatus(
    vpnState: VpnState,
    telemetry: Telemetry,
): ConnectionStatus = when (vpnState) {
    is VpnState.Connected -> {
        val snapshot = telemetry.engine
        val enabled = snapshot.clones.filter { it.enabled }
        val pending = enabled.any { it.state == "connecting" || it.state == "reconnecting" }
        val problematic = enabled.any {
            it.state == "degraded" ||
                it.state == "quarantined" ||
                it.state == "error" ||
                it.state == "unavailable"
        }
        val healthy = enabled.count { it.state == "healthy" }
        val missingHealthy = enabled.isNotEmpty() && healthy == 0 && !pending
        val someMissing = healthy < enabled.size && !pending
        if (snapshot.running && enabled.isNotEmpty() && (problematic || missingHealthy || someMissing)) {
            ConnectionStatus("Degraded", StatusTone.Warn, viaLink = vpnState.viaLink)
        } else {
            ConnectionStatus("Connected", StatusTone.Healthy, viaLink = vpnState.viaLink)
        }
    }

    VpnState.Connecting -> ConnectionStatus("Connecting…", StatusTone.Info)
    is VpnState.Error -> ConnectionStatus("Error", StatusTone.Error)
    else -> ConnectionStatus("Disconnected", StatusTone.Neutral)
}
