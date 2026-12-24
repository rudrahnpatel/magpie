package app.share2stik.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.share2stik.Paths
import app.share2stik.core.Core
import app.share2stik.core.ReplayCore
import app.share2stik.media.AnimatedSticker
import app.share2stik.media.EditSettings
import app.share2stik.media.EditSource
import app.share2stik.media.PhotoImport
import app.share2stik.media.BackgroundRemover
import app.share2stik.media.CutModel
import app.share2stik.media.Cutout
import app.share2stik.media.CutoutEncode
import app.share2stik.media.MaskCache
import app.share2stik.media.Audio
import app.share2stik.media.Caption
import app.share2stik.media.Crop
import app.share2stik.media.PhotoPostException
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
import kotlinx.coroutines.flow.receiveAsFlow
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
        val title: String = "Couldn't get the video",
    ) : Editor

    data class Ready(
        val media: SourceMedia,
        val duration: Double,
        val peaks: FloatArray,
        val range: Core.Range,
        /** Time of the frame used for the still sticker (inside the clip). */
        val frameTime: Double,
        /** Still preview (512, cropped, letterboxed), without [caption]. */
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
        /** Still only: cut the subject out of the frame ([app.share2stik.media.BackgroundRemover]). */
        val removeBg: Boolean = false,
        /** Why the last still preview kept its background (no subject, model missing …), else null. */
        val cutoutNote: String? = null,
        /** Animated cut-out: which model, and how far segmenting the clip's frames is (null = idle). */
        val cutModel: CutModel = CutModel.PERSON,
        val cutProgress: MaskCache.Progress? = null,
        /** Set when this session changes a stored sticker instead of making a new one. */
        val edit: EditTarget? = null,
        /** Set for a one-tap Restore / Remove background: a progress screen instead of the editor. */
        val auto: Auto? = null,
        /** White border around a normal sticker; a cut-out always has its own outline. */
        val outline: Boolean = false,
        /** As typed; cleaned where it's drawn or stored. */
        val caption: Caption = Caption(),
        /** Step 2: the clip, crop and text are settled and the sticker is being made. Step 1 encodes nothing. */
        val finishing: Boolean = false,
        /** Where [media] starts in the original video. */
        val origin: Double = 0.0,
        /** The clip whose sound is the edited sticker's: that sound is used as it is, not encoded again. */
        val madeRange: Core.Range? = null,
        /** How reopening a sticker without its project went. */
        val editNote: String? = null,
        /** YouTube's "most replayed" graph in [media]'s times; null = none, and nothing of it shows. */
        val replay: ReplayState? = null,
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
        /** The sticker was already there and has been changed. */
        val edited: Boolean = false,
        /** Another pack in WhatsApp that changed too (the sticker moved out of it): id to name. */
        val alsoChanged: Pair<String, String>? = null,
        /** Real stickers saved together (both versions). */
        val count: Int = 1,
        /** Something worth keeping on screen, e.g. which of two versions failed. */
        val note: String? = null,
    ) : Editor
}

