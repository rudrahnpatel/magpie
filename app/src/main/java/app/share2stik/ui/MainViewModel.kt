package app.share2stik.ui

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.share2stik.Paths
import app.share2stik.core.Core
import app.share2stik.media.AnimatedSticker
import app.share2stik.media.BackgroundRemover
import app.share2stik.media.CutModel
import app.share2stik.media.Cutout
import app.share2stik.media.CutoutEncode
import app.share2stik.media.MaskCache
import app.share2stik.media.Audio
import app.share2stik.media.Crop
import app.share2stik.media.VideoSize
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import org.json.JSONObject
import app.share2stik.media.DownloadException
import app.share2stik.media.Downloader
import app.share2stik.media.LocalImport
import app.share2stik.media.SourceMedia
import app.share2stik.media.StickerImage
import app.share2stik.media.JobLog
import app.share2stik.media.Tools
import app.share2stik.media.YtDlp
import app.share2stik.Prefs
import app.share2stik.wa.StickerContentProvider
import app.share2stik.wa.WhatsApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/** Filmstrip thumbnails for a window of the video. */
data class Filmstrip(val video: String = "", val startS: Double = 0.0, val spanS: Double = 0.0, val frames: List<ImageBitmap?> = emptyList()) {
    fun sameWindow(o: Filmstrip) = video == o.video && kotlin.math.abs(startS - o.startS) < 0.05 && kotlin.math.abs(spanS - o.spanS) < 0.05
}

sealed interface Editor {
    data object Closed : Editor

    /** [progress] null = unknown (no endless animation: the UI shows elapsed time instead). */
    data class Preparing(
        val stage: String,
        val progress: Float?,
        val canCancel: Boolean,
        val detail: String? = null,
        val since: Long = android.os.SystemClock.elapsedRealtime(),
    ) : Editor

    data class Failed(
        val message: String,
        val retry: (() -> Unit)?,
        val suggestUpdate: Boolean,
        val networkHint: Boolean = false,
        /** yt-dlp/ffmpeg stderr tail, shown in debug mode. */
        val raw: String? = null,
    ) : Editor

    data class Ready(
        val media: SourceMedia,
        val duration: Double,
        val peaks: FloatArray,
        val range: Core.Range,
        /** Time of the frame used for the still sticker (inside the clip). */
        val frameTime: Double,
        /** Still preview (512, cropped, letterboxed). */
        val preview: Bitmap?,
        val video: VideoSize?,
        val crop: Crop = Crop(),
        val animated: Boolean = true,
        /** Index into [AnimatedSticker.FPS_STOPS]. */
        val motionStop: Int = 0,
        /** True until the user moves the slider: the encoder then picks the smoothest fps that looks fine. */
        val autoMotion: Boolean = true,
        val anim: AnimPreview = AnimPreview(),
        val saving: Boolean = false,
        val savingStage: String? = null,
        /** Still only: cut the subject out of the frame ([app.share2stik.media.BackgroundRemover]). */
        val removeBg: Boolean = false,
        /** Why the last still preview kept its background (no subject, model missing …), else null. */
        val cutoutNote: String? = null,
        /** Animated cut-out: which model, and how far segmenting the clip's frames is (null = idle). */
        val cutModel: CutModel = CutModel.PERSON,
        val cutProgress: MaskCache.Progress? = null,
    ) : Editor

    /** The live animated preview: the real encode of the current selection. */
    data class AnimPreview(
        val busy: Boolean = false,
        val result: AnimatedSticker.Result? = null,
        /** What [result] was made from; stale when it differs from the editor's current key. */
        val key: String? = null,
        val error: String? = null,
    )

    data class Saved(
        val packId: String,
        val packName: String,
        val soundFile: File?,
        val title: String?,
        val result: Core.AddResult,
        val status: Core.Status,
    ) : Editor
}

class MainViewModel(app: Application) : AndroidViewModel(app) {
    private val ctx get() = getApplication<Application>()
    private val root get() = Paths.storeRoot(ctx).absolutePath

    private val _packs = MutableStateFlow<List<Core.PackEntry>>(emptyList())
    val packs: StateFlow<List<Core.PackEntry>> = _packs

