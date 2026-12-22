package app.share2stik.media

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.provider.OpenableColumns
import app.share2stik.core.Replay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * A video ready for clipping: the file plus what we know about it. For a section of a long
 * video, [section] says where the file sits in the original (see Sections.kt).
 */
data class SourceMedia(
    val video: File, val title: String?, val sourceUrl: String?, val jobDir: File, val section: SectionInfo? = null,
    /** YouTube's "most replayed" graph, in the original video's times. */
    val replay: Replay? = null,
    /** The link's own start time (`t=`), in the original video. */
    val linkStartS: Double? = null,
)

/** [raw] is yt-dlp's stderr tail, shown in debug mode. */
open class DownloadException(message: String, val raw: String? = null, val suggestUpdate: Boolean = false, val networkHint: Boolean = false) : Exception(message)

/** Download progress for the UI: [fraction] null while unknown. */
data class DlProgress(val fraction: Float?, val detail: String)

/** Extra knobs for the long-video path (Sections.kt). Defaults = today's plain download. */
data class DlOptions(
    /** Added before `-o`, e.g. `--match-filter …` or `--download-sections …`. */
    val extra: List<String> = emptyList(),
    /** Try `--load-info-json` with this file first (no second extraction); re-resolve if it fails. */
    val infoJson: File? = null,
    /** yt-dlp's info JSON goes here (`--print-to-file pre_process:`); a filtered-out video then throws [LongVideoException]. */
    val probeFile: File? = null,
    /** Length of a section download in seconds: ffmpeg's `time=` lines become progress. */
    val sectionS: Double? = null,
)

/** The video didn't pass the long-video filter: nothing was downloaded, [probe] holds its info JSON. */
class LongVideoException(val probe: File) : Exception("long video: section picker")
object Downloader {
    /** ≤720p, preferring H.264 + AAC so every phone can preview it and grab frames. */
    private const val FORMAT = "bv*[height<=720]+ba/b[height<=720]/b"
    private const val SORT = "res:720,vcodec:h264,acodec:m4a"
    private const val PROGRESS_TAG = "[progress]"
    private const val TEMPLATE = "download:$PROGRESS_TAG %(progress.downloaded_bytes)s|%(progress.total_bytes)s|" +
        "%(progress.total_bytes_estimate)s|%(progress.speed)s|%(progress.eta)s|%(progress.status)s"

    /**
     * The android_vr YouTube client needs no JavaScript challenge solving, which takes ~25 s with
     * quickjs on a phone. If it fails we retry once with yt-dlp's default clients.
     */
    private const val YT_FAST_CLIENT = "youtube:player_client=android_vr"

    fun args(ctx: Context, url: String, jobDir: File, fastYouTube: Boolean, opts: DlOptions = DlOptions(), useInfoJson: Boolean = false): List<String> = buildList {
        addAll(YtDlp.networkArgs())
        addAll(listOf("-f", FORMAT, "-S", SORT, "--merge-output-format", "mp4"))
        addAll(listOf("--no-playlist", "--no-mtime", "--no-part", "--write-info-json", "--newline", "--no-color"))
        addAll(listOf("--progress-template", TEMPLATE))
        addAll(listOf("--cache-dir", File(ctx.cacheDir, "yt-dlp-cache").absolutePath))
        if (fastYouTube && !useInfoJson) addAll(listOf("--extractor-args", YT_FAST_CLIENT))
        addAll(YtDlp.helperArgs(ctx))
        opts.probeFile?.let { addAll(listOf("--print-to-file", "pre_process:%()j", it.absolutePath)) }
        addAll(opts.extra)
        addAll(listOf("-o", File(jobDir, "media.%(ext)s").absolutePath))
        if (useInfoJson && opts.infoJson != null) addAll(listOf("--load-info-json", opts.infoJson.absolutePath)) else add(url)
    }

