package com.emmaneyboy.multdnstt.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.AssistChip
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedIconButton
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
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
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
import com.emmaneyboy.multdnstt.data.model.Profile
import com.emmaneyboy.multdnstt.ui.MainViewModel
import com.emmaneyboy.multdnstt.ui.components.ConfirmDialog
import com.emmaneyboy.multdnstt.ui.components.EmptyState
import com.emmaneyboy.multdnstt.ui.components.SectionCard
import com.emmaneyboy.multdnstt.ui.components.SecretRow
import com.emmaneyboy.multdnstt.ui.dialogs.ImportDialog
import com.emmaneyboy.multdnstt.ui.dialogs.ProfileDialog
import com.emmaneyboy.multdnstt.ui.dialogs.ProfileExportDialog

@Composable
fun ProfilesScreen(vm: MainViewModel) {
    val state by vm.state.collectAsStateWithLifecycle()
    var editing by remember { mutableStateOf<Profile?>(null) }
    var creating by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<Profile?>(null) }
    var revealing by remember { mutableStateOf<Set<String>>(emptySet()) }
    var showImport by remember { mutableStateOf(false) }
    var exporting by remember { mutableStateOf<List<Profile>?>(null) }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Button(
                    onClick = { creating = true },
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp),
                ) {
                    Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("New profile", maxLines = 1)
                }
                OutlinedIconButton(onClick = { showImport = true }) {
                    Icon(Icons.Filled.Upload, contentDescription = "Import profiles")
                }
                OutlinedIconButton(
                    enabled = state.profiles.isNotEmpty(),
                    onClick = { exporting = state.profiles },
                ) {
                    Icon(Icons.Filled.Download, contentDescription = "Export all profiles")
                }
            }
        }

        if (state.profiles.isEmpty()) {
            item {
                SectionCard {
                    EmptyState(
                        icon = Icons.Filled.Add,
                        title = "No profiles",
                        text = "Create a profile with the dnstt tunnel domain, public key and SSH login.",
                        actionLabel = "Create profile",
                        onAction = { creating = true },
                    )
                }
            }
        } else {
            items(state.profiles, key = { it.id }) { profile ->
                val revealed = profile.id in revealing
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(profile.name, style = MaterialTheme.typography.titleSmall)
                                    if (state.activeProfileId == profile.id) {
                                        Spacer(Modifier.width(6.dp))
                                        Icon(
                                            Icons.Filled.CheckCircle,
                                            contentDescription = "Active profile",
                                            modifier = Modifier.size(16.dp),
                                            tint = MaterialTheme.colorScheme.primary,
                                        )
                                    }
                                }
                                Text(
                                    profile.domain,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            TextButton(
                                onClick = { revealing = if (revealed) revealing - profile.id else revealing + profile.id },
                            ) { Text(if (revealed) "Hide" else "Reveal") }
                        }

                        SecretRow("Public key", profile.publicKey, revealed) {
                            revealing = if (revealed) revealing - profile.id else revealing + profile.id
                        }
                        Text(
                            "SSH ${profile.sshUser}@${profile.sshHost.ifBlank { "server" }}:${profile.sshPort}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                        if (profile.sshPassword.isNotBlank()) {
                            SecretRow("SSH password", profile.sshPassword, revealed) {
                                revealing = if (revealed) revealing - profile.id else revealing + profile.id
                            }
                        }
                        if (profile.sshPrivateKey.isNotBlank()) {
                            SecretRow("Private key", profile.sshPrivateKey, revealed) {
                                revealing = if (revealed) revealing - profile.id else revealing + profile.id
                            }
                        }
                        if (profile.notes.isNotBlank()) {
                            Text(
                                profile.notes,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }

                        val resolverNames = state.resolvers
                            .filter { it.id in profile.resolverIds }
                            .joinToString { it.name.ifBlank { it.address } }
                        Text(
                            if (resolverNames.isBlank()) "Default resolvers: all enabled" else "Resolvers: $resolverNames",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )

                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "Spawn clones",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf(1, 3, 5).forEach { count ->
                                    AssistChip(
                                        onClick = { vm.addClones(profile.id, count) },
                                        label = { Text("+$count") },
                                    )
                                }
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            val isActive = state.activeProfileId == profile.id
                            FilledTonalButton(
                                enabled = !isActive,
                                onClick = { vm.setActiveProfile(profile.id) },
                            ) {
                                Text(if (isActive) "Active" else "Activate")
                            }
                            Spacer(Modifier.weight(1f))
                            IconButton(onClick = { editing = profile }, modifier = Modifier.size(40.dp)) {
                                Icon(Icons.Filled.Edit, contentDescription = "Edit", modifier = Modifier.size(20.dp))
                            }
                            IconButton(onClick = { vm.duplicateProfile(profile.id) }, modifier = Modifier.size(40.dp)) {
                                Icon(Icons.Filled.ContentCopy, contentDescription = "Duplicate", modifier = Modifier.size(20.dp))
                            }
                            IconButton(onClick = { exporting = listOf(profile) }, modifier = Modifier.size(40.dp)) {
                                Icon(Icons.Filled.Share, contentDescription = "Export", modifier = Modifier.size(20.dp))
                            }
                            IconButton(onClick = { deleting = profile }, modifier = Modifier.size(40.dp)) {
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
            item {
                Text(
                    "Exports contain profile details only (no clones, resolvers or settings). " +
                        "Secrets stay on device until you share an export, so treat it as sensitive.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 4.dp),
                )
            }
        }

        item { Spacer(Modifier.size(20.dp)) }
    }

    if (creating) {
        ProfileDialog(
            initial = null,
            resolvers = state.resolvers,
            onDismiss = { creating = false },
            onSave = {
                vm.saveProfile(it)
                creating = false
            },
        )
    }
    editing?.let { profile ->
        ProfileDialog(
            initial = profile,
            resolvers = state.resolvers,
            onDismiss = { editing = null },
            onSave = {
                vm.saveProfile(it)
                editing = null
            },
        )
    }
    deleting?.let { profile ->
        ConfirmDialog(
            title = "Delete profile?",
            text = "“${profile.name}” and every clone spawned from it will be removed. Other clones keep running.",
            confirmLabel = "Delete",
            onConfirm = {
                vm.deleteProfile(profile.id)
                revealing = revealing - profile.id
            },
            onDismiss = { deleting = null },
        )
    }
    if (showImport) {
        ImportDialog(
            onDismiss = { showImport = false },
            onImport = { raw ->
                vm.importProfiles(raw)
                showImport = false
            },
        )
    }
    exporting?.let { profiles ->
        val json = remember(profiles) { vm.exportProfilesJson(profiles) }
        val shareString = remember(profiles) { vm.exportProfilesShareString(profiles) }
        ProfileExportDialog(
            title = if (profiles.size == 1) "Export profile" else "Export ${profiles.size} profiles",
            json = json,
            shareString = shareString,
            onDismiss = { exporting = null },
        )
    }
}