    private val _editor = MutableStateFlow<Editor>(Editor.Closed)
    val editor: StateFlow<Editor> = _editor

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message

    /** The current job's log (debug panel). */
    private val _log = MutableStateFlow<JobLog?>(null)
    val log: StateFlow<JobLog?> = _log

    private val _ytDlpVersion = MutableStateFlow(Prefs.ytDlpVersion)
    val ytDlpVersion: StateFlow<String?> = _ytDlpVersion
    private val _updating = MutableStateFlow(false)
    val updating: StateFlow<Boolean> = _updating

    private var job: Job? = null
    private var previewJob: Job? = null
    private var updateJob: Job? = null

    init {
        refresh()
        cleanOldJobs()
        // Keep yt-dlp fresh: on first launch and then at most once a day, in the background.
        if (YtDlp.updateDue()) updateYtDlp(quiet = true)
        else if (Prefs.ytDlpVersion == null) viewModelScope.launch { _ytDlpVersion.value = runCatching { YtDlp.readVersion(ctx) }.getOrNull() }
    }

    fun consumeMessage() {
        _message.value = null
    }

    fun say(msg: String) {
        _message.value = msg
    }

    fun refresh() {
        viewModelScope.launch {
            _packs.value = withContext(Dispatchers.IO) {
                runCatching { syncWithWhatsApp(Core.listPacks(root)) }.getOrElse { say(it.message ?: "Couldn't read packs"); emptyList() }
            }
        }
    }

    /**
     * Asks WhatsApp which packs it already has (the official whitelist check), so "Add" vs
     * "Update in WhatsApp" stays right even if the pack was removed inside WhatsApp.
     */
    private fun syncWithWhatsApp(list: List<Core.PackEntry>): List<Core.PackEntry> {
        if (!WhatsApp.anyInstalled(ctx)) return list
        var changed = false
        for (e in list) {
            val inWa = WhatsApp.isWhitelisted(ctx, e.pack.identifier)
            if (inWa != e.pack.addedToWhatsApp) {
                runCatching { Core.setAdded(root, e.pack.identifier, inWa) }
                changed = true
            }
        }
        return if (changed) Core.listPacks(root) else list
    }

    private fun notifyWhatsApp() {
        ctx.contentResolver.notifyChange(StickerContentProvider.METADATA_URI, null)
    }

    // ---------- Starting a sticker ----------

    fun openSharedText(text: String) {
        val link = runCatching { Core.extractLink(text) }.getOrNull()
        if (link == null) {
            _editor.value = Editor.Failed("No video link found in what was shared.", null, false)
            return
        }
        start(link.url) { jobDir, log -> download(link.url, link.platform, jobDir, log) }
    }

    fun openLocal(uri: Uri) {
        start(uri.lastPathSegment ?: "local video") { jobDir, log ->
            _editor.value = Editor.Preparing("Copying video…", null, false)
            log.step("copy") { LocalImport.copy(ctx, uri, jobDir) }
        }
    }

    private suspend fun download(url: String, platform: String?, jobDir: File, log: JobLog): SourceMedia {
        // A fresh install ships an old yt-dlp; Instagram/YouTube break those. Update before the first download.
        if (YtDlp.neverUpdated()) {
            _editor.value = Editor.Preparing("Updating yt-dlp…", null, true, "First run: fetching the latest yt-dlp")
            updateJob?.join()
            if (YtDlp.neverUpdated()) {
                runCatching { log.step("update yt-dlp") { YtDlp.update(ctx, log) } }
                    .onFailure { log.add("update!", "update failed, using the current yt-dlp: ${it.message}") }
                _ytDlpVersion.value = Prefs.ytDlpVersion
            }
        }
        _editor.value = Editor.Preparing("Starting yt-dlp…", null, true)
        return YtDlp.fileLock.withLock {
            log.add("job", "yt-dlp ${Prefs.ytDlpVersion ?: "(version not read yet)"} · force IPv4 ${Prefs.forceIpv4.value}")
            log.step("yt-dlp total") {
                Downloader.download(ctx, url, platform, jobDir, log) { p ->
                    val stage = when {
                        p.detail.startsWith("Merging") -> "Merging audio and video…"
                        p.fraction != null -> "Downloading (≤720p)…"
                        else -> "Finding the video…"
                    }
                    val cur = _editor.value
                    val since = (cur as? Editor.Preparing)?.takeIf { it.stage == stage }?.since ?: android.os.SystemClock.elapsedRealtime()
                    _editor.value = Editor.Preparing(stage, p.fraction, true, p.detail, since)
                }
            }
        }
    }

