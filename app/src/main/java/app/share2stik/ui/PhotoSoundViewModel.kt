package app.share2stik.ui

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.share2stik.Paths
import app.share2stik.Prefs
import app.share2stik.core.Core
import app.share2stik.media.Audio
import app.share2stik.media.Caption
import app.share2stik.media.Crop
import app.share2stik.media.BackgroundRemover
import app.share2stik.media.BatchPlan
import app.share2stik.media.DlOptions
import app.share2stik.media.EditSettings
import app.share2stik.media.EditSource
import app.share2stik.media.DownloadException
import app.share2stik.media.InstagramPhoto
import app.share2stik.media.Downloader
import app.share2stik.media.JobLog
import app.share2stik.media.LocalImport
import app.share2stik.media.PhotoImport
import app.share2stik.media.StickerImage
import app.share2stik.media.Tools
import app.share2stik.media.VideoSize
import app.share2stik.media.VoiceRecorder
import app.share2stik.media.YtDlp
import app.share2stik.wa.StickerContentProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File

/** Where the sticker's sound comes from. */
enum class SoundSource { LINK, FILE, VOICE }

/** The sound half of a photo sticker. */
sealed interface PhotoSound {
    data object None : PhotoSound

    data class Loading(val stage: String, val progress: Float?, val detail: String? = null, val canCancel: Boolean = true) : PhotoSound

    data class Recording(val elapsedMs: Long, val level: Float) : PhotoSound

    data class Failed(val message: String, val suggestUpdate: Boolean = false) : PhotoSound

    data class Ready(
        val file: File,
        val title: String?,
        val sourceUrl: String?,
        val duration: Double,
        val peaks: FloatArray,
        val range: Core.Range,
        /** Where [file] starts in the original. */
        val origin: Double = 0.0,
        /** The clip whose sound is the edited sticker's, see [Editor.Ready.madeRange]. */
        val madeRange: Core.Range? = null,
    ) : PhotoSound
}

/** What was chosen for one slide of a carousel. */
data class SlideLook(val crop: Crop = Crop(), val caption: Caption = Caption(), val removeBg: Boolean = false) {
    /** What differs from the default, for the slide's tile; null = nothing. */
    fun label(): String? = listOfNotNull(crop.aspect.label.takeIf { crop != Crop() }, "Text".takeIf { !caption.clean().isEmpty }, "Cut".takeIf { removeBg })
        .joinToString(" · ").ifEmpty { null }
}

/** One slide of an Instagram photo post. [file] null until downloaded. */
data class PostSlideUi(val index: Int, val thumb: Bitmap?, val file: File?)

/**
 * An Instagram photo post being turned into stickers. A single picture runs the normal Photo + sound
 * flow (the sound is optional); a carousel ([carousel]) is a batch: tick slides, crop each if wanted,
 * make N stickers, with no sound unless [withSound].
 */
data class PostUi(
    /** "Getting the post…" while the info and pictures are fetched, else null. */
    val loading: String? = null,
    val author: String? = null,
    val carousel: Boolean = false,
    val slides: List<PostSlideUi> = emptyList(),
    val videoSlides: Int = 0,
    val selected: Set<Int> = emptySet(),
    val looks: Map<Int, SlideLook> = emptyMap(),
    /** The slide being changed (carousel only); its look is then in [PhotoState] itself. */
    val editing: Int? = null,
    /** The song yt-dlp named for the post, if any ("artist title"). */
    val songGuess: String? = null,
    val withSound: Boolean = false,
    val error: String? = null,
)

data class PhotoState(
    val jobDir: File,
    val photo: Bitmap?,
    val crop: Crop = Crop(),
    /** 512 still preview (cropped, letterboxed, outlined or cut out), without [caption]. */
    val preview: Bitmap? = null,
    val source: SoundSource = SoundSource.LINK,
    val sound: PhotoSound = PhotoSound.None,
    val saving: Boolean = false,
    val savingStage: String? = null,
    val photoError: String? = null,
    val post: PostUi? = null,
    /** Set when this session changes a stored photo sticker instead of making a new one. */
    val edit: EditTarget? = null,
    /** White border around the picture; one choice for a whole batch. */
    val outline: Boolean = Prefs.outline.value,
    /** As typed; cleaned where it's drawn or stored. */
    val caption: Caption = Caption(),
    /** Cut the subject out; it then has its own outline. */
    val removeBg: Boolean = false,
    val cutting: Boolean = false,
    /** Why the preview kept its background, else null. */
    val cutNote: String? = null,
) {
    /** No sound, and none on its way: it can be made as it is, silent. */
    val silent: Boolean get() = sound is PhotoSound.None || sound is PhotoSound.Failed
    /** Saving this edit would take the sticker's sound away. */
    val dropsSound: Boolean get() = silent && edit?.settings?.hasSound == true
    /** A batch (carousel) screen is up: the grid, not a single photo. */
    val inBatchGrid: Boolean get() = post?.carousel == true && post.editing == null
    val size: VideoSize? get() = photo?.let { VideoSize(it.width, it.height) }
}

/**
 * v1.2 "Photo + sound": a photo (picked or shared) plus a sound from a link, a local file or a
 * voice take, made into a still sticker. Lives apart from [MainViewModel]'s video editor and hands
 * the result over to it ([MainViewModel.showSaved]) so the usual saved screen and Add to WhatsApp follow.
 */
class PhotoSoundViewModel(app: Application) : AndroidViewModel(app) {
    private val ctx get() = getApplication<Application>()
    private val root get() = Paths.storeRoot(ctx).absolutePath

