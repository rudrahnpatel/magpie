package app.share2stik.media

import android.graphics.Bitmap
import android.graphics.Canvas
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

/** Frame grabs and the sticker/tray images, drawn with Canvas and encoded by Android. */
object StickerImage {
    private const val SIDE = 512
    private const val OUTLINE = 8f
    private const val RADIUS = 72f
    private const val MAX_WEBP = 100 * 1024
    private const val MAX_TRAY = 50 * 1024

    /** Frame nearest to [timeS], scaled to fit within 720x720. */
    suspend fun frameAt(video: File, timeS: Double): Bitmap? = withContext(Dispatchers.IO) {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(video.absolutePath)
            val us = (timeS * 1_000_000).toLong().coerceAtLeast(0)
            val opt = MediaMetadataRetriever.OPTION_CLOSEST
            if (Build.VERSION.SDK_INT >= 27) r.getScaledFrameAtTime(us, opt, 720, 720) ?: r.getFrameAtTime(us, opt)
            else r.getFrameAtTime(us, opt)
        } catch (e: Exception) {
            null
        } finally {
            runCatching { r.release() }
        }
    }

    fun durationS(video: File): Double? {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(video.absolutePath)
            r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.div(1000.0)
        } catch (e: Exception) {
            null
        } finally {
            runCatching { r.release() }
        }
    }

    /** Centre-crops [src] to a square, rounds the corners and adds a white outline, 512x512. */
    fun compose(src: Bitmap?): Bitmap {
        val out = Bitmap.createBitmap(SIDE, SIDE, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        val inset = OUTLINE / 2
        val box = RectF(inset, inset, SIDE - inset, SIDE - inset)
        val clip = Path().apply { addRoundRect(box, RADIUS, RADIUS, Path.Direction.CW) }
        c.save()
        c.clipPath(clip)
        if (src != null) {
            val side = minOf(src.width, src.height)
            val from = Rect((src.width - side) / 2, (src.height - side) / 2, (src.width + side) / 2, (src.height + side) / 2)
            c.drawBitmap(src, from, RectF(0f, 0f, SIDE.toFloat(), SIDE.toFloat()), Paint(Paint.FILTER_BITMAP_FLAG))
        } else {
            c.drawColor(0xFF1A8F70.toInt())
        }
        c.restore()
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = OUTLINE
            color = 0xFFFFFFFF.toInt()
        }
        c.drawRoundRect(box, RADIUS, RADIUS, stroke)
        return out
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
