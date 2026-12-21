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
import app.share2stik.media.Crop
import app.share2stik.media.DownloadException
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
    ) : PhotoSound
}

data class PhotoState(
    val jobDir: File,
    val photo: Bitmap?,
    val crop: Crop = Crop(),
    /** 512 still preview (cropped, letterboxed, outlined). */
    val preview: Bitmap? = null,
    val source: SoundSource = SoundSource.LINK,
    val sound: PhotoSound = PhotoSound.None,
    val saving: Boolean = false,
    val savingStage: String? = null,
    val photoError: String? = null,
) {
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
        _state.value = s.copy(crop = c)
        updatePreview()
    }

    private fun updatePreview() {
        previewJob?.cancel()
        previewJob = viewModelScope.launch {
            delay(100)
            val s = _state.value ?: return@launch
            val photo = s.photo ?: return@launch
            val crop = s.crop
            val bmp = withContext(Dispatchers.Default) { StickerImage.compose(photo, crop, s.size) }
            _state.update { if (it?.crop == crop && it.photo === photo) it.copy(preview = bmp) else it }
        }
    }

    // ---------- Sound ----------

    fun setSource(src: SoundSource) {
        val s = _state.value ?: return
        if (s.sound is PhotoSound.Recording) return
        _state.value = s.copy(source = src)
    }

    /** (a) A reel / YouTube link, downloaded with the usual yt-dlp path. */
    fun soundFromLink(text: String) {
        val link = runCatching { Core.extractLink(text) }.getOrNull()
        if (link == null) {
            setSound(PhotoSound.Failed("No Instagram or YouTube link found in that text."))
            return
        }
        fetch(link.url) { dir, log ->
            if (YtDlp.neverUpdated()) {
                setSound(PhotoSound.Loading("Updating yt-dlp…", null, "First run: fetching the latest yt-dlp"))
                runCatching { log.step("update yt-dlp") { YtDlp.update(ctx, log) } }
                    .onFailure { log.add("update!", "update failed, using the current yt-dlp: ${it.message}") }
            }
            setSound(PhotoSound.Loading("Starting yt-dlp…", null))
            YtDlp.fileLock.withLock {
                log.add("job", "yt-dlp ${Prefs.ytDlpVersion ?: "(version not read yet)"} · force IPv4 ${Prefs.forceIpv4.value}")
                log.step("yt-dlp total") {
                    Downloader.download(ctx, link.url, link.platform, dir, log, onProgress = { p ->
                        val stage = when {
                            p.detail.startsWith("Merging") -> "Merging…"
                            p.fraction != null -> "Downloading the sound…"
                            else -> "Finding the video…"
                        }
                        // yt-dlp's reader thread: don't bring "Downloading…" back after Cancel.
                        _state.update { if (it?.sound is PhotoSound.Loading) it.copy(sound = PhotoSound.Loading(stage, p.fraction, p.detail)) else it }
                    })
                }
            }.let { Fetched(it.video, it.title, it.sourceUrl, wholeTake = false) }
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

    private data class Fetched(val file: File, val title: String?, val sourceUrl: String?, val wholeTake: Boolean)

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
                val range = if (f.wholeTake) Core.adjustClip(0.0, duration, duration, Core.Handle.END) else Core.defaultClip(duration, wf.peaks)
                log.add("job", "sound ready: ${"%.1f".format(duration)} s · ${log.timingSummary()}")
                withContext(Dispatchers.IO) { log.save(ctx) }
                if (old != null && old != f.file) old.parentFile?.takeIf { it != s.jobDir }?.deleteRecursively()
                setSound(PhotoSound.Ready(f.file, f.title, f.sourceUrl, duration, wf.peaks, range))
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

    // ---------- Saving ----------

    /** [packId] null = a new still pack named [newPackName] (blank = "My sounds N"). */
    fun save(packId: String?, newPackName: String?, quickAdd: Boolean, haveInPack: Int, onSaved: (Editor.Saved, JobLog) -> Unit) {
        val s = _state.value ?: return
        val snd = s.sound as? PhotoSound.Ready ?: return
        val photo = s.photo ?: return
        if (s.saving) return
        fun stage(t: String) = _state.update { it?.copy(savingStage = t) }
        _state.value = s.copy(saving = true, savingStage = "Encoding sound…")
        val log = _log.value ?: JobLog("photo + sound").also { _log.value = it }
        log.add("job", "make photo sticker: ${Audio.fmt(snd.range.start)} s + ${Audio.fmt(snd.range.length)} s, crop ${s.crop}")
        viewModelScope.launch {
            try {
                val work = File(s.jobDir, "out").apply { mkdirs() }
                val sound = File(work, "sound.opus")
                log.step("encode") { Audio.encodeOpus(ctx, snd.file, snd.range.start, snd.range.length, sound, log) }
                val info = withContext(Dispatchers.IO) { Core.checkSound(sound.absolutePath) }
                log.add("check", "sound ok: $info")
                val title = snd.title?.takeIf { it.isNotBlank() } ?: "Photo sound"
                val shareCopy = File(Paths.sharedDir(ctx), safeName(title) + ".opus")
                sound.copyTo(shareCopy, overwrite = true)

                stage("Making the image…")
                val image = File(work, "sticker.webp")
                val tray = File(work, "tray.png")
                val size = s.size
                log.step("webp") {
                    val main = withContext(Dispatchers.Default) { StickerImage.compose(photo, s.crop, size) }
                    withContext(Dispatchers.IO) {
                        StickerImage.writeWebp(main, image)
                        StickerImage.writeTray(main, tray)
                    }
                    log.add("check", "sticker.webp ${image.length() / 1024} KB, tray ${tray.length() / 1024} KB")
                }

                val pack = packId ?: withContext(Dispatchers.IO) {
                    Core.createPack(root, newPackName?.takeIf { it.isNotBlank() }, false).identifier
                }
                val variants = if (quickAdd && haveInPack < 2) {
                    stage("Making Quick-add fillers…")
                    log.step("fillers") {
                        withContext(Dispatchers.Default) {
                            val seen = mutableSetOf(image.readBytes().contentHashCode())
                            val base = StickerImage.compose(photo, s.crop, size)
                            PhotoImport.fillerMarks(2 - haveInPack).mapIndexedNotNull { i, (x, y) ->
                                val f = File(work, "variant_$i.webp")
                                val b = base.copy(android.graphics.Bitmap.Config.ARGB_8888, true)
                                android.graphics.Canvas(b).drawRect(x.toFloat(), y.toFloat(), x + 2f, y + 2f,
                                    android.graphics.Paint().apply { color = android.graphics.Color.argb(6, 255, 255, 255) })
                                StickerImage.writeWebp(b, f)
                                if (seen.add(f.readBytes().contentHashCode())) f else { f.delete(); null }
                            }.take(2 - haveInPack)
                        }
                    }
                } else emptyList()

                stage("Saving…")
                val encode = JSONObject().put("kind", "photo").put("bytes", image.length()).put("crop", s.crop.toString())
                    .put("sound_start_s", snd.range.start).put("sound_len_s", snd.range.length)
                val result = withContext(Dispatchers.IO) {
                    Core.addSticker(
                        root, pack,
                        Core.NewSticker(
                            imagePath = image.absolutePath,
                            soundPath = sound.absolutePath,
                            trayPath = tray.absolutePath,
                            title = title,
                            sourceUrl = snd.sourceUrl,
                            variantImagePaths = variants.map { it.absolutePath },
                            encode = encode,
                        ),
                    )
                }
                val status = withContext(Dispatchers.IO) { Core.status(root, pack) }
                log.add("job", "saved to pack ${result.pack.name}: ${result.pack.stickers.size} stickers · ${log.timingSummary()}")
                log.save(ctx)
                ctx.contentResolver.notifyChange(StickerContentProvider.METADATA_URI, null)
                result.warnings.firstOrNull()?.let { _message.value = it }
                closeNow()
                onSaved(Editor.Saved(pack, result.pack.name, shareCopy, title, result, status), log)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it?.copy(saving = false, savingStage = null) }
                log.add("error", "${e.javaClass.simpleName}: ${e.message}")
                log.save(ctx)
                _message.value = "Couldn't make the sticker: ${e.message}"
            }
        }
    }

    /** Closes the flow and deletes its work files. Ignored while saving (the save closes it itself). */
    fun close() {
        if (_state.value?.saving == true) return
        closeNow()
    }

    private fun closeNow() {
        soundJob?.cancel()
        previewJob?.cancel()
        meterJob?.cancel()
        recorder?.release()
        val s = _state.value ?: return
        _state.value = null
        viewModelScope.launch(Dispatchers.IO) { s.jobDir.deleteRecursively() }
    }

    private fun safeName(t: String?): String =
        (t ?: "sound").replace(Regex("[^A-Za-z0-9 _-]"), "").trim().take(40).ifBlank { "sound" }

    override fun onCleared() {
        recorder?.release()
    }
}
