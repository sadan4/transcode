package zip.sadan.transcode.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import zip.sadan.transcode.probe.ProbeStream
import zip.sadan.transcode.review.AudioLevels
import zip.sadan.transcode.review.AudioRegion
import zip.sadan.transcode.review.AudioTimeline
import zip.sadan.transcode.review.TrackComparison
import zip.sadan.transcode.review.TrackLevels
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor

// Categorical slots 1 and 2 (dark mode) of the validated reference palette; status critical for
// flagged regions.
private val ORIGINAL = Color(0xFF338CED)
private val OUTPUT = Color(0xFFE76624)
private val FLAGGED = Color(0xFFDC3C3D)
private val WARNING = Color(0xFFFFB300)

private const val TOP_DB = 0f
private const val BOTTOM_DB = -60f
private val GRID_DB = listOf(0f, -20f, -40f, -60f)
private const val MAX_LISTED = 40
private const val OFFSET_NOTE_DB = 1.0

private val CHART_HEIGHT = 96.dp
private val GUTTER = 40.dp

/**
 * RMS level over time of every audio track, original and output overlaid, with the stretches
 * [zip.sadan.transcode.review.AudioCompare] flagged shaded and listed below.
 */
@Composable
fun AudioTimeline(
    timeline: AudioTimeline,
    modifier: Modifier = Modifier,
) {
    val tracks = timeline.comparison.tracks
    val srcAudio = timeline.source.streams.filter { it.codecType == "audio" }
    val outAudio = timeline.output.streams.filter { it.codecType == "audio" }
    val totalSec =
        tracks
            .maxOfOrNull { maxOf(it.source?.durationSec ?: 0.0, it.output?.durationSec ?: 0.0) }
            ?.takeIf { it > 0 } ?: AudioLevels.WINDOW_SEC
    Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Audio level (RMS)", style = MaterialTheme.typography.titleSmall)
            LegendItem(ORIGINAL, "Original")
            LegendItem(OUTPUT, "Output")
            LegendItem(FLAGGED.copy(alpha = 0.35f), "Differs")
        }
        if (tracks.isEmpty()) {
            Text("No audio tracks", style = MaterialTheme.typography.bodySmall)
            return@Column
        }
        tracks.forEach { t ->
            TrackChart(t, trackLabel(t.track, srcAudio.getOrNull(t.track), outAudio.getOrNull(t.track)), totalSec)
        }
        val regions = timeline.comparison.regions
        if (regions.isEmpty()) {
            Text("Audio levels match", style = MaterialTheme.typography.bodySmall)
        }
        regions.take(MAX_LISTED).forEach {
            Text("⚠ ${regionText(it)}", color = WARNING, style = MaterialTheme.typography.bodyMedium)
        }
        if (regions.size > MAX_LISTED) {
            Text("… and ${regions.size - MAX_LISTED} more", color = WARNING, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun LegendItem(
    color: Color,
    label: String,
) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(Modifier.size(10.dp).background(color, RoundedCornerShape(2.dp)))
        Text(label, style = MaterialTheme.typography.bodySmall)
    }
}

private fun regionText(r: AudioRegion): String = "a:${r.track} ${formatDuration(r.startSec)}–${formatDuration(r.endSec)} ${r.message}"

private fun trackLabel(
    track: Int,
    src: ProbeStream?,
    out: ProbeStream?,
): String {
    fun describe(s: ProbeStream?) =
        s?.let { listOfNotNull(it.codecName, it.channelLayout ?: it.channels?.let { c -> "${c}ch" }).joinToString(" ") } ?: "none"
    val lang = (src ?: out)?.language?.let { " $it" } ?: ""
    return "a:$track$lang  ${describe(src)} → ${describe(out)}"
}

private fun db(v: Double) = if (v <= AudioLevels.FLOOR_DB) "silent" else String.format(Locale.ROOT, "%.1f dB", v)

