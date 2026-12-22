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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import kotlin.math.ceil
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.share2stik.core.Core
import app.share2stik.core.Replay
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
    strip: Filmstrip? = null,
    onWindow: (startS: Double, spanS: Double) -> Unit = { _, _ -> },
    /** YouTube's "most replayed" graph, drawn over both timelines in the same scale as the waveform. */
    replay: Replay? = null,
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
    // Thumbnails for the visible window (reloaded only when the window moves).
    LaunchedEffect(windowStart, span) { onWindow(windowStart, span) }

    Column(modifier) {
        Canvas(
            Modifier
                .fillMaxWidth()
                .height(76.dp)
                .clip(RoundedCornerShape(10.dp))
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
            val stripH = h * 0.74f
            val waveTop = stripH + 2f
            val waveH = h - waveTop
            val toX = { t: Double -> ((t - windowStart) / span * w).toFloat() }
            // Filmstrip: thumbnails across the window, centre-cropped into equal slots.
            drawRect(colors.surfaceContainerHighest, Offset.Zero, Size(w, stripH))
            val frames = strip?.takeIf { abs(it.startS - windowStart) < 0.05 && abs(it.spanS - span) < 0.05 }?.frames.orEmpty()
            if (frames.isNotEmpty()) {
                val slot = w / frames.size
                frames.forEachIndexed { i, img ->
                    if (img == null) return@forEachIndexed
                    val target = slot / stripH
                    val srcW: Int
                    val srcH: Int
                    if (img.width.toFloat() / img.height > target) { srcH = img.height; srcW = (img.height * target).toInt().coerceAtLeast(1) }
                    else { srcW = img.width; srcH = (img.width / target).toInt().coerceAtLeast(1) }
                    drawImage(
                        img,
                        srcOffset = IntOffset((img.width - srcW) / 2, (img.height - srcH) / 2),
                        srcSize = IntSize(srcW, srcH),
                        dstOffset = IntOffset((i * slot).toInt(), 0),
                        dstSize = IntSize(ceil(slot).toInt() + 1, stripH.toInt()),
                    )
                }
            }
            // Thin waveform under the strip.
            val n = peaks.size
            if (n > 0 && duration > 0) {
                val bars = (w / 3f).toInt().coerceAtLeast(1)
                for (b in 0 until bars) {
                    val t0 = windowStart + span * b / bars
                    val t1 = windowStart + span * (b + 1) / bars
                    val i0 = ((t0 / duration) * n).toInt().coerceIn(0, n - 1)
                    val i1 = ((t1 / duration) * n).toInt().coerceIn(i0 + 1, n)
                    var pk = 0f
                    for (i in i0 until i1) pk = max(pk, peaks[i])
                    val mid = (t0 + t1) / 2
                    val inSel = mid >= range.start && mid <= range.end
                    val bh = max(1.5f, pk * waveH)
                    drawRect(
                        if (inSel) colors.primary else colors.outlineVariant,
                        Offset(b * w / bars, waveTop + (waveH - bh) / 2), Size(max(1f, w / bars - 1f), bh),
                    )
                }
            }
            val sx = toX(range.start)
            val ex = toX(range.end)
            // Dim what's outside the selection.
            val dim = colors.background.copy(alpha = 0.62f)
            if (sx > 0) drawRect(dim, Offset.Zero, Size(sx, stripH))
            if (ex < w) drawRect(dim, Offset(ex, 0f), Size(w - ex, stripH))
            if (replay != null) {
                // Darkens the thumbnails under it first, or the line gets lost in a bright picture.
                val gh = stripH * 0.5f
                drawRect(
                    Brush.verticalGradient(listOf(Color.Transparent, colors.background.copy(alpha = 0.6f)), stripH - gh, stripH),
                    Offset(0f, stripH - gh), Size(w, gh),
                )
                drawReplay(replay, windowStart, span, stripH - 3f, gh, colors.onSurface)
            }
            drawRect(colors.primary, Offset(sx, 0f), Size(ex - sx, 3f))
            drawRect(colors.primary, Offset(sx, stripH - 3f), Size(ex - sx, 3f))
            for (x in listOf(sx, ex)) {
                drawRoundRect(colors.primary, Offset(x - 5f, 0f), Size(10f, stripH), CornerRadius(5f))
                drawRoundRect(colors.onPrimary, Offset(x - 1.5f, stripH / 2 - 14f), Size(3f, 28f), CornerRadius(1.5f))
            }
            playhead?.let {
                val px = toX(it)
                if (px in 0f..w) drawRect(colors.onSurface, Offset(px - 1.5f, 0f), Size(3f, h))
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
                if (replay != null) drawReplay(replay, 0.0, duration, h, h, colors.onSurface)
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
