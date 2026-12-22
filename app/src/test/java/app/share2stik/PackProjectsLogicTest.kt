package app.share2stik

import android.app.Application
import app.share2stik.core.PackFileCore.BackupSizes
import app.share2stik.core.PackFileCore.Exported
import app.share2stik.core.PackFileCore.Opened
import app.share2stik.core.PackFileCore.Pack
import app.share2stik.core.PackFileCore.Project
import app.share2stik.core.PackFileCore.Sticker
import app.share2stik.media.Aspect
import app.share2stik.media.Crop
import app.share2stik.media.CutModel
import app.share2stik.media.EditSettings
import app.share2stik.ui.PackFileLogic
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
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream

/** Edit projects in backups: settings from a file, and what the screens say. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PackProjectsLogicTest {
    private val video = EditSettings(
        start = 0.25, end = 1.25, frame = 0.5, crop = Crop(Aspect.FULL, 0.5f, 0.25f, 0.75f, 1.5f), animated = true, fps = 15,
        removeBg = true, cutModel = CutModel.ANY, origin = 13.25,
    )

    private fun clean(s: JSONObject, seconds: Double? = 1.5) = PackFileLogic.cleanSettings(Project(s, seconds))?.settings?.let(EditSettings::fromJson)

    /** The core's tests use this file as "what the editor writes": it has to stay true. */
    @Test
    fun theCoresFixtureIsWhatTheEditorWrites() {
        val all = JSONObject(File("../core/tests/fixtures/edit_settings.json").readText())
        val want = mapOf(
            "video" to video,
            "photo" to EditSettings(photo = "photo_3.webp", start = 0.5, end = 2.5, crop = Crop(Aspect.TALL), outline = true),
            "silent_photo" to EditSettings(photo = "photo_0.webp", hasSound = false, outline = true),
        )
        assertEquals(want.keys, all.keys().asSequence().toSet())
        for ((k, s) in want) {
            val written = JSONObject(s.toJson().toString())
            val o = all.getJSONObject(k)
            assertEquals(k, written.keys().asSequence().toSet(), o.keys().asSequence().toSet())
            assertEquals(k, written.getJSONObject("crop").keys().asSequence().toSet(), o.getJSONObject("crop").keys().asSequence().toSet())
            assertEquals(k, s, EditSettings.fromJson(o))
        }
    }

    @Test
    fun goodSettingsComeThroughUnchanged() {
        assertEquals(video, clean(video.toJson()))
        val photo = EditSettings(photo = "photo_3.webp", hasSound = false, crop = Crop(Aspect.TALL))
        assertEquals(photo, clean(photo.toJson(), null))
    }

    @Test
    fun oddSettingsAreClampedOrDropped() {
        val s = clean(JSONObject(video.toJson().toString()).put("evil", "x".repeat(50)).put("end_s", 1e300).put("frame_s", 99).put("fps", Int.MIN_VALUE).put("origin_s", 1e300))!!
        assertEquals(listOf(0.25, 1.5, 1.5), listOf(s.start, s.end, s.frame))
        assertTrue(s.fps == 1 && s.origin < 1e6)
        assertFalse(PackFileLogic.cleanSettings(Project(JSONObject(video.toJson().toString()).put("evil", 1), 1.5))!!.settings.has("evil"))
        for (bad in listOf(
            JSONObject(), video.toJson().put("v", 2), video.toJson().put("v", "x"), video.toJson().put("start_s", 40).put("end_s", 45),
            video.toJson().put("end_s", 0.25),
        )) assertNull("$bad", clean(bad))
    }

    private fun sticker(project: Boolean, filler: Boolean = false, v: Int = 1) =
        Sticker(File("x"), null, "Clip", filler, if (project) Project(video.toJson().put("v", v), 1.5) else null)

    private fun pack(i: Int, exists: Boolean, here: Int, vararg s: Sticker) = Pack(i, "P$i", "me", false, 1, exists, s.toList(), here)
    private fun opened(vararg p: Pack) = Opened(true, 1, null, p.toList(), listOf("old"), 0, 10)

    @Test
    fun anUnreadableProjectCostsOnlyItself() {
        val o = PackFileLogic.clean(opened(pack(0, false, 0, sticker(true), sticker(true, v = 9), sticker(true, filler = true, v = 9), sticker(false))))
        assertEquals(listOf(true, false, false, false), o.packs[0].stickers.map { it.project != null })
        assertEquals(2, o.warnings.size)
        assertEquals("P0: “Clip” can't be edited after the restore (its settings can't be read)", o.warnings[1])
    }

    @Test
    fun whatThePreviewSays() {
        val with = sticker(true)
        val without = sticker(false)
        assertNull(PackFileLogic.restoreEditNote(opened(pack(0, false, 0, with, sticker(false, filler = true)))))
        assertTrue(PackFileLogic.restoreEditNote(opened(pack(0, false, 0, without)))!!.startsWith("This backup has no videos for editing"))
        assertTrue(PackFileLogic.restoreEditNote(opened(pack(0, false, 0, without, with, with)))!!.startsWith("1 sticker of 3 "))

        val o = opened(pack(0, true, 2, without, without), pack(1, true, 1, with), pack(2, false, 0, without))
        assertNull("nothing to lose there", PackFileLogic.replaceEditNote(o, setOf(1, 2)))
        assertTrue(PackFileLogic.replaceEditNote(o, setOf(0, 1, 2))!!.startsWith("2 stickers you can edit now can't be fully edited"))
        assertNull(PackFileLogic.replaceEditNote(opened(pack(0, true, 0, without)), setOf(0)))
    }

    @Test
    fun whatTheChoiceSays() {
        fun text(with: Int, not: Int) = PackFileLogic.videosChoice(BackupSizes(1, 3L shl 20, with, not))
        assertEquals("Adds 3.0 MB for 2 stickers.", text(2, 0))
        assertEquals("No sticker has one stored.", text(0, 0))
        assertTrue(text(0, 4).startsWith("4 stickers can't be included"))
        assertTrue(text(1, 1).startsWith("Adds 3.0 MB for 1 sticker. 1 sticker can't be included"))
    }

    @Test
    fun whatTheSavedNoticeSays() {
        fun note(with: Int, without: Int) = PackFileLogic.backupEditNote(Exported(1, 1, 3, with, without, emptyList()))
        assertNull(note(0, 0))
        assertTrue(note(2, 0)!!.contains("2 stickers can be edited"))
        assertTrue(note(0, 1)!!.contains("are not in it") && note(0, 1)!!.contains("1 sticker can't be fully edited"))
        assertEquals("2 stickers can be edited after a restore, 1 can't be fully edited.", note(2, 1))
        assertEquals("1.5 GB", PackFileLogic.size(3L shl 29))
        assertEquals(0L, PackFileLogic.spaceToOpen(-1))
        assertEquals(2000L, PackFileLogic.spaceToOpen(1000))
    }

    /** Gives a few bytes at a time, as cloud storage does. */
    private fun slow(b: ByteArray): InputStream = object : ByteArrayInputStream(b) {
        override fun read(b: ByteArray, off: Int, len: Int) = super.read(b, off, minOf(len, 7001))
    }

    @Test
    fun readBackComparison() {
        val a = ByteArray(700_000) { (it * 31).toByte() }
        var seen = 0L
        assertTrue(PackFileLogic.sameBytes(slow(a), a.inputStream()) { seen = it })
        assertEquals(a.size.toLong(), seen)
        assertTrue(PackFileLogic.sameBytes(ByteArray(0).inputStream(), ByteArray(0).inputStream()))
        for (i in listOf(0, 262_144, a.lastIndex)) assertFalse(PackFileLogic.sameBytes(slow(a), a.clone().also { it[i]++ }.inputStream()))
        assertFalse(PackFileLogic.sameBytes(a.inputStream(), slow(a.copyOf(a.size - 1))))
        assertFalse(PackFileLogic.sameBytes(a.inputStream(), (a + 0).inputStream()))
        Thread.currentThread().interrupt()
        assertNotNull(runCatching { PackFileLogic.sameBytes(a.inputStream(), a.inputStream()) }.exceptionOrNull())
    }
}
