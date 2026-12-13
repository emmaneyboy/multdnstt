package com.emmaneyboy.multdnstt.ui.screens

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.CallMerge
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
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

@Composable
fun ProfilesScreen(vm: MainViewModel, onOpenMerge: () -> Unit) {
    val state by vm.state.collectAsStateWithLifecycle()
    var editing by remember { mutableStateOf<Profile?>(null) }
    var creating by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<Profile?>(null) }
    var revealing by remember { mutableStateOf<Set<String>>(emptySet()) }
    var showImport by remember { mutableStateOf(false) }
    var showExport by remember { mutableStateOf(false) }
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            SectionCard(
                title = "Profiles",
                subtitle = "Templates for dnstt domain, public key and SSH credentials.",
                action = {
                    TextButton(onClick = onOpenMerge) {
                        Icon(Icons.Filled.CallMerge, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Merge")
                    }
                },
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { creating = true }, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("New profile")
                    }
                    OutlinedButton(onClick = { showImport = true }, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Filled.Upload, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Import")
                    }
                    OutlinedButton(onClick = { showExport = true }, modifier = Modifier.weight(1f)) {
                        Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Export")
                    }
                }
                Text(
                    "Secrets stay on device; exports include them so treat a shared bundle as sensitive.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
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
                ) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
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

                        HorizontalDivider()
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            TextButton(onClick = { vm.setActiveProfile(profile.id) }) {
                                Text("Activate")
                            }
                            Text("spawn", style = MaterialTheme.typography.labelSmall)
                            listOf(1, 3, 5).forEach { count ->
                                TextButton(onClick = { vm.addClones(profile.id, count) }) { Text("+$count") }
                            }
                            Spacer(Modifier.weight(1f))
                            TextButton(onClick = { editing = profile }) {
                                Icon(Icons.Filled.Edit, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Edit")
                            }
                        }
                        Row {
                            TextButton(onClick = { vm.duplicateProfile(profile.id) }) {
                                Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Duplicate")
                            }
                            Spacer(Modifier.weight(1f))
                            TextButton(onClick = { deleting = profile }) {
                                Icon(Icons.Filled.Delete, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Delete")
                            }
                        }
                    }
                }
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
                vm.importBackup(raw)
                showImport = false
            },
        )
    }
    if (showExport) {
        val json = remember { vm.exportJson() }
        val shareString = remember { vm.exportShareString() }
        AlertDialog(
            onDismissRequest = { showExport = false },
            title = { Text("Export configuration") },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        "Shareable string",
                        style = MaterialTheme.typography.labelLarge,
                    )
                    Text(
                        shareString,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                    )
                    Text("JSON backup", style = MaterialTheme.typography.labelLarge)
                    Text(
                        json,
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            },
            confirmButton = {
                Button(onClick = { clipboard.setText(AnnotatedString(json)) }) {
                    Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Copy JSON")
                }
            },
            dismissButton = {
                TextButton(onClick = {
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, shareString)
                    }
                    runCatching {
                        context.startActivity(Intent.createChooser(intent, "Share configuration"))
                    }
                }) {
                    Icon(Icons.Filled.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Share")
                }
            },
        )
    }
}
