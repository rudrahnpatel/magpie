package app.share2stik.media

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.LruCache
import org.json.JSONArray
import org.json.JSONObject

/** One text on the 512 canvas: its centre as fractions of the canvas, its letters' [size] in canvas px. */
data class TextLayer(val text: String, val x: Float = 0.5f, val y: Float = 0.5f, val size: Float = SIZE) {
    companion object {
        const val SIZE = 60f
        const val MIN = 24f
        const val MAX = 200f
    }
}

/**
 * The texts on a sticker, each moved and sized on its own: white letters with a black edge, readable
 * on any picture and any chat background. Places are on the sticker's canvas, not on the picture, so
 * a text can sit in the empty strip next to a wide one. It never leaves the canvas: WhatsApp would cut it.
 */
data class Caption(val layers: List<TextLayer> = emptyList()) {
    val isEmpty get() = layers.isEmpty()

    /** As drawn and stored: no empty ones, no control characters, everything within its limits. */
    fun clean() = Caption(
        layers.mapNotNull { l ->
            val t = limit(typed(l.text).trim().replace(Regex(" {2,}"), " ")).trim()
            if (t.isEmpty()) null else TextLayer(t, frac(l.x), frac(l.y), size(l.size))
        }.take(MAX_LAYERS),
    )

    /** All of it as one line, null without words. */
    fun words(): String? = clean().layers.joinToString(" ") { it.text }.ifEmpty { null }

    /** Null when there's nothing to store. */
    fun toJson(): JSONObject? = if (isEmpty) null else JSONObject().put("layers", JSONArray().also { a ->
        layers.forEach { a.put(JSONObject().put("text", it.text).put("x", it.x.toDouble()).put("y", it.y.toDouble()).put("size", it.size.toDouble())) }
    })

    /** A new empty text where there's likely room: bottom, then top, then the middle. */
    fun plusLayer() = Caption(layers + TextLayer("", y = listOf(0.89f, 0.11f, 0.5f, 0.7f)[layers.size.coerceAtMost(3)]))

    fun with(i: Int, f: (TextLayer) -> TextLayer) = Caption(layers.mapIndexed { k, l -> if (k == i) f(l) else l })

    fun draw(c: Canvas) = clean().layers.forEach { l -> block(l).let { b -> b.draw(c, place(l, b)) } }

    /** A copy of [bmp] with the texts on it; [bmp] itself when there are none. */
    fun drawOn(bmp: Bitmap): Bitmap = if (clean().isEmpty) bmp else bmp.copy(Bitmap.Config.ARGB_8888, true).also { draw(Canvas(it)) }

    /** The topmost text at a point of the canvas ([slack] px around it count too), or null. */
    fun at(px: Float, py: Float, slack: Float = 18f): Int? = layers.indices.lastOrNull { i ->
        layers[i].text.isNotBlank() && bounds(layers[i]).apply { inset(-slack, -slack) }.contains(px, py)
    }

    private class Block(val layout: StaticLayout, val paint: TextPaint) {
        val width = (0 until layout.lineCount).maxOf { layout.getLineWidth(it) }
        val height get() = layout.height.toFloat()
        fun draw(c: Canvas, at: RectF) {
            c.save()
            // The lines are centred in the full width: only the words' own box counts.
            c.translate(at.centerX() - layout.width / 2f, at.top)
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
        const val MAX_LAYERS = 4
        /** Between a text and the canvas edge: the black edge of the biggest letters needs it. */
        private const val PAD = 8f
        private const val EDGE = 0.17f
        private const val WIDTH = StickerImage.SIDE - 28

        /** What a text field keeps while typing: a space at the end is still wanted there. */
        fun typed(t: String) = limit(t.map { if (it.isWhitespace() || it.isISOControl()) ' ' else it }.joinToString(""))

        /** The first [MAX_CHARS], without cutting an emoji in half. */
        private fun limit(t: String) = t.take(MAX_CHARS).let { if (it.length < t.length && it.last().isHighSurrogate()) it.dropLast(1) else it }

        private fun frac(v: Float) = if (v.isFinite()) v.coerceIn(0f, 1f) else 0.5f
        private fun size(v: Float) = if (v.isFinite()) v.coerceIn(TextLayer.MIN, TextLayer.MAX) else TextLayer.SIZE

        fun fromJson(o: JSONObject?): Caption {
            val a = o?.optJSONArray("layers") ?: return old(o)
            return Caption((0 until minOf(a.length(), MAX_LAYERS)).mapNotNull { a.optJSONObject(it) }.map {
                TextLayer(it.optString("text"), it.optDouble("x", 0.5).toFloat(), it.optDouble("y", 0.5).toFloat(), it.optDouble("size", TextLayer.SIZE.toDouble()).toFloat())
            }).clean()
        }

        /** Stickers from the first version with text had one at the top and one at the bottom. */
        private fun old(o: JSONObject?) = Caption(listOf(TextLayer(o?.optString("top").orEmpty(), y = 0.11f), TextLayer(o?.optString("bottom").orEmpty(), y = 0.89f))).clean()

        /** The words' box on the canvas, moved inside it when the wanted place would cut them. */
        fun bounds(l: TextLayer): RectF = place(l, block(l))

        /** The size [l] is really drawn at: smaller than asked when its words wouldn't fit. */
        fun drawnSize(l: TextLayer): Float = block(l).paint.textSize

        /** [l] with its place and size as drawn, so the next drag starts from what's seen. */
        fun settled(l: TextLayer): TextLayer = bounds(l).let { l.copy(x = it.centerX() / StickerImage.SIDE, y = it.centerY() / StickerImage.SIDE, size = drawnSize(l)) }

        private fun place(l: TextLayer, b: Block): RectF {
            val side = StickerImage.SIDE.toFloat()
            fun mid(v: Float, len: Float) = if (len + 2 * PAD >= side) side / 2 else (v * side).coerceIn(PAD + len / 2, side - PAD - len / 2)
            val cx = mid(l.x, b.width)
            val cy = mid(l.y, b.height)
            return RectF(cx - b.width / 2, cy - b.height / 2, cx + b.width / 2, cy + b.height / 2)
        }

        private val blocks = LruCache<Pair<String, Float>, Block>(24)

        /** The biggest size up to the wanted one at which the words stay whole and on the canvas. */
        @Synchronized
        private fun block(l: TextLayer): Block {
            val key = l.text to l.size
            blocks.get(key)?.let { return it }
            var size = size(l.size)
            while (true) {
                val p = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
                    textSize = size
                    typeface = Typeface.create("sans-serif-black", Typeface.BOLD)
                    strokeJoin = Paint.Join.ROUND
                }
                val y = StaticLayout.Builder.obtain(l.text, 0, l.text.length, p, WIDTH).setAlignment(Layout.Alignment.ALIGN_CENTER)
                    .setIncludePad(false).setLineSpacing(0f, 0.95f).build()
                // The lines as laid out count too: Gujarati and Hindi can come out wider than they measure.
                val fits = y.height <= StickerImage.SIDE - 2 * PAD && (0 until y.lineCount).all { y.getLineWidth(it) <= WIDTH } &&
                    l.text.split(' ').all { p.measureText(it) <= WIDTH }
                if (size <= TextLayer.MIN || fits) {
                    return Block(y, p).also { blocks.put(key, it) }
                }
                size = (size - 2).coerceAtLeast(TextLayer.MIN)
            }
        }
    }
}
