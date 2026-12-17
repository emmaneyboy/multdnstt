package com.emmaneyboy.multdnstt.ui.screens

import android.content.Intent
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.filled.List
import androidx.compose.material.icons.filled.BatteryChargingFull
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.emmaneyboy.multdnstt.BuildConfig
import com.emmaneyboy.multdnstt.ui.MainViewModel
import com.emmaneyboy.multdnstt.ui.components.SectionCard
import com.emmaneyboy.multdnstt.ui.navigation.Routes
import com.emmaneyboy.multdnstt.util.BatteryOptimization

@Composable
fun MoreScreen(vm: MainViewModel, onNavigate: (String) -> Unit) {
    val context = LocalContext.current
    val batteryIgnored = remember { BatteryOptimization.isIgnoring(context) }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            SectionCard(title = "Setup", subtitle = "Where your tunnels connect and how they resolve names.") {
                ToolRow(Icons.Filled.Dns, "Profiles", "Domain, server key and SSH credentials", Routes.PROFILES, onNavigate)
                ToolRow(Icons.Filled.Public, "Resolvers", "DNS resolver pool and health", Routes.RESOLVERS, onNavigate)
                ToolActionRow(Icons.Filled.Share, "Share profiles", "Send your profiles to another device") {
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, vm.exportProfilesShareString())
                    }
                    runCatching { context.startActivity(Intent.createChooser(send, "Share profiles")) }
                }
            }
        }
        item {
            SectionCard(title = "Tools") {
                ToolRow(Icons.Filled.SwapHoriz, "Split tunneling", "All apps, bypass list or allow list", Routes.SPLIT, onNavigate)
                ToolRow(Icons.Filled.BugReport, "Diagnostics", "Per-clone and per-resolver RTT", Routes.DIAGNOSTICS, onNavigate)
                ToolRow(Icons.Filled.List, "Live logs", "Filter, pause, copy and export", Routes.LOGS, onNavigate)
                ToolRow(Icons.Filled.Settings, "Settings", "DNS tunnel, strategy, buffers, cipher", Routes.SETTINGS, onNavigate)
            }
        }
        item {
            SectionCard(title = "Reliability") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.BatteryChargingFull, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        if (batteryIgnored) {
                            "Battery optimisation is disabled for multdnstt."
                        } else {
                            "Battery optimisation is on. Android may freeze the VPN in the background."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                }
                Text(
                    "A foreground notification and automatic clone recovery keep active traffic alive across network transitions.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (!batteryIgnored) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            runCatching { context.startActivity(BatteryOptimization.requestIgnoreIntent(context)) }
                                .onFailure { runCatching { context.startActivity(BatteryOptimization.settingsIntent()) } }
                        }) { Text("Request exemption") }
                        val oem = remember { BatteryOptimization.oemIntent(context) }
                        if (oem != null) {
                            OutlinedButton(onClick = { runCatching { context.startActivity(oem) } }) {
                                Text("OEM autostart")
                            }
                        } else {
                            OutlinedButton(onClick = {
                                runCatching { context.startActivity(BatteryOptimization.settingsIntent()) }
                            }) { Text("Battery settings") }
                        }
                    }
                }
            }
        }
        item {
            SectionCard(title = "About") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Filled.Shield, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(10.dp))
                    Column {
                        Text("multdnstt ${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "Multi-clone DNSTT + SSH + SOCKS5 with udpgw and hev-socks5-tunnel",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Text(
                    "The SOCKS5 balancer stays on 127.0.0.1 unless Hotshare is explicitly enabled; the udpgw bridge is always loopback-only (127.0.0.1:7300).",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        item { Spacer(Modifier.size(24.dp)) }
    }
}

@Composable
private fun ToolRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    route: String,
    onNavigate: (String) -> Unit,
) = ToolActionRow(icon, title, subtitle) { onNavigate(route) }

@Composable
private fun ToolActionRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f)),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, contentDescription = null)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.bodyLarge)
                Text(
                    subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Icon(Icons.Filled.ChevronRight, contentDescription = null)
        }
    }
}
