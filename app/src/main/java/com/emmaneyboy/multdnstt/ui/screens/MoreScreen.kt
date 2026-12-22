package com.emmaneyboy.multdnstt.ui.screens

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
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import com.emmaneyboy.multdnstt.ui.components.SectionCard
import com.emmaneyboy.multdnstt.ui.navigation.Routes

@Composable
fun MoreScreen(onNavigate: (String) -> Unit) {
    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            SectionCard(title = "Network") {
                ToolRow(Icons.Filled.Dns, "Resolvers", "DoH, DoT and UDP resolvers", Routes.RESOLVERS, onNavigate)
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                ToolRow(Icons.Filled.SwapHoriz, "Split tunneling", "All apps, bypass list or allow list", Routes.SPLIT, onNavigate)
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                ToolRow(Icons.Filled.BugReport, "Diagnostics", "Per-clone and per-resolver RTT", Routes.DIAGNOSTICS, onNavigate)
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                ToolRow(Icons.Filled.Speed, "Speed test", "Latency, download and upload through the tunnel", Routes.SPEEDTEST, onNavigate)
            }
        }
        item {
            SectionCard(title = "App") {
                ToolRow(Icons.Filled.List, "Live logs", "Filter, pause, copy and export", Routes.LOGS, onNavigate)
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                ToolRow(Icons.Filled.Settings, "Settings", "DNS tunnel, strategy, buffers, battery and about", Routes.SETTINGS, onNavigate)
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
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onNavigate(route) }
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(
                subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Icon(Icons.Filled.ChevronRight, contentDescription = null)
    }
}
