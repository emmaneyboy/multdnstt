package com.emmaneyboy.multdnstt.ui.screens

import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.emmaneyboy.multdnstt.BuildConfig
import com.emmaneyboy.multdnstt.data.model.AppSettings
import com.emmaneyboy.multdnstt.data.model.BalancerProfile
import com.emmaneyboy.multdnstt.data.model.SshCipher
import com.emmaneyboy.multdnstt.data.model.Strategy
import com.emmaneyboy.multdnstt.data.model.ThemeMode
import com.emmaneyboy.multdnstt.data.model.TransportPreset
import com.emmaneyboy.multdnstt.ui.MainViewModel
import com.emmaneyboy.multdnstt.ui.components.ConfirmDialog
import com.emmaneyboy.multdnstt.ui.components.LabeledField
import com.emmaneyboy.multdnstt.ui.components.LabeledSwitch
import com.emmaneyboy.multdnstt.ui.components.NumberField
import com.emmaneyboy.multdnstt.ui.components.CollapsibleCard
import com.emmaneyboy.multdnstt.ui.components.ChoiceChips
import com.emmaneyboy.multdnstt.ui.components.KeyValueRow
import com.emmaneyboy.multdnstt.util.BatteryOptimization

@Composable
fun SettingsScreen(vm: MainViewModel) {
    val state by vm.state.collectAsStateWithLifecycle()
    val settings = state.settings
    val context = LocalContext.current

    var draft by remember(settings) { mutableStateOf(settings) }
    var showRestore by remember { mutableStateOf(false) }
    val batteryIgnored = remember { BatteryOptimization.isIgnoring(context) }
    val draftDirty = draft != settings
    val dnsDirty = draft.dns1.trim() != settings.dns1 || draft.dns2.trim() != settings.dns2
    val tunnelDirty = draft.copy(dns1 = settings.dns1, dns2 = settings.dns2) != settings
    // Shared by the Tunnel and Transport cards: both persist the same engine
    // settings, so either Apply button saves the complete transport section.
    val applyTransport: () -> Unit = {
        vm.updateSettings("Settings saved; some changes require reconnecting") { current ->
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
                healthCheckTimeoutSec = draft.healthCheckTimeoutSec,
                healthCheckFailuresBeforeReconnect = draft.healthCheckFailuresBeforeReconnect,
                healthCheckSuccessesToRecover = draft.healthCheckSuccessesToRecover,
                reconnectCooldownSec = draft.reconnectCooldownSec,
                preserveDegradedTunnel = draft.preserveDegradedTunnel,
                mainConnectionTimeoutSec = draft.mainConnectionTimeoutSec,
                utls = draft.utls,
                maxConns = draft.maxConns,
                autoReconnect = draft.autoReconnect,
                sendBufferKb = draft.sendBufferKb,
                recvBufferKb = draft.recvBufferKb,
                cipher = draft.cipher,
                compression = draft.compression,
                tcpNoDelay = draft.tcpNoDelay,
                maxReconnect = draft.maxReconnect,
                connectTimeoutSec = draft.connectTimeoutSec,
                kcpNoDelay = draft.kcpNoDelay,
                quickResolverProbe = draft.quickResolverProbe,
                dnsPollIntervalMs = draft.dnsPollIntervalMs,
                dnsMaxPollIntervalMs = draft.dnsMaxPollIntervalMs,
            )
        }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            CollapsibleCard(title = "Appearance", initiallyExpanded = true) {
                Text("Theme", style = MaterialTheme.typography.labelLarge)
                ChoiceChips(
                    options = ThemeMode.entries.map { it.wire to it.label },
                    selected = settings.themeMode,
                    onSelect = { value -> vm.setTheme(ThemeMode.fromWire(value)) },
                )
            }
        }

        item {
            CollapsibleCard(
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
                        vm.updateSettings("DNS settings saved; reconnect to apply") { current ->
                            current.copy(dns1 = draft.dns1.trim(), dns2 = draft.dns2.trim())
                        }
                    },
                ) { Text("Apply DNS") }
            }
        }

        item {
            CollapsibleCard(title = "Load balancing", subtitle = "Applies live without restarting unchanged clones.") {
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
                HorizontalDivider()
                Text("Failure sensitivity", style = MaterialTheme.typography.labelLarge)
                ChoiceChips(
                    options = BalancerProfile.entries.map { it.wire to it.label },
                    selected = settings.balancerProfile,
                    onSelect = { value -> vm.setBalancerProfile(BalancerProfile.fromWire(value)) },
                )
                Text(
                    BalancerProfile.fromWire(settings.balancerProfile).description + ". Used by Adaptive and Power of two.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                HorizontalDivider()
                LabeledSwitch(
                    title = "Capacity-aware scoring (experimental)",
                    subtitle = "Adaptive and Power of two prefer clones with the highest observed speed and spare " +
                        "headroom, and avoid a clone saturated by a big transfer. Applies live; turn off if it " +
                        "behaves worse for you.",
                    checked = settings.capacityAwareBalancing,
                    onCheckedChange = { vm.setCapacityAwareBalancing(it) },
                )
                HorizontalDivider()
                LabeledSwitch(
                    title = "Quick resolver probe on connect",
                    subtitle = "Probe unmeasured assigned resolvers briefly on the first connect so the first usable path appears sooner.",
                    checked = draft.quickResolverProbe,
                    onCheckedChange = { draft = draft.copy(quickResolverProbe = it) },
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(enabled = tunnelDirty, onClick = applyTransport) { Text("Apply") }
                    OutlinedButton(
                        enabled = draftDirty,
                        onClick = {
                            draft = settings
                            vm.notifyActionCompleted("Unsaved settings discarded")
                        },
                    ) { Text("Discard") }
                }
            }
        }

        item {
            CollapsibleCard(title = "Tunnel", subtitle = "Changes are reconciled on Apply.") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NumberField("MTU", draft.mtu, { draft = draft.copy(mtu = it) }, Modifier.weight(1f))
                    NumberField("SOCKS port", draft.socksPort, { draft = draft.copy(socksPort = it) }, Modifier.weight(1f))
                }
                LabeledField(
                    "Health probe interval (seconds)",
                    draft.keepAliveSeconds.toString(),
                    { text ->
                        draft = draft.copy(keepAliveSeconds = text.filter { it.isDigit() }.take(4).toIntOrNull() ?: 10)
                    },
                    supportingText = "Each clone opens a direct-tcpip probe to the target at this interval. Minimum 10 seconds; " +
                        "timeouts alone do not mark the transport dead while proxied traffic is recent.",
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
                Text("TLS fingerprint (DoH/DoT)", style = MaterialTheme.typography.labelLarge)
                ChoiceChips(
                    options = listOf("default" to "uTLS (camouflaged)", "none" to "Standard Go TLS"),
                    selected = draft.utls,
                    onSelect = { value -> draft = draft.copy(utls = value) },
                )
                Text(
                    "uTLS randomizes the TLS ClientHello for DoH and DoT resolvers. " +
                        "Use standard Go TLS only for debugging or when a resolver rejects the uTLS fingerprints.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                NumberField("Max concurrent connections", draft.maxConns, { draft = draft.copy(maxConns = it) })
                Text("Log level", style = MaterialTheme.typography.labelLarge)
                ChoiceChips(
                    options = listOf("debug" to "Debug", "info" to "Info", "warn" to "Warn", "error" to "Error"),
                    selected = settings.logLevel,
                    onSelect = { value ->
                        vm.updateSettings("Log level updated") { it.copy(logLevel = value) }
                    },
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(enabled = tunnelDirty, onClick = applyTransport) { Text("Apply") }
                    OutlinedButton(
                        enabled = draftDirty,
                        onClick = {
                            draft = settings
                            vm.notifyActionCompleted("Unsaved settings discarded")
                        },
                    ) { Text("Discard") }
                }
                Text(
                    "MTU, SOCKS port, TLS camouflage and probe interval changes apply on the next connection; clone and strategy edits reconcile live.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        item {
            CollapsibleCard(
                title = "Advanced connection stability",
                subtitle = "Diagnostic health checks; recent proxied traffic always counts as liveness. Applied live on Apply.",
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NumberField(
                        "Health-check timeout (s)",
                        draft.healthCheckTimeoutSec,
                        { draft = draft.copy(healthCheckTimeoutSec = it) },
                        Modifier.weight(1f),
                    )
                    NumberField(
                        "Failures before reconnect",
                        draft.healthCheckFailuresBeforeReconnect,
                        { draft = draft.copy(healthCheckFailuresBeforeReconnect = it) },
                        Modifier.weight(1f),
                    )
                }
                Text(
                    "A probe timeout is diagnostic evidence, not automatically a DNS/SSH transport failure. " +
                        "Timeout bounds each keep-alive probe (3–120 s, default 15). A clone is marked degraded " +
                        "after consecutive failed checks and only asks to reconnect at the failure threshold " +
                        "(2–20, default 5); recent successful proxied traffic suppresses both.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                LabeledSwitch(
                    title = "Preserve degraded transport (recommended)",
                    subtitle = "Keep a degraded clone's active DNS/SSH transport instead of recycling it at the failure " +
                        "threshold. A terminated SSH session still reconnects, and the clone recovers after consecutive " +
                        "successful checks. Turn off to let repeated failures recycle the clone.",
                    checked = draft.preserveDegradedTunnel,
                    onCheckedChange = { draft = draft.copy(preserveDegradedTunnel = it) },
                )
                Text(
                    "Keep-alive interval and target are configured in the Tunnel card above. Health-check policies " +
                        "apply live without restarting active clones or the VPN service.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(enabled = tunnelDirty, onClick = applyTransport) { Text("Apply") }
                    OutlinedButton(
                        enabled = draftDirty,
                        onClick = {
                            draft = settings
                            vm.notifyActionCompleted("Unsaved settings discarded")
                        },
                    ) { Text("Discard") }
                }
            }
        }

        item {
            CollapsibleCard(
                title = "Transport & performance",
                subtitle = "Slow-DNS tuning and presets. Applied when clones reconnect; most transport changes recycle them on Apply.",
            ) {
                val detectedPreset = TransportPreset.detect(draft)
                Text("Preset", style = MaterialTheme.typography.labelLarge)
                ChoiceChips(
                    options = TransportPreset.entries.map { it.wire to it.label },
                    selected = detectedPreset?.wire ?: "custom",
                    onSelect = { value ->
                        TransportPreset.fromWire(value)?.let { preset ->
                            draft = preset.applyTo(draft)
                        }
                    },
                )
                Text(
                    detectedPreset?.description
                        ?: "Custom values — pick a preset or keep tuning the advanced knobs below.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                HorizontalDivider()
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NumberField(
                        "Send buffer (KiB)",
                        draft.sendBufferKb,
                        { draft = draft.copy(sendBufferKb = it) },
                        Modifier.weight(1f),
                    )
                    NumberField(
                        "Receive buffer (KiB)",
                        draft.recvBufferKb,
                        { draft = draft.copy(recvBufferKb = it) },
                        Modifier.weight(1f),
                    )
                }
                Text(
                    "Send/receive buffers size the smux stream window, KCP window and outbound socket buffers. " +
                        "1024/4096 KiB preserves the previous engine defaults; lower them on constrained devices " +
                        "or raise them on high-RTT links.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text("SSH cipher", style = MaterialTheme.typography.labelLarge)
                ChoiceChips(
                    options = SshCipher.entries.map { it.wire to it.label },
                    selected = SshCipher.fromWire(draft.cipher).wire,
                    onSelect = { draft = draft.copy(cipher = it) },
                )
                Text(
                    "Selects the SSH transport cipher (the dnstt Noise layer itself is fixed to ChaCha20-Poly1305). " +
                        "The choice is preferred first and the remaining supported ciphers act as fallbacks, so an " +
                        "unsupported choice cannot break the handshake. ChaCha20-Poly1305 is usually fastest on mobile " +
                        "CPUs without AES acceleration.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                HorizontalDivider()
                LabeledSwitch(
                    title = "TCP_NODELAY",
                    subtitle = "Disable Nagle on SOCKS and DoT/DoH sockets for lower interactive latency.",
                    checked = draft.tcpNoDelay,
                    onCheckedChange = { draft = draft.copy(tcpNoDelay = it) },
                )
                LabeledSwitch(
                    title = "KCP low-latency mode",
                    subtitle = "Fast retransmit (nodelay=1, 10 ms interval, resend=2). Better loss recovery on slow DNS links; slightly more overhead.",
                    checked = draft.kcpNoDelay,
                    onCheckedChange = { draft = draft.copy(kcpNoDelay = it) },
                )
                LabeledSwitch(
                    title = "Stream compression (experimental)",
                    subtitle = "Requests DEFLATE on the SSH stream. Standard dnstt/sshd negotiates 'none', so the engine logs this as unsupported and continues uncompressed.",
                    checked = draft.compression,
                    onCheckedChange = { draft = draft.copy(compression = it) },
                )
                HorizontalDivider()
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NumberField(
                        "Connect timeout (s)",
                        draft.connectTimeoutSec,
                        { draft = draft.copy(connectTimeoutSec = it) },
                        Modifier.weight(1f),
                    )
                    NumberField(
                        "Max reconnects",
                        draft.maxReconnect,
                        { draft = draft.copy(maxReconnect = it) },
                        Modifier.weight(1f),
                    )
                }
                Text(
                    "Connect timeout bounds DNS/SSH setup and the matching hev tunnel budget. Max reconnects is the " +
                        "number of consecutive failed attempts before a 30 s quarantine; 0 retries forever.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NumberField(
                        "DNS poll start (ms)",
                        draft.dnsPollIntervalMs,
                        { draft = draft.copy(dnsPollIntervalMs = it) },
                        Modifier.weight(1f),
                    )
                    NumberField(
                        "DNS poll max (ms)",
                        draft.dnsMaxPollIntervalMs,
                        { draft = draft.copy(dnsMaxPollIntervalMs = it) },
                        Modifier.weight(1f),
                    )
                }
                Text(
                    "Polling keeps a downstream DNS query in flight while the tunnel is idle. A short start interval " +
                        "improves responsiveness; the maximum caps background polling.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(enabled = tunnelDirty, onClick = applyTransport) { Text("Apply") }
                    OutlinedButton(enabled = draftDirty, onClick = { draft = settings }) { Text("Discard") }
                }
                Text(
                    "Presets map to the existing buffers, KCP mode, timeout and DNS poll knobs. Applying any transport change goes through the normal fingerprint reconcile and recycles clones.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        item {
            CollapsibleCard(title = "Battery & resilience") {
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
            CollapsibleCard(title = "Maintenance") {
                Button(onClick = { showRestore = true }, modifier = Modifier.fillMaxWidth()) {
                    Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Restore default settings")
                }
                Text(
                    "Resets theme, MTU, ports, strategy, keep-alive, transport tuning, split selection and log level. Profiles, resolvers and clones are kept.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        item {
            CollapsibleCard(title = "About") {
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
            text = "All preferences return to defaults. Profiles, resolvers and clones are preserved.",
            confirmLabel = "Restore",
            onConfirm = {
                vm.restoreDefaults()
                draft = AppSettings()
            },
            onDismiss = { showRestore = false },
        )
    }
}
