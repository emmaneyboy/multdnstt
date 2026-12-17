package com.emmaneyboy.multdnstt.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.NetworkCheck
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.emmaneyboy.multdnstt.engine.PingClone
import com.emmaneyboy.multdnstt.ui.MainViewModel
import com.emmaneyboy.multdnstt.ui.components.SectionCard
import com.emmaneyboy.multdnstt.ui.components.StateChip
import com.emmaneyboy.multdnstt.ui.components.StatusPill
import com.emmaneyboy.multdnstt.ui.components.connectionStatus
import com.emmaneyboy.multdnstt.ui.dialogs.ProfileDialog
import com.emmaneyboy.multdnstt.ui.navigation.Routes
import com.emmaneyboy.multdnstt.util.formatBytes
import com.emmaneyboy.multdnstt.util.formatDuration
import com.emmaneyboy.multdnstt.util.formatRate
import com.emmaneyboy.multdnstt.util.formatRtt
import com.emmaneyboy.multdnstt.vpn.VpnState

@Composable
fun DashboardScreen(
    vm: MainViewModel,
    onNavigate: (String) -> Unit,
    onToggleVpn: () -> Unit,
    onConnectLink: (String) -> Unit,
) {
    var mode by rememberSaveable { mutableStateOf(0) }

    Column(modifier = Modifier.fillMaxSize()) {
        TabRow(
            selectedTabIndex = mode,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
        ) {
            Tab(
                selected = mode == 0,
                onClick = { mode = 0 },
                text = { Text("Tunnel") },
            )
            Tab(
                selected = mode == 1,
                onClick = { mode = 1 },
                text = { Text("Join a link") },
            )
        }
        Box(modifier = Modifier.weight(1f)) {
            if (mode == 1) {
                JoinScreen(
                    vm = vm,
                    onConnectLink = onConnectLink,
                    onToggleVpn = onToggleVpn,
                )
            } else {
                TunnelHome(vm = vm, onNavigate = onNavigate, onToggleVpn = onToggleVpn)
            }
        }
    }
}