    private fun start(what: String, fetch: suspend (File, JobLog) -> SourceMedia) {
        cancelJob()
        val jobDir = File(Paths.jobsDir(ctx), "job_" + System.currentTimeMillis())
        val retry = { start(what, fetch) }
        val log = JobLog(what)
        _log.value = log
        log.add("job", "new job: $what")
        job = viewModelScope.launch {
            try {
                _editor.value = Editor.Preparing("Getting ready…", null, true)
                log.step("init") { Tools.ensureInit(ctx) }
                val media = fetch(jobDir, log)
                _editor.value = Editor.Preparing("Reading the sound…", null, false)
                val pcm = File(jobDir, "wave.pcm")
                val (wf, probe) = log.step("waveform") {
                    Audio.extractPcm(ctx, media.video, pcm, log)
                    val probe = withContext(Dispatchers.IO) { StickerImage.durationS(media.video) }
                    val buckets = (((probe ?: 60.0) * 20).toInt()).coerceIn(200, 6000)
                    withContext(Dispatchers.IO) { Core.waveform(pcm.absolutePath, Audio.PCM_RATE, buckets) } to probe
                }
                pcm.delete()
                val duration = probe?.takeIf { it > 0 } ?: wf.durationS
                if (duration < 0.2) throw DownloadException("This video has no usable sound.")
                val range = Core.defaultClip(duration, wf.peaks)
                val size = withContext(Dispatchers.IO) { StickerImage.videoSize(media.video) }
                log.add("job", "ready: ${"%.1f".format(duration)} s video, ${size?.width}x${size?.height} · ${log.timingSummary()}")
                withContext(Dispatchers.IO) { log.save(ctx) }
                _editor.value = Editor.Ready(
                    media, duration, wf.peaks, range, range.start, null, size,
                    animated = size != null, motionStop = Prefs.motionStop.value, autoMotion = Prefs.motionStop.value == 0,
                )
                updatePreview(range.start)
                scheduleAnim()
            } catch (e: CancellationException) {
                log.add("job", "cancelled")
                withContext(NonCancellable) { log.save(ctx) }
                throw e
            } catch (e: DownloadException) {
                jobDir.deleteRecursively()
                log.add("error", e.message ?: "Download failed")
                e.raw?.let { log.add("error", "stderr tail:\n$it") }
                log.save(ctx)
                _editor.value = Editor.Failed(e.message ?: "Download failed", retry, e.suggestUpdate, e.networkHint, e.raw)
            } catch (e: Exception) {
                jobDir.deleteRecursively()
                log.add("error", "${e.javaClass.simpleName}: ${e.message}")
                log.save(ctx)
                _editor.value = Editor.Failed(e.message ?: e.javaClass.simpleName, retry, false, raw = e.stackTraceToString().take(2000))
            }
        }
    }

    fun cancel() {
        val state = _editor.value
        cancelJob()
        if (state is Editor.Ready) state.media.jobDir.deleteRecursively()
        _editor.value = Editor.Closed
    }

    private fun cancelJob() {
        job?.cancel()
        job = null
    }

    /** Manual or scheduled yt-dlp update. [then] runs afterwards (e.g. retry a failed download). */
    fun updateYtDlp(quiet: Boolean = false, then: (() -> Unit)? = null) {
        if (updateJob?.isActive == true) return
        updateJob = viewModelScope.launch {
            _updating.value = true
            val log = JobLog("yt-dlp update")
            if (!quiet) { say("Updating yt-dlp…"); _log.value = log }
            val msg = runCatching { YtDlp.update(ctx, log) }.getOrElse {
                log.add("update!", "failed: ${it.message}")
                "yt-dlp update failed: ${it.message}"
            }
            log.save(ctx)
            _ytDlpVersion.value = Prefs.ytDlpVersion
            _updating.value = false
            if (!quiet) say(msg)
            then?.invoke()
        }
    }