    private val _state = MutableStateFlow<PhotoState?>(null)
    /** null = the photo flow is closed. */
    val state: StateFlow<PhotoState?> = _state

    private val _log = MutableStateFlow<JobLog?>(null)
    val log: StateFlow<JobLog?> = _log

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message
    fun consumeMessage() { _message.value = null }
    fun say(msg: String) { _message.value = msg }

    private var soundJob: Job? = null
    private var previewJob: Job? = null
    private var meterJob: Job? = null
    private var recorder: VoiceRecorder? = null

    // ---------- Photo ----------

    /** Opens the flow on [uri] (or swaps the photo when it's already open, keeping the sound). */
    fun open(uri: Uri) {
        val cur = _state.value
        val jobDir = cur?.jobDir ?: File(Paths.jobsDir(ctx), "photo_" + System.currentTimeMillis()).apply { mkdirs() }
        val log = _log.value?.takeIf { cur != null } ?: JobLog("photo + sound").also { _log.value = it }
        _state.value = (cur ?: PhotoState(jobDir, null)).copy(photo = null, preview = null, crop = Crop(), photoError = null)
        viewModelScope.launch {
            try {
                val bmp = log.step("photo") { PhotoImport.load(ctx, uri) }
                log.add("photo", "${bmp.width}x${bmp.height}")
                _state.update { it?.copy(photo = bmp) }
                updatePreview()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.add("error", "photo: ${e.message}")
                _state.update { it?.copy(photoError = e.message ?: "Couldn't read the picture.") }
            }
        }
    }

    fun setCrop(c: Crop) {
        val s = _state.value ?: return
        if (c == s.crop) return
        val post = s.post
        _state.value = s.copy(
            crop = c,
            post = if (post?.editing != null) post.copy(looks = post.looks + (post.editing to SlideLook(c, s.caption, s.removeBg))) else post,
        )
        updatePreview()
    }

    private fun updatePreview() {
        previewJob?.cancel()
        previewJob = viewModelScope.launch {
            // A cut-out takes about a second: wait until the crop box rests.
            delay(if (_state.value?.removeBg == true) 350 else 100)
            val s = _state.value ?: return@launch
            val photo = s.photo ?: return@launch
            val crop = s.crop
            if (s.removeBg) _state.update { it?.copy(cutting = true) }
            val (bmp, note) = picture(photo, s)
            _state.update { if (it?.crop == crop && it.outline == s.outline && it.removeBg == s.removeBg && it.photo === photo) it.copy(preview = bmp, cutting = false, cutNote = note) else it }
        }
    }

    fun setOutline(on: Boolean) {
        Prefs.setOutline(on)
        _state.update { it?.copy(outline = on) }
        updatePreview()
    }

    private class Picture(val photo: Bitmap, val crop: Crop, val outline: Boolean, val removeBg: Boolean, val made: Pair<Bitmap, String?>)
    /** The last one made: saving uses the picture on screen instead of cutting it out again. */
    private var lastPicture: Picture? = null

    /** The sticker without its words, and why it kept its background although it shouldn't (else null). */
    private suspend fun picture(photo: Bitmap, s: PhotoState): Pair<Bitmap, String?> {
        lastPicture?.let { if (it.photo === photo && it.crop == s.crop && it.outline == s.outline && it.removeBg == s.removeBg && it.made.second == null) return it.made }
        var note: String? = null
        val cut = if (!s.removeBg) null else try {
            if (BackgroundRemover.prepare(ctx, _log.value)) BackgroundRemover.cutout(photo, s.crop, s.size, _log.value)
            else { note = (BackgroundRemover.state.value as? BackgroundRemover.ModelState.Unavailable)?.reason ?: "The cut-out model isn't ready"; null }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _log.value?.add("cutout!", "${e.javaClass.simpleName}: ${e.message}")
            note = if (e is BackgroundRemover.NoSubjectException) e.message else "Cut-out failed: ${e.message}"
            null
        }
        val made = (cut ?: withContext(Dispatchers.Default) { StickerImage.compose(photo, s.crop, s.size, s.outline) }) to note
        lastPicture = Picture(photo, s.crop, s.outline, s.removeBg, made)
        return made
    }

    fun setRemoveBg(on: Boolean) {
        val s = _state.value ?: return
        if (s.saving || on == s.removeBg) return
        _state.value = s.copy(removeBg = on, cutting = on, cutNote = null)
        updatePreview()
    }

    fun setCaption(c: Caption) {
        val s = _state.value ?: return
        if (c == s.caption || s.saving) return
        _state.value = s.copy(caption = c)
    }

    // ---------- Editing a stored sticker ----------

    /** The picture and sound as opened: unchanged, they are the stored source, so it's used again. */
    private var storedPhoto: Bitmap? = null
    private var storedSound: File? = null

