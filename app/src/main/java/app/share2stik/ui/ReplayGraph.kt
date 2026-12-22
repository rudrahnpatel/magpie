package app.share2stik.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.share2stik.core.Core
import app.share2stik.core.Replay
import app.share2stik.core.ReplayPeak
import app.share2stik.media.Sections
import kotlin.math.abs

/** The graph in the editor and the peak the clip was last put on ([peak] null: none yet). */
data class ReplayState(val graph: Replay, val peak: Int? = null, val range: Core.Range? = null) {
    /** "Next peak": the best one first, then down the ranking and around. Null without peaks. */
    fun next(): Int? = if (graph.peaks.isEmpty()) null else ((peak ?: -1) + 1) % graph.peaks.size

    /** The clip is still where the peak put it. */
    fun isAt(r: Core.Range) = peak != null && range == r
}

/** What the row under the clip selector says. A point longer than the clip is only an area. */
internal fun replayNote(s: ReplayState, range: Core.Range): String {
    val n = s.graph.peaks.size
    if (n == 0) return "Nothing stands out here"
    val where = when {
        n == 1 -> if (s.isAt(range)) "At the peak" else "1 peak"
        s.isAt(range) -> "Peak ${s.peak!! + 1} of $n"
        else -> "$n peaks"
    }
    return if (s.graph.step > range.length) "$where · approximate" else where
}

/**
 * The graph as a quiet area with a line on top, standing on [bottom], for a canvas that shows
 * [spanS] seconds from [fromS] over its whole width (the same mapping as the waveform's).
 */
internal fun DrawScope.drawReplay(g: Replay, fromS: Double, spanS: Double, bottom: Float, height: Float, color: Color) {
    if (spanS <= 0 || size.width <= 0) return
    val line = Path()
    var firstX = 0f
    var lastX = -1f
    val stroke = 1.5.dp.toPx()
    g.line(fromS, fromS + spanS) { t, level ->
        val x = ((t - fromS) / spanS * size.width).toFloat()
        val y = bottom - level * (height - stroke)
        if (lastX < 0) { line.moveTo(x, y); firstX = x } else line.lineTo(x, y)
        lastX = x
    }
    if (lastX <= firstX) return
    val area = Path().apply { addPath(line); lineTo(lastX, bottom); lineTo(firstX, bottom); close() }
    drawPath(area, color.copy(alpha = 0.22f))
    drawPath(line, color.copy(alpha = 0.75f), style = Stroke(stroke))
}

/** Under the clip selector: what the line is, and the way to the next peak. */
@Composable
fun ReplayRow(s: ReplayState, range: Core.Range, onNext: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            Text("Most replayed", style = MaterialTheme.typography.titleSmall)
            Text(replayNote(s, range), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        val next = s.next() ?: return@Row
        val n = s.graph.peaks.size
        SideButton(
            if (n > 1) "Next peak" else "Go to peak", onNext,
            Modifier.semantics { contentDescription = "Move the clip to a most replayed part, ${next + 1} of $n" },
            enabled = n > 1 || !s.isAt(range),
        )
    }
}

/** The graph over the section picker's whole timeline. */
@Composable
fun ReplayTimeline(g: Replay, total: Double, modifier: Modifier) {
    val color = MaterialTheme.colorScheme.onSurface
    Canvas(modifier.semantics { contentDescription = "Most replayed graph of the whole video" }) {
        drawReplay(g, 0.0, total, size.height, size.height, color)
    }
}

/** The section picker's suggestions, best first. The selected one is the part that's marked now. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ReplayChips(g: Replay, start: Double, end: Double, clipS: Double, onPick: (ReplayPeak) -> Unit) {
    if (g.peaks.isEmpty()) return
    val rough = g.step > clipS
    Column {
        Text("Most replayed parts", style = MaterialTheme.typography.titleSmall)
        if (rough) {
            Text(
                "Approximate: the graph has one point per ${g.step.toInt()} s.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            g.peaks.forEach { p ->
                val time = (if (rough) "≈ " else "") + Sections.clock(p.mid)
                FilterChip(
                    selected = abs(p.window.start - start) < 0.5 && abs(p.window.end - end) < 0.5,
                    onClick = { onPick(p) },
                    label = { Text(time, maxLines = 1) },
                    colors = FilterChipDefaults.filterChipColors(
                        selectedContainerColor = MaterialTheme.colorScheme.primaryContainer, selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    ),
                    modifier = Modifier.semantics { contentDescription = "Most replayed part at $time" },
                )
            }
        }
    }
}
