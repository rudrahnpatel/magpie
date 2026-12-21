package app.share2stik.ui

import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.share2stik.Paths
import app.share2stik.core.Core
import app.share2stik.media.Audio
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
        /** Time of the frame used for the sticker image (inside the clip). */
        val frameTime: Double,
        val preview: Bitmap?,
        val saving: Boolean = false,
    ) : Editor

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
                log.add("job", "ready: ${"%.1f".format(duration)} s video · ${log.timingSummary()}")
                withContext(Dispatchers.IO) { log.save(ctx) }
                _editor.value = Editor.Ready(media, duration, wf.peaks, range, range.start, null)
                updatePreview(range.start)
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
    }

    fun setFrame(t: Double) {
        val s = _editor.value as? Editor.Ready ?: return
        val f = t.coerceIn(s.range.start, s.range.end)
        _editor.value = s.copy(frameTime = f)
        updatePreview(f)
    }

    private fun updatePreview(t: Double) {
        previewJob?.cancel()
        previewJob = viewModelScope.launch {
            delay(120) // debounce while dragging
            val s = _editor.value as? Editor.Ready ?: return@launch
            val bmp = withContext(Dispatchers.Default) { StickerImage.compose(StickerImage.frameAt(s.media.video, t)) }
            _editor.update { cur -> if (cur is Editor.Ready && cur.frameTime == t) cur.copy(preview = bmp) else cur }
        }
    }

    // ---------- Saving ----------

    /** [packId] null = create a new pack named [newPackName] (blank = "My sounds N"). */
    fun save(packId: String?, newPackName: String?, quickAdd: Boolean) {
        val s = _editor.value as? Editor.Ready ?: return
        if (s.saving) return
        _editor.value = s.copy(saving = true)
        val log = _log.value ?: JobLog(s.media.title ?: "sticker").also { _log.value = it }
        log.add("job", "make sticker: ${Audio.fmt(s.range.start)} s + ${Audio.fmt(s.range.length)} s")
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
                log.step("webp") {
                    val main = withContext(Dispatchers.Default) {
                        StickerImage.compose(StickerImage.frameAt(s.media.video, s.frameTime))
                    }
                    withContext(Dispatchers.IO) {
                        StickerImage.writeWebp(main, image)
                        StickerImage.writeTray(main, tray)
                    }
                    log.add("check", "sticker.webp ${image.length() / 1024} KB, tray ${tray.length() / 1024} KB")
                }

                val pack = packId ?: withContext(Dispatchers.IO) { Core.createPack(root, newPackName?.takeIf { it.isNotBlank() }).identifier }
                val have = _packs.value.firstOrNull { it.pack.identifier == pack }?.status?.count ?: 0
                val variants = if (quickAdd && have < 2) makeVariants(s, 2 - have, work) else emptyList()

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
                        ),
                    )
                }
                val status = withContext(Dispatchers.IO) { Core.status(root, pack) }
                withContext(Dispatchers.IO) { work.deleteRecursively() }
                log.add("job", "saved to pack ${result.pack.name}: ${result.pack.stickers.size} stickers · ${log.timingSummary()}")
                log.save(ctx)
                notifyWhatsApp()
                refresh()
                result.warnings.firstOrNull()?.let { say(it) }
                _editor.value = Editor.Saved(pack, result.pack.name, shareCopy, s.media.title, result, status)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _editor.update { cur -> if (cur is Editor.Ready) cur.copy(saving = false) else cur }
                log.add("error", "${e.javaClass.simpleName}: ${e.message}")
                log.save(ctx)
                say("Couldn't make the sticker: ${e.message}")
            }
        }
    }

    /**
     * Quick add: images from neighbouring frames (±0.5 s, then +1 s…) so each filler sticker is a
     * distinct file. Falls back to slightly shifted crops if the video is too short.
     */
    private suspend fun makeVariants(s: Editor.Ready, count: Int, dir: File): List<File> = withContext(Dispatchers.Default) {
        val offsets = listOf(0.5, -0.5, 1.0, -1.0, 1.5, -1.5)
        val times = offsets.map { (s.frameTime + it).coerceIn(0.0, (s.duration - 0.05).coerceAtLeast(0.0)) }
            .filter { kotlin.math.abs(it - s.frameTime) > 0.2 }.distinct()
        val out = mutableListOf<File>()
        val seen = mutableSetOf<Int>()
        for (t in times) {
            if (out.size >= count + 1) break // one spare in case a frame is unreadable
            val bmp = StickerImage.compose(StickerImage.frameAt(s.media.video, t))
            val f = File(dir, "variant_${out.size}.webp")
            StickerImage.writeWebp(bmp, f)
            val h = f.readBytes().contentHashCode()
            if (seen.add(h)) out += f else f.delete()
        }
        out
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
    fun createPack(name: String?) = libraryOp { Core.createPack(root, name) }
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
