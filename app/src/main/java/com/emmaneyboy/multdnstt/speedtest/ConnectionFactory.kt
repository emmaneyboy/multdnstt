package com.emmaneyboy.multdnstt.speedtest

import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Collections
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Tracks sockets opened for one speedtest phase so that a deadline or a
 * coroutine cancellation can unblock pending reads/writes by closing them.
 */
class SocketTracker {
    private val sockets = Collections.synchronizedSet(HashSet<Socket>())

    @Volatile
    var isClosed: Boolean = false
        private set

    fun track(socket: Socket): Boolean {
        sockets.add(socket)
        if (isClosed) {
            runCatching { socket.close() }
            sockets.remove(socket)
            return false
        }
        return true
    }

    fun release(socket: Socket) {
        sockets.remove(socket)
        runCatching { socket.close() }
    }

    fun closeAll() {
        isClosed = true
        val snapshot = synchronized(sockets) { sockets.toList() }
        snapshot.forEach { runCatching { it.close() } }
        sockets.clear()
    }
}

interface ConnectionFactory {
    /**
     * Opens a TLS connection to [host]:[port] with HTTPS hostname verification.
     * Every socket created must be registered with [tracker] before blocking.
     */
    @Throws(IOException::class)
    fun openTls(host: String, port: Int, timeoutMs: Int, tracker: SocketTracker): Socket
}

internal object Tls {
    fun wrap(raw: Socket, host: String, port: Int): SSLSocket {
        val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val ssl = factory.createSocket(raw, host, port, true) as SSLSocket
        val params = ssl.sslParameters
        params.endpointIdentificationAlgorithm = "HTTPS"
        ssl.sslParameters = params
        ssl.startHandshake()
        return ssl
    }
}

/** Direct connection from the app (which is excluded from the VPN). */
class DirectConnectionFactory : ConnectionFactory {
    override fun openTls(host: String, port: Int, timeoutMs: Int, tracker: SocketTracker): Socket {
        val raw = Socket()
        if (!tracker.track(raw)) throw IOException("Speed test cancelled")
        try {
            raw.tcpNoDelay = true
            raw.soTimeout = timeoutMs
            raw.connect(InetSocketAddress(host, port), timeoutMs)
            return Tls.wrap(raw, host, port)
        } catch (t: Exception) {
            tracker.release(raw)
            throw if (t is IOException) t else IOException("Direct connect to $host failed: ${t.message}", t)
        }
    }
}

/**
 * Connection through the active VPN's SOCKS5 path. In local mode this is the
 * engine's loopback listener used by hev-socks5-tunnel; in link mode it is the
 * remote Hotshare SOCKS5 proxy with optional RFC 1929 authentication. The
 * target is sent as DOMAINNAME (ATYP 3) so the VPN exit resolves DNS instead of
 * the device, and the connection is protected from the TUN because the app
 * package is excluded from the VPN.
 */
class Socks5ConnectionFactory(
    private val proxyHost: String,
    private val proxyPort: Int,
    private val username: String = "",
    private val password: String = "",
) : ConnectionFactory {

    private val hasAuth: Boolean get() = username.isNotEmpty() || password.isNotEmpty()

    override fun openTls(host: String, port: Int, timeoutMs: Int, tracker: SocketTracker): Socket {
        val raw = Socket()
        if (!tracker.track(raw)) throw IOException("Speed test cancelled")
        try {
            raw.tcpNoDelay = true
            raw.soTimeout = timeoutMs
            raw.connect(InetSocketAddress(proxyHost, proxyPort), timeoutMs)
            negotiate(raw, host, port)
            return Tls.wrap(raw, host, port)
        } catch (t: Exception) {
            tracker.release(raw)
            throw if (t is IOException) t else IOException("SOCKS5 connect to $host failed: ${t.message}", t)
        }
    }

    private fun negotiate(socket: Socket, host: String, port: Int) {
        val out: OutputStream = socket.getOutputStream()
        val input = DataInputStream(socket.getInputStream())

        val methods = if (hasAuth) byteArrayOf(0x05, 0x02, 0x00, 0x02) else byteArrayOf(0x05, 0x01, 0x00)
        out.write(methods)
        out.flush()
        val greeting = ByteArray(2)
        input.readFully(greeting)
        if (greeting[0].toInt() != 0x05) {
            throw IOException("SOCKS5 proxy returned version ${greeting[0]}")
        }
        when (val method = greeting[1].toInt() and 0xFF) {
            0x00 -> Unit
            0x02 -> authenticate(out, input)
            0xFF -> throw IOException("SOCKS5 proxy rejected the offered authentication methods")
            else -> throw IOException("SOCKS5 proxy selected unsupported authentication method $method")
        }

        val hostBytes = host.toByteArray(Charsets.US_ASCII)
        if (hostBytes.isEmpty() || hostBytes.size > 255) {
            throw IOException("Invalid SOCKS5 target host")
        }
        val request = ByteArray(5 + hostBytes.size + 2)
        request[0] = 0x05
        request[1] = 0x01 // CONNECT
        request[2] = 0x00
        request[3] = 0x03 // DOMAINNAME
        request[4] = hostBytes.size.toByte()
        System.arraycopy(hostBytes, 0, request, 5, hostBytes.size)
        request[5 + hostBytes.size] = ((port shr 8) and 0xFF).toByte()
        request[6 + hostBytes.size] = (port and 0xFF).toByte()
        out.write(request)
        out.flush()

        val reply = ByteArray(4)
        input.readFully(reply)
        if (reply[0].toInt() != 0x05) {
            throw IOException("SOCKS5 proxy returned a malformed reply")
        }
        val status = reply[1].toInt() and 0xFF
        if (status != 0x00) {
            throw IOException("SOCKS5 CONNECT failed: ${socksError(status)}")
        }
        when (reply[3].toInt() and 0xFF) {
            0x01 -> skip(input, 4 + 2)
            0x03 -> {
                val length = input.readUnsignedByte()
                skip(input, length + 2)
            }
            0x04 -> skip(input, 16 + 2)
            else -> throw IOException("SOCKS5 proxy returned an unknown address type")
        }
    }

    private fun authenticate(out: OutputStream, input: DataInputStream) {
        if (!hasAuth) throw IOException("SOCKS5 proxy requires authentication")
        val user = username.toByteArray(Charsets.UTF_8)
        val pass = password.toByteArray(Charsets.UTF_8)
        if (user.size > 255 || pass.size > 255) {
            throw IOException("SOCKS5 credentials must be 255 bytes or shorter")
        }
        out.write(byteArrayOf(0x01, user.size.toByte(), pass.size.toByte()))
        out.write(user)
        out.write(pass)
        out.flush()
        val reply = ByteArray(2)
        input.readFully(reply)
        if (reply[0].toInt() != 0x01) {
            throw IOException("SOCKS5 proxy returned a malformed authentication reply")
        }
        if (reply[1].toInt() != 0x00) {
            throw IOException("SOCKS5 authentication failed (status ${reply[1].toInt() and 0xFF})")
        }
    }

    private fun skip(input: DataInputStream, count: Int) {
        val buffer = ByteArray(count)
        input.readFully(buffer)
    }

    private fun socksError(status: Int): String = when (status) {
        1 -> "general failure"
        2 -> "connection not allowed"
        3 -> "network unreachable"
        4 -> "host unreachable"
        5 -> "connection refused"
        6 -> "TTL expired"
        7 -> "command not supported"
        8 -> "address type not supported"
        else -> "status $status"
    }
}
