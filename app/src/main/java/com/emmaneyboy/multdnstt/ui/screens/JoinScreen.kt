package com.emmaneyboy.multdnstt.ui.screens

import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.emmaneyboy.multdnstt.ui.MainViewModel
import com.emmaneyboy.multdnstt.ui.components.SectionCard
import com.emmaneyboy.multdnstt.ui.components.StatusPill
import com.emmaneyboy.multdnstt.ui.components.StatusTone
import com.emmaneyboy.multdnstt.util.formatDuration
import com.emmaneyboy.multdnstt.vpn.VpnState
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning

@Composable
fun JoinScreen(
    vm: MainViewModel,
    onConnectLink: (String) -> Unit,
    onToggleVpn: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val vpnState by vm.vpnState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var link by rememberSaveable { mutableStateOf("") }
    val recent = state.recentLinks
    val currentVpn = vpnState

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (currentVpn is VpnState.Connected) {
            item {
                SectionCard(
                    title = if (currentVpn.viaLink) "Connected via shared link" else "Connected via local tunnel",
                    subtitle = if (currentVpn.viaLink) {
                        val host = if (currentVpn.remoteHost.isNotBlank()) {
                            "${currentVpn.remoteHost}:${currentVpn.remotePort}"
                        } else {
                            "shared proxy"
                        }
                        "Proxy: $host"
                    } else {
                        "dnstt profile tunnel is active"
                    },
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        StatusPill(
                            label = if (currentVpn.viaLink) "Connected via link" else "Connected",
                            tone = StatusTone.Healthy,
                        )
                        Spacer(Modifier.weight(1f))
                        Text(
                            "up ${formatDuration(System.currentTimeMillis() - currentVpn.since)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        if (currentVpn.viaLink) {
                            "This phone is routing through another device's shared link, not its own dnstt tunnel."
                        } else {
                            "This phone is connected through its own dnstt tunnel, not a shared link."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(onClick = onToggleVpn, modifier = Modifier.fillMaxWidth()) {
                        Text("Disconnect")
                    }
                }
            }
        } else if (currentVpn is VpnState.Connecting) {
            item {
                SectionCard(title = "Connecting…", subtitle = "Establishing the VPN tunnel") {
                    StatusPill(label = "Connecting…", tone = StatusTone.Info)
                }
            }
        }

        item {
            SectionCard(
                title = "Join a shared link",
                subtitle = "Route this phone through another device's Hotshare using its socks5:// link.",
            ) {
                Text(
                    "Scanning the QR code from the sharing device is the fastest way. " +
                        "All apps are covered because this uses the VPN, with no extra app.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(
                    onClick = {
                        val options = GmsBarcodeScannerOptions.Builder()
                            .setBarcodeFormats(Barcode.FORMAT_QR_CODE)
                            .build()
                        GmsBarcodeScanning.getClient(context, options)
                            .startScan()
                            .addOnSuccessListener { code ->
                                val value = code.rawValue.orEmpty().trim()
                                if (value.isNotEmpty()) {
                                    link = value
                                    onConnectLink(value)
                                }
                            }
                            .addOnFailureListener {
                                Toast.makeText(
                                    context,
                                    "Scanner unavailable: ${it.message ?: "paste the link below"}",
                                    Toast.LENGTH_LONG,
                                ).show()
                            }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(56.dp),
                ) {
                    Icon(Icons.Filled.QrCodeScanner, contentDescription = null, modifier = Modifier.size(22.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Scan QR code", fontWeight = FontWeight.SemiBold)
                }
            }
        }

        item {
            SectionCard(
                title = "Paste a link",
                subtitle = "Secondary option when the QR code is not available.",
            ) {
                OutlinedTextField(
                    value = link,
                    onValueChange = { link = it },
                    label = { Text("socks5://user:pass@192.168.43.1:10808") },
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

        if (recent.isNotEmpty()) {
            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "Recent links",
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { vm.clearRecentLinks() }) { Text("Clear") }
                }
            }
            items(recent, key = { it }) { item ->
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
                ) {
                    Column(
                        modifier = Modifier.padding(14.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            item,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Button(
                                onClick = { onConnectLink(item) },
                                modifier = Modifier.weight(1f),
                            ) { Text("Connect") }
                            IconButton(onClick = { vm.removeRecentLink(item) }) {
                                Icon(Icons.Filled.Delete, contentDescription = "Remove recent link")
                            }
                        }
                    }
                }
            }
        }

        item { Spacer(Modifier.size(24.dp)) }
    }
}
