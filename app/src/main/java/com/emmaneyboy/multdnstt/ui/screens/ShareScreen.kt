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
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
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
import androidx.compose.ui.text.font.FontWeight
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

@Composable
fun ShareScreen(
    vm: MainViewModel,
    onToggleVpn: () -> Unit,
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val vpnState by vm.vpnState.collectAsStateWithLifecycle()
    val telemetry by vm.telemetry.collectAsStateWithLifecycle()
    val hotshareAddress by vm.hotshareAddress.collectAsStateWithLifecycle()
    val share = state.settings.share
    val connected = vpnState is VpnState.Connected
    val snapshot = telemetry.engine
    var selectedTab by rememberSaveable { mutableStateOf(0) }
    var shareDraft by remember(share) { mutableStateOf(share) }
    val shareDirty = shareDraft != share

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            SectionCard(
                title = "Share this tunnel",
                subtitle = "Let other devices use this phone's tunnel over Wi-Fi or hotspot.",
            ) {
                LabeledSwitch(
                    title = "Share on local network",
                    subtitle = "Off keeps SOCKS5/HTTP loopback-only. udpgw is never exposed.",
                    checked = share.enabled,
                    onCheckedChange = { vm.setHotshareEnabled(it) },
                )
                val status = when {
                    !share.enabled -> "Sharing is off."
                    !connected -> "Connect the tunnel first; sharing starts automatically once connected."
                    hotshareAddress == null -> "Waiting for a usable Wi-Fi or hotspot IPv4 address…"
                    else -> "Sharing via ${hotshareAddress?.interfaceName} · ${hotshareAddress?.ip}" +
                        if (hotshareAddress?.hotspot == true) " (hotspot)" else " (Wi-Fi/LAN)"
                }
                Text(
                    status,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (snapshot.share.lastError.isNotBlank()) {
                    Text(
                        "Listener error: ${snapshot.share.lastError}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                if (!connected) {
                    Button(onClick = onToggleVpn, modifier = Modifier.fillMaxWidth()) {
                        Text("Connect now")
                    }
                }
            }
        }

        val address = hotshareAddress
        if (share.enabled && connected && address != null) {
            val port = snapshot.share.port.takeIf { it in 1..65535 } ?: state.settings.socksPort
            val socksUrl = HotshareUrl.build(
                ip = address.ip,
                port = port,
                authMode = share.authMode,
                username = share.username,
                password = share.password,
            )
            val httpUrl = if (share.httpEnabled) {
                HotshareUrl.build(
                    ip = address.ip,
                    port = port,
                    authMode = share.authMode,
                    username = share.username,
                    password = share.password,
                    scheme = "http",
                )
            } else {
                null
            }
            val endpoints = buildList {
                add("SOCKS5" to socksUrl)
                if (httpUrl != null) add("HTTP" to httpUrl)
            }
            val tab = selectedTab.coerceIn(0, endpoints.lastIndex)

            item {
                SectionCard(
                    title = "Share QR",
                    subtitle = "${address.interfaceName} · ${address.ip}" +
                        if (address.hotspot) " · hotspot" else " · Wi-Fi/LAN",
                ) {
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
                    ShareEndpoint(
                        title = "${endpoints[tab].first} proxy",
                        url = endpoints[tab].second,
                    )
                    Text(
                        "Bandwidth warning: every shared connection uses this phone's tunnel and mobile/Wi-Fi link. " +
                            "HTTP mode carries HTTP/HTTPS (CONNECT) TCP traffic only; use SOCKS5 for UDP. " +
                            "Use auth on untrusted networks and disable sharing when finished.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        item {
            SectionCard(
                title = "Share settings",
                subtitle = "Protocol and authentication for the shared port.",
            ) {
                LabeledSwitch(
                    title = "Also serve HTTP proxy",
                    subtitle = "Accepts http:// proxy clients and HTTPS CONNECT on the same shared port with the same auth. UDP relay remains SOCKS5-only.",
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
                    if (share.authMode == "userpass") {
                        "Username and password protection is enabled (${share.username.ifBlank { "no username" }})."
                    } else {
                        "Sharing is open to anyone on this network. Add a username and password on untrusted networks."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        enabled = shareDirty,
                        onClick = { vm.applyShareSettings(shareDraft) },
                        modifier = Modifier.weight(1f),
                    ) { Text("Apply") }
                    OutlinedButton(
                        enabled = shareDirty,
                        onClick = { shareDraft = share },
                        modifier = Modifier.weight(1f),
                    ) { Text("Discard") }
                }
            }
        }

        item { Spacer(Modifier.size(24.dp)) }
    }
}

@Composable
private fun ShareEndpoint(title: String, url: String) {
    val context = LocalContext.current
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold)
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
                .padding(16.dp),
            contentAlignment = Alignment.Center,
        ) {
            QrCodeImage(url = url, modifier = Modifier.size(264.dp))
        }
    }
}
