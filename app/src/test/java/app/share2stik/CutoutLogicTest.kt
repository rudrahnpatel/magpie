package app.share2stik

import app.share2stik.media.CutoutEncode
import app.share2stik.media.MaskCache
import org.junit.Assert.assertEquals
import org.junit.Test

class CutoutLogicTest {
    @Test
    fun maskIndicesCoverTheClipWithSlack() {
        // 2.0 s + 5.0 s at 15 fps: frames 30..105, plus 2 either side.
        assertEquals(28 to 107, MaskCache.indices(2.0, 5.0))
        assertEquals(0 to 77, MaskCache.indices(0.0, 5.0))
    }

    @Test
    fun onlyMissingRunsAreDecoded() {
        assertEquals(listOf(1..3, 7..7, 9..10), MaskCache.runs(listOf(9, 1, 2, 3, 7, 10)))
        assertEquals(emptyList<IntRange>(), MaskCache.runs(emptyList()))
    }

    @Test
    fun maskSizeKeepsShapeEven() {
        assertEquals(360 to 640, MaskCache.maskSize(1080, 1920))
        assertEquals(640 to 360, MaskCache.maskSize(1280, 720))
        assertEquals(320 to 240, MaskCache.maskSize(320, 240)) // never upscaled
    }

    @Test
    fun outlineDilationAlternatesKernels() {
        assertEquals("dilation,dilation=coordinates=90,dilation", CutoutEncode.dilations(3))
        assertEquals(8, CutoutEncode.outlinePx(512))
        assertEquals(6, CutoutEncode.outlinePx(384))
    }
}
