package app.share2stik

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import app.share2stik.core.Core
import app.share2stik.ui.Palette
import app.share2stik.ui.packLine
import app.share2stik.ui.packNote
import app.share2stik.ui.pasteProblem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The palette stays readable when it's tuned (WCAG AA), and the home screen's short texts. */
class LookTest {
    private fun contrast(a: Color, b: Color): Float {
        val (hi, lo) = listOf(a.luminance(), b.luminance()).sortedDescending()
        return (hi + 0.05f) / (lo + 0.05f)
    }

    @Test
    fun textAndControlsAreReadable() = with(Palette) {
        for (ground in listOf(Ground, Lowest, Low, Container, High, Highest)) {
            for (ink in listOf(White, Quiet, Teal, BlueText, Red)) assertTrue("$ink on $ground", contrast(ink, ground) >= 4.5f)
            assertTrue("line on $ground", contrast(Line, ground) >= 3f)
        }
        assertTrue(contrast(OnTeal, Teal) >= 4.5f)
        assertTrue(contrast(OnTealDeep, TealDeep) >= 4.5f)
        assertTrue("the tick in the In WhatsApp badge", contrast(White, Blue) >= 3f)
    }

    @Test
    fun pasteSaysWhatIsWrong() {
        val link = { t: String -> "http" in t }
        assertTrue(pasteProblem("  ", link)!!.startsWith("Nothing copied"))
        assertTrue(pasteProblem("milk, eggs", link)!!.startsWith("There's no video link"))
        assertNull(pasteProblem("look https://youtu.be/x", link))
    }

    @Test
    fun packsSayWhatTheyHoldAndNeed() {
        fun entry(count: Int, copies: Int, needs: Int = 0, issues: List<String> = emptyList()) = Core.PackEntry(
            Core.Pack("p", "P", "P", false, null, 1, false, true, emptyList()), Core.Status(count, copies, needs == 0 && issues.isEmpty(), needs, 30, issues),
        )
        assertEquals("Animated · 1 sticker + 2 copies", packLine(entry(3, 2)))
        assertEquals("Animated · 4 stickers", packLine(entry(4, 0)))
        assertNull(packNote(entry(4, 0).status))
        assertEquals("WhatsApp needs 3 stickers in a pack: 2 more to go.", packNote(entry(1, 0, needs = 2).status))
        assertEquals("Too big", packNote(entry(3, 0, issues = listOf("Too big")).status))
    }
}