    /** Deletes downloads, work files, shared copies and yt-dlp's cache. Returns freed bytes. */
    fun clearCache() {
        viewModelScope.launch {
            val freed = withContext(Dispatchers.IO) {
                val dirs = listOf(Paths.jobsDir(ctx), Paths.sharedDir(ctx), File(ctx.cacheDir, "yt-dlp-cache"))
                val active = (_editor.value as? Editor.Ready)?.media?.jobDir
                var n = 0L
                for (d in dirs) d.listFiles()?.filter { it != active }?.forEach { f ->
                    n += f.walkBottomUp().filter { it.isFile }.sumOf { it.length() }
                    f.deleteRecursively()
                }
                n
            }
            say("Cleared ${freed / 1024} KB")
        }
    }

    private fun cleanOldJobs() {
        viewModelScope.launch(Dispatchers.IO) {
            val cutoff = System.currentTimeMillis() - 6 * 3600_000L
            Paths.jobsDir(ctx).listFiles()?.filter { it.lastModified() < cutoff }?.forEach { it.deleteRecursively() }
            Paths.sharedDir(ctx).listFiles()?.filter { it.lastModified() < cutoff }?.forEach { it.delete() }
        }
    }

    // ---------- Clip selector ----------

    fun adjust(start: Double, end: Double, handle: Core.Handle) {
        val s = _editor.value as? Editor.Ready ?: return
        val r = Core.adjustClip(start, end, s.duration, handle)
        val frame = s.frameTime.coerceIn(r.start, r.end)
        _editor.value = s.copy(range = r, frameTime = frame)
        if (frame != s.frameTime || handle != Core.Handle.END) updatePreview(frame)
        scheduleAnim()
    }

    fun setFrame(t: Double) {
        val s = _editor.value as? Editor.Ready ?: return
        val f = t.coerceIn(s.range.start, s.range.end)
        _editor.value = s.copy(frameTime = f)
        updatePreview(f)
    }

    fun setCrop(c: Crop) {
        val s = _editor.value as? Editor.Ready ?: return
        if (c == s.crop) return
        _editor.value = s.copy(crop = c)
        updatePreview(s.frameTime)
        scheduleAnim()
    }

    fun setAnimated(on: Boolean) {
        val s = _editor.value as? Editor.Ready ?: return
        _editor.value = s.copy(animated = on)
        if (!on && s.removeBg) prepareStillCutout()
        scheduleAnim()
    }

    fun setMotion(stop: Int) {
        val s = _editor.value as? Editor.Ready ?: return
        if (stop == s.motionStop && !s.autoMotion) return
        _editor.value = s.copy(motionStop = stop, autoMotion = false)
        scheduleAnim()
    }

    private fun updatePreview(t: Double) {
        previewJob?.cancel()
        previewJob = viewModelScope.launch {
            delay(120) // debounce while dragging
            val s = _editor.value as? Editor.Ready ?: return@launch
            val (bmp, note) = stillImage(s, t, _log.value)
            _editor.update { cur ->
                if (cur is Editor.Ready && cur.frameTime == t && cur.removeBg == s.removeBg && cur.crop == s.crop) cur.copy(preview = bmp, cutoutNote = note) else cur
            }
        }
    }

    fun setRemoveBg(on: Boolean) {
        val s = _editor.value as? Editor.Ready ?: return
        if (on == s.removeBg) return
        _editor.value = s.copy(removeBg = on, cutoutNote = null)
        if (s.animated) { scheduleAnim(); return }
        if (on) prepareStillCutout() else updatePreview(s.frameTime)
    }

    /** Still cut-out: make sure the Play services model is there, then redraw the preview. */
    private fun prepareStillCutout() {
        viewModelScope.launch {
            BackgroundRemover.prepare(ctx, _log.value)
            (_editor.value as? Editor.Ready)?.takeIf { it.removeBg && !it.animated }?.let { updatePreview(it.frameTime) }
        }
        (_editor.value as? Editor.Ready)?.let { updatePreview(it.frameTime) }
    }

