package app.share2stik

import app.share2stik.media.MaskOps
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

class MaskOpsTest {
    private fun dot(w: Int, h: Int, x: Int, y: Int) = BooleanArray(w * h).also { it[y * w + x] = true }

    @Test
    fun distanceIsEuclidean() {
        val w = 21; val h = 21
        val d = MaskOps.distance(dot(w, h, 10, 10), w, h)
        for (y in 0 until h) for (x in 0 until w) {
            val e = sqrt(((x - 10) * (x - 10) + (y - 10) * (y - 10)).toFloat())
            assertEquals("($x,$y)", e, d[y * w + x], 1e-3f)
        }
    }

    @Test
    fun distanceMatchesBruteForceOnRandomMask() {
        val w = 37; val h = 23
        val rnd = java.util.Random(7)
        val m = BooleanArray(w * h) { rnd.nextInt(40) == 0 }
        val d = MaskOps.distance(m, w, h)
        for (y in 0 until h) for (x in 0 until w) {
            var best = Float.POSITIVE_INFINITY
            for (yy in 0 until h) for (xx in 0 until w) if (m[yy * w + xx]) {
                best = minOf(best, sqrt(((x - xx) * (x - xx) + (y - yy) * (y - yy)).toFloat()))
            }
            assertEquals(best, d[y * w + x], 1e-3f)
        }
    }

    @Test
    fun emptyMaskStaysEmpty() {
        val d = MaskOps.distance(BooleanArray(64), 8, 8)
        assertTrue(d.all { it == Float.POSITIVE_INFINITY })
        val ring = MaskOps.outline(FloatArray(64), 8, 8, 3f)
        assertTrue(ring.all { it == 0f })
        assertNull(MaskOps.bounds(FloatArray(64), 8, 8))
    }

    @Test
    fun outlineIsARoundDiscNotASquare() {
        val w = 41; val h = 41
        val a = FloatArray(w * h).also { it[20 * w + 20] = 1f }
        val ring = MaskOps.outline(a, w, h, 8f)
        assertEquals(1f, ring[20 * w + 20], 0f)
        assertEquals(1f, ring[20 * w + 27], 0f) // 7 px straight out: inside
        assertEquals(0.5f, ring[20 * w + 28], 0f) // exactly 8 px: the anti-aliased edge
        assertEquals(0f, ring[20 * w + 30], 0f) // 10 px: outside
        // Diagonal corner of the 8 px square (distance 11.3) must not be covered.
        assertEquals(0f, ring[28 * w + 28], 0f)
        // Area ≈ π r² (with the half-pixel AA band), far from the square's 17² = 289.
        val area = ring.sum()
        assertTrue("area $area", area in 190f..240f)
    }

    @Test
    fun outlineClampsAtEdges() {
        val w = 10; val h = 10
        val a = FloatArray(w * h).also { it[0] = 1f }
        val ring = MaskOps.outline(a, w, h, 3f)
        assertEquals(1f, ring[0], 0f)
        assertEquals(1f, ring[2], 0f)
        assertEquals(0.5f, ring[3], 0f) // edge pixel at exactly the radius
        assertEquals(0f, ring[w * 9 + 9], 0f)
    }

    @Test
    fun boundsAndCoverage() {
        val w = 10; val h = 8
        val a = FloatArray(w * h)
        for (y in 2..4) for (x in 3..6) a[y * w + x] = 0.9f
        a[0] = 0.4f // below threshold
        assertArrayEquals(intArrayOf(3, 2, 7, 5), MaskOps.bounds(a, w, h))
        assertEquals(12f / 80f, MaskOps.coverage(a), 1e-6f)
    }

    @Test
    fun confidenceToAlphaIsSmooth() {
        val a = MaskOps.alphaFromConfidence(floatArrayOf(0f, 0.35f, 0.5f, 0.65f, 1f))
        assertEquals(0f, a[0], 0f)
        assertEquals(0f, a[1], 1e-6f)
        assertEquals(0.5f, a[2], 1e-6f)
        assertEquals(1f, a[3], 1e-6f)
        assertEquals(1f, a[4], 0f)
    }

    @Test
    fun fitKeepsShapeAndMargin() {
        // Tall box into 512 with 12 px margin: height fills 488, width scales, centred.
        assertArrayEquals(intArrayOf(134, 12, 244, 488), MaskOps.fit(100, 200, 512, 12))
        // Wide box.
        assertArrayEquals(intArrayOf(12, 134, 488, 244), MaskOps.fit(400, 200, 512, 12))
    }

    @Test
    fun overWhiteBlends() {
        val opaqueRed = 0xFFFF0000.toInt()
        val clear = 0x00123456
        val halfBlue = 0x800000FF.toInt()
        val out = MaskOps.overWhite(intArrayOf(opaqueRed, clear, clear, halfBlue), floatArrayOf(1f, 1f, 0f, 1f))
        assertEquals(opaqueRed, out[0]) // subject wins
        assertEquals(0xFFFFFFFF.toInt(), out[1]) // ring only: white
        assertEquals(0, out[2]) // nothing
        // Half blue over white: opaque, half-way between blue and white.
        assertEquals(0xFF, out[3] ushr 24)
        assertEquals(0xFF, out[3] and 0xFF)
        assertTrue(((out[3] shr 16) and 0xFF) in 125..130)
    }
}
