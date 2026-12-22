package app.share2stik.media

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import org.json.JSONObject

/**
 * Text written on a sticker, at its top and bottom: white letters with a black edge, readable on
 * any picture and any chat background. The size fits itself, so there is nothing to set.
 */
data class Caption(val top: String = "", val bottom: String = "") {
    val isEmpty get() = top.isEmpty() && bottom.isEmpty()

    /** As drawn and stored: one line each, no control characters, no spaces around it, never over [MAX_CHARS]. */
    fun clean() = Caption(cleanLine(top), cleanLine(bottom))

    /** Null when there's nothing to store. */
    fun toJson(): JSONObject? = if (isEmpty) null else JSONObject().put("top", top).put("bottom", bottom)

    /**
     * Draws both texts on the 512 canvas whose picture spans [picTop]..[picBottom]. A text goes into
     * the empty strip next to a wide picture as far as it fits, and only then over the picture.
     */
    fun draw(c: Canvas, picTop: Float, picBottom: Float) {
        val t = clean()
        val side = StickerImage.SIDE.toFloat()
        if (t.top.isNotEmpty()) fit(t.top).let { it.draw(c, topY(picTop, it.height)) }
        if (t.bottom.isNotEmpty()) fit(t.bottom).let { it.draw(c, bottomY(picBottom, it.height, side)) }
    }

    /** [draw] for a cut-out, whose picture is whatever isn't transparent. */
    fun drawOn(bmp: Bitmap): Bitmap {
        if (clean().isEmpty) return bmp
        val out = if (bmp.isMutable) bmp else bmp.copy(Bitmap.Config.ARGB_8888, true)
        val w = out.width
        val px = IntArray(w * out.height).also { out.getPixels(it, 0, w, 0, 0, w, out.height) }
        val first = px.indexOfFirst { (it ushr 24) > 32 }
        val last = px.indexOfLast { (it ushr 24) > 32 }
        val rows = if (first < 0) 0 to out.height else first / w to last / w + 1
        draw(Canvas(out), rows.first.toFloat(), rows.second.toFloat())
        return out
    }

    private class Block(val layout: StaticLayout, val paint: TextPaint) {
        val height get() = layout.height
        fun draw(c: Canvas, y: Float) {
            c.save()
            c.translate(PAD_X.toFloat(), y)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = paint.textSize * EDGE
            paint.color = Color.BLACK
            layout.draw(c)
            paint.style = Paint.Style.FILL
            paint.color = Color.WHITE
            layout.draw(c)
            c.restore()
        }
    }

    companion object {
        const val MAX_CHARS = 60
        private const val PAD_X = 14
        /** Room for the black edge between the text and the canvas edge. */
        private const val PAD_Y = 6f
        private const val EDGE = 0.17f
        private const val BIGGEST = 72
        private const val SMALLEST = 28
        /** The most of the canvas one text may take: top and bottom together leave the middle free. */
        const val MAX_HEIGHT = 152

        /** What a text field keeps while typing: a space at the end is still wanted there. */
        fun typed(t: String) = limit(t.map { if (it.isWhitespace() || it.isISOControl()) ' ' else it }.joinToString(""))

        private fun cleanLine(t: String) = limit(typed(t).trim().replace(Regex(" {2,}"), " ")).trim()

        /** The first [MAX_CHARS], without cutting an emoji in half. */
        private fun limit(t: String) = t.take(MAX_CHARS).let { if (it.length < t.length && it.last().isHighSurrogate()) it.dropLast(1) else it }

        fun fromJson(o: JSONObject?) = Caption(o?.optString("top").orEmpty(), o?.optString("bottom").orEmpty()).clean()

        fun topY(picTop: Float, h: Int) = maxOf(PAD_Y, picTop - h - PAD_Y)
        fun bottomY(picBottom: Float, h: Int, side: Float) = minOf(side - h - PAD_Y, picBottom + PAD_Y)

        /** The biggest size at which [t] keeps its words whole and stays within [MAX_HEIGHT]. */
        private fun fit(t: String): Block {
            val width = StickerImage.SIDE - 2 * PAD_X
            var size = BIGGEST
            while (true) {
                val p = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
                    textSize = size.toFloat()
                    typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
                    strokeJoin = Paint.Join.ROUND
                }
                val l = StaticLayout.Builder.obtain(t, 0, t.length, p, width).setAlignment(Layout.Alignment.ALIGN_CENTER)
                    .setIncludePad(false).setLineSpacing(0f, 0.95f).build()
                val whole = t.split(' ').all { p.measureText(it) <= width }
                if (size <= SMALLEST || whole && l.height <= MAX_HEIGHT) return Block(l, p)
                size -= 4
            }
        }
    }
}
