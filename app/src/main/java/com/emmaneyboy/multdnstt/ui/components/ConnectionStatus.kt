package com.emmaneyboy.multdnstt.ui.components

import com.emmaneyboy.multdnstt.engine.Telemetry
import com.emmaneyboy.multdnstt.vpn.VpnState

data class ConnectionStatus(
    val label: String,
    val tone: StatusTone,
)

/**
 * Single connection-status vocabulary shared by both apps:
 * Disconnected / Connecting… / Connected / Degraded / Error.
 */
fun connectionStatus(
    vpnState: VpnState,
    telemetry: Telemetry,
): ConnectionStatus = when (vpnState) {
    is VpnState.Connected -> {
        val snapshot = telemetry.engine
        val enabled = snapshot.clones.count { it.enabled }
        val healthy = snapshot.healthy
        if (snapshot.running && enabled > 0 && healthy < enabled) {
            ConnectionStatus("Degraded", StatusTone.Warn)
        } else {
            ConnectionStatus("Connected", StatusTone.Healthy)
        }
    }

    VpnState.Connecting -> ConnectionStatus("Connecting…", StatusTone.Info)
    is VpnState.Error -> ConnectionStatus("Error", StatusTone.Error)
    else -> ConnectionStatus("Disconnected", StatusTone.Neutral)
}
