package com.emmaneyboy.multdnstt.ui.screens

import androidx.compose.foundation.background
import androidx.compose.material3.AssistChip
import android.widget.Toast
import androidx.compose.foundation.layout.Box
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import kotlinx.coroutines.delay
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import com.emmaneyboy.multdnstt.ui.components.SpeedChart
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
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
import com.emmaneyboy.multdnstt.util.stateLabel
import com.emmaneyboy.multdnstt.vpn.VpnState

@Composable
fun DashboardScreen(
    vm: MainViewModel,
    onNavigate: (String) -> Unit,
    onToggleVpn: () -> Unit,
    onConnectLink: (String) -> Unit,
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val vpnState by vm.vpnState.collectAsStateWithLifecycle()
    val telemetry by vm.telemetry.collectAsStateWithLifecycle()

    val snapshot = telemetry.engine
    val clones = snapshot.clones
    val usingTun = telemetry.tunRunning
    val txBytes = if (usingTun) telemetry.tunTxBytes else snapshot.totalTxBytes
    val rxBytes = if (usingTun) telemetry.tunRxBytes else snapshot.totalRxBytes
    val txBps = if (usingTun) telemetry.tunTxBps else snapshot.txBps
    val rxBps = if (usingTun) telemetry.tunRxBps else snapshot.rxBps
    val speedHistory by vm.speedHistory.collectAsStateWithLifecycle()
    val connected = vpnState is VpnState.Connected
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(connected) {
        while (connected) {
            now = System.currentTimeMillis()
            delay(1000L)
        }
    }
    var strategyMenu by remember { mutableStateOf(false) }

    val statusTitle = when (vpnState) {
        is VpnState.Connected -> "Connected"
        VpnState.Connecting -> "Connecting…"
        is VpnState.Error -> "Connection error"
        else -> "Disconnected"
    }
    val statusSubtitle = when (val value = vpnState) {
        is VpnState.Connected -> "Up for ${formatDuration(now - value.since)} · ${value.cloneCount} ${if (value.cloneCount == 1) "clone" else "clones"}"
        VpnState.Connecting -> "Establishing transports and pinning UDP"
        is VpnState.Error -> value.message
        else -> "${state.profiles.size} ${if (state.profiles.size == 1) "profile" else "profiles"} · ${state.clones.count { it.enabled }} enabled"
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
                    if (connected) {
                        Text(
                            "Data used  ↓ ${formatBytes(rxBytes)}  ·  ↑ ${formatBytes(txBytes)}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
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

                val strategy = Strategy.fromWire(state.settings.strategy)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            "Load balancing",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            "Choose how new connections are spread across clones",
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 2,
                        )
                    }
                    Box {
                        OutlinedButton(onClick = { strategyMenu = true }) {
                            Text(strategy.label.substringBefore(" ("), maxLines = 1)
                            Icon(Icons.Filled.ArrowDropDown, contentDescription = null)
                        }
                        DropdownMenu(expanded = strategyMenu, onDismissRequest = { strategyMenu = false }) {
                            Strategy.entries.forEach { option ->
                                DropdownMenuItem(
                                    text = { Text(option.label) },
                                    leadingIcon = {
                                        if (option == strategy) Icon(Icons.Filled.Check, contentDescription = null)
                                    },
                                    onClick = {
                                        strategyMenu = false
                                        vm.setStrategy(option)
                                    },
                                )
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    MiniStat(
                        "SOCKS",
                        snapshot.socksAddr.ifBlank { "127.0.0.1:${state.settings.socksPort}" },
                        Modifier.weight(1f),
                        monospace = true,
                    )
                    MiniStat("MTU", state.settings.mtu.toString(), Modifier.weight(1f))
                }
            }
        }

        // Hidden while a VPN session is up or starting; returns once disconnected.
        if (!vpnState.isActive) {
            item {
                var link by rememberSaveable { mutableStateOf("") }
                val scanContext = LocalContext.current
                var expanded by rememberSaveable { mutableStateOf(false) }
                SectionCard(
                    title = "Use a shared link",
                    subtitle = "Connect through another device's Hotshare",
                    action = {
                        TextButton(onClick = { expanded = !expanded }) {
                            Text(if (expanded) "Hide" else "Show")
                        }
                    },
                ) {
                    if (expanded) {
                    Text(
                        "Paste the socks5:// link from another device's Hotshare to route this phone " +
                            "through it, with no extra app. Uses the VPN, so all apps are covered.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = link,
                        onValueChange = { link = it },
                        label = { Text("socks5://user:pass@192.168.43.1:10808") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedButton(
                            onClick = {
                                val options = GmsBarcodeScannerOptions.Builder()
                                    .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
                                    .build()
                                GmsBarcodeScanning.getClient(scanContext, options)
                                    .startScan()
                                    .addOnSuccessListener { code ->
                                        val value = code.rawValue.orEmpty().trim()
                                        if (value.isNotEmpty()) {
                                            link = value
                                            // Connect straight away: scanning is the whole setup.
                                            onConnectLink(value)
                                        }
                                    }
                                    .addOnFailureListener {
                                        Toast.makeText(
                                            scanContext,
                                            "Scanner unavailable: ${it.message ?: "try again"}",
                                            Toast.LENGTH_LONG,
                                        ).show()
                                    }
                            },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("Scan QR")
                        }
                        Button(
                            onClick = { onConnectLink(link) },
                            enabled = link.isNotBlank(),
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("Connect via link")
                        }
                    }
                    }
                }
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
                title = "Network activity",
                subtitle = if (usingTun) "All apps through the VPN" else "Proxy traffic",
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
                SpeedChart(samples = speedHistory)
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                KeyValueRow("Connections", "${formatCount(snapshot.activeConns)} open · ${formatCount(snapshot.totalConns)} total")
                KeyValueRow("Healthy clones", "${snapshot.healthy} of ${snapshot.active}")
                KeyValueRow(
                    "UDP gateway",
                    snapshot.udpgw.pinnedCloneName.ifBlank { "idle" } + " · " +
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
                    TextButton(onClick = { onNavigate(Routes.CLONES) }) { Text("Manage") }
                },
            ) {
                if (clones.isEmpty()) {
                    Text(
                        "No clones are running yet. Create a profile and spawn clones.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    val sorted = clones.sortedBy { it.name }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 320.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        sorted.forEachIndexed { index, clone ->
                            val dot = when {
                                clone.state == "healthy" -> MaterialTheme.colorScheme.primary
                                clone.state.contains("fail", true) || clone.state.contains("error", true) ||
                                    clone.state.contains("down", true) -> MaterialTheme.colorScheme.error
                                else -> MaterialTheme.colorScheme.tertiary
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Row(
                                    modifier = Modifier.width(96.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Box(Modifier.size(10.dp).background(dot, CircleShape))
                                    Text(
                                        stateLabel(clone.state),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = dot,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        clone.name,
                                        style = MaterialTheme.typography.bodyMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        "${clone.resolver.ifBlank { "—" }} · ${formatRtt(clone.latencyMs)}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Column(horizontalAlignment = Alignment.End) {
                                    Text(formatBytes(clone.totalBytes), style = MaterialTheme.typography.labelMedium)
                                    Text(
                                        formatRate(clone.txBps + clone.rxBps),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            if (index < sorted.lastIndex) {
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                            }
                        }
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Quick add",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(1, 3, 5).forEach { count ->
                            AssistChip(
                                onClick = { vm.addClonesFromActive(count) },
                                label = { Text("+$count") },
                            )
                        }
                    }
                }
            }
        }

        item { Spacer(Modifier.size(24.dp)) }
    }
}

@Composable
private fun MiniStat(label: String, value: String, modifier: Modifier = Modifier, monospace: Boolean = false) {
    Column(modifier) {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            value,
            style = MaterialTheme.typography.bodyMedium,
            fontFamily = if (monospace) FontFamily.Monospace else null,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