    /** Reopens [t] from copies of its stored picture and sound. */
    fun openEdit(t: EditTarget) {
        val set = t.settings ?: return
        closeNow()
        val jobDir = File(Paths.jobsDir(ctx), "photo_" + System.currentTimeMillis()).apply { mkdirs() }
        val log = JobLog("edit ${t.stickerId}").also { _log.value = it }
        _state.value = PhotoState(jobDir, null, crop = set.crop, edit = t, outline = set.outline, caption = set.caption, removeBg = set.removeBg)
        storedPhoto = null
        storedSound = null
        viewModelScope.launch {
            try {
                val sound = File(jobDir, "sound_stored/${EditSource.SOUND}")
                val picture = File(jobDir, "photo")
                withContext(Dispatchers.IO) {
                    val src = t.sourceId?.let { Core.sourceDir(root, it) }?.let(::File)
                    val file = src?.let { d -> set.photo?.let { File(d, it) } }
                    check(file?.isFile == true) { "This sticker's stored photo is gone, so it can't be edited. The sticker itself is fine." }
                    file.copyTo(picture)
                    if (set.hasSound) File(src, EditSource.SOUND).takeIf { it.isFile }?.copyTo(sound)
                }
                val bmp = PhotoImport.load(ctx, Uri.fromFile(picture))
                if (_state.value?.jobDir != jobDir) return@launch
                storedPhoto = bmp
                _state.update { it?.copy(photo = bmp) }
                updatePreview()
                if (sound.isFile) {
                    storedSound = sound
                    fetch("the stored sticker") { _, _ ->
                        Fetched(sound, t.title, t.sourceUrl, wholeTake = false, range = set.start to set.end, origin = set.origin)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.add("error", "edit: ${e.message}")
                _state.update { if (it?.jobDir == jobDir) it.copy(photoError = e.message ?: "Couldn't open the sticker.") else it }
            }
        }
    }

    // ---------- Sound ----------

    fun setSource(src: SoundSource) {
        val s = _state.value ?: return
        if (s.sound is PhotoSound.Recording) return
        _state.value = s.copy(source = src)
    }

    /** (a) A reel / YouTube link, downloaded with the usual yt-dlp path. Text that isn't a link is a song name: YouTube search. */
    fun soundFromLink(text: String) {
        val link = runCatching { Core.extractLink(text) }.getOrNull()
        if (link == null) {
            if ("://" !in text && text.trim().length >= 2) soundFromSearch(text)
            else setSound(PhotoSound.Failed("No Instagram or YouTube link found in that text."))
            return
        }
        fetchSound(link.url, link.platform, DlOptions())
    }

    /** A song by name: the first YouTube match, audio only, at most 15 minutes. The found title shows in the clip editor. */
    fun soundFromSearch(query: String) {
        val q = query.filter { !it.isISOControl() }.trim().take(120)
        if (q.length < 2) return
        // "ytsearch1:" first, so a query can never be read as a yt-dlp option.
        fetchSound("ytsearch1:$q", "youtube", DlOptions(extra = listOf("-f", "ba/b", "--no-write-playlist-metafiles", "--match-filter", "duration<=900 & !is_live")), "search: $q")
    }

    private fun fetchSound(url: String, platform: String?, opts: DlOptions, what: String = url) {
        fetch(what) { dir, log ->
            if (YtDlp.neverUpdated(ctx)) {
                setSound(PhotoSound.Loading("Updating yt-dlp…", null, "First run: fetching the latest yt-dlp"))
                runCatching { log.step("update yt-dlp") { YtDlp.update(ctx, log) } }
                    .onFailure { log.add("update!", "update failed, using the current yt-dlp: ${it.message}") }
            }
            setSound(PhotoSound.Loading("Starting yt-dlp…", null))
            YtDlp.fileLock.withLock {
                log.add("job", "yt-dlp ${Prefs.ytDlpVersion ?: "(version not read yet)"} · force IPv4 ${Prefs.forceIpv4.value}")
                log.step("yt-dlp total") {
                    try {
                        Downloader.download(ctx, url, platform, dir, log, onProgress = { p ->
                            val stage = when {
                                p.detail.startsWith("Merging") -> "Merging…"
                                p.fraction != null -> "Downloading the sound…"
                                else -> "Finding the video…"
                            }
                            // yt-dlp's reader thread: don't bring "Downloading…" back after Cancel.
                            _state.update { if (it?.sound is PhotoSound.Loading) it.copy(sound = PhotoSound.Loading(stage, p.fraction, p.detail)) else it }
                        }, opts = opts)
                    } catch (e: DownloadException) {
                        if (url.startsWith("ytsearch1:") && "no video file was saved" in (e.message ?: "")) {
                            throw DownloadException("The best match is longer than 15 minutes (or live). Paste a link to the exact song instead.", e.raw)
                        }
                        throw e
                    }
                }
            }.let { Fetched(it.video, it.title, url.takeIf { u -> !u.startsWith("ytsearch1:") }, wholeTake = false) }
        }
    }

    /** (b) A local audio or video file. */
    fun soundFromFile(uri: Uri) {
        fetch(uri.lastPathSegment ?: "local file") { dir, log ->
            setSound(PhotoSound.Loading("Copying the file…", null, canCancel = false))
            log.step("copy") { LocalImport.copy(ctx, uri, dir) }.let { Fetched(it.video, it.title, null, wholeTake = false) }
        }
    }

    /** (c) A voice take. Call after RECORD_AUDIO is granted. */
    fun startRecording() {
        val s = _state.value ?: return
        if (s.sound is PhotoSound.Recording) return
        soundJob?.cancel()
        val rec = recorder ?: VoiceRecorder(ctx).also { recorder = it }
        val out = File(s.jobDir, "voice_${System.currentTimeMillis()}.m4a")
        try {
            rec.start(out) { stopRecording() }
        } catch (e: Exception) {
            _log.value?.add("error", "recorder: ${e.message}")
            setSound(PhotoSound.Failed("Couldn't start the microphone: ${e.message ?: "busy?"}"))
            return
        }
        _log.value?.add("voice", "recording started")
        setSound(PhotoSound.Recording(0, 0f))
        meterJob?.cancel()
        meterJob = viewModelScope.launch {
            while (rec.recording) {
                setSound(PhotoSound.Recording(rec.elapsedMs(), rec.level()))
                delay(60)
            }
        }
    }

    fun stopRecording() {
        val rec = recorder ?: return
        if (!rec.recording) return
        meterJob?.cancel()
        val took = rec.elapsedMs()
        val f = rec.stop()
        _log.value?.add("voice", "stopped after $took ms: ${f?.length()?.div(1024) ?: 0} KB")
        if (f == null) {
            setSound(PhotoSound.Failed("That take was too short. Hold on a little longer."))
            return
        }
        fetch("voice take") { _, _ -> Fetched(f, "Voice", null, wholeTake = true) }
    }

    fun cancelSound() {
        soundJob?.cancel()
        meterJob?.cancel()
        recorder?.release()
        setSound(PhotoSound.None)
    }

    private data class Fetched(val file: File, val title: String?, val sourceUrl: String?, val wholeTake: Boolean,
        /** A stored sticker's sound: the clip to open on, and where the file starts in the original. */
        val range: Pair<Double, Double>? = null, val origin: Double = 0.0,
    )

    private fun setSound(p: PhotoSound) = _state.update { it?.copy(sound = p) }

    /** Gets a sound file via [get], then reads its waveform and opens the clip selector on it. */
    private fun fetch(what: String, get: suspend (File, JobLog) -> Fetched) {
        val s = _state.value ?: return
        soundJob?.cancel()
        val log = _log.value ?: JobLog("photo + sound").also { _log.value = it }
        log.add("job", "sound from $what")
        val old = (s.sound as? PhotoSound.Ready)?.file
        val dir = File(s.jobDir, "sound_" + System.currentTimeMillis())
        soundJob = viewModelScope.launch {
            try {
                setSound(PhotoSound.Loading("Getting ready…", null))
                log.step("init") { Tools.ensureInit(ctx) }
                val f = get(dir, log)
                setSound(PhotoSound.Loading("Reading the sound…", null, canCancel = false))
                val pcm = File(dir.apply { mkdirs() }, "wave.pcm")
                val (wf, probe) = log.step("waveform") {
                    Audio.extractPcm(ctx, f.file, pcm, log)
                    val probe = withContext(Dispatchers.IO) { StickerImage.durationS(f.file) }
                    val buckets = (((probe ?: 60.0) * 20).toInt()).coerceIn(200, 6000)
                    withContext(Dispatchers.IO) { Core.waveform(pcm.absolutePath, Audio.PCM_RATE, buckets) } to probe
                }
                pcm.delete()
                val duration = probe?.takeIf { it > 0 } ?: wf.durationS
                if (duration < 0.3) throw DownloadException("There's no usable sound in that.")
                // A voice take opens on all of it (≤10 s anyway); anything else on its loudest 5 s.
                val range = if (f.range != null) Core.adjustClip(f.range.first, f.range.second, duration, Core.Handle.START)
                else if (f.wholeTake) Core.adjustClip(0.0, duration, duration, Core.Handle.END) else Core.defaultClip(duration, wf.peaks)
                log.add("job", "sound ready: ${"%.1f".format(duration)} s · ${log.timingSummary()}")
                withContext(Dispatchers.IO) { log.save(ctx) }
                if (old != null && old != f.file) old.parentFile?.takeIf { it != s.jobDir }?.deleteRecursively()
                setSound(PhotoSound.Ready(f.file, f.title, f.sourceUrl, duration, wf.peaks, range, f.origin, range.takeIf { f.range != null }))
            } catch (e: CancellationException) {
                throw e
            } catch (e: DownloadException) {
                dir.deleteRecursively()
                log.add("error", e.message ?: "failed")
                e.raw?.let { log.add("error", "stderr tail:\n$it") }
                log.save(ctx)
                setSound(PhotoSound.Failed(e.message ?: "Couldn't get the sound", e.suggestUpdate))
            } catch (e: Exception) {
                dir.deleteRecursively()
                log.add("error", "${e.javaClass.simpleName}: ${e.message}")
                log.save(ctx)
                setSound(PhotoSound.Failed(e.message ?: e.javaClass.simpleName))
            }
        }
    }

    fun adjust(start: Double, end: Double, handle: Core.Handle) {
        val s = _state.value ?: return
        val snd = s.sound as? PhotoSound.Ready ?: return
        _state.value = s.copy(sound = snd.copy(range = Core.adjustClip(start, end, snd.duration, handle)))
    }

    // ---------- Instagram photo posts ----------

    private var postJob: Job? = null
    private val postFiles = HashMap<Int, File>()

    /**
     * [url] is an Instagram post without video. Reads its info with yt-dlp (no login), downloads
     * the pictures, then: one picture → the normal flow with it pre-loaded; a carousel → the batch grid.
     * The post's song, when yt-dlp knows it, is looked up on YouTube.
     */
    fun openPost(url: String) {
        closeNow()
        postJob?.cancel()
        postFiles.clear()
        val jobDir = File(Paths.jobsDir(ctx), "photo_" + System.currentTimeMillis()).apply { mkdirs() }
        val log = JobLog("instagram photo post").also { _log.value = it }
        log.add("job", "photo post: $url")
        _state.value = PhotoState(jobDir, null, post = PostUi(loading = "Getting the post…"))
        fun post(f: (PostUi) -> PostUi) = _state.update { st -> st?.post?.let { st.copy(post = f(it)) } ?: st }
        postJob = viewModelScope.launch {
            try {
                log.step("init") { Tools.ensureInit(ctx) }
                val info = log.step("post info") { InstagramPhoto.fetchInfo(ctx, url, File(jobDir, "post"), log) }
                val images = info.slides.withIndex().filter { it.value.imageUrl != null }
                val videos = info.slides.count { it.video }
                log.add("post", "${info.slides.size} slides: ${images.size} pictures, $videos videos · song ${info.songQuery ?: "unknown"}")
                if (images.size == 1) {
                    val f = log.step("picture") { InstagramPhoto.downloadImage(images[0].value.imageUrl!!, File(jobDir, "post"), images[0].index) }
                    post { it.copy(loading = null, author = info.author, songGuess = info.songQuery, videoSlides = videos) }
                    open(android.net.Uri.fromFile(f))
                    if (info.songQuery != null) {
                        setSource(SoundSource.LINK)
                        soundFromSearch(info.songQuery)
                    }
                    return@launch
                }
                val slides = images.map { PostSlideUi(it.index, null, null) }
                post {
                    it.copy(
                        loading = "Getting the pictures… 0/${images.size}", author = info.author, carousel = true, slides = slides,
                        videoSlides = videos, songGuess = info.songQuery, selected = images.map { i -> i.index }.toSet(),
                    )
                }
                for ((n, img) in images.withIndex()) {
                    val f = InstagramPhoto.downloadImage(img.value.imageUrl!!, File(jobDir, "post"), img.index)
                    postFiles[img.index] = f
                    val thumb = withContext(Dispatchers.IO) { thumbOf(f) }
                    post { p ->
                        p.copy(
                            loading = if (n + 1 < images.size) "Getting the pictures… ${n + 1}/${images.size}" else null,
                            slides = p.slides.map { sl -> if (sl.index == img.index) sl.copy(thumb = thumb, file = f) else sl },
                        )
                    }
                }
                log.add("post", "all ${images.size} pictures downloaded")
                withContext(Dispatchers.IO) { log.save(ctx) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.add("error", "post: ${e.javaClass.simpleName}: ${e.message}")
                (e as? DownloadException)?.raw?.let { log.add("error", "stderr tail:\n$it") }
                log.save(ctx)
                val msg = e.message ?: "Couldn't get the post."
                post { it.copy(loading = null, error = msg) }
                _state.update { it?.copy(photoError = msg) }
            }
        }
    }

    private fun thumbOf(f: File, maxSide: Int = 320): Bitmap? = runCatching {
        val b = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(f.absolutePath, b)
        val o = android.graphics.BitmapFactory.Options().apply { inSampleSize = PhotoImport.sampleSize(b.outWidth, b.outHeight, maxSide) }
        android.graphics.BitmapFactory.decodeFile(f.absolutePath, o)
    }.getOrNull()

    fun toggleSlide(index: Int) = updatePost { it.copy(selected = if (index in it.selected) it.selected - index else it.selected + index) }

    fun selectAllSlides(all: Boolean) = updatePost { p ->
        p.copy(selected = if (all) p.slides.filter { it.file != null }.map { it.index }.toSet() else emptySet())
    }

    private fun updatePost(f: (PostUi) -> PostUi) = _state.update { st -> st?.post?.let { st.copy(post = f(it)) } ?: st }

    /** Opens the crop box on slide [index] (the centre 1:1 unless it was cropped before). */
    fun editSlide(index: Int) {
        val s = _state.value ?: return
        val file = postFiles[index] ?: return
        val look = s.post?.looks?.get(index) ?: SlideLook()
        updatePost { it.copy(editing = index) }
        _state.update { it?.copy(photo = null, preview = null, crop = look.crop, caption = look.caption, removeBg = look.removeBg, cutting = false, cutNote = null, photoError = null) }
        viewModelScope.launch {
            try {
                val bmp = PhotoImport.load(ctx, android.net.Uri.fromFile(file))
                // Still on this slide? (Back, or another slide, may have come first.)
                if (_state.value?.post?.editing != index) return@launch
                _state.update { it?.copy(photo = bmp) }
                updatePreview()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it?.copy(photoError = e.message ?: "Couldn't read the picture.") }
            }
        }
    }

    /** Remove background for every ticked slide, or for none of them. */
    fun setRemoveBgAll(on: Boolean) = updatePost { p ->
        p.copy(looks = p.looks + p.selected.associateWith { (p.looks[it] ?: SlideLook()).copy(removeBg = on) })
    }

    /** Back from a slide to the grid; what was chosen for it stays. */
    fun doneEditing() {
        val s = _state.value ?: return
        val i = s.post?.editing ?: return
        previewJob?.cancel()
        _state.value = s.copy(
            post = s.post.copy(editing = null, looks = s.post.looks + (i to SlideLook(s.crop, s.caption, s.removeBg))),
            photo = null, preview = null, photoError = null, crop = Crop(), caption = Caption(), removeBg = false, cutting = false, cutNote = null,
        )
    }

    /** The "Add the post's song to all" switch. Turning it on with a known song starts the lookup. */
    fun setWithSound(on: Boolean) {
        val s = _state.value ?: return
        val post = s.post ?: return
        _state.value = s.copy(post = post.copy(withSound = on), source = if (on && post.songGuess != null) SoundSource.LINK else s.source)
        if (on && post.songGuess != null && s.sound is PhotoSound.None) soundFromSearch(post.songGuess)
        if (!on && s.sound is PhotoSound.Loading) cancelSound()
    }

    // ---------- Saving ----------

    /** [packId] null = a new still pack named [newPackName] (blank = "My sounds N"). */
    fun save(packId: String?, newPackName: String?, quickAdd: Boolean, haveInPack: Int, emojis: List<String>, onSaved: (Editor.Saved, JobLog) -> Unit) {
        val s = _state.value ?: return
        val snd = s.sound as? PhotoSound.Ready
        if (snd == null && !s.silent) return
        val photo = s.photo ?: return
        val edit = s.edit
        if (s.saving) return
        fun stage(t: String) = _state.update { it?.copy(savingStage = t) }
        _state.value = s.copy(saving = true, savingStage = if (snd != null) "Encoding sound…" else "Making the image…")
        val log = _log.value ?: JobLog("photo + sound").also { _log.value = it }
        log.add("job", "${if (edit != null) "edit ${edit.stickerId}" else "make photo sticker"}: " +
            (snd?.let { "${Audio.fmt(it.range.start)} s + ${Audio.fmt(it.range.length)} s" } ?: "no sound") + ", crop ${s.crop}, outline ${s.outline}")
        viewModelScope.launch {
            try {
                val work = File(s.jobDir, "out").apply { mkdirs() }
                val sound = File(work, "sound.opus")
                // A sticker without a sound to be named after is named by its words.
                val words = s.caption.words()
                val title = snd?.title?.takeIf { it.isNotBlank() } ?: edit?.title ?: words ?: if (snd != null) "Photo sound" else "Photo"
                val shareCopy = snd?.let {
                    // The clip wasn't touched: the sticker's own sound, not a second encode of it.
                    val same = edit?.sound?.takeIf { f -> snd.madeRange == snd.range && f.isFile }
                    if (same != null) withContext(Dispatchers.IO) { same.copyTo(sound, overwrite = true) }
                    else log.step("encode") { Audio.encodeOpus(ctx, snd.file, snd.range.start, snd.range.length, sound, log) }
                    val info = withContext(Dispatchers.IO) { Core.checkSound(sound.absolutePath) }
                    log.add("check", "sound ok: $info")
                    File(Paths.sharedDir(ctx), safeName(title) + ".opus").also { f -> sound.copyTo(f, overwrite = true) }
                }

                stage("Making the image…")
                val image = File(work, "sticker.webp")
                val tray = File(work, "tray.png")
                val (bare, cutNote) = picture(photo, s)
                val cutout = s.removeBg && cutNote == null
                val main = withContext(Dispatchers.Default) { s.caption.drawOn(bare) }
                log.step("webp") {
                    withContext(Dispatchers.IO) {
                        StickerImage.writeWebp(main, image)
                        StickerImage.writeTray(main, tray)
                    }
                    log.add("check", "sticker.webp ${image.length() / 1024} KB, tray ${tray.length() / 1024} KB")
                }

                stage("Keeping the photo for later edits…")
                // Only the crop, clip or outline changed: the stored source is still the right one.
                val stored = edit?.sourceId?.takeIf { photo === storedPhoto && snd?.file == storedSound }
                val dir = File(work, "project")
                val staged = if (stored != null) null else log.step("project") {
                    EditSource.orNull(log) { stageSource(dir, snd, log) { listOf(EditSource.photo(photo, 0, dir)) } }
                }

                val fillers = if (edit != null) edit.fillers else if (quickAdd) fillersNeeded(haveInPack, 1) else 0
                val variants = if (fillers > 0) {
                    stage("Making the copies…")
                    log.step("fillers") {
                        withContext(Dispatchers.Default) {
                            val seen = mutableSetOf(image.readBytes().contentHashCode())
                            PhotoImport.fillerMarks(fillers).mapIndexedNotNull { i, (x, y) ->
                                val f = File(work, "variant_$i.webp")
                                StickerImage.writeWebp(PhotoImport.marked(main, x, y), f)
                                if (seen.add(f.readBytes().contentHashCode())) f else { f.delete(); null }
                            }.take(fillers)
                        }
                    }
                } else emptyList()

                stage("Saving…")
                val encode = JSONObject().put("kind", "photo").put("bytes", image.length()).put("crop", s.crop.toString())
                if (cutout) encode.put("cutout", true)
                snd?.let { encode.put("sound_start_s", it.range.start).put("sound_len_s", it.range.length) }
                val settings = photoSettings(staged?.photos?.first() ?: edit?.settings?.photo.orEmpty(), s.crop, s.outline, snd, staged?.offset ?: 0.0).copy(caption = s.caption.clean(), removeBg = cutout).toJson()
                val new = Core.NewSticker(
                    imagePath = image.absolutePath,
                    soundPath = if (snd != null) sound.absolutePath else "",
                    trayPath = tray.absolutePath,
                    title = title,
                    sourceUrl = snd?.sourceUrl,
                    emojis = emojis,
                    variantImagePaths = variants.map { it.absolutePath },
                    encode = encode,
                    project = when {
                        stored != null -> Core.NewProject(settings, sourceId = stored)
                        staged != null -> Core.NewProject(settings, sourceDir = dir.absolutePath)
                        else -> null
                    },
                )
                val (pack, result) = withContext(NonCancellable + Dispatchers.IO) {
                    if (edit != null) edit.packId to Core.replaceSticker(root, edit.packId, edit.stickerId, edit.packId, new)
                    else {
                        val id = packId ?: Core.createPack(root, newPackName?.takeIf { it.isNotBlank() }, false).identifier
                        try {
                            id to Core.addSticker(root, id, new)
                        } catch (e: Exception) {
                            if (packId == null) runCatching { Core.deletePack(root, id) }
                            throw e
                        }
                    }
                }
                val status = withContext(Dispatchers.IO) { Core.status(root, pack) }
                log.add("job", "saved to pack ${result.pack.name}: ${result.pack.stickers.size} stickers · ${log.timingSummary()}")
                log.save(ctx)
                ctx.contentResolver.notifyChange(StickerContentProvider.METADATA_URI, null)
                val notes = result.warnings + listOfNotNull(cutNote?.let { "Kept the background: $it." }) + if (stored == null && staged == null) listOf("Its photo couldn't be kept, so it can't be edited later.") else emptyList()
                closeNow()
                onSaved(
                    Editor.Saved(pack, result.pack.name, shareCopy, title, result, status, edited = edit != null, note = notes.joinToString(" ").ifBlank { null }),
                    log,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it?.copy(saving = false, savingStage = null) }
                log.add("error", "${e.javaClass.simpleName}: ${e.message}")
                log.save(ctx)
                _message.value = if (edit != null) "Couldn't save the change, the sticker is as it was: ${e.message}" else "Couldn't make the sticker: ${e.message}"
            }
        }
    }

    /** A photo source in the making: the pictures' names in it and where its sound starts. */
    private data class StagedPhotos(val photos: List<String>, val offset: Double)

    private suspend fun stageSource(dir: File, snd: PhotoSound.Ready?, log: JobLog, photos: suspend () -> List<String>): StagedPhotos {
        withContext(Dispatchers.IO) { EditSource.fresh(dir) }
        val names = photos()
        return StagedPhotos(names, snd?.let { EditSource.sound(ctx, it.file, it.duration, it.range, dir, log) } ?: 0.0)
    }

    private fun photoSettings(photo: String, crop: Crop, outline: Boolean, snd: PhotoSound.Ready?, offset: Double) = EditSettings(
        photo = photo, hasSound = snd != null, start = snd?.range?.start ?: 0.0, end = snd?.range?.end ?: 0.0, crop = crop,
        outline = outline, origin = snd?.origin ?: 0.0,
    ).shifted(offset)

    /**
     * Carousel batch: one sticker per ticked slide, in order, one at a time (the phone is slow and short
     * of RAM). Every sticker is the full still path (crop filling the canvas, WebP ≤100 KB, core
     * validators). No sound unless [PostUi.withSound] and a clip is ready: then one Opus encode is copied
     * to every sticker. The batch fills the chosen pack ([haveInPack] stickers, [chosenName]) up to 30 and
     * spills into new packs ("name 2", …); a new pack is named [newPackName] or after the post's author.
     * Stickers already saved stay when a later one fails.
     */
    fun saveBatch(
        packId: String?, chosenName: String?, newPackName: String?, quickAdd: Boolean, haveInPack: Int, emojis: List<String>,
        onSaved: (Editor.Saved, JobLog) -> Unit, say: (String) -> Unit,
    ) {
        val s = _state.value ?: return
        val post = s.post ?: return
        if (s.saving) return
        val picks = post.slides.filter { it.index in post.selected && it.file != null }.sortedBy { it.index }
        if (picks.isEmpty()) return
        val snd = (s.sound as? PhotoSound.Ready)?.takeIf { post.withSound }
        val chunks = BatchPlan.split(picks.size, if (packId != null) BatchPlan.PACK_MAX - haveInPack else null)
        val roomInChosen = packId != null && BatchPlan.PACK_MAX - haveInPack > 0
        val base = chosenName ?: newPackName?.takeIf { it.isNotBlank() } ?: BatchPlan.nameFromAuthor(post.author)
        val log = _log.value ?: JobLog("photo post").also { _log.value = it }
        _state.value = s.copy(saving = true, savingStage = "Making sticker 1 of ${picks.size}…")
        log.add("job", "batch: ${picks.size} stickers in ${chunks.size} pack(s) $chunks, sound ${snd != null}")
        viewModelScope.launch {
            var saved = 0
            /** Slides that should have been cut out and weren't. */
            var kept = 0
            var last: Core.AddResult? = null
            var lastPack: String? = null
            var failure: String? = null
            val packNames = ArrayList<String>()
            try {
                val work = File(s.jobDir, "out").apply { mkdirs() }
                var master: File? = null
                if (snd != null) {
                    _state.update { it?.copy(savingStage = "Encoding sound…") }
                    master = File(work, "sound_master.opus")
                    log.step("encode") { Audio.encodeOpus(ctx, snd.file, snd.range.start, snd.range.length, master, log) }
                    log.add("check", "sound ok: ${withContext(Dispatchers.IO) { Core.checkSound(master.absolutePath) }}")
                }
                // One source for the whole batch: every picked slide and the shared sound.
                _state.update { it?.copy(savingStage = "Keeping the photos for later edits…") }
                val projectDir = File(work, "project")
                val staged = EditSource.orNull(log) {
                    stageSource(projectDir, snd, log) {
                        // As imported (upright, at most the app's photo size), like a single photo's.
                        picks.map { p -> EditSource.photo(PhotoImport.load(ctx, Uri.fromFile(p.file!!)), p.index, projectDir) }
                    }
                }
                var sourceId: String? = null
                var next = 0
                for ((ci, size) in chunks.withIndex()) {
                    // The chosen pack takes the first chunk when it had room; everything else is a new pack.
                    val existing = ci == 0 && roomInChosen
                    val pack = if (existing) packId!! else withContext(Dispatchers.IO) {
                        Core.createPack(root, BatchPlan.newPackName(base, if (packId != null && !roomInChosen) ci + 1 else ci), false).identifier
                    }
                    var inPack = if (existing) haveInPack else 0
                    for (k in 0 until size) {
                        val slide = picks[next++]
                        _state.update { it?.copy(savingStage = "Making sticker $next of ${picks.size}…") }
                        val dir = File(work, "s$next").apply { mkdirs() }
                        val photo = PhotoImport.load(ctx, android.net.Uri.fromFile(slide.file!!))
                        val look = post.looks[slide.index] ?: SlideLook()
                        val crop = look.crop
                        val image = File(dir, "sticker.webp")
                        val tray = File(dir, "tray.png")
                        val (bare, cutNote) = picture(photo, s.copy(photo = photo, crop = crop, removeBg = look.removeBg))
                        val cutout = look.removeBg && cutNote == null
                        if (cutNote != null) kept++
                        val main = withContext(Dispatchers.Default) { look.caption.drawOn(bare) }
                        withContext(Dispatchers.IO) {
                            StickerImage.writeWebp(main, image)
                            if (k == 0) StickerImage.writeTray(main, tray)
                        }
                        val soundCopy = master?.let { m -> File(dir, "sound.opus").also { m.copyTo(it, overwrite = true) } }
                        // Fillers only for a tiny batch that leaves its pack under 3 (a batch of 3+ needs none).
                        val fillers = if (quickAdd && picks.size < 3 && k == size - 1 && inPack < 2) {
                            withContext(Dispatchers.Default) {
                                val seen = mutableSetOf(image.readBytes().contentHashCode())
                                PhotoImport.fillerMarks(2 - inPack).mapIndexedNotNull { i, (x, y) ->
                                    val f = File(dir, "variant_$i.webp")
                                    StickerImage.writeWebp(PhotoImport.marked(main, x, y), f)
                                    if (seen.add(f.readBytes().contentHashCode())) f else { f.delete(); null }
                                }.take(2 - inPack)
                            }
                        } else emptyList()
                        val title = "${post.author ?: "Instagram"} ${slide.index + 1}"
                        val project = staged?.let {
                            val settings = photoSettings(it.photos[next - 1], crop, s.outline, snd, it.offset).copy(caption = look.caption.clean(), removeBg = cutout).toJson()
                            if (saved == 0) Core.NewProject(settings, sourceDir = projectDir.absolutePath)
                            else sourceId?.let { id -> Core.NewProject(settings, sourceId = id) }
                        }
                        val r = withContext(Dispatchers.IO) {
                            Core.addSticker(
                                root, pack,
                                Core.NewSticker(
                                    imagePath = image.absolutePath,
                                    soundPath = soundCopy?.absolutePath ?: "",
                                    trayPath = if (k == 0) tray.absolutePath else null,
                                    title = title,
                                    sourceUrl = null,
                                    emojis = emojis,
                                    variantImagePaths = fillers.map { it.absolutePath },
                                    encode = JSONObject().put("kind", "photo").put("bytes", image.length()).put("crop", crop.toString())
                                        .put("slide", slide.index).also { e -> if (cutout) e.put("cutout", true) }.also { e -> snd?.let { e.put("sound_start_s", it.range.start).put("sound_len_s", it.range.length) } },
                                    project = project,
                                ),
                            )
                        }
                        if (saved == 0) sourceId = r.sourceId
                        saved++
                        last = r
                        lastPack = pack
                        inPack = r.pack.stickers.size
                        if (packNames.lastOrNull() != r.pack.name) packNames += r.pack.name
                        dir.deleteRecursively()
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log.add("error", "${e.javaClass.simpleName}: ${e.message}")
                failure = e.message ?: e.javaClass.simpleName
            }
            val r = last
            val pack = lastPack
            if (r == null || pack == null) {
                _state.update { it?.copy(saving = false, savingStage = null) }
                log.save(ctx)
                _message.value = "Couldn't make the stickers: ${failure ?: "nothing was saved"}"
                return@launch
            }
            val status = withContext(Dispatchers.IO) { Core.status(root, pack) }
            val shareCopy = snd?.let { sn ->
                File(Paths.sharedDir(ctx), safeName(sn.title ?: "Photo sound") + ".opus").also { f -> File(s.jobDir, "out/sound_master.opus").copyTo(f, overwrite = true) }
            }
            log.add("job", "batch saved $saved of ${picks.size} in $packNames · ${log.timingSummary()}")
            log.save(ctx)
            ctx.contentResolver.notifyChange(StickerContentProvider.METADATA_URI, null)
            val where = if (packNames.size > 1) " in ${packNames.size} packs (${packNames.joinToString(", ")})" else ""
            val note = listOfNotNull(
                if (failure != null) "Saved $saved of ${picks.size}$where. Stopped: $failure" else if (packNames.size > 1) "Saved $saved stickers$where." else null,
                if (kept > 0) "$kept kept ${if (kept == 1) "its" else "their"} background: no clear subject, or the cut-out didn't work." else null,
            ).joinToString(" ").ifEmpty { null }
            closeNow()
            note?.let(say)
            onSaved(Editor.Saved(pack, r.pack.name, shareCopy, "${post.author ?: "Instagram"} post", r, status), log)
        }
    }

    /** Closes the flow and deletes its work files. Ignored while saving (the save closes it itself). */
    fun close() {
        if (_state.value?.saving == true) return
        closeNow()
    }

    private fun closeNow() {
        postJob?.cancel()
        postFiles.clear()
        soundJob?.cancel()
        previewJob?.cancel()
        meterJob?.cancel()
        recorder?.release()
        val s = _state.value ?: return
        _state.value = null
        lastPicture = null
        viewModelScope.launch(Dispatchers.IO) { s.jobDir.deleteRecursively() }
    }

    private fun safeName(t: String?): String =
        (t ?: "sound").replace(Regex("[^A-Za-z0-9 _-]"), "").trim().take(40).ifBlank { "sound" }

    override fun onCleared() {
        recorder?.release()
    }
}
