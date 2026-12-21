package app.share2stik.ui

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.share2stik.Paths
import app.share2stik.core.Core
import app.share2stik.media.AnimatedSticker
import app.share2stik.media.Audio
import app.share2stik.media.Crop
import app.share2stik.media.Proxy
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
import app.share2stik.media.Sections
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
import kotlinx.coroutines.isActive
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
        val variants: Variants = Variants(),
        val saving: Boolean = false,
        val savingStage: String? = null,
    ) : Editor

    /**
     * Animated encodes of the current range + crop, one per slider stop, made in the background
     * (the chosen stop first, then its neighbours). Moving the slider swaps to a finished one.
     */
    data class Variants(
        /** Range + crop these belong to; stale when it differs from the editor's. */
        val key: String? = null,
        val results: Map<Int, AnimatedSticker.Result> = emptyMap(),
        /** Stop → why it can't fit. */
        val failed: Map<Int, String> = emptyMap(),
        /** Stop → size-model estimate, shown until the real file is ready. */
        val estimates: Map<Int, String> = emptyMap(),
        /** Stop → quality the model expects (for the "lower fps = sharper" hint). */
        val estimateQ: Map<Int, Int> = emptyMap(),
        /** Stop being encoded right now. */
        val working: Int? = null,
        /** "Optimizing video…", "Measuring sizes…" or null. */
        val stage: String? = null,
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
    private var saveJob: Job? = null
    /** Bumped per job, so late callbacks from an old job are ignored. */
    @Volatile private var jobSeq = 0
    /** Folder of the job on screen (any state): Clear cache leaves it alone. */
    @Volatile private var currentJobDir: File? = null
    private var proxy: Proxy? = null
    private val _proxyProgress = MutableStateFlow<StateFlow<Float>>(MutableStateFlow(0f))
    /** How much of the fast working copy is built (quiet "Optimizing…" indicator). */
    val proxyProgress: StateFlow<StateFlow<Float>> = _proxyProgress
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
        start(link.url) { jobDir, log -> download(link.url, link.platform, jobDir, log, link.startS) }
    }

    fun openLocal(uri: Uri) {
        start(uri.lastPathSegment ?: "local video") { jobDir, log ->
            _editor.value = Editor.Preparing("Copying video…", null, false)
            log.step("copy") { LocalImport.copy(ctx, uri, jobDir) }
        }
    }

    /** Long videos (> 2 min) stop after resolving and open this picker (SectionPicker.kt). */
    val sectionPicker = SectionPickerHost()

    private suspend fun download(url: String, platform: String?, jobDir: File, log: JobLog, linkStartS: Double? = null): SourceMedia {
        val seq = jobSeq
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
        _editor.value = Editor.Preparing("Checking video…", null, true)
        log.add("job", "yt-dlp ${Prefs.ytDlpVersion ?: "(version not read yet)"} · force IPv4 ${Prefs.forceIpv4.value}")
        // Sections.fetch takes YtDlp.fileLock itself, and not while the section picker waits.
        // "yt-dlp total" includes time spent in the section picker; "section download" is the real cost there.
        return log.step("yt-dlp total") {
            Sections.fetch(ctx, url, platform, jobDir, log, ask = { probe -> sectionPicker.ask(url, probe, linkStartS) }) { p ->
                val stage = when {
                    p.detail.startsWith("Merging") -> "Merging audio and video…"
                    p.fraction != null -> "Downloading (≤720p)…"
                    else -> "Checking video…"
                }
                // Called on yt-dlp's reader thread: never bring the screen back after Back/cancel.
                if (seq != jobSeq) return@fetch
                _editor.update { cur ->
                    if (cur !is Editor.Preparing) return@update cur
                    val since = cur.takeIf { it.stage == stage }?.since ?: android.os.SystemClock.elapsedRealtime()
                    Editor.Preparing(stage, p.fraction, true, p.detail, since)
                }
            }
        }
    }

    private fun start(what: String, fetch: suspend (File, JobLog) -> SourceMedia) {
        cancelJob()
        jobSeq++
        val jobDir = File(Paths.jobsDir(ctx), "job_" + System.currentTimeMillis())
        currentJobDir = jobDir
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
                // A section opens on the part the user marked; anything else on the loudest 5 s.
                val range = media.section?.let { sec ->
                    val off = sec.start - sec.dlStart
                    Core.adjustClip(off, off + (sec.end - sec.start), duration, Core.Handle.START)
                } ?: Core.defaultClip(duration, wf.peaks)
                val size = withContext(Dispatchers.IO) { StickerImage.videoSize(media.video) }
                log.add("job", "ready: ${"%.1f".format(duration)} s video, ${size?.width}x${size?.height} · ${log.timingSummary()}")
                withContext(Dispatchers.IO) { log.save(ctx) }
                _editor.value = Editor.Ready(
                    media, duration, wf.peaks, range, range.start, null, size,
                    animated = size != null, motionStop = Prefs.motionStop.value, autoMotion = Prefs.motionStop.value == 0,
                )
                if (size != null) {
                    // Fast working copy for sticker encodes, built in the background from the selection outwards.
                    proxy = Proxy(ctx, media.video, File(jobDir, "proxy"), size, duration, log).also {
                        it.focus(range.start, range.length)
                        it.start(viewModelScope)
                        _proxyProgress.value = it.progress
                    }
                }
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
        if (state is Editor.Ready) {
            // Back while saving: the save job cleans up (and removes a pack it just created).
            if (state.saving) saveJob?.cancel() else state.media.jobDir.deleteRecursively()
        }
        _editor.value = Editor.Closed
    }

    /** Stops everything working on the current job: download, proxy, variant encodes. */
    private fun cancelJob() {
        jobSeq++
        job?.cancel()
        job = null
        animJob?.cancel()
        animJob = null
        proxy?.stop()
        proxy = null
        _proxyProgress.value = MutableStateFlow(0f)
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
                val keep = setOfNotNull(currentJobDir, (_editor.value as? Editor.Saved)?.soundFile)
                var n = 0L
                for (d in dirs) d.listFiles()?.filter { it !in keep }?.forEach { f ->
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
        proxy?.focus(r.start, r.length)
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
        if (on) scheduleAnim() else animJob?.cancel()
    }

    /** Slider: no ffmpeg here. A finished stop shows at once; the background loop does this stop next. */
    fun setMotion(stop: Int) {
        val s = _editor.value as? Editor.Ready ?: return
        if (stop == s.motionStop && !s.autoMotion) return
        _editor.value = s.copy(motionStop = stop, autoMotion = false)
        _log.value?.add("anim", "slider → ${AnimatedSticker.FPS_STOPS[stop]} fps: " +
            (s.variants.results[stop]?.let { "ready, ${it.label()}" } ?: s.variants.estimates[stop] ?: "waiting for the size model"))
        if (s.variants.key == s.animKey() && animJob?.isActive != true) scheduleAnim()
    }

    private fun updatePreview(t: Double) {
        previewJob?.cancel()
        previewJob = viewModelScope.launch {
            delay(120) // debounce while dragging
            val s = _editor.value as? Editor.Ready ?: return@launch
            val bmp = withContext(Dispatchers.Default) { StickerImage.compose(StickerImage.frameAt(s.media.video, t), s.crop, s.video) }
            _editor.update { cur -> if (cur is Editor.Ready && cur.frameTime == t) cur.copy(preview = bmp) else cur }
        }
    }

    private fun Editor.Ready.animKey() = "${Audio.fmt(range.start)}|${Audio.fmt(range.end)}|$crop"

    private fun Editor.Ready.animJob() = proxy?.let { AnimatedSticker.Job(it, range.start, range.length, crop) }

    private var animJob: Job? = null
    private var animSeq = 0

    private fun setVariants(key: String, f: (Editor.Variants) -> Editor.Variants) =
        _editor.update { if (it is Editor.Ready && it.variants.key == key) it.copy(variants = f(it.variants)) else it }

    /**
     * ~600 ms after the range or crop settles: wait for the proxy to cover the clip, measure the
     * size model, then encode every slider stop, nearest to the chosen stop first, one at a time
     * at low priority. A range/crop change cancels and starts over; the slider only reorders.
     */
    private fun scheduleAnim() {
        animJob?.cancel()
        val s0 = _editor.value as? Editor.Ready ?: return
        if (!s0.animated || s0.saving) return
        val key = s0.animKey()
        if (s0.variants.key != key) {
            s0.variants.results.values.forEach { it.file.delete() }
            _editor.value = s0.copy(variants = Editor.Variants(key = key, stage = "Waiting…"))
        }
        animJob = viewModelScope.launch {
            if ((_editor.value as? Editor.Ready)?.variants?.results?.isEmpty() != false) delay(600)
            val s = _editor.value as? Editor.Ready ?: return@launch
            val job = s.animJob() ?: return@launch
            val log = _log.value
            val work = File(s.media.jobDir, "anim")
            try {
                if (!job.proxy.covers(job.startS, job.lengthS)) {
                    setVariants(key) { it.copy(stage = "Optimizing video…") }
                    val t0 = System.nanoTime()
                    job.proxy.await(job.startS, job.lengthS)
                    log?.add("anim", "proxy covers the clip after %.1f s".format(java.util.Locale.ROOT, (System.nanoTime() - t0) / 1e9))
                }
                val model = AnimatedSticker.cachedModel(job) ?: run {
                    setVariants(key) { it.copy(stage = "Measuring sizes…") }
                    AnimatedSticker.model(ctx, job, work, log)
                }
                val estimates = AnimatedSticker.FPS_STOPS.indices.associateWith { model.estimateLabel(AnimatedSticker.FPS_STOPS[it], job.lengthS) }
                val estimateQ = AnimatedSticker.FPS_STOPS.indices.mapNotNull { i ->
                    model.pick(AnimatedSticker.FPS_STOPS[i], job.lengthS)?.let { i to AnimatedSticker.ladder[it].q }
                }.toMap()
                log?.add("anim", "estimates: " + estimates.values.joinToString(" | "))
                _editor.update { cur ->
                    if (cur !is Editor.Ready || cur.variants.key != key) cur
                    else {
                        val stop = if (cur.autoMotion) model.autoStop(job.lengthS) else cur.motionStop
                        cur.copy(motionStop = stop, variants = cur.variants.copy(estimates = estimates, estimateQ = estimateQ, stage = null))
                    }
                }
                while (isActive) {
                    val cur = _editor.value as? Editor.Ready ?: return@launch
                    if (cur.variants.key != key || cur.saving) return@launch
                    val v = cur.variants
                    val next = AnimatedSticker.FPS_STOPS.indices
                        .filter { it !in v.results && it !in v.failed }
                        .minByOrNull { kotlin.math.abs(it - cur.motionStop) * 2 + (if (it > cur.motionStop) 1 else 0) }
                        ?: break
                    val fps = AnimatedSticker.FPS_STOPS[next]
                    setVariants(key) { it.copy(working = next) }
                    try {
                        val res = log?.step("animated webp $fps fps") {
                            AnimatedSticker.make(ctx, job, model, fps, File(work, "variant_${++animSeq}_$fps.webp"), work, log)
                        } ?: AnimatedSticker.make(ctx, job, model, fps, File(work, "variant_${++animSeq}_$fps.webp"), work, null)
                        setVariants(key) { it.copy(results = it.results + (next to res), working = null) }
                    } catch (e: AnimatedSticker.TooBigException) {
                        log?.add("anim", "$fps fps: ${e.message}")
                        setVariants(key) { it.copy(failed = it.failed + (next to (e.message ?: "too big")), working = null) }
                    }
                }
                log?.add("anim", "all stops done · ${log.timingSummary()}")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log?.add("error", "animated preview: ${e.message}")
                setVariants(key) { it.copy(stage = null, working = null, error = e.message) }
            }
        }
    }

    /** For a stop that can't fit at all: the nearest lower-fps stop that isn't known to fail. */
    fun fallbackStop(s: Editor.Ready): Int? =
        (s.motionStop + 1..AnimatedSticker.FPS_STOPS.lastIndex).firstOrNull { it !in s.variants.failed }

    /**
     * The chosen stop's file, encoding it now if the background loop hasn't got to it yet. If
     * even the softest picture can't fit at that fps, steps down to lower fps (and says so).
     */
    private suspend fun chosenAnimated(s: Editor.Ready, log: JobLog): AnimatedSticker.Result {
        val fresh = s.variants.key == s.animKey()
        val job = s.animJob() ?: throw IllegalStateException("Can't read the video's size")
        val work = File(s.media.jobDir, "anim")
        for (stop in s.motionStop..AnimatedSticker.FPS_STOPS.lastIndex) {
            if (fresh && stop in s.variants.failed) continue
            s.variants.results[stop]?.takeIf { fresh && it.file.exists() }?.let {
                log.add("anim", "using the finished encode: ${it.label()}")
                if (stop != s.motionStop) say("Saved at ${it.fps} fps: ${AnimatedSticker.FPS_STOPS[s.motionStop]} fps can't fit 500 KB")
                return it
            }
            val model = AnimatedSticker.cachedModel(job) ?: AnimatedSticker.model(ctx, job, work, log)
            val fps = AnimatedSticker.FPS_STOPS[stop]
            try {
                val r = log.step("animated webp $fps fps") { AnimatedSticker.make(ctx, job, model, fps, File(work, "final_$fps.webp"), work, log) }
                if (stop != s.motionStop) say("Saved at $fps fps: ${AnimatedSticker.FPS_STOPS[s.motionStop]} fps can't fit 500 KB")
                return r
            } catch (e: AnimatedSticker.TooBigException) {
                log.add("anim", "${e.message}; trying a lower fps")
            }
        }
        throw AnimatedSticker.TooBigException(AnimatedSticker.FPS_STOPS.last())
    }

    // ---------- Saving ----------

    /** [packId] null = create a new pack named [newPackName] (blank = "My sounds N"). */
    fun save(packId: String?, newPackName: String?, quickAdd: Boolean) {
        val s = _editor.value as? Editor.Ready ?: return
        if (s.saving) return
        animJob?.cancel()
        _editor.value = s.copy(saving = true, savingStage = "Encoding sound…")
        val log = _log.value ?: JobLog(s.media.title ?: "sticker").also { _log.value = it }
        log.add("job", "make ${if (s.animated) "animated" else "still"} sticker: ${Audio.fmt(s.range.start)} s + ${Audio.fmt(s.range.length)} s, crop ${s.crop}")
        fun stage(t: String) = _editor.update { if (it is Editor.Ready) it.copy(savingStage = t) else it }
        var createdPack: String? = null
        saveJob = viewModelScope.launch {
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
                    stage("Encoding animation…")
                    anim = chosenAnimated(s, log)
                    anim.file.copyTo(image, overwrite = true)
                    // Keep the chosen one, drop the other stops' files.
                    File(work, "anim").listFiles()?.filter { it.name.startsWith("variant_") && it != anim.file }?.forEach { it.delete() }
                    encode = anim.encodeJson()
                    log.add("check", "sticker.webp ${anim.label()} · ${anim.frames} frames · ${anim.durationMs} ms (sound ${info.optLong("duration_ms")} ms)")
                    log.step("tray") {
                        val first = withContext(Dispatchers.Default) { StickerImage.compose(StickerImage.frameAt(s.media.video, s.range.start), s.crop, s.video) }
                        withContext(Dispatchers.IO) { StickerImage.writeTray(first, tray) }
                    }
                } else {
                    stage("Making the image…")
                    log.step("webp") {
                        val main = withContext(Dispatchers.Default) {
                            StickerImage.compose(StickerImage.frameAt(s.media.video, s.frameTime), s.crop, s.video)
                        }
                        withContext(Dispatchers.IO) {
                            StickerImage.writeWebp(main, image)
                            StickerImage.writeTray(main, tray)
                        }
                        log.add("check", "sticker.webp ${image.length() / 1024} KB, tray ${tray.length() / 1024} KB")
                    }
                    encode = JSONObject().put("kind", "still").put("frame_s", s.frameTime).put("bytes", image.length())
                }
                encode.put("crop", s.crop.toString())

                val pack = packId ?: withContext(Dispatchers.IO) {
                    Core.createPack(root, newPackName?.takeIf { it.isNotBlank() }, s.animated).identifier
                }.also { createdPack = it }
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
                createdPack = null // it has a sticker now
                proxy?.stop() // it writes into the job folder
                withContext(Dispatchers.IO) { work.deleteRecursively() }
                notifyWhatsApp()
                refresh()
                result.warnings.firstOrNull()?.let { say(it) }
                if (isActive && _editor.value is Editor.Ready) {
                    _editor.value = Editor.Saved(pack, result.pack.name, shareCopy, s.media.title, result, status)
                }
            } catch (e: CancellationException) {
                // Back while saving: don't leave an empty "My sounds N" behind (10-pack limit).
                withContext(NonCancellable + Dispatchers.IO) {
                    createdPack?.let { runCatching { Core.deletePack(root, it) } }
                    log.add("job", "save cancelled" + (createdPack?.let { ", removed the new empty pack" } ?: ""))
                    log.save(ctx)
                    s.media.jobDir.deleteRecursively()
                }
                refresh()
                throw e
            } catch (e: Exception) {
                createdPack?.let { id -> withContext(Dispatchers.IO) { runCatching { Core.deletePack(root, id) } } }
                _editor.update { cur -> if (cur is Editor.Ready) cur.copy(saving = false, savingStage = null) else cur }
                log.add("error", "${e.javaClass.simpleName}: ${e.message}")
                log.save(ctx)
                say("Couldn't make the sticker: ${e.message}")
            }
        }
    }

    /**
     * Quick add fillers, each a distinct file. Still: neighbouring frames (±0.5 s, ±1 s…).
     * Animated: the same clip and sound re-encoded a few quality steps lower.
     */
    private suspend fun makeVariants(s: Editor.Ready, count: Int, dir: File, anim: AnimatedSticker.Result?, log: JobLog): List<File> {
        val out = mutableListOf<File>()
        val seen = mutableSetOf<Int>()
        if (anim != null) {
            // Same clip and sound (no lip-sync drift), a couple of quality steps apart.
            val job = s.animJob() ?: return out
            for (step in 1..count + 1) {
                if (out.size >= count) break
                val f = File(dir, "variant_${out.size}.webp")
                val ok = AnimatedSticker.remake(ctx, job, anim, step, f, File(dir, "anim"), log)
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
                val bmp = StickerImage.compose(StickerImage.frameAt(s.media.video, t), s.crop, s.video)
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

    /** Photo + sound hands its saved sticker over here, so the usual saved screen follows. */
    fun showSaved(saved: Editor.Saved, log: JobLog) {
        cancelJob()
        _log.value = log
        refresh()
        _editor.value = saved
    }

    fun closeEditor() {
        val s = _editor.value
        cancelJob()
        if (s is Editor.Ready) s.media.jobDir.deleteRecursively()
        currentJobDir = null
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
        cancelJob()
        saveJob?.cancel()
    }
}