@Composable
private fun TunnelHome(
    vm: MainViewModel,
    onNavigate: (String) -> Unit,
    onToggleVpn: () -> Unit,
) {
    val state by vm.state.collectAsStateWithLifecycle()
    val vpnState by vm.vpnState.collectAsStateWithLifecycle()
    val telemetry by vm.telemetry.collectAsStateWithLifecycle()
    val pingReport by vm.pingReport.collectAsStateWithLifecycle()
    val pinging by vm.pinging.collectAsStateWithLifecycle()

    val snapshot = telemetry.engine
    val usingTun = telemetry.tunRunning
    val txBytes = if (usingTun) telemetry.tunTxBytes else snapshot.totalTxBytes
    val rxBytes = if (usingTun) telemetry.tunRxBytes else snapshot.totalRxBytes
    val txBps = if (usingTun) telemetry.tunTxBps else snapshot.txBps
    val rxBps = if (usingTun) telemetry.tunRxBps else snapshot.rxBps
    val status = connectionStatus(vpnState, telemetry)
    val connected = vpnState is VpnState.Connected
    val cloneSnapshots = snapshot.clones.associateBy { it.id }
    val healthyCount = snapshot.clones.count { it.state == "healthy" }
    val tunnelTotal = if (snapshot.clones.isNotEmpty()) snapshot.clones.size else state.clones.size

    val cloneDiagnostics = remember { mutableStateMapOf<String, PingClone>() }
    LaunchedEffect(pingReport) {
        pingReport?.clones?.forEach { result -> cloneDiagnostics[result.id] = result }
    }

    val currentVpn = vpnState
    val statusLine = when (currentVpn) {
        is VpnState.Connected -> {
            val up = formatDuration(System.currentTimeMillis() - currentVpn.since)
            when {
                currentVpn.viaLink -> {
                    val host = if (currentVpn.remoteHost.isNotBlank()) {
                        "${currentVpn.remoteHost}:${currentVpn.remotePort}"
                    } else {
                        "shared link"
                    }
                    "Connected via shared link $host · up for $up"
                }

                status.label == "Degraded" -> "$healthyCount of $tunnelTotal healthy · up for $up"
                else -> "Up for $up · ${currentVpn.cloneCount} tunnel(s)"
            }
        }

        VpnState.Connecting -> "Establishing tunnels and pinning UDP"
        is VpnState.Error -> currentVpn.message
        else -> {
            val active = state.profiles.firstOrNull { it.id == state.activeProfileId }
                ?: state.profiles.firstOrNull()
            if (active == null) {
                "Create a profile to get started"
            } else {
                "${active.name} · ${state.clones.count { it.enabled }} tunnel(s) ready"
            }
        }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        StatusPill(
                            label = if (status.viaLink) "Connected via link" else status.label,
                            tone = status.tone,
                        )
                        Spacer(Modifier.weight(1f))
                        if (vpnState is VpnState.Connecting) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                            )
                        }
                    }
                    Text(
                        statusLine,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Button(
                        onClick = onToggleVpn,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(58.dp),
                    ) {
                        Icon(
                            if (vpnState.isActive) Icons.Filled.Stop else Icons.Filled.PlayArrow,
                            contentDescription = null,
                            modifier = Modifier.size(22.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            if (vpnState.isActive) "Disconnect" else "Connect",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            Icons.Filled.Speed,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(20.dp),
                        )
                        Text(
                            "↑ ${formatRate(txBps)}   ↓ ${formatRate(rxBps)}",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Spacer(Modifier.weight(1f))
                        Text(
                            formatBytes(txBytes + rxBytes),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (state.clones.isNotEmpty()) {
                        FilterChip(
                            selected = connected && healthyCount == tunnelTotal && tunnelTotal > 0,
                            onClick = { onNavigate(Routes.TUNNELS_DETAIL) },
                            label = {
                                Text("$healthyCount of $tunnelTotal healthy")
                            },
                            trailingIcon = {
                                Icon(
                                    Icons.Filled.ChevronRight,
                                    contentDescription = "Open tunnels",
                                    modifier = Modifier.size(18.dp),
                                )
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }

        if (state.profiles.isEmpty() || state.clones.isEmpty()) {
            item { FirstRunCard(vm = vm, onToggleVpn = onToggleVpn) }
        }

        if (state.clones.isNotEmpty()) {
            item {
                SectionCard(
                    title = "Tunnels",
                    subtitle = "${state.clones.count { it.enabled }} enabled · $healthyCount healthy",
                    action = {
                        Row {
                            listOf(1, 3, 5).forEach { count ->
                                TextButton(onClick = { vm.addClonesFromActive(count) }) { Text("+$count") }
                            }
                        }
                    },
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 288.dp)
                            .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        state.clones.sortedBy { it.name }.forEach { spec ->
                            val snap = cloneSnapshots[spec.id]
                            val stateWire = snap?.state ?: if (spec.enabled) "stopped" else "disabled"
                            val resolverName = snap?.resolver.orEmpty().ifBlank { "—" }
                            val detail = buildString {
                                append(resolverName)
                                append(" · ")
                                append(formatRtt(snap?.latencyMs ?: 0))
                                val resolverState = snap?.resolverState.orEmpty()
                                if (resolverState.isNotBlank()) {
                                    append(" · ")
                                    append(resolverState)
                                }
                                append(" · score ")
                                append(snap?.score ?: 0)
                            }
                            val diag = cloneDiagnostics[spec.id]
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    StateChip(stateWire)
                                    Column(Modifier.weight(1f)) {
                                        Text(spec.name, style = MaterialTheme.typography.bodyMedium)
                                        Text(
                                            detail,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                    Text(
                                        formatBytes(snap?.totalBytes ?: 0) + " · " +
                                            formatRate((snap?.txBps ?: 0.0) + (snap?.rxBps ?: 0.0)),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    TextButton(
                                        onClick = { vm.runPingClone(spec.id) },
                                        enabled = !pinging,
                                    ) {
                                        Icon(Icons.Filled.NetworkCheck, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text(if (pinging) "Diagnosing…" else "Diagnose")
                                    }
                                    if (stateWire != "healthy") {
                                        TextButton(onClick = { vm.recoverClone(spec.id) }) {
                                            Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                            Spacer(Modifier.width(4.dp))
                                            Text("Recover")
                                        }
                                    }
                                    val diagText = if (diag == null) {
                                        ""
                                    } else if (diag.ok) {
                                        "Reachable · ${formatRtt(diag.rttMs)}"
                                    } else {
                                        diag.error.ifBlank { diag.lastError.ifBlank { "Unreachable" } }
                                    }
                                    if (diagText.isNotBlank()) {
                                        Text(
                                            diagText,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (diag?.ok == true) {
                                                MaterialTheme.colorScheme.primary
                                            } else {
                                                MaterialTheme.colorScheme.error
                                            },
                                        )
                                    }
                                }
                                val lastError = snap?.lastError.orEmpty()
                                if (lastError.isNotBlank()) {
                                    Text(
                                        lastError,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                }
                            }
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = { onNavigate(Routes.TUNNELS_DETAIL) },
                            modifier = Modifier.weight(1f),
                        ) { Text("Manage tunnels") }
                        OutlinedButton(
                            onClick = { onNavigate(Routes.LOGS) },
                            modifier = Modifier.weight(1f),
                        ) { Text("Live logs") }
                    }
                }
            }
        }

        item { Spacer(Modifier.size(24.dp)) }
    }
}

@Composable
private fun FirstRunCard(vm: MainViewModel, onToggleVpn: () -> Unit) {
    val state by vm.state.collectAsStateWithLifecycle()
    val vpnState by vm.vpnState.collectAsStateWithLifecycle()
    var showProfileDialog by remember { mutableStateOf(false) }
    var testResult by remember { mutableStateOf("") }
    val activeProfile = state.profiles.firstOrNull { it.id == state.activeProfileId }
        ?: state.profiles.firstOrNull()
    val testedOk = testResult.startsWith("Profile test passed")

    SectionCard(
        title = "First run",
        subtitle = "Create a profile, test it, then connect.",
    ) {
        FirstRunStep(
            number = 1,
            title = "Create a profile",
            subtitle = if (activeProfile != null) activeProfile.name else "dnstt domain, public key and SSH login",
            done = state.profiles.isNotEmpty(),
            actionLabel = if (state.profiles.isEmpty()) "New profile" else null,
            onAction = { showProfileDialog = true },
        )
        FirstRunStep(
            number = 2,
            title = "Test it",
            subtitle = "Checks the profile and adds the first tunnel",
            done = testedOk,
            actionLabel = "Test profile",
            enabled = state.profiles.isNotEmpty(),
            onAction = {
                val id = activeProfile?.id ?: state.profiles.firstOrNull()?.id
                if (id != null) testResult = vm.testProfile(id)
            },
        )
        if (testResult.isNotBlank()) {
            Text(
                testResult,
                style = MaterialTheme.typography.labelMedium,
                color = if (testedOk) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            )
        }
        FirstRunStep(
            number = 3,
            title = "Connect",
            subtitle = "Turn on the VPN when the tunnel is ready",
            done = vpnState is VpnState.Connected,
            actionLabel = if (vpnState.isActive) "Disconnect" else "Connect",
            enabled = state.clones.any { it.enabled },
            onAction = onToggleVpn,
        )
        TextButton(onClick = { showProfileDialog = true }) {
            Text(if (state.profiles.isEmpty()) "Open profile editor" else "Edit/add another profile")
        }
    }

    if (showProfileDialog) {
        ProfileDialog(
            initial = null,
            resolvers = state.resolvers,
            onDismiss = { showProfileDialog = false },
            onSave = {
                vm.saveProfile(it)
                showProfileDialog = false
                testResult = ""
            },
        )
    }
}

@Composable
private fun FirstRunStep(
    number: Int,
    title: String,
    subtitle: String,
    done: Boolean,
    actionLabel: String? = null,
    enabled: Boolean = true,
    onAction: (() -> Unit)? = null,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Surface(
            shape = CircleShape,
            color = if (done) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
            modifier = Modifier.size(28.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Text(
                    if (done) "✓" else number.toString(),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (done) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(
                subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (actionLabel != null && onAction != null) {
            TextButton(onClick = onAction, enabled = enabled) { Text(actionLabel) }
        }
    }
}
