package app.share2stik

import android.app.Application
import app.share2stik.core.Core
import app.share2stik.media.Aspect
import app.share2stik.media.Crop
import app.share2stik.media.CutModel
import app.share2stik.media.EditSettings
import app.share2stik.media.EditSource
import app.share2stik.media.OldMake
import app.share2stik.media.VideoSize
import app.share2stik.ui.EditWay
import app.share2stik.ui.editWay
import app.share2stik.ui.fillersNeeded
import app.share2stik.ui.oldClipNote
import app.share2stik.ui.parseEmojis
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class EditLogicTest {
    private fun again(s: EditSettings) = EditSettings.fromJson(JSONObject(s.toJson().toString()))

    @Test
    fun settingsRoundTrip() {
        val video = EditSettings(
            start = 5.0, end = 9.75, frame = 6.5, crop = Crop(Aspect.FULL, 0.4f, 0.6f, 0.55f, 0.8f), animated = true, fps = 15,
            removeBg = true, cutModel = CutModel.ANY, outline = true, origin = 13.25,
        )
        assertEquals(video, again(video))
        val photo = EditSettings(photo = "photo_3.webp", hasSound = false, crop = Crop(Aspect.TALL, 0.5f, 0.3f, 0.7f))
        assertEquals(photo, again(photo))
        for (i in listOf(25, 20, 15, 12, 10).indices) assertEquals(i, EditSettings(fps = listOf(25, 20, 15, 12, 10)[i]).motionStop)
    }

    @Test
    fun settingsSurviveDamage() {
        assertEquals(EditSettings(outline = true), EditSettings.fromJson(JSONObject()))
        // The name becomes a path, so nothing but the app's own names gets through.
        for (bad in listOf("../../packs.json", "photo_1.webp/../x", "/etc/passwd", "photo_1.exe")) {
            assertNull(EditSettings.fromJson(JSONObject().put("photo", bad)).photo)
        }
        val s = EditSettings.fromJson(JSONObject("""{"start_s":9,"end_s":2,"crop":{"aspect":"HEX","cx":7,"scale":-1,"free":900},"cut_model":"X"}"""))
        assertEquals(9.0, s.end, 0.0)
        assertEquals(Crop(Aspect.SQUARE, 1f, 0.5f, Crop.MIN_SCALE), s.crop)
    }

    @Test
    fun shiftingKeepsTheOriginalsTimes() {
        val s = EditSettings(start = 18.0, end = 23.0, frame = 19.0, origin = 100.0).shifted(13.0)
        assertEquals(listOf(5.0, 10.0, 6.0, 113.0), listOf(s.start, s.end, s.frame, s.origin))
    }

    @Test
    fun oldStickersStillKnowTheirCrop() {
        for (c in listOf(Crop(), Crop(Aspect.FULL, 0.25f, 0.75f, 0.5f, 1.3f), Crop(Aspect.WIDE, 0.123456f, 1.0E-4f, 1f))) {
            assertEquals(c, OldMake.parseCrop(c.toString()))
        }
        // Written before free dragging existed.
        assertEquals(Crop(Aspect.TALL, 0.5f, 0.4f, 0.9f), OldMake.parseCrop("Crop(aspect=TALL, cx=0.5, cy=0.4, scale=0.9)"))
        for (bad in listOf(null, "", "Crop(aspect=HEX, cx=0.5, cy=0.4, scale=0.9)", "Crop(aspect=TALL, cx=5, cy=0.4, scale=0.9)")) assertNull(OldMake.parseCrop(bad))
        assertEquals(OldMake(null, null, null), OldMake.of(null))
        assertEquals(OldMake(null, 2.5, null), OldMake.of(JSONObject().put("frame_s", 2.5)))
    }

    @Test
    fun sourceKeepsFiveSecondsEachSide() {
        assertEquals(Core.Range(13.0, 28.0), EditSource.window(18.0, 23.0, 60.0))
        assertEquals(Core.Range(0.0, 8.0), EditSource.window(1.0, 3.0, 60.0))
        assertEquals(Core.Range(5.0, 12.0), EditSource.window(10.0, 12.0, 12.0))
        assertTrue(EditSource.window(20.0, 30.0, 60.0).length <= EditSource.MAX_S)
    }

    @Test
    fun streamCopyOnlyWhenItIsExact() {
        val out = """
            Input #0, mov,mp4,m4a,3gp,3g2,mj2, from 'media.mp4':
              Duration: 00:00:42.10, start: 0.000000, bitrate: 1200 kb/s
              Stream #0:0[0x1](und): Video: h264 (High) (avc1 / 0x31637661), yuv420p, 720x1280, 1100 kb/s
            #tb 0: 1/12800
            0,     153088,     154112,      512,     9000, 0x1a2b3c4d
        """.trimIndent()
        val p = EditSource.parseProbe(out)
        assertNotNull(p)
        assertEquals(154112 / 12800.0, p!!.keyS, 1e-9)
        val size = VideoSize(720, 1280)
        val w = Core.Range(13.0, 28.0)
        assertNull(EditSource.copyProblem(p, size, w))
        assertNotNull(EditSource.copyProblem(p, VideoSize(1080, 1920), w))
        assertNotNull(EditSource.copyProblem(p.copy(startS = 0.2), size, w))
        assertNotNull(EditSource.copyProblem(p.copy(mp4 = false), size, w))
        assertNotNull(EditSource.copyProblem(p.copy(kbps = 9000), size, w))
        assertNotNull(EditSource.copyProblem(p.copy(keyS = 7.9), size, w)) // over 20 s
        assertNotNull(EditSource.copyProblem(null, size, w))
        assertNull(EditSource.parseProbe("garbage"))
    }

    @Test
    fun waysToEdit() {
        assertEquals(EditWay.PROJECT, editWay(true, null, "photo"))
        assertEquals(EditWay.LINK, editWay(false, "https://x", "animated"))
        assertEquals(EditWay.LINK, editWay(false, "https://x", null))
        assertEquals(EditWay.PICK, editWay(false, null, "still"))
        assertEquals(EditWay.NONE, editWay(false, "https://the-sound", "photo"))
        assertTrue(oldClipNote(true, true, true).contains("old crop back"))
        assertTrue(oldClipNote(false, true, false).contains("repeats"))
        assertTrue(oldClipNote(false, false, false).contains("wasn't found"))
        assertTrue(oldClipNote(false, false, true, part = true).contains("part you picked"))
    }

    @Test
    fun emojiPicking() {
        assertEquals(emptyList<String>(), app.share2stik.ui.pickedEmojis(listOf("🔊", "🔁")))
        val three = listOf("😂", "😡", "🔥")
        assertEquals(three, three.fold(emptyList<String>()) { p, e -> app.share2stik.ui.toggleEmoji(p, e) })
        assertEquals("a fourth is ignored", three, app.share2stik.ui.toggleEmoji(three, "💀"))
        assertEquals(listOf("😂", "🔥"), app.share2stik.ui.toggleEmoji(three, "😡"))
    }

    /** A Quick-add copy is edited from its original's name, link and emoji, and leaves the original alone. */
    @Test
    fun aCopyIsEditedAsItsOwnSticker() {
        val main = Core.Sticker("s_1", "s_1.webp", "s_1.opus", listOf("🔥"), "t", "Clip", null, 2000, "https://x", JSONObject("""{"kind":"animated","fps":15}"""), null)
        val copy = main.copy(id = "v_1", imageFile = "v_1.webp", emojis = listOf("🔥", "🔁"), title = "Clip (variant 1)", variantOf = "s_1")
        val e = Core.PackEntry(Core.Pack("pack_1", "P", "P", true, null, 1, false, true, listOf(main, copy)), Core.Status(2, 1, false, 1, 29, emptyList()))
        val t = app.share2stik.ui.EditTarget.of(e, copy, null)
        assertTrue(t.copy)
        assertEquals(listOf("v_1", "Clip", "https://x", listOf("🔥"), 0), listOf(t.stickerId, t.title, t.sourceUrl, t.emojis, t.fillers))
        assertEquals("a copy isn't tagged on its own", listOf("s_1"), app.share2stik.ui.taggable(e.pack).map { it.id })
        assertEquals(emptyList<String>(), app.share2stik.ui.untagged(e.pack))
        assertEquals(listOf("s_1"), app.share2stik.ui.untagged(e.pack.copy(stickers = listOf(main.copy(emojis = listOf("🔊")), copy))))
        val o = app.share2stik.ui.EditTarget.of(e, main, null)
        assertFalse(o.copy)
        assertEquals(1, o.fillers)
    }

    /** Imported and restored stickers come without a project, some without a link or a record. */
    @Test
    fun restoredStickersOpenLikeOldOnes() {
        fun sticker(url: String?, encode: JSONObject?) = Core.Sticker("s_1", "s_1.webp", "s_1.opus", listOf("😂"), "t", "t", null, 5000, url, encode, null)
        fun entry(s: Core.Sticker) = Core.PackEntry(
            Core.Pack("pack_1", "P", "P", false, null, 1, false, true, listOf(s)), Core.Status(1, 0, false, 2, 29, emptyList()),
        )
        val full = sticker("https://x", JSONObject("""{"kind":"animated","fps":15,"cutout":true,"crop":"Crop(aspect=TALL, cx=0.5, cy=0.4, scale=0.9, free=null)"}"""))
        assertEquals(EditWay.LINK, full.editWay())
        val t = app.share2stik.ui.EditTarget.of(entry(full), full, null, again = true)
        assertNull(t.settings)
        assertNull(t.sourceId)
        assertTrue(t.cutout)
        assertEquals(OldMake(Crop(Aspect.TALL, 0.5f, 0.4f, 0.9f), null, 15), t.old)
        val bare = sticker(null, null)
        assertEquals(EditWay.PICK, bare.editWay())
        assertEquals(OldMake(null, null, null), app.share2stik.ui.EditTarget.of(entry(bare), bare, null).old)
        assertEquals(EditWay.NONE, sticker("https://song", JSONObject("""{"kind":"photo"}""")).editWay())
    }

    @Test
    fun bothVersionsNeedFewerFillers() {
        assertEquals(listOf(2, 1, 0, 0), (0..3).map { fillersNeeded(it, 1) })
        assertEquals(listOf(1, 0, 0), (0..2).map { fillersNeeded(it, 2) })
    }

    @Test
    fun emojiField() {
        assertEquals(listOf("😂", "🔥"), parseEmojis("😂 🔥 ok"))
        assertEquals(3, parseEmojis("😀😁😂🤣").size)
        assertEquals(listOf("❤️"), parseEmojis("❤️"))
        assertTrue(parseEmojis("abc 1, ").isEmpty())
        assertFalse(parseEmojis("👍").isEmpty())
    }
}
