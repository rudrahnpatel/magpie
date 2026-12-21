package app.share2stik.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.share2stik.core.Core
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Seconds shown in the detail waveform when the video is long. */
private const val WINDOW_S = 30.0

/**
 * Waveform with a draggable selection. Long videos get a detail view of [WINDOW_S] seconds around
 * the selection plus a thin overview strip of the whole video (tap or drag it to jump there).
 * Every change goes through [onChange], which applies the core's clip rules.
 */
@Composable
fun ClipSelector(
    peaks: FloatArray,
    duration: Double,
    range: Core.Range,
    playhead: Double?,
    onChange: (start: Double, end: Double, handle: Core.Handle) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val long = duration > WINDOW_S
    val span = if (long) WINDOW_S else duration
    var windowStart by remember { mutableDoubleStateOf(centreWindow(range, duration, span)) }
    var dragging by remember { mutableStateOf(false) }
    // Recentre when the selection leaves the window (not mid-drag: that would shift under the finger).
    if (!dragging && (range.start < windowStart || range.end > windowStart + span)) {
        windowStart = centreWindow(range, duration, span)
    }
    val currentRange by rememberUpdatedState(range)
    val handleTouch = with(LocalDensity.current) { 28.dp.toPx() }

    Column(modifier) {
        Canvas(
            Modifier
                .fillMaxWidth()
                .height(112.dp)
                .semantics { contentDescription = "Clip selector: drag the edges to trim, drag the middle to move" }
                .pointerInput(duration, span) {
                    var handle = Core.Handle.MOVE
                    var s0 = 0.0
                    var e0 = 0.0
                    var acc = 0.0
                    detectDragGestures(
                        onDragStart = { pos ->
                            dragging = true
                            val r = currentRange
                            val toX = { t: Double -> ((t - windowStart) / span * size.width).toFloat() }
                            val sx = toX(r.start)
                            val ex = toX(r.end)
                            handle = when {
                                abs(pos.x - sx) <= handleTouch && abs(pos.x - sx) <= abs(pos.x - ex) -> Core.Handle.START
                                abs(pos.x - ex) <= handleTouch -> Core.Handle.END
                                else -> Core.Handle.MOVE
                            }
                            s0 = r.start
                            e0 = r.end
                            acc = 0.0
                            if (handle == Core.Handle.MOVE && (pos.x < sx || pos.x > ex)) {
                                // Grabbed outside the selection: jump it there first.
                                val t = windowStart + pos.x / size.width * span
                                val len = r.end - r.start
                                s0 = t - len / 2
                                e0 = t + len / 2
                                onChange(s0, e0, Core.Handle.MOVE)
                            }
                        },
                        onDragEnd = { dragging = false },
                        onDragCancel = { dragging = false },
                    ) { change, drag ->
                        change.consume()
                        acc += drag.x / size.width * span
                        when (handle) {
                            Core.Handle.START -> onChange(s0 + acc, e0, handle)
                            Core.Handle.END -> onChange(s0, e0 + acc, handle)
                            Core.Handle.MOVE -> onChange(s0 + acc, e0 + acc, handle)
                        }
                    }
                },
        ) {
            val w = size.width
            val h = size.height
            val toX = { t: Double -> ((t - windowStart) / span * w).toFloat() }
            // Bars for the visible window.
            val n = peaks.size
            if (n > 0 && duration > 0) {
                val i0 = ((windowStart / duration) * n).toInt().coerceIn(0, n - 1)
                val i1 = (((windowStart + span) / duration) * n).toInt().coerceIn(i0 + 1, n)
                val count = i1 - i0
                val barW = w / count
                for (i in 0 until count) {
                    val pk = peaks[i0 + i]
                    val t = (i0 + i + 0.5) / n * duration
                    val inSel = t >= range.start && t <= range.end
                    val bh = max(2f, pk * (h - 16f))
                    drawRoundRect(
                        color = if (inSel) colors.primary else colors.outlineVariant,
                        topLeft = Offset(i * barW + barW * 0.15f, (h - bh) / 2),
                        size = Size(max(1f, barW * 0.7f), bh),
                        cornerRadius = CornerRadius(barW * 0.35f),
                    )
                }
            }
            val sx = toX(range.start)
            val ex = toX(range.end)
            drawRect(colors.primary.copy(alpha = 0.12f), Offset(sx, 0f), Size(ex - sx, h))
            for (x in listOf(sx, ex)) {
                drawRoundRect(colors.primary, Offset(x - 3f, 0f), Size(6f, h), CornerRadius(3f))
                drawRoundRect(colors.primary, Offset(x - 9f, h / 2 - 22f), Size(18f, 44f), CornerRadius(9f))
            }
            playhead?.let {
                val px = toX(it)
                if (px in 0f..w) drawRect(colors.onSurface, Offset(px - 1f, 0f), Size(2f, h))
            }
        }

        if (long) {
            Spacer(Modifier.height(8.dp))
            val jump = { x: Float, width: Int ->
                val t = x / width * duration
                val len = currentRange.length
                onChange(t - len / 2, t + len / 2, Core.Handle.MOVE)
            }
            Canvas(
                Modifier
                    .fillMaxWidth()
                    .height(28.dp)
                    .semantics { contentDescription = "Whole video: tap to move the selection" }
                    .pointerInput(duration) { detectTapGestures { jump(it.x, size.width) } }
                    .pointerInput(duration) {
                        detectDragGestures { change, _ -> change.consume(); jump(change.position.x, size.width) }
                    },
            ) {
                val w = size.width
                val h = size.height
                val n = peaks.size
                val bars = min(n, (w / 3f).toInt().coerceAtLeast(1))
                for (b in 0 until bars) {
                    val a = b * n / bars
                    val z = max(a + 1, (b + 1) * n / bars)
                    var pk = 0f
                    for (i in a until min(z, n)) pk = max(pk, peaks[i])
                    val bh = max(1f, pk * (h - 4f))
                    drawRect(colors.outline.copy(alpha = 0.6f), Offset(b * w / bars, (h - bh) / 2), Size(max(1f, w / bars - 1f), bh))
                }
                val wx0 = (windowStart / duration * w).toFloat()
                val wx1 = ((windowStart + span) / duration * w).toFloat()
                drawRoundRect(colors.onSurface.copy(alpha = 0.10f), Offset(wx0, 0f), Size(wx1 - wx0, h), CornerRadius(6f))
                val sx = (range.start / duration * w).toFloat()
                val ex = (range.end / duration * w).toFloat()
                drawRect(colors.primary, Offset(sx, 0f), Size(max(2f, ex - sx), h))
            }
        }
    }
}

private fun centreWindow(range: Core.Range, duration: Double, span: Double): Double {
    if (span >= duration) return 0.0
    val mid = (range.start + range.end) / 2
    return (mid - span / 2).coerceIn(0.0, duration - span)
}
