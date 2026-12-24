package app.share2stik

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import app.share2stik.core.Core
import app.share2stik.ui.Arrange
import app.share2stik.ui.Lane
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArrangeLogicTest {
    private fun sticker(id: String, of: String? = null) = Core.Sticker(id, "$id.webp", null, emptyList(), null, null, of, 0, null, null, null)

    /** `a` a sticker, `a+x` the copy x of a. */
    private fun pack(id: String, vararg s: String, added: Boolean = false, animated: Boolean = true) = Core.PackEntry(
        Core.Pack(id, "Pack $id", "", false, null, 1, added, animated, s.map { t -> if ('+' in t) sticker(t, t.substringBefore('+')) else sticker(t) }),
        Core.Status(s.size, 0, true, 0, 0, emptyList()),
    )

    private fun many(p: String, n: Int) = Array(n) { "$p$it" }

    @Test
    fun placing() {
        val l = listOf(Lane("A", listOf("a", "b", "c")), Lane("B", listOf("d")), Lane("C", emptyList()))
        fun now(id: String, lane: Int, at: Int) = Arrange.place(l, id, lane, at).joinToString("|") { it.stickers.joinToString("") }
        assertEquals("bca|d|", now("a", 0, 2))
        assertEquals("cab|d|", now("c", 0, 0))
        assertEquals("abc|d|", now("b", 0, 1))
        assertEquals("ac|bd|", now("b", 1, 0))
        assertEquals("ac|db|", now("b", 1, 99))
        assertEquals("abc||d", now("d", 2, 0))
    }

    @Test
    fun copiesFollowTheirOriginal() {
        val packs = listOf(pack("A", "a", "a+1", "a+2"), pack("B", "b", "c"), pack("C", "x", "gone+1", "gone+2"))
        assertEquals(listOf(2, 0, 2), Arrange.lanes(packs).map { Arrange.copies(it, packs) })
        fun copies(a: String, b: String, c: String) = listOf("A" to a, "B" to b, "C" to c).map { (p, s) -> Arrange.copies(Lane(p, s.map { it.toString() }), packs) }
        assertEquals(listOf(0, 0, 2), copies("", "bca", "x"))
        assertEquals(listOf(1, 0, 2), copies("ab", "c", "x"))
        assertEquals(listOf(0, 1, 1), copies("", "ab", "xc"))
    }

    @Test
    fun whatStopsSaving() {
        val full = listOf(pack("A", *many("a", 30)), pack("B", *many("b", 30)))
        val over = Arrange.place(Arrange.lanes(full), "a0", 1, 0)
        assertEquals("“Pack B” has 1 too many: WhatsApp allows 30 stickers in a pack.", Arrange.problem(over, full))
        assertNull(Arrange.problem(Arrange.place(over, "b0", 0, 0), full))

        val sent = listOf(pack("A", "a", "b", "c", added = true), pack("B", "d"))
        assertTrue(Arrange.problem(Arrange.place(Arrange.lanes(sent), "a", 1, 0), sent)!!.contains("“Pack A” is in WhatsApp and needs at least 3 stickers: put 1 more"))
        assertNull(Arrange.problem(Arrange.place(Arrange.lanes(sent), "d", 0, 0), sent))
        val home = listOf(pack("A", "a", "b", "c"), pack("B", "d"))
        assertNull("only WhatsApp needs 3", Arrange.problem(Arrange.place(Arrange.lanes(home), "a", 1, 0), home))
    }

    @Test
    fun theDraftFollowsThePacks() {
        val packs = listOf(pack("A", "a", "b", "c"), pack("B", "d", "e"))
        val draft = Arrange.place(Arrange.lanes(packs), "c", 1, 0)
        assertEquals(draft, Arrange.renew(draft, packs))
        // b was deleted, n is new in B.
        assertEquals(listOf(Lane("A", listOf("a")), Lane("B", listOf("c", "d", "e", "n"))), Arrange.renew(draft, listOf(pack("A", "a", "c"), pack("B", "d", "e", "n"))))
        // A whole pack is gone: what had been dragged there is back in its own.
        val away = Arrange.place(draft, "a", 1, 0)
        assertEquals(listOf(Lane("A", listOf("b", "a", "c"))), Arrange.renew(away, packs.take(1)))
    }

    @Test
    fun onlyPacksOfOneKind() {
        assertTrue(Arrange.possible(listOf(pack("A"), pack("B"))))
        assertFalse(Arrange.possible(listOf(pack("A"), pack("B", animated = false))))
    }

    @Test
    fun savedNoteNamesWhatsApp() {
        val packs = listOf(pack("A", "a", "b", "c", "d", added = true), pack("B", "e", "f", "g", added = true), pack("C"))
        val l = Arrange.lanes(packs)
        assertEquals("Saved. Tap Update in WhatsApp on “Pack A” to see it there.", Arrange.savedNote(Arrange.place(l, "a", 2, 0), packs))
        assertTrue(Arrange.savedNote(Arrange.place(l, "a", 1, 0), packs).contains("the packs you changed"))
    }

    /** 10 px tiles, 2 px apart. */
    @Test
    fun placesInAList() {
        fun box(x: Int, y: Int) = Rect(x * 12f, y * 12f, x * 12f + 10, y * 12f + 10)
        val down = List(5) { it to box(it % 2, it / 2) }
        fun at(x: Float, y: Float, inside: Boolean = false, count: Int = 5) = Arrange.slotAt(Offset(x, y), down, count, row = false, inside)
        assertEquals(3, at(15f, 15f))
        assertEquals("right of the last one", 5, at(15f, 27f))
        assertEquals("under the last row", 5, at(3f, 90f))
        assertEquals("between two, coming from another pack", 0, at(10.5f, 3f))
        assertNull("between two, there already", at(10.5f, 3f, inside = true))
        assertNull("the list goes on below the screen", at(3f, 90f, inside = true, count = 9))
        assertEquals(0, Arrange.slotAt(Offset(50f, 50f), emptyList(), 0, row = false, inside = false))
        val right = List(3) { it + 4 to box(it, 0) }
        assertEquals(6, Arrange.slotAt(Offset(30f, 9f), right, 7, row = true, inside = false))
        assertEquals(7, Arrange.slotAt(Offset(40f, 0f), right, 7, row = true, inside = false))
    }

    @Test
    fun endsPull() {
        fun pull(p: Float) = Arrange.pull(p, 100f, 400f, 50f)
        assertEquals(listOf(0f, 0f, -0.5f, -1f, 0.5f, 1f), listOf(250f, 150f, 125f, 20f, 375f, 999f).map(::pull))
        assertEquals("a small list has a still middle", 0f, Arrange.pull(30f, 0f, 60f, 50f))
    }
}
