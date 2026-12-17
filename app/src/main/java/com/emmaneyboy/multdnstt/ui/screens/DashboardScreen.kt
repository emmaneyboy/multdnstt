package com.emmaneyboy.multdnstt.ui.screens

import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.emmaneyboy.multdnstt.data.model.SplitMode
import com.emmaneyboy.multdnstt.data.model.Strategy
import com.emmaneyboy.multdnstt.ui.MainViewModel
import com.emmaneyboy.multdnstt.ui.components.EmptyState
import com.emmaneyboy.multdnstt.ui.components.SectionCard
import com.emmaneyboy.multdnstt.ui.components.StatTile
import com.emmaneyboy.multdnstt.ui.navigation.Routes
import com.emmaneyboy.multdnstt.util.BatteryOptimization
import com.emmaneyboy.multdnstt.util.formatBytes
import com.emmaneyboy.multdnstt.util.formatCount
import com.emmaneyboy.multdnstt.util.formatDuration
import com.emmaneyboy.multdnstt.util.formatRate
import com.emmaneyboy.multdnstt.vpn.VpnState
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning

/**
 * Home: one clear action (the connect button), live speed, a two-line health
 * summary and, when disconnected, the "use a shared link" entry point.
 * Per-tunnel detail lives in the Tunnels tab and sharing in the Share tab.
 */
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
    val context = LocalContext.current

    val snapshot = telemetry.engine
    val usingTun = telemetry.tunRunning
    val txBytes = if (usingTun) telemetry.tunTxBytes else snapshot.totalTxBytes
    val rxBytes = if (usingTun) telemetry.tunRxBytes else snapshot.totalRxBytes
    val txBps = if (usingTun) telemetry.tunTxBps else snapshot.txBps
    val rxBps = if (usingTun) telemetry.tunRxBps else snapshot.rxBps
    val connected = vpnState is VpnState.Connected
    val connecting = vpnState is VpnState.Connecting
    val batteryIgnored = remember { BatteryOptimization.isIgnoring(context) }
    val mode = SplitMode.fromWire(state.settings.splitMode)

    val statusTitle = when (vpnState) {
        is VpnState.Connected -> "Connected"
        VpnState.Connecting -> "Connecting…"
        is VpnState.Error -> "Connection error"
        else -> "Disconnected"
    }
    val statusSubtitle = when (val value = vpnState) {
        is VpnState.Connected -> "Up for ${formatDuration(System.currentTimeMillis() - value.since)} · tap to disconnect"
        VpnState.Connecting -> "Establishing transports and pinning UDP"
        is VpnState.Error -> value.message
        else -> "Tap to connect · ${state.clones.count { it.enabled }} tunnel(s) enabled"
    }

    val scheme = MaterialTheme.colorScheme
    val tunnelsValue = if (connected) {
        "${snapshot.healthy} of ${snapshot.active} healthy"
    } else {
        "${state.clones.count { it.enabled }} enabled"
    }
    val tunnelsDot = when {
        !connected -> scheme.outline
        snapshot.healthy > 0 -> scheme.primary
        else -> scheme.error
    }
    val udpHealth = snapshot.udpgw.health.ifBlank {
        when {
            !snapshot.udpgw.enabled -> "disabled"
            snapshot.running -> "unavailable"
            else -> "idle"
        }
    }
    val udpDot = when {
        snapshot.udpgw.health == "healthy" -> scheme.primary
        connected && snapshot.udpgw.enabled -> scheme.tertiary
        else -> scheme.outline
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            ConnectHero(
                title = statusTitle,
                subtitle = statusSubtitle,
                connected = connected,
                connecting = connecting,
                isError = vpnState is VpnState.Error,
                onClick = onToggleVpn,
            )
        }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                FilledTonalButton(onClick = { onNavigate(Routes.SPLIT) }) { Text(mode.label) }
                Text(
                    text = "${Strategy.fromWire(state.settings.strategy).label} · MTU ${state.settings.mtu}",
                    style = MaterialTheme.typography.labelMedium,
                    color = scheme.onSurfaceVariant,
                )
            }
        }

        item {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                StatTile("Upload", formatRate(txBps), Modifier.weight(1f), secondary = formatBytes(txBytes))
                StatTile("Download", formatRate(rxBps), Modifier.weight(1f), secondary = formatBytes(rxBytes))
            }
        }

        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = scheme.surface),
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
            ) {
                Column {
                    HealthRow(tunnelsDot, "Tunnels", tunnelsValue) { onNavigate(Routes.CLONES) }
                    HorizontalDivider(Modifier.padding(horizontal = 14.dp))
                    HealthRow(udpDot, "UDP gateway", udpHealth, null)
                }
            }
        }

        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "Total ${formatBytes(txBytes + rxBytes)} · ${formatCount(snapshot.totalConns)} connections · " +
                        "${formatCount(snapshot.activeConns)} open",
                    style = MaterialTheme.typography.labelMedium,
                    color = scheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { vm.resetTrafficStats() }) { Text("Reset") }
            }
        }

        if (!vpnState.isActive) {
            item {
                var link by rememberSaveable { mutableStateOf("") }
                val scanContext = LocalContext.current
                SectionCard(
                    title = "Use a shared link",
                    subtitle = "Join another device's connection with no extra app. Uses the VPN, so every app is covered.",
                ) {
                    Button(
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
                                        // Scanning is the whole setup, so connect straight away.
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
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp),
                    ) {
                        Icon(Icons.Filled.QrCodeScanner, contentDescription = null, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(8.dp))
                        Text("Scan QR")
                    }
                    OutlinedTextField(
                        value = link,
                        onValueChange = { link = it },
                        label = { Text("or paste socks5://user:pass@192.168.43.1:10808") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedButton(
                        onClick = { onConnectLink(link) },
                        enabled = link.isNotBlank(),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Connect via link")
                    }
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

        if (state.profiles.isEmpty()) {
            item {
                SectionCard(title = "Quick start") {
                    EmptyState(
                        icon = Icons.Filled.Add,
                        title = "Add your first profile",
                        text = "Enter your dnstt domain, server public key and SSH credentials, then spawn tunnels.",
                        actionLabel = "Create profile",
                        onAction = { onNavigate(Routes.PROFILES) },
                    )
                }
            }
        }

        item { Spacer(Modifier.size(24.dp)) }
    }
}

@Composable
private fun ConnectHero(
    title: String,
    subtitle: String,
    connected: Boolean,
    connecting: Boolean,
    isError: Boolean,
    onClick: () -> Unit,
) {
    val scheme = MaterialTheme.colorScheme
    val ring = when {
        isError -> scheme.errorContainer
        connected -> scheme.primaryContainer
        else -> scheme.surfaceVariant
    }
    val fill = if (connected) scheme.primary else scheme.surface
    val iconTint = if (connected) scheme.onPrimary else scheme.onSurfaceVariant
    val label = if (connected || connecting) "Disconnect" else "Connect"
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .size(176.dp)
                .border(6.dp, ring, CircleShape)
                .padding(14.dp),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clip(CircleShape)
                    .background(fill)
                    .clickable(onClickLabel = label, role = Role.Button, onClick = onClick),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Filled.PowerSettingsNew,
                    contentDescription = label,
                    tint = iconTint,
                    modifier = Modifier.size(52.dp),
                )
            }
            if (connecting) {
                CircularProgressIndicator(modifier = Modifier.fillMaxSize(), strokeWidth = 4.dp)
            }
        }
        Text(
            title,
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center,
        )
        Text(
            subtitle,
            style = MaterialTheme.typography.bodyMedium,
            color = scheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 16.dp),
        )
    }
}

@Composable
private fun HealthRow(dot: Color, title: String, value: String, onClick: (() -> Unit)?) {
    val base = Modifier
        .fillMaxWidth()
        .heightIn(min = 52.dp)
    val rowModifier = if (onClick != null) base.clickable(onClick = onClick) else base
    Row(
        modifier = rowModifier.padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(dot),
        )
        Text(title, style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
        Text(value, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (onClick != null) {
            Icon(Icons.Filled.ChevronRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}
