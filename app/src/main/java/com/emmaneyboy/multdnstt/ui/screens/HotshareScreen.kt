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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.emmaneyboy.multdnstt.ui.MainViewModel
import com.emmaneyboy.multdnstt.ui.components.ChoiceChips
import com.emmaneyboy.multdnstt.ui.components.LabeledField
import com.emmaneyboy.multdnstt.ui.components.LabeledSwitch
import com.emmaneyboy.multdnstt.ui.components.QrCodeImage
import com.emmaneyboy.multdnstt.ui.components.SectionCard
import com.emmaneyboy.multdnstt.util.HotshareUrl
import com.emmaneyboy.multdnstt.vpn.VpnState
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning

@Composable
fun HotshareScreen(vm: MainViewModel, onConnectLink: (String) -> Unit) {
    val state by vm.state.collectAsStateWithLifecycle()
    val vpnState by vm.vpnState.collectAsStateWithLifecycle()
    val telemetry by vm.telemetry.collectAsStateWithLifecycle()
    val hotshareAddress by vm.hotshareAddress.collectAsStateWithLifecycle()
    val settings = state.settings
    val snapshot = telemetry.engine
    val connected = vpnState is VpnState.Connected
    // Keyed without "enabled" so the switch does not discard unsaved edits.
    var shareDraft by remember(settings.share.copy(enabled = false)) { mutableStateOf(settings.share) }
    val shareDirty = shareDraft.copy(enabled = settings.share.enabled) != settings.share

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            SectionCard(
                title = "Share this connection",
                subtitle = "Off keeps SOCKS5 loopback-only. On binds 0.0.0.0:${settings.socksPort} while the VPN is connected so Wi-Fi/hotspot devices can use it.",
            ) {
                LabeledSwitch(
                    title = "Enable Hotshare",
                    subtitle = "Share the SOCKS5 balancer with other devices. udpgw stays loopback-only.",
                    checked = settings.share.enabled,
                    onCheckedChange = { vm.setHotshareEnabled(it) },
                )
                if (snapshot.share.lastError.isNotBlank()) {
                    Text(
                        "Listener error: ${snapshot.share.lastError}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                LabeledSwitch(
                    title = "Also share HTTP proxy (same port)",
                    subtitle = "Accepts http:// proxy clients and HTTPS CONNECT on the same shared port with the same optional auth. " +
                        "UDP relay remains SOCKS5-only.",
                    checked = shareDraft.httpEnabled,
                    onCheckedChange = { shareDraft = shareDraft.copy(httpEnabled = it) },
                )
                Text("Authentication", style = MaterialTheme.typography.labelLarge)
                ChoiceChips(
                    options = listOf("none" to "No auth", "userpass" to "Username & password"),
                    selected = shareDraft.authMode,
                    onSelect = { shareDraft = shareDraft.copy(authMode = it) },
                )
                if (shareDraft.authMode == "userpass") {
                    LabeledField(
                        "Username",
                        shareDraft.username,
                        { shareDraft = shareDraft.copy(username = it) },
                    )
                    LabeledField(
                        "Password",
                        shareDraft.password,
                        { shareDraft = shareDraft.copy(password = it) },
                        isSecret = true,
                    )
                }
                Text(
                    "The share URL/QR is generated with the current Wi-Fi or hotspot IPv4 address. HTTP proxy and SOCKS5 share the same port and credentials. Anyone with the URL can use the tunnel, so enable auth on untrusted networks.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        enabled = shareDirty,
                        onClick = { vm.applyShareSettings(shareDraft.copy(enabled = settings.share.enabled)) },
                    ) { Text("Apply Hotshare") }
                    OutlinedButton(
                        enabled = shareDirty,
                        onClick = { shareDraft = settings.share },
                    ) { Text("Discard") }
                }
            }
        }

        if (connected && settings.share.enabled) {
            item {
                SectionCard(title = "Connect another device") {
                    val address = hotshareAddress
                    if (address == null) {
                        Text(
                            "Waiting for a usable Wi-Fi or hotspot IPv4 address…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        val port = snapshot.share.port.takeIf { it in 1..65535 }
                            ?: settings.socksPort
                        val socksUrl = HotshareUrl.build(
                            ip = address.ip,
                            port = port,
                            authMode = settings.share.authMode,
                            username = settings.share.username,
                            password = settings.share.password,
                        )
                        val httpUrl = if (settings.share.httpEnabled) {
                            HotshareUrl.build(
                                ip = address.ip,
                                port = port,
                                authMode = settings.share.authMode,
                                username = settings.share.username,
                                password = settings.share.password,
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
