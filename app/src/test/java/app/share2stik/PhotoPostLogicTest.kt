package app.share2stik

import app.share2stik.media.BatchPlan
import app.share2stik.media.InstagramPhoto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotoPostLogicTest {
    @Test
    fun noVideoErrorIsDetected() {
        // The exact stderr of the host run on a photo post.
        val real = "ERROR: [Instagram] Dfv4-SDKXyd: There is no video in this post"
        assertTrue(InstagramPhoto.isNoVideoError(real, "instagram"))
        assertTrue(InstagramPhoto.isNoVideoError(real, null))
        // A photo carousel words it differently; only Instagram links count then.
        val carousel = "WARNING: No video formats found!\nERROR: [Instagram] x: Requested format is not available"
        assertTrue(InstagramPhoto.isNoVideoError(carousel, "instagram"))
        assertFalse(InstagramPhoto.isNoVideoError(carousel, "youtube"))
        assertFalse(InstagramPhoto.isNoVideoError("ERROR: [youtube] abc: Video unavailable", "youtube"))
        assertFalse(InstagramPhoto.isNoVideoError("ERROR: [Instagram] x: login required", "instagram"))
    }

    @Test
    fun imageTypesAreSniffedFromBytes() {
        assertEquals("jpg", InstagramPhoto.sniffImage(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte())))
        assertEquals("png", InstagramPhoto.sniffImage(byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 13, 10, 26, 10)))
        assertEquals("webp", InstagramPhoto.sniffImage("RIFF....WEBPVP8 ".toByteArray(Charsets.ISO_8859_1)))
        assertNull(InstagramPhoto.sniffImage("<html>login</html>".toByteArray()))
        assertNull(InstagramPhoto.sniffImage(ByteArray(0)))
        assertNull(InstagramPhoto.sniffImage("RIFF....WAVEfmt ".toByteArray(Charsets.ISO_8859_1)))
    }

    @Test
    fun onlyInstagramImageHostsAreFetched() {
        assertTrue(InstagramPhoto.allowedUrl("https://scontent-bom2-1.cdninstagram.com/v/a.jpg?stp=x"))
        assertTrue(InstagramPhoto.allowedUrl("https://scontent.xx.fbcdn.net/v/a.jpg"))
        assertFalse(InstagramPhoto.allowedUrl("http://scontent.cdninstagram.com/a.jpg"))
        assertFalse(InstagramPhoto.allowedUrl("https://cdninstagram.com.evil.example/a.jpg"))
        assertFalse(InstagramPhoto.allowedUrl("https://evil.example/cdninstagram.com/a.jpg"))
        assertFalse(InstagramPhoto.allowedUrl("https://u@scontent.cdninstagram.com/a.jpg"))
        assertFalse(InstagramPhoto.allowedUrl("https://scontent.cdninstagram.com:444/a.jpg"))
        assertFalse(InstagramPhoto.allowedUrl("file:///etc/passwd"))
        assertFalse(InstagramPhoto.allowedUrl("not a url"))
    }

    @Test
    fun batchSplitsIntoPacksOf30() {
        // New pack: 7 fit in one; 35 → 30 + 5; 61 → 30 + 30 + 1.
        assertEquals(listOf(7), BatchPlan.split(7, null))
        assertEquals(listOf(30, 5), BatchPlan.split(35, null))
        assertEquals(listOf(30, 30, 1), BatchPlan.split(61, null))
        // Existing pack with 4 free places takes 4, the rest spills.
        assertEquals(listOf(4, 11), BatchPlan.split(15, 4))
        assertEquals(listOf(3), BatchPlan.split(3, 4))
        // A full chosen pack goes straight to a new one.
        assertEquals(listOf(15), BatchPlan.split(15, 0))
        assertEquals(emptyList<Int>(), BatchPlan.split(0, 5))
        assertEquals(15, BatchPlan.split(15, 4).sum())
    }

    @Test
    fun packNames() {
        assertEquals("rewindcartoon", BatchPlan.newPackName("rewindcartoon", 0))
        assertEquals("rewindcartoon 2", BatchPlan.newPackName("rewindcartoon", 1))
        assertEquals("Photos", BatchPlan.newPackName("  ", 0))
        assertEquals("rewindcartoon", BatchPlan.nameFromAuthor(" rewindcartoon\n"))
        assertEquals("Instagram photos", BatchPlan.nameFromAuthor(null))
        assertTrue(BatchPlan.newPackName("x".repeat(200), 11).length <= 60)
    }

    @Test
    fun aSlidesTileSaysWhatWasChosenForIt() {
        val text = app.share2stik.media.Caption(listOf(app.share2stik.media.TextLayer("Hi")))
        assertEquals(null, app.share2stik.ui.SlideLook().label())
        assertEquals(null, app.share2stik.ui.SlideLook(caption = app.share2stik.media.Caption().plusLayer()).label())
        assertEquals("16:9 · Text · Cut", app.share2stik.ui.SlideLook(app.share2stik.media.Crop(app.share2stik.media.Aspect.WIDE), text, true).label())
    }
}
