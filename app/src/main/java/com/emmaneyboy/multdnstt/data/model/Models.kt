package com.emmaneyboy.multdnstt.data.model

import kotlinx.serialization.Serializable
import java.util.UUID

fun newId(): String = UUID.randomUUID().toString()

/** A reusable dnstt + SSH endpoint definition. */
@Serializable
data class Profile(
    val id: String = newId(),
    val name: String = "",
    val domain: String = "",
    val publicKey: String = "",
    val sshHost: String = "",
    val sshPort: Int = 22,
    val sshUser: String = "root",
    val sshPassword: String = "",
    val sshPrivateKey: String = "",
    val keepAliveTarget: String = "",
    val notes: String = "",
    /** Default resolvers inherited by clones spawned from this profile. */
    val resolverIds: List<String> = emptyList(),
    val createdAt: Long = System.currentTimeMillis(),
)

/** Optional per-clone overrides applied on top of the parent profile. */
@Serializable
data class CloneOverrides(
    val domain: String = "",
    val publicKey: String = "",
    val sshHost: String = "",
    val sshPort: Int = 0,
    val sshUser: String = "",
    val sshPassword: String = "",
    val sshPrivateKey: String = "",
    val keepAliveTarget: String = "",
) {
    fun isEmpty(): Boolean = this == CloneOverrides()
}

/** One running (or disabled) clone instance. */
@Serializable
data class CloneSpec(
    val id: String = newId(),
    val name: String,
    val profileId: String,
    val resolverIds: List<String> = emptyList(),
    val enabled: Boolean = true,
    val priority: Int = 10,
    val weight: Int = 1,
    val overrides: CloneOverrides = CloneOverrides(),
    val createdAt: Long = System.currentTimeMillis(),
)

@Serializable
data class ResolverEntry(
    val id: String = newId(),
    val name: String = "",
    val address: String = "",
    /** udp | dot | doh */
    val type: String = "udp",
    val enabled: Boolean = true,
    val preset: Boolean = false,
)

@Serializable
data class ShareSettings(
    val enabled: Boolean = false,
    /** none | userpass */
    val authMode: String = "none",
    val username: String = "",
    val password: String = "",
    /** Also accept HTTP proxy (CONNECT and absolute-URI HTTP) on the shared port. */
    val httpEnabled: Boolean = true,
)

@Serializable
data class AppSettings(
    /** system | light | dark */
    val themeMode: String = "system",
    /** round_robin | least_conn | weighted_least_conn | latency | failover | adaptive | p2c */
    val strategy: String = "adaptive",
    /** balanced | stable | unstable: how strongly failures influence the adaptive score. */
    val balancerProfile: String = "balanced",
    /**
     * Experimental: adaptive/p2c scoring uses each clone's observed peak throughput and
     * current utilisation, so new connections prefer fast clones with spare headroom.
     */
    val capacityAwareBalancing: Boolean = false,
    val mtu: Int = 1500,
    val socksPort: Int = 10808,
    val udpgwEnabled: Boolean = true,
    val udpgwPort: Int = 7300,
    val stickyUdp: Boolean = true,
    /**
     * Advertise an IPv6 address and a ::/0 route inside the VPN. Only enable
     * this when the dnstt/SSH server has working IPv6 egress; otherwise
     * dual-stack destinations (Google, Play Store) fail before falling back.
     */
    val ipv6Enabled: Boolean = false,
    /**
     * Answer DNS locally inside hev-socks5-tunnel (mapped DNS) and let the
     * server resolve names. Removes the dependency of name resolution on the
     * UDP gateway and never hands AAAA records to apps.
     */
    val mappedDns: Boolean = true,
    val keepAliveSeconds: Int = 10,
    val keepAliveTarget: String = "1.1.1.1:443",
    /** Diagnostic keep-alive probe timeout; a timeout is not a transport failure. */
    val healthCheckTimeoutSec: Int = 15,
    /** Consecutive failed health checks before a degraded clone asks to reconnect. */
    val healthCheckFailuresBeforeReconnect: Int = 5,
    /** Consecutive successful checks needed to restore a degraded clone to healthy. */
    val healthCheckSuccessesToRecover: Int = 2,
    /** Minimum delay between clone reconnect cycles after a session becomes usable. */
    val reconnectCooldownSec: Int = 30,
    /**
     * Keep a degraded clone's active DNS/SSH transport instead of recycling it
     * at the failure threshold. Recent real proxied traffic is always treated
     * as liveness evidence regardless of this flag.
     */
    val preserveDegradedTunnel: Boolean = true,
    /** End-to-end setup budget for a clone connection attempt. */
    val mainConnectionTimeoutSec: Int = 60,
    val dns1: String = "8.8.8.8",
    val dns2: String = "8.8.4.4",
    /** dnstt TLS camouflage for DoH/DoT: "default" (uTLS) or "none" (Go TLS). */
    val utls: String = "default",
    val logLevel: String = "info",
    val maxConns: Int = 512,
    val autoReconnect: Boolean = true,
    /** smux/KCP/socket send buffer, in KiB. */
    val sendBufferKb: Int = 1024,
    /** smux/KCP/socket receive buffer, in KiB. */
    val recvBufferKb: Int = 4096,
    /** Preferred SSH transport cipher: auto | chacha20-poly1305 | aes128-gcm | ... */
    val cipher: String = "auto",
    /**
     * Requests stream compression. The bundled dnstt/SSH transport negotiates
     * "none" only, so this is reserved for compatible servers and currently
     * logged as unsupported instead of silently breaking the tunnel.
     */
    val compression: Boolean = false,
    val tcpNoDelay: Boolean = true,
    /** Consecutive failed reconnect attempts before a 30 s quarantine. 0 = unlimited. */
    val maxReconnect: Int = 5,
    val connectTimeoutSec: Int = 20,
    /** Low-latency KCP profile (fast retransmit) instead of upstream compatibility mode. */
    val kcpNoDelay: Boolean = false,
    /** Quick direct resolver probe on first connect when several resolvers are assigned. */
    val quickResolverProbe: Boolean = true,
    /** Initial idle downstream polling interval, in milliseconds. */
    val dnsPollIntervalMs: Int = 500,
    /** Upper bound for the exponential polling backoff, in milliseconds. */
    val dnsMaxPollIntervalMs: Int = 10000,
    /** Hotshare LAN/hotspot SOCKS5 sharing. Disabled keeps the balancer loopback-only. */
    val share: ShareSettings = ShareSettings(),
    /** all | bypass | only */
    val splitMode: String = "all",
    val bypassPackages: List<String> = emptyList(),
    val allowedPackages: List<String> = emptyList(),
)

