package app.share2stik.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.roundToInt

/** Reads a picked/shared photo once (share grants don't last), upright and at most [MAX_SIDE] px. */
object PhotoImport {
    const val MAX_SIDE = 1440

    suspend fun load(ctx: Context, uri: Uri): Bitmap = withContext(Dispatchers.IO) {
        val bmp = if (Build.VERSION.SDK_INT >= 28) {
            // ImageDecoder applies EXIF orientation itself.
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(ctx.contentResolver, uri)) { d, info, _ ->
                val (w, h) = scaledSize(info.size.width, info.size.height, MAX_SIDE)
                d.setTargetSize(w, h)
                d.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }
        } else legacy(ctx, uri)
        if (bmp.config == Bitmap.Config.ARGB_8888) bmp else bmp.copy(Bitmap.Config.ARGB_8888, false)
    }

    private fun legacy(ctx: Context, uri: Uri): Bitmap {
        val cr = ctx.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        if (bounds.outWidth <= 0) throw IllegalArgumentException("This file isn't a picture share2stik can read.")
        val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight, MAX_SIDE) }
        val raw = cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            ?: throw IllegalArgumentException("Couldn't open the picture.")
        val orientation = runCatching {
            cr.openInputStream(uri)?.use { ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL) }
        }.getOrNull() ?: ExifInterface.ORIENTATION_NORMAL
        val m = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { m.postRotate(90f); m.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_TRANSVERSE -> { m.postRotate(270f); m.postScale(-1f, 1f) }
        }
        val (w, h) = scaledSize(raw.width, raw.height, MAX_SIDE)
        if (w != raw.width) m.preScale(w.toFloat() / raw.width, h.toFloat() / raw.height)
        return if (m.isIdentity) raw else Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
    }

    /** Largest power-of-two subsample that keeps the long side at least [maxSide] (exact fit is done by scaling). */
    fun sampleSize(w: Int, h: Int, maxSide: Int): Int {
        var s = 1
        while (max(w, h) / (s * 2) >= maxSide) s *= 2
        return s
    }

    /** [w]x[h] shrunk (never grown) so the long side is at most [maxSide], keeping the shape. */
    fun scaledSize(w: Int, h: Int, maxSide: Int): Pair<Int, Int> {
        val long = max(w, h)
        if (long <= maxSide) return w to h
        val k = maxSide.toDouble() / long
        return (w * k).roundToInt().coerceAtLeast(1) to (h * k).roundToInt().coerceAtLeast(1)
    }

    /**
     * Quick-add fillers for a photo have no neighbouring frames. Each filler is the same full-size
     * sticker with a near-invisible 2x2 mark (alpha 6) in a different canvas corner, so the files
     * are distinct but the picture still fills the canvas (shrinking them looked smaller in
     * WhatsApp). Returns the mark corners (x, y), one spare.
     */
    fun fillerMarks(count: Int, side: Int = StickerImage.SIDE): List<Pair<Int, Int>> =
        listOf(0 to 0, side - 2 to 0, 0 to side - 2, side - 2 to side - 2).take((count + 1).coerceIn(0, 4))

    /** A copy of the sticker picture [base] with the filler mark at ([x], [y]). */
    fun marked(base: Bitmap, x: Int, y: Int): Bitmap = base.copy(Bitmap.Config.ARGB_8888, true).also {
        android.graphics.Canvas(it).drawRect(x.toFloat(), y.toFloat(), x + 2f, y + 2f,
            android.graphics.Paint().apply { color = android.graphics.Color.argb(6, 255, 255, 255) })
    }
}
