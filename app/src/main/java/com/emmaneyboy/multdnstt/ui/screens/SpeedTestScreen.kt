package com.emmaneyboy.multdnstt.ui.screens

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.emmaneyboy.multdnstt.data.model.SpeedTestMode
import com.emmaneyboy.multdnstt.data.model.SpeedTestResult
import com.emmaneyboy.multdnstt.speedtest.SpeedPhase
import com.emmaneyboy.multdnstt.speedtest.SpeedTestSample
import com.emmaneyboy.multdnstt.ui.MainViewModel
import com.emmaneyboy.multdnstt.ui.components.ChoiceChips
import com.emmaneyboy.multdnstt.ui.components.KeyValueRow
import com.emmaneyboy.multdnstt.ui.components.SectionCard
import com.emmaneyboy.multdnstt.ui.components.SpeedTestGauge
import com.emmaneyboy.multdnstt.ui.components.StatTile
import com.emmaneyboy.multdnstt.util.formatBytes
import com.emmaneyboy.multdnstt.util.formatMbps
import com.emmaneyboy.multdnstt.util.formatRtt
import com.emmaneyboy.multdnstt.util.speedMbps
import com.emmaneyboy.multdnstt.vpn.VpnState
import java.text.DateFormat
import java.util.Date
import java.util.Locale

