package app.share2stik

import app.share2stik.media.SectionInfo
import app.share2stik.media.Sections
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SectionLogicTest {
    @Test
    fun ffmpegTimeBecomesProgress() {
        val line = "frame=  353 fps= 54 q=-1.0 size=    1536KiB time=00:00:05.46 bitrate=2301.8kbits/s speed=0.841x"
        val p = Sections.ffmpegProgress(line, 16.0)!!
        assertEquals(5.46f / 16f, p.fraction!!, 0.001f)
        assertEquals("34% · 5.5 of 16.0 s", p.detail)
        assertEquals(1f, Sections.ffmpegProgress("time=00:01:00.00", 16.0)!!.fraction!!, 0f)
        assertNull(Sections.ffmpegProgress("time=-00:00:00.40 bitrate=N/A", 16.0))
        assertNull(Sections.ffmpegProgress("[download] Destination: x.mp4", 16.0))
    }

    @Test
    fun clockAndLabel() {
        assertEquals("0:00", Sections.clock(0.0))
        assertEquals("1:23", Sections.clock(83.9))
        assertEquals("1:02:03", Sections.clock(3723.0))
        assertEquals("12:03–12:13 of 24:51", SectionInfo(723.0, 733.0, 720.0, 736.0, 1491.0).label())
        assertEquals("12:03–12:13", SectionInfo(723.0, 733.0, 720.0, 736.0, null).label())
    }

    @Test
    fun sectionNumbersForYtDlp() {
        assertEquals("0", Sections.num(0.0))
        assertEquals("297", Sections.num(297.0))
        assertEquals("297.5", Sections.num(297.5))
        assertEquals("12.346", Sections.num(12.3456))
    }
}
