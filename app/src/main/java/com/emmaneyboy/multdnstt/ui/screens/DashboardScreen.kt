package com.emmaneyboy.multdnstt.ui.screens

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.emmaneyboy.multdnstt.data.model.SplitMode
import com.emmaneyboy.multdnstt.data.model.Strategy
import com.emmaneyboy.multdnstt.ui.MainViewModel
import com.emmaneyboy.multdnstt.ui.components.EmptyState
import com.emmaneyboy.multdnstt.ui.components.KeyValueRow
import com.emmaneyboy.multdnstt.ui.components.SectionCard
import com.emmaneyboy.multdnstt.ui.components.StatTile
import com.emmaneyboy.multdnstt.ui.components.StateChip
import com.emmaneyboy.multdnstt.ui.navigation.Routes
import com.emmaneyboy.multdnstt.util.formatBytes
import com.emmaneyboy.multdnstt.util.formatCount
import com.emmaneyboy.multdnstt.util.formatDuration
import com.emmaneyboy.multdnstt.util.formatRate
import com.emmaneyboy.multdnstt.util.formatRtt
import com.emmaneyboy.multdnstt.vpn.VpnState

@Composable
fun DashboardScreen(
    vm: MainViewModel,
    onNavigate: (String) -> Unit,
    onToggleVpn: () -> Unit,
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val vpnState by vm.vpnState.collectAsStateWithLifecycle()
    val telemetry by vm.telemetry.collectAsStateWithLifecycle()
    val context = LocalContext.current

    val snapshot = telemetry.engine
    val clones = snapshot.clones
    val usingTun = telemetry.tunRunning
    val txBytes = if (usingTun) telemetry.tunTxBytes else snapshot.totalTxBytes
    val rxBytes = if (usingTun) telemetry.tunRxBytes else snapshot.totalRxBytes
    val txBps = if (usingTun) telemetry.tunTxBps else snapshot.txBps
    val rxBps = if (usingTun) telemetry.tunRxBps else snapshot.rxBps
    val totalBps = txBps + rxBps
    val connected = vpnState is VpnState.Connected
    val mode = SplitMode.fromWire(state.settings.splitMode)

    val statusTitle = when (vpnState) {
        is VpnState.Connected -> "Connected"
        VpnState.Connecting -> "Connecting…"
        is VpnState.Error -> "Connection error"
        else -> "Disconnected"
    }
    val statusSubtitle = when (val value = vpnState) {
        is VpnState.Connected -> "Up for ${formatDuration(System.currentTimeMillis() - value.since)} · ${value.cloneCount} clone(s)"
        VpnState.Connecting -> "Establishing transports and pinning UDP"
        is VpnState.Error -> value.message
        else -> "${state.profiles.size} profile(s) · ${state.clones.count { it.enabled }} enabled clone(s)"
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            SectionCard {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Surface(
                        shape = CircleShape,
                        color = when {
                            connected -> MaterialTheme.colorScheme.primary
                            vpnState is VpnState.Error -> MaterialTheme.colorScheme.errorContainer
                            else -> MaterialTheme.colorScheme.surfaceVariant
                        },
                        modifier = Modifier.size(80.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Shield,
                            contentDescription = null,
                            tint = when {
                                connected -> MaterialTheme.colorScheme.onPrimary
                                vpnState is VpnState.Error -> MaterialTheme.colorScheme.onErrorContainer
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            },
                            modifier = Modifier.padding(20.dp),
                        )
                    }
                    Text(statusTitle, style = MaterialTheme.typography.headlineSmall)
                    Text(
                        statusSubtitle,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                }

                if (vpnState is VpnState.Connecting) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }

                Button(
                    onClick = onToggleVpn,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 52.dp),
                ) {
                    Icon(
                        if (vpnState.isActive) Icons.Filled.Close else Icons.Filled.PlayArrow,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(if (vpnState.isActive) "Disconnect" else "Connect")
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Split tunneling",
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { onNavigate(Routes.SPLIT) }) { Text(mode.label) }
                }
                KeyValueRow("Strategy", Strategy.fromWire(state.settings.strategy).label)
                KeyValueRow(
                    "SOCKS",
                    snapshot.socksAddr.ifBlank { "127.0.0.1:${state.settings.socksPort}" },
                    monospace = true,
                )
                KeyValueRow("MTU", state.settings.mtu.toString())
            }
        }

        if (state.profiles.isEmpty()) {
            item {
                SectionCard(title = "Quick start") {
                    EmptyState(
                        icon = Icons.Filled.Add,
                        title = "Add your first profile",
                        text = "Enter your dnstt domain, server public key and SSH credentials, then spawn clones.",
                        actionLabel = "Create profile",
                        onAction = { onNavigate(Routes.PROFILES) },
                    )
                }
            }
        }

        item {
            SectionCard(
                title = "Traffic",
                subtitle = if (usingTun) "TUN interface counters (all apps)" else "Proxy counters",
                action = {
                    TextButton(onClick = { vm.resetTrafficStats() }) {
                        Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Reset")
                    }
                },
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StatTile("Download", formatRate(rxBps), Modifier.weight(1f), secondary = "${formatBytes(rxBytes)} total")
                    StatTile("Upload", formatRate(txBps), Modifier.weight(1f), secondary = "${formatBytes(txBytes)} total")
                }
                KeyValueRow("Combined speed", formatRate(totalBps))
                KeyValueRow("Total data", formatBytes(txBytes + rxBytes))
                KeyValueRow("Connections", "${formatCount(snapshot.activeConns)} open, ${formatCount(snapshot.totalConns)} total")
                KeyValueRow("Active clones", "${snapshot.active} (${snapshot.healthy} healthy)")
                KeyValueRow(
                    "UDPGW",
                    snapshot.udpgw.pinnedCloneName.ifBlank { "idle" } + ", " +
                        snapshot.udpgw.health.ifBlank {
                            when {
                                !snapshot.udpgw.enabled -> "disabled"
                                snapshot.running -> "unavailable"
                                else -> "idle"
                            }
                        },
                )
            }
        }

        item {
            SectionCard(
                title = "Clones",
                subtitle = "${clones.count { it.enabled }} enabled · ${clones.count { it.state == "healthy" }} healthy",
                action = {
                    Row {
                        listOf(1, 3, 5).forEach { count ->
                            TextButton(onClick = { vm.addClonesFromActive(count) }) { Text("+$count") }
                        }
                    }
                },
            ) {
                if (clones.isEmpty()) {
                    Text(
                        "No clones are running yet. Create a profile and spawn clones.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 288.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        clones.sortedBy { it.name }.forEach { clone ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                StateChip(clone.state)
                                Column(Modifier.weight(1f)) {
                                    Text(clone.name, style = MaterialTheme.typography.bodyMedium)
                                    Text(
                                        "${clone.resolver.ifBlank { "—" }} · ${formatRtt(clone.latencyMs)}" +
                                            (if (clone.resolverState.isNotBlank()) " · ${clone.resolverState}" else "") +
                                            " · score ${clone.score}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Text(
                                    formatBytes(clone.totalBytes) + " · " + formatRate(clone.txBps + clone.rxBps),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { onNavigate(Routes.CLONES) }, modifier = Modifier.weight(1f)) {
                        Text("Manage clones")
                    }
                    OutlinedButton(onClick = { onNavigate(Routes.LOGS) }, modifier = Modifier.weight(1f)) {
                        Text("Live logs")
                    }
                }
            }
        }

        item {
            SectionCard(title = "Diagnostics") {
                Text(
                    "Run a non-disruptive reachability test through every healthy clone and resolver.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { onNavigate(Routes.DIAGNOSTICS) }, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Filled.BugReport, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Ping test")
                    }
                    TextButton(onClick = {
                        val share = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_TEXT, vm.exportProfilesShareString())
                        }
                        runCatching {
                            context.startActivity(Intent.createChooser(share, "Share profiles"))
                        }
                    }) { Text("Share profiles") }
                }
            }
        }

        item { Spacer(Modifier.size(24.dp)) }
    }
}
