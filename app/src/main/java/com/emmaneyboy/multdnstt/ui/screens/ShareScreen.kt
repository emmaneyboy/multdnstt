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

/**
 * Share tab: Hotshare lives here instead of on Home. One endpoint is visible at
 * a time (SOCKS5 or HTTP tabs), with the QR code first because scanning it is
 * the quickest way for another device to join.
 */
@Composable
fun ShareScreen(vm: MainViewModel) {
    val state by vm.state.collectAsStateWithLifecycle()
    val vpnState by vm.vpnState.collectAsStateWithLifecycle()
    val telemetry by vm.telemetry.collectAsStateWithLifecycle()
    val hotshareAddress by vm.hotshareAddress.collectAsStateWithLifecycle()

    val snapshot = telemetry.engine
    val connected = vpnState is VpnState.Connected
    val share = state.settings.share

    // Options are edited as a draft and applied together. The on/off switch above acts
    // immediately, so it is excluded from the draft and from the dirty check.
    var draft by remember(share.httpEnabled, share.authMode, share.username, share.password) {
        mutableStateOf(share)
    }
    val dirty = draft.copy(enabled = share.enabled) != share

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            SectionCard(
                title = "Share this connection",
                subtitle = "Let other devices on your hotspot or Wi-Fi use this phone's tunnel.",
            ) {
                LabeledSwitch(
                    title = "Share on local network",
                    subtitle = "Off keeps the balancer loopback-only. udpgw is never exposed.",
                    checked = share.enabled,
                    onCheckedChange = { vm.setHotshareEnabled(it) },
                )
                if (share.enabled && !connected) {
                    Text(
                        "Sharing starts as soon as you connect.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        if (share.enabled && connected) {
            item {
                SectionCard {
                    if (snapshot.share.lastError.isNotBlank()) {
                        Text(
                            "Listener error: ${snapshot.share.lastError}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    val address = hotshareAddress
                    if (address == null) {
                        Text(
                            "Waiting for a usable Wi-Fi or hotspot IPv4 address…",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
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
                        Text(
                            "${address.interfaceName} · ${address.ip}" +
                                if (address.hotspot) " · hotspot" else " · Wi-Fi/LAN",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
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
                        ShareEndpoint("${endpoints[tab].first} proxy", endpoints[tab].second)
                        Text(
                            if (tab == 0) {
                                "SOCKS5 carries TCP and UDP, so another copy of this app can join with one scan."
                            } else {
                                "HTTP carries HTTP/HTTPS (CONNECT) TCP traffic only; use SOCKS5 when UDP matters."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            item {
                Text(
                    "Every shared connection uses this phone's tunnel and data link. " +
                        "Use authentication on untrusted networks and turn sharing off when you are done.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        item {
            SectionCard(
                title = "Sharing options",
                subtitle = "Port ${state.settings.socksPort}. SOCKS5 and HTTP share the same port and credentials.",
            ) {
                LabeledSwitch(
                    title = "Also share HTTP proxy",
                    subtitle = "Accepts http:// clients and HTTPS CONNECT. UDP relay stays SOCKS5-only.",
                    checked = draft.httpEnabled,
                    onCheckedChange = { draft = draft.copy(httpEnabled = it) },
                )
                Text("Authentication", style = MaterialTheme.typography.labelLarge)
                ChoiceChips(
                    options = listOf("none" to "No auth", "userpass" to "Username & password"),
                    selected = draft.authMode,
                    onSelect = { draft = draft.copy(authMode = it) },
                )
                if (draft.authMode == "userpass") {
                    LabeledField("Username", draft.username, { draft = draft.copy(username = it) })
                    LabeledField("Password", draft.password, { draft = draft.copy(password = it) }, isSecret = true)
                }
                Text(
                    "Anyone with the link can use the tunnel, so turn authentication on for untrusted networks.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        enabled = dirty,
                        onClick = { vm.applyShareSettings(draft.copy(enabled = share.enabled)) },
                    ) { Text("Apply") }
                    OutlinedButton(
                        enabled = dirty,
                        onClick = { draft = share },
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
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color.White)
                .padding(12.dp),
            contentAlignment = Alignment.Center,
        ) {
            QrCodeImage(url = url, modifier = Modifier.size(220.dp))
        }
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
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, url)
                    }
                    runCatching {
                        context.startActivity(Intent.createChooser(send, "Share $title URL"))
                    }
                },
                modifier = Modifier.weight(1f),
            ) { Text("Share URL") }
        }
    }
}