@Composable
fun SpeedTestScreen(vm: MainViewModel) {
    val state by vm.speedTestState.collectAsStateWithLifecycle()
    val history by vm.speedTestHistory.collectAsStateWithLifecycle()
    val vpnState by vm.vpnState.collectAsStateWithLifecycle()
    val context = LocalContext.current

    val prefs = history.preferences
    val mode = SpeedTestMode.fromWire(prefs.mode)
    val live = state.live
    val result = state.result
    val running = state.running
    val tunnelReady = vpnState is VpnState.Connected
    val results = history.results

    val accent = when (live.phase) {
        SpeedPhase.PING -> MaterialTheme.colorScheme.secondary
        SpeedPhase.UPLOAD -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.primary
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            SectionCard(
                title = "Speed test",
                subtitle = "Runs on this device against Cloudflare to measure your actual connection",
            ) {
                Text(
                    "Test path",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                ChoiceChips(
                    options = SpeedTestMode.entries.map { it.wire to it.label },
                    selected = mode.wire,
                    onSelect = { value -> vm.setSpeedTestMode(SpeedTestMode.fromWire(value)) },
                )
                Text(
                    when {
                        mode == SpeedTestMode.TUNNEL && tunnelReady ->
                            "Running on this device through the active VPN tunnel, so results " +
                                "reflect your actual VPN connection (not the exit server's own speed)."
                        mode == SpeedTestMode.TUNNEL ->
                            "VPN is not connected. Connect the VPN first or switch to Direct."
                        else ->
                            "Running on this device without the VPN, as a baseline for comparison."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    SpeedTestGauge(
                        progress = when {
                            running -> live.phaseProgress
                            result != null -> 1f
                            else -> 0f
                        },
                        valueText = gaugeValue(running, live, result),
                        unitText = if (running && live.phase == SpeedPhase.PING) "ms" else "Mbps",
                        phaseLabel = when {
                            running -> live.phase.label
                            result != null -> "Result"
                            else -> "Ready"
                        },
                        accent = accent,
                    )
                }

                if (running) {
                    LinearProgressIndicator(
                        progress = { live.phaseProgress.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                Button(
                    onClick = {
                        if (running) vm.cancelSpeedTest() else vm.startSpeedTest(mode)
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 52.dp),
                ) {
                    Icon(
                        if (running) Icons.Filled.Stop else Icons.Filled.PlayArrow,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(if (running) "Cancel" else "Start test")
                }

                if (state.error.isNotBlank()) {
                    Text(
                        state.error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                } else if (running) {
                    Text(
                        livePhaseHint(live.phase),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                if (running && live.samples.size >= 2) {
                    SpeedTestLiveChart(samples = live.samples, accent = accent)
                }

                if (!running) {
                    Text(
                        "Test settings",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    ChoiceChips(
                        options = listOf(1, 2, 4, 6, 8).map { "$it" to "$it streams" },
                        selected = prefs.streams.toString(),
                        onSelect = { value -> value.toIntOrNull()?.let { vm.setSpeedTestStreams(it) } },
                    )
                    ChoiceChips(
                        options = listOf(5, 10, 15, 20).map { "$it" to "${it}s" },
                        selected = prefs.durationSec.toString(),
                        onSelect = { value -> value.toIntOrNull()?.let { vm.setSpeedTestDuration(it) } },
                    )
                }
            }
        }

        val completed = result
        if (completed != null) {
            item(key = "result") {
                ResultCard(completed)
            }
        }

        item(key = "history-header") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    "History",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f),
                )
                if (results.isNotEmpty()) {
                    TextButton(onClick = { vm.clearSpeedTestHistory() }) {
                        Icon(Icons.Filled.Delete, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Clear")
                    }
                }
            }
        }

        if (results.isEmpty()) {
            item(key = "history-empty") {
                SectionCard {
                    Text(
                        "No speed tests yet.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        } else {
            items(results.take(30), key = { it.id }) { entry ->
                HistoryCard(
                    result = entry,
                    previous = previousSameMode(results, entry),
                    onShare = { shareResult(context, entry) },
                )
            }
        }

        item(key = "bottom-spacer") {
            Spacer(Modifier.height(24.dp))
        }
    }
}

private fun gaugeValue(running: Boolean, live: com.emmaneyboy.multdnstt.speedtest.SpeedTestLive, result: SpeedTestResult?): String {
    return when {
        running && live.phase == SpeedPhase.PING -> {
            if (live.pingAvgMs > 0.0) String.format(Locale.US, "%.0f", live.pingAvgMs) else "..."
        }
        running -> String.format(Locale.US, "%.2f", speedMbps(live.liveBps))
        result != null -> {
            val bps = if (result.downloadBps > 0.0) result.downloadBps else result.uploadBps
            String.format(Locale.US, "%.2f", speedMbps(bps))
        }
        else -> "0.00"
    }
}

private fun livePhaseHint(phase: SpeedPhase): String = when (phase) {
    SpeedPhase.PING -> "Measuring round-trip latency and jitter."
    SpeedPhase.DOWNLOAD -> "Measuring download throughput. Warmup samples are excluded."
    SpeedPhase.UPLOAD -> "Measuring upload throughput."
    else -> ""
}

@Composable
private fun ResultCard(result: SpeedTestResult) {
    val mode = SpeedTestMode.fromWire(result.mode)
    val provider = result.provider.replaceFirstChar { it.uppercase() }
    val subtitle = buildString {
        append(mode.label).append(" \u2022 ").append(provider)
        if (result.durationMs > 0) {
            append(" \u2022 ")
            append(String.format(Locale.US, "%.1fs", result.durationMs / 1000.0))
        }
    }
    SectionCard(title = "Last result", subtitle = subtitle) {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            StatTile(
                "Download",
                formatMbps(result.downloadBps),
                Modifier.weight(1f),
            )
            StatTile(
                "Upload",
                formatMbps(result.uploadBps),
                Modifier.weight(1f),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            StatTile(
                "Ping",
                formatRtt(result.pingAvgMs.toLong()),
                Modifier.weight(1f),
                secondary = if (result.pingMinMs > 0.0) {
                    "min ${String.format(Locale.US, "%.0f ms", result.pingMinMs)}"
                } else {
                    null
                },
            )
            StatTile(
                "Jitter",
                if (result.jitterMs > 0.0) String.format(Locale.US, "%.1f ms", result.jitterMs) else "-",
                Modifier.weight(1f),
            )
        }
        if (result.partial && result.error.isNotBlank()) {
            Text(
                result.error,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }
        KeyValueRow("Streams", result.streams.toString())
        if (result.strategy.isNotBlank()) KeyValueRow("Strategy", result.strategy)
        if (result.cloneCount > 0) KeyValueRow("Clones", result.cloneCount.toString())
        if (result.network.isNotBlank()) KeyValueRow("Network", result.network)
        if (result.bytesDown > 0L || result.bytesUp > 0L) {
            KeyValueRow(
                "Data used",
                "${formatBytes(result.bytesDown)} down / ${formatBytes(result.bytesUp)} up",
            )
        }
    }
}

@Composable
private fun HistoryCard(
    result: SpeedTestResult,
    previous: SpeedTestResult?,
    onShare: () -> Unit,
) {
    val mode = SpeedTestMode.fromWire(result.mode)
    SectionCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    "${formatTimestamp(result.timestamp)} \u2022 ${mode.label}",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Text(
                    "\u2193 ${formatMbps(result.downloadBps)}   \u2191 ${formatMbps(result.uploadBps)}   ping ${formatRtt(result.pingAvgMs.toLong())}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                val delta = deltaText(result, previous)
                if (delta != null) {
                    Text(
                        delta,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (result.partial) {
                    Text(
                        if (result.error.isBlank()) "Partial result" else "Partial: ${result.error}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            TextButton(onClick = onShare) {
                Icon(
                    Icons.Filled.Share,
                    contentDescription = "Share result",
                    modifier = Modifier.size(18.dp),
                )
            }
        }
    }
}

private fun previousSameMode(results: List<SpeedTestResult>, entry: SpeedTestResult): SpeedTestResult? {
    val index = results.indexOfFirst { it.id == entry.id }
    if (index < 0) return null
    return results.drop(index + 1).firstOrNull { it.mode == entry.mode }
}

private fun deltaText(current: SpeedTestResult, previous: SpeedTestResult?): String? {
    if (previous == null || previous.downloadBps <= 0.0 || current.downloadBps <= 0.0) return null
    val pct = (current.downloadBps - previous.downloadBps) / previous.downloadBps * 100.0
    return String.format(Locale.US, "Download %+.1f%% vs previous run", pct)
}

private fun formatTimestamp(timestamp: Long): String {
    val format = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
    return format.format(Date(timestamp))
}

private fun shareResult(context: Context, result: SpeedTestResult) {
    val mode = SpeedTestMode.fromWire(result.mode)
    val text = buildString {
        appendLine("Multdnstt speed test (${mode.label})")
        appendLine("Download: ${formatMbps(result.downloadBps)}")
        appendLine("Upload: ${formatMbps(result.uploadBps)}")
        appendLine(
            "Ping: ${formatRtt(result.pingAvgMs.toLong())} " +
                "(jitter ${String.format(Locale.US, "%.1f ms", result.jitterMs)})",
        )
        if (result.strategy.isNotBlank()) appendLine("Strategy: ${result.strategy}")
        if (result.network.isNotBlank()) appendLine("Network: ${result.network}")
        if (result.partial && result.error.isNotBlank()) append("Note: ${result.error}")
    }.trim()
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, text)
    }
    context.startActivity(Intent.createChooser(intent, "Share speed test result"))
}

@Composable
private fun SpeedTestLiveChart(
    samples: List<SpeedTestSample>,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    val grid = MaterialTheme.colorScheme.outlineVariant
    val peak = samples.maxOfOrNull { it.bps } ?: 0.0
    val scaleMax = maxOf(peak * 1.15, 1024.0)
    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(modifier = Modifier.fillMaxWidth()) {
            Text(
                "Live throughput",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            Text(
                "Peak ${formatMbps(peak)}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Canvas(modifier = Modifier.fillMaxWidth().height(110.dp)) {
            val w = size.width
            val h = size.height
            for (i in 0..3) {
                val y = h * i / 3f
                drawLine(grid, Offset(0f, y), Offset(w, y), strokeWidth = 1.dp.toPx())
            }
            if (samples.size < 2) return@Canvas
            val maxElapsed = samples.last().elapsedMs.coerceAtLeast(1L).toDouble()
            val path = Path()
            samples.forEachIndexed { index, sample ->
                val x = (sample.elapsedMs / maxElapsed).toFloat() * w
                val y = h - (sample.bps / scaleMax).toFloat().coerceIn(0f, 1f) * h
                if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            drawPath(
                path,
                accent,
                style = Stroke(width = 2.dp.toPx(), join = StrokeJoin.Round),
            )
        }
    }
}
