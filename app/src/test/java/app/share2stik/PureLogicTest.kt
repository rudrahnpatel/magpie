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
        assertTrue(Downloader.friendlyError("ERROR: [Instagram] abc: Requested content is not available, rate-limit reached or login required").message.orEmpty().contains("login"))
        assertTrue(Downloader.friendlyError("ERROR: [youtube] x: Sign in to confirm you're not a bot").message.orEmpty().contains("login"))
        assertTrue(Downloader.friendlyError("ERROR: Unsupported URL: https://example.com").message.orEmpty().contains("isn't a video"))
        assertTrue(Downloader.friendlyError("ERROR: [youtube] x: Unable to extract nsig").message.orEmpty().contains("Update yt-dlp"))
        assertEquals("Download failed: boom", Downloader.friendlyError("WARNING: x\nERROR: boom").message)
    }

    @Test
    fun soundMime() {
        assertEquals("audio/ogg", StickerContentProvider.soundMime("a.opus"))
        assertEquals("audio/mp4", StickerContentProvider.soundMime("a.m4a"))
    }
}
