package app.share2stik.media

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.media.MediaMetadataRetriever
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.roundToInt

/** Crop box shapes. [ratio] = width / height; null = the video's own shape. */
enum class Aspect(val label: String, val ratio: Float?) {
    SQUARE("1:1", 1f),
    WIDE("16:9", 16f / 9f),
    STANDARD("4:3", 4f / 3f),
    TALL("3:4", 3f / 4f),
    FULL("Full", null),
}

/**
 * The crop box, in the video's displayed (rotated) orientation: centre as fractions of the
 * frame, [scale] 1 = the largest box of that shape that fits. Used for both the ffmpeg crop
 * (animated) and the Bitmap crop (still), so both stickers show the same picture.
 */
data class Crop(
    val aspect: Aspect = Aspect.SQUARE,
    val cx: Float = 0.5f,
    val cy: Float = 0.5f,
    val scale: Float = 1f,
    /**
     * Full only: the box's own shape (pixel width / height) after a free corner or edge drag;
     * null = the frame's shape. Ratio chips always use their fixed ratio.
     */
    val free: Float? = null,
) {
    fun ratio(vw: Int, vh: Int): Float = (if (aspect == Aspect.FULL) free else null) ?: aspect.ratio ?: (vw.toFloat() / vh)

    /** Box as fractions of the frame (left, top, right, bottom), clamped inside it. */
    fun norm(vw: Int, vh: Int): RectF = box(vw, vh).let { RectF(it[0], it[1], it[2], it[3]) }

    /** [norm] as plain floats (left, top, right, bottom): no Android types, for unit tests. */
    fun box(vw: Int, vh: Int): FloatArray {
        val r = ratio(vw, vh)
        val frame = vw.toFloat() / vh
        // Largest box of ratio r inside a 1x1 normalised frame of aspect `frame`.
        var w = if (frame > r) r / frame else 1f
        var h = if (frame > r) 1f else frame / r
        w *= scale.coerceIn(MIN_SCALE, 1f)
        h *= scale.coerceIn(MIN_SCALE, 1f)
        val l = (cx - w / 2).coerceIn(0f, 1f - w)
        val t = (cy - h / 2).coerceIn(0f, 1f - h)
        return floatArrayOf(l, t, l + w, t + h)
    }

    /** Pixel box for ffmpeg's crop filter, even numbers. */
    fun pixels(vw: Int, vh: Int): Rect {
        val n = norm(vw, vh)
        fun even(v: Float) = ((v / 2).roundToInt() * 2)
        val w = even(n.width() * vw).coerceIn(2, vw - vw % 2)
        val h = even(n.height() * vh).coerceIn(2, vh - vh % 2)
        val x = even(n.left * vw).coerceIn(0, vw - w)
        val y = even(n.top * vh).coerceIn(0, vh - h)
        return Rect(x, y, x + w, y + h)
    }

    companion object {
        const val MIN_SCALE = 0.25f
    }
}

/** Video frame size as shown (rotation applied). */
data class VideoSize(val width: Int, val height: Int)

/** Frame grabs and the sticker/tray images, drawn with Canvas and encoded by Android. */
object StickerImage {
    const val SIDE = 512
    private const val MAX_WEBP = 100 * 1024
    private const val MAX_TRAY = 50 * 1024

    /** Content box (width, height) of a crop of [ratio] fitted into an [inner]-px square, even numbers. */
    fun contentSize(ratio: Float, inner: Int): Pair<Int, Int> {
        fun even(v: Float) = ((v / 2).roundToInt() * 2).coerceAtLeast(2)
        return if (ratio >= 1f) inner to even(inner / ratio) else even(inner * ratio) to inner
    }

    /** Largest [ratio] (w/h) box inside [maxW] × [maxH]: the whole video frame, letterboxed. */
    fun fitInside(maxW: Float, maxH: Float, ratio: Float): Pair<Float, Float> =
        if (maxW / maxH > ratio) (maxH * ratio) to maxH else maxW to (maxW / ratio)

    /**
     * The rounded picture inside its content box: how far its edge is moved in, and the white
     * border's width. Without the border the picture runs right to the box's edge.
     */
    data class Edge(val inset: Float, val stroke: Float)

