package app.share2stik

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.BitmapDrawable
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.lifecycle.ViewModelProvider
import androidx.media3.common.Player
import androidx.media3.ui.PlayerView
import app.share2stik.core.Core
import app.share2stik.core.Replay
import app.share2stik.core.SectionCore
import app.share2stik.media.AnimatedSticker
import app.share2stik.media.Aspect
import app.share2stik.media.Caption
import app.share2stik.media.Crop
import app.share2stik.media.CutModel
import app.share2stik.media.MaskCache
import app.share2stik.media.SourceMedia
import app.share2stik.media.StickerImage
import app.share2stik.media.TextLayer
import app.share2stik.media.VideoSize
import app.share2stik.ui.Editor
import app.share2stik.ui.Filmstrip
import app.share2stik.ui.MainActivity
import app.share2stik.core.PackFileCore
import app.share2stik.ui.MainViewModel
import app.share2stik.ui.PackFileViewModel
import app.share2stik.ui.PhotoSound
import app.share2stik.ui.PhotoSoundViewModel
import app.share2stik.ui.PhotoState
import app.share2stik.ui.PostSlideUi
import app.share2stik.ui.PostUi
import app.share2stik.ui.SlideLook
import app.share2stik.ui.ReplayState
import app.share2stik.ui.SectionRequest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowMediaPlayer
import org.robolectric.shadows.util.DataSource
import java.io.File
import java.time.Duration
import java.util.concurrent.TimeUnit

