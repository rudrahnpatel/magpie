package app.share2stik.media

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

/**
 * Resizing the crop box by its corners and edges, as plain maths on [Crop] (unit-tested; the
 * overlay only turns touches into calls). Works in fractions of the frame, like [Crop.box], so the
 * box still maps 1:1 onto the video's or photo's pixels.
 *
 * - A ratio chip (1:1, 16:9, 4:3, 3:4) keeps its ratio: a corner drag scales the box about the
 *   opposite corner, an edge drag about the opposite edge (centred across it, slid back inside the
 *   frame if it would stick out).
 * - Full resizes freely: only the dragged sides move, and the box remembers its new shape in
 *   [Crop.free].
 * - Always inside the frame, and never smaller than [Crop.MIN_SCALE] (the same floor as pinch).
 */
object CropDrag {
    /** Which part of the box is held: corners and edge midpoints, [sx]/[sy] = the side's direction. */
    enum class Handle(val sx: Int, val sy: Int) {
        TOP_LEFT(-1, -1), TOP(0, -1), TOP_RIGHT(1, -1), RIGHT(1, 0),
        BOTTOM_RIGHT(1, 1), BOTTOM(0, 1), BOTTOM_LEFT(-1, 1), LEFT(-1, 0);

        val corner get() = sx != 0 && sy != 0
    }

    /**
     * The crop after dragging [h] by ([dx], [dy]) fractions of the frame, measured from the crop
     * the drag started on ([c]); a [vw] x [vh] frame.
     */
    fun drag(c: Crop, vw: Int, vh: Int, h: Handle, dx: Float, dy: Float): Crop {
        val b = c.box(vw, vh)
        val (l0, t0, r0, b0) = listOf(b[0], b[1], b[2], b[3])
        val w0 = r0 - l0
        val h0 = b0 - t0
        val frame = vw.toFloat() / vh
        val free = c.aspect == Aspect.FULL
        // Anchor: the side(s) that stay put.
        val ax = if (h.sx < 0) r0 else l0
        val ay = if (h.sy < 0) b0 else t0
        // Room from the anchor to the frame edge in the drag's direction.
        val roomX = if (h.sx > 0) 1f - ax else if (h.sx < 0) ax else 1f
        val roomY = if (h.sy > 0) 1f - ay else if (h.sy < 0) ay else 1f
        // What the finger asks for: the dragged side moved by the finger's travel.
        val wantW = if (h.sx != 0) w0 + h.sx * dx else w0
        val wantH = if (h.sy != 0) h0 + h.sy * dy else h0

        val w: Float
        val hh: Float
        if (free) {
            w = if (h.sx != 0) wantW.coerceIn(min(Crop.MIN_SCALE, roomX), roomX) else w0
            hh = if (h.sy != 0) wantH.coerceIn(min(Crop.MIN_SCALE, roomY), roomY) else h0
        } else {
            val rn = c.ratio(vw, vh) / frame // the box's width / height in frame fractions
            val wFit = min(1f, rn)
            val k = when {
                h.corner -> (wantW / w0 + wantH / h0) / 2 // along the diagonal: both fingers' axes count
                h.sx != 0 -> wantW / w0
                else -> wantH / h0
            }
            val maxW = min(roomX, roomY * rn)
            w = (w0 * k).coerceIn(min(Crop.MIN_SCALE * wFit, maxW), maxW)
            hh = w / rn
        }
        // Place the new box: anchored sides stay, an edge drag keeps the other axis centred.
        val l = when {
            h.sx > 0 -> ax
            h.sx < 0 -> ax - w
            else -> ((l0 + r0) / 2 - w / 2).coerceIn(0f, 1f - w)
        }
        val t = when {
            h.sy > 0 -> ay
            h.sy < 0 -> ay - hh
            else -> ((t0 + b0) / 2 - hh / 2).coerceIn(0f, 1f - hh)
        }
        return fromBox(c, vw, vh, l, t, w, hh)
    }

    /** The [Crop] (same chip) whose [Crop.box] is l, t, w x h. */
    fun fromBox(c: Crop, vw: Int, vh: Int, l: Float, t: Float, w: Float, h: Float): Crop {
        val frame = vw.toFloat() / vh
        val free = if (c.aspect == Aspect.FULL) w / h * frame else null
        val rn = (free ?: c.ratio(vw, vh)) / frame
        val wFit = min(1f, rn)
        return c.copy(cx = l + w / 2, cy = t + h / 2, scale = (w / wFit).coerceIn(Crop.MIN_SCALE, 1f), free = free)
    }

    /**
     * Which handle a touch at ([x], [y]) holds on a box ([l], [t], [r], [b]), all in screen px:
     * the nearest corner whose square of half-size [corner] px holds the touch, else an edge's
     * middle part within [edge] px, else null (a drag that moves the box). Squares, not circles:
     * when the box is flush with the picture's edge (Full, or 1:1 on a portrait video) only the
     * inner part of the area is on screen, and a square keeps all of [corner] x [corner] of it.
     * The areas shrink on a small box so its middle can still be grabbed to move it.
     */
    fun hit(l: Float, t: Float, r: Float, b: Float, x: Float, y: Float, corner: Float, edge: Float): Handle? {
        val small = min(r - l, b - t)
        val cr = min(corner, small / 3)
        val corners = listOf(Handle.TOP_LEFT to (l to t), Handle.TOP_RIGHT to (r to t), Handle.BOTTOM_LEFT to (l to b), Handle.BOTTOM_RIGHT to (r to b))
        corners.filter { (_, p) -> abs(x - p.first) <= cr && abs(y - p.second) <= cr }
            .minByOrNull { (_, p) -> hypot(x - p.first, y - p.second) }?.let { return it.first }
        val er = min(edge, small / 4)
        val inX = x > l + cr && x < r - cr
        val inY = y > t + cr && y < b - cr
        return when {
            inX && abs(y - t) <= er -> Handle.TOP
            inX && abs(y - b) <= er -> Handle.BOTTOM
            inY && abs(x - l) <= er -> Handle.LEFT
            inY && abs(x - r) <= er -> Handle.RIGHT
            else -> null
        }
    }
}
