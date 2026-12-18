package com.emmaneyboy.multdnstt.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.material3.AssistChip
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
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.NetworkCheck
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.emmaneyboy.multdnstt.data.model.CloneSpec
import com.emmaneyboy.multdnstt.data.model.Profile
import com.emmaneyboy.multdnstt.engine.CloneSnapshot
import com.emmaneyboy.multdnstt.engine.EngineConfigFactory
import com.emmaneyboy.multdnstt.engine.ResolverSnapshot
import com.emmaneyboy.multdnstt.ui.MainViewModel
import com.emmaneyboy.multdnstt.ui.components.ConfirmDialog
import com.emmaneyboy.multdnstt.ui.components.EmptyState
import com.emmaneyboy.multdnstt.ui.components.SectionCard
import com.emmaneyboy.multdnstt.ui.components.StateChip
import com.emmaneyboy.multdnstt.ui.dialogs.AddCloneDialog
import com.emmaneyboy.multdnstt.ui.dialogs.CloneDialog
import com.emmaneyboy.multdnstt.util.formatBytes
import com.emmaneyboy.multdnstt.util.formatDuration
import com.emmaneyboy.multdnstt.util.formatRate
import com.emmaneyboy.multdnstt.util.formatRtt

@Composable
fun ClonesScreen(vm: MainViewModel) {
    val state by vm.state.collectAsStateWithLifecycle()
    val telemetry by vm.telemetry.collectAsStateWithLifecycle()
    val snapshots = telemetry.engine.clones.associateBy { it.id }
    val resolverHealth = telemetry.engine.resolvers.associateBy { it.address }
    val resolved = remember(state) { EngineConfigFactory.resolve(state).associateBy { it.spec.id } }

    var showAdd by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<CloneSpec?>(null) }
    var deleting by remember { mutableStateOf<CloneSpec?>(null) }
    var clearing by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            SectionCard(
                title = "Fault-isolated clones",
                subtitle = "Every clone has its own transport, health state and backoff.",
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { showAdd = true },
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Spawn clones", maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = { vm.runPing(state.settings.keepAliveTarget) },
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Filled.NetworkCheck, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Ping all", maxLines = 1)
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Quick add",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        listOf(1, 3, 5).forEach { count ->
                            AssistChip(
                                onClick = { vm.addClonesFromActive(count) },
                                label = { Text("+$count") },
                            )
                        }
                        IconButton(
                            enabled = state.clones.isNotEmpty(),
                            onClick = { clearing = true },
                            modifier = Modifier.size(40.dp),
                        ) {
                            Icon(
                                Icons.Filled.DeleteSweep,
                                contentDescription = "Clear / delete clones",
                                tint = if (state.clones.isNotEmpty()) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }

        if (state.clones.isEmpty()) {
            item {
                SectionCard {
                    EmptyState(
                        icon = Icons.Filled.Add,
                        title = "No clones yet",
                        text = "Select a profile and spawn one or more isolated clones.",
                        actionLabel = if (state.profiles.isEmpty()) "Create a profile first" else "Spawn clones",
                        onAction = { if (state.profiles.isNotEmpty()) showAdd = true },
                    )
                }
            }
        } else {
            items(state.clones, key = { it.id }) { spec ->
                val snapshot = snapshots[spec.id]
                val info = resolved[spec.id]
                CloneCard(
                    spec = spec,
                    snapshot = snapshot,
                    resolverHealth = resolverHealth[snapshot?.resolver.orEmpty()],
                    profileName = info?.profile?.name ?: "missing profile",
                    domain = info?.domain.orEmpty(),
                    resolverNames = info?.resolvers
                        ?.takeIf { it.isNotEmpty() }
                        ?.let { resolvers ->
                            val preferred = resolvers.first().name.ifBlank { resolvers.first().address }
                            if (resolvers.size > 1) "$preferred +${resolvers.size - 1} fallback" else preferred
                        }
                        .orEmpty(),
                    onToggle = { vm.setCloneEnabled(spec.id, it) },
                    onEdit = { editing = spec },
                    onDelete = { deleting = spec },
                    onDuplicate = { vm.duplicateClone(spec.id) },
                    onShuffleResolver = { vm.reshuffleCloneResolver(spec.id) },
                    onRecover = { vm.recoverClone(spec.id) },
                )
            }
        }

        item { Spacer(Modifier.size(20.dp)) }
    }

    if (clearing) {
        ClearClonesDialog(
            clones = state.clones,
            profiles = state.profiles,
            onDismiss = { clearing = false },
            onConfirm = { profileId ->
                vm.deleteClonesForProfile(profileId)
                clearing = false
            },
        )
    }

    if (showAdd) {
        AddCloneDialog(
            profiles = state.profiles,
            defaultProfileId = state.activeProfileId,
            onDismiss = { showAdd = false },
            onAdd = { profileId, count ->
                vm.addClones(profileId, count)
                showAdd = false
            },
        )
    }
    editing?.let { spec ->
        CloneDialog(
            initial = spec,
            profiles = state.profiles,
            resolvers = state.resolvers,
            onDismiss = { editing = null },
            onSave = {
                vm.updateClone(it)
                editing = null
            },
        )
    }
    deleting?.let { spec ->
        ConfirmDialog(
            title = "Delete clone?",
            text = "“${spec.name}” will be torn down. Other clones and their active sessions are not affected.",
            confirmLabel = "Delete",
            onConfirm = { vm.deleteClone(spec.id) },
            onDismiss = { deleting = null },
        )
    }
}

