package com.emmaneyboy.multdnstt.ui.screens

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.emmaneyboy.multdnstt.data.model.SplitMode
import com.emmaneyboy.multdnstt.data.model.Strategy
import com.emmaneyboy.multdnstt.ui.MainViewModel
import com.emmaneyboy.multdnstt.ui.components.EmptyState
import com.emmaneyboy.multdnstt.ui.components.LabeledSwitch
import com.emmaneyboy.multdnstt.ui.components.QrCodeImage
import com.emmaneyboy.multdnstt.ui.components.SectionCard
import com.emmaneyboy.multdnstt.ui.components.StatTile
import com.emmaneyboy.multdnstt.ui.components.StateChip
import com.emmaneyboy.multdnstt.ui.navigation.Routes
import com.emmaneyboy.multdnstt.util.BatteryOptimization
import com.emmaneyboy.multdnstt.util.HotshareUrl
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
    onConnectLink: (String) -> Unit,
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val vpnState by vm.vpnState.collectAsStateWithLifecycle()
    val telemetry by vm.telemetry.collectAsStateWithLifecycle()
    val hotshareAddress by vm.hotshareAddress.collectAsStateWithLifecycle()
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
    val batteryIgnored = remember { BatteryOptimization.isIgnoring(context) }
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
            Card(
                colors = CardDefaults.cardColors(
                    containerColor = if (connected) {
                        MaterialTheme.colorScheme.primaryContainer
                    } else {
                        MaterialTheme.colorScheme.surface
                    },
                ),
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
            ) {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(48.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Shield,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimary,
                                modifier = Modifier.padding(11.dp),
                            )
                        }
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                statusTitle,
                                style = MaterialTheme.typography.headlineSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                statusSubtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (snapshot.running) {
                            Icon(
                                Icons.Filled.Speed,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }

                    if (vpnState is VpnState.Connecting) {
                        androidx.compose.material3.LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Button(
                            onClick = onToggleVpn,
                            modifier = Modifier.weight(1f),
                        ) {
                            Icon(
                                if (vpnState.isActive) Icons.Filled.Delete else Icons.Filled.PlayArrow,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(6.dp))
                            Text(if (vpnState.isActive) "Disconnect" else "Connect")
                        }
                        FilledTonalButton(
                            onClick = { onNavigate(Routes.SPLIT) },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(mode.label)
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        Text(
                            text = Strategy.fromWire(state.settings.strategy).label,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = "socks ${snapshot.socksAddr.ifBlank { "127.0.0.1:${state.settings.socksPort}" }}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = "MTU ${state.settings.mtu}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }

        if (!vpnState.isActive) {
            item {
                var link by rememberSaveable { mutableStateOf("") }
                val scanContext = LocalContext.current
                SectionCard(title = "Use a shared link") {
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

        if (connected) {
            item {
                SectionCard(
                    title = "Hotshare (SOCKS5 + HTTP)",
                    subtitle = "Optional LAN/hotspot sharing of the running balancer.",
                ) {
                    LabeledSwitch(
                        title = "Share SOCKS5 on local network",
                        subtitle = "Off keeps the balancer loopback-only. udpgw is never exposed.",
                        checked = state.settings.share.enabled,
                        onCheckedChange = { vm.setHotshareEnabled(it) },
                    )
                    if (state.settings.share.enabled) {
                        if (snapshot.share.lastError.isNotBlank()) {
                            Text(
                                "Listener error: ${snapshot.share.lastError}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                        val address = hotshareAddress
                        if (address == null) {
                            Text(
                                "Waiting for a usable Wi-Fi or hotspot IPv4 address…",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            val port = snapshot.share.port.takeIf { it in 1..65535 }
                                ?: state.settings.socksPort
                            val socksUrl = HotshareUrl.build(
                                ip = address.ip,
                                port = port,
                                authMode = state.settings.share.authMode,
                                username = state.settings.share.username,
                                password = state.settings.share.password,
                            )
                            val httpUrl = if (state.settings.share.httpEnabled) {
                                HotshareUrl.build(
                                    ip = address.ip,
                                    port = port,
                                    authMode = state.settings.share.authMode,
                                    username = state.settings.share.username,
                                    password = state.settings.share.password,
                                    scheme = "http",
                                )
                            } else {
                                null
                            }
                            Text(
                                "${address.interfaceName} · ${address.ip}" +
                                    if (address.hotspot) " · hotspot" else " · Wi-Fi/LAN",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            // One endpoint at a time: tabs switch between SOCKS5 and
                            // HTTP so the card keeps a single, compact layout.
                            val endpoints = buildList {
                                add("SOCKS5" to socksUrl)
                                if (httpUrl != null) add("HTTP" to httpUrl)
                            }
                            var selectedTab by rememberSaveable { mutableStateOf(0) }
                            val tab = selectedTab.coerceIn(0, endpoints.lastIndex)
                            if (endpoints.size > 1) {
                                TabRow(selectedTabIndex = tab) {
                                    endpoints.forEachIndexed { index, (label, _) ->
                                        Tab(
                                            selected = tab == index,
                                            onClick = { selectedTab = index },
                                            text = { Text(label) },
                                        )
                                    }
                                }
                            }
                            HotshareEndpoint("${endpoints[tab].first} proxy", endpoints[tab].second)
                            Text(
                                "Bandwidth warning: every shared connection uses this phone's tunnel and mobile/Wi-Fi link. " +
                                    "HTTP mode carries HTTP/HTTPS (CONNECT) TCP traffic only; use SOCKS5 for UDP. " +
                                    "Use auth on untrusted networks and disable Hotshare when finished.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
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
                    StatTile("TX / s", formatRate(txBps), Modifier.weight(1f))
                    StatTile("RX / s", formatRate(rxBps), Modifier.weight(1f))
                    StatTile("Total / s", formatRate(totalBps), Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StatTile("TX", formatBytes(txBytes), Modifier.weight(1f), secondary = "${formatCount(snapshot.totalConns)} conns")
                    StatTile("RX", formatBytes(rxBytes), Modifier.weight(1f))
                    StatTile("Total", formatBytes(txBytes + rxBytes), Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StatTile(
                        "Active clones",
                        snapshot.active.toString(),
                        Modifier.weight(1f),
                        secondary = "${snapshot.healthy} healthy",
                    )
                    StatTile("Open conns", formatCount(snapshot.activeConns), Modifier.weight(1f))
                    StatTile(
                        "UDPGW",
                        snapshot.udpgw.pinnedCloneName.ifBlank { "idle" },
                        Modifier.weight(1f),
                        secondary = snapshot.udpgw.health.ifBlank {
                            when {
                                !snapshot.udpgw.enabled -> "disabled"
                                snapshot.running -> "unavailable"
                                else -> "idle"
                            }
                        },
                    )
                }
            }
        }

        if (!batteryIgnored) {
            item {
                SectionCard(title = "Battery optimization") {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Filled.BatteryChargingFull, contentDescription = null)
                        Spacer(Modifier.width(10.dp))
                        Text(
                            "Android may freeze the tunnel in the background. Allow multdnstt to ignore battery optimization.",
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            val intent = BatteryOptimization.requestIgnoreIntent(context)
                            runCatching { context.startActivity(intent) }
                                .onFailure {
                                    runCatching {
                                        context.startActivity(BatteryOptimization.settingsIntent())
                                    }
                                }
                        }) { Text("Fix now") }
                        OutlinedButton(onClick = { onNavigate(Routes.SETTINGS) }) { Text("Details") }
                    }
                }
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

@Composable
private fun HotshareEndpoint(title: String, url: String) {
    val context = LocalContext.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.labelLarge)
        SelectionContainer {
            Text(
                url,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = {
                    val clipboard = context.getSystemService(ClipboardManager::class.java)
                    clipboard?.setPrimaryClip(ClipData.newPlainText(title, url))
                    Toast.makeText(context, "$title URL copied", Toast.LENGTH_SHORT).show()
                },
                modifier = Modifier.weight(1f),
            ) { Text("Copy URL") }
            Button(
                onClick = {
                    val share = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, url)
                    }
                    runCatching {
                        context.startActivity(Intent.createChooser(share, "Share $title URL"))
                    }
                },
                modifier = Modifier.weight(1f),
            ) { Text("Share URL") }
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color.White)
                .padding(12.dp),
            contentAlignment = Alignment.Center,
        ) {
            QrCodeImage(url = url, modifier = Modifier.size(220.dp))
        }
    }
}
