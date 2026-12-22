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
import app.share2stik.media.VideoSize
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

    @Test
    fun bothTextsLeaveTheMiddleFree() {
        val long = "wwwww ".repeat(10).trim()
        for ((name, c) in mapOf("short" to Caption("Paap no ghado", "Almost full"), "long" to Caption(long, long), "gujarati" to Caption("પાપનો ઘડો", "लगभग भर गया 😂"))) {
            val b = still(Aspect.SQUARE, c)
            save(b, name)
            val r = rows(b)
            assertTrue(name, r.isNotEmpty() && r.first() >= 0 && r.none { it in 190..320 })
            // Never cut by the canvas: its outermost columns hold no letters.
            for (y in 0 until side) for (x in listOf(0, 1, side - 2, side - 1)) assertTrue(name, b.getPixel(x, y).let { it == red || Color.alpha(it) < 255 })
        }
    }

    @Test
    fun aWidePictureKeepsItsTextInTheEmptyStrip() {
        val b = still(Aspect.WIDE, Caption(bottom = "Almost full"))
        save(b, "wide")
        val (_, ch) = StickerImage.contentSize(16f / 9f, side)
        val end = (side + ch) / 2
        assertTrue(rows(b).all { it >= end })
        assertEquals(red, b.getPixel(side / 2, end - 10))
    }

    @Test
    fun theAnimatedOverlayHoldsTheSameWords() {
        val dir = File("build/captions/anim").apply { deleteRecursively(); mkdirs() }
        val o = File(dir, "overlay.png")
        val c = Caption("Top", "Bottom")
        StickerImage.writeAnimAssets(1f, File(dir, "m.png"), o, File(dir, "b.png"), false, caption = c)
        assertEquals(rows(still(Aspect.SQUARE, c)), rows(BitmapFactory.decodeFile(o.path)))
    }

    @Test
    fun aCutOutGetsItsTextNextToTheSubject() {
        val b = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
        for (y in 200 until 300) for (x in 0 until side) b.setPixel(x, y, red)
        val r = rows(Caption(bottom = "Hi").drawOn(b))
        assertTrue(r.isNotEmpty() && r.all { it in 300..400 })
    }

    @Test
    fun noWordsChangeNothing() {
        assertTrue(still(Aspect.SQUARE, Caption("  ", "\n")).sameAs(still(Aspect.SQUARE, Caption())))
        assertFalse(EditSettings().toJson().has("caption"))
    }

    @Test
    fun storedAndReadBackClean() {
        val s = EditSettings(photo = "photo_0.jpg", hasSound = false, caption = Caption("a  b", "c"))
        assertEquals(Caption("a b", "c"), EditSettings.fromJson(s.toJson()).caption)
        // From a shared file: anything too long or with odd characters is cut down.
        val bad = JSONObject().put("caption", JSONObject().put("top", "x\u0000\ny" + "z".repeat(5000)).put("bottom", 7))
        val c = EditSettings.fromJson(bad).caption
        assertTrue(c.top.length <= Caption.MAX_CHARS && c.top.startsWith("x y"))
        assertEquals("7", c.bottom)
        assertEquals(Caption(), EditSettings.fromJson(JSONObject().put("caption", "text")).caption)
        assertFalse(Caption.typed("a".repeat(Caption.MAX_CHARS - 1) + "😂").last().isHighSurrogate())
    }
}
