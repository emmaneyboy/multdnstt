package com.emmaneyboy.multdnstt.ui.dialogs

import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Search
import androidx.compose.foundation.layout.Box
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import android.content.Intent
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.emmaneyboy.multdnstt.data.model.CloneOverrides
import com.emmaneyboy.multdnstt.data.model.CloneSpec
import com.emmaneyboy.multdnstt.data.model.Profile
import com.emmaneyboy.multdnstt.data.model.ResolverEntry
import com.emmaneyboy.multdnstt.ui.components.LabeledField
import com.emmaneyboy.multdnstt.ui.components.LabeledSwitch
import com.emmaneyboy.multdnstt.ui.components.NumberField
import com.emmaneyboy.multdnstt.ui.components.ResolverChips

@Composable
private fun DialogColumn(content: @Composable () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 520.dp)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        content()
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(top = 4.dp),
    )
}

@Composable
private fun ProfileDropdown(
    profiles: List<Profile>,
    selectedId: String,
    onSelect: (String) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val selected = profiles.firstOrNull { it.id == selectedId }
    OutlinedButton(onClick = { open = true }, modifier = Modifier.fillMaxWidth()) {
        Text(
            selected?.let { it.name.ifBlank { it.domain } } ?: "Select a profile",
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Icon(Icons.Filled.ArrowDropDown, contentDescription = null)
    }
    if (open) {
        ProfilePickerDialog(
            profiles = profiles,
            selectedId = selectedId,
            onDismiss = { open = false },
            onSelect = {
                open = false
                onSelect(it)
            },
        )
    }
}

@Composable
private fun ProfilePickerDialog(
    profiles: List<Profile>,
    selectedId: String,
    onDismiss: () -> Unit,
    onSelect: (String) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val filtered = remember(query, profiles) {
        val q = query.trim()
        if (q.isEmpty()) profiles else profiles.filter { it.name.contains(q, true) || it.domain.contains(q, true) }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Choose profile") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (profiles.size > 6) {
                    OutlinedTextField(
                        value = query,
                        onValueChange = { query = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        placeholder = { Text("Search ${profiles.size} profiles") },
                        leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                    )
                }
                if (filtered.isEmpty()) {
                    Text(
                        "No matching profiles",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 16.dp),
                    )
                } else {
                    LazyColumn(modifier = Modifier.fillMaxWidth().heightIn(max = 360.dp)) {
                        items(filtered, key = { it.id }) { profile ->
                            val isSelected = profile.id == selectedId
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { onSelect(profile.id) }
                                    .padding(horizontal = 4.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        profile.name.ifBlank { profile.domain },
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = if (isSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        profile.domain,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                if (isSelected) {
                                    Icon(
                                        Icons.Filled.Check,
                                        contentDescription = "Selected",
                                        tint = MaterialTheme.colorScheme.primary,
                                    )
                                }
                            }
                            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
fun ProfileDialog(
    initial: Profile?,
    resolvers: List<ResolverEntry>,
    onDismiss: () -> Unit,
    onSave: (Profile) -> Unit,
) {
    val base = initial ?: Profile()
    var name by remember(initial) { mutableStateOf(base.name) }
    var domain by remember(initial) { mutableStateOf(base.domain) }
    var publicKey by remember(initial) { mutableStateOf(base.publicKey) }
    var sshHost by remember(initial) { mutableStateOf(base.sshHost) }
    var sshPort by remember(initial) { mutableStateOf(base.sshPort) }
    var sshUser by remember(initial) { mutableStateOf(base.sshUser) }
    var sshPassword by remember(initial) { mutableStateOf(base.sshPassword) }
    var sshPrivateKey by remember(initial) { mutableStateOf(base.sshPrivateKey) }
    var keepAlive by remember(initial) { mutableStateOf(base.keepAliveTarget) }
    var notes by remember(initial) { mutableStateOf(base.notes) }
    var resolverIds by remember(initial) { mutableStateOf(base.resolverIds) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "New profile" else "Edit profile") },
        text = {
            DialogColumn {
                SectionLabel("Tunnel")
                LabeledField("Profile name", name, { name = it }, placeholder = "Amsterdam A")
                LabeledField(
                    "dnstt tunnel domain",
                    domain,
                    { domain = it },
                    placeholder = "t.example.com",
                    supportingText = "Root of the delegated tunnel zone on the server",
                )
                LabeledField(
                    "dnstt public key (hex)",
                    publicKey,
                    { publicKey = it },
                    placeholder = "64 hex characters",
                    supportingText = "The server's server.pub value",
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SectionLabel("SSH transport")
                LabeledField("SSH host (server side)", sshHost, { sshHost = it }, placeholder = "127.0.0.1")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    LabeledField("SSH user", sshUser, { sshUser = it }, modifier = Modifier.weight(1.4f), placeholder = "root")
                    NumberField("Port", sshPort, { sshPort = it }, modifier = Modifier.weight(1f))
                }
                LabeledField("SSH password", sshPassword, { sshPassword = it }, isSecret = true)
                LabeledField(
                    "SSH private key (PEM/OpenSSH)",
                    sshPrivateKey,
                    { sshPrivateKey = it },
                    singleLine = false,
                    supportingText = "Optional; used instead of / in addition to the password",
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SectionLabel("Optional")
                LabeledField(
                    "Keep-alive target override",
                    keepAlive,
                    { keepAlive = it },
                    placeholder = "1.1.1.1:443",
                    supportingText = "Leave empty to use the global keep-alive target",
                )
                LabeledField("Notes", notes, { notes = it }, singleLine = false)
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                SectionLabel("Default resolvers for clones")
                ResolverChips(
                    resolvers = resolvers,
                    selectedIds = resolverIds,
                    onToggle = { id ->
                        resolverIds = if (id in resolverIds) resolverIds - id else resolverIds + id
                    },
                )
            }
        },
        confirmButton = {
            Button(
                enabled = name.isNotBlank() && domain.isNotBlank() && publicKey.isNotBlank(),
                onClick = {
                    onSave(
                        base.copy(
                            name = name.trim(),
                            domain = domain.trim(),
                            publicKey = publicKey.trim(),
                            sshHost = sshHost.trim(),
                            sshPort = sshPort.coerceIn(1, 65535),
                            sshUser = sshUser.trim().ifBlank { "root" },
                            sshPassword = sshPassword,
                            sshPrivateKey = sshPrivateKey,
                            keepAliveTarget = keepAlive.trim(),
                            notes = notes.trim(),
                            resolverIds = resolverIds,
                        ),
                    )
                },
            ) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
fun ResolverDialog(
    initial: ResolverEntry?,
    onDismiss: () -> Unit,
    onSave: (ResolverEntry) -> Unit,
) {
    val base = initial ?: ResolverEntry(type = "udp")
    var name by remember(initial) { mutableStateOf(base.name) }
    var address by remember(initial) { mutableStateOf(base.address) }
    var type by remember(initial) { mutableStateOf(base.type) }
    var enabled by remember(initial) { mutableStateOf(base.enabled) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "New resolver" else "Edit resolver") },
        text = {
            DialogColumn {
                LabeledField("Name", name, { name = it }, placeholder = "Cloudflare")
                SectionLabel("Protocol")
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                    listOf("udp" to "UDP", "dot" to "DoT", "doh" to "DoH").forEach { (value, label) ->
                        FilterChip(
                            selected = type == value,
                            onClick = { type = value },
                            modifier = Modifier.weight(1f),
                            label = {
                                Text(label, modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
                            },
                        )
                    }
                }
                LabeledField(
                    "Endpoint",
                    address,
                    { address = it },
                    placeholder = when (type) {
                        "doh" -> "https://cloudflare-dns.com/dns-query"
                        "dot" -> "1.1.1.1:853"
                        else -> "1.1.1.1:53"
                    },
                    supportingText = when (type) {
                        "doh" -> "Full DoH URL (RFC 8484)"
                        "dot" -> "host:853"
                        else -> "host:53"
                    },
                )
                LabeledSwitch("Enabled", "Disabled resolvers are never assigned", enabled, { enabled = it })
            }
        },
        confirmButton = {
            Button(
                enabled = address.isNotBlank(),
                onClick = {
                    onSave(
                        base.copy(
                            name = name.trim().ifBlank { address.trim() },
                            address = address.trim(),
                            type = type,
                            enabled = enabled,
                        ),
                    )
                },
            ) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
fun CloneDialog(
    initial: CloneSpec,
    profiles: List<Profile>,
    resolvers: List<ResolverEntry>,
    onDismiss: () -> Unit,
    onSave: (CloneSpec) -> Unit,
) {
    var name by remember(initial.id) { mutableStateOf(initial.name) }
    var profileId by remember(initial.id) { mutableStateOf(initial.profileId) }
    var enabled by remember(initial.id) { mutableStateOf(initial.enabled) }
    var priority by remember(initial.id) { mutableStateOf(initial.priority) }
    var weight by remember(initial.id) { mutableStateOf(initial.weight) }
    var resolverIds by remember(initial.id) { mutableStateOf(initial.resolverIds) }
    var overrides by remember(initial.id) { mutableStateOf(initial.overrides) }
    var showOverrides by remember(initial.id) { mutableStateOf(!initial.overrides.isEmpty()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Edit clone") },
        text = {
            DialogColumn {
                LabeledField("Clone name", name, { name = it })
                SectionLabel("Parent profile")
                ProfileDropdown(profiles, profileId) { profileId = it }
                LabeledSwitch("Enabled", "Disabled clones stay configured but idle", enabled, { enabled = it })
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NumberField(
                        label = "Priority (lower wins)",
                        value = priority,
                        onValueChange = { priority = it },
                        modifier = Modifier.weight(1f),
                    )
                    NumberField(
                        label = "Weight",
                        value = weight,
                        onValueChange = { weight = it },
                        modifier = Modifier.weight(1f),
                    )
                }
                SectionLabel("Assigned resolvers")
                ResolverChips(
                    resolvers = resolvers,
                    selectedIds = resolverIds,
                    onToggle = { id ->
                        resolverIds = if (id in resolverIds) resolverIds - id else resolverIds + id
                    },
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                TextButton(onClick = { showOverrides = !showOverrides }) {
                    Text(if (showOverrides) "Hide overrides" else "Show overrides (advanced)")
                }
                if (showOverrides) {
                LabeledField("Domain override", overrides.domain, { overrides = overrides.copy(domain = it) })
                LabeledField("Public key override", overrides.publicKey, { overrides = overrides.copy(publicKey = it) })
                LabeledField("SSH host override", overrides.sshHost, { overrides = overrides.copy(sshHost = it) })
                NumberField("SSH port override (0 = inherit)", overrides.sshPort, {
                    overrides = overrides.copy(sshPort = it)
                })
                LabeledField("SSH user override", overrides.sshUser, { overrides = overrides.copy(sshUser = it) })
                LabeledField("SSH password override", overrides.sshPassword, {
                    overrides = overrides.copy(sshPassword = it)
                }, isSecret = true)
                LabeledField("Keep-alive target override", overrides.keepAliveTarget, {
                    overrides = overrides.copy(keepAliveTarget = it)
                })
                }
            }
        },
        confirmButton = {
            Button(
                enabled = name.isNotBlank() && profileId.isNotBlank(),
                onClick = {
                    onSave(
                        initial.copy(
                            name = name.trim(),
                            profileId = profileId,
                            enabled = enabled,
                            priority = priority.coerceAtLeast(1),
                            weight = weight.coerceIn(1, 10),
                            resolverIds = resolverIds,
                            overrides = overrides,
                        ),
                    )
                },
            ) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
fun AddCloneDialog(
    profiles: List<Profile>,
    defaultProfileId: String?,
    onDismiss: () -> Unit,
    onAdd: (profileId: String, count: Int) -> Unit,
) {
    var profileId by remember { mutableStateOf(defaultProfileId ?: profiles.firstOrNull()?.id.orEmpty()) }
    var count by remember { mutableStateOf(1) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Spawn clones") },
        text = {
            DialogColumn {
                SectionLabel("Source profile")
                ProfileDropdown(profiles, profileId) { profileId = it }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Clone count", style = MaterialTheme.typography.bodyLarge)
                        Text(
                            "Up to 20 at once",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    IconButton(onClick = { count = (count - 1).coerceAtLeast(1) }) {
                        Icon(Icons.Filled.Remove, contentDescription = "Decrease")
                    }
                    Text(
                        count.toString(),
                        style = MaterialTheme.typography.titleMedium,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.width(32.dp),
                    )
                    IconButton(onClick = { count = (count + 1).coerceAtMost(20) }) {
                        Icon(Icons.Filled.Add, contentDescription = "Increase")
                    }
                }
            }
        },
        confirmButton = {
            Button(
                enabled = profileId.isNotBlank(),
                onClick = { onAdd(profileId, count) },
            ) { Text("Spawn") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
fun OverridesDialog(
    title: String,
    initial: CloneOverrides,
    onDismiss: () -> Unit,
    onSave: (CloneOverrides) -> Unit,
) {
    var overrides by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("$title overrides") },
        text = {
            DialogColumn {
                LabeledField("Domain", overrides.domain, { overrides = overrides.copy(domain = it) })
                LabeledField("Public key", overrides.publicKey, { overrides = overrides.copy(publicKey = it) })
                LabeledField("SSH host", overrides.sshHost, { overrides = overrides.copy(sshHost = it) })
                NumberField("SSH port (0 = inherit)", overrides.sshPort, {
                    overrides = overrides.copy(sshPort = it)
                })
                LabeledField("SSH user", overrides.sshUser, { overrides = overrides.copy(sshUser = it) })
                LabeledField("SSH password", overrides.sshPassword, { overrides = overrides.copy(sshPassword = it) }, isSecret = true)
                LabeledField("SSH private key", overrides.sshPrivateKey, {
                    overrides = overrides.copy(sshPrivateKey = it)
                }, singleLine = false)
                LabeledField("Keep-alive target", overrides.keepAliveTarget, {
                    overrides = overrides.copy(keepAliveTarget = it)
                })
            }
        },
        confirmButton = {
            Button(onClick = { onSave(overrides) }) { Text("Apply") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
fun ImportDialog(
    onDismiss: () -> Unit,
    onImport: (String) -> Unit,
) {
    var raw by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Import profiles") },
        text = {
            Column {
                OutlinedTextField(
                    value = raw,
                    onValueChange = { raw = it },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 160.dp),
                    label = { Text("Paste profile JSON or multdnstt://profile/… string") },
                    minLines = 6,
                    maxLines = 12,
                )
                Text(
                    "Imported profiles are added to the existing ones; nothing is removed. " +
                        "Legacy full backups are accepted and only their profiles are imported.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
        },
        confirmButton = {
            Button(enabled = raw.isNotBlank(), onClick = { onImport(raw) }) { Text("Import") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/**
 * Shows a profile-only export (share string + JSON). Used for single-profile
 * and all-profile exports; clones, resolvers and settings are never included.
 */
@Composable
fun ProfileExportDialog(
    title: String,
    json: String,
    shareString: String,
    onDismiss: () -> Unit,
) {
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "Only profile details are exported (dnstt domain, public key and SSH credentials). " +
                        "Clones, resolvers and settings are not included. The payload contains secrets.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text("Shareable string", style = MaterialTheme.typography.labelLarge)
                Text(
                    shareString,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                )
                Text("JSON", style = MaterialTheme.typography.labelLarge)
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
                runCatching { context.startActivity(Intent.createChooser(intent, "Share profile")) }
            }) {
                Icon(Icons.Filled.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text("Share")
            }
        },
    )
}

@Composable
fun CountStepper(
    value: Int,
    onChange: (Int) -> Unit,
    min: Int = 0,
    max: Int = 20,
    modifier: Modifier = Modifier,
) {
    Row(modifier = modifier, verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = { onChange((value - 1).coerceAtLeast(min)) }) {
            Icon(Icons.Filled.Remove, contentDescription = "Decrease")
        }
        Text(value.toString(), style = MaterialTheme.typography.titleMedium)
        IconButton(onClick = { onChange((value + 1).coerceAtMost(max)) }) {
            Icon(Icons.Filled.Add, contentDescription = "Increase")
        }
    }
}
