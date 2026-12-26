package com.emmaneyboy.multdnstt.engine

import com.emmaneyboy.multdnstt.data.model.AppState
import com.emmaneyboy.multdnstt.data.model.CloneSpec
import com.emmaneyboy.multdnstt.data.model.Profile
import com.emmaneyboy.multdnstt.data.model.ResolverEntry
import com.emmaneyboy.multdnstt.data.model.SshCipher
import kotlinx.serialization.json.Json
import com.emmaneyboy.multdnstt.vpn.MultDnsttVpnService

/**
 * Turns the persisted UI state into the exact JSON document consumed by the Go
 * engine. Overrides are applied here so the Go side never needs to know about
 * profiles or the resolver list.
 */
object EngineConfigFactory {

    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    data class ResolvedClone(
        val spec: CloneSpec,
        val profile: Profile?,
        val name: String,
        val domain: String,
        val publicKey: String,
        val sshHost: String,
        val sshPort: Int,
        val sshUser: String,
        val sshPassword: String,
        val sshPrivateKey: String,
        val keepAliveTarget: String,
        val resolvers: List<ResolverEntry>,
    ) {
        val problem: String?
            get() = when {
                profile == null -> "Parent profile was deleted"
                domain.isBlank() -> "Missing dnstt domain"
                publicKey.isBlank() -> "Missing dnstt public key"
                resolvers.isEmpty() -> "No enabled resolvers assigned"
                else -> null
            }
    }

    fun resolve(state: AppState): List<ResolvedClone> = state.clones.map { spec ->
        val profile = state.profiles.firstOrNull { it.id == spec.profileId }
        val o = spec.overrides
        val resolverIds = when {
            spec.resolverIds.isNotEmpty() -> spec.resolverIds
            !profile?.resolverIds.isNullOrEmpty() -> profile.resolverIds
            else -> state.resolvers.filter { it.enabled }.map { it.id }
        }
        val resolvers = resolverIds
            .distinct()
            .mapNotNull { id -> state.resolvers.firstOrNull { it.id == id && it.enabled } }
        ResolvedClone(
            spec = spec,
            profile = profile,
            name = spec.name.ifBlank { profile?.name ?: "clone" },
            domain = o.domain.ifBlank { profile?.domain.orEmpty() }.trim(),
            publicKey = o.publicKey.ifBlank { profile?.publicKey.orEmpty() }.trim(),
            sshHost = o.sshHost.ifBlank { profile?.sshHost.orEmpty() }.trim(),
            sshPort = o.sshPort.takeIf { it > 0 } ?: profile?.sshPort ?: 22,
            sshUser = o.sshUser.ifBlank { profile?.sshUser.orEmpty() }.ifBlank { "root" },
            sshPassword = o.sshPassword.ifBlank { profile?.sshPassword.orEmpty() },
            sshPrivateKey = o.sshPrivateKey.ifBlank { profile?.sshPrivateKey.orEmpty() },
            keepAliveTarget = o.keepAliveTarget.ifBlank { profile?.keepAliveTarget.orEmpty() },
            resolvers = resolvers,
        )
    }

    /** Loopback-only SOCKS port used by hev-socks5-tunnel, separate from Hotshare. */
    fun hevSocksPort(socksPort: Int): Int {
        val port = socksPort.coerceIn(1024, 65535)
        return if (port < 65535) port + 1 else port - 1
    }

