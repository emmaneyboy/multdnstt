package com.emmaneyboy.multdnstt.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import com.emmaneyboy.multdnstt.util.formatRate
import com.emmaneyboy.multdnstt.vpn.TelemetryManager
import com.emmaneyboy.multdnstt.vpn.TrafficSample

private val CHART_HEIGHT = 128.dp

/**
 * Home traffic card with a fixed structure so the layout never shifts:
 * header (title, window, reset) -> legend with live values -> chart -> totals.
 */
@Composable
fun TrafficCard(
    samples: List<TrafficSample>,
    downloadBps: Double,
    uploadBps: Double,
    totalsText: String,
    onReset: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val seconds = if (samples.size >= 2) (samples.last().at - samples.first().at) / 1000 else 0L
    SectionCard(
        title = "Network traffic",
        subtitle = if (seconds >= 2) "Live · last $seconds s" else "Live",
        modifier = modifier,
        action = { TextButton(onClick = onReset) { Text("Reset") } },
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            LegendValue("Download", formatRate(downloadBps), scheme.primary, Modifier.weight(1f))
            LegendValue("Upload", formatRate(uploadBps), scheme.tertiary, Modifier.weight(1f))
        }
        TrafficChart(
            samples = samples,
            modifier = Modifier
                .fillMaxWidth()
                .height(CHART_HEIGHT),
        )
        Text(
            totalsText,
            style = MaterialTheme.typography.labelMedium,
            color = scheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun LegendValue(label: String, value: String, color: Color, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Box(
                Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(color),
            )
            Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Text(value, style = MaterialTheme.typography.titleMedium, maxLines = 1)
    }
}

/** Download (filled) and upload lines over a fixed-size scrolling window with an auto-scaled axis. */
@Composable
fun TrafficChart(samples: List<TrafficSample>, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    val download = scheme.primary
    val upload = scheme.tertiary
    val grid = scheme.outlineVariant
    val peak = samples.maxOfOrNull { maxOf(it.rxBps, it.txBps) } ?: 0.0
    val axisMax = niceAxisMax(peak)

    Box(modifier) {
        Canvas(Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val hairline = 1.dp.toPx()
            for (i in 0..2) {
                val y = h * i / 2f
                drawLine(grid, Offset(0f, y), Offset(w, y), strokeWidth = hairline)
            }
            if (samples.size >= 2) {
                val step = w / (TelemetryManager.HISTORY_MAX - 1)
                val first = TelemetryManager.HISTORY_MAX - samples.size
                fun px(i: Int) = (first + i) * step
                fun py(v: Double) = h - (v / axisMax).toFloat().coerceIn(0f, 1f) * h

                val rx = Path()
                val tx = Path()
                val fill = Path()
                samples.forEachIndexed { i, s ->
                    val x = px(i)
                    if (i == 0) {
                        rx.moveTo(x, py(s.rxBps))
                        tx.moveTo(x, py(s.txBps))
                        fill.moveTo(x, h)
                        fill.lineTo(x, py(s.rxBps))
                    } else {
                        rx.lineTo(x, py(s.rxBps))
                        tx.lineTo(x, py(s.txBps))
                        fill.lineTo(x, py(s.rxBps))
                    }
                }
                fill.lineTo(px(samples.lastIndex), h)
                fill.close()

                val stroke = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
                drawPath(fill, download.copy(alpha = 0.16f))
                drawPath(rx, download, style = stroke)
                drawPath(tx, upload, style = stroke)
            }
        }
        Text(
            formatRate(axisMax),
            style = MaterialTheme.typography.labelSmall,
            color = scheme.onSurfaceVariant,
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(start = 4.dp, top = 2.dp),
        )
        if (samples.size < 2) {
            Text(
                "Waiting for traffic…",
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
                modifier = Modifier.align(Alignment.Center),
            )
        }
    }
}

/** Rounds the busiest sample up to 1/2/5 x 10^n of its unit, never below 16 KB/s, so the axis stays calm. */
private fun niceAxisMax(peak: Double): Double {
    val floor = 16.0 * 1024
    if (peak <= floor) return floor
    var unit = 1.0
    while (peak / unit >= 1000.0 && unit < 1024.0 * 1024 * 1024) unit *= 1024.0
    val value = peak / unit
    val step = listOf(1.0, 2.0, 5.0, 10.0, 20.0, 50.0, 100.0, 200.0, 500.0, 1000.0).first { it >= value }
    return step * unit
}