/**
 * Dev tool, not a check: draws the app's real screens on the PC with made-up stickers.
 *
 *     (cd core && cargo build --release)
 *     ./gradlew testDebugUnitTest --tests '*ScreenshotsTest' -Pmagpie.shots=/some/folder
 *
 * Skipped without that property. See .notes/magpie_brand_and_ui.md.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h780dp-xhdpi")
class ScreenshotsTest {
    private val out = System.getProperty("magpie.shots")?.takeIf { it.isNotBlank() }?.let(::File)
    private val app get() = RuntimeEnvironment.getApplication() as Application
    private lateinit var ctl: ActivityController<MainActivity>
    private lateinit var vm: MainViewModel
    private lateinit var pvm: PhotoSoundViewModel
    private var tag = ""

    @Before
    fun setUp() {
        assumeTrue("set -Pmagpie.shots=DIR to draw the screens", out != null)
        out!!.mkdirs()
        // The default is a frame per millisecond: an endless spinner would never let the screen settle.
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(40))
        Prefs.ytDlpCheckedAt = System.currentTimeMillis() - 3 * 3600_000
        Prefs.ytDlpVersion = "2026.12.18"
    }

    @Test fun w360() = all("360", 360, 1f)
    @Test fun w412() = all("412", 412, 1f)
    @Test fun w360Large() = all("360-font1.3", 360, 1.3f)
    @Test fun landscape() {
        tag = "land"
        RuntimeEnvironment.setQualifiers("w800dp-h360dp-land-xhdpi")
        library(); arrange(); video(); photo()
    }

    /**
     * Moving screens for the launch video, 15 frames a second: PNGs named clip-000, cut-000 …
     * -Pmagpie.promo=DIR holds a real clip's frames: reel-000.jpg (720x1280, the 4:3 part to keep in its middle), keep-000.jpg (that part) and cutout-000.png (512x512).
     */
    @Test
    fun promo() {
        val dir = System.getProperty("magpie.promo")?.let(::File)
        assumeTrue("set -Pmagpie.promo=DIR for the video's frames", dir != null)
        tag = "promo"
        RuntimeEnvironment.setQualifiers("w360dp-h780dp-xhdpi")
        val count = dir!!.list()!!.count { it.startsWith("reel-") }
        fun art(name: String, i: Int, ext: String = "jpg") = File(dir, "$name-${"%03d".format(i % count)}.$ext").let { checkNotNull(BitmapFactory.decodeFile(it.path)) { "no $it" } }
        fun small(i: Int) = Bitmap.createScaledBitmap(art("reel", i), 180, 320, true)
        launch(); setPacks(emptyList())
        fun ease(x: Float) = x.coerceIn(0f, 1f).let { it * it * (3 - 2 * it) }
        val base = ready().let { it.copy(media = SourceMedia(it.media.video, "He heard bath time", null, it.media.jobDir), replay = null) }
        flow<Editor>(vm, "_editor").value = base
        flow<Filmstrip>(vm, "_filmstrip").value = Filmstrip(base.media.video.path, 0.0, 30.0, List(8) { small(it * count / 8).asImageBitmap() })
        film(art("reel", 0))
        val wide = Crop(Aspect.STANDARD, .5f, .5f, 1f)
        for (i in 0 until 48) {
            val a = ease((i - 6) / 16f)
            val b = ease((i - 25) / 14f)
            flow<Editor>(vm, "_editor").value = base.copy(crop = if (i < 25) Crop(Aspect.FULL, .5f, .5f, 1f, .5625f + (4 / 3f - .5625f) * a) else wide, range = Core.Range(8.9 + 1.2 * b, 13.9 - .8 * b))
            windows().flatMap { views(it.first).toList() }.filterIsInstance<PlayerView>().forEach { it.foreground = BitmapDrawable(app.resources, art("reel", i)) }
            frame("clip", i)
        }
        fun pic(i: Int) = art("keep", i).let { StickerImage.compose(it, Crop(Aspect.FULL), VideoSize(it.width, it.height), false) }
        val fin = base.copy(crop = wide, range = Core.Range(10.1, 13.1), finishing = true, cutModel = CutModel.ANY, preview = pic(0))
        flow<Editor>(vm, "_editor").value = fin; pump(); scroll(330f)
        fun done(b: Bitmap, i: Int): Editor.Variants {
            val f = File(app.cacheDir, "promo$i.png").apply { outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) } }
            return Editor.Variants("k", mapOf(1 to AnimatedSticker.Result(f, 20, AnimatedSticker.Rung(62, 320), 470_000, 80, 3000)))
        }
        for (i in 0 until 48) {
            val on = i >= 12
            val cut = i >= 24
            val b = if (cut) art("cutout", i, "png") else pic(i)
            flow<Editor>(vm, "_editor").value = fin.copy(
                removeBg = on, preview = b, variants = if (on && !cut) Editor.Variants() else done(b, i),
                cutProgress = if (on && !cut) MaskCache.Progress(((i - 11) * 5).coerceAtMost(60), 60) else null,
            )
            frame("cut", i)
        }
        close()
    }

    private fun frame(name: String, i: Int) { pump(4); shot("$name-${"%03d".format(i)}", 0) }

    private fun all(t: String, w: Int, font: Float) {
        tag = t
        RuntimeEnvironment.setQualifiers("w${w}dp-h${if (w == 360) 780 else 915}dp-xhdpi")
        RuntimeEnvironment.setFontScale(font)
        library(); arrange(); empty(); video(); section(); photo(); settings(); packFile()
    }

    // ---------- Screens ----------

    private fun library() {
        launch()
        setPacks(packs())
        shot("library")
        if (click("Kettle", "Play") || click("Play")) { shot("library-playing"); click("Stop", "Play") }
        if (click("Open Reels I quote")) { shot("pack"); if (click("Tag stickers with emoji")) { click("😂"); shot("sheet-tag"); back() }; if (scroll(3000f)) shot("pack-end"); back() }
        if (hold()) { shot("sheet-sticker"); back() }
        if (click("Change this copy")) { shot("sheet-copy"); back() }
        if (click("Restore background")) { shot("dialog-restore"); click("Cancel") }
        if (click("New pack")) { shot("dialog-new-pack"); click("Cancel") }
        if (scroll(4000f)) shot("library-end")
        close()
    }

    /** Two packs side by side, then four under each other; in both a sticker is dragged to another pack. */
    private fun arrange() {
        fun many(id: String, name: String, n: Int, added: Boolean) = pack(id, name, true, added, List(n) { sticker("$id-$it", "$name ${it + 1}", (it * 2 + name.length) % 9, 3000) })
        val all = listOf(many("q1", "Reels", 30, true), many("q2", "Reels 2", 18, false), many("q3", "Cats", 9, false), many("q4", "Empty one", 0, false)).also(::store)
        for ((n, to) in listOf(2 to "Reels 2 4", 4 to "Cats 3")) {
            launch(); setPacks(all)
            if (!click("Move stickers between packs")) return close()
            all.take(n).forEach { click(it.pack.name) }
            if (n == 2) shot("arrange-sheet")
            click("Arrange $n packs"); shot("arrange-$n")
            val drag = drag("Reels 3", to)
            shot("arrange-$n-drag"); drag(); shot("arrange-$n-dropped")
            if (n == 2 && click("Add a pack")) { shot("sheet-add-pack"); if (click("Add Cats")) shot("arrange-added") }
            back(); if (n == 2) shot("dialog-arrange-leave")
            click("Leave")
            close()
        }
    }

    /** Holds the sticker called [from] and takes it to the one called [to]; the result lets go of it. */
    private fun drag(from: String, to: String): () -> Unit {
        fun at(t: String) = nodes().first { n -> n.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it == t } }.let { it.positionInWindow + Offset(it.size.width / 2f, it.size.height / 2f) }
        val (a, b) = at(from) to at(to)
        val t0 = SystemClock.uptimeMillis()
        fun touch(what: Int, p: Offset) = MotionEvent.obtain(t0, SystemClock.uptimeMillis(), what, p.x, p.y, 0).let { windows().last().first.dispatchTouchEvent(it); it.recycle() }
        touch(MotionEvent.ACTION_DOWN, a)
        pump(2); Thread.sleep(550); pump(4) // a long press is timed by the real clock, once the looper has started it
        for (i in 1..10) { touch(MotionEvent.ACTION_MOVE, a + (b - a) * (i / 10f)); pump(1) }
        return { touch(MotionEvent.ACTION_UP, b); pump() }
    }

    private fun empty() {
        launch(); setPacks(emptyList()); shot("library-empty"); close()
    }

    private fun video() {
        launch(); setPacks(packs())
        val r = ready()
        edit(r)
        flow<Filmstrip>(vm, "_filmstrip").value = Filmstrip(r.media.video.path, 0.0, 30.0, List(8) { FakeArt.scene(180, 320, it).asImageBitmap() })
        shot("cut")
        if (click("Text")) { shot("cut-text"); if (click("Add text")) shot("cut-text-new"); click("Crop") }
        val fin = r.copy(finishing = true)
        edit(fin)
        shot("editor")
        if (click("Pack:")) { shot("editor-pack"); back() }
        for (i in 1..4) if (scroll(420f)) shot("editor-scroll$i") else break
        if (click("Smooth or sharp")) { scroll(300f); shot("editor-quality") }
        edit(fin.copy(removeBg = true, preview = FakeArt.sticker(2), variants = Editor.Variants(), cutProgress = MaskCache.Progress(34, 80)))
        scroll(3000f); shot("editor-cutout")
        edit(fin.copy(animated = false)); scroll(3000f); shot("editor-still")
        val e = packs()[0]
        edit(fin.copy(edit = vm.target(e, e.pack.stickers[0]))); shot("editor-edit")
        edit(fin.copy(saving = true, savingStage = "Making the sound…")); shot("editor-saving")
        edit(Editor.Preparing("Downloading (≤720p)…", 0.42f, true, "42% of 6.1 MB · 1.8 MB/s · 2 s left", SystemClock.elapsedRealtime())); shot("downloading")
        edit(Editor.Failed("This video is private or needs a login. Only public reels and videos work.", {}, true, true)); shot("failed")
        edit(Editor.Saved(e.pack.identifier, e.pack.name, app.filesDir, "Clip", Core.AddResult(e.pack, "a4", 0, 0, emptyList()), e.status)); shot("saved")
        edit(Editor.Closed)
        close()
    }

    private fun edit(e: Editor) {
        flow<Editor>(vm, "_editor").value = e
        film(FakeArt.scene(720, 1280, 3))
    }

    private fun section() {
        launch()
        flow<Editor>(vm, "_editor").value = Editor.Preparing("Checking video…", null, true)
        val probe = SectionCore.Probe(
            "Making fresh pasta by hand, start to finish", 1491.0, false, null, 3,
            SectionCore.Preview("file:///none.mp4", "18", 360, emptyMap()), true, replay(1491.0),
        )
        flow<SectionRequest?>(vm.sectionPicker, "_request").value = SectionRequest("u", probe, null, null, true, CompletableDeferred())
        film(FakeArt.scene(1280, 720, 5), previewReady = true)
        shot("section")
        if (scroll(3000f)) shot("section-end")
        close()
    }

    private fun photo() {
        launch(); setPacks(packs())
        val ph = FakeArt.scene(900, 1200, 6)
        val s = PhotoState(File(app.cacheDir, "p"), ph, preview = StickerImage.compose(ph, Crop(), VideoSize(900, 1200), false), outline = false)
        flow<PhotoState?>(pvm, "_state").value = s
        shot("photo")
        if (scroll(700f)) shot("photo-look")
        scroll(-3000f)
        val wide = StickerImage.compose(ph, Crop(Aspect.WIDE), VideoSize(900, 1200), false)
        flow<PhotoState?>(pvm, "_state").value = s.copy(crop = Crop(Aspect.WIDE), preview = wide, caption = Caption(listOf(TextLayer("Me at 9 am", y = 0.12f), TextLayer("still loading", 0.3f, 0.6f, 44f))))
        if (click("Text")) { shot("photo-text"); click("Crop") }
        val two = Caption(listOf(TextLayer("Hello")))
        val post = PostUi(author = "someone", carousel = true, slides = List(5) { PostSlideUi(it, FakeArt.scene(320, 320, it), File(app.cacheDir, "sl$it")) }, selected = setOf(0, 1, 2, 4),
            looks = mapOf(1 to SlideLook(Crop(Aspect.WIDE), two, true), 2 to SlideLook(caption = two)))
        flow<PhotoState?>(pvm, "_state").value = s.copy(photo = null, preview = null, post = post)
        shot("batch"); if (scroll(3000f)) shot("batch-end")
        flow<PhotoState?>(pvm, "_state").value = s.copy(preview = FakeArt.sticker(2), removeBg = true, caption = two, post = post.copy(editing = 1))
        shot("batch-slide")
        flow<PhotoState?>(pvm, "_state").value = s.copy(preview = FakeArt.sticker(2), removeBg = true)
        if (scroll(500f)) shot("photo-cutout")
        scroll(-3000f)
        val sound = PhotoSound.Ready(File(app.cacheDir, "s.m4a"), "Monsoon frogs, one hour", null, 42.0, peaks(840), Core.Range(6.0, 11.0))
        flow<PhotoState?>(pvm, "_state").value = s.copy(sound = sound)
        shot("photo-sound")
        if (scroll(3000f)) shot("photo-sound-end")
        flow<PhotoState?>(pvm, "_state").value = null
        close()
    }

    private fun settings() {
        launch(); setPacks(packs())
        flow<Core.ProjectsUsage?>(vm, "_projects").value = Core.ProjectsUsage(38_400_000, 11)
        click("Settings")
        flow<Core.ProjectsUsage?>(vm, "_projects").value = Core.ProjectsUsage(38_400_000, 11)
        shot("settings")
        for (i in 1..4) if (scroll(1100f)) shot("settings-scroll$i") else break
        // About sits near the end, above Troubleshooting.
        if (reveal("Version")) shot("settings-about")
        scroll(-9000f)
        if (click("Back up")) {
            val files = ViewModelProvider(ctl.get())[PackFileViewModel::class.java]
            flow<PackFileCore.BackupSizes?>(files, "_sizes").value = PackFileCore.BackupSizes(5_700_000, 38_400_000, 11, 0)
            shot("dialog-backup"); click("Cancel") }
        close()
    }

    private fun packFile() {
        launch(); setPacks(packs())
        val files = ViewModelProvider(ctl.get())[PackFileViewModel::class.java]
        val packs = packs().mapIndexed { i, e ->
            val dir = File(Paths.storeRoot(app), "packs/${e.pack.identifier}")
            PackFileCore.Pack(i, e.pack.name, e.pack.publisher, e.pack.animated, 1_900_000, false, e.pack.stickers.map { PackFileCore.Sticker(File(dir, it.imageFile), File(dir, it.soundFile!!), it.title, it.variantOf != null) })
        }
        fun show(o: PackFileCore.Opened) { flow<PackFileViewModel.State>(files, "_state").value = PackFileViewModel.State.Preview(o, File(app.cacheDir, "in"), packs.map { it.index }.toSet()); pump() }
        show(PackFileCore.Opened(false, 1_900_000, null, packs.take(1), emptyList(), 3, 30)); shot("import")
        show(PackFileCore.Opened(true, 5_700_000, 1_780_000_000_000, packs.mapIndexed { i, x -> x.copy(exists = i == 0) }, emptyList(), 3, 30)); shot("restore")
        flow<PackFileViewModel.State>(files, "_state").value = PackFileViewModel.State.Idle
        close()
    }

    // ---------- Made-up data ----------

    private val arts = HashMap<String, Int>()

    private fun sticker(id: String, title: String, art: Int, ms: Long, of: String? = null, cut: Boolean = false, project: Boolean = true): Core.Sticker {
        arts[id] = art
        return Core.Sticker(
            id, "$id.png", "$id.opus", listOf("😂", "🔥"), null, title, of, ms, "https://www.instagram.com/reel/abc/",
            JSONObject().put("kind", "animated").put("cutout", cut),
            if (project) Core.Project("src$id", JSONObject().put("kind", "animated").put("remove_bg", cut)) else null,
        )
    }

    private fun pack(id: String, name: String, animated: Boolean, added: Boolean, s: List<Core.Sticker>): Core.PackEntry {
        val v = s.count { it.variantOf != null }
        val dir = File(Paths.storeRoot(app), "packs/$id").apply { mkdirs() }
        s.forEach { x ->
            File(dir, x.imageFile).takeIf { !it.exists() }?.outputStream()?.use { FakeArt.sticker(arts[x.id]!!).compress(Bitmap.CompressFormat.PNG, 100, it) }
            File(dir, x.soundFile!!).apply { writeText("x") }.let { ShadowMediaPlayer.addMediaInfo(DataSource.toDataSource(it.absolutePath), ShadowMediaPlayer.MediaInfo(60_000, 0)) }
        }
        return Core.PackEntry(
            Core.Pack(id, name, name, false, null, 1, added, animated, s),
            Core.Status(s.size, v, s.size >= 3, (3 - s.size).coerceAtLeast(0), 30 - s.size + v, emptyList()),
        )
    }

    private fun packs() = listOf(
        pack("p1", "Reels I quote", true, true, listOf(
            sticker("a1", "Frog says no", 0, 3200, cut = true), sticker("a2", "Kettle screaming", 1, 5000),
            sticker("a3", "Cat on the fan", 2, 2100, cut = true), sticker("a4", "Uncle's toast", 3, 9800), sticker("a5", "Wrong bus", 4, 4400, project = false),
            sticker("a6", "Ghosted", 5, 1300, cut = true), sticker("a7", "Monday", 6, 6000),
        )),
        pack("p2", "Office replies for the family group", false, false, listOf(
            sticker("b1", "Approved", 7, 2800), sticker("b2", "Approved", 7, 2800, of = "b1"), sticker("b3", "Approved", 7, 2800, of = "b1"),
        )),
        pack("p3", "My sounds 3", true, false, listOf(sticker("c1", "Pressure cooker", 8, 4100))),
    ).also(::store)

    /** The same packs in the store's own file, which is asked for each sound. */
    private fun store(l: List<Core.PackEntry>) {
        val a = JSONArray()
        for (p in l.map { it.pack }) a.put(
            JSONObject().put("identifier", p.identifier).put("name", p.name).put("publisher", p.publisher).put("tray_image_file", JSONObject.NULL)
                .put("image_data_version", 1).put("created_at", 0).put("animated", p.animated).put("added_to_whatsapp", p.addedToWhatsApp)
                .put("stickers", JSONArray().apply {
                    p.stickers.forEach { put(JSONObject().put("id", it.id).put("image_file", it.imageFile).put("sound_file", it.soundFile).put("emojis", JSONArray(it.emojis)).put("created_at", 0)) }
                }),
        )
        File(Paths.storeRoot(app), "packs.json").writeText(JSONObject().put("packs", a).toString())
    }

    private fun peaks(n: Int) = FloatArray(n) { i -> (0.25 + 0.55 * Math.abs(Math.sin(i * 0.11) * Math.sin(i * 0.017 + 1)) + (i * 7919 % 13) / 80.0).coerceAtMost(1.0).toFloat() }

    private fun replay(total: Double): Replay {
        val step = total / 100
        fun bump(t: Double, at: Double, sharp: Double) = Math.exp(-Math.pow((t / total - at) * sharp, 2.0))
        val pts = JSONArray()
        repeat(100) { val t = (it + 0.5) * step; pts.put(JSONObject().put("start", it * step).put("end", (it + 1) * step).put("level", 0.12 + 0.85 * bump(t, 0.38, 14.0) + 0.5 * bump(t, 0.72, 18.0))) }
        val peaks = JSONArray()
        for (at in listOf(0.38, 0.72)) {
            val half = minOf(5.0, total / 6)
            peaks.put(JSONObject().put("start", total * at - step).put("end", total * at + step).put("window", JSONObject().put("start", total * at - half).put("end", total * at + half)))
        }
        return Replay.of(JSONObject().put("step", step).put("points", pts).put("peaks", peaks))
    }

    private fun ready(): Editor.Ready {
        val pic = File(app.cacheDir, "v.png").apply { outputStream().use { FakeArt.sticker(1).compress(Bitmap.CompressFormat.PNG, 100, it) } }
        val res = AnimatedSticker.Result(pic, 20, AnimatedSticker.Rung(62, 320), 470_000, 100, 5000)
        val r = Core.Range(8.9, 13.9)
        return Editor.Ready(
            SourceMedia(File(app.cacheDir, "v.mp4"), "Kettle that sounds like my uncle", null, File(app.cacheDir, "job")), 30.0, peaks(600), r, r.start,
            FakeArt.sticker(1), VideoSize(720, 1280), motionStop = 1, variants = Editor.Variants("k", mapOf(1 to res, 0 to res), estimates = mapOf(2 to "≈ 430 KB est.")),
            replay = ReplayState(replay(30.0), 0, r),
        )
    }

    // ---------- Driving the app ----------

    private fun launch() {
        ctl = Robolectric.buildActivity(MainActivity::class.java).setup()
        vm = ViewModelProvider(ctl.get())[MainViewModel::class.java]
        pvm = ViewModelProvider(ctl.get())[PhotoSoundViewModel::class.java]
        pump()
        vm.consumeMessage()
    }

    private fun close() { ctl.pause().stop().destroy(); pump(3) }

    private fun setPacks(p: List<Core.PackEntry>) { flow<List<Core.PackEntry>>(vm, "_packs").value = p; pump() }

    @Suppress("UNCHECKED_CAST")
    private fun <T> flow(o: Any, name: String) = o.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(o) as MutableStateFlow<T>

    /** Lets background decodes land and animations finish. */
    private fun pump(rounds: Int = 10) = repeat(rounds) {
        Thread.sleep(20)
        shadowOf(Looper.getMainLooper()).idleFor(80, TimeUnit.MILLISECONDS)
    }

    private fun back() {
        val top = windows().last().first
        if (windows().size > 1) for (a in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) top.dispatchKeyEvent(KeyEvent(a, KeyEvent.KEYCODE_BACK))
        else ctl.get().onBackPressedDispatcher.onBackPressed()
        pump()
    }

    private fun windows(): List<Pair<View, WindowManager.LayoutParams>> {
        val g = Class.forName("android.view.WindowManagerGlobal")
        val i = g.getMethod("getInstance").invoke(null)
        fun list(n: String) = (g.getDeclaredField(n).apply { isAccessible = true }.get(i) as List<*>).toList()
        return list("mViews").map { it as View }.zip(list("mParams").map { it as WindowManager.LayoutParams })
    }

    private fun views(v: View): Sequence<View> = sequence { yield(v); if (v is ViewGroup) for (i in 0 until v.childCount) yieldAll(views(v.getChildAt(i))) }

    private fun nodes(): List<SemanticsNode> {
        fun walk(n: SemanticsNode): List<SemanticsNode> = listOf(n) + n.children.flatMap(::walk)
        return windows().reversed().flatMap { (v, _) -> views(v).filterIsInstance<RootForTest>().flatMap { walk(it.semanticsOwner.rootSemanticsNode) } }
    }

    private fun SemanticsNode.says(t: String): Boolean =
        config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it.startsWith(t) } ||
            config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text.startsWith(t) } ||
            config.getOrNull(SemanticsActions.OnClick)?.label?.startsWith(t) == true

    /** Taps the first thing that says one of [texts]. */
    private fun click(vararg texts: String): Boolean {
        val n = texts.firstNotNullOfOrNull { t -> nodes().firstOrNull { it.says(t) && it.config.getOrNull(SemanticsActions.OnClick) != null } }
            ?: return false.also { println("[$tag] nothing to tap: ${texts.toList()}") }
        n.config[SemanticsActions.OnClick].action?.invoke()
        pump()
        return true
    }

    private fun hold(): Boolean {
        val n = nodes().firstOrNull { it.config.getOrNull(SemanticsActions.OnLongClick) != null } ?: return false
        n.config[SemanticsActions.OnLongClick].action?.invoke()
        pump()
        return true
    }

    /** Scrolls the tallest vertical scroller; false when nothing moved. */
    private fun scroll(dy: Float): Boolean {
        val n = nodes().filter { it.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange) != null }.maxByOrNull { it.size.height } ?: return false
        val axis = n.config[SemanticsProperties.VerticalScrollAxisRange]
        val a = axis.value()
        n.config[SemanticsActions.ScrollBy].action?.invoke(0f, dy)
        pump()
        return axis.value() != a
    }

    /** Scrolls up from the end until something that says [text] is on the screen. */
    private fun reveal(text: String): Boolean {
        repeat(12) {
            val h = ctl.get().resources.displayMetrics.heightPixels
            if (nodes().any { it.says(text) && it.positionInWindow.y.let { y -> y > 0 && y < h * 0.6f } }) return true
            if (!scroll(-300f)) return false
        }
        return false
    }

    /** What the player would show: a drawn frame over the (black) video view. */
    private fun film(b: Bitmap, previewReady: Boolean = false) {
        pump()
        fun players() = windows().flatMap { views(it.first).toList() }.filterIsInstance<PlayerView>()
        if (previewReady) players().firstOrNull()?.player?.let { pl ->
            // There's no stream here: tell the screen's own listener that the preview is ready.
            fun get(o: Any, f: String): Any? = o.javaClass.getDeclaredField(f).apply { isAccessible = true }.get(o)
            (get(get(pl, "listeners")!!, "listeners") as Iterable<*>).map { get(it!!, "listener") as Player.Listener }
                .filter { it.javaClass.name.contains("SectionPicker") }.forEach { it.onPlaybackStateChanged(Player.STATE_READY) }
        }
        pump(4)
        players().forEach { it.foreground = BitmapDrawable(app.resources, b) }
        pump(4)
    }

    private fun shot(name: String, settle: Int = 10) {
        if (settle > 0) println("[$tag] $name")
        pump(settle)
        val dm = ctl.get().resources.displayMetrics
        val b = Bitmap.createBitmap(dm.widthPixels, dm.heightPixels, Bitmap.Config.ARGB_8888)
        val c = Canvas(b)
        val all = windows()
        all.forEachIndexed { i, (v, p) ->
            // Nothing places a dialog here: give it a phone's margins and put it in the middle.
            val dialog = i > 0 && v.height < dm.heightPixels * 0.9f
            if (dialog) {
                val w = dm.widthPixels - (48 * dm.density).toInt()
                v.measure(View.MeasureSpec.makeMeasureSpec(minOf(w, (560 * dm.density).toInt()), View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(dm.heightPixels, View.MeasureSpec.AT_MOST))
                v.layout(0, 0, v.measuredWidth, v.measuredHeight)
            }
            if (p.flags and WindowManager.LayoutParams.FLAG_DIM_BEHIND != 0) c.drawColor(android.graphics.Color.argb((p.dimAmount * 255).toInt(), 0, 0, 0))
            val at = IntArray(2).also(v::getLocationOnScreen)
            if (dialog) { at[0] = (dm.widthPixels - v.width) / 2; at[1] = (dm.heightPixels - v.height) / 2 }
            c.save(); c.translate(at[0].toFloat(), at[1].toFloat()); v.draw(c); c.restore()
        }
        File(out, "$name-$tag.png").outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}

/** Drawn stand-ins for reels and stickers. */
object FakeArt {
    private const val INK = 0xFF1B1B22
    private fun p(c: Long, s: Paint.Style = Paint.Style.FILL, w: Float = 0f) =
        Paint(Paint.ANTI_ALIAS_FLAG).apply { color = c.toInt(); style = s; strokeWidth = w; strokeCap = Paint.Cap.ROUND }
    private val body = longArrayOf(0xFF6BAA4F, 0xFFC9573B, 0xFFE0A13A, 0xFFB98254, 0xFF4F7CAC, 0xFFB9AFCB, 0xFF8A6FB0, 0xFFD98E9B, 0xFF9AA5AE)
    private val sky = longArrayOf(0xFF26433F, 0xFFE9C46A, 0xFF7FA7B8, 0xFFB7C7A3, 0xFFDFAE8F, 0xFF394867, 0xFFA8B5C9, 0xFFEAD7C3, 0xFF5B7065)

    /** [loud]: 0 = its usual face, else how wide it screams. */
    private fun creature(c: Canvas, cx: Float, cy: Float, r: Float, k: Int, loud: Float = 0f) {
        val f = p(body[k % 9])
        val ink = p(INK)
        when (k % 3) {
            0 -> for (s in intArrayOf(-1, 1)) c.drawCircle(cx + s * r * .5f, cy - r * .75f, r * .32f, f)
            1 -> c.drawRoundRect(cx - r * .2f, cy - r * 1.25f, cx + r * .2f, cy - r * .7f, r * .1f, r * .1f, f)
            else -> for (s in intArrayOf(-1, 1)) c.drawPath(android.graphics.Path().apply {
                moveTo(cx + s * r * .9f, cy - r * .4f); lineTo(cx + s * r * .8f, cy - r * 1.2f); lineTo(cx + s * r * .2f, cy - r * .85f); close()
            }, f)
        }
        c.drawRoundRect(cx - r, cy - r * .9f, cx + r, cy + r, r * .8f, r * .8f, f)
        for (s in intArrayOf(-1, 1)) { c.drawCircle(cx + s * r * .38f, cy - r * .2f, r * .22f, p(0xFFFFFFFF)); c.drawCircle(cx + s * r * .34f, cy - r * .17f, r * .11f, ink) }
        if (loud > 0) c.drawOval(cx - r * .3f, cy + r * .18f, cx + r * .3f, cy + r * (.3f + .48f * loud), ink)
        else if (k % 2 == 0) c.drawOval(cx - r * .28f, cy + r * .2f, cx + r * .28f, cy + r * .65f, ink)
        else c.drawArc(cx - r * .4f, cy, cx + r * .4f, cy + r * .5f, 10f, 160f, false, p(INK, Paint.Style.STROKE, r * .08f))
    }

    /** [t]: a moment of its hop, whole numbers are the ground. */
    fun scene(w: Int, h: Int, k: Int, t: Float = 0f, loud: Float = 0f): Bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { b ->
        val c = Canvas(b)
        val m = minOf(w, h).toFloat()
        c.drawColor(sky[k % 9].toInt())
        c.drawCircle(w * .78f, h * .2f, m * .12f, p(0x66FFFFFF))
        c.drawOval(-w * .3f, h * .68f, w * 1.3f, h * 1.5f, p(0x55202020))
        creature(c, w * (.44f + .03f * (k % 4)) + sway(t) * m * .3f, h * .52f - hop(t) * m * .3f, m * .3f, k, loud)
    }

    /** 512 px, like the app's own: a cut-out, a full square or a letterboxed 16:9. */
    fun sticker(k: Int): Bitmap {
        if (k !in setOf(0, 2, 5)) {
            val s = scene(512, if (k % 3 == 0) 288 else 512, k)
            return StickerImage.compose(s, Crop(Aspect.FULL), VideoSize(s.width, s.height), false)
        }
        return cutout(k)
    }

    private fun hop(t: Float) = Math.abs(Math.sin(t * Math.PI)).toFloat() * .13f
    private fun sway(t: Float) = Math.sin(t * Math.PI).toFloat() * .08f

    /** Without its background, outlined. */
    fun cutout(k: Int, t: Float = 0f, loud: Float = 0f): Bitmap {
        val raw = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888).also { creature(Canvas(it), 256f + sway(t) * 200, 280f - hop(t) * 200, if (loud > 0) 185f else 200f, k, loud) }
        return Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888).also { b ->
            val c = Canvas(b)
            val a = raw.extractAlpha()
            for (i in 0 until 24) c.drawBitmap(a, 12f * Math.cos(i * .2618).toFloat(), 12f * Math.sin(i * .2618).toFloat(), p(0xFFFFFFFF))
            c.drawBitmap(raw, 0f, 0f, null)
        }
    }
}
