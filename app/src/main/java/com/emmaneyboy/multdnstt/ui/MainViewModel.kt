package com.emmaneyboy.multdnstt.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.emmaneyboy.multdnstt.data.LogRepository
import com.emmaneyboy.multdnstt.data.model.AppSettings
import com.emmaneyboy.multdnstt.data.model.AppState
import com.emmaneyboy.multdnstt.data.model.CloneOverrides
import com.emmaneyboy.multdnstt.data.model.CloneSpec
import com.emmaneyboy.multdnstt.data.model.CompositeProfile
import com.emmaneyboy.multdnstt.data.model.Profile
import com.emmaneyboy.multdnstt.data.model.ResolverEntry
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
import com.emmaneyboy.multdnstt.util.InstalledApp
import com.emmaneyboy.multdnstt.util.InstalledApps
import com.emmaneyboy.multdnstt.vpn.TelemetryManager
import com.emmaneyboy.multdnstt.vpn.VpnController
import com.emmaneyboy.multdnstt.vpn.VpnLaunch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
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

    private val _installedApps = MutableStateFlow<List<InstalledApp>>(emptyList())
    val installedApps: StateFlow<List<InstalledApp>> = _installedApps.asStateFlow()

    private val _appsLoading = MutableStateFlow(false)
    val appsLoading: StateFlow<Boolean> = _appsLoading.asStateFlow()

    init {
        viewModelScope.launch { repo.ensureLoaded() }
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
            logLevel = snapshot.settings.logLevel,
            dns1 = snapshot.settings.dns1.trim(),
            dns2 = snapshot.settings.dns2.trim(),
            ipv6Enabled = snapshot.settings.ipv6Enabled,
            mappedDns = snapshot.settings.mappedDns,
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

    // ---------------------------------------------------------------------
    // clones
    // ---------------------------------------------------------------------

    fun addClones(profileId: String, count: Int) {
        if (count <= 0) return
        persist { s ->
            val profile = s.profiles.firstOrNull { it.id == profileId } ?: return@persist s
            val existing = s.clones.count { it.profileId == profileId }
            val fresh = (1..count).map { index ->
                CloneSpec(
                    name = "${profile.name} #${existing + index}",
                    profileId = profileId,
                    resolverIds = profile.resolverIds,
                )
            }
            s.copy(
                clones = s.clones + fresh,
                activeProfileId = s.activeProfileId ?: profileId,
            )
        }
    }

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
    // merged / composite profiles
    // ---------------------------------------------------------------------

    fun saveComposite(composite: CompositeProfile) {
        persist { s ->
            val profileById = s.profiles.associateBy { it.id }
            val mergedName = composite.name.ifBlank { "Merged" }
            val previous = s.clones.filter { it.compositeId == composite.id }.associateBy { it.name }
            val generated = composite.members.flatMap { member ->
                val profile = profileById[member.profileId]
                if (profile == null) {
                    emptyList<CloneSpec>()
                } else {
                    (1..member.count.coerceAtLeast(0)).map { index ->
                        val base = member.namePrefix.ifBlank { profile.name }
                        val generatedName = "$mergedName · $base #$index"
                        val existing = previous[generatedName]
                        CloneSpec(
                            id = existing?.id ?: newId(),
                            name = generatedName,
                            profileId = profile.id,
                            compositeId = composite.id,
                            resolverIds = member.resolverIds.ifEmpty {
                                composite.resolverIds.ifEmpty { profile.resolverIds }
                            },
                            enabled = existing?.enabled ?: true,
                            priority = existing?.priority ?: 10,
                            weight = existing?.weight ?: 1,
                            overrides = member.overrides,
                        )
                    }
                }
            }
            s.copy(
                composites = s.composites.filterNot { it.id == composite.id } + composite,
                clones = s.clones.filterNot { it.compositeId == composite.id } + generated,
                activeCompositeId = composite.id,
            )
        }
    }

    fun deleteComposite(id: String) {
        persist { s ->
            s.copy(
                composites = s.composites.filterNot { it.id == id },
                clones = s.clones.filterNot { it.compositeId == id },
                activeCompositeId = if (s.activeCompositeId == id) null else s.activeCompositeId,
            )
        }
    }

    fun applyComposite(id: String) {
        val composite = repo.state.value.composites.firstOrNull { it.id == id } ?: return
        saveComposite(composite)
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
    // backup / restore
    // ---------------------------------------------------------------------

    fun exportJson(): String = repo.prettyBackup()

    fun exportShareString(): String = repo.shareString()

    fun importBackup(raw: String) {
        viewModelScope.launch {
            repo.decodeBackup(raw)
                .onSuccess { imported ->
                    val sanitized = imported.copy(
                        resolvers = imported.resolvers.ifEmpty { defaultResolvers() },
                        settings = imported.settings.copy(
                            splitMode = imported.settings.splitMode
                                .takeIf { it in setOf("all", "bypass", "only") } ?: "all",
                        ),
                    )
                    val profileIds = sanitized.profiles.map { it.id }.toSet()
                    if (profileIds.size != sanitized.profiles.size) {
                        message("Import failed: duplicate profile ids")
                        return@onSuccess
                    }
                    if (sanitized.clones.map { it.id }.toSet().size != sanitized.clones.size) {
                        message("Import failed: duplicate clone ids")
                        return@onSuccess
                    }
                    if (sanitized.resolvers.map { it.id }.toSet().size != sanitized.resolvers.size) {
                        message("Import failed: duplicate resolver ids")
                        return@onSuccess
                    }
                    val orphan = sanitized.clones.firstOrNull { it.profileId !in profileIds }
                    if (orphan != null) {
                        message("Import failed: clone “${orphan.name}” references a missing profile")
                        return@onSuccess
                    }
                    repo.replaceState(sanitized)
                    reconcileNow()
                    message(
                        "Imported ${sanitized.profiles.size} profile(s) and ${sanitized.clones.size} clone(s)",
                    )
                }
                .onFailure { message("Import failed: ${it.message}") }
        }
    }
}
