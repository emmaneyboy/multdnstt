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
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.emmaneyboy.multdnstt.ui.MainViewModel
import com.emmaneyboy.multdnstt.ui.components.SectionCard
import com.emmaneyboy.multdnstt.ui.navigation.Routes

@Composable
fun MoreScreen(vm: MainViewModel, onNavigate: (String) -> Unit) {
    val context = LocalContext.current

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