    fun edge(inner: Int, outline: Boolean): Edge = if (outline) outlineFor(inner).let { Edge(it / 2, it) } else Edge(0f, 0f)

    fun outlineFor(inner: Int) = (inner / 64f).coerceAtLeast(4f)
    fun radiusFor(cw: Int, ch: Int) = minOf(cw, ch) * 0.14f

    /** Frame nearest to [timeS], scaled to fit within [max]x[max]. */
    suspend fun frameAt(video: File, timeS: Double, max: Int = 720, closest: Boolean = true): Bitmap? = withContext(Dispatchers.IO) {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(video.absolutePath)
            val us = (timeS * 1_000_000).toLong().coerceAtLeast(0)
            val opt = if (closest) MediaMetadataRetriever.OPTION_CLOSEST else MediaMetadataRetriever.OPTION_CLOSEST_SYNC
            if (Build.VERSION.SDK_INT >= 27) r.getScaledFrameAtTime(us, opt, max, max) ?: r.getFrameAtTime(us, opt)
            else r.getFrameAtTime(us, opt)
        } catch (e: Exception) {
            null
        } finally {
            runCatching { r.release() }
        }
    }

    /** Several small frames in one retriever session (filmstrip). */
    suspend fun thumbnails(video: File, times: List<Double>, max: Int): List<Bitmap?> = withContext(Dispatchers.IO) {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(video.absolutePath)
            times.map { t ->
                val us = (t * 1_000_000).toLong().coerceAtLeast(0)
                runCatching {
                    if (Build.VERSION.SDK_INT >= 27) r.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, max, max)
                    else r.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                }.getOrNull()
            }
        } catch (e: Exception) {
            times.map { null }
        } finally {
            runCatching { r.release() }
        }
    }

    fun durationS(video: File): Double? = meta(video) { it.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.div(1000.0) }

    fun videoSize(video: File): VideoSize? = meta(video) { r ->
        val w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: return@meta null
        val h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: return@meta null
        val rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        if (rot % 180 != 0) VideoSize(h, w) else VideoSize(w, h)
    }

    private fun <T> meta(video: File, f: (MediaMetadataRetriever) -> T?): T? {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(video.absolutePath)
            f(r)
        } catch (e: Exception) {
            null
        } finally {
            runCatching { r.release() }
        }
    }

    /**
     * The still sticker: the crop of [src] fitted into the 512 canvas (transparent letterbox for
     * non-square crops), rounded corners and, with [outline], a white border around the picture;
     * [caption] on top of it all.
     */
    fun compose(src: Bitmap?, crop: Crop, video: VideoSize?, outline: Boolean, inner: Int = SIDE, caption: Caption = Caption()): Bitmap {
        val out = Bitmap.createBitmap(SIDE, SIDE, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val vw = video?.width ?: src?.width ?: 1
        val vh = video?.height ?: src?.height ?: 1
        val (cw, ch) = contentSize(crop.ratio(vw, vh), inner)
        val box = RectF((SIDE - cw) / 2f, (SIDE - ch) / 2f, (SIDE + cw) / 2f, (SIDE + ch) / 2f)
        val edge = edge(inner, outline)
        val radius = radiusFor(cw, ch)
        val inset = RectF(box).apply { inset(edge.inset, edge.inset) }
        c.save()
        c.clipPath(Path().apply { addRoundRect(inset, radius, radius, Path.Direction.CW) })
        if (src != null) {
            val n = crop.norm(vw, vh)
            val from = Rect(
                (n.left * src.width).roundToInt(), (n.top * src.height).roundToInt(),
                (n.right * src.width).roundToInt(), (n.bottom * src.height).roundToInt(),
            )
            c.drawBitmap(src, from, box, Paint(Paint.FILTER_BITMAP_FLAG))
        } else {
            c.drawColor(0xFF1A8F70.toInt())
        }
        c.restore()
        if (outline) c.drawRoundRect(inset, radius, radius, outlinePaint(edge.stroke))
        caption.draw(c, box.top, box.bottom)
        return out
    }

    private fun outlinePaint(w: Float) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = w
        color = Color.WHITE
    }

    /**
     * For the animated encode: a grey mask (cw x ch, white = keep) that rounds the picture's
     * corners via ffmpeg's alphamerge, and a 512x512 overlay with the white outline around the
     * centred picture. The overlay also carries four almost invisible marks in the canvas corners:
     * libwebp trims fully transparent edges from frames, and WhatsApp wants the first frame to
     * cover the whole sticker.
     */
    /**
     * Mask (content size, rounded corners), overlay (512 canvas: outline around the content plus
     * near-invisible corner pixels, so libwebp never trims the first frame below full canvas) and
     * the blink pixel (alternate frames, so a still video still gives distinct frames).
     * The content always fills the canvas on its long axis. Returns the content size. Files are
     * reused when they exist, so name them by content size, outline and [caption] (part of the overlay). Without [outline] the
     * mask covers the whole content box and the overlay holds only the corner marks.
     */
    fun writeAnimAssets(ratio: Float, mask: File, overlay: File, blink: File, outline: Boolean, blinkAlpha: Int = 5, caption: Caption = Caption()): Pair<Int, Int> {
        val (cw, ch) = contentSize(ratio, SIDE)
        if (mask.exists() && overlay.exists() && blink.exists()) return cw to ch
        val edge = edge(SIDE, outline)
        val radius = radiusFor(cw, ch)
        val m = Bitmap.createBitmap(cw, ch, Bitmap.Config.ARGB_8888)
        Canvas(m).apply {
            drawColor(Color.BLACK)
            val r = RectF(0f, 0f, cw.toFloat(), ch.toFloat()).apply { inset(edge.inset, edge.inset) }
            drawRoundRect(r, radius, radius, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE })
        }
        mask.outputStream().use { m.compress(Bitmap.CompressFormat.PNG, 100, it) }
        val o = Bitmap.createBitmap(SIDE, SIDE, Bitmap.Config.ARGB_8888)
        Canvas(o).apply {
            val box = RectF((SIDE - cw) / 2f, (SIDE - ch) / 2f, (SIDE + cw) / 2f, (SIDE + ch) / 2f)
            box.inset(edge.inset, edge.inset)
            if (outline) drawRoundRect(box, radius, radius, outlinePaint(edge.stroke))
            caption.draw(this, (SIDE - ch) / 2f, (SIDE + ch) / 2f)
            val dot = Paint().apply { color = Color.argb(6, 255, 255, 255) }
            for ((x, y) in listOf(0f to 0f, SIDE - 2f to 0f, 0f to SIDE - 2f, SIDE - 2f to SIDE - 2f)) drawRect(x, y, x + 2, y + 2, dot)
        }
        overlay.outputStream().use { o.compress(Bitmap.CompressFormat.PNG, 100, it) }
        val bl = Bitmap.createBitmap(SIDE, SIDE, Bitmap.Config.ARGB_8888)
        Canvas(bl).drawRect(0f, 0f, 2f, 2f, Paint().apply { color = Color.argb(blinkAlpha.coerceIn(1, 5), 255, 255, 255) })
        blink.outputStream().use { bl.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return cw to ch
    }

    /** Static lossy WebP under 100 KB (lowers quality until it fits). */
    fun writeWebp(bmp: Bitmap, out: File) {
        @Suppress("DEPRECATION")
        val format = if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP
        var q = 85
        while (true) {
            val bytes = ByteArrayOutputStream().also { bmp.compress(format, q, it) }.toByteArray()
            if (bytes.size <= MAX_WEBP || q <= 10) {
                out.writeBytes(bytes)
                return
            }
            q -= 10
        }
    }

    /** 96x96 PNG tray icon under 50 KB. */
    fun writeTray(sticker: Bitmap, out: File) {
        var side = 96
        while (true) {
            val small = Bitmap.createScaledBitmap(sticker, side, side, true)
            val bytes = ByteArrayOutputStream().also { small.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
            if (bytes.size <= MAX_TRAY || side <= 32) {
                out.writeBytes(bytes)
                return
            }
            side -= 16
        }
    }
}
