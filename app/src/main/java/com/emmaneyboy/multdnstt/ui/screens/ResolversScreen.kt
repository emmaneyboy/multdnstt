package com.emmaneyboy.multdnstt.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AssistChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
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
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.emmaneyboy.multdnstt.data.model.ResolverEntry
import com.emmaneyboy.multdnstt.ui.MainViewModel
import com.emmaneyboy.multdnstt.ui.components.ConfirmDialog
import com.emmaneyboy.multdnstt.ui.components.EmptyState
import com.emmaneyboy.multdnstt.ui.components.SectionCard
import com.emmaneyboy.multdnstt.ui.components.StateChip
import com.emmaneyboy.multdnstt.ui.dialogs.ResolverDialog
import com.emmaneyboy.multdnstt.util.formatRtt
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ResolversScreen(vm: MainViewModel) {
    val state by vm.state.collectAsStateWithLifecycle()
    val telemetry by vm.telemetry.collectAsStateWithLifecycle()
    val probing by vm.resolversProbing.collectAsStateWithLifecycle()
    val ping = vm.pingReport.collectAsStateWithLifecycle().value
    val resolverRtt = ping?.resolvers?.associateBy { it.address }.orEmpty()
    val resolverHealth = telemetry.engine.resolvers.associateBy { it.address }

    var creating by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<ResolverEntry?>(null) }
    var deleting by remember { mutableStateOf<ResolverEntry?>(null) }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            SectionCard(
                title = "Reusable resolver list",
                subtitle = "DoH, DoT and plain UDP. Assign any number of resolvers to a clone.",
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { creating = true }, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Add resolver", maxLines = 1)
                    }
                    OutlinedButton(
                        enabled = !probing && telemetry.engine.running,
                        onClick = { vm.reprobeResolvers() },
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(if (probing) "Probing…" else "Re-probe", maxLines = 1)
                    }
                }
                val presets = vm.availablePresets()
                if (presets.isNotEmpty()) {
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Text(
                        "Quick add",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        presets.forEach { preset ->
                            AssistChip(
                                onClick = { vm.addPresets(listOf(preset)) },
                                label = { Text(preset.name, maxLines = 1) },
                            )
                        }
                    }
                }
            }
        }

        if (state.resolvers.isEmpty()) {
            item {
                SectionCard {
                    EmptyState(
                        icon = Icons.Filled.Dns,
                        title = "No resolvers",
                        text = "Add at least one DNS resolver before connecting.",
                        actionLabel = "Add resolver",
                        onAction = { creating = true },
                    )
                }
            }
        } else {
            items(state.resolvers, key = { it.id }) { resolver ->
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(resolver.name, style = MaterialTheme.typography.titleSmall)
                                Text(
                                    resolver.address,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Text(
                                resolver.type.uppercase(),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            Spacer(Modifier.width(8.dp))
                            Switch(
                                checked = resolver.enabled,
                                onCheckedChange = { vm.setResolverEnabled(resolver.id, it) },
                            )
                        }
                        val rtt = resolverRtt[resolver.address]
                        val health = resolverHealth[resolver.address]
                        if (health != null) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                StateChip(health.state)
                                Text(
                                    "score ${health.score} · RTT ${formatRtt(health.rttMs)} · success " +
                                        String.format(Locale.US, "%.0f%%", health.successRate * 100.0),
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                            Text(
                                "fail ${health.failures} · timeouts ${health.timeouts} · soft ${health.softFailures} · " +
                                    "streak ${health.consecutiveFailures}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (health.lastError.isNotBlank()) {
                                Text(
                                    health.lastError,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.error,
                                )
                            }
                        } else {
                            Text(
                                if (rtt != null) {
                                    "Last probe: ${formatRtt(rtt.rttMs)}${if (rtt.ok) "" else " · ${rtt.error}"}"
                                } else {
                                    "Not probed yet — connect and run diagnostics to measure health."
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                if (health != null) {
                                    "Used by ${health.activeClones} ${if (health.activeClones == 1) "clone" else "clones"}"
                                } else {
                                    ""
                                },
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            IconButton(onClick = { editing = resolver }, modifier = Modifier.size(40.dp)) {
                                Icon(Icons.Filled.Edit, contentDescription = "Edit", modifier = Modifier.size(20.dp))
                            }
                            IconButton(onClick = { deleting = resolver }, modifier = Modifier.size(40.dp)) {
                                Icon(
                                    Icons.Filled.Delete,
                                    contentDescription = "Delete",
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                        }
                    }
                }
            }
        }

        item { Spacer(Modifier.size(24.dp)) }
    }

    if (creating) {
        ResolverDialog(
            initial = null,
            onDismiss = { creating = false },
            onSave = {
                vm.saveResolver(it)
                creating = false
            },
        )
    }
    editing?.let { resolver ->
        ResolverDialog(
            initial = resolver,
            onDismiss = { editing = null },
            onSave = {
                vm.saveResolver(it)
                editing = null
            },
        )
    }
    deleting?.let { resolver ->
        ConfirmDialog(
            title = "Delete resolver?",
            text = "“${resolver.name}” will be removed from every profile and clone assignment.",
            confirmLabel = "Delete",
            onConfirm = { vm.deleteResolver(resolver.id) },
            onDismiss = { deleting = null },
        )
    }
}
