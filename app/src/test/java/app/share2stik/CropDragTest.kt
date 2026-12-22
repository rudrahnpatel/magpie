package app.share2stik

import app.share2stik.media.Aspect
import app.share2stik.media.Crop
import app.share2stik.media.CropDrag
import app.share2stik.media.CropDrag.Handle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Corner/edge resizing of the crop box: anchors, ratio lock, free mode, clamping, pixel mapping. */
class CropDragTest {
    private val vw = 720
    private val vh = 1280
    private val eps = 1e-4f

    private fun box(c: Crop) = c.box(vw, vh)
    private fun pxRatio(b: FloatArray) = (b[2] - b[0]) * vw / ((b[3] - b[1]) * vh)

    @Test
    fun squareCornerKeepsRatioAndAnchor() {
        val c = Crop(Aspect.SQUARE, 0.5f, 0.5f, 0.8f)
        val b0 = box(c)
        // Drag the bottom-right corner up-left: shrinks about the top-left corner.
        val d = CropDrag.drag(c, vw, vh, Handle.BOTTOM_RIGHT, -0.1f, -0.05f)
        val b = box(d)
        assertEquals(b0[0], b[0], eps); assertEquals(b0[1], b[1], eps)
        assertEquals(1f, pxRatio(b), 1e-3f)
        assertTrue(b[2] < b0[2])
        // Top-left corner held: bottom-right stays.
        val e = box(CropDrag.drag(c, vw, vh, Handle.TOP_LEFT, 0.05f, 0.02f))
        assertEquals(b0[2], e[2], eps); assertEquals(b0[3], e[3], eps)
        assertEquals(1f, pxRatio(e), 1e-3f)
    }

    @Test
    fun ratioLockClampsToFrameAndMinimum() {
        val c = Crop(Aspect.WIDE, 0.5f, 0.5f, 0.5f)
        // Way out: as big as the frame allows from the anchor, still 16:9 and inside.
        val big = box(CropDrag.drag(c, vw, vh, Handle.BOTTOM_RIGHT, 5f, 5f))
        assertEquals(16f / 9f, pxRatio(big), 1e-3f)
        assertTrue(big[2] <= 1f + eps && big[3] <= 1f + eps)
        assertEquals(1f, big[2], eps) // width-bound in a portrait frame
        // Way in (past the anchor): the minimum size, not a flipped box.
        val small = CropDrag.drag(c, vw, vh, Handle.BOTTOM_RIGHT, -5f, -5f)
        assertEquals(Crop.MIN_SCALE, small.scale, eps)
        val sb = box(small)
        assertEquals(box(c)[0], sb[0], eps); assertEquals(box(c)[1], sb[1], eps)
    }

    @Test
    fun ratioLockedEdgeStaysCentredAndInside() {
        val c = Crop(Aspect.SQUARE, 0.5f, 0.2f, 0.5f)
        val b0 = box(c)
        val d = box(CropDrag.drag(c, vw, vh, Handle.RIGHT, 0.3f, 0f))
        assertEquals(b0[0], d[0], eps) // left edge anchored
        assertEquals(1f, pxRatio(d), 1e-3f)
        assertTrue(d[1] >= -eps && d[3] <= 1f + eps)
    }

    @Test
    fun fullResizesFreely() {
        val c = Crop(Aspect.FULL)
        // Whole frame; drag the right edge in by 30 %: only the width changes.
        val d = CropDrag.drag(c, vw, vh, Handle.RIGHT, -0.3f, 0f)
        val b = box(d)
        assertEquals(0f, b[0], eps); assertEquals(0.7f, b[2], eps)
        assertEquals(0f, b[1], eps); assertEquals(1f, b[3], eps)
        assertEquals(0.7f * vw / vh, d.ratio(vw, vh), 1e-4f)
        // Then a corner: both sides independently, other corner anchored.
        val e = box(CropDrag.drag(d, vw, vh, Handle.TOP_LEFT, 0.1f, 0.4f))
        assertEquals(0.1f, e[0], eps); assertEquals(0.4f, e[1], eps)
        assertEquals(0.7f, e[2], eps); assertEquals(1f, e[3], eps)
        // Clamped to the minimum on each axis.
        val m = box(CropDrag.drag(c, vw, vh, Handle.BOTTOM_RIGHT, -2f, -2f))
        assertEquals(Crop.MIN_SCALE, m[2] - m[0], eps); assertEquals(Crop.MIN_SCALE, m[3] - m[1], eps)
        // Choosing a chip drops the free shape.
        assertNull(Crop(Aspect.FULL).free)
        assertEquals(1f, Crop(Aspect.SQUARE, free = 3f).ratio(vw, vh), eps)
    }

    @Test
    fun dragMapsExactlyToPixels() {
        // A free box dragged to 10 %..60 % x 20 %..90 % gives ffmpeg's even pixel box for it.
        val d = CropDrag.fromBox(Crop(Aspect.FULL), vw, vh, 0.1f, 0.2f, 0.5f, 0.7f)
        val b = box(d)
        assertEquals(0.1f, b[0], eps); assertEquals(0.2f, b[1], eps); assertEquals(0.6f, b[2], eps); assertEquals(0.9f, b[3], eps)
        // Same box on the 288x512 proxy: same shape, so the cut-out/animated crop matches the editor.
        val p = d.box(288, 512)
        for (i in 0..3) assertEquals(b[i], p[i], 1e-3f)
    }

    @Test
    fun hitTestCornersEdgesAndMove() {
        // A 300 x 300 px box at (100, 100); 24 px corner radius, 20 px edges.
        fun hit(x: Float, y: Float) = CropDrag.hit(100f, 100f, 400f, 400f, x, y, 24f, 20f)
        assertEquals(Handle.TOP_LEFT, hit(110f, 90f))
        assertEquals(Handle.BOTTOM_RIGHT, hit(415f, 415f))
        assertEquals(Handle.TOP, hit(250f, 105f))
        assertEquals(Handle.LEFT, hit(85f, 250f))
        assertNull(hit(250f, 250f)) // the middle moves
        // Box flush with the picture (Full): a touch 20 px in from the corner on both axes still
        // holds it with square areas (a 24 px circle would miss at 28 px).
        assertEquals(Handle.TOP_LEFT, CropDrag.hit(0f, 0f, 300f, 500f, 20f, 20f, 24f, 20f))
        assertEquals(Handle.BOTTOM_RIGHT, CropDrag.hit(0f, 0f, 300f, 500f, 278f, 478f, 24f, 20f))
        // A tiny box still has a middle to grab.
        assertNull(CropDrag.hit(0f, 0f, 60f, 60f, 30f, 30f, 24f, 20f))
    }
}
