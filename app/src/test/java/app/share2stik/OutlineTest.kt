package app.share2stik

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import app.share2stik.media.Aspect
import app.share2stik.media.Crop
import app.share2stik.media.StickerImage
import app.share2stik.media.VideoSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** The outline switch on real pixels (Robolectric's native Skia), for stills and the animated assets. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class OutlineTest {
    private val side = StickerImage.SIDE
    private val red = Color.rgb(200, 30, 30)
    private val src = Bitmap.createBitmap(720, 720, Bitmap.Config.ARGB_8888).apply { eraseColor(red) }

    private fun still(a: Aspect, outline: Boolean) = StickerImage.compose(src, Crop(a), VideoSize(720, 720), outline)

    private fun edges(cw: Int, ch: Int): List<Pair<Int, Int>> {
        val l = (side - cw) / 2
        val t = (side - ch) / 2
        return listOf(side / 2 to t, side / 2 to t + ch - 1, l to side / 2, l + cw - 1 to side / 2)
    }

    @Test
    fun stillWithoutOutlineRunsToTheEdge() {
        for (a in listOf(Aspect.SQUARE, Aspect.WIDE, Aspect.TALL)) {
            val b = still(a, false)
            val (cw, ch) = StickerImage.contentSize(a.ratio!!, side)
            for ((x, y) in edges(cw, ch)) assertEquals("$a $x,$y", red, b.getPixel(x, y))
            // Rounded corners stay, and nothing white is left anywhere.
            assertEquals(0, Color.alpha(b.getPixel((side - cw) / 2, (side - ch) / 2)))
            for (y in 0 until side) for (x in 0 until side) {
                val p = b.getPixel(x, y)
                if (Color.alpha(p) > 60) assertTrue("$a $x,$y ${Integer.toHexString(p)}", Color.green(p) < 60)
            }
        }
    }

    @Test
    fun stillWithOutlineHasAWhiteRing() {
        for (a in listOf(Aspect.SQUARE, Aspect.WIDE, Aspect.TALL)) {
            val b = still(a, true)
            val (cw, ch) = StickerImage.contentSize(a.ratio!!, side)
            for ((x, y) in edges(cw, ch)) assertEquals("$a $x,$y", Color.WHITE, b.getPixel(x, y))
            assertEquals(0, Color.alpha(b.getPixel((side - cw) / 2, (side - ch) / 2)))
            assertEquals(red, b.getPixel(side / 2, side / 2))
        }
    }

    /** The mask and overlay both animated encoders use. Kept in build/ for the ffmpeg and Rust checks. */
    @Test
    fun animatedAssetsFollowTheSwitch() {
        for (outline in listOf(false, true)) for ((name, ratio) in listOf("square" to 1f, "wide" to 16f / 9f)) {
            val dir = File("build/outline-assets/$name-$outline").apply { deleteRecursively(); mkdirs() }
            val mask = File(dir, "mask.png")
            val overlay = File(dir, "overlay.png")
            val (cw, ch) = StickerImage.writeAnimAssets(ratio, mask, overlay, File(dir, "blink.png"), outline)
            val m = BitmapFactory.decodeFile(mask.path)
            val o = BitmapFactory.decodeFile(overlay.path)
            assertEquals(cw to ch, m.width to m.height)
            for ((x, y) in listOf(cw / 2 to 0, cw / 2 to ch - 1, 0 to ch / 2, cw - 1 to ch / 2)) {
                assertEquals("mask $name $outline", if (outline) 0 else 255, Color.red(m.getPixel(x, y)))
            }
            assertEquals("rounded", 0, Color.red(m.getPixel(0, 0)))
            for ((x, y) in edges(cw, ch)) assertEquals("overlay $name $outline", if (outline) Color.WHITE else 0, o.getPixel(x, y))
            // The marks that keep the first frame full size are always there.
            for ((x, y) in listOf(0 to 0, side - 1 to 0, 0 to side - 1, side - 1 to side - 1)) assertEquals(6, Color.alpha(o.getPixel(x, y)))
        }
    }
}
