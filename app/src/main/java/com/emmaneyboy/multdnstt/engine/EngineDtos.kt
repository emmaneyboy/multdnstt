package com.emmaneyboy.multdnstt.engine

import kotlinx.serialization.Serializable

/**
 * JSON DTOs mirroring the Go core wire format. Field names intentionally match
 * the Go `json` tags exactly.
 */

@Serializable
data class EngineResolver(
    val id: String,
    val name: String,
    val address: String,
    val type: String,
)

@Serializable
data class EngineClone(
    val id: String,
    val name: String,
    val profileId: String,
    val enabled: Boolean,
    val priority: Int,
    val weight: Int,
    val domain: String,
    val publicKey: String,
    val sshHost: String,
    val sshPort: Int,
    val sshUser: String,
    val sshPassword: String,
    val sshPrivateKey: String,
    val resolvers: List<EngineResolver>,
    val keepAliveTarget: String,
)

@Serializable
data class EngineShareAuth(
    val mode: String = "none",
    val username: String = "",
    val password: String = "",
)

@Serializable
data class EngineShare(
    val enabled: Boolean = false,
    val bind: String = "0.0.0.0",
    val socksPort: Int = 10808,
    val httpEnabled: Boolean = true,
    val auth: EngineShareAuth = EngineShareAuth(),
)

@Serializable
data class EngineConfig(
    val strategy: String = "adaptive",
    val balancerProfile: String = "balanced",
    val capacityAwareBalancing: Boolean = false,
    val socksHost: String = "127.0.0.1",
    val socksPort: Int = 10808,
    val hevSocksPort: Int = 10809,
    val share: EngineShare = EngineShare(),
    val udpgwEnabled: Boolean = true,
    val udpgwPort: Int = 7300,
    val udpgwRemote: String = "127.0.0.1:7300",
    val stickyUdp: Boolean = true,
    val mappedDns: Boolean = false,
    val mappedDnsNetwork: String = "100.64.0.0/10",
    val mappedDnsAddress: String = "198.18.0.2",
    val keepAliveSeconds: Int = 10,
    val keepAliveTarget: String = "1.1.1.1:443",
    val healthCheckTimeoutSec: Int = 15,
    val healthCheckFailuresBeforeReconnect: Int = 5,
    val healthCheckSuccessesToRecover: Int = 2,
    val reconnectCooldownSec: Int = 30,
    val preserveDegradedTunnel: Boolean = true,
    val mainConnectionTimeoutSec: Int = 60,
    val utls: String = "default",
    val maxConns: Int = 512,
    val connectTimeoutSec: Int = 20,
    val autoReconnect: Boolean = true,
    val logLevel: String = "info",
    val sendBufferKb: Int = 1024,
    val recvBufferKb: Int = 4096,
    val cipher: String = "auto",
    val compression: Boolean = false,
    val tcpNoDelay: Boolean = true,
    val maxReconnect: Int = 5,
    val kcpNoDelay: Boolean = false,
    val quickProbeOnConnect: Boolean = true,
    val dnsPollIntervalMs: Int = 500,
    val dnsMaxPollIntervalMs: Int = 10000,
    val clones: List<EngineClone> = emptyList(),
)

@Serializable
data class CloneSnapshot(
    val id: String = "",
    val name: String = "",
    val profileId: String = "",
    val domain: String = "",
    val state: String = "stopped",
    val enabled: Boolean = false,
    val priority: Int = 0,
    val weight: Int = 1,
    val resolver: String = "",
    val latencyMs: Long = 0,
    val txBytes: Long = 0,
    val rxBytes: Long = 0,
    val txBps: Double = 0.0,
    val rxBps: Double = 0.0,
    val activeConns: Long = 0,
    val totalConns: Long = 0,
    val failures: Int = 0,
    val failureStreak: Int = 0,
    val softFailures: Int = 0,
    val score: Long = 0,
    val resolverState: String = "",
    val resolverScore: Long = 0,
    val udpgwHealth: String = "unknown",
    val udpgwLastError: String = "",
    val udpgwVerifiedAtMs: Long = 0,
    val lastError: String = "",
    val uptimeMs: Long = 0,
) {
    val totalBytes: Long get() = txBytes + rxBytes
}

@Serializable
data class ResolverSnapshot(
    val id: String = "",
    val name: String = "",
    val address: String = "",
    val type: String = "",
    val state: String = "unknown",
    val rttMs: Long = 0,
    val score: Long = 0,
    val successRate: Double = 0.0,
    val successes: Long = 0,
    val failures: Long = 0,
    val timeouts: Long = 0,
    val softFailures: Long = 0,
    val consecutiveFailures: Int = 0,
    val probes: Long = 0,
    val activeClones: Int = 0,
    val preferredClones: Int = 0,
    val lastError: String = "",
    val lastProbeMs: Long = 0,
)

