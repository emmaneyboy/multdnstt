package com.emmaneyboy.multdnstt.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.emmaneyboy.multdnstt.data.LogRepository
import com.emmaneyboy.multdnstt.data.model.AppSettings
import com.emmaneyboy.multdnstt.data.model.AppState
import com.emmaneyboy.multdnstt.data.model.CloneOverrides
import com.emmaneyboy.multdnstt.data.model.CloneSpec
import com.emmaneyboy.multdnstt.data.model.Profile
import com.emmaneyboy.multdnstt.data.model.ResolverEntry
import com.emmaneyboy.multdnstt.data.model.ShareSettings
import com.emmaneyboy.multdnstt.data.model.SplitMode
import com.emmaneyboy.multdnstt.data.model.Strategy
import com.emmaneyboy.multdnstt.data.model.ThemeMode
import com.emmaneyboy.multdnstt.data.model.defaultResolvers
import com.emmaneyboy.multdnstt.data.model.newId
import com.emmaneyboy.multdnstt.engine.AppGraph
import com.emmaneyboy.multdnstt.engine.EngineConfigFactory
import com.emmaneyboy.multdnstt.engine.EngineHolder
import com.emmaneyboy.multdnstt.engine.PingReport
import com.emmaneyboy.multdnstt.engine.PingRequest
import com.emmaneyboy.multdnstt.util.HotshareAddress
import com.emmaneyboy.multdnstt.util.HotshareNetwork
import com.emmaneyboy.multdnstt.util.InstalledApp
import com.emmaneyboy.multdnstt.util.InstalledApps
import com.emmaneyboy.multdnstt.vpn.TelemetryManager
import com.emmaneyboy.multdnstt.vpn.VpnController
import com.emmaneyboy.multdnstt.util.ProxyLink
import com.emmaneyboy.multdnstt.vpn.VpnLaunch
import com.emmaneyboy.multdnstt.vpn.VpnState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val repo = AppGraph.repository(application)
    private val reconcileMutex = Mutex()

    val state: StateFlow<AppState> = repo.state
    val vpnState = VpnController.state
    val telemetry = TelemetryManager.telemetry
    val logs = LogRepository.lines

    private val _messages = MutableSharedFlow<String>(extraBufferCapacity = 12)
    val messages: SharedFlow<String> = _messages.asSharedFlow()

    private val _pingReport = MutableStateFlow<PingReport?>(null)
    val pingReport: StateFlow<PingReport?> = _pingReport.asStateFlow()

    private val _pinging = MutableStateFlow(false)
    val pinging: StateFlow<Boolean> = _pinging.asStateFlow()

    private val _resolversProbing = MutableStateFlow(false)
    val resolversProbing: StateFlow<Boolean> = _resolversProbing.asStateFlow()

    private val _hotshareAddress = MutableStateFlow<HotshareAddress?>(null)
    val hotshareAddress: StateFlow<HotshareAddress?> = _hotshareAddress.asStateFlow()

    private val _installedApps = MutableStateFlow<List<InstalledApp>>(emptyList())
    val installedApps: StateFlow<List<InstalledApp>> = _installedApps.asStateFlow()

    private val _appsLoading = MutableStateFlow(false)
    val appsLoading: StateFlow<Boolean> = _appsLoading.asStateFlow()

    init {
        viewModelScope.launch {
            repo.ensureLoaded()
            while (isActive) {
                refreshHotshareAddress()
                delay(3000L)
            }
        }
    }

    /** Waits for persisted state; used by launcher/tile intents. */
    suspend fun awaitLoaded() {
        repo.ensureLoaded()
    }

    fun recordRecentLink(link: String) {
        val value = link.trim()
        if (value.isEmpty()) return
        viewModelScope.launch {
            repo.mutate { s ->
                s.copy(
                    recentLinks = (listOf(value) + s.recentLinks.filterNot { it == value }).take(8),
                )
            }
        }
    }

    fun removeRecentLink(link: String) {
        viewModelScope.launch {
            repo.mutate { s -> s.copy(recentLinks = s.recentLinks.filterNot { it == link }) }
        }
    }

    fun clearRecentLinks() {
        viewModelScope.launch {
            repo.mutate { s -> s.copy(recentLinks = emptyList()) }
        }
    }

    private suspend fun refreshHotshareAddress() {
        val share = repo.state.value.settings.share
        val vpnUp = VpnController.state.value is VpnState.Connected
        val detected = if (share.enabled && vpnUp) {
            withContext(Dispatchers.IO) { HotshareNetwork.detect() }
        } else {
            null
        }
        val previous = _hotshareAddress.value
        if (previous == detected) return
        _hotshareAddress.value = detected
        if (detected != null) {
            LogRepository.local(
                "info",
                "hotshare",
                "LAN address ${detected.ip} on ${detected.interfaceName}" +
                    if (detected.hotspot) " (hotspot)" else "",
            )
            // Re-evaluate reconcile on IP/interface changes; identical config
            // is a no-op for clones and listeners.
            reconcileNow()
        }
    }

    private fun message(text: String) {
        _messages.tryEmit(text)
    }

    // ---------------------------------------------------------------------
    // persistence + live reconcile
    // ---------------------------------------------------------------------

    private fun persist(block: (AppState) -> AppState) {
        viewModelScope.launch {
            repo.mutate(block)
            reconcileNow()
        }
    }

    private suspend fun reconcileNow() {
        if (EngineHolder.current() == null) return
        reconcileMutex.withLock {
            withContext(Dispatchers.IO) {
                val result = EngineConfigFactory.build(repo.state.value, requireClones = false)
                val config = result.getOrNull()
                if (config == null) {
                    LogRepository.local(
                        "warn",
                        "engine",
                        "reconcile skipped: ${result.exceptionOrNull()?.message}",
                    )
                    return@withContext
                }
                EngineHolder.updateConfig(config)?.let { report ->
                    LogRepository.local("info", "engine", "reconcile: ${report.message}")
                }
            }
        }
    }

    // ---------------------------------------------------------------------
    // connection
    // ---------------------------------------------------------------------

    fun prepareLaunch(): VpnLaunch? {
        val snapshot = repo.state.value
        val result = EngineConfigFactory.build(snapshot)
        result.onFailure { message(it.message ?: "Invalid configuration") }
        val config = result.getOrNull() ?: return null

        if (snapshot.clones.none { it.enabled }) {
            message("Enable at least one clone before connecting")
            return null
        }

        val mode = SplitMode.fromWire(snapshot.settings.splitMode)
        val packages = when (mode) {
            SplitMode.ALL -> emptyList()
            SplitMode.BYPASS -> snapshot.settings.bypassPackages
            SplitMode.ONLY -> snapshot.settings.allowedPackages
        }
        if (mode == SplitMode.ONLY && packages.isEmpty()) {
            message("Split tunnelling is set to only-selected apps: pick at least one app first")
            return null
        }
        return VpnLaunch(
            engineConfig = config,
            splitMode = mode.wire,
            packages = packages,
            mtu = snapshot.settings.mtu.coerceIn(1280, 8500),
            socksPort = snapshot.settings.socksPort.coerceIn(1024, 65535),
            hevSocksPort = EngineConfigFactory.hevSocksPort(snapshot.settings.socksPort),
            logLevel = snapshot.settings.logLevel,
            dns1 = snapshot.settings.dns1.trim(),
            dns2 = snapshot.settings.dns2.trim(),
            ipv6Enabled = snapshot.settings.ipv6Enabled,
            mappedDns = snapshot.settings.mappedDns,
            // hev must outlast the Go DNS/SSH setup budget, otherwise it gives
            // up on a slow tunnel before the engine finishes connecting.
            connectTimeoutMs = (snapshot.settings.connectTimeoutSec.coerceIn(5, 300) + 5) * 1000,
        )
    }

    /**
     * Link mode: this phone acts as the VPN client for a SOCKS5 link shared by
     * another device (Hotshare). No local dnstt engine is started.
     */
    fun prepareLinkLaunch(link: String): VpnLaunch? {
        val remote = when (val parsed = ProxyLink.parse(link)) {
            is ProxyLink.Result.Ok -> parsed.proxy
            is ProxyLink.Result.Error -> {
                message(parsed.message)
                return null
            }
        }
        val settings = repo.state.value.settings
        return VpnLaunch(
            engineConfig = "",
            splitMode = SplitMode.ALL.wire,
            packages = emptyList(),
            mtu = settings.mtu.coerceIn(1280, 8500),
            socksPort = settings.socksPort.coerceIn(1024, 65535),
            hevSocksPort = EngineConfigFactory.hevSocksPort(settings.socksPort),
            logLevel = settings.logLevel,
            dns1 = settings.dns1.trim(),
            dns2 = settings.dns2.trim(),
            ipv6Enabled = false,
            // The sharing device resolves hostnames, so mapped DNS stays on.
            mappedDns = true,
            connectTimeoutMs = 30_000,
            remote = remote,
        )
    }

    fun disconnect() {
        VpnController.stop(getApplication())
    }

    fun resetTrafficStats() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { TelemetryManager.resetCounters() }
            message("Traffic counters reset")
        }
    }

    // ---------------------------------------------------------------------
    // profiles
    // ---------------------------------------------------------------------

    fun saveProfile(profile: Profile) {
        persist { s ->
            val exists = s.profiles.any { it.id == profile.id }
            val profiles = if (exists) {
                s.profiles.map { if (it.id == profile.id) profile else it }
            } else {
                s.profiles + profile
            }
            s.copy(
                profiles = profiles,
                activeProfileId = s.activeProfileId ?: profile.id,
            )
        }
    }

    fun deleteProfile(id: String) {
        persist { s ->
            val remaining = s.profiles.filterNot { it.id == id }
            s.copy(
                profiles = remaining,
                clones = s.clones.filterNot { it.profileId == id },
                activeProfileId = when {
                    s.activeProfileId != id -> s.activeProfileId
                    else -> remaining.firstOrNull()?.id
                },
            )
        }
    }

    fun duplicateProfile(id: String) {
        persist { s ->
            val original = s.profiles.firstOrNull { it.id == id } ?: return@persist s
            s.copy(profiles = s.profiles + original.copy(id = newId(), name = "${original.name} copy"))
        }
    }

    fun setActiveProfile(id: String) {
        persist { s -> s.copy(activeProfileId = id) }
    }

    private fun profileProblem(state: AppState, profile: Profile): String? {
        if (profile.domain.trim().isBlank()) return "dnstt domain is missing"
        val key = profile.publicKey.trim().lowercase().removePrefix("0x")
        if (!key.matches(Regex("[0-9a-f]{64}"))) return "public key must be 64 hex characters"
        if (profile.sshHost.trim().isBlank()) return "SSH host is missing"
        if (profile.sshUser.trim().isBlank()) return "SSH user is missing"
        if (profile.sshPassword.isBlank() && profile.sshPrivateKey.isBlank()) {
            return "SSH password or private key is missing"
        }
        val enabled = state.resolvers.filter { it.enabled }.map { it.id }.toSet()
        val pool = if (profile.resolverIds.isNotEmpty()) {
            profile.resolverIds.filter { it in enabled }
        } else {
            enabled.toList()
        }
        if (pool.isEmpty()) return "no enabled resolver is available"
        return null
    }

    /**
     * First-run "Test profile" step: validates the dnstt/SSH fields and makes
     * sure at least one tunnel exists for the profile.
     */
    fun testProfile(profileId: String): String {
        val snapshot = repo.state.value
        val profile = snapshot.profiles.firstOrNull { it.id == profileId }
            ?: return "Test failed: create a profile first"
        profileProblem(snapshot, profile)?.let { return "Test failed: $it" }
        val hadTunnel = snapshot.clones.any { it.profileId == profileId }
        viewModelScope.launch {
            repo.mutate { s ->
                val active = s.profiles.firstOrNull { it.id == profileId } ?: return@mutate s
                var next = s.copy(activeProfileId = profileId)
                if (next.clones.none { it.profileId == profileId }) {
                    val picks = distributedResolverPicks(resolverPool(next, active), 1)
                    next = next.copy(
                        clones = next.clones + CloneSpec(
                            name = "${active.name} #1",
                            profileId = profileId,
                            resolverIds = picks.first(),
                        ),
                    )
                }
                next
            }
            reconcileNow()
        }
        return if (hadTunnel) {
            "Profile test passed — tunnels are ready"
        } else {
            "Profile test passed — first tunnel added"
        }
    }

    // ---------------------------------------------------------------------
    // clones
    // ---------------------------------------------------------------------

    fun addClones(profileId: String, count: Int) {
        if (count <= 0) return
        persist { s ->
            val profile = s.profiles.firstOrNull { it.id == profileId } ?: return@persist s
            val existing = s.clones.count { it.profileId == profileId }
            val picks = distributedResolverPicks(resolverPool(s, profile), count)
            val fresh = (1..count).map { index ->
                CloneSpec(
                    name = "${profile.name} #${existing + index}",
                    profileId = profileId,
                    resolverIds = picks[index - 1],
                )
            }
            s.copy(
                clones = s.clones + fresh,
                activeProfileId = s.activeProfileId ?: profileId,
            )
        }
    }

    /**
     * Resolvers a new clone may use: the profile's enabled assignment when it
     * has one, otherwise every enabled resolver on the device.
     */
    private fun resolverPool(state: AppState, profile: Profile?): List<String> {
        val enabled = state.resolvers.filter { it.enabled }.map { it.id }.toSet()
        val fromProfile = profile?.resolverIds
            ?.filter { it in enabled }
            ?.distinct()
            .orEmpty()
        return fromProfile.ifEmpty { enabled.toList() }
    }

    /**
     * Assigns one preferred resolver per clone from a shuffled pool, so N
     * clones prefer different resolvers, while keeping the rest of the pool
     * as ordered fallbacks so a slow resolver can be escaped on reconnect.
     */
    private fun distributedResolverPicks(pool: List<String>, count: Int): List<List<String>> {
        if (pool.isEmpty()) return List(count) { emptyList() }
        val shuffled = pool.shuffled()
        return List(count) { index ->
            preferredResolverOrder(pool, shuffled[index % shuffled.size])
        }
    }

    /** Preferred resolver first, then the remaining pool as fallbacks. */
    private fun preferredResolverOrder(pool: List<String>, preferred: String): List<String> =
        listOf(preferred) + pool.filterNot { it == preferred }

    fun addClonesFromActive(count: Int) {
        val active = repo.state.value.activeProfileId
            ?: repo.state.value.profiles.firstOrNull()?.id
        if (active == null) {
            message("Create a profile first")
            return
        }
        addClones(active, count)
    }

    fun updateClone(spec: CloneSpec) {
        persist { s -> s.copy(clones = s.clones.map { if (it.id == spec.id) spec else it }) }
    }

    fun deleteClone(id: String) {
        persist { s -> s.copy(clones = s.clones.filterNot { it.id == id }) }
    }

    /** Clears every clone, or only the ones spawned from [profileId]. */
    fun deleteClonesForProfile(profileId: String?) {
        persist { s ->
            s.copy(
                clones = if (profileId == null) {
                    emptyList()
                } else {
                    s.clones.filterNot { it.profileId == profileId }
                },
            )
        }
    }

    fun duplicateClone(id: String) {
        persist { s ->
            val original = s.clones.firstOrNull { it.id == id } ?: return@persist s
            val used = s.clones.map { it.name }.toSet()
            val copy = original.copy(
                id = newId(),
                name = uniqueCloneName(original.name, used),
            )
            s.copy(clones = s.clones + copy)
        }
    }

    private fun uniqueCloneName(base: String, used: Set<String>): String {
        var candidate = "$base copy"
        var index = 2
        while (candidate in used) {
            candidate = "$base copy $index"
            index++
        }
        return candidate
    }

    /**
     * Reassigns a single clone to another random resolver from its profile's
     * pool (the current one is avoided when an alternative exists). The old
     * resolver stays in the pool as a fallback.
     */
    fun reshuffleCloneResolver(id: String) {
        val snapshot = repo.state.value
        val clone = snapshot.clones.firstOrNull { it.id == id } ?: return
        val profile = snapshot.profiles.firstOrNull { it.id == clone.profileId }
        val pool = resolverPool(snapshot, profile)
        if (pool.isEmpty()) {
            message("No enabled resolvers to assign")
            return
        }
        val current = clone.resolverIds.toSet()
        val pick = pool.filterNot { it in current }.ifEmpty { pool }.random()
        val resolverIds = preferredResolverOrder(pool, pick)
        val pickName = snapshot.resolvers.firstOrNull { it.id == pick }?.let { resolver ->
            resolver.name.ifBlank { resolver.address }
        } ?: pick
        persist { s ->
            s.copy(
                clones = s.clones.map {
                    if (it.id == id) it.copy(resolverIds = resolverIds) else it
                },
            )
        }
        message("Resolver for “${clone.name}” set to $pickName")
    }

    fun setCloneEnabled(id: String, enabled: Boolean) {
        persist { s ->
            s.copy(clones = s.clones.map { if (it.id == id) it.copy(enabled = enabled) else it })
        }
    }

    fun cloneOverridesFor(spec: CloneSpec): CloneOverrides = spec.overrides

    // ---------------------------------------------------------------------
    // resolvers
    // ---------------------------------------------------------------------

    fun saveResolver(entry: ResolverEntry) {
        persist { s ->
            val exists = s.resolvers.any { it.id == entry.id }
            val resolvers = if (exists) {
                s.resolvers.map { if (it.id == entry.id) entry else it }
            } else {
                s.resolvers + entry
            }
            s.copy(resolvers = resolvers)
        }
    }

    fun deleteResolver(id: String) {
        persist { s ->
            s.copy(
                resolvers = s.resolvers.filterNot { it.id == id },
                profiles = s.profiles.map { it.copy(resolverIds = it.resolverIds - id) },
                clones = s.clones.map { it.copy(resolverIds = it.resolverIds - id) },
            )
        }
    }

    fun setResolverEnabled(id: String, enabled: Boolean) {
        persist { s ->
            s.copy(resolvers = s.resolvers.map { if (it.id == id) it.copy(enabled = enabled) else it })
        }
    }

    fun addPresets(entries: List<ResolverEntry>) {
        persist { s ->
            val existing = s.resolvers.map { it.type + "|" + it.address }.toSet()
            val fresh = entries
                .filterNot { (it.type + "|" + it.address) in existing }
                .map { it.copy(id = newId(), preset = true) }
            s.copy(resolvers = s.resolvers + fresh)
        }
    }

    fun availablePresets(): List<ResolverEntry> {
        val existing = repo.state.value.resolvers.map { it.type + "|" + it.address }.toSet()
        return defaultResolvers().filterNot { (it.type + "|" + it.address) in existing }
    }

    // ---------------------------------------------------------------------
    // settings
    // ---------------------------------------------------------------------

    fun updateSettings(block: (AppSettings) -> AppSettings) {
        persist { s -> s.copy(settings = block(s.settings)) }
    }

    fun setTheme(mode: ThemeMode) = updateSettings { it.copy(themeMode = mode.wire) }

    fun setStrategy(strategy: Strategy) = updateSettings { it.copy(strategy = strategy.wire) }

    fun setSplitMode(mode: SplitMode) = updateSettings { it.copy(splitMode = mode.wire) }

    fun setSplitSelection(packages: List<String>, selected: Boolean) {
        updateSettings { settings ->
            when (SplitMode.fromWire(settings.splitMode)) {
                SplitMode.ONLY -> settings.copy(
                    allowedPackages = if (selected) {
                        (settings.allowedPackages + packages).distinct()
                    } else {
                        settings.allowedPackages - packages.toSet()
                    },
                )

                SplitMode.BYPASS -> settings.copy(
                    bypassPackages = if (selected) {
                        (settings.bypassPackages + packages).distinct()
                    } else {
                        settings.bypassPackages - packages.toSet()
                    },
                )

                SplitMode.ALL -> settings
            }
        }
    }

    /** Restores factory defaults while preserving profiles, resolvers and clones. */
    fun restoreDefaults() {
        persist { s -> s.copy(settings = AppSettings()) }
        message("Default settings restored (profiles and resolvers kept)")
    }

    // ---------------------------------------------------------------------
    // logs
    // ---------------------------------------------------------------------

    fun clearLogs() = LogRepository.clear()

    fun setLogsPaused(paused: Boolean) {
        LogRepository.paused = paused
    }

    // ---------------------------------------------------------------------
    // hotshare
    // ---------------------------------------------------------------------

    private fun updateShare(block: (ShareSettings) -> ShareSettings) {
        persist { s -> s.copy(settings = s.settings.copy(share = block(s.settings.share))) }
    }

    fun setHotshareEnabled(enabled: Boolean) {
        val share = repo.state.value.settings.share
        if (enabled && share.authMode == "userpass" && (share.username.isBlank() || share.password.isBlank())) {
            message("Set a Hotshare username and password in Settings first")
            return
        }
        updateShare { it.copy(enabled = enabled) }
    }

    fun applyShareSettings(share: ShareSettings) {
        val normalized = share.copy(
            authMode = if (share.authMode == "userpass") "userpass" else "none",
            username = share.username.trim(),
            password = share.password,
        )
        if (normalized.enabled && normalized.authMode == "userpass" &&
            (normalized.username.isEmpty() || normalized.password.isEmpty())
        ) {
            message("Hotshare username and password are required for auth mode")
            return
        }
        if (normalized.authMode == "userpass" &&
            (normalized.username.toByteArray().size > 255 || normalized.password.toByteArray().size > 255)
        ) {
            message("Hotshare username and password must be 255 bytes or shorter")
            return
        }
        updateShare { normalized }
        viewModelScope.launch { refreshHotshareAddress() }
        message("Hotshare settings applied")
    }

    // ---------------------------------------------------------------------
    // diagnostics
    // ---------------------------------------------------------------------

    fun runPing(target: String) {
        if (_pinging.value) return
        if (EngineHolder.current() == null) {
            message("Connect the VPN before running diagnostics")
            return
        }
        viewModelScope.launch {
            _pinging.value = true
            val report = withContext(Dispatchers.IO) {
                EngineHolder.ping(
                    PingRequest(
                        target = target.trim(),
                        timeoutMs = 8000,
                        includeResolvers = true,
                    ),
                )
            }
            _pingReport.value = report
            _pinging.value = false
            if (report == null) message("Diagnostics unavailable")
        }
    }

    /** Runs a focused reachability probe for one tunnel clone (Home diagnose action). */
    fun runPingClone(cloneId: String) {
        if (_pinging.value) return
        if (EngineHolder.current() == null) {
            message("Connect the VPN before running diagnostics")
            return
        }
        val target = repo.state.value.settings.keepAliveTarget
        viewModelScope.launch {
            _pinging.value = true
            val report = withContext(Dispatchers.IO) {
                EngineHolder.ping(
                    PingRequest(
                        cloneId = cloneId,
                        target = target.trim(),
                        timeoutMs = 8000,
                        includeResolvers = false,
                    ),
                )
            }
            _pingReport.value = report
            _pinging.value = false
            if (report == null) message("Diagnostics unavailable")
        }
    }

    fun reprobeResolvers() {
        if (_resolversProbing.value) return
        if (EngineHolder.current() == null) {
            message("Connect the VPN before probing resolvers")
            return
        }
        viewModelScope.launch {
            _resolversProbing.value = true
            val report = withContext(Dispatchers.IO) {
                EngineHolder.ping(
                    PingRequest(
                        timeoutMs = 6000,
                        includeResolvers = true,
                        resolversOnly = true,
                    ),
                )
            }
            _resolversProbing.value = false
            if (report == null) {
                message("Resolver probe unavailable")
            } else {
                message(report.message.ifBlank { "Resolver health refreshed" })
            }
        }
    }

    fun recoverClone(id: String) {
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) { EngineHolder.recoverClone(id) }
            message(if (ok) "Recovering clone…" else "Clone is not running")
        }
    }

    // ---------------------------------------------------------------------
    // split tunnelling app list
    // ---------------------------------------------------------------------

    fun loadInstalledApps(force: Boolean = false) {
        if (_appsLoading.value) return
        if (_installedApps.value.isNotEmpty() && !force) return
        viewModelScope.launch {
            _appsLoading.value = true
            _installedApps.value = runCatching {
                InstalledApps.load(getApplication())
            }.getOrDefault(emptyList())
            _appsLoading.value = false
        }
    }

    // ---------------------------------------------------------------------
    // profile export / import
    // ---------------------------------------------------------------------

    fun exportProfilesJson(profiles: List<Profile> = repo.state.value.profiles): String =
        repo.exportProfilesJson(profiles)

    fun exportProfilesShareString(profiles: List<Profile> = repo.state.value.profiles): String =
        repo.profileShareString(profiles)

    /**
     * Imports profiles from a profile export (or a legacy full backup) and
     * merges them into the current state: existing profiles are kept as-is and
     * no clone, resolver or setting is removed.
     */
    fun importProfiles(raw: String) {
        viewModelScope.launch {
            repo.decodeProfiles(raw)
                .onSuccess { payload ->
                    if (payload.profiles.isEmpty()) {
                        message("Import failed: the payload contains no profiles")
                        return@onSuccess
                    }
                    var imported = 0
                    repo.mutate { s ->
                        val usedResolverIds = s.resolvers.map { it.id }.toMutableSet()
                        val resolverIdMap = mutableMapOf<String, String>()
                        val resolvers = s.resolvers.toMutableList()
                        payload.resolvers.forEach { incoming ->
                            val existing = resolvers.firstOrNull {
                                it.type == incoming.type && it.address == incoming.address
                            }
                            if (existing != null) {
                                resolverIdMap[incoming.id] = existing.id
                            } else {
                                val freshId = if (incoming.id in usedResolverIds) newId() else incoming.id
                                val copy = incoming.copy(id = freshId)
                                resolvers += copy
                                usedResolverIds += freshId
                                resolverIdMap[incoming.id] = freshId
                            }
                        }

                        val usedProfileIds = s.profiles.map { it.id }.toMutableSet()
                        val usedNames = s.profiles.map { it.name }.toMutableSet()
                        val incomingProfiles = payload.profiles.map { profile ->
                            val mappedResolvers = profile.resolverIds
                                .mapNotNull { resolverIdMap[it] ?: it.takeIf { id -> id in usedResolverIds } }
                                .distinct()
                            val freshId = if (profile.id in usedProfileIds) newId() else profile.id
                            usedProfileIds += freshId
                            val baseName = profile.name.ifBlank {
                                profile.domain.ifBlank { "Imported profile" }
                            }
                            var name = baseName
                            var suffix = 2
                            while (name in usedNames) {
                                name = "$baseName ($suffix)"
                                suffix++
                            }
                            usedNames += name
                            profile.copy(id = freshId, name = name, resolverIds = mappedResolvers)
                        }
                        imported = incomingProfiles.size
                        s.copy(
                            profiles = s.profiles + incomingProfiles,
                            resolvers = resolvers,
                            activeProfileId = s.activeProfileId ?: incomingProfiles.firstOrNull()?.id,
                        )
                    }
                    reconcileNow()
                    message("Imported $imported profile(s); existing profiles were kept")
                }
                .onFailure { message("Import failed: ${it.message}") }
        }
    }
}