    fun build(state: AppState, requireClones: Boolean = true): Result<String> {
        val resolved = resolve(state)
        if (requireClones && resolved.isEmpty()) {
            return Result.failure(
                IllegalStateException("Add a profile, then spawn at least one clone before connecting."),
            )
        }
        val s = state.settings
        val socksPort = s.socksPort.coerceIn(1024, 65535)
        val shareAuthMode = if (s.share.authMode == "userpass") "userpass" else "none"
        val config = EngineConfig(
            strategy = s.strategy,
            balancerProfile = s.balancerProfile,
            capacityAwareBalancing = s.capacityAwareBalancing,
            socksPort = socksPort,
            hevSocksPort = hevSocksPort(socksPort),
            share = EngineShare(
                enabled = s.share.enabled,
                bind = "0.0.0.0",
                socksPort = socksPort,
                httpEnabled = s.share.httpEnabled,
                auth = EngineShareAuth(
                    mode = shareAuthMode,
                    username = if (shareAuthMode == "userpass") s.share.username.trim() else "",
                    password = if (shareAuthMode == "userpass") s.share.password else "",
                ),
            ),
            udpgwEnabled = s.udpgwEnabled,
            udpgwPort = s.udpgwPort.coerceIn(1024, 65535),
            stickyUdp = s.stickyUdp,
            mappedDns = s.mappedDns,
            mappedDnsNetwork = MultDnsttVpnService.MAPDNS_CIDR,
            mappedDnsAddress = MultDnsttVpnService.MAPDNS_ADDRESS,
            keepAliveSeconds = s.keepAliveSeconds.coerceIn(10, 300),
            keepAliveTarget = s.keepAliveTarget.ifBlank { "1.1.1.1:443" },
            healthCheckTimeoutSec = s.healthCheckTimeoutSec.coerceIn(3, 120),
            healthCheckFailuresBeforeReconnect = s.healthCheckFailuresBeforeReconnect.coerceIn(2, 20),
            healthCheckSuccessesToRecover = s.healthCheckSuccessesToRecover.coerceIn(1, 10),
            reconnectCooldownSec = s.reconnectCooldownSec.coerceIn(5, 600),
            preserveDegradedTunnel = s.preserveDegradedTunnel,
            mainConnectionTimeoutSec = s.mainConnectionTimeoutSec.coerceIn(10, 600),
            utls = s.utls.ifBlank { "default" },
            maxConns = s.maxConns.coerceIn(16, 4096),
            connectTimeoutSec = s.connectTimeoutSec.coerceIn(5, 300),
            autoReconnect = s.autoReconnect,
            logLevel = s.logLevel,
            sendBufferKb = s.sendBufferKb.coerceIn(32, 8192),
            recvBufferKb = s.recvBufferKb.coerceIn(32, 8192),
            cipher = SshCipher.fromWire(s.cipher).wire,
            compression = s.compression,
            tcpNoDelay = s.tcpNoDelay,
            maxReconnect = s.maxReconnect.coerceIn(0, 1000),
            kcpNoDelay = s.kcpNoDelay,
            quickProbeOnConnect = s.quickResolverProbe,
            dnsPollIntervalMs = s.dnsPollIntervalMs.coerceIn(100, 5000),
            dnsMaxPollIntervalMs = s.dnsMaxPollIntervalMs.coerceIn(1000, 60000),
            clones = resolved.map { r ->
                EngineClone(
                    id = r.spec.id,
                    name = r.name,
                    profileId = r.spec.profileId,
                    enabled = r.spec.enabled,
                    priority = r.spec.priority,
                    weight = r.spec.weight,
                    domain = r.domain,
                    publicKey = r.publicKey.lowercase().removePrefix("0x"),
                    sshHost = r.sshHost,
                    sshPort = r.sshPort,
                    sshUser = r.sshUser,
                    sshPassword = r.sshPassword,
                    sshPrivateKey = r.sshPrivateKey,
                    resolvers = r.resolvers.map { res ->
                        EngineResolver(
                            id = res.id,
                            name = res.name.ifBlank { res.address },
                            address = res.address,
                            type = res.type,
                        )
                    },
                    keepAliveTarget = r.keepAliveTarget,
                )
            },
        )
        return Result.success(
            json.encodeToString(EngineConfig.serializer(), config),
        )
    }

    fun problemSummary(state: AppState): List<String> = resolve(state)
        .mapNotNull { r -> r.problem?.let { "${r.name}: $it" } }
}
