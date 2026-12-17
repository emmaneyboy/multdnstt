package com.emmaneyboy.multdnstt.util

import java.net.URLDecoder

/** A remote SOCKS5 endpoint parsed from a shared `socks5://` link. */
data class RemoteProxy(
    val host: String,
    val port: Int,
    val username: String = "",
    val password: String = "",
) {
    val hasAuth: Boolean get() = username.isNotEmpty() || password.isNotEmpty()
}

/**
 * Parses links produced by Hotshare, e.g.
 * `socks5://user:p%40ss@192.168.43.1:10808` or `socks5://192.168.43.1:10808`.
 *
 * Only SOCKS5 is accepted: hev-socks5-tunnel speaks SOCKS5 (TCP + UDP) and
 * that is what gives full-VPN coverage. `http://` links are rejected with a
 * clear message because an HTTP proxy cannot carry UDP.
 */
object ProxyLink {

    sealed interface Result {
        data class Ok(val proxy: RemoteProxy) : Result
        data class Error(val message: String) : Result
    }

    fun parse(raw: String): Result {
        val text = raw.trim()
        if (text.isEmpty()) return Result.Error("Paste a socks5:// link first")

        val schemeEnd = text.indexOf("://")
        if (schemeEnd <= 0) return Result.Error("Link must look like socks5://host:port")
        val scheme = text.substring(0, schemeEnd).lowercase()
        if (scheme == "http" || scheme == "https") {
            return Result.Error("HTTP links can't carry UDP. Ask the sharing device for its socks5:// link")
        }
        if (scheme !in setOf("socks5", "socks5h", "socks")) {
            return Result.Error("Unsupported link type \"$scheme\" - use socks5://")
        }

        var rest = text.substring(schemeEnd + 3)
        // Drop any path, query or fragment.
        rest.indexOfAny(charArrayOf('/', '?', '#')).takeIf { it >= 0 }?.let { rest = rest.substring(0, it) }
        if (rest.isEmpty()) return Result.Error("Link has no host")

        var user = ""
        var pass = ""
        val at = rest.lastIndexOf('@')
        if (at >= 0) {
            val cred = rest.substring(0, at)
            rest = rest.substring(at + 1)
            val colon = cred.indexOf(':')
            user = decode(if (colon >= 0) cred.substring(0, colon) else cred)
            pass = decode(if (colon >= 0) cred.substring(colon + 1) else "")
            if (user.toByteArray().size > 255 || pass.toByteArray().size > 255) {
                return Result.Error("Username and password must be 255 bytes or shorter")
            }
        }

        val host: String
        val portText: String?
        if (rest.startsWith("[")) {
            val close = rest.indexOf(']')
            if (close < 0) return Result.Error("Malformed IPv6 address")
            host = rest.substring(1, close)
            portText = rest.substring(close + 1).removePrefix(":").ifEmpty { null }
        } else {
            val colon = rest.lastIndexOf(':')
            if (colon >= 0) {
                host = rest.substring(0, colon)
                portText = rest.substring(colon + 1)
            } else {
                host = rest
                portText = null
            }
        }
        if (host.isBlank()) return Result.Error("Link has no host")
        val port = (portText ?: "1080").toIntOrNull()
        if (port == null || port !in 1..65535) return Result.Error("Invalid port in link")
        if (host.any { it.isWhitespace() || it == '\'' || it == '"' || it == '\n' }) {
            return Result.Error("Invalid host in link")
        }
        return Result.Ok(RemoteProxy(host, port, user, pass))
    }

    private fun decode(value: String): String =
        runCatching { URLDecoder.decode(value.replace("+", "%2B"), "UTF-8") }.getOrDefault(value)
}