    /**
     * The still sticker image at [t]: the cut-out when "Remove background" is on and works,
     * otherwise the normal cropped frame. Second value: why the cut-out wasn't used (null if it was or wasn't asked for).
     */
    private suspend fun stillImage(s: Editor.Ready, t: Double, log: JobLog?): Pair<Bitmap, String?> {
        if (s.removeBg && !s.animated) {
            val note = when (val st = BackgroundRemover.state.value) {
                is BackgroundRemover.ModelState.Ready -> {
                    val frame = StickerImage.frameAt(s.media.video, t, BackgroundRemover.GRAB_MAX)
                    if (frame != null) {
                        try {
                            return BackgroundRemover.cutout(frame, s.crop, s.video, log) to null
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: BackgroundRemover.NoSubjectException) {
                            e.message
                        } catch (e: Exception) {
                            log?.add("cutout!", "${e.javaClass.simpleName}: ${e.message}")
                            "Cut-out failed: ${e.message}"
                        }
                    } else "Couldn't read this frame"
                }
                is BackgroundRemover.ModelState.Unavailable -> st.reason
                else -> "The cut-out model is still downloading"
            }
            val plain = withContext(Dispatchers.Default) { StickerImage.compose(StickerImage.frameAt(s.media.video, t), s.crop, s.video) }
            return plain to note
        }
        return withContext(Dispatchers.Default) { StickerImage.compose(StickerImage.frameAt(s.media.video, t), s.crop, s.video) } to null
    }

    fun setCutModel(m: CutModel) {
        val s = _editor.value as? Editor.Ready ?: return
        if (m == s.cutModel) return
        _editor.value = s.copy(cutModel = m, cutoutNote = null)
        scheduleAnim()
    }

    /**
     * The animated job, with the subject cut out when "Remove background" is on: segments the
     * clip's frames not cached yet ([MaskCache], progress in [Editor.Ready.cutProgress]), then
     * the subject's box over the clip inside the crop. Falls back to the plain job with a note.
     */
    private suspend fun animJobFor(s: Editor.Ready, log: JobLog?, startS: Double = s.range.start, lengthS: Double = s.range.length): AnimatedSticker.Job? {
        val job = s.animJob() ?: return null
        if (!s.removeBg || s.video == null) return job
        fun note(n: String?) = _editor.update { if (it is Editor.Ready) it.copy(cutoutNote = n, cutProgress = null) else it }
        return try {
            val masks = MaskCache.ensure(ctx, s.media.video, s.video, s.media.jobDir, s.cutModel, startS, lengthS, log) { p ->
                _editor.update { if (it is Editor.Ready) it.copy(cutProgress = p) else it }
            }
            val region = CutoutEncode.region(masks, s.crop, s.video, s.range.start, s.range.length)
            if (region == null) {
                note(if (s.cutModel == CutModel.PERSON) "No person found in this clip (try Any subject)" else "No clear subject found in this clip")
                job
            } else {
                note(null)
                job.copy(cutout = Cutout(masks, region))
            }
        } catch (e: CancellationException) {
            _editor.update { if (it is Editor.Ready) it.copy(cutProgress = null) else it }
            throw e
        } catch (e: Exception) {
            log?.add("cutout!", "${e.javaClass.simpleName}: ${e.message}")
            note("Cut-out failed: ${e.message}")
            job
        }
    }

    private fun Editor.Ready.animKey() = "${range.start}|${range.end}|$crop|${if (autoMotion) "auto" else motionStop}|${if (removeBg) cutModel.name else "-"}"

    private fun Editor.Ready.animJob() = video?.let { AnimatedSticker.Job(media.video, it, range.start, range.length, crop) }

    private var animJob: Job? = null
    private var animSeq = 0