@Serializable
data class UdpGwSnapshot(
    val enabled: Boolean = false,
    val health: String = "unavailable",
    val pinnedHealthy: Boolean = false,
    val pinnedCloneId: String = "",
    val pinnedCloneName: String = "",
    val datagrams: Long = 0,
    val failovers: Long = 0,
    val activeSessions: Int = 0,
    val localAddr: String = "",
    val lastError: String = "",
    val verifiedClones: Int = 0,
    val candidateClones: Int = 0,
    val clones: List<UdpGwCloneSnapshot> = emptyList(),
)

@Serializable
data class UdpGwCloneSnapshot(
    val id: String = "",
    val name: String = "",
    val health: String = "unknown",
    val lastError: String = "",
    val verifiedAtMs: Long = 0,
)

@Serializable
data class ShareSnapshot(
    val enabled: Boolean = false,
    val active: Boolean = false,
    val bind: String = "0.0.0.0",
    val address: String = "",
    val port: Int = 10808,
    val httpEnabled: Boolean = true,
    val authMode: String = "none",
    val lastError: String = "",
)

@Serializable
data class BalancerSkip(
    val name: String = "",
    val reason: String = "",
)

/** The balancer's most recent routing decision, for diagnostics. */
@Serializable
data class BalancerSnapshot(
    val strategy: String = "",
    val profile: String = "",
    val healthy: Int = 0,
    val degraded: Int = 0,
    val candidates: Int = 0,
    val picked: String = "",
    val reason: String = "",
    val pickedAtMs: Long = 0,
    val skipped: List<BalancerSkip> = emptyList(),
)

@Serializable
data class EngineSnapshot(
    val running: Boolean = false,
    val version: String = "",
    val startedAtMs: Long = 0,
    val strategy: String = "",
    val socksAddr: String = "",
    val healthy: Int = 0,
    val active: Int = 0,
    val total: Int = 0,
    val totalTxBytes: Long = 0,
    val totalRxBytes: Long = 0,
    val txBps: Double = 0.0,
    val rxBps: Double = 0.0,
    val activeConns: Long = 0,
    val totalConns: Long = 0,
    val mappedDnsMetadataMisses: Long = 0,
    val mappedDnsLastError: String = "",
    val udpgw: UdpGwSnapshot = UdpGwSnapshot(),
    val share: ShareSnapshot = ShareSnapshot(),
    val resolvers: List<ResolverSnapshot> = emptyList(),
    val clones: List<CloneSnapshot> = emptyList(),
    val balancer: BalancerSnapshot = BalancerSnapshot(),
) {
    val totalBytes: Long get() = totalTxBytes + totalRxBytes
}

@Serializable
data class ReconcileReport(
    val running: Boolean = false,
    val started: Int = 0,
    val restarted: Int = 0,
    val kept: Int = 0,
    val removed: Int = 0,
    val socksRebound: Boolean = false,
    val message: String = "",
)

@Serializable
data class LogLine(
    val t: Long = System.currentTimeMillis(),
    val level: String = "info",
    val scope: String = "app",
    val msg: String = "",
)

@Serializable
data class PingRequest(
    val cloneId: String = "",
    val target: String = "",
    val timeoutMs: Int = 8000,
    val includeResolvers: Boolean = true,
    val resolversOnly: Boolean = false,
)

@Serializable
data class PingTarget(
    val ok: Boolean = false,
    val rttMs: Long = 0,
    val error: String = "",
)

@Serializable
data class PingClone(
    val id: String = "",
    val name: String = "",
    val state: String = "",
    val ok: Boolean = false,
    val rttMs: Long = 0,
    val error: String = "",
    val target: String = "",
    val uptimeMs: Long = 0,
    val resolver: String = "",
    val failureStreak: Int = 0,
    val softFailures: Int = 0,
    val score: Long = 0,
    val lastError: String = "",
)

@Serializable
data class PingResolver(
    val id: String = "",
    val name: String = "",
    val address: String = "",
    val type: String = "",
    val ok: Boolean = false,
    val rttMs: Long = 0,
    val error: String = "",
    val state: String = "",
    val score: Long = 0,
    val successRate: Double = 0.0,
    val successes: Long = 0,
    val failures: Long = 0,
    val timeouts: Long = 0,
    val softFailures: Long = 0,
    val consecutiveFailures: Int = 0,
    val lastProbeMs: Long = 0,
    val lastError: String = "",
)

@Serializable
data class PingReport(
    val target: String = "",
    val overall: PingTarget = PingTarget(),
    val clones: List<PingClone> = emptyList(),
    val resolvers: List<PingResolver> = emptyList(),
    val startedAt: Long = 0,
    val durationMs: Long = 0,
    val message: String = "",
)

/** Combined UI telemetry: engine counters plus TUN interface counters. */
data class Telemetry(
    val engine: EngineSnapshot = EngineSnapshot(),
    val tunTxBytes: Long = 0,
    val tunRxBytes: Long = 0,
    val tunTxBps: Double = 0.0,
    val tunRxBps: Double = 0.0,
    val tunPacketsTx: Long = 0,
    val tunPacketsRx: Long = 0,
    val tunRunning: Boolean = false,
    val updatedAt: Long = 0,
) {
    val tunTotalBytes: Long get() = tunTxBytes + tunRxBytes
    val tunTotalBps: Double get() = tunTxBps + tunRxBps
}
