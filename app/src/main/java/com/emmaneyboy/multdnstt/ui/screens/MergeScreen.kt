package com.emmaneyboy.multdnstt.ui.screens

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
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import com.emmaneyboy.multdnstt.data.model.CompositeMember
import com.emmaneyboy.multdnstt.data.model.CompositeProfile
import com.emmaneyboy.multdnstt.data.model.Profile
import com.emmaneyboy.multdnstt.data.model.newId
import com.emmaneyboy.multdnstt.ui.MainViewModel
import com.emmaneyboy.multdnstt.ui.components.ConfirmDialog
import com.emmaneyboy.multdnstt.ui.components.EmptyState
import com.emmaneyboy.multdnstt.ui.components.LabeledField
import com.emmaneyboy.multdnstt.ui.components.ResolverChips
import com.emmaneyboy.multdnstt.ui.components.SectionCard
import com.emmaneyboy.multdnstt.ui.dialogs.CountStepper
import com.emmaneyboy.multdnstt.ui.dialogs.OverridesDialog

@Composable
fun MergeScreen(vm: MainViewModel) {
    val state by vm.state.collectAsStateWithLifecycle()

    var name by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<Map<String, CompositeMember>>(emptyMap()) }
    var globalResolvers by remember { mutableStateOf<List<String>>(emptyList()) }
    var overrideFor by remember { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf<CompositeProfile?>(null) }

    val canSave = name.isNotBlank() && selected.size >= 2 && selected.values.all { it.count > 0 }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            SectionCard(
                title = "Merged / composite profile",
                subtitle = "Pick two or more profiles and an exact clone count for each source.",
            ) {
                LabeledField(
                    "Merged profile name",
                    name,
                    { name = it },
                    placeholder = "Global blend",
                )
                if (state.profiles.isEmpty()) {
                    EmptyState(
                        icon = Icons.Filled.Tune,
                        title = "No source profiles",
                        text = "Create at least two profiles before merging.",
                    )
                } else {
                    Text("Sources", style = MaterialTheme.typography.labelLarge)
                    state.profiles.forEach { profile ->
                        val member = selected[profile.id]
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(
                                    checked = member != null,
                                    onCheckedChange = { checked ->
                                        selected = if (checked) {
                                            selected + (profile.id to CompositeMember(profileId = profile.id))
                                        } else {
                                            selected - profile.id
                                        }
                                    },
                                )
                                Column(Modifier.weight(1f)) {
                                    Text(profile.name, style = MaterialTheme.typography.bodyLarge)
                                    Text(
                                        "${profile.domain} · ${profile.sshUser}@${profile.sshHost.ifBlank { "server" }}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                if (member != null) {
                                    CountStepper(
                                        value = member.count,
                                        onChange = { value ->
                                            selected = selected + (profile.id to member.copy(count = value))
                                        },
                                        min = 1,
                                        max = 20,
                                    )
                                }
                            }
                            if (member != null) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        "Inherits ${profile.resolverIds.size.coerceAtLeast(0)} resolver id(s) · overrides ${if (member.overrides.isEmpty()) "none" else "set"}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.weight(1f),
                                    )
                                    TextButton(onClick = { overrideFor = profile.id }) {
                                        Text(if (member.overrides.isEmpty()) "Add overrides" else "Edit overrides")
                                    }
                                }
                            }
                        }
                    }

                    Text("Resolver override for the merged profile (optional)", style = MaterialTheme.typography.labelLarge)
                    ResolverChips(
                        resolvers = state.resolvers,
                        selectedIds = globalResolvers,
                        onToggle = { id ->
                            globalResolvers = if (id in globalResolvers) globalResolvers - id else globalResolvers + id
                        },
                    )

                    Text(
                        "Applying a merged profile reconciles clones by id: existing clones of this merge are replaced, " +
                            "manual clones and other clones keep running untouched.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )

                    Button(
                        enabled = canSave,
                        onClick = {
                            vm.saveComposite(
                                CompositeProfile(
                                    id = newId(),
                                    name = name.trim(),
                                    members = selected.values.toList(),
                                    resolverIds = globalResolvers,
                                ),
                            )
                            name = ""
                            selected = emptyMap()
                            globalResolvers = emptyList()
                        },
                    ) {
                        Text("Create & spawn ${selected.values.sumOf { it.count }} clones")
                    }
                }
            }
        }

        if (state.composites.isNotEmpty()) {
            items(state.composites, key = { it.id }) { composite ->
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
                ) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(composite.name, style = MaterialTheme.typography.titleSmall)
                        composite.members.forEach { member ->
                            val profile = state.profiles.firstOrNull { it.id == member.profileId }
                            Text(
                                "${profile?.name ?: "deleted profile"} × ${member.count}",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Text(
                            "${composite.totalClones()} clone(s) · ${composite.resolverIds.size} resolver override(s)",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { vm.applyComposite(composite.id) }) {
                                Text("Re-apply")
                            }
                            TextButton(onClick = { deleting = composite }) {
                                androidx.compose.material3.Icon(
                                    Icons.Filled.Delete,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(Modifier.width(4.dp))
                                Text("Delete")
                            }
                        }
                    }
                }
            }
        }

        item { Spacer(Modifier.size(24.dp)) }
    }

    overrideFor?.let { profileId ->
        val profile: Profile? = state.profiles.firstOrNull { it.id == profileId }
        val member = selected[profileId]
        if (profile != null && member != null) {
            OverridesDialog(
                title = profile.name,
                initial = member.overrides,
                onDismiss = { overrideFor = null },
                onSave = { overrides ->
                    selected = selected + (profileId to member.copy(overrides = overrides))
                    overrideFor = null
                },
            )
        }
    }

    deleting?.let { composite ->
        ConfirmDialog(
            title = "Delete merged profile?",
            text = "“${composite.name}” and the ${composite.totalClones()} clone(s) it generated will be removed.",
            confirmLabel = "Delete",
            onConfirm = { vm.deleteComposite(composite.id) },
            onDismiss = { deleting = null },
        )
    }
}