    /**
     * Downloads [url] into [jobDir] with yt-dlp, logging everything to [log].
     * [onProgress] gets parsed progress (combined over video + audio streams).
     */
    suspend fun download(
        ctx: Context,
        url: String,
        platform: String?,
        jobDir: File,
        log: JobLog,
        onProgress: (DlProgress) -> Unit,
        opts: DlOptions = DlOptions(),
    ): SourceMedia = withContext(Dispatchers.IO) {
        jobDir.mkdirs()
        val youtube = platform == "youtube"
        var result: YtDlp.Result? = null
        if (opts.infoJson?.isFile == true) {
            result = attempt(ctx, url, jobDir, log, false, onProgress, opts, useInfoJson = true)
            if (result.exit != 0 && !result.stalled) {
                // Stream links expire (YouTube ~6 h) or are tied to one IP: resolve again.
                log.add("job", "the saved info JSON didn't work: resolving the link again")
                jobDir.listFiles()?.filter { it.name.startsWith("media.") }?.forEach { it.delete() }
                result = null
            }
        }
        if (result == null) {
            result = attempt(ctx, url, jobDir, log, youtube, onProgress, opts)
            if (result.exit != 0 && youtube && !result.stalled) {
                log.add("job", "retrying with yt-dlp's default YouTube clients")
                jobDir.listFiles()?.filter { it.isFile && it != opts.infoJson }?.forEach { it.delete() }
                result = attempt(ctx, url, jobDir, log, false, onProgress, opts)
            }
        }
        if (result.exit != 0) {
            val e = classify(result)
            if (InstagramPhoto.isNoVideoError(result.stderrTail.joinToString("\n"), platform)) throw PhotoPostException(url, e.raw)
            throw e
        }
        val video = jobDir.listFiles()
            ?.filter { it.name.startsWith("media.") && !it.name.endsWith(".json") && it.length() > 0 }
            ?.maxByOrNull { it.length() }
        if (video == null && opts.probeFile?.isFile == true && result.stdoutTail.any { "does not pass filter" in it }) {
            throw LongVideoException(opts.probeFile)
        }
        if (video == null) throw DownloadException("The download finished but no video file was saved.", result.stderrTail.joinToString("\n"))
        log.add("job", "saved ${video.name}, ${video.length() / 1024} KB")
        val title = runCatching {
            JSONObject(File(jobDir, "media.info.json").readText()).optString("title").takeIf { it.isNotBlank() }
        }.getOrNull()
        File(jobDir, "media.info.json").delete()
        SourceMedia(video, title, url, jobDir)
    }

    private suspend fun attempt(
        ctx: Context, url: String, jobDir: File, log: JobLog, fastYouTube: Boolean, onProgress: (DlProgress) -> Unit,
        opts: DlOptions = DlOptions(), useInfoJson: Boolean = false,
    ): YtDlp.Result {
        var parts = 1
        var part = 0
        val t0 = SystemClock.elapsedRealtime()
        var tResolved = 0L
        val onStderr: (String) -> Unit = opts.sectionS?.let { len ->
            { line: String -> Sections.ffmpegProgress(line, len)?.let(onProgress) }
        } ?: {}
        val r = YtDlp.run(ctx, args(ctx, url, jobDir, fastYouTube, opts, useInfoJson), log, onStderr = onStderr) { line ->
            when {
                line.startsWith("[info]") && "format(s):" in line -> {
                    tResolved = SystemClock.elapsedRealtime()
                    log.mark("resolve", tResolved - t0)
                    parts = line.substringAfter("format(s):").trim().count { it == '+' } + 1
                    onProgress(DlProgress(0f, "Starting download"))
                }
                line.startsWith("[download] Destination:") -> part++
                line.startsWith("[Merger]") -> onProgress(DlProgress(1f, "Merging audio and video…"))
                // A section is one ffmpeg run: its time= lines (stderr) carry the progress.
                line.startsWith(PROGRESS_TAG) && opts.sectionS != null -> {}
                line.startsWith(PROGRESS_TAG) -> parseProgress(line, part.coerceAtLeast(1), parts)?.let(onProgress)
                line.startsWith("[") && !line.startsWith("[download]") ->
                    onProgress(DlProgress(null, line.substringAfter("] ").take(80)))
            }
        }
        if (r.exit == 0 && tResolved > 0) log.mark("download", SystemClock.elapsedRealtime() - tResolved)
        return r
    }

    internal fun parseProgress(line: String, part: Int, parts: Int): DlProgress? {
        val f = line.removePrefix(PROGRESS_TAG).trim().split('|')
        if (f.size < 6) return null
        fun num(s: String) = s.trim().toDoubleOrNull()
        val done = num(f[0]) ?: return null
        val total = num(f[1]) ?: num(f[2])
        val speed = num(f[3])
        val eta = num(f[4])
        val partFrac = if (total != null && total > 0) (done / total).coerceIn(0.0, 1.0) else null
        val overall = partFrac?.let { ((part - 1 + it) / parts).toFloat() }
        val detail = buildString {
            if (partFrac != null) append("${(partFrac * 100).toInt()}% · ")
            append(mb(done))
            if (total != null) append(" of ${mb(total)}")
            if (speed != null) append(" · ${mb(speed)}/s")
            if (eta != null) append(" · ETA ${eta.toInt() / 60}:${String.format(Locale.ROOT, "%02d", eta.toInt() % 60)}")
            if (parts > 1) append(if (part == 1) " · video" else " · audio")
        }
        return DlProgress(overall, detail)
    }

    private fun mb(b: Double) = if (b >= 1_048_576) String.format(Locale.ROOT, "%.1f MB", b / 1_048_576) else String.format(Locale.ROOT, "%d KB", (b / 1024).toInt())

    fun classify(r: YtDlp.Result): DownloadException {
        val raw = (r.stderrTail.takeLast(25)).joinToString("\n")
        if (r.stalled) {
            return DownloadException(
                "yt-dlp stopped answering for ${YtDlp.STALL_S} s. Likely a network/IPv6 issue: check Force IPv4 in Settings.",
                raw, networkHint = true,
            )
        }
        val err = r.stderrTail.lastOrNull { "ERROR" in it } ?: r.stderrTail.lastOrNull { it.isNotBlank() } ?: "exit code ${r.exit}"
        return friendlyError(err, raw)
    }

