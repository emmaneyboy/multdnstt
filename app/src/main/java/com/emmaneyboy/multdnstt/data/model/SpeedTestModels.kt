package com.emmaneyboy.multdnstt.data.model

import kotlinx.serialization.Serializable

enum class SpeedTestMode(val wire: String, val label: String) {
    TUNNEL("tunnel", "Through tunnel"),
    DIRECT("direct", "Direct"),
    ;

    companion object {
        fun fromWire(value: String): SpeedTestMode =
            entries.firstOrNull { it.wire == value } ?: TUNNEL
    }
}

@Serializable
data class SpeedTestPreferences(
    val mode: String = SpeedTestMode.TUNNEL.wire,
    val streams: Int = 4,
    val durationSec: Int = 10,
)

@Serializable
data class SpeedTestResult(
    val id: String = newId(),
    val timestamp: Long = System.currentTimeMillis(),
    val mode: String = SpeedTestMode.TUNNEL.wire,
    val provider: String = "cloudflare",
    val pingMinMs: Double = 0.0,
    val pingAvgMs: Double = 0.0,
    val jitterMs: Double = 0.0,
    /** Bytes per second, matching the telemetry units used elsewhere in the app. */
    val downloadBps: Double = 0.0,
    val uploadBps: Double = 0.0,
    val bytesDown: Long = 0,
    val bytesUp: Long = 0,
    val durationMs: Long = 0,
    val streams: Int = 4,
    val strategy: String = "",
    val cloneCount: Int = 0,
    val network: String = "",
    val partial: Boolean = false,
    val error: String = "",
)

@Serializable
data class SpeedTestHistory(
    val preferences: SpeedTestPreferences = SpeedTestPreferences(),
    val results: List<SpeedTestResult> = emptyList(),
) {
    companion object {
        const val MAX_RESULTS = 100
    }
}
