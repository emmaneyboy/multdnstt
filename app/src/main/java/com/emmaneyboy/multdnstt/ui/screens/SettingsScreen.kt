package com.emmaneyboy.multdnstt.ui.screens

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.emmaneyboy.multdnstt.BuildConfig
import com.emmaneyboy.multdnstt.data.model.AppSettings
import com.emmaneyboy.multdnstt.data.model.SplitMode
import com.emmaneyboy.multdnstt.data.model.Strategy
import com.emmaneyboy.multdnstt.data.model.ThemeMode
import com.emmaneyboy.multdnstt.ui.MainViewModel
import com.emmaneyboy.multdnstt.ui.components.ConfirmDialog
import com.emmaneyboy.multdnstt.ui.components.LabeledField
import com.emmaneyboy.multdnstt.ui.components.LabeledSwitch
import com.emmaneyboy.multdnstt.ui.components.NumberField
import com.emmaneyboy.multdnstt.ui.components.SectionCard
import com.emmaneyboy.multdnstt.ui.components.ChoiceChips
import com.emmaneyboy.multdnstt.ui.components.KeyValueRow
import com.emmaneyboy.multdnstt.ui.dialogs.ImportDialog
import com.emmaneyboy.multdnstt.util.BatteryOptimization

@Composable
fun SettingsScreen(vm: MainViewModel, onOpenLogs: () -> Unit) {
    val state by vm.state.collectAsStateWithLifecycle()
    val settings = state.settings
    val context = LocalContext.current
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current

    var draft by remember(settings) { mutableStateOf(settings) }
    var showRestore by remember { mutableStateOf(false) }
    var showImport by remember { mutableStateOf(false) }
    var showExport by remember { mutableStateOf(false) }
    val batteryIgnored = remember { BatteryOptimization.isIgnoring(context) }
    val draftDirty = draft != settings
    val dnsDirty = draft.dns1.trim() != settings.dns1 || draft.dns2.trim() != settings.dns2
    val tunnelDirty = draft.copy(dns1 = settings.dns1, dns2 = settings.dns2) != settings

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            SectionCard(title = "Appearance") {
                Text("Theme", style = MaterialTheme.typography.labelLarge)
                ChoiceChips(
                    options = ThemeMode.entries.map { it.wire to it.label },
                    selected = settings.themeMode,
                    onSelect = { value -> vm.setTheme(ThemeMode.fromWire(value)) },
                )
            }
        }

        item {
            SectionCard(
                title = "DNS tunnel",
                subtitle = "DNS1/DNS2 are used for apps routed through the VPN when mapped DNS is off.",
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    LabeledField(
                        "DNS1",
                        draft.dns1,
                        { draft = draft.copy(dns1 = it) },
                        placeholder = "8.8.8.8",
                        modifier = Modifier.weight(1f),
                    )
                    LabeledField(
                        "DNS2",
                        draft.dns2,
                        { draft = draft.copy(dns2 = it) },
                        placeholder = "8.8.4.4",
                        modifier = Modifier.weight(1f),
                    )
                }
                Text(
                    "Mapped DNS (default) answers queries locally and lets the server resolve names, so the " +
                        "UDP gateway is not needed for name resolution. With mapped DNS off, queries go to " +
                        "DNS1/DNS2 through the tunnel and require a working UDP gateway. Reconnect after applying.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(
                    enabled = dnsDirty,
                    onClick = {
                        vm.updateSettings { current ->
                            current.copy(dns1 = draft.dns1.trim(), dns2 = draft.dns2.trim())
                        }
                    },
                ) { Text("Apply DNS") }
            }
        }

        item {
            SectionCard(title = "Load balancing", subtitle = "Applies live without restarting unchanged clones.") {
                Text("Strategy", style = MaterialTheme.typography.labelLarge)
                ChoiceChips(
                    options = Strategy.entries.map { it.wire to it.label },
                    selected = settings.strategy,
                    onSelect = { value -> vm.setStrategy(Strategy.fromWire(value)) },
                )
                Text(
                    Strategy.fromWire(settings.strategy).description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        item {
            SectionCard(title = "Tunnel", subtitle = "Changes are reconciled on Apply.") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NumberField("MTU", draft.mtu, { draft = draft.copy(mtu = it) }, Modifier.weight(1f))
                    NumberField("SOCKS port", draft.socksPort, { draft = draft.copy(socksPort = it) }, Modifier.weight(1f))
                }
                LabeledField(
                    "dnstt keep-alive interval (seconds)",
                    draft.keepAliveSeconds.toString(),
                    { text ->
                        draft = draft.copy(keepAliveSeconds = text.filter { it.isDigit() }.take(4).toIntOrNull() ?: 5)
                    },
                    supportingText = "Interval for dnstt tunnel keep-alive packets. Clone health probes run every 20 seconds.",
                )
                LabeledField(
                    "Keep-alive / forward target",
                    draft.keepAliveTarget,
                    { draft = draft.copy(keepAliveTarget = it) },
                    placeholder = "1.1.1.1:443",
                    supportingText = "Host:port opened through the tunnel to confirm a clone still forwards traffic.",
                )
                HorizontalDivider()
                LabeledSwitch(
                    title = "UDP gateway (udpgw)",
                    subtitle = "Relay UDP through SSH to 127.0.0.1:7300; applied with Apply. UDP errors do not restart clones.",
                    checked = draft.udpgwEnabled,
                    onCheckedChange = { draft = draft.copy(udpgwEnabled = it) },
                )
                NumberField("Local udpgw bridge port", draft.udpgwPort, { draft = draft.copy(udpgwPort = it) })
                LabeledSwitch(
                    title = "Sticky UDP session",
                    subtitle = "Pin UDP to one clone and fail over automatically",
                    checked = draft.stickyUdp,
                    onCheckedChange = { draft = draft.copy(stickyUdp = it) },
                )
                HorizontalDivider()
                LabeledSwitch(
                    title = "Mapped DNS (recommended)",
                    subtitle = "Answer DNS inside hev-socks5-tunnel and let the server resolve names. " +
                        "Removes the UDP gateway from the DNS path and never returns AAAA records. " +
                        "DNS1/DNS2 are ignored while enabled.",
                    checked = draft.mappedDns,
                    onCheckedChange = { draft = draft.copy(mappedDns = it) },
                )
                LabeledSwitch(
                    title = "Route IPv6 in the VPN",
                    subtitle = "Only enable when the dnstt/SSH server has working IPv6. Advertising ::/0 " +
                        "with an IPv4-only server breaks dual-stack sites (Google Play, YouTube).",
                    checked = draft.ipv6Enabled,
                    onCheckedChange = { draft = draft.copy(ipv6Enabled = it) },
                )
                HorizontalDivider()
                LabeledSwitch(
                    title = "dnstt wire compatibility",
                    subtitle = "Use the original dnstt protocol (recommended for standard servers)",
                    checked = draft.dnsCompat,
                    onCheckedChange = { draft = draft.copy(dnsCompat = it) },
                )
                LabeledField(
                    "Downstream record type",
                    draft.recordType,
                    { draft = draft.copy(recordType = it) },
                    supportingText = "txt, cname, a, aaaa, mx, ns, srv (server dependent)",
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NumberField("Max QNAME", draft.maxQnameLen, { draft = draft.copy(maxQnameLen = it) }, Modifier.weight(1f))
                    NumberField("Max labels", draft.maxNumLabels, { draft = draft.copy(maxNumLabels = it) }, Modifier.weight(1f))
                }
                NumberField("Max concurrent connections", draft.maxConns, { draft = draft.copy(maxConns = it) })
                Text("Log level", style = MaterialTheme.typography.labelLarge)
                ChoiceChips(
                    options = listOf("debug" to "Debug", "info" to "Info", "warn" to "Warn", "error" to "Error"),
                    selected = settings.logLevel,
                    onSelect = { value -> vm.updateSettings { it.copy(logLevel = value) } },
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(enabled = tunnelDirty, onClick = {
                        vm.updateSettings { current ->
                            current.copy(
                                mtu = draft.mtu,
                                socksPort = draft.socksPort,
                                udpgwEnabled = draft.udpgwEnabled,
                                udpgwPort = draft.udpgwPort,
                                stickyUdp = draft.stickyUdp,
                                mappedDns = draft.mappedDns,
                                ipv6Enabled = draft.ipv6Enabled,
                                keepAliveSeconds = draft.keepAliveSeconds,
                                keepAliveTarget = draft.keepAliveTarget,
                                dnsCompat = draft.dnsCompat,
                                recordType = draft.recordType,
                                maxQnameLen = draft.maxQnameLen,
                                maxNumLabels = draft.maxNumLabels,
                                maxConns = draft.maxConns,
                                autoReconnect = draft.autoReconnect,
                            )
                        }
                    }) { Text("Apply") }
                    OutlinedButton(enabled = draftDirty, onClick = { draft = settings }) { Text("Discard") }
                }
                Text(
                    "MTU and SOCKS port changes apply on the next connection; clone and strategy edits reconcile live.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        item {
            SectionCard(title = "Battery & resilience") {
                LabeledSwitch(
                    title = "Automatic reconnect",
                    subtitle = "Reconnect degraded clones after network transitions",
                    checked = draft.autoReconnect,
                    onCheckedChange = { draft = draft.copy(autoReconnect = it) },
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.BatteryChargingFull, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        if (batteryIgnored) "Exempt from battery optimisation" else "Battery optimisation is enabled",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = {
                        runCatching { context.startActivity(BatteryOptimization.requestIgnoreIntent(context)) }
                            .onFailure { runCatching { context.startActivity(BatteryOptimization.settingsIntent()) } }
                    }) { Text("Request exemption") }
                    val oem = remember { BatteryOptimization.oemIntent(context) }
                    if (oem != null) {
                        OutlinedButton(onClick = { runCatching { context.startActivity(oem) } }) {
                            Text("OEM settings")
                        }
                    }
                }
                BatteryOptimization.tips.forEach { tip ->
                    Text(
                        "• $tip",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        item {
            SectionCard(title = "Data") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { showExport = true }, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Export")
                    }
                    OutlinedButton(onClick = { showImport = true }, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Filled.Upload, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Import")
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { vm.resetTrafficStats() }, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Filled.DeleteSweep, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Reset traffic")
                    }
                    OutlinedButton(onClick = onOpenLogs, modifier = Modifier.weight(1f)) {
                        Text("Live logs")
                    }
                }
                Text(
                    "Profiles and resolvers are preserved when restoring defaults.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        item {
            SectionCard(title = "Maintenance") {
                Button(onClick = { showRestore = true }, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Restore default settings")
                }
                Text(
                    "Resets MTU, ports, strategy, keep-alive, split selection and log level. Profiles, resolvers, clones and merges are kept.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        item {
            SectionCard(title = "About") {
                KeyValueRow("App version", "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})")
                KeyValueRow("Go core", BuildConfig.GO_CORE_VERSION)
                KeyValueRow("Package", BuildConfig.APPLICATION_ID)
                KeyValueRow("Engine", "dnstt · SSH · SOCKS5 · udpgw · hev-socks5-tunnel")
                Text(
                    "Traffic counters reset without dropping the VPN. Clone edits are reconciled by diff.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        item { Spacer(Modifier.size(24.dp)) }
    }

    if (showRestore) {
        ConfirmDialog(
            title = "Restore default settings?",
            text = "All preferences return to defaults. Profiles, resolvers, clones and merged profiles are preserved.",
            confirmLabel = "Restore",
            onConfirm = {
                vm.restoreDefaults()
                draft = AppSettings()
            },
            onDismiss = { showRestore = false },
        )
    }
    if (showImport) {
        ImportDialog(
            onDismiss = { showImport = false },
            onImport = {
                vm.importBackup(it)
                showImport = false
            },
        )
    }
    if (showExport) {
        val share = remember { vm.exportShareString() }
        val json = remember { vm.exportJson() }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = { showExport = false },
            title = { Text("Export configuration") },
            text = {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        "Shared bundles include secrets. Store them safely.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        share.take(600),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier.padding(vertical = 8.dp),
                    )
                }
            },
            confirmButton = {
                Button(onClick = { clipboard.setText(androidx.compose.ui.text.AnnotatedString(json)) }) {
                    Text("Copy JSON")
                }
            },
            dismissButton = {
                OutlinedButton(onClick = {
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, share)
                    }
                    runCatching { context.startActivity(Intent.createChooser(intent, "Share configuration")) }
                }) {
                    Icon(Icons.Filled.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Share")
                }
            },
        )
    }
}