@Serializable
data class AppState(
    val schemaVersion: Int = 1,
    val profiles: List<Profile> = emptyList(),
    val resolvers: List<ResolverEntry> = defaultResolvers(),
    val clones: List<CloneSpec> = emptyList(),
    val settings: AppSettings = AppSettings(),
    val activeProfileId: String? = null,
)

/**
 * Profile-only export payload. It intentionally contains no clones, resolvers
 * or settings: sharing a profile must never leak the rest of the device state,
 * and importing it must never replace existing profiles.
 */
@Serializable
data class ProfileExport(
    val app: String = "multdnstt",
    val kind: String = "profile-export",
    val exportVersion: Int = 1,
    val exportedAt: Long = System.currentTimeMillis(),
    val profiles: List<Profile> = emptyList(),
)

/** Legacy full-config payload, still accepted on import for compatibility. */
@Serializable
data class AppBackup(
    val app: String = "multdnstt",
    val backupVersion: Int = 1,
    val exportedAt: Long = System.currentTimeMillis(),
    val state: AppState,
)

fun defaultResolvers(): List<ResolverEntry> = listOf(
    ResolverEntry(
        id = "preset-cloudflare-udp",
        name = "Cloudflare",
        address = "1.1.1.1:53",
        type = "udp",
        preset = true,
    ),
    ResolverEntry(
        id = "preset-google-udp",
        name = "Google",
        address = "8.8.8.8:53",
        type = "udp",
        preset = true,
    ),
    ResolverEntry(
        id = "preset-quad9-udp",
        name = "Quad9",
        address = "9.9.9.9:53",
        type = "udp",
        preset = true,
    ),
    ResolverEntry(
        id = "preset-adguard-udp",
        name = "AdGuard",
        address = "94.140.14.14:53",
        type = "udp",
        preset = true,
    ),
    ResolverEntry(
        id = "preset-glo-1-udp",
        name = "GLO 1",
        address = "10.238.56.108:53",
        type = "udp",
        preset = true,
    ),
    ResolverEntry(
        id = "preset-glo-2-udp",
        name = "GLO 2",
        address = "10.159.83.26:53",
        type = "udp",
        preset = true,
    ),
    ResolverEntry(
        id = "preset-glo-3-udp",
        name = "GLO 3",
        address = "10.159.83.25:53",
        type = "udp",
        preset = true,
    ),
    ResolverEntry(
        id = "preset-glo-4-udp",
        name = "GLO 4",
        address = "10.159.83.82:53",
        type = "udp",
        preset = true,
    ),
    ResolverEntry(
        id = "preset-cloudflare-dot",
        name = "Cloudflare DoT",
        address = "1.1.1.1:853",
        type = "dot",
        preset = true,
    ),
    ResolverEntry(
        id = "preset-cloudflare-doh",
        name = "Cloudflare DoH",
        address = "https://cloudflare-dns.com/dns-query",
        type = "doh",
        preset = true,
    ),
)