    /** Re-encodes the animated preview ~400 ms after the last change; a newer change cancels it. */
    private fun scheduleAnim() {
        animJob?.cancel()
        val s0 = _editor.value as? Editor.Ready ?: return
        if (!s0.animated || s0.saving) return
        if (s0.anim.key == s0.animKey() && s0.anim.result != null) return
        _editor.update { if (it is Editor.Ready) it.copy(anim = it.anim.copy(busy = true, error = null)) else it }
        animJob = viewModelScope.launch {
            delay(400)
            val s = _editor.value as? Editor.Ready ?: return@launch
            val key = s.animKey()
            val log = _log.value
            try {
                val res = encodeAnimated(s, File(s.media.jobDir, "preview_${++animSeq}.webp"), log)
                _editor.update { cur ->
                    if (cur !is Editor.Ready) return@update cur
                    cur.anim.result?.file?.takeIf { it != res.file }?.delete()
                    cur.copy(anim = Editor.AnimPreview(false, res, key), motionStop = AnimatedSticker.FPS_STOPS.indexOf(res.fps))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log?.add("error", "animated preview: ${e.message}")
                _editor.update { if (it is Editor.Ready) it.copy(anim = it.anim.copy(busy = false, error = e.message, key = key)) else it }
            }
        }
    }

    private suspend fun encodeAnimated(s: Editor.Ready, out: File, log: JobLog?): AnimatedSticker.Result {
        val job = animJobFor(s, log) ?: throw IllegalStateException("Can't read the video's size")
        val work = File(s.media.jobDir, "anim")
        suspend fun encode(j: AnimatedSticker.Job): AnimatedSticker.Result {
            val stop = if (s.autoMotion) AnimatedSticker.autoStop(ctx, j, work, log) else s.motionStop
            if (s.autoMotion) _editor.update { if (it is Editor.Ready && it.autoMotion) it.copy(motionStop = stop) else it }
            val fps = AnimatedSticker.FPS_STOPS[stop]
            return log?.step("animated webp $fps fps") { AnimatedSticker.make(ctx, j, fps, out, work, log) }
                ?: AnimatedSticker.make(ctx, j, fps, out, work, null)
        }
        if (job.cutout == null) return encode(job)
        return try {
            encode(job)
        } catch (e: CancellationException) {
            throw e
        } catch (e: AnimatedSticker.TooBigException) {
            throw e
        } catch (e: Exception) {
            // The cut-out graph failed in ffmpeg: keep the sticker, with its background.
            log?.add("cutout!", "cut-out encode failed, encoding with the background: ${e.message}")
            _editor.update { if (it is Editor.Ready) it.copy(cutoutNote = "Cut-out encode failed") else it }
            encode(job.copy(cutout = null))
        }
    }

    // ---------- Saving ----------

    /** [packId] null = create a new pack named [newPackName] (blank = "My sounds N"). */
    fun save(packId: String?, newPackName: String?, quickAdd: Boolean) {
        val s = _editor.value as? Editor.Ready ?: return
        if (s.saving) return
        animJob?.cancel()
        _editor.value = s.copy(saving = true, savingStage = "Encoding sound…")
        val log = _log.value ?: JobLog(s.media.title ?: "sticker").also { _log.value = it }
        log.add("job", "make ${if (s.animated) "animated" else if (s.removeBg) "still cut-out" else "still"} sticker: ${Audio.fmt(s.range.start)} s + ${Audio.fmt(s.range.length)} s, crop ${s.crop}")
        fun stage(t: String) = _editor.update { if (it is Editor.Ready) it.copy(savingStage = t) else it }
        viewModelScope.launch {
            try {
                val work = s.media.jobDir
                val sound = File(work, "sound.opus")
                log.step("encode") { Audio.encodeOpus(ctx, s.media.video, s.range.start, s.range.length, sound, log) }
                val info = withContext(Dispatchers.IO) { Core.checkSound(sound.absolutePath) }
                log.add("check", "sound ok: $info")
                // Keep a copy for "Share as audio" (the store moves the original into the pack).
                val shareCopy = File(Paths.sharedDir(ctx), safeName(s.media.title) + ".opus")
                sound.copyTo(shareCopy, overwrite = true)

                val image = File(work, "sticker.webp")
                val tray = File(work, "tray.png")
                var encode: JSONObject
                var anim: AnimatedSticker.Result? = null
                if (s.animated) {
                    stage(if (s.removeBg) "Cutting out and encoding…" else "Encoding animation…")
                    val ready = s.anim.result?.takeIf { s.anim.key == s.animKey() && it.file.exists() }
                    anim = if (ready != null) {
                        log.add("anim", "using the preview encode: ${ready.label()}")
                        ready
                    } else encodeAnimated(s, File(work, "anim_final.webp"), log)
                    anim.file.copyTo(image, overwrite = true)
                    encode = anim.encodeJson()
                    log.add("check", "sticker.webp ${anim.label()} · ${anim.frames} frames · ${anim.durationMs} ms (sound ${info.optLong("duration_ms")} ms)")
                    log.step("tray") {
                        val first = withContext(Dispatchers.Default) { StickerImage.compose(StickerImage.frameAt(s.media.video, s.range.start), s.crop, s.video) }
                        withContext(Dispatchers.IO) { StickerImage.writeTray(first, tray) }
                    }
                } else {
                    if (s.removeBg) {
                        stage("Getting the cut-out model…")
                        // Don't let a stalled model download hold the Make button: fall back after 20 s.
                        kotlinx.coroutines.withTimeoutOrNull(20_000) { BackgroundRemover.prepare(ctx, log) }
                    }
                    stage(if (s.removeBg) "Cutting out the subject…" else "Making the image…")
                    var cutout = false
                    log.step("webp") {
                        val (main, note) = stillImage(s, s.frameTime, log)
                        cutout = s.removeBg && note == null
                        if (s.removeBg && note != null) say("Kept the background: $note")
                        withContext(Dispatchers.IO) {
                            StickerImage.writeWebp(main, image)
                            StickerImage.writeTray(main, tray)
                        }
                        log.add("check", "sticker.webp ${image.length() / 1024} KB, tray ${tray.length() / 1024} KB")
                    }
                    encode = JSONObject().put("kind", "still").put("frame_s", s.frameTime).put("bytes", image.length())
                    if (cutout) encode.put("cutout", true)
                }
                encode.put("crop", s.crop.toString())

                val pack = packId ?: withContext(Dispatchers.IO) {
                    Core.createPack(root, newPackName?.takeIf { it.isNotBlank() }, s.animated).identifier
                }
                val have = _packs.value.firstOrNull { it.pack.identifier == pack }?.status?.count ?: 0
                val variants = if (quickAdd && have < 2) {
                    stage("Making Quick-add fillers…")
                    log.step("fillers") { makeVariants(s, 2 - have, work, anim, log) }
                } else emptyList()

                stage("Saving…")
                val result = withContext(Dispatchers.IO) {
                    Core.addSticker(
                        root, pack,
                        Core.NewSticker(
                            imagePath = image.absolutePath,
                            soundPath = sound.absolutePath,
                            trayPath = tray.absolutePath,
                            title = s.media.title,
                            sourceUrl = s.media.sourceUrl,
                            variantImagePaths = variants.map { it.absolutePath },
                            encode = encode,
                        ),
                    )
                }
                val status = withContext(Dispatchers.IO) { Core.status(root, pack) }
                log.add("job", "saved to pack ${result.pack.name}: ${result.pack.stickers.size} stickers · ${log.timingSummary()}")
                log.save(ctx)
                withContext(Dispatchers.IO) { work.deleteRecursively() }
                notifyWhatsApp()
                refresh()
                result.warnings.firstOrNull()?.let { say(it) }
                _editor.value = Editor.Saved(pack, result.pack.name, shareCopy, s.media.title, result, status)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _editor.update { cur -> if (cur is Editor.Ready) cur.copy(saving = false, savingStage = null) else cur }
                log.add("error", "${e.javaClass.simpleName}: ${e.message}")
                log.save(ctx)
                say("Couldn't make the sticker: ${e.message}")
            }
        }
    }

    /**
     * Quick add fillers, each a distinct file. Still: neighbouring frames (±0.5 s, ±1 s…).
     * Animated: the same clip shifted by ±0.3 s (±0.6 s…), encoded with the settings that fit.
     */
    private suspend fun makeVariants(s: Editor.Ready, count: Int, dir: File, anim: AnimatedSticker.Result?, log: JobLog): List<File> {
        val out = mutableListOf<File>()
        val seen = mutableSetOf<Int>()
        if (anim != null) {
            val job = animJobFor(s, log, s.range.start - 0.9, s.range.length + 1.8) ?: return out
            val latest = (s.duration - s.range.length).coerceAtLeast(0.0)
            val starts = listOf(0.3, -0.3, 0.6, -0.6, 0.9, -0.9).map { (s.range.start + it).coerceIn(0.0, latest) }
                .filter { kotlin.math.abs(it - s.range.start) > 0.1 }.distinct()
            for (st in starts) {
                if (out.size >= count) break
                val f = File(dir, "variant_${out.size}.webp")
                val ok = try {
                    AnimatedSticker.remake(ctx, job.copy(startS = st), anim.fps, anim.rung, f, File(dir, "anim"), log)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.add("error", "filler at ${Audio.fmt(st)} s: ${e.message}")
                    false
                }
                val h = if (ok) f.readBytes().contentHashCode() else 0
                if (ok && seen.add(h)) out += f else f.delete()
            }
            return out
        }
        return withContext(Dispatchers.Default) {
            val offsets = listOf(0.5, -0.5, 1.0, -1.0, 1.5, -1.5)
            val times = offsets.map { (s.frameTime + it).coerceIn(0.0, (s.duration - 0.05).coerceAtLeast(0.0)) }
                .filter { kotlin.math.abs(it - s.frameTime) > 0.2 }.distinct()
            for (t in times) {
                if (out.size >= count + 1) break // one spare in case a frame is unreadable
                val bmp = stillImage(s, t, log).first
                val f = File(dir, "variant_${out.size}.webp")
                StickerImage.writeWebp(bmp, f)
                val h = f.readBytes().contentHashCode()
                if (seen.add(h)) out += f else f.delete()
            }
            out
        }
    }

    // ---------- Filmstrip ----------

    private val _filmstrip = MutableStateFlow(Filmstrip())
    val filmstrip: StateFlow<Filmstrip> = _filmstrip
    private var stripJob: Job? = null

    /** Thumbnails across [startS, startS + spanS] for the clip selector's strip. */
    fun loadFilmstrip(startS: Double, spanS: Double, count: Int) {
        val s = _editor.value as? Editor.Ready ?: return
        val want = Filmstrip(s.media.video.path, startS, spanS)
        if (_filmstrip.value.sameWindow(want) && _filmstrip.value.frames.size == count) return
        stripJob?.cancel()
        stripJob = viewModelScope.launch {
            delay(150)
            val times = List(count) { startS + spanS * (it + 0.5) / count }
            val bmps = StickerImage.thumbnails(s.media.video, times, 160)
            _filmstrip.value = want.copy(frames = bmps.map { it?.asImageBitmap() })
        }
    }

    fun closeEditor() {
        val s = _editor.value
        if (s is Editor.Ready) s.media.jobDir.deleteRecursively()
        _editor.value = Editor.Closed
    }

    // ---------- Library ----------

    fun deleteSticker(pack: String, sticker: String) = libraryOp { Core.deleteSticker(root, pack, sticker) }
    fun deletePack(pack: String) = libraryOp { Core.deletePack(root, pack) }
    fun renamePack(pack: String, name: String) = libraryOp { Core.renamePack(root, pack, name) }
    fun createPack(name: String?, animated: Boolean) = libraryOp { Core.createPack(root, name, animated) }
    fun markAdded(pack: String) = libraryOp { Core.setAdded(root, pack, true) }

    private fun libraryOp(op: () -> Unit) {
        viewModelScope.launch {
            val err = withContext(Dispatchers.IO) { runCatching(op).exceptionOrNull() }
            if (err != null) say(err.message ?: "Failed")
            notifyWhatsApp()
            refresh()
        }
    }

    fun soundFile(pack: String, file: String): File? = Core.assetPath(root, pack, file)?.let(::File)
    fun imageFile(pack: String, file: String): File = File(File(Paths.storeRoot(ctx), "packs/$pack"), file)

    private fun safeName(t: String?): String =
        (t ?: "sound").replace(Regex("[^A-Za-z0-9 _-]"), "").trim().take(40).ifBlank { "sound" }

    override fun onCleared() {
        job?.cancel()
    }
}
