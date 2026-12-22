package app.share2stik.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.unit.dp
import app.share2stik.media.Crop
import app.share2stik.media.CropDrag
import app.share2stik.media.VideoSize

/**
 * The crop box over a video frame or photo, shared by the video editor, Photo + sound and the
 * carousel's per-slide crop. Drag a corner or an edge to resize (a ratio chip keeps its ratio,
 * Full resizes freely), drag elsewhere to move, pinch to resize about the centre. Outside is
 * dimmed; rule-of-thirds lines show while a finger is down. Works in fractions of the frame
 * ([Crop.box]), so it maps 1:1 onto the picture's pixels.
 */
@Composable
internal fun CropOverlay(crop: Crop, video: VideoSize, onChange: (Crop) -> Unit, modifier: Modifier = Modifier) {
    val cur by rememberUpdatedState(crop)
    val emit by rememberUpdatedState(onChange)
    var active by remember { mutableStateOf<CropDrag.Handle?>(null) }
    var touching by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    Canvas(
        modifier.pointerInput(video) {
            // Corner squares reach 40 dp into the box (80 dp across when there is room outside), so
            // a box flush with the picture's edge still has a full 40 x 40 dp grab area.
            val cornerR = 40.dp.toPx()
            val edgeR = 28.dp.toPx()
            val slop = viewConfiguration.touchSlop
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                val b = cur.box(video.width, video.height)
                val w = size.width.toFloat()
                val h = size.height.toFloat()
                val handle = CropDrag.hit(b[0] * w, b[1] * h, b[2] * w, b[3] * h, down.position.x, down.position.y, cornerR, edgeR)
                val start = cur
                var travel = Offset.Zero
                var started = false
                var pinched = false
                touching = true
                active = handle
                try {
                    while (true) {
                        val ev = awaitPointerEvent()
                        val pressed = ev.changes.filter { it.pressed }
                        if (pressed.isEmpty()) break
                        if (pressed.size >= 2) pinched = true
                        if (pinched) {
                            // Two fingers: pinch resizes about the centre, the pair's pan moves.
                            active = null
                            val zoom = ev.calculateZoom()
                            val pan = ev.calculatePan()
                            val c = cur
                            val moved = c.copy(
                                cx = c.cx + pan.x / w, cy = c.cy + pan.y / h,
                                scale = (c.scale * zoom).coerceIn(Crop.MIN_SCALE, 1f),
                            )
                            val n = moved.box(video.width, video.height)
                            emit(moved.copy(cx = (n[0] + n[2]) / 2, cy = (n[1] + n[3]) / 2))
                            ev.changes.forEach { it.consume() }
                            continue
                        }
                        val ch = pressed.first()
                        val d = ch.positionChange()
                        travel += d
                        // Past the touch slop only, so a tap never nudges the box.
                        if (!started && travel.getDistance() < slop) continue
                        started = true
                        if (handle != null) {
                            emit(CropDrag.drag(start, video.width, video.height, handle, travel.x / w, travel.y / h))
                        } else {
                            val c = cur
                            val moved = c.copy(cx = c.cx + d.x / w, cy = c.cy + d.y / h)
                            // Re-derive the centre from the clamped box so it never drifts past an edge.
                            val n = moved.box(video.width, video.height)
                            emit(moved.copy(cx = (n[0] + n[2]) / 2, cy = (n[1] + n[3]) / 2))
                        }
                        ch.consume()
                    }
                } finally {
                    touching = false
                    active = null
                }
            }
        },
    ) {
        val n = crop.box(video.width, video.height)
        val l = n[0] * size.width
        val t = n[1] * size.height
        val r = n[2] * size.width
        val b = n[3] * size.height
        val dim = Color.Black.copy(alpha = 0.55f)
        drawRect(dim, Offset.Zero, Size(size.width, t))
        drawRect(dim, Offset(0f, b), Size(size.width, size.height - b))
        drawRect(dim, Offset(0f, t), Size(l, b - t))
        drawRect(dim, Offset(r, t), Size(size.width - r, b - t))
        if (touching) {
            val grid = Color.White.copy(alpha = 0.45f)
            val gw = 1.dp.toPx()
            for (i in 1..2) {
                val x = l + (r - l) * i / 3
                val y = t + (b - t) * i / 3
                drawLine(grid, Offset(x, t), Offset(x, b), gw)
                drawLine(grid, Offset(l, y), Offset(r, y), gw)
            }
        }
        drawRect(Color.White, Offset(l, t), Size(r - l, b - t), style = Stroke(2.dp.toPx()))
        // Corner brackets and edge bars: they can be dragged. The held one is drawn thicker.
        val k = 16.dp.toPx()
        val sw = 4.dp.toPx()
        val bar = 12.dp.toPx()
        for (hd in CropDrag.Handle.entries) {
            val x = when (hd.sx) { -1 -> l; 1 -> r; else -> (l + r) / 2 }
            val y = when (hd.sy) { -1 -> t; 1 -> b; else -> (t + b) / 2 }
            val wdt = if (hd == active) sw * 1.6f else sw
            if (hd.corner) {
                drawLine(colors.primary, Offset(x, y), Offset(x - hd.sx * k, y), wdt)
                drawLine(colors.primary, Offset(x, y), Offset(x, y - hd.sy * k), wdt)
            } else if (hd.sx == 0) {
                drawLine(colors.primary, Offset(x - bar, y), Offset(x + bar, y), wdt)
            } else {
                drawLine(colors.primary, Offset(x, y - bar), Offset(x, y + bar), wdt)
            }
        }
    }
}
