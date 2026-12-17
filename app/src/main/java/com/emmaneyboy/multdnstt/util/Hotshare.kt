package com.emmaneyboy.multdnstt.util

import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Locale

data class HotshareAddress(
    val ip: String,
    val interfaceName: String,
    val hotspot: Boolean = false,
)

/**
 * Finds a usable IPv4 address for LAN/hotspot sharing. Hotspot/tethering
 * interfaces are preferred over regular Wi-Fi, and VPN/tunnel interfaces are
 * excluded so the advertised address is reachable by other devices.
 */
object HotshareNetwork {

    private val excludedPrefixes = listOf(
        "lo", "tun", "ppp", "wg", "rmnet", "ccmni", "pdp", "dummy", "sit", "ip6tnl", "v4-",
    )

    fun detect(): HotshareAddress? {
        val interfaces = runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
        }.getOrDefault(emptyList())

        var best: HotshareAddress? = null
        var bestScore = Int.MIN_VALUE
        for (ni in interfaces) {
            val name = runCatching { ni.name }.getOrNull()?.lowercase(Locale.US) ?: continue
            if (!runCatching { ni.isUp }.getOrDefault(false)) continue
            if (runCatching { ni.isLoopback }.getOrDefault(false)) continue
            if (excludedPrefixes.any { name == it || name.startsWith(it) }) continue

            val addresses = runCatching { ni.inetAddresses.toList() }.getOrDefault(emptyList())
            for (addr in addresses) {
                if (addr !is Inet4Address) continue
                if (addr.isLoopbackAddress || addr.isLinkLocalAddress ||
                    addr.isMulticastAddress || addr.isAnyLocalAddress
                ) {
                    continue
                }
                val ip = addr.hostAddress ?: continue
                if (ip.startsWith("0.") || ip.startsWith("169.254.")) continue
                val hotspot = isHotspotInterface(name)
                val score = interfaceScore(name, ip, hotspot)
                if (score > bestScore) {
                    bestScore = score
                    best = HotshareAddress(ip = ip, interfaceName = ni.name, hotspot = hotspot)
                }
            }
        }
        return best
    }

    private fun isHotspotInterface(name: String): Boolean =
        name.startsWith("ap") ||
            name.contains("softap") ||
            name.startsWith("swlan") ||
            name.startsWith("wlan1") ||
            name.startsWith("wlan2") ||
            name.startsWith("rndis") ||
            name.startsWith("usb") ||
            name.startsWith("bnep")

    private fun interfaceScore(name: String, ip: String, hotspot: Boolean): Int {
        var score = if (hotspot) 100 else 0
        when {
            name.startsWith("ap") || name.contains("softap") -> score += 70
            name.startsWith("rndis") || name.startsWith("usb") || name.startsWith("bnep") -> score += 55
            name.startsWith("wlan") -> score += 60
            name.startsWith("eth") -> score += 50
        }
        if (ip.startsWith("192.168.") || ip.startsWith("10.") || is172Private(ip)) {
            score += 10
        }
        return score
    }

    private fun is172Private(ip: String): Boolean {
        if (!ip.startsWith("172.")) return false
        val second = ip.split('.').getOrNull(1)?.toIntOrNull() ?: return false
        return second in 16..31
    }
}

object HotshareUrl {

    fun build(
        ip: String,
        port: Int,
        authMode: String,
        username: String,
        password: String,
        scheme: String = "socks5",
    ): String {
        val hostPort = if (ip.contains(':')) "[$ip]:$port" else "$ip:$port"
        return if (authMode == "userpass" && username.isNotEmpty() && password.isNotEmpty()) {
            "$scheme://${encodeUserInfo(username)}:${encodeUserInfo(password)}@$hostPort"
        } else {
            "$scheme://$hostPort"
        }
    }

    private fun encodeUserInfo(value: String): String {
        val bytes = value.toByteArray(Charsets.UTF_8)
        val hex = "0123456789ABCDEF"
        val out = StringBuilder(bytes.size * 3)
        for (raw in bytes) {
            val b = raw.toInt() and 0xFF
            val c = b.toChar()
            if (c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' ||
                c == '-' || c == '.' || c == '_' || c == '~'
            ) {
                out.append(c)
            } else {
                out.append('%').append(hex[b ushr 4]).append(hex[b and 0x0F])
            }
        }
        return out.toString()
    }
}
