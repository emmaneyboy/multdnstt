package com.emmaneyboy.multdnstt.speedtest

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.Socket

internal data class HttpResponseHead(
    val status: Int,
    val headers: Map<String, String>,
) {
    fun header(name: String): String? = headers[name.lowercase()]

    fun isChunked(): Boolean =
        header("transfer-encoding")?.contains("chunked", ignoreCase = true) == true

    fun contentLength(): Long = header("content-length")?.trim()?.toLongOrNull() ?: -1L

    fun wantsClose(): Boolean =
        header("connection")?.contains("close", ignoreCase = true) == true
}

/**
 * Minimal HTTP/1.1 wire client over an already-established socket. Handles
 * fixed-length, chunked and close-delimited bodies. Only payload bytes are
 * exposed by [bodyStream], so chunk framing is never counted as throughput.
 */
internal class HttpWire(private val socket: Socket) {

    private val input = BufferedInputStream(socket.getInputStream(), 16 * 1024)
    private val output = BufferedOutputStream(socket.getOutputStream(), 16 * 1024)

    fun beginRequest(method: String, path: String, headers: List<Pair<String, String>>) {
        val head = buildString {
            append(method).append(' ').append(path).append(" HTTP/1.1\r\n")
            for ((name, value) in headers) {
                append(name).append(": ").append(value).append("\r\n")
            }
            append("\r\n")
        }
        output.write(head.toByteArray(Charsets.US_ASCII))
        output.flush()
    }

    fun write(body: ByteArray, offset: Int, count: Int) {
        output.write(body, offset, count)
        output.flush()
    }

    fun readHead(): HttpResponseHead {
        while (true) {
            val statusLine = readLine() ?: throw IOException("Server closed the connection")
            val parts = statusLine.split(' ', limit = 3)
            val status = parts.getOrNull(1)?.toIntOrNull()
                ?: throw IOException("Malformed HTTP status line")
            val headers = LinkedHashMap<String, String>()
            while (true) {
                val line = readLine() ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    headers[line.substring(0, colon).trim().lowercase()] =
                        line.substring(colon + 1).trim()
                }
            }
            if (status == 100) continue
            return HttpResponseHead(status, headers)
        }
    }

    fun bodyStream(head: HttpResponseHead): InputStream = when {
        head.isChunked() -> ChunkedBodyInputStream(input)
        head.contentLength() >= 0L -> BoundedInputStream(input, head.contentLength())
        head.status == 204 || head.status == 304 -> BoundedInputStream(input, 0L)
        else -> input
    }

    fun drainBody(head: HttpResponseHead) {
        val body = bodyStream(head)
        val buffer = ByteArray(4096)
        while (body.read(buffer) >= 0) {
            // discard
        }
    }

    private fun readLine(): String? {
        val buffer = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) {
                return if (buffer.size() == 0) null else buffer.toString("ISO-8859-1")
            }
            if (b == '\n'.code) {
                val line = buffer.toString("ISO-8859-1")
                return if (line.endsWith("\r")) line.dropLast(1) else line
            }
            buffer.write(b)
            if (buffer.size() > 16 * 1024) throw IOException("HTTP header line too long")
        }
    }
}

private class BoundedInputStream(
    private val input: InputStream,
    private var remaining: Long,
) : InputStream() {
    override fun read(): Int {
        if (remaining <= 0L) return -1
        val value = input.read()
        if (value >= 0) remaining--
        return value
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (remaining <= 0L) return -1
        if (len == 0) return 0
        val want = minOf(len.toLong(), remaining).toInt()
        val n = input.read(b, off, want)
        if (n > 0) remaining -= n
        return n
    }
}

private class ChunkedBodyInputStream(private val input: InputStream) : InputStream() {
    private var remaining = 0L
    private var eof = false
    private var needCrlf = false

    override fun read(): Int {
        val single = ByteArray(1)
        val n = read(single, 0, 1)
        return if (n <= 0) -1 else single[0].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (eof) return -1
        if (len == 0) return 0
        if (remaining == 0L) {
            if (needCrlf) {
                val crlf = readChunkLine() ?: throw IOException("Truncated chunked response")
                if (crlf.isNotEmpty()) throw IOException("Malformed chunk terminator")
                needCrlf = false
            }
            if (!readChunkHeader()) {
                eof = true
                return -1
            }
        }
        val want = minOf(len.toLong(), remaining).toInt()
        val n = input.read(b, off, want)
        if (n < 0) throw IOException("Truncated chunked response")
        remaining -= n
        if (remaining == 0L) needCrlf = true
        return n
    }

    private fun readChunkHeader(): Boolean {
        val line = readChunkLine() ?: throw IOException("Truncated chunked response")
        val size = line.substringBefore(';').trim().toLongOrNull(16)
            ?: throw IOException("Malformed chunk size")
        if (size == 0L) {
            // Consume optional trailers until the terminating blank line.
            while (true) {
                val trailer = readChunkLine() ?: break
                if (trailer.isEmpty()) break
            }
            return false
        }
        remaining = size
        return true
    }

    private fun readChunkLine(): String? {
        val buffer = ByteArrayOutputStream()
        while (true) {
            val c = input.read()
            if (c < 0) {
                return if (buffer.size() == 0) null else buffer.toString("ISO-8859-1")
            }
            if (c == '\n'.code) {
                val line = buffer.toString("ISO-8859-1")
                return if (line.endsWith("\r")) line.dropLast(1) else line
            }
            buffer.write(c)
            if (buffer.size() > 8 * 1024) throw IOException("Chunk header too long")
        }
    }
}