/** WhatsApp's limit (store.rs MAX_PACKS). */
internal const val MAX_PACKS = 10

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

    private val _photoPosts = kotlinx.coroutines.channels.Channel<String>(kotlinx.coroutines.channels.Channel.BUFFERED)
    /** Links whose post turned out to have no video (a photo post): MainActivity opens them in Photo + sound. */
    val photoPosts: kotlinx.coroutines.flow.Flow<String> = _photoPosts.receiveAsFlow()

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
        if (YtDlp.updateDue(ctx)) updateYtDlp(quiet = true)
        else if (Prefs.ytDlpVersion == null) viewModelScope.launch { _ytDlpVersion.value = runCatching { YtDlp.readVersion(ctx) }.getOrNull() }
    }

    fun consumeMessage() {
        _message.value = null
    }

    fun say(msg: String) {
        _message.value = msg
    }

    fun refresh() {
        viewModelScope.launch { reload() }
    }

    private suspend fun reload() {
        _packs.value = withContext(Dispatchers.IO) {
            runCatching { syncWithWhatsApp(Core.listPacks(root)) }.getOrElse { say(it.message ?: "Couldn't read packs"); emptyList() }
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

    fun target(entry: Core.PackEntry, s: Core.Sticker, again: Boolean = false): EditTarget =
        EditTarget.of(entry, s, s.soundFile?.let { soundFile(entry.pack.identifier, it) }, again)

    /** One tap: [t] again with only its background put back or taken out. */
    fun flipBackground(t: EditTarget, removeBg: Boolean, keepBoth: Boolean) =
        openEdit(t, Auto(removeBg, keepBoth, android.os.SystemClock.elapsedRealtime()))

    /** Reopens [t] from its stored source: a copy, so nothing here can touch the stored one. */
    fun openEdit(t: EditTarget, auto: Auto? = null) {
        start("edit ${t.stickerId}", t, auto) { jobDir, log ->
            _editor.value = Editor.Preparing("Opening the sticker…", null, false)
            log.step("copy") {
                withContext(Dispatchers.IO) {
                    val src = t.sourceId?.let { Core.sourceDir(root, it) }?.let { File(it, EditSource.VIDEO) }
                    if (src?.isFile != true) throw DownloadException("This sticker's stored video is gone, so it can't be edited. The sticker itself is fine.")
                    jobDir.mkdirs()
                    SourceMedia(src.copyTo(File(jobDir, EditSource.VIDEO)), t.title, t.sourceUrl, jobDir)
                }
            }
        }
    }

    /** A sticker without a stored source, from a video the user picked: like [downloadAgain]. */
    fun openAgain(t: EditTarget, uri: Uri) {
        start("edit ${t.stickerId}", t) { jobDir, log ->
            _editor.value = Editor.Preparing("Copying video…", null, false)
            log.step("copy") { LocalImport.copy(ctx, uri, jobDir) }.copy(title = t.title, sourceUrl = t.sourceUrl)
        }
    }

    /** A sticker without a stored source: gets its video again and looks its clip up by the sound. */
    fun downloadAgain(t: EditTarget) {
        val link = t.sourceUrl?.let { runCatching { Core.extractLink(it) }.getOrNull() }
        if (link == null) {
            say("This sticker's link can't be read any more.")
            return
        }
        start(link.url, t) { jobDir, log -> download(link.url, link.platform, jobDir, log, link.startS, suggest = false) }
    }

    /** Long videos (> 2 min) stop after resolving and open this picker (SectionPicker.kt). */
    val sectionPicker = SectionPickerHost()

    /** [suggest]: the section picker opens on the most replayed part (not when looking for an old sticker's clip). */
    private suspend fun download(url: String, platform: String?, jobDir: File, log: JobLog, linkStartS: Double? = null, suggest: Boolean = true): SourceMedia {
        val seq = jobSeq
        // A fresh install ships an old yt-dlp; Instagram/YouTube break those. Update before the first download.
        if (YtDlp.neverUpdated(ctx)) {
            _editor.value = Editor.Preparing("Updating yt-dlp…", null, true, "First run: fetching the latest yt-dlp")
            updateJob?.join()
            if (YtDlp.neverUpdated(ctx)) {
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
            Sections.fetch(ctx, url, platform, jobDir, log, ask = { probe -> sectionPicker.ask(url, probe, linkStartS, suggest) }) { p ->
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
        }.copy(linkStartS = linkStartS)
    }

    /** Where the old sticker's sound is in [video]; null when it can't be compared. */
    private suspend fun findClip(video: File, sound: File, dir: File, log: JobLog): Core.SoundMatch? {
        val full = File(dir, "match_full.pcm")
        val clip = File(dir, "match_clip.pcm")
        return try {
            Audio.extractTimedPcm(ctx, video, full, log)
            Audio.extractTimedPcm(ctx, sound, clip, log)
            withContext(Dispatchers.IO) { Core.matchSound(full.absolutePath, clip.absolutePath, Audio.PCM_RATE) }
                .also { log.add("match", "$it") }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.add("match!", "couldn't compare the sound: ${e.message}")
            null
        } finally {
            full.delete()
            clip.delete()
        }
    }

    private fun start(what: String, edit: EditTarget? = null, auto: Auto? = null, fetch: suspend (File, JobLog) -> SourceMedia) {
        cancelJob()
        jobSeq++
        val jobDir = File(Paths.jobsDir(ctx), "job_" + System.currentTimeMillis())
        currentJobDir = jobDir
        val retry = { start(what, edit, auto, fetch) }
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
                // A stored sticker opens as it was made, a section on the part the user marked, anything
                // else at the link's time, on the most replayed part, or on the loudest 5 s.
                val set = edit?.settings
                var match: Core.SoundMatch? = null
                if (edit != null && set == null && edit.sound != null) {
                    _editor.value = Editor.Preparing("Looking for the old clip…", null, true)
                    match = log.step("find clip") { findClip(media.video, edit.sound, jobDir, log) }
                }
                // The clip the sticker's own sound came from, when it's known.
                val made = when {
                    set != null -> Core.adjustClip(set.start, set.end, duration, Core.Handle.START)
                    match?.confident == true -> Core.adjustClip(match.startS, match.startS + edit!!.durationS, duration, Core.Handle.START)
                    else -> null
                }
                // Settled before the proxy starts below, so the first chunk it builds is this one's.
                val opening = ReplayCore.open(
                    duration, media.section?.dlStart ?: 0.0, media.replay, made,
                    media.section?.let { Core.Range(it.start - it.dlStart, it.end - it.dlStart) },
                    media.linkStartS.takeIf { edit == null }, editing = edit != null,
                )
                val range = opening.range ?: Core.defaultClip(duration, wf.peaks)
                log.add("job", "clip opens at ${Audio.fmt(range.start)} s (${opening.from ?: "loudest part"})")
                val size = withContext(Dispatchers.IO) { StickerImage.videoSize(media.video) }
                log.add("job", "ready: ${"%.1f".format(duration)} s video, ${size?.width}x${size?.height} · ${log.timingSummary()}")
                withContext(Dispatchers.IO) { log.save(ctx) }
                val ready = Editor.Ready(
                    media, duration, wf.peaks, range, range.start, null, size,
                    animated = size != null, motionStop = Prefs.motionStop.value, autoMotion = Prefs.motionStop.value == 0, edit = edit,
                    auto = auto, outline = Prefs.outline.value, origin = set?.origin ?: media.section?.dlStart ?: 0.0, madeRange = made,
                    replay = opening.replay?.let { g ->
                        // The clip may be on a peak already: put there above, or picked in the section picker.
                        val at = g.peaks.indexOfFirst { kotlin.math.abs(ReplayCore.clipAt(it, range.length, duration).start - range.start) < 0.05 }
                        if (at >= 0) ReplayState(g, at, range) else ReplayState(g)
                    },
                )
                _editor.value = when {
                    edit == null -> ready
                    set != null -> ready.copy(
                        frameTime = set.frame.coerceIn(range.start, range.end), crop = set.crop, animated = set.animated && size != null,
                        motionStop = set.motionStop, autoMotion = false, removeBg = auto?.removeBg ?: set.removeBg, cutModel = set.cutModel, caption = set.caption,
                        // A cut-out never had the border: if its background comes back, the usual choice counts.
                        outline = if (set.removeBg) ready.outline else set.outline,
                    )
                    // Without a project: what the sticker's own record and sound still tell.
                    else -> ready.copy(
                        animated = ready.animated && edit.animated,
                        crop = edit.old.crop ?: Crop(),
                        frameTime = edit.old.frame?.takeIf { made != null && media.section == null && it in range.start..range.end } ?: range.start,
                        motionStop = edit.old.fps?.let { EditSettings(fps = it).motionStop } ?: ready.motionStop,
                        autoMotion = ready.autoMotion && edit.old.fps == null,
                        outline = if (edit.cutout) ready.outline else true, // every normal sticker had it then
                        editNote = oldClipNote(made != null, (match?.score ?: 0.0) >= 0.5, edit.old.crop != null, media.section != null),
                    )
                }
                if (size != null) {
                    // Fast working copy for sticker encodes, built in the background from the selection outwards.
                    proxy = Proxy(ctx, media.video, File(jobDir, "proxy"), size, duration, log).also {
                        it.focus(range.start, range.length)
                        it.start(viewModelScope)
                        _proxyProgress.value = it.progress
                    }
                }
                if (auto != null) {
                    save(edit!!.packId, null, quickAdd = false)
                    return@launch
                }
                val opened = _editor.value as? Editor.Ready
                updatePreview(opened?.frameTime ?: range.start)
            } catch (e: CancellationException) {
                log.add("job", "cancelled")
                withContext(NonCancellable) { log.save(ctx) }
                throw e
            } catch (e: PhotoPostException) {
                // No video, but a photo post: the Photo + sound flow takes over (MainActivity listens).
                jobDir.deleteRecursively()
                log.add("job", "no video in this post: opening it as a photo post")
                log.save(ctx)
                _editor.value = Editor.Closed
                _photoPosts.trySend(e.url)
            } catch (e: DownloadException) {
                jobDir.deleteRecursively()
                log.add("error", e.message ?: "Download failed")
                e.raw?.let { log.add("error", "stderr tail:\n$it") }
                log.save(ctx)
                val title = auto?.let { "Couldn't change the background" } ?: "Couldn't get the video"
                _editor.value = Editor.Failed(e.message ?: "Download failed", retry, e.suggestUpdate, e.networkHint, e.raw, title)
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
        setRange(s.copy(range = r, frameTime = frame), redraw = frame != s.frameTime || handle != Core.Handle.END)
    }

    /** "Next peak": puts the clip, as long as it is now, on the next most replayed part. */
    fun nextPeak() {
        val s = _editor.value as? Editor.Ready ?: return
        val i = s.replay?.next() ?: return
        val r = ReplayCore.clipAt(s.replay.graph.peaks[i], s.range.length, s.duration)
        setRange(s.copy(range = r, frameTime = r.start, replay = s.replay.copy(peak = i, range = r)), redraw = true)
    }

    private fun setRange(s: Editor.Ready, redraw: Boolean) {
        _editor.value = s
        if (redraw) updatePreview(s.frameTime)
        proxy?.focus(s.range.start, s.range.length)
        scheduleAnim()
    }

    /** Step 1 → 2: only now is anything encoded. The working copy has been building since the video opened. */
    fun next() {
        val s = _editor.value as? Editor.Ready ?: return
        if (s.finishing) return
        _editor.value = s.copy(finishing = true)
        if (s.removeBg && !s.animated) prepareStillCutout() else updatePreview(s.frameTime)
        scheduleAnim(settle = false)
    }

    /** Back one step; out of the editor from the first. What's encoded stays, for when nothing changes. */
    fun back() {
        val s = _editor.value as? Editor.Ready
        if (s == null || !s.finishing || s.saving) return cancel()
        animJob?.cancel()
        _editor.value = s.copy(finishing = false, cutoutNote = null, cutProgress = null)
        updatePreview(s.frameTime)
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
        if (!on && s.removeBg) prepareStillCutout()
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
            // Cutting out is step 2's work: until then the picture as it is. The words are drawn by the screen.
            val (bmp, note) = stillImage(s.copy(caption = Caption(), removeBg = s.removeBg && s.finishing), t, _log.value)
            _editor.update { cur ->
                if (cur is Editor.Ready && cur.frameTime == t && cur.finishing == s.finishing && cur.removeBg == s.removeBg && cur.crop == s.crop && cur.outline == s.outline) cur.copy(preview = bmp, cutoutNote = note) else cur
            }
        }
    }

    fun setOutline(on: Boolean) {
        val s = _editor.value as? Editor.Ready ?: return
        Prefs.setOutline(on)
        if (on == s.outline) return
        _editor.value = s.copy(outline = on)
        if (s.animated) scheduleAnim() else updatePreview(s.frameTime)
    }

    fun setCaption(c: Caption) {
        val s = _editor.value as? Editor.Ready ?: return
        if (c == s.caption || s.saving) return
        _editor.value = s.copy(caption = c)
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
                            return s.caption.drawOn(BackgroundRemover.cutout(frame, s.crop, s.video, log)) to null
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
            val plain = withContext(Dispatchers.Default) { StickerImage.compose(StickerImage.frameAt(s.media.video, t), s.crop, s.video, s.outline, caption = s.caption) }
            return plain to note
        }
        return withContext(Dispatchers.Default) { StickerImage.compose(StickerImage.frameAt(s.media.video, t), s.crop, s.video, s.outline, caption = s.caption) } to null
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
     * the subject's box over the clip inside the crop, as the job's [AnimatedSticker.Job.picture].
     * Falls back to the plain job with a note.
     */
    private suspend fun animJobFor(s: Editor.Ready, log: JobLog?): AnimatedSticker.Job? {
        val job = s.animJob() ?: return null
        if (!s.removeBg || s.video == null) return job
        fun note(n: String?) = _editor.update { if (it is Editor.Ready) it.copy(cutoutNote = n, cutProgress = null) else it }
        return try {
            val masks = MaskCache.ensure(ctx, s.media.video, s.video, s.media.jobDir, s.cutModel, s.range.start, s.range.length, log) { p ->
                _editor.update { if (it is Editor.Ready) it.copy(cutProgress = p) else it }
            }
            val region = CutoutEncode.region(masks, s.crop, s.video, s.range.start, s.range.length)
            if (region == null) {
                note(if (s.cutModel == CutModel.PERSON) "No person found in this clip (try Any subject)" else "No clear subject found in this clip")
                job
            } else {
                note(null)
                log?.add("cutout", "subject box ${region.first.toShortString()} of the frame, cut by the crop on ${
                    listOf("left", "top", "right", "bottom").filterIndexed { i, _ -> region.second[i] }.ifEmpty { listOf("no side") }.joinToString()}")
                job.copy(picture = Cutout(masks, region.first, region.second))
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

    /**
     * Runs [f] with [job]; if a cut-out encode fails in ffmpeg (not for size), notes it and runs
     * [f] again with the plain job, so the sticker keeps its background instead of failing.
     */
    private suspend fun <T> cutoutOrPlain(job: AnimatedSticker.Job, log: JobLog?, f: suspend (AnimatedSticker.Job) -> T): Pair<AnimatedSticker.Job, T> {
        if (job.picture == null) return job to f(job)
        return try {
            job to f(job)
        } catch (e: CancellationException) {
            throw e
        } catch (e: AnimatedSticker.TooBigException) {
            throw e
        } catch (e: Exception) {
            log?.add("cutout!", "cut-out encode failed, encoding with the background: ${e.message}")
            _editor.update { if (it is Editor.Ready) it.copy(cutoutNote = "Cut-out encode failed") else it }
            val plain = job.copy(picture = null)
            plain to f(plain)
        }
    }

    private fun Editor.Ready.animKey() = "${Audio.fmt(range.start)}|${Audio.fmt(range.end)}|$crop|${if (removeBg) cutModel.name else "-"}|$outline|${caption.clean()}"

    private fun Editor.Ready.animJob() = proxy?.let { AnimatedSticker.Job(it, range.start, range.length, crop, outline = outline, caption = caption.clean()) }

    private var animJob: Job? = null
    private var animSeq = 0

    private fun setVariants(key: String, f: (Editor.Variants) -> Editor.Variants) =
        _editor.update { if (it is Editor.Ready && it.variants.key == key) it.copy(variants = f(it.variants)) else it }

    /**
     * Step 2 only ([next]), at once; ~600 ms after a later change settles: wait for the proxy to cover the clip, measure the
     * size model, then encode every slider stop, nearest to the chosen stop first, one at a time
     * at low priority. A range/crop change cancels and starts over; the slider only reorders.
     */
    private fun scheduleAnim(settle: Boolean = true) {
        animJob?.cancel()
        val s0 = _editor.value as? Editor.Ready ?: return
        if (!s0.finishing || !s0.animated || s0.saving) return
        val key = s0.animKey()
        if (s0.variants.key != key) {
            s0.variants.results.values.forEach { it.file.delete() }
            _editor.value = s0.copy(variants = Editor.Variants(key = key, stage = "Waiting…"))
        }
        animJob = viewModelScope.launch {
            if (settle && (_editor.value as? Editor.Ready)?.variants?.results?.isEmpty() != false) delay(600)
            val s = _editor.value as? Editor.Ready ?: return@launch
            val plainJob = s.animJob() ?: return@launch
            val log = _log.value
            val work = File(s.media.jobDir, "anim")
            try {
                if (!plainJob.proxy.covers(plainJob.startS, plainJob.lengthS)) {
                    setVariants(key) { it.copy(stage = "Optimizing video…") }
                    val t0 = System.nanoTime()
                    plainJob.proxy.await(plainJob.startS, plainJob.lengthS)
                    log?.add("anim", "proxy covers the clip after %.1f s".format(java.util.Locale.ROOT, (System.nanoTime() - t0) / 1e9))
                }
                if (s.removeBg) setVariants(key) { it.copy(stage = "Cutting out…") }
                val (job, model) = cutoutOrPlain(animJobFor(s, log) ?: plainJob, log) { j ->
                    AnimatedSticker.cachedModel(j) ?: run {
                        setVariants(key) { it.copy(stage = "Measuring sizes…") }
                        AnimatedSticker.model(ctx, j, work, log)
                    }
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
                        // The model learned from this encode: refresh the estimates, and Auto's choice while it's on.
                        // The size model predicts ffmpeg's sizes; with the native encoder Auto follows the real results.
                        val est = AnimatedSticker.FPS_STOPS.indices.associateWith { model.estimateLabel(AnimatedSticker.FPS_STOPS[it], job.lengthS) }
                        _editor.update { cur ->
                            if (cur !is Editor.Ready || cur.variants.key != key) cur
                            else {
                                val results = cur.variants.results + (next to res)
                                cur.copy(
                                    motionStop = when {
                                        !cur.autoMotion -> cur.motionStop
                                        res.native -> AnimatedSticker.nativeAutoStop(results, cur.variants.failed.keys) ?: cur.motionStop
                                        else -> model.autoStop(job.lengthS)
                                    },
                                    variants = cur.variants.copy(results = results, working = null, estimates = cur.variants.estimates + est),
                                )
                            }
                        }
                    } catch (e: AnimatedSticker.TooBigException) {
                        log?.add("anim", "$fps fps: ${e.message}")
                        setVariants(key) { it.copy(failed = it.failed + (next to (e.message ?: "too big")), working = null) }
                        if (AnimatedSticker.useNative(job)) _editor.update { c ->
                            if (c is Editor.Ready && c.variants.key == key && c.autoMotion) AnimatedSticker.nativeAutoStop(c.variants.results, c.variants.failed.keys)?.let { c.copy(motionStop = it) } ?: c else c
                        }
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
        var job = animJobFor(s, log) ?: throw IllegalStateException("Can't read the video's size")
        val work = File(s.media.jobDir, "anim")
        for (stop in s.motionStop..AnimatedSticker.FPS_STOPS.lastIndex) {
            if (fresh && stop in s.variants.failed) continue
            s.variants.results[stop]?.takeIf { fresh && it.file.exists() }?.let {
                log.add("anim", "using the finished encode: ${it.label()}")
                if (stop != s.motionStop) say("Saved at ${it.fps} fps: ${AnimatedSticker.FPS_STOPS[s.motionStop]} fps can't fit 500 KB")
                return it
            }
            val fps = AnimatedSticker.FPS_STOPS[stop]
            try {
                val (used, r) = cutoutOrPlain(job, log) { j ->
                    val model = AnimatedSticker.cachedModel(j) ?: AnimatedSticker.model(ctx, j, work, log)
                    log.step("animated webp $fps fps") { AnimatedSticker.make(ctx, j, model, fps, File(work, "final_$fps.webp"), work, log) }
                }
                job = used
                if (stop != s.motionStop) say("Saved at $fps fps: ${AnimatedSticker.FPS_STOPS[s.motionStop]} fps can't fit 500 KB")
                return r
            } catch (e: AnimatedSticker.TooBigException) {
                log.add("anim", "${e.message}; trying a lower fps")
            }
        }
        throw AnimatedSticker.TooBigException(AnimatedSticker.FPS_STOPS.last())
    }

    // ---------- Saving ----------

    /** One finished sticker picture; [s] holds the settings it was made with. */
    private class Made(val s: Editor.Ready, val image: File, val tray: File, val encode: JSONObject, val anim: AnimatedSticker.Result?, val cutout: Boolean)

    /** Encodes [s]'s picture and tray icon into [dir]. */
    private suspend fun makeImage(s: Editor.Ready, dir: File, log: JobLog, stage: (String) -> Unit): Made {
        dir.mkdirs()
        val image = File(dir, "sticker.webp")
        val tray = File(dir, "tray.png")
        val encode: JSONObject
        var anim: AnimatedSticker.Result? = null
        var cutout = false
        if (s.animated) {
            stage(if (s.removeBg) "Cutting out and encoding…" else "Encoding animation…")
            val r = chosenAnimated(s, log)
            anim = r
            cutout = r.cutout
            r.file.copyTo(image, overwrite = true)
            // Keep the chosen one, drop the other stops' files.
            File(s.media.jobDir, "anim").listFiles()?.filter { it.name.startsWith("variant_") && it != r.file }?.forEach { it.delete() }
            encode = r.encodeJson()
            log.add("check", "sticker.webp ${r.label()} · ${r.frames} frames · ${r.durationMs} ms")
            log.step("tray") {
                // A cut-out's tray is its own first frame (subject + outline), not the plain crop.
                val first = withContext(Dispatchers.Default) {
                    (if (r.cutout) android.graphics.BitmapFactory.decodeFile(image.absolutePath) else null)
                        ?: StickerImage.compose(StickerImage.frameAt(s.media.video, s.range.start), s.crop, s.video, s.outline, caption = s.caption)
                }
                withContext(Dispatchers.IO) { StickerImage.writeTray(first, tray) }
            }
        } else {
            if (s.removeBg) {
                stage("Getting the cut-out model…")
                // Don't let a stalled model download hold the Make button: fall back after 20 s.
                kotlinx.coroutines.withTimeoutOrNull(20_000) { BackgroundRemover.prepare(ctx, log) }
            }
            stage(if (s.removeBg) "Cutting out the subject…" else "Making the image…")
            log.step("webp") {
                val (main, note) = stillImage(s, s.frameTime, log)
                cutout = s.removeBg && note == null
                if (s.removeBg) _editor.update { if (it is Editor.Ready) it.copy(cutoutNote = note) else it }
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
        return Made(s, image, tray, encode, anim, cutout)
    }

    private fun cutoutNote() = (_editor.value as? Editor.Ready)?.cutoutNote ?: "no subject cut out"

    /**
     * "Save both": the cut-out first (it's the one on screen), then the normal version. One that
     * fails doesn't stop the other. A cut-out that kept its background *is* the normal version, so
     * it's saved as that instead of twice. Second value: what failed, or null.
     */
    private suspend fun makeBoth(s: Editor.Ready, work: File, log: JobLog, stage: (String) -> Unit): Pair<List<Made>, String?> {
        suspend fun attempt(f: suspend () -> Made): Result<Made> = try {
            Result.success(f())
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.add("error", "one version failed: ${e.message}")
            Result.failure(e)
        }
        val plain = s.copy(removeBg = false)
        val first = attempt { makeImage(s, File(work, "cut"), log) { stage("1 of 2: $it") } }
        val cut = first.getOrNull()
        if (cut != null && !cut.cutout) {
            return listOf(Made(plain, cut.image, cut.tray, cut.encode, cut.anim, false)) to
                "Saved only the normal version. The cut-out failed: ${cutoutNote()}."
        }
        val second = attempt { makeImage(plain, File(work, "plain"), log) { stage("2 of 2: $it") } }
        val made = listOfNotNull(cut, second.getOrNull())
        if (made.isEmpty()) throw first.exceptionOrNull() ?: second.exceptionOrNull()!!
        return made to when {
            cut == null -> "Saved only the normal version. The cut-out failed: ${first.exceptionOrNull()?.message}"
            made.size == 1 -> "Saved only the cut-out. The normal version failed: ${second.exceptionOrNull()?.message}"
            else -> null
        }
    }

    private fun Editor.Ready.editSettings() = EditSettings(
        start = range.start, end = range.end, frame = frameTime, crop = crop, animated = animated,
        fps = AnimatedSticker.FPS_STOPS[motionStop], removeBg = removeBg, cutModel = cutModel,
        outline = outline, origin = origin, caption = caption.clean(),
    )

    /**
     * [packId] null = create a new pack named [newPackName] (blank = "My sounds N"). [both]: with
     * Remove background, also save the normal version. An edit ([Editor.Ready.edit]) replaces its
     * sticker where it is; the pack arguments then only count when its kind changed.
     */
    fun save(packId: String?, newPackName: String?, quickAdd: Boolean, both: Boolean = false, emojis: List<String> = emptyList()) {
        val s = _editor.value as? Editor.Ready ?: return
        if (s.saving) return
        val edit = s.edit
        val moving = edit != null && edit.animated != s.animated
        val target = if (edit != null && !moving) edit.packId else packId
        val saveBoth = both && s.removeBg && edit == null
        // Keep both (one-tap background change): the new version goes next to the old one.
        val beside = s.auto?.keepBoth == true
        // Whatever the store would refuse is refused now, not after a minute of encoding.
        val entry = target?.let { id -> _packs.value.firstOrNull { it.pack.identifier == id } }
        val problem = when {
            moving && edit.mustStay -> "“${edit.packName}” is in WhatsApp and needs at least 3 stickers. Add another sticker to it first."
            edit != null && !moving && !beside -> null
            target == null && _packs.value.size >= MAX_PACKS -> "WhatsApp allows $MAX_PACKS packs per app; delete one first."
            entry != null && entry.status.free < (if (saveBoth) 2 else 1) ->
                if (saveBoth && entry.status.free == 1) "“${entry.pack.name}” has room for one more sticker, not two." else "“${entry.pack.name}” is full."
            else -> null
        }
        if (problem != null) {
            say(problem)
            if (s.auto != null) cancel()
            return
        }
        animJob?.cancel()
        _editor.value = s.copy(saving = true, savingStage = "Encoding sound…")
        val log = _log.value ?: JobLog(s.media.title ?: "sticker").also { _log.value = it }
        log.add("job", "${if (edit != null) "edit ${edit.stickerId}:" else "make"} ${if (s.animated) "animated" else "still"} sticker" +
            "${if (s.removeBg) ", cut-out" else ""}${if (saveBoth) " + normal version" else ""}: ${Audio.fmt(s.range.start)} s + ${Audio.fmt(s.range.length)} s, crop ${s.crop}")
        fun stage(t: String) = _editor.update { if (it is Editor.Ready) it.copy(savingStage = t) else it }
        saveJob = viewModelScope.launch {
            try {
                val work = s.media.jobDir
                val sound = File(work, "sound.opus")
                val same = edit?.sound?.takeIf { s.madeRange == s.range && it.isFile }
                if (same != null) {
                    log.add("job", "same clip: keeping the sticker's sound as it is")
                    withContext(Dispatchers.IO) { same.copyTo(sound, overwrite = true) }
                } else log.step("encode") { Audio.encodeOpus(ctx, s.media.video, s.range.start, s.range.length, sound, log) }
                val info = withContext(Dispatchers.IO) { Core.checkSound(sound.absolutePath) }
                log.add("check", "sound ok: $info")
                // Keep a copy for "Share as audio" (the store moves the original into the pack).
                val shareCopy = File(Paths.sharedDir(ctx), safeName(s.media.title) + ".opus")
                sound.copyTo(shareCopy, overwrite = true)

                var note: String? = null
                val made = if (saveBoth) {
                    makeBoth(s, work, log, ::stage).also { note = it.second }.first
                } else {
                    val m = makeImage(s, File(work, "one"), log, ::stage)
                    if (s.auto?.removeBg == true && !m.cutout) throw IllegalStateException("${cutoutNote()}.")
                    if (s.removeBg && !m.cutout) note = "Kept the background: ${cutoutNote()}."
                    listOf(m)
                }

                // The source for later edits: the stored one when that's what was edited, else a new one.
                val staged = if (edit?.sourceId != null) null else {
                    stage("Keeping the video for later edits…")
                    log.step("project") {
                        EditSource.orNull(log) { EditSource.video(ctx, s.media.video, s.video, s.duration, s.range, File(work, "project"), log) }
                    }
                }

                val fillers = when {
                    beside -> 0
                    edit != null && !moving -> edit.fillers
                    quickAdd -> fillersNeeded(entry?.status?.count ?: 0, made.size)
                    else -> 0
                }
                // Copies of the last one, so two versions stay next to each other.
                val variants = if (fillers > 0) {
                    stage("Making the copies…")
                    log.step("fillers") { makeVariants(made.last().s, fillers, work, made.last().anim, made.last().image, log) }
                } else emptyList()

                stage("Saving…")
                // Not cancellable: Back at this point must not leave half of it stored.
                val (pack, results) = withContext(NonCancellable + Dispatchers.IO) {
                    val sounds = made.mapIndexed { i, _ -> if (i == 0) sound else sound.copyTo(File(work, "sound_$i.opus"), overwrite = true) }
                    val pack = target ?: Core.createPack(root, newPackName?.takeIf { it.isNotBlank() }, s.animated).identifier
                    val done = mutableListOf<Core.AddResult>()
                    try {
                        for ((i, m) in made.withIndex()) {
                            val settings = m.s.editSettings().copy(removeBg = m.cutout).shifted(staged?.offset ?: 0.0).toJson()
                            val sourceId = edit?.sourceId ?: done.firstOrNull()?.sourceId
                            val new = Core.NewSticker(
                                imagePath = m.image.absolutePath,
                                soundPath = sounds[i].absolutePath,
                                trayPath = m.tray.absolutePath,
                                title = s.media.title,
                                sourceUrl = s.media.sourceUrl,
                                variantImagePaths = if (i == made.lastIndex) variants.map { it.absolutePath } else emptyList(),
                                encode = m.encode,
                                emojis = if (beside) edit?.emojis.orEmpty() else emojis,
                                after = edit?.stickerId?.takeIf { beside },
                                project = when {
                                    sourceId != null -> Core.NewProject(settings, sourceId = sourceId)
                                    staged != null && i == 0 -> Core.NewProject(settings, sourceDir = staged.dir.absolutePath)
                                    else -> null
                                },
                            )
                            done += if (edit != null && !beside) Core.replaceSticker(root, edit.packId, edit.stickerId, pack, new) else Core.addSticker(root, pack, new)
                        }
                    } catch (e: Exception) {
                        if (done.isEmpty()) {
                            if (target == null) runCatching { Core.deletePack(root, pack) } // don't leave an empty "My sounds N" behind
                            throw e
                        }
                        log.add("error", "second version: ${e.message}")
                        note = "Saved only the cut-out. The normal version failed: ${e.message}"
                    }
                    if (staged == null && edit?.sourceId == null) note = listOfNotNull(note, "Its video couldn't be kept, so it can't be edited later.").joinToString(" ")
                    pack to done
                }
                val result = results.last().copy(stickerId = results.first().stickerId, warnings = results.flatMap { it.warnings })
                val status = withContext(Dispatchers.IO) { Core.status(root, pack) }
                log.add("job", "saved to pack ${result.pack.name}: ${result.pack.stickers.size} stickers · ${log.timingSummary()}")
                log.save(ctx)
                proxy?.stop() // it writes into the job folder
                withContext(Dispatchers.IO) { work.deleteRecursively() }
                notifyWhatsApp()
                refresh()
                val notes = listOfNotNull(note) + result.warnings
                if (isActive && _editor.value is Editor.Ready) {
                    val left = edit?.takeIf { moving }?.let { e -> _packs.value.firstOrNull { it.pack.identifier == e.packId && it.pack.addedToWhatsApp } }
                    _editor.value = Editor.Saved(
                        pack, result.pack.name, shareCopy, s.media.title, result, status, edited = edit != null && !beside, count = results.size,
                        alsoChanged = left?.let { it.pack.identifier to it.pack.name }, note = notes.distinct().joinToString(" ").ifBlank { null },
                    )
                }
            } catch (e: CancellationException) {
                withContext(NonCancellable + Dispatchers.IO) {
                    log.add("job", "save cancelled")
                    log.save(ctx)
                    s.media.jobDir.deleteRecursively()
                }
                notifyWhatsApp()
                refresh()
                throw e
            } catch (e: Exception) {
                log.add("error", "${e.javaClass.simpleName}: ${e.message}")
                log.save(ctx)
                if (s.auto != null) {
                    if (_editor.value !is Editor.Ready) return@launch
                    cancelJob()
                    withContext(NonCancellable + Dispatchers.IO) { s.media.jobDir.deleteRecursively() }
                    _editor.value = Editor.Failed(
                        "${e.message} The sticker is as it was.", { flipBackground(edit!!, s.auto.removeBg, s.auto.keepBoth) }, false,
                        title = if (s.auto.removeBg) "Couldn't remove the background" else "Couldn't restore the background",
                    )
                    return@launch
                }
                _editor.update { cur -> if (cur is Editor.Ready) cur.copy(saving = false, savingStage = null) else cur }
                say(if (edit != null) "Couldn't save the change, the sticker is as it was: ${e.message}" else "Couldn't make the sticker: ${e.message}")
            }
        }
    }

    /**
     * Quick add fillers, each a distinct file. Still: neighbouring frames (±0.5 s, ±1 s…).
     * Animated: the same clip and sound re-encoded a few quality steps lower.
     */
    private suspend fun makeVariants(s: Editor.Ready, count: Int, dir: File, anim: AnimatedSticker.Result?, main: File, log: JobLog): List<File> {
        val out = mutableListOf<File>()
        val seen = mutableSetOf(withContext(Dispatchers.IO) { main.readBytes().contentHashCode() })
        if (anim != null) {
            // Same clip and sound (no lip-sync drift), a couple of quality steps apart.
            val job = animJobFor(s, log)?.let { j ->
                // Only use the cut-out if the sticker itself was made with it (it may have fallen back).
                if (anim.cutout) j else j.copy(picture = null)
            } ?: return out
            for (step in 1..count + 1) {
                if (out.size >= count) break
                val f = File(dir, "variant_${out.size}.webp")
                val ok = try {
                    AnimatedSticker.remake(ctx, job, anim, step, f, File(dir, "anim"), log)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log.add("error", "filler $step: ${e.message}")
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
            // A video that doesn't move has no different frames nearby: marked copies instead.
            if (out.size < count) {
                val base = stillImage(s, s.frameTime, log).first
                for ((x, y) in PhotoImport.fillerMarks(count)) {
                    if (out.size >= count) break
                    val f = File(dir, "variant_${out.size}.webp")
                    StickerImage.writeWebp(PhotoImport.marked(base, x, y), f)
                    if (seen.add(f.readBytes().contentHashCode())) out += f else f.delete()
                }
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

    /** Library's pack edit: name and the pack's own publisher (blank = follow Settings). */
    fun editPack(pack: String, name: String, publisher: String) = libraryOp {
        Core.renamePack(root, pack, name)
        Core.setPackPublisher(root, pack, publisher)
    }

    private val _defaultPublisher = MutableStateFlow("")
    /** Settings' publisher name (stored with the packs); blank = each pack shows its own name. */
    val defaultPublisher: StateFlow<String> = _defaultPublisher

    fun loadDefaultPublisher() {
        viewModelScope.launch {
            _defaultPublisher.value = withContext(Dispatchers.IO) { runCatching { Core.defaultPublisher(root) }.getOrDefault("") }
        }
    }

    fun setDefaultPublisher(name: String) {
        viewModelScope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { Core.setDefaultPublisher(root, name) } }
            r.onSuccess { _defaultPublisher.value = it; say(if (it.isEmpty()) "Packs show their own name as publisher" else "Publisher set to $it") }
                .onFailure { say(it.message ?: "Failed") }
            notifyWhatsApp()
            refresh()
        }
    }

    fun setEmojis(pack: String, stickers: List<String>, emojis: List<String>) = libraryOp { Core.setEmojis(root, pack, stickers, emojis) }

    /** [target] null = a new pack of the same kind. */
    fun moveSticker(pack: String, sticker: String, target: String?, animated: Boolean) = libraryOp {
        val to = target ?: Core.createPack(root, null, animated).identifier
        try {
            Core.moveSticker(root, pack, sticker, to)
        } catch (e: Exception) {
            if (target == null) runCatching { Core.deletePack(root, to) }
            throw e
        }
    }

    /** Stores the arrange screen's [draft] of [packs], all of it or nothing. [then] hears whether it worked, once the packs are read again. */
    fun arrange(draft: List<Lane>, packs: List<Core.PackEntry>, then: (Boolean) -> Unit) {
        viewModelScope.launch {
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    val icons = draft.map { arrangedIcon(it, packs) }
                    try {
                        Core.arrangePacks(root, draft.zip(icons) { l, icon -> Core.Arranged(l.pack, l.stickers, icon?.absolutePath) })
                    } finally {
                        icons.forEach { it?.delete() }
                    }
                }
            }
            say(r.fold({ Arrange.savedNote(draft, packs) }, { it.message ?: "Failed" }))
            notifyWhatsApp()
            reload()
            then(r.isSuccess)
        }
    }

    /** A pack's icon is its first sticker: a new one when that changes; null = the core keeps or finds one. */
    private fun arrangedIcon(l: Lane, packs: List<Core.PackEntry>): File? {
        val first = l.stickers.firstOrNull() ?: return null
        if (packs.firstOrNull { it.pack.identifier == l.pack }?.pack?.own()?.firstOrNull()?.id == first) return null
        val p = packs.firstOrNull { e -> e.pack.stickers.any { it.id == first } }?.pack ?: return null
        return runCatching {
            val picture = BitmapFactory.decodeFile(imageFile(p.identifier, p.stickers.first { it.id == first }.imageFile).absolutePath)
            File.createTempFile("icon", ".png", ctx.cacheDir).also { StickerImage.writeTray(picture, it) }
        }.getOrNull()
    }

    private val _projects = MutableStateFlow<Core.ProjectsUsage?>(null)
    /** Space the edit projects take (Settings); null until read. */
    val projects: StateFlow<Core.ProjectsUsage?> = _projects

    fun loadProjects() {
        viewModelScope.launch { _projects.value = withContext(Dispatchers.IO) { runCatching { Core.projectsUsage(root) }.getOrNull() } }
    }

    fun clearProjects() {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { runCatching { Core.clearProjects(root) } }
                .onSuccess { say("Freed ${EditProjects.size(it)}. Your stickers are unchanged.") }
                .onFailure { say(it.message ?: "Failed") }
            loadProjects()
            refresh()
        }
    }

    /** [then] gets the new pack's id once it is among [packs]. */
    fun createPack(name: String?, animated: Boolean, then: (String) -> Unit = {}) {
        viewModelScope.launch {
            val made = withContext(Dispatchers.IO) { runCatching { Core.createPack(root, name, animated).identifier } }
            made.onFailure { say(it.message ?: "Failed") }
            notifyWhatsApp()
            reload()
            made.onSuccess(then)
        }
    }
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