enum class Strategy(val wire: String, val label: String, val description: String) {
    ROUND_ROBIN(
        "round_robin",
        "Round robin",
        "Smooth weighted round-robin: connections interleave evenly and follow each clone's weight",
    ),
    LEAST_CONN("least_conn", "Lowest load", "Prefer the healthy clone with the fewest connections in flight"),
    WEIGHTED_LEAST_CONN(
        "weighted_least_conn",
        "Weighted lowest load",
        "Fewest connections relative to clone weight; best when your clones differ in capacity",
    ),
    LATENCY("latency", "Latency weighted", "Prefer the clone with the lowest recent keep-alive RTT"),
    FAILOVER(
        "failover",
        "Failover / priority",
        "Priority tiers: use the best clone in the top tier and spill to the next tier when it is saturated or unhealthy",
    ),
    ADAPTIVE(
        "adaptive",
        "Adaptive (recommended)",
        "Blend latency, active load, recent failures, priority/weight and short-term throughput; the best overall clone wins",
    ),
    P2C(
        "p2c",
        "Power of two (P2C)",
        "Sample two clones at random and use the better one by adaptive score; spreads bursts without herding",
    ),
    ;

    companion object {
        fun fromWire(value: String): Strategy = entries.firstOrNull { it.wire == value } ?: ADAPTIVE
    }
}

/** How strongly failures influence the adaptive score and P2C. */
enum class BalancerProfile(val wire: String, val label: String, val description: String) {
    BALANCED("balanced", "Balanced", "Default failure penalties; a failing clone recovers its share gradually"),
    STABLE("stable", "Stable network", "Lighter, faster-fading failure penalties for networks where blips are harmless"),
    UNSTABLE("unstable", "Unstable network", "Heavier, longer-lasting failure penalties to steer away from flaky clones"),
    ;

    companion object {
        fun fromWire(value: String): BalancerProfile = entries.firstOrNull { it.wire == value } ?: BALANCED
    }
}

/** Named transport presets mapped onto the existing tuning knobs. */
enum class TransportPreset(val wire: String, val label: String, val description: String) {
    BALANCED(
        "balanced",
        "Balanced",
        "Default buffers, compatibility KCP and standard DNS polling",
    ),
    LOW_LATENCY(
        "low_latency",
        "Low latency",
        "Smaller buffers, fast-retransmit KCP, shorter timeout and faster DNS polling",
    ),
    MAX_THROUGHPUT(
        "max_throughput",
        "Max throughput",
        "Larger smux/KCP buffers, fast retransmit, longer setup timeout and relaxed polling cap",
    ),
    ;

    fun applyTo(settings: AppSettings): AppSettings = when (this) {
        BALANCED -> settings.copy(
            sendBufferKb = 1024,
            recvBufferKb = 4096,
            connectTimeoutSec = 20,
            kcpNoDelay = false,
            tcpNoDelay = true,
            dnsPollIntervalMs = 500,
            dnsMaxPollIntervalMs = 10000,
        )

        LOW_LATENCY -> settings.copy(
            sendBufferKb = 512,
            recvBufferKb = 2048,
            connectTimeoutSec = 15,
            kcpNoDelay = true,
            tcpNoDelay = true,
            dnsPollIntervalMs = 200,
            dnsMaxPollIntervalMs = 5000,
        )

        MAX_THROUGHPUT -> settings.copy(
            sendBufferKb = 2048,
            recvBufferKb = 8192,
            connectTimeoutSec = 30,
            kcpNoDelay = true,
            tcpNoDelay = true,
            dnsPollIntervalMs = 350,
            dnsMaxPollIntervalMs = 15000,
        )
    }

    companion object {
        fun detect(settings: AppSettings): TransportPreset? =
            entries.firstOrNull { it.applyTo(settings) == settings }

        fun fromWire(value: String): TransportPreset? = entries.firstOrNull { it.wire == value }
    }
}

/** SSH transport cipher preference. "Auto" lets the server choose. */
enum class SshCipher(val wire: String, val label: String) {
    AUTO("auto", "Auto"),
    CHACHA20_POLY1305("chacha20-poly1305", "ChaCha20-Poly1305"),
    AES128_GCM("aes128-gcm", "AES-128-GCM"),
    AES256_GCM("aes256-gcm", "AES-256-GCM"),
    AES128_CTR("aes128-ctr", "AES-128-CTR"),
    AES192_CTR("aes192-ctr", "AES-192-CTR"),
    AES256_CTR("aes256-ctr", "AES-256-CTR"),
    ;

    companion object {
        fun fromWire(value: String): SshCipher = entries.firstOrNull { it.wire == value } ?: AUTO
    }
}

enum class SplitMode(val wire: String, val label: String) {
    ALL("all", "All apps"),
    BYPASS("bypass", "Bypass selected apps"),
    ONLY("only", "Only selected apps"),
    ;

    companion object {
        fun fromWire(value: String): SplitMode = entries.firstOrNull { it.wire == value } ?: ALL
    }
}

enum class ThemeMode(val wire: String, val label: String) {
    SYSTEM("system", "System"),
    LIGHT("light", "Light"),
    DARK("dark", "Dark"),
    ;

    companion object {
        fun fromWire(value: String): ThemeMode = entries.firstOrNull { it.wire == value } ?: SYSTEM
    }
}