@Composable
private fun CloneCard(
    spec: CloneSpec,
    snapshot: CloneSnapshot?,
    resolverHealth: ResolverSnapshot?,
    profileName: String,
    domain: String,
    resolverNames: String,
    onToggle: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onDuplicate: () -> Unit,
    onShuffleResolver: () -> Unit,
    onRecover: () -> Unit,
) {
    val state = snapshot?.state ?: if (spec.enabled) "stopped" else "disabled"
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(spec.name, style = MaterialTheme.typography.titleSmall)
                    Text(
                        "$profileName · ${domain.ifBlank { "no domain" }}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                StateChip(state)
                Spacer(Modifier.width(8.dp))
                Switch(checked = spec.enabled, onCheckedChange = onToggle)
            }

            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    "RTT ${formatRtt(snapshot?.latencyMs ?: 0)}",
                    style = MaterialTheme.typography.labelSmall,
                )
                Text(
                    "conns ${snapshot?.activeConns ?: 0}/${snapshot?.totalConns ?: 0}",
                    style = MaterialTheme.typography.labelSmall,
                )
                Text(
                    "up ${formatDuration(snapshot?.uptimeMs ?: 0)}",
                    style = MaterialTheme.typography.labelSmall,
                )
                Text(
                    "prio ${spec.priority} · w${spec.weight}",
                    style = MaterialTheme.typography.labelSmall,
                )
            }
            Text(
                "score ${snapshot?.score ?: 0} · fail streak ${snapshot?.failureStreak ?: 0} · " +
                    "soft ${snapshot?.softFailures ?: 0}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Text(
                text = "TX ${formatBytes(snapshot?.txBytes ?: 0)} · RX ${formatBytes(snapshot?.rxBytes ?: 0)} · " +
                    "${formatRate((snapshot?.txBps ?: 0.0) + (snapshot?.rxBps ?: 0.0))}",
                style = MaterialTheme.typography.bodySmall,
            )

            if (resolverNames.isNotBlank()) {
                Text(
                    resolverNames,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (resolverHealth != null) {
                Text(
                    "resolver ${resolverHealth.state} · score ${resolverHealth.score} · RTT ${formatRtt(resolverHealth.rttMs)}" +
                        " · fail ${resolverHealth.failures} (timeouts ${resolverHealth.timeouts})",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (resolverHealth.state == "healthy") {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.error
                    },
                )
            }

            val lastError = snapshot?.lastError.orEmpty()
            if (lastError.isNotBlank()) {
                Text(
                    lastError,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "${spec.resolverIds.size} ${if (spec.resolverIds.size == 1) "resolver" else "resolvers"} in pool",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onEdit, modifier = Modifier.size(40.dp)) {
                    Icon(Icons.Filled.Edit, contentDescription = "Edit", modifier = Modifier.size(20.dp))
                }
                IconButton(onClick = onDuplicate, modifier = Modifier.size(40.dp)) {
                    Icon(Icons.Filled.ContentCopy, contentDescription = "Duplicate", modifier = Modifier.size(20.dp))
                }
                IconButton(onClick = onDelete, modifier = Modifier.size(40.dp)) {
                    Icon(
                        Icons.Filled.Delete,
                        contentDescription = "Delete",
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onShuffleResolver, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Filled.Shuffle, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Shuffle resolver", maxLines = 1)
                }
                OutlinedButton(onClick = onRecover, modifier = Modifier.weight(1f)) {
                    Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Recover", maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun ClearClonesDialog(
    clones: List<CloneSpec>,
    profiles: List<Profile>,
    onDismiss: () -> Unit,
    onConfirm: (profileId: String?) -> Unit,
) {
    var filter by remember { mutableStateOf<String?>(null) }
    val countsByProfile = clones.groupingBy { it.profileId }.eachCount()
    val affected = clones.count { filter == null || it.profileId == filter }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Delete clones") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Choose which clones to remove. Active sessions of removed clones are torn down; " +
                        "profiles, resolvers and settings are kept.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FilterChip(
                    selected = filter == null,
                    onClick = { filter = null },
                    label = { Text("All clones (${clones.size})") },
                    modifier = Modifier.fillMaxWidth(),
                )
                profiles.forEach { profile ->
                    val count = countsByProfile[profile.id] ?: 0
                    if (count > 0) {
                        FilterChip(
                            selected = filter == profile.id,
                            onClick = { filter = profile.id },
                            label = { Text("${profile.name} ($count)") },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                Text(
                    "$affected clone(s) will be removed.",
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        },
        confirmButton = {
            Button(
                enabled = affected > 0,
                onClick = { onConfirm(filter) },
            ) { Text("Delete") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}
