package app.share2stik.media

import android.content.Context
import app.share2stik.core.Core
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File

/** yt-dlp said the post has no video: it is a photo post (or a carousel of photos). */
class PhotoPostException(val url: String, raw: String?) : DownloadException("This post has no video.", raw)

/** One slide of a post: a picture (with its URL) or a video we don't handle here. */
data class PostSlide(val imageUrl: String?, val video: Boolean)

/** What the info JSON says about a photo post (parsed by the Rust core, `core/src/photo_post.rs`). */
data class PhotoPost(
    val title: String?,
    val author: String?,
    val slides: List<PostSlide>,
    val track: String?,
    val artist: String?,
    val songQuery: String?,
)

/**
 * Photo posts from Instagram, logged out, through yt-dlp only. yt-dlp fails them ("There is no
 * video in this post"); the same run with `--ignore-no-formats-error --skip-download` still
 * writes the info JSON, whose thumbnails are the pictures. The pictures are then fetched from
 * Instagram's image CDN with OkHttp (IPv4 rule, no redirects, size cap, type sniffing).
 */
object InstagramPhoto {
    const val MAX_IMAGE_BYTES = 20L * 1024 * 1024

    /** Does yt-dlp's complaint mean "this post is photos"? Only Instagram links can. */
    fun isNoVideoError(stderr: String, platform: String?): Boolean {
        val e = stderr.lowercase()
        if ("no video in this post" in e) return true
        // A carousel of photos has no formats either; yt-dlp words that differently.
        return platform == "instagram" && ("no video formats found" in e || "requested format is not available" in e)
    }

    /** Reads the info JSON of [url] (no download of media). Caller holds no lock; this takes [YtDlp.fileLock]. */
    suspend fun fetchInfo(ctx: Context, url: String, dir: File, log: JobLog): PhotoPost {
        dir.mkdirs()
        val out = File(dir, "post.json")
        val args = buildList {
            addAll(YtDlp.networkArgs())
            addAll(listOf("--ignore-no-formats-error", "--skip-download", "--no-warnings", "--no-color"))
            addAll(listOf("--cache-dir", File(ctx.cacheDir, "yt-dlp-cache").absolutePath))
            addAll(YtDlp.helperArgs(ctx))
            addAll(listOf("--print-to-file", "%()j", out.absolutePath))
            add(url)
        }
        val r = YtDlp.fileLock.withLock { YtDlp.run(ctx, args, log) }
        if (r.exit != 0 || !out.isFile) throw Downloader.classify(r)
        return withContext(Dispatchers.IO) {
            try {
                parse(out)
            } catch (e: Exception) {
                throw DownloadException(e.message ?: "Couldn't read the post.", r.stderrTail.joinToString("\n"))
            } finally {
                out.delete()
            }
        }
    }

    fun parse(file: File): PhotoPost {
        val o = Core.invoke("photo_post_info", JSONObject().put("path", file.absolutePath)) as JSONObject
        fun s(k: String) = if (o.isNull(k)) null else o.optString(k).takeIf { it.isNotBlank() }
        val arr = o.getJSONArray("slides")
        val slides = List(arr.length()) {
            val a = arr.getJSONObject(it)
            PostSlide(if (a.isNull("image_url")) null else a.getString("image_url"), a.optBoolean("video"))
        }
        return PhotoPost(s("title"), s("author"), slides, s("track"), s("artist"), s("song_query"))
    }

    /** "jpg" / "png" / "webp" from the file's first bytes, or null when it isn't one of those. */
    fun sniffImage(b: ByteArray): String? = when {
        b.size >= 3 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() && b[2] == 0xFF.toByte() -> "jpg"
        b.size >= 8 && b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte() && b[2] == 'N'.code.toByte() && b[3] == 'G'.code.toByte() -> "png"
        b.size >= 12 && String(b, 0, 4, Charsets.ISO_8859_1) == "RIFF" && String(b, 8, 4, Charsets.ISO_8859_1) == "WEBP" -> "webp"
        else -> null
    }

    /** True when [url] may be fetched: https and one of Instagram's own CDNs (a second check; the core already filters). */
    fun allowedUrl(url: String): Boolean {
        val u = runCatching { java.net.URI(url) }.getOrNull() ?: return false
        val host = u.host?.lowercase() ?: return false
        return u.scheme == "https" && u.port == -1 && u.userInfo == null &&
            listOf("cdninstagram.com", "fbcdn.net", "instagram.com").any { host == it || host.endsWith(".$it") }
    }

    /** Downloads one picture into [dir] as `slide_<n>.<ext>` (≤ [MAX_IMAGE_BYTES], type-checked). */
    suspend fun downloadImage(url: String, dir: File, n: Int): File = withContext(Dispatchers.IO) {
        if (!allowedUrl(url)) throw DownloadException("The post's picture isn't on Instagram's servers; not downloading it.")
        dir.mkdirs()
        val client = StreamClient.client().newBuilder().followRedirects(false).followSslRedirects(false).build()
        client.newCall(Request.Builder().url(url).header("Referer", "https://www.instagram.com/").build()).execute().use { r ->
            if (!r.isSuccessful) throw DownloadException("Instagram didn't give the picture (HTTP ${r.code}).")
            val body = r.body ?: throw DownloadException("Instagram sent an empty picture.")
            if (body.contentLength() > MAX_IMAGE_BYTES) throw DownloadException("The picture is too big (over 20 MB).")
            val buf = ByteArrayOutputStream()
            val chunk = ByteArray(64 * 1024)
            body.byteStream().use { input ->
                while (true) {
                    val k = input.read(chunk)
                    if (k < 0) break
                    buf.write(chunk, 0, k)
                    if (buf.size() > MAX_IMAGE_BYTES) throw DownloadException("The picture is too big (over 20 MB).")
                }
            }
            val bytes = buf.toByteArray()
            val ext = sniffImage(bytes) ?: throw DownloadException("What Instagram sent isn't a picture I can read.")
            File(dir, "slide_$n.$ext").also { it.writeBytes(bytes) }
        }
    }
}

/** How a batch of stickers is spread over packs (WhatsApp: at most 30 per pack). */
object BatchPlan {
    const val PACK_MAX = 30

    /**
     * [count] stickers; the chosen pack has [freeInChosen] free places (null = a new pack was chosen).
     * Returns the sizes of the chunks: the first goes to the chosen pack (when it has room), the
     * rest into new packs of at most [PACK_MAX].
     */
    fun split(count: Int, freeInChosen: Int?): List<Int> {
        if (count <= 0) return emptyList()
        val out = mutableListOf<Int>()
        var left = count
        if (freeInChosen != null && freeInChosen > 0) {
            val k = minOf(left, freeInChosen)
            out += k
            left -= k
        }
        while (left > 0) {
            val k = minOf(left, PACK_MAX)
            out += k
            left -= k
        }
        return out
    }

    /** "name", "name 2", "name 3" … for the new packs of a batch; [base] cut to 60 chars. */
    fun newPackName(base: String, index: Int): String {
        val b = base.trim().take(52).ifBlank { "Photos" }
        return if (index <= 0) b else "$b ${index + 1}"
    }

    /** Pack name from the post's author, safe to show and store. */
    fun nameFromAuthor(author: String?): String =
        author?.filter { !it.isISOControl() }?.trim()?.take(52)?.takeIf { it.isNotBlank() } ?: "Instagram photos"
}
