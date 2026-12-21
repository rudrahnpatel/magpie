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
import app.share2stik.media.Tools
import app.share2stik.wa.StickerContentProvider
import app.share2stik.wa.WhatsApp
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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

    data class Preparing(val stage: String, val progress: Float?, val canCancel: Boolean) : Editor

    data class Failed(val message: String, val retry: (() -> Unit)?, val suggestUpdate: Boolean) : Editor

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

    private var job: Job? = null
    private var processId: String? = null
    private var previewJob: Job? = null

    init {
        refresh()
        cleanOldJobs()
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
        start { jobDir -> download(link.url, jobDir) }
    }

    fun openLocal(uri: Uri) {
        start { jobDir ->
            _editor.value = Editor.Preparing("Copying video…", null, false)
            LocalImport.copy(ctx, uri, jobDir)
        }
    }

    private suspend fun download(url: String, jobDir: File): SourceMedia {
        _editor.value = Editor.Preparing("Starting yt-dlp…", null, true)
        val id = UUID.randomUUID().toString()
        processId = id
        try {
            return Downloader.download(ctx, url, jobDir, id) { p, _ ->
                _editor.value = Editor.Preparing(
                    if (p >= 99.9f) "Merging audio and video…" else "Downloading (≤720p)…",
                    if (p in 0f..100f) p / 100f else null,
                    true,
                )
            }
        } finally {
            processId = null
        }
    }

    private fun start(fetch: suspend (File) -> SourceMedia) {
        cancelJob()
        val jobDir = File(Paths.jobsDir(ctx), "job_" + System.currentTimeMillis())
        val retry = { start(fetch) }
        job = viewModelScope.launch {
            try {
                _editor.value = Editor.Preparing("Getting ready…", null, true)
                Tools.ensureInit(ctx)
                val media = fetch(jobDir)
                _editor.value = Editor.Preparing("Reading the sound…", null, false)
                val pcm = File(jobDir, "wave.pcm")
                Audio.extractPcm(ctx, media.video, pcm)
                val probe = withContext(Dispatchers.IO) { StickerImage.durationS(media.video) }
                val buckets = (((probe ?: 60.0) * 20).toInt()).coerceIn(200, 6000)
                val wf = withContext(Dispatchers.IO) { Core.waveform(pcm.absolutePath, Audio.PCM_RATE, buckets) }
                pcm.delete()
                val duration = probe?.takeIf { it > 0 } ?: wf.durationS
                if (duration < 0.2) throw DownloadException("This video has no usable sound.")
                val range = Core.defaultClip(duration, wf.peaks)
                _editor.value = Editor.Ready(media, duration, wf.peaks, range, range.start, null)
                updatePreview(range.start)
            } catch (e: CancellationException) {
                throw e
            } catch (e: YoutubeDL.CanceledException) {
                jobDir.deleteRecursively()
                _editor.value = Editor.Closed
            } catch (e: DownloadException) {
                jobDir.deleteRecursively()
                _editor.value = Editor.Failed(e.message ?: "Download failed", retry, e.message?.contains("yt-dlp") == true)
            } catch (e: Exception) {
                jobDir.deleteRecursively()
                _editor.value = Editor.Failed(e.message ?: e.javaClass.simpleName, retry, false)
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
        processId?.let { Downloader.cancel(it) }
        processId = null
        job?.cancel()
        job = null
    }

    fun updateYtDlp(then: (() -> Unit)? = null) {
        viewModelScope.launch {
            say("Updating yt-dlp…")
            val msg = runCatching { Tools.updateYtDlp(ctx) }.getOrElse { "Update failed: ${it.message}" }
            say(msg)
            then?.invoke()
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
        viewModelScope.launch {
            try {
                val work = s.media.jobDir
                val sound = File(work, "sound.opus")
                Audio.encodeOpus(ctx, s.media.video, s.range.start, s.range.length, sound)
                withContext(Dispatchers.IO) { Core.checkSound(sound.absolutePath) }
                // Keep a copy for "Share as audio" (the store moves the original into the pack).
                val shareCopy = File(Paths.sharedDir(ctx), safeName(s.media.title) + ".opus")
                sound.copyTo(shareCopy, overwrite = true)

                val main = withContext(Dispatchers.Default) {
                    StickerImage.compose(StickerImage.frameAt(s.media.video, s.frameTime))
                }
                val image = File(work, "sticker.webp")
                val tray = File(work, "tray.png")
                withContext(Dispatchers.IO) {
                    StickerImage.writeWebp(main, image)
                    StickerImage.writeTray(main, tray)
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
                notifyWhatsApp()
                refresh()
                result.warnings.firstOrNull()?.let { say(it) }
                _editor.value = Editor.Saved(pack, result.pack.name, shareCopy, s.media.title, result, status)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _editor.update { cur -> if (cur is Editor.Ready) cur.copy(saving = false) else cur }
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
        processId?.let { Downloader.cancel(it) }
    }
}
