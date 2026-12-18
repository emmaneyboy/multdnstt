package com.emmaneyboy.multdnstt.ui.screens

import androidx.compose.material3.HorizontalDivider
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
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
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.emmaneyboy.multdnstt.data.model.SplitMode
import com.emmaneyboy.multdnstt.ui.MainViewModel
import com.emmaneyboy.multdnstt.ui.components.SectionCard
import com.emmaneyboy.multdnstt.util.InstalledApp

@Composable
fun SplitTunnelScreen(vm: MainViewModel) {
    val state by vm.state.collectAsStateWithLifecycle()
    val apps by vm.installedApps.collectAsStateWithLifecycle()
    val loading by vm.appsLoading.collectAsStateWithLifecycle()

    var query by remember { mutableStateOf("") }
    LaunchedEffect(Unit) { vm.loadInstalledApps() }

    val mode = SplitMode.fromWire(state.settings.splitMode)
    val selected = when (mode) {
        SplitMode.ONLY -> state.settings.allowedPackages
        SplitMode.BYPASS -> state.settings.bypassPackages
        SplitMode.ALL -> emptyList()
    }.toSet()

    val filtered = remember(apps, query) {
        if (query.isBlank()) apps
        else apps.filter {
            it.label.contains(query, ignoreCase = true) ||
                it.packageName.contains(query, ignoreCase = true)
        }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        item {
            SectionCard(title = "Mode", subtitle = "Applies on the next connection or reconnect.") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    SplitMode.entries.forEach { option ->
                        FilterChip(
                            selected = mode == option,
                            onClick = { vm.setSplitMode(option) },
                            modifier = Modifier.weight(1f),
                            label = {
                                Text(
                                    when (option) {
                                        SplitMode.ALL -> "All apps"
                                        SplitMode.BYPASS -> "Bypass"
                                        SplitMode.ONLY -> "Only"
                                    },
                                    modifier = Modifier.fillMaxWidth(),
                                    textAlign = TextAlign.Center,
                                    maxLines = 1,
                                )
                            },
                        )
                    }
                }
                Text(
                    when (mode) {
                        SplitMode.ALL -> "All apps are routed through the tunnel. multdnstt excludes itself automatically."
                        SplitMode.BYPASS -> "Selected apps bypass the VPN. multdnstt is always excluded to prevent routing loops."
                        SplitMode.ONLY -> "Only selected apps use the VPN. multdnstt itself is not routed by design."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (mode != SplitMode.ALL) {
                    Text(
                        "${selected.size} ${if (selected.size == 1) "app" else "apps"} selected",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }

        if (mode == SplitMode.ALL) {
            item {
                Text(
                    "Choose Bypass or Only to pick individual apps.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 24.dp),
                )
            }
        } else {
        item {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("Search apps") },
                singleLine = true,
                leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                trailingIcon = {
                    if (query.isNotBlank()) {
                        IconButton(onClick = { query = "" }) {
                            Icon(Icons.Filled.Clear, contentDescription = "Clear search")
                        }
                    }
                },
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "${filtered.size} ${if (filtered.size == 1) "app" else "apps"}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    enabled = filtered.isNotEmpty(),
                    onClick = { vm.setSplitSelection(filtered.map { it.packageName }, true) },
                ) { Text("Select all") }
                TextButton(
                    onClick = { vm.setSplitSelection(filtered.map { it.packageName }, false) },
                ) { Text("Clear") }
            }
        }

        if (loading) {
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(24.dp),
                    horizontalArrangement = Arrangement.Center,
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(28.dp))
                }
            }
        }

        items(filtered, key = { it.packageName }) { app ->
            AppRow(
                app = app,
                checked = app.packageName in selected,
                enabled = true,
                onToggle = { checked ->
                    vm.setSplitSelection(listOf(app.packageName), checked)
                },
            )
        }
        }

        item {
            Text(
                "Split tunnelling uses VpnService.addAllowedApplication() / addDisallowedApplication(). " +
                    "Android requires QUERY_ALL_PACKAGES to enumerate apps; nothing leaves the device.",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 12.dp),
            )
        }
        item { Spacer(Modifier.size(24.dp)) }
    }
}

@Composable
private fun AppRow(
    app: InstalledApp,
    checked: Boolean,
    enabled: Boolean,
    onToggle: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled) { onToggle(!checked) }
            .padding(horizontal = 4.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Checkbox(
            checked = checked,
            onCheckedChange = onToggle,
            enabled = enabled,
        )
        Spacer(Modifier.width(6.dp))
        Column(Modifier.weight(1f)) {
            Text(app.label, style = MaterialTheme.typography.bodyMedium)
            Text(
                app.packageName + if (app.system) " · system" else "",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
    HorizontalDivider(
        modifier = Modifier.padding(start = 52.dp),
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
    )
}
