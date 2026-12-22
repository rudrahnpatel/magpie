package app.share2stik

import android.app.Application
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import app.share2stik.core.Core
import app.share2stik.core.Replay
import app.share2stik.core.SectionCore
import app.share2stik.media.Sections
import app.share2stik.ui.ReplayState
import app.share2stik.ui.SectionRequest
import app.share2stik.ui.drawReplay
import app.share2stik.ui.firstWindow
import app.share2stik.ui.replayNote
import kotlinx.coroutines.CompletableDeferred
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ReplayLogicTest {
    /** The core's JSON: [levels] of [step] s each from [from], a peak on each of the points [peaks]. */
    private fun graph(levels: List<Double>, step: Double, vararg peaks: Int, from: Double = 0.0): Replay {
        fun range(a: Double, b: Double) = JSONObject().put("start", a).put("end", b)
        return Replay.of(
            JSONObject().put("step", step)
                .put("points", JSONArray(levels.mapIndexed { i, l -> range(from + i * step, from + (i + 1) * step).put("level", l) }))
                .put("peaks", JSONArray(peaks.map { i -> range(from + i * step, from + (i + 1) * step).put("rise", 0.5).put("window", range(from + i * step - 1.5, from + i * step + 8.5)) })),
        )
    }

    @Test
    fun lineRunsThroughThePointsMiddles() {
        val g = graph(listOf(0.0, 1.0, 0.5), 2.0)
        assertEquals(1f, g.levelAt(3.0)!!, 1e-6f)
        assertEquals(0.5f, g.levelAt(2.0)!!, 1e-6f)
        assertEquals(0.75f, g.levelAt(4.0)!!, 1e-6f)
        assertEquals(0f, g.levelAt(0.0)!!, 0f)
        assertEquals(0.5f, g.levelAt(6.0)!!, 0f)
        assertNull(g.levelAt(6.1))
        assertNull(g.levelAt(-0.1))
    }

    /** The top is drawn where ClipSelector's waveform puts that second: (t - from) / span of the width. */
    @Test
    fun graphLinesUpWithTheTimeline() {
        for ((from, span) in listOf(0.0 to 100.0, 40.0 to 30.0, 55.0 to 30.0)) {
            val w = 600
            val img = ImageBitmap(w, 100)
            CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(img), Size(w.toFloat(), 100f)) {
                drawReplay(graph(List(100) { if (it == 60) 1.0 else 0.0 }, 1.0), from, span, 100f, 100f, Color.White)
            }
            val bmp = img.asAndroidBitmap()
            val top = (0 until w).filter { x -> (0 until 8).any { y -> bmp.getPixel(x, y) ushr 24 > 60 } }
            assertEquals((60.5 - from) / span * w, top.average(), 3.0)
        }
    }

    @Test
    fun nextPeakGoesRoundFromTheBest() {
        val g = graph(List(20) { 0.1 }, 1.0, 12, 4, 17)
        val r = Core.Range(3.0, 8.0)
        var s = ReplayState(g)
        assertEquals(0, s.next()) // opened somewhere else: the best one first
        s = s.copy(peak = 0, range = r)
        assertEquals(1, s.next())
        // Moved by hand: still the next one, never back by itself.
        assertFalse(s.isAt(Core.Range(3.5, 8.5)))
        assertEquals(1, s.next())
        assertEquals(0, s.copy(peak = 2).next())
        assertNull(ReplayState(graph(List(20) { 0.1 }, 1.0)).next())
    }

    @Test
    fun noteSaysWhereAndHowExact() {
        val r = Core.Range(3.0, 8.0)
        val fine = ReplayState(graph(List(20) { 0.1 }, 1.0, 12, 4))
        assertEquals("2 peaks", replayNote(fine, r))
        assertEquals("Peak 2 of 2", replayNote(fine.copy(peak = 1, range = r), r))
        assertEquals("2 peaks", replayNote(fine.copy(peak = 1, range = r), Core.Range(4.0, 9.0)))
        val coarse = ReplayState(graph(List(20) { 0.1 }, 6.35, 12))
        assertEquals("1 peak · approximate", replayNote(coarse, r))
        assertEquals("1 peak", replayNote(coarse, Core.Range(0.0, 10.0)))
        assertEquals("At the peak · approximate", replayNote(coarse.copy(peak = 0, range = r), r))
        assertEquals("Nothing stands out here", replayNote(ReplayState(graph(List(20) { 0.1 }, 1.0)), r))
    }

    @Test
    fun pickerOpensOnTheBestPeakUnlessToldWhere() {
        val g = graph(List(100) { 0.1 }, 6.0, 50, 20)
        fun first(last: Sections.Choice.Window? = null, link: Double? = null, suggest: Boolean = true, replay: Replay? = g) =
            firstWindow(SectionRequest("u", SectionCore.Probe("t", 600.0, false, null, 1, null, true, replay), link, last, suggest, CompletableDeferred()))
        assertEquals(298.5 to 308.5, first())
        assertEquals(83.0 to null, first(link = 83.0))
        assertEquals(10.0 to 20.0, first(last = Sections.Choice.Window(10.0, 20.0), link = 83.0))
        assertEquals(0.0 to null, first(suggest = false))
        assertEquals(0.0 to null, first(replay = null))
        assertTrue(first(replay = graph(List(100) { 0.1 }, 6.0)) == 0.0 to null)
    }
}
