package app.share2stik

import app.share2stik.media.Downloader
import app.share2stik.wa.StickerContentProvider
import app.share2stik.wa.WhatsApp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PureLogicTest {
    @Test
    fun ytDlpStateOnlyCountsForItsOwnFile() {
        val y = app.share2stik.media.YtDlp
        assertTrue(y.stateFits(3_170_726, 3_170_726))
        assertFalse("settings from another install", y.stateFits(3_080_686, 3_170_726))
        assertFalse("saved before the size was kept", y.stateFits(0, 3_170_726))
        assertFalse("no yt-dlp unpacked yet", y.stateFits(0, 0))
    }

    @Test
    fun whatsAppVersionGate() {
        assertTrue(WhatsApp.tooOldForSounds("2.25.30.12"))
        assertTrue(WhatsApp.tooOldForSounds("2.26.48.9"))
        assertFalse(WhatsApp.tooOldForSounds("2.26.48.10"))
        assertFalse(WhatsApp.tooOldForSounds("2.26.50.2"))
        assertFalse(WhatsApp.tooOldForSounds("2.27.1.0-beta"))
        assertFalse(WhatsApp.tooOldForSounds(null))
    }

    @Test
    fun downloadErrorsAreReadable() {
        fun msg(e: String) = Downloader.friendlyError(e).message!!
        // Outdated yt-dlp's Instagram message is a refusal, not a login wall: suggest an update.
        val rl = Downloader.friendlyError("ERROR: [Instagram] abc: Requested content is not available, rate-limit reached or login required")
        assertTrue(rl.suggestUpdate)
        assertFalse(rl.networkHint)
        assertTrue(msg("ERROR: [youtube] x: Sign in to confirm you're not a bot").contains("login"))
        assertTrue(msg("ERROR: Unsupported URL: https://example.com").contains("isn't a video"))
        assertTrue(msg("ERROR: [youtube] x: Unable to extract nsig").contains("Update yt-dlp"))
        assertEquals("Download failed: boom", msg("WARNING: x\nERROR: boom"))
        // Network errors never claim a login is needed.
        val net = Downloader.friendlyError("ERROR: [Instagram] x: Unable to download webpage: <urlopen error timed out>")
        assertTrue(net.networkHint)
        assertFalse(net.message!!.contains("login"))
        assertTrue(Downloader.friendlyError("ERROR: <urlopen error [Errno 101] Network is unreachable>").networkHint)
    }

    /** The sticker picture always fills the 512 canvas on its long axis, whatever the detail. */
    @Test
    fun contentFillsTheCanvas() {
        val side = app.share2stik.media.StickerImage.SIDE
        val expect = mapOf(
            app.share2stik.media.Aspect.SQUARE to (512 to 512),
            app.share2stik.media.Aspect.WIDE to (512 to 288),
            app.share2stik.media.Aspect.STANDARD to (512 to 384),
            app.share2stik.media.Aspect.TALL to (384 to 512),
        )
        for ((a, wh) in expect) {
            assertEquals(a.label, wh, app.share2stik.media.StickerImage.contentSize(a.ratio!!, side))
        }
        // Full: a 9:16 video fills the height.
        assertEquals(288 to 512, app.share2stik.media.StickerImage.contentSize(720f / 1280f, side))
        // The normal ladder keeps detail 320+ and q25+; only the "soft" tail (the editor warns) goes lower.
        val l = app.share2stik.media.AnimatedSticker.ladder
        val soft = app.share2stik.media.AnimatedSticker.SOFT
        assertTrue(l.take(soft).all { it.detail >= 320 && it.q >= 25 })
        assertTrue(l.drop(soft).all { it.detail < 320 || it.q < 25 })
    }

    /** The crop editor shows the whole frame and the crop box maps onto it 1:1. */
    @Test
    fun cropPreviewFitsAndMaps() {
        val si = app.share2stik.media.StickerImage
        // Portrait 9:16 in a 434 x 300 box: height-bound, nothing cut off.
        val (pw, ph) = si.fitInside(434f, 300f, 1080f / 1920f)
        assertEquals(300f, ph, 0.01f); assertEquals(168.75f, pw, 0.01f)
        // Landscape 16:9 in the same box: width-bound.
        val (lw, lh) = si.fitInside(434f, 300f, 16f / 9f)
        assertEquals(434f, lw, 0.01f); assertEquals(244.125f, lh, 0.01f)
        // Narrow phone: portrait still fits.
        val (nw, nh) = si.fitInside(300f, 300f, 9f / 16f)
        assertTrue(nw <= 300f && nh <= 300f)
    }

    @Test
    fun soundMime() {
        assertEquals("audio/ogg", StickerContentProvider.soundMime("a.opus"))
        assertEquals("audio/mp4", StickerContentProvider.soundMime("a.m4a"))
    }

    /** Auto picks the smoothest fps whose fitted quality meets its floor (50 above 16 fps, 40 above 9). */
    @Test
    fun autoUsesQualityFloorPerFps() {
        val a = app.share2stik.media.AnimatedSticker
        assertEquals(50, a.qFloor(25)); assertEquals(50, a.qFloor(20)); assertEquals(40, a.qFloor(15)); assertEquals(40, a.qFloor(10))
        assertEquals(485 * 1024, a.TARGET) // 0.97 x 500 KB
        // Bytes per frame = 100 x q at every detail: 5 s fits q37 at 25 fps, q47 at 20 fps, q63 at 15 fps.
        val bpf = listOf(512, 384, 192).flatMap { d -> listOf(75, 45, 5).map { q -> (d to q) to 100.0 * q } }.toMap()
        val m = app.share2stik.media.AnimatedSticker.Model("t", bpf)
        assertEquals(30, a.ladder[m.pick(25, 5.0)!!].q)
        assertEquals(40, a.ladder[m.pick(20, 5.0)!!].q)
        assertEquals(2, m.autoStop(5.0)) // 15 fps at q60, not 20 fps at q40
        // A short clip fits q75 at 25 fps.
        assertEquals(0, m.autoStop(1.0))
    }

    @Test
    fun nativeAutoFollowsRealQuality() {
        val a = app.share2stik.media.AnimatedSticker
        fun r(fps: Int, q: Int, detail: Int = 512) = app.share2stik.media.AnimatedSticker.Result(
            java.io.File("x"), fps, app.share2stik.media.AnimatedSticker.Rung(q, detail), 1, 2, 5000, native = true,
        )
        // 25 fps (floor 50) misses, 20 fps (floor 50) misses, 15 fps (floor 40) makes it.
        val res = mapOf(0 to r(25, 30), 1 to r(20, 45), 2 to r(15, 41), 3 to r(12, 60))
        assertEquals(2, a.nativeAutoStop(res))
        // A smoother stop not finished yet: undecided.
        assertEquals(null, a.nativeAutoStop(res - 1))
        // A picture softened below detail 384 doesn't count as meeting the floor.
        assertEquals(3, a.nativeAutoStop(res + (2 to r(15, 41, detail = 320))))
        // Stops that couldn't fit at all are skipped, not waited for.
        assertEquals(2, a.nativeAutoStop(res - 0 - 1, failed = setOf(0, 1)))
        assertEquals(null, a.nativeAutoStop(mapOf(0 to r(25, 10), 1 to r(20, 10), 2 to r(15, 10), 3 to r(12, 10), 4 to r(10, 10))))
    }
}
