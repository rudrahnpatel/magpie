package app.share2stik

import app.share2stik.media.PhotoImport
import app.share2stik.media.VoiceRecorder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotoSoundLogicTest {
    @Test
    fun meterLevel() {
        assertEquals(0f, VoiceRecorder.levelOf(0), 0f)
        assertEquals(0f, VoiceRecorder.levelOf(-5), 0f)
        assertEquals(1f, VoiceRecorder.levelOf(32767), 1e-6f)
        assertEquals(1f, VoiceRecorder.levelOf(99999), 1e-6f)
        // -50 dB and quieter reads as silence; louder is monotonic.
        assertEquals(0f, VoiceRecorder.levelOf(50), 0f)
        assertTrue(VoiceRecorder.levelOf(1000) < VoiceRecorder.levelOf(8000))
        assertEquals(0.76f, VoiceRecorder.levelOf(8192), 0.01f) // about -12 dB
    }

    @Test
    fun photoSampleSize() {
        assertEquals(1, PhotoImport.sampleSize(1000, 800, 1440))
        assertEquals(1, PhotoImport.sampleSize(2000, 1500, 1440))
        assertEquals(2, PhotoImport.sampleSize(4000, 3000, 1440))
        assertEquals(8, PhotoImport.sampleSize(3000, 12000, 1440))
    }

    @Test
    fun photoScaledSize() {
        assertEquals(1000 to 800, PhotoImport.scaledSize(1000, 800, 1440))
        assertEquals(1440 to 1080, PhotoImport.scaledSize(4000, 3000, 1440))
        assertEquals(810 to 1440, PhotoImport.scaledSize(2160, 3840, 1440))
    }

    @Test
    fun fillersAreDistinctAndFit() {
        val inners = PhotoImport.fillerInners(2)
        assertEquals(3, inners.size) // one spare
        assertEquals(inners.size, inners.toSet().size)
        assertTrue(inners.all { it in 400 until 512 })
    }
}
