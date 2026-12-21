package app.share2stik.media

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLException
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.Locale

/** A video ready for clipping: the file plus what we know about it. */
data class SourceMedia(val video: File, val title: String?, val sourceUrl: String?, val jobDir: File)

class DownloadException(message: String) : Exception(message)

object Downloader {
    /** ≤720p, preferring H.264 + AAC so every phone can preview it and grab frames. */
    private const val FORMAT = "bv*[height<=720]+ba/b[height<=720]/b"
    private const val SORT = "res:720,vcodec:h264,acodec:m4a"

    /**
     * Downloads [url] into [jobDir] with yt-dlp. [onProgress] gets 0..100 (or -1 while unknown).
     * Cancel with [cancel] using the same [processId].
     */
    suspend fun download(
        ctx: Context,
        url: String,
        jobDir: File,
        processId: String,
        onProgress: (Float, String) -> Unit,
    ): SourceMedia = withContext(Dispatchers.IO) {
        Tools.ensureInit(ctx)
        jobDir.mkdirs()
        val req = YoutubeDLRequest(url).apply {
            addOption("-f", FORMAT)
            addOption("-S", SORT)
            addOption("--merge-output-format", "mp4")
            addOption("--no-playlist")
            addOption("--no-mtime")
            addOption("--no-part")
            addOption("--write-info-json")
            addOption("--newline")
            addOption("-o", File(jobDir, "media.%(ext)s").absolutePath)
        }
        try {
            YoutubeDL.getInstance().execute(req, processId) { progress, _, line ->
                onProgress(progress, line)
            }
        } catch (e: YoutubeDL.CanceledException) {
            throw e
        } catch (e: YoutubeDLException) {
            throw DownloadException(friendlyError(e.message ?: ""))
        }
        val video = jobDir.listFiles()
            ?.filter { it.name.startsWith("media.") && !it.name.endsWith(".json") && it.length() > 0 }
            ?.maxByOrNull { it.length() }
            ?: throw DownloadException("The download finished but no video file was saved.")
        val title = runCatching {
            JSONObject(File(jobDir, "media.info.json").readText()).optString("title").takeIf { it.isNotBlank() }
        }.getOrNull()
        File(jobDir, "media.info.json").delete()
        SourceMedia(video, title, url, jobDir)
    }

    fun cancel(processId: String) {
        runCatching { YoutubeDL.getInstance().destroyProcessById(processId) }
    }

    fun friendlyError(err: String): String {
        val e = err.lowercase(Locale.ROOT)
        return when {
            "login" in e || "private" in e || "cookies" in e || "sign in to confirm" in e ->
                "This video needs a login (private account, age-restricted or blocked for bots). Only public reels and videos can be downloaded."
            "rate-limit" in e || "429" in e || "too many requests" in e ->
                "The site is limiting requests right now. Wait a bit and try again."
            "unsupported url" in e -> "This link isn't a video yt-dlp can download."
            "not available" in e || "removed" in e || "404" in e -> "This video isn't available (deleted, private or region-locked)."
            "unable to resolve host" in e || "network is unreachable" in e || "timed out" in e ->
                "No internet connection, or the site didn't answer."
            "unable to extract" in e || "nsig" in e || "signature" in e ->
                "The site changed something and yt-dlp can't read it. Tap \"Update yt-dlp\" and try again."
            else -> "Download failed: " + err.lines().lastOrNull { it.contains("ERROR") }?.substringAfter("ERROR:")?.trim()
                .orEmpty().ifBlank { err.lines().lastOrNull { it.isNotBlank() }.orEmpty().take(200) }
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
        val ext = name?.substringAfterLast('.', "")?.takeIf { it.length in 2..5 } ?: "mp4"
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

    /** Mono 8 kHz s16le PCM for the waveform (small: 16 KB per second). */
    suspend fun extractPcm(ctx: Context, video: File, out: File) {
        Tools.ffmpeg(ctx, listOf("-i", video.absolutePath, "-vn", "-ac", "1", "-ar", PCM_RATE.toString(), "-f", "s16le", out.absolutePath))
    }

    /**
     * The sticker sound, per WhatsApp's reference encode: mono Opus in Ogg, 32 kbps, loudness
     * normalised, resampled with no timestamp gaps so Ogg granule positions are continuous.
     */
    suspend fun encodeOpus(ctx: Context, video: File, startS: Double, lengthS: Double, out: File) {
        Tools.ffmpeg(
            ctx,
            listOf(
                "-ss", fmt(startS), "-i", video.absolutePath, "-t", fmt(lengthS),
                "-vn", "-ac", "1", "-b:a", "32k",
                "-af", "loudnorm,aresample=48000:async=1:first_pts=0",
                "-c:a", "libopus", "-f", "ogg", out.absolutePath,
            ),
        )
    }

    private fun fmt(s: Double) = String.format(Locale.ROOT, "%.3f", s)
}
