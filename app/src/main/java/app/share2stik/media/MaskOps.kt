package app.share2stik.media

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure mask maths for the background cut-out (no Android types, so it runs in JVM unit tests).
 * Masks are row-major arrays of `w * h` values; alpha is 0..1.
 */
object MaskOps {
    /** Soft alpha from ML Kit's foreground confidence: below [lo] gone, above [hi] kept, smooth between. */
    fun alphaFromConfidence(conf: FloatArray, lo: Float = 0.35f, hi: Float = 0.65f): FloatArray =
        FloatArray(conf.size) { i ->
            val t = ((conf[i] - lo) / (hi - lo)).coerceIn(0f, 1f)
            t * t * (3 - 2 * t)
        }

    /** Fraction of pixels with alpha at or above [threshold]. */
    fun coverage(alpha: FloatArray, threshold: Float = 0.5f): Float {
        if (alpha.isEmpty()) return 0f
        var n = 0
        for (a in alpha) if (a >= threshold) n++
        return n.toFloat() / alpha.size
    }

    /** Bounding box (left, top, right, bottom; right/bottom exclusive) of pixels >= [threshold], or null if none. */
    fun bounds(alpha: FloatArray, w: Int, h: Int, threshold: Float = 0.5f): IntArray? {
        var l = w; var t = h; var r = -1; var b = -1
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) if (alpha[row + x] >= threshold) {
                if (x < l) l = x
                if (x > r) r = x
                if (y < t) t = y
                if (y > b) b = y
            }
        }
        return if (r < 0) null else intArrayOf(l, t, r + 1, b + 1)
    }

    /** Specks below this share of the mask are ignored when measuring the subject's box. */
    const val SPECK = 0.005f
    /** Room between the outline and an uncut canvas edge, px. sticker-convert's WhatsApp preset uses 0 margin. */
    const val EDGE_GAP = 2
    /** A box side this close to the crop's edge (fraction of the crop) counts as cut by it. */
    const val CUT_TOL = 0.015f

    /**
     * Like [bounds], but ignores stray specks: 4-connected components of pixels >= [threshold]
     * smaller than [minFrac] of the whole mask don't count. Null if nothing is left.
     */
    fun robustBounds(alpha: FloatArray, w: Int, h: Int, threshold: Float = 0.5f, minFrac: Float = SPECK): IntArray? {
        val minPx = max(1, (w.toLong() * h * minFrac).roundToInt())
        val seen = BooleanArray(w * h)
        val stack = IntArray(w * h)
        var l = w; var t = h; var r = -1; var b = -1
        for (start in 0 until w * h) {
            if (seen[start] || alpha[start] < threshold) continue
            var sp = 0
            stack[sp++] = start
            seen[start] = true
            var n = 0
            var cl = w; var ct = h; var cr = -1; var cb = -1
            while (sp > 0) {
                val i = stack[--sp]
                n++
                val x = i % w
                val y = i / w
                if (x < cl) cl = x; if (x > cr) cr = x; if (y < ct) ct = y; if (y > cb) cb = y
                fun push(j: Int) { if (!seen[j] && alpha[j] >= threshold) { seen[j] = true; stack[sp++] = j } }
                if (x > 0) push(i - 1)
                if (x < w - 1) push(i + 1)
                if (y > 0) push(i - w)
                if (y < h - 1) push(i + w)
            }
            if (n < minPx) continue
            if (cl < l) l = cl; if (cr > r) r = cr; if (ct < t) t = ct; if (cb > b) b = cb
        }
        return if (r < 0) null else intArrayOf(l, t, r + 1, b + 1)
    }

    /**
     * Which sides of the subject's [box] (left, top, right, bottom) are cut by the [crop] (same
     * units): the box reaches within [CUT_TOL] of that crop edge. A bust cut flat at the bottom
     * of the frame is cut at the bottom.
     */
    fun cutSides(box: FloatArray, crop: FloatArray, tol: Float = CUT_TOL): BooleanArray {
        val tx = (crop[2] - crop[0]) * tol
        val ty = (crop[3] - crop[1]) * tol
        return booleanArrayOf(box[0] <= crop[0] + tx, box[1] <= crop[1] + ty, box[2] >= crop[2] - tx, box[3] >= crop[3] - ty)
    }

    /**
     * Where the subject's [bw] x [bh] box goes on the [side] canvas: (x, y, w, h). It is scaled
     * up until it touches the canvas on its long axis, leaving only [outline] + [gap] px on
     * uncut sides. A side cut by the crop ([cut]: left, top, right, bottom) gets no room and
     * sits flush on that canvas edge, so there is no outline along the cut. [even] rounds the
     * size to even numbers (ffmpeg).
     */
    fun layout(bw: Float, bh: Float, side: Int, outline: Int, cut: BooleanArray, gap: Int = EDGE_GAP, even: Boolean = false): IntArray {
        val room = outline + gap
        val ml = if (cut[0]) 0 else room
        val mt = if (cut[1]) 0 else room
        val mr = if (cut[2]) 0 else room
        val mb = if (cut[3]) 0 else room
        val aw = (side - ml - mr).coerceAtLeast(2)
        val ah = (side - mt - mb).coerceAtLeast(2)
        val k = min(aw / bw, ah / bh)
        fun size(v: Float, cap: Int): Int {
            val n = if (even) (v / 2).toInt() * 2 else v.roundToInt()
            return n.coerceIn(if (even) 2 else 1, cap)
        }
        val w = size(bw * k, aw)
        val h = size(bh * k, ah)
        fun pos(cutLo: Boolean, cutHi: Boolean, lo: Int, avail: Int, len: Int) = when {
            cutLo && !cutHi -> 0
            cutHi && !cutLo -> side - len
            else -> lo + (avail - len) / 2
        }
        return intArrayOf(pos(cut[0], cut[2], ml, aw, w), pos(cut[1], cut[3], mt, ah, h), w, h)
    }

    /**
     * Where a [bw] x [bh] box goes on a [side]-px square canvas so it fits inside [margin] px on
     * every side, keeping its shape and centred: (left, top, width, height), rounded.
     */
    fun fit(bw: Int, bh: Int, side: Int, margin: Int): IntArray {
        val room = (side - 2 * margin).coerceAtLeast(1).toFloat()
        val s = min(room / bw, room / bh)
        val w = max(1, (bw * s).roundToInt())
        val h = max(1, (bh * s).roundToInt())
        return intArrayOf((side - w) / 2, (side - h) / 2, w, h)
    }

    /**
     * Exact Euclidean distance from every pixel to the nearest `true` pixel of [mask]
     * (0 on the mask; [Float.POSITIVE_INFINITY] everywhere if the mask is empty).
     * Felzenszwalb & Huttenlocher's two-pass 1-D lower-envelope transform, O(w*h).
     */
    fun distance(mask: BooleanArray, w: Int, h: Int): FloatArray {
        val inf = 1e20f
        val f = FloatArray(w * h) { if (mask[it]) 0f else inf }
        val n = max(w, h)
        val buf = FloatArray(n)
        val out = FloatArray(n)
        val v = IntArray(n)
        val z = FloatArray(n + 1)
        // Columns
        for (x in 0 until w) {
            for (y in 0 until h) buf[y] = f[y * w + x]
            dt1(buf, h, out, v, z, inf)
            for (y in 0 until h) f[y * w + x] = out[y]
        }
        // Rows
        for (y in 0 until h) {
            System.arraycopy(f, y * w, buf, 0, w)
            dt1(buf, w, out, v, z, inf)
            for (x in 0 until w) f[y * w + x] = out[x]
        }
        return FloatArray(w * h) { if (f[it] >= inf / 2) Float.POSITIVE_INFINITY else sqrt(f[it]) }
    }

    /** Squared-distance transform of a 1-D sampled function (lower envelope of parabolas). */
    private fun dt1(f: FloatArray, n: Int, d: FloatArray, v: IntArray, z: FloatArray, inf: Float) {
        // Skip leading "infinite" samples: parabolas rooted at inf never form the envelope.
        var k = -1
        for (q in 0 until n) {
            if (f[q] >= inf) continue
            if (k < 0) {
                k = 0; v[0] = q; z[0] = Float.NEGATIVE_INFINITY; z[1] = Float.POSITIVE_INFINITY
                continue
            }
            var s: Float
            while (true) {
                val p = v[k]
                s = ((f[q] + q.toFloat() * q) - (f[p] + p.toFloat() * p)) / (2f * q - 2f * p)
                if (s <= z[k]) k-- else break // z[0] is -inf, so this stops at k = 0
            }
            k++
            v[k] = q; z[k] = s; z[k + 1] = Float.POSITIVE_INFINITY
        }
        if (k < 0) {
            for (q in 0 until n) d[q] = inf
            return
        }
        var j = 0
        for (q in 0 until n) {
            while (z[j + 1] < q) j++
            val dq = (q - v[j]).toFloat()
            d[q] = dq * dq + f[v[j]]
        }
    }

    /**
     * Outline alpha: the subject's mask (alpha >= 0.5) grown by [radius] px with a round brush,
     * anti-aliased over the last pixel. 1 inside the subject, so the white sits behind soft edges.
     */
    fun outline(alpha: FloatArray, w: Int, h: Int, radius: Float): FloatArray {
        val dist = distance(BooleanArray(alpha.size) { alpha[it] >= 0.5f }, w, h)
        return FloatArray(alpha.size) { (radius + 0.5f - dist[it]).coerceIn(0f, 1f) }
    }

    /**
     * Final ARGB pixels: [subject] (ARGB with straight alpha, as `Bitmap.getPixels` gives it)
     * drawn over white with [ring] as the white's alpha. Returns straight-alpha ARGB.
     */
    fun overWhite(subject: IntArray, ring: FloatArray): IntArray = IntArray(subject.size) { i ->
        val c = subject[i]
        val sa = ((c ushr 24) and 0xFF) / 255f
        val wa = ring[i]
        val oa = sa + wa * (1 - sa)
        if (oa <= 0f) return@IntArray 0
        fun ch(v: Int): Int = ((v * sa + 255f * wa * (1 - sa)) / oa).roundToInt().coerceIn(0, 255)
        val a = (oa * 255f).roundToInt().coerceIn(0, 255)
        (a shl 24) or (ch((c shr 16) and 0xFF) shl 16) or (ch((c shr 8) and 0xFF) shl 8) or ch(c and 0xFF)
    }
}
