package com.emmaneyboy.multdnstt.data

import com.emmaneyboy.multdnstt.engine.LogLine
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Bounded, in-memory log sink shared by the Go core (drained on every
 * telemetry tick), the VpnService and the UI. Never grows beyond [MAX_LINES].
 */
object LogRepository {

    const val MAX_LINES = 1500

    private val lock = Any()
    private val buffer = ArrayDeque<LogLine>()
    private val _lines = MutableStateFlow<List<LogLine>>(emptyList())
    val lines: StateFlow<List<LogLine>> = _lines.asStateFlow()

    @Volatile
    var paused: Boolean = false
    fun append(entries: List<LogLine>) {
        if (entries.isEmpty()) return
        synchronized(lock) {
            if (paused) return
            entries.forEach { entry ->
                if (buffer.size >= MAX_LINES) buffer.removeFirst()
                buffer.addLast(entry)
            }
            _lines.value = buffer.toList()
        }
    }

    fun local(level: String, scope: String, message: String) {
        append(
            listOf(
                LogLine(
                    t = System.currentTimeMillis(),
                    level = level,
                    scope = scope,
                    msg = message,
                ),
            ),
        )
    }

    fun clear() {
        synchronized(lock) {
            buffer.clear()
            _lines.value = emptyList()
        }
    }

    fun filtered(minLevel: String, query: String = ""): List<LogLine> {
        val rank = levelRank(minLevel)
        val needle = query.trim()
        return _lines.value.filter { line ->
            levelRank(line.level) >= rank && line.matches(needle)
        }
    }

    fun exportText(minLevel: String = "debug", query: String = ""): String {
        val rank = levelRank(minLevel)
        val needle = query.trim()
        val formatter = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US)
        return _lines.value
            .filter { line -> levelRank(line.level) >= rank && line.matches(needle) }
            .joinToString(separator = "\n") { line ->
                "${formatter.format(java.util.Date(line.t))} ${line.level.uppercase()} [${line.scope}] ${line.msg}"
            }
    }

    private fun LogLine.matches(query: String): Boolean {
        if (query.isEmpty()) return true
        return msg.contains(query, ignoreCase = true) ||
            scope.contains(query, ignoreCase = true) ||
            level.contains(query, ignoreCase = true)
    }

    fun levelRank(level: String): Int = when (level.lowercase()) {
        "debug" -> 0
        "info" -> 1
        "warn", "warning" -> 2
        "error" -> 3
        else -> 1
    }
}
