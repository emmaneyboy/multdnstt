package com.emmaneyboy.multdnstt.util

import java.util.Locale

fun formatBytes(bytes: Long): String {
    if (bytes < 0) return "0 B"
    if (bytes < 1024) return "$bytes B"
    val units = arrayOf("KB", "MB", "GB", "TB")
    var value = bytes.toDouble()
    var unit = -1
    while (value >= 1024 && unit < units.lastIndex) {
        value /= 1024
        unit++
    }
    return String.format(Locale.US, "%.1f %s", value, units[unit])
}

fun formatRate(bytesPerSecond: Double): String {
    if (bytesPerSecond <= 0.0) return "0 B/s"
    return formatBytes(bytesPerSecond.toLong()) + "/s"
}

/** Converts a byte-per-second rate to megabits per second (decimal). */
fun speedMbps(bytesPerSecond: Double): Double =
    if (bytesPerSecond <= 0.0) 0.0 else bytesPerSecond * 8.0 / 1_000_000.0

fun formatMbps(bytesPerSecond: Double): String {
    val mbps = speedMbps(bytesPerSecond)
    if (mbps <= 0.0) return "0 Mbps"
    return if (mbps >= 1.0) {
        String.format(Locale.US, "%.2f Mbps", mbps)
    } else {
        String.format(Locale.US, "%.0f kbps", mbps * 1000.0)
    }
}

fun formatDuration(millis: Long): String {
    if (millis <= 0) return "—"
    val totalSeconds = millis / 1000
    val h = totalSeconds / 3600
    val m = (totalSeconds % 3600) / 60
    val s = totalSeconds % 60
    return when {
        h > 0 -> String.format(Locale.US, "%dh %02dm %02ds", h, m, s)
        m > 0 -> String.format(Locale.US, "%dm %02ds", m, s)
        else -> "${s}s"
    }
}

fun formatRtt(ms: Long): String = if (ms <= 0) "—" else "$ms ms"

fun formatCount(value: Long): String = String.format(Locale.US, "%,d", value)

fun maskSecret(value: String, revealed: Boolean): String {
    if (value.isEmpty()) return "—"
    if (revealed) return value
    return if (value.length <= 8) "••••••••" else value.take(4) + "••••••••" + value.takeLast(2)
}

fun stateLabel(state: String): String = when (state) {
    "healthy" -> "Healthy"
    "degraded" -> "Degraded"
    "reconnecting" -> "Reconnecting"
    "quarantined" -> "Quarantined"
    "connecting" -> "Connecting"
    "disabled" -> "Disabled"
    "stopped" -> "Stopped"
    "unknown" -> "Unknown"
    "unavailable" -> "Unavailable"
    else -> state.replaceFirstChar { it.uppercase() }
}