    /** Network and timeout patterns are checked first: they are what a stalled IPv6 route looks like. */
    fun friendlyError(err: String, raw: String? = err): DownloadException {
        val e = err.lowercase(Locale.ROOT)
        val network = listOf(
            "timed out", "timeout", "unable to resolve host", "network is unreachable", "name or service not known",
            "temporary failure in name resolution", "connection refused", "connection reset", "errno 101", "errno 110",
            "errno 111", "errno 113", "no route to host", "ssl", "remote end closed", "connection aborted", "getaddrinfo",
        )
        return when {
            network.any { it in e } -> DownloadException(
                "Network problem: the site didn't answer in time. Likely a network/IPv6 issue: check Force IPv4 in Settings.",
                raw, networkHint = true,
            )
            "rate-limit" in e || "rate limit" in e || "429" in e || "too many requests" in e || "login required" in e ->
                DownloadException(
                    "The site refused the request (rate-limited or wants a login). If the video is public, update yt-dlp and try again in a bit.",
                    raw, suggestUpdate = true,
                )
            "login" in e || "private" in e || "cookies" in e || "sign in to confirm" in e -> DownloadException(
                "This video needs a login (private account, age-restricted or blocked for bots). Only public reels and videos can be downloaded.",
                raw,
            )
            "unsupported url" in e -> DownloadException("This link isn't a video yt-dlp can download.", raw)
            "not available" in e || "removed" in e || "404" in e -> DownloadException("This video isn't available (deleted, private or region-locked).", raw)
            "unable to extract" in e || "nsig" in e || "signature" in e -> DownloadException(
                "The site changed something and yt-dlp can't read it. Tap \"Update yt-dlp\" and try again.", raw, suggestUpdate = true,
            )
            else -> DownloadException(
                "Download failed: " + err.substringAfter("ERROR:").trim().take(200), raw, suggestUpdate = true,
            )
        }
    }
}

object LocalImport {
    /** Copies a picked/shared video into the job folder: ffmpeg needs a real file path. */
    suspend fun copy(ctx: Context, uri: Uri, jobDir: File): SourceMedia = withContext(Dispatchers.IO) {
        jobDir.mkdirs()
        val name = runCatching {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        }.getOrNull()
        val ext = name?.substringAfterLast('.', "")?.filter { it.isLetterOrDigit() && it.code < 128 }?.takeIf { it.length in 2..5 } ?: "mp4"
        val dest = File(jobDir, "media.$ext")
        ctx.contentResolver.openInputStream(uri)?.use { input ->
            dest.outputStream().use { input.copyTo(it) }
        } ?: throw DownloadException("Couldn't open the selected file.")
        if (dest.length() == 0L) throw DownloadException("The selected file is empty.")
        SourceMedia(dest, name?.substringBeforeLast('.'), null, jobDir)
    }
}

object Audio {
    const val PCM_RATE = 8000
    private const val MATCH_S = 900

    /** Mono 8 kHz s16le PCM for the waveform (small: 16 KB per second). */
    suspend fun extractPcm(ctx: Context, video: File, out: File, log: JobLog?) {
        Tools.ffmpeg(ctx, log = log, args = listOf("-i", video.absolutePath, "-vn", "-ac", "1", "-ar", PCM_RATE.toString(), "-f", "s16le", out.absolutePath))
    }

    /**
     * [extractPcm] on the file's own clock, for finding a sticker's sound in it: a track that
     * starts late or has a gap gets silence there. At most [MATCH_S] seconds.
     */
    suspend fun extractTimedPcm(ctx: Context, file: File, out: File, log: JobLog?) {
        Tools.ffmpeg(ctx, log = log, args = listOf("-loglevel", "error", "-t", MATCH_S.toString(), "-i", file.absolutePath, "-vn", "-ac", "1",
            "-af", "aresample=$PCM_RATE:async=1:first_pts=0", "-f", "s16le", out.absolutePath))
    }

    /**
     * The sticker sound, per WhatsApp's reference encode: mono Opus in Ogg, 32 kbps, loudness
     * normalised, resampled with no timestamp gaps so Ogg granule positions are continuous.
     */
    suspend fun encodeOpus(ctx: Context, video: File, startS: Double, lengthS: Double, out: File, log: JobLog?) {
        Tools.ffmpeg(
            ctx,
            listOf(
                "-ss", fmt(startS), "-i", video.absolutePath, "-t", fmt(lengthS),
                "-vn", "-ac", "1", "-b:a", "32k",
                "-af", "loudnorm,aresample=48000:async=1:first_pts=0",
                "-c:a", "libopus", "-f", "ogg", out.absolutePath,
            ),
            log,
        )
    }

    fun fmt(s: Double) = String.format(Locale.ROOT, "%.3f", s)
}
