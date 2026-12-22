package app.share2stik

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import app.share2stik.media.Aspect
import app.share2stik.media.Caption
import app.share2stik.media.Crop
import app.share2stik.media.EditSettings
import app.share2stik.media.StickerImage
import app.share2stik.media.TextLayer
import app.share2stik.media.VideoSize
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** The words on a sticker, on real pixels, and how they are stored. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class CaptionTest {
    private val side = StickerImage.SIDE
    private val red = Color.rgb(200, 30, 30)
    private val src = Bitmap.createBitmap(720, 720, Bitmap.Config.ARGB_8888).apply { eraseColor(red) }

    private fun still(a: Aspect, c: Caption) = StickerImage.compose(src, Crop(a), VideoSize(720, 720), false, caption = c)

    /** Rows holding white letters. */
    private fun rows(b: Bitmap) = (0 until side).filter { y -> (0 until side).any { b.getPixel(it, y) == Color.WHITE } }

    private fun save(b: Bitmap, name: String) = File("build/captions").apply { mkdirs() }.let { d -> File(d, "$name.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) } }

    private fun one(t: String, x: Float = 0.5f, y: Float = 0.5f, size: Float = 60f) = Caption(listOf(TextLayer(t, x, y, size)))

    @Test
    fun aTextIsDrawnWhereItWasPut() {
        val b = still(Aspect.SQUARE, one("Almost full", y = 0.25f))
        val r = rows(b)
        assertEquals(0.25f * side, (r.first() + r.last()) / 2f, 10f)
        val box = Caption.bounds(TextLayer("Almost full", 0.5f, 0.25f))
        assertTrue(r.first() >= box.top - 2 && r.last() <= box.bottom + 2)
    }

    @Test
    fun aTextNeverLeavesTheCanvas() {
        for (t in listOf("Hi", "Paap no ghado", "wwwww ".repeat(10).trim(), "w".repeat(60), "પાપનો ઘડો", "लगभग भर गया 😂")) for (size in listOf(24f, 60f, 200f))
            for ((x, y) in listOf(0f to 0f, 1f to 1f, 0f to 1f, 0.5f to 0.5f)) {
                val box = Caption.bounds(TextLayer(t, x, y, size))
                assertTrue("$t $size $box", box.left >= 0 && box.top >= 0 && box.right <= side && box.bottom <= side)
            }
        save(still(Aspect.WIDE, Caption(listOf(TextLayer("પાપનો ઘડો", 0.5f, 0.1f), TextLayer("Almost full", 0.2f, 0.9f, 44f), TextLayer("😂", 0.9f, 0.5f, 110f)))), "layers")
    }

    @Test
    fun aFingerFindsTheTextUnderIt() {
        val c = Caption(listOf(TextLayer("Top", y = 0.1f), TextLayer("Bottom", y = 0.9f), TextLayer("")))
        assertEquals(0, c.at(256f, 52f))
        assertEquals(1, c.at(256f, 460f))
        assertEquals(null, c.at(256f, 256f))
        // Both on one spot: the one drawn on top.
        assertEquals(1, Caption(listOf(TextLayer("A"), TextLayer("B"))).at(256f, 256f))
    }

    /** What the screen shows is what's drawn, so a drag starts from there and settling twice changes nothing. */
    @Test
    fun settlingKeepsThePicture() {
        val l = TextLayer("wwwww wwwww wwwww", 1f, 0f, 200f)
        val s = Caption.settled(l)
        assertTrue(s.size < 200f)
        assertEquals(Caption.bounds(l), Caption.bounds(s))
        assertEquals(s, Caption.settled(s))
    }

    @Test
    fun theAnimatedOverlayHoldsTheSameWords() {
        val dir = File("build/captions/anim").apply { deleteRecursively(); mkdirs() }
        val o = File(dir, "overlay.png")
        val c = one("Top", 0.3f, 0.2f)
        StickerImage.writeAnimAssets(1f, File(dir, "m.png"), o, File(dir, "b.png"), false, caption = c)
        assertEquals(rows(still(Aspect.SQUARE, c)), rows(BitmapFactory.decodeFile(o.path)))
    }

    @Test
    fun drawingOnAPictureLeavesTheOriginalAlone() {
        val bare = still(Aspect.SQUARE, Caption())
        val on = one("Hi").drawOn(bare)
        assertTrue(rows(bare).isEmpty() && rows(on).isNotEmpty())
    }

    @Test
    fun noWordsChangeNothing() {
        assertTrue(still(Aspect.SQUARE, one(" \n")).sameAs(still(Aspect.SQUARE, Caption())))
        assertFalse(EditSettings().toJson().has("caption"))
    }

    @Test
    fun storedAndReadBackClean() {
        val s = EditSettings(photo = "photo_0.jpg", hasSound = false, removeBg = true, caption = one("a  b", 0.25f, 0.75f, 80f))
        val back = EditSettings.fromJson(s.toJson())
        assertEquals(one("a b", 0.25f, 0.75f, 80f), back.caption)
        assertTrue(back.removeBg)
        fun read(c: Any) = EditSettings.fromJson(JSONObject().put("caption", c)).caption
        // From a shared file: too many, too long, odd characters, places outside.
        val bad = JSONArray()
        repeat(500) { bad.put(JSONObject().put("text", "x\u0000\ny" + "z".repeat(5000)).put("x", 99).put("y", "NaN").put("size", -4)) }
        val c = read(JSONObject().put("layers", bad))
        assertEquals(Caption.MAX_LAYERS, c.layers.size)
        val l = c.layers[0]
        assertTrue(l.text.length <= Caption.MAX_CHARS && l.text.startsWith("x y"))
        assertEquals(Triple(1f, 0.5f, TextLayer.MIN), Triple(l.x, l.y, l.size))
        assertEquals(Caption(), read("text"))
        assertEquals(Caption(), read(JSONObject().put("layers", 3)))
        // The first version's two fixed texts.
        assertEquals(listOf("Up" to 0.11f, "Down" to 0.89f), read(JSONObject().put("top", "Up").put("bottom", "Down")).layers.map { it.text to it.y })
        assertFalse(Caption.typed("a".repeat(Caption.MAX_CHARS - 1) + "😂").last().isHighSurrogate())
    }
}