@Composable
private fun TrackChart(
    t: TrackComparison,
    label: String,
    totalSec: Double,
) {
    var hoverX by remember(t) { mutableStateOf<Float?>(null) }
    var plotWidth by remember(t) { mutableFloatStateOf(0f) }
    val gutterPx = with(LocalDensity.current) { GUTTER.toPx() }
    val measurer = rememberTextMeasurer()
    val textColor = MaterialTheme.colorScheme.onSurfaceVariant
    val gridColor = MaterialTheme.colorScheme.outlineVariant
    val axisStyle = MaterialTheme.typography.labelSmall.copy(color = textColor)

    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, style = MaterialTheme.typography.bodySmall)
            val hover = hoverX
            val readout =
                if (hover != null && plotWidth > 0) {
                    val sec = ((hover - gutterPx) / plotWidth * totalSec).coerceIn(0.0, totalSec)
                    val i = floor(sec / AudioLevels.WINDOW_SEC).toInt()
                    "${formatDuration(sec)}  original ${level(t.source, i)} · output ${level(t.output, i)}"
                } else if (abs(t.offsetDb) >= OFFSET_NOTE_DB) {
                    String.format(Locale.ROOT, "output %+.1f dB overall", t.offsetDb)
                } else {
                    ""
                }
            Text(readout, style = MaterialTheme.typography.bodySmall, color = textColor)
        }
        Canvas(
            Modifier
                .fillMaxWidth()
                .height(CHART_HEIGHT)
                .onSizeChanged { plotWidth = it.width - gutterPx }
                .pointerInput(t) {
                    awaitPointerEventScope {
                        while (true) {
                            val e = awaitPointerEvent()
                            hoverX =
                                when (e.type) {
                                    PointerEventType.Exit -> {
                                        null
                                    }

                                    else -> {
                                        e.changes
                                            .firstOrNull()
                                            ?.position
                                            ?.x
                                    }
                                }
                        }
                    }
                },
        ) {
            val gutter = gutterPx
            val w = size.width - gutter
            val h = size.height

            fun y(dbValue: Float) = ((TOP_DB - dbValue.coerceIn(BOTTOM_DB, TOP_DB)) / (TOP_DB - BOTTOM_DB)) * h

            fun x(sec: Double) = gutter + (sec / totalSec * w).toFloat()

            GRID_DB.forEach { g ->
                val gy = y(g)
                drawLine(gridColor, Offset(gutter, gy), Offset(size.width, gy), 1f)
                val text = measurer.measure("${g.toInt()}", axisStyle)
                drawText(
                    text,
                    topLeft =
                        Offset(
                            gutter - text.size.width - 6f,
                            (gy - text.size.height / 2f).coerceIn(0f, h - text.size.height),
                        ),
                )
            }
            t.regions.forEach { r ->
                val x0 = x(r.startSec)
                val x1 = maxOf(x(r.endSec), x0 + 2f)
                drawRect(FLAGGED.copy(alpha = 0.22f), Offset(x0, 0f), Size(x1 - x0, h))
            }
            t.source?.let { drawLevels(it, ORIGINAL, gutter, w, totalSec, ::y) }
            t.output?.let { drawLevels(it, OUTPUT, gutter, w, totalSec, ::y) }
            hoverX?.takeIf { it >= gutter }?.let { hx ->
                drawLine(textColor, Offset(hx, 0f), Offset(hx, h), 1f)
            }
        }
        TimeAxis(totalSec, axisStyle)
    }
}

private fun level(
    levels: TrackLevels?,
    i: Int,
): String = levels?.rms?.getOrNull(i)?.let { db(it.toDouble()) } ?: "—"

/**
 * One pixel column per bucket of windows: a faint min–max band (so a short dropout still shows on a
 * long file) and a line through the mean.
 */
private fun DrawScope.drawLevels(
    levels: TrackLevels,
    color: Color,
    gutter: Float,
    width: Float,
    totalSec: Double,
    y: (Float) -> Float,
) {
    if (levels.size == 0 || width <= 0) return
    val columns = width.toInt().coerceAtLeast(1)
    val secPerColumn = totalSec / columns
    val band = color.copy(alpha = 0.3f)
    val path = Path()
    var started = false
    for (c in 0 until columns) {
        val from = floor(c * secPerColumn / AudioLevels.WINDOW_SEC).toInt()
        if (from >= levels.size) break
        val to = maxOf(from + 1, floor((c + 1) * secPerColumn / AudioLevels.WINDOW_SEC).toInt()).coerceAtMost(levels.size)
        var lo = Float.MAX_VALUE
        var hi = -Float.MAX_VALUE
        var sum = 0.0
        for (i in from until to) {
            val v = levels.rms[i]
            lo = minOf(lo, v)
            hi = maxOf(hi, v)
            sum += v
        }
        val px = gutter + c + 0.5f
        if (to - from > 1) drawLine(band, Offset(px, y(hi)), Offset(px, y(lo)), 1f)
        val my = y((sum / (to - from)).toFloat())
        if (started) path.lineTo(px, my) else path.moveTo(px, my)
        started = true
    }
    drawPath(path, color, style = Stroke(width = 1.5.dp.toPx(), join = StrokeJoin.Round))
}

@Composable
private fun TimeAxis(
    totalSec: Double,
    style: TextStyle,
) {
    Row(Modifier.fillMaxWidth().padding(start = GUTTER), horizontalArrangement = Arrangement.SpaceBetween) {
        for (k in 0..4) Text(formatDuration(totalSec * k / 4), style = style)
    }
}
