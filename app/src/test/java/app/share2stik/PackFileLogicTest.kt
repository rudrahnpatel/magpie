package app.share2stik

import app.share2stik.core.PackFileCore.Committed
import app.share2stik.core.PackFileCore.Opened
import app.share2stik.core.PackFileCore.Pack
import app.share2stik.ui.PackFileLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class PackFileLogicTest {
    private fun opened(vararg exists: Boolean, here: Int = 0, backup: Boolean = true) =
        Opened(backup, 1, null, exists.mapIndexed { i, e -> Pack(i, "P$i", "me", false, 1, e, emptyList()) }, emptyList(), here, 10)

    @Test
    fun existingPacksAreKeptUnlessReplaceIsChosen() {
        val o = opened(true, false, true, here = 5)
        assertEquals(PackFileLogic.Plan(add = 1, replace = 0, keep = 2, over = 0), PackFileLogic.plan(o, setOf(0, 1, 2), false))
        assertEquals(PackFileLogic.Plan(add = 1, replace = 2, keep = 0, over = 0), PackFileLogic.plan(o, setOf(0, 1, 2), true))
        // Only packs that stay as they are: nothing to do.
        assertFalse(PackFileLogic.plan(o, setOf(0, 2), false).allowed)
        assertTrue(PackFileLogic.plan(o, setOf(0), true).allowed)
        assertFalse(PackFileLogic.plan(o, emptySet(), true).allowed)
    }

    @Test
    fun tenPackLimitCountsOnlyNewPacks() {
        val o = opened(true, false, false, here = 9)
        assertEquals(1, PackFileLogic.plan(o, setOf(0, 1, 2), true).over)
        assertTrue(PackFileLogic.plan(o, setOf(0, 1), true).allowed)
        assertTrue(PackFileLogic.plan(opened(true, here = 10), setOf(0), true).allowed)
        assertFalse(PackFileLogic.plan(opened(false, here = 10, backup = false), setOf(0), false).allowed)
    }

    @Test
    fun names() {
        assertEquals("My sounds 1.x", PackFileLogic.fileName("My sounds 1", "x"))
        assertEquals("etcpasswd.x", PackFileLogic.fileName("../../etc/passwd", "x"))
        assertEquals("Stickers.x", PackFileLogic.fileName("...", "x"))
        assertEquals("share2stik-backup-2026-12-22.x", PackFileLogic.fileName("share2stik-backup-2026-12-22", "x"))
    }

    @Test
    fun whichSharesAreLookedAt() {
        for (t in listOf("application/octet-stream", "application/zip", "*/*", null)) assertTrue("$t", PackFileLogic.maybePackFile(t))
        for (t in listOf("text/plain", "image/png", "video/mp4", "VIDEO/mp4")) assertFalse(t, PackFileLogic.maybePackFile(t))
        assertTrue(PackFileLogic.startsLikeZip(byteArrayOf(0x50, 0x4B, 3, 4)))
        assertFalse(PackFileLogic.startsLikeZip(byteArrayOf(-1, -1, -1, -1)))
    }

    @Test
    fun texts() {
        assertEquals("1 KB", PackFileLogic.size(10))
        assertEquals("12.1 MB", PackFileLogic.size(12_725_689))
        assertEquals("2 packs restored, 1 replaced, 3 kept as is.", PackFileLogic.doneMessage(opened(true), Committed(2, 1, 3)))
        assertTrue(PackFileLogic.doneMessage(opened(false, backup = false), Committed(1, 0, 0)).startsWith("“P0” imported"))
    }

    /** The manifest can't read the constant, so this keeps the two in step. */
    @Test
    fun manifestUsesTheCoresExtension() {
        val rust = File("../core/src/pack_file.rs").readText()
        val ext = Regex("FILE_EXT: &str = \"(\\w+)\"").find(rust)!!.groupValues[1]
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue(manifest.contains("android:pathSuffix=\".$ext\"") && manifest.contains("\\\\.$ext\""))
    }
}
