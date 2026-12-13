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
data class AppSettings(
    /** system | light | dark */
    val themeMode: String = "system",
    /** round_robin | least_conn | latency | failover */
    val strategy: String = "round_robin",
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
    val dns1: String = "8.8.8.8",
    val dns2: String = "8.8.4.4",
    /** dnstt wire compatibility (original dnstt protocol). */
    val dnsCompat: Boolean = true,
    val recordType: String = "txt",
    val maxQnameLen: Int = 0,
    val maxNumLabels: Int = 0,
    val logLevel: String = "info",
    val maxConns: Int = 512,
    val autoReconnect: Boolean = true,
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
    ROUND_ROBIN("round_robin", "Round robin", "Distribute new connections evenly across healthy clones"),
    LEAST_CONN("least_conn", "Lowest load", "Prefer the healthy clone with the fewest active connections"),
    LATENCY("latency", "Latency weighted", "Prefer the clone with the lowest measured keep-alive RTT"),
    FAILOVER("failover", "Failover / priority", "Use the highest priority healthy clone, fail over on demand"),
    ;

    companion object {
        fun fromWire(value: String): Strategy = entries.firstOrNull { it.wire == value } ?: ROUND_ROBIN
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
