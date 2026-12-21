package app.share2stik.media

import android.content.Context
import app.share2stik.core.Core
import org.json.JSONObject
import java.io.File
import java.util.Locale
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * Animated stickers: the selected clip as a looping animated WebP (bundled ffmpeg, libwebp_anim)
 * that always fits WhatsApp's 500 KB.
 *
 * The user picks the frame rate on a Smooth ↔ Sharp slider ([FPS_STOPS]); for that fps the
 * encoder looks for the best picture that still fits: highest quality first, then a smaller inner
 * size on the 512 canvas, then lower quality ([ladder]). Each rung is tried on a short sample of
 * the clip (cheap), the size is scaled to the whole clip, and a binary search over the ladder
 * finds the best rung predicted to fit. Then the whole clip is encoded once; if it still comes
 * out too big, the next rung down is used.
 */
object AnimatedSticker {
    /** Smooth (0) … Sharp (4). Never below 10 fps: slower looks like a slideshow. */
    val FPS_STOPS = listOf(25, 20, 15, 12, 10)
    const val MAX_BYTES = 500 * 1024
    /** Aim a little under the limit: sample-based predictions are not exact. */
    private const val TARGET = 470 * 1024
    private const val SAMPLE_S = 1.2
    /** "Acceptable" picture for picking the default fps: inner 384 px at q40 or better. */
    private val ACCEPTABLE = Rung(40, 384)

    data class Rung(val q: Int, val side: Int)

    /** Best first. Highest quality, then a smaller inner size, then lower quality. */
    val ladder: List<Rung> = buildList {
        for (q in listOf(75, 60, 45)) for (side in listOf(512, 448, 384)) add(Rung(q, side))
        for (side in listOf(448, 384, 320)) add(Rung(30, side))
        for (side in listOf(384, 320, 256)) add(Rung(18, side))
        for (side in listOf(320, 256)) add(Rung(8, side))
    }

    data class Job(
        val video: File,
        val videoSize: VideoSize,
        val startS: Double,
        val lengthS: Double,
        val crop: Crop,
        /** Remove background: cut the subject out with these masks ([CutoutEncode]). */
        val cutout: Cutout? = null,
    ) {
        val ratio get() = crop.ratio(videoSize.width, videoSize.height)
    }

    data class Result(val file: File, val fps: Int, val rung: Rung, val bytes: Long, val frames: Int, val durationMs: Long) {
        fun label() = String.format(Locale.ROOT, "%d fps · %d px · q%d · %d KB", fps, rung.side, rung.q, bytes / 1024)
        fun encodeJson(): JSONObject = JSONObject()
            .put("kind", "animated").put("fps", fps).put("side", rung.side).put("q", rung.q)
            .put("bytes", bytes).put("frames", frames).put("duration_ms", durationMs)
    }

    class TooBigException(fps: Int) : Exception(
        "Even at $fps fps and the smallest picture this clip is over 500 KB. Shorten the clip or slide toward Sharp."
    )

    /** Probe results per (sample key, fps, rung), so moving the slider back and forth is cheap. */
    private val probeCache = HashMap<String, Long>()

    private fun frames(lengthS: Double, fps: Int) = max(1, floor(lengthS * fps + 1e-6).toInt())

    /**
     * Encodes [job] at [fps] with [rung] into [out]. Output frames are capped at
     * floor(length × fps) so the animation never runs past the sound (and never past 10 s).
     */
    suspend fun encode(ctx: Context, job: Job, fps: Int, rung: Rung, startS: Double, lengthS: Double, out: File, work: File, log: JobLog?): Long {
        job.cutout?.let { return CutoutEncode.encode(ctx, job, it, fps, rung, startS, lengthS, frames(lengthS, fps), out, work, log) }
        work.mkdirs()
        val mask = File(work, "mask_${rung.side}.png")
        val overlay = File(work, "overlay_${rung.side}.png")
        val (cw, ch) = StickerImage.writeAnimAssets(job.ratio, rung.side, mask, overlay)
        val px = job.crop.pixels(job.videoSize.width, job.videoSize.height)
        val n = frames(lengthS, fps)
        val graph = "[0:v]fps=$fps,crop=${px.width()}:${px.height()}:${px.left}:${px.top},scale=$cw:$ch:flags=lanczos,format=rgba[v];" +
            "[1:v]format=gray[m];[v][m]alphamerge,pad=${StickerImage.SIDE}:${StickerImage.SIDE}:(ow-iw)/2:(oh-ih)/2:color=black@0[p];" +
            "[p][2:v]overlay=0:0:format=auto[o]"
        Tools.ffmpeg(
            ctx,
            listOf(
                "-loglevel", "error", "-stats",
                "-ss", Audio.fmt(startS), "-t", Audio.fmt(lengthS + 0.2), "-i", job.video.absolutePath,
                "-i", mask.absolutePath, "-i", overlay.absolutePath,
                "-filter_complex", graph, "-map", "[o]", "-frames:v", n.toString(), "-an",
                "-c:v", "libwebp_anim", "-lossless", "0", "-q:v", rung.q.toString(), "-compression_level", "3",
                "-loop", "0", "-f", "webp", out.absolutePath,
            ),
            log,
        )
        return out.length()
    }

    /** Highest stop whose fps fits with an acceptable picture (one sample encode). */
    suspend fun autoStop(ctx: Context, job: Job, work: File, log: JobLog?): Int {
        val fps0 = FPS_STOPS.first()
        val perFrame = probe(ctx, job, fps0, ACCEPTABLE, work, log).toDouble() / frames(job.lengthS, fps0)
        val stop = FPS_STOPS.indexOfFirst { f -> perFrame * frames(job.lengthS, f) <= TARGET }.let { if (it < 0) FPS_STOPS.lastIndex else it }
        log?.add("anim", String.format(Locale.ROOT, "auto: %.1f KB/frame at %d px q%d → %d fps", perFrame / 1024, ACCEPTABLE.side, ACCEPTABLE.q, FPS_STOPS[stop]))
        return stop
    }

    private fun sampleLen(job: Job) = min(job.lengthS, SAMPLE_S)

    /** Predicted size of the whole clip at [fps]/[rung], from a sample in the middle of the clip. */
    private suspend fun probe(ctx: Context, job: Job, fps: Int, rung: Rung, work: File, log: JobLog?): Long {
        val len = sampleLen(job)
        val start = job.startS + (job.lengthS - len) / 2
        val key = "${job.video.absolutePath}|$start|$len|${job.crop}|${job.cutout?.key}|$fps|$rung"
        val bytes = probeCache[key] ?: run {
            val f = File(work, "probe.webp")
            encode(ctx, job, fps, rung, start, len, f, work, null).also { f.delete(); probeCache[key] = it }
        }
        val predicted = (bytes.toDouble() * frames(job.lengthS, fps) / frames(len, fps)).toLong()
        log?.add("anim", String.format(Locale.ROOT, "probe %d fps q%d %d px: sample %d KB → whole clip ≈ %d KB", fps, rung.q, rung.side, bytes / 1024, predicted / 1024))
        return predicted
    }

    /** Finds the best rung for [fps] and encodes the whole clip into [out]. */
    suspend fun make(ctx: Context, job: Job, fps: Int, out: File, work: File, log: JobLog?): Result {
        log?.add("anim", String.format(Locale.ROOT, "encode %.2f s at %d fps, crop %s", job.lengthS, fps, job.crop))
        // Binary search: the ladder shrinks (roughly) monotonically, find the first rung that fits.
        var lo = 0
        var hi = ladder.lastIndex
        var best = -1
        while (lo <= hi) {
            val mid = (lo + hi) / 2
            if (probe(ctx, job, fps, ladder[mid], work, log) <= TARGET) { best = mid; hi = mid - 1 } else lo = mid + 1
        }
        if (best < 0) throw TooBigException(fps)
        var i = best
        while (i <= ladder.lastIndex) {
            val rung = ladder[i]
            val bytes = encode(ctx, job, fps, rung, job.startS, job.lengthS, out, work, log)
            log?.add("anim", String.format(Locale.ROOT, "full encode %d fps q%d %d px: %d KB", fps, rung.q, rung.side, bytes / 1024))
            if (bytes <= MAX_BYTES) {
                val info = Core.checkSticker(out.absolutePath, animated = true)
                log?.add("check", "animated sticker ok: $info")
                return Result(out, fps, rung, bytes, info.optInt("frame_count"), info.optLong("duration_ms"))
            }
            i++
        }
        throw TooBigException(fps)
    }

    /** Re-encodes with known settings (Quick-add fillers), lowering quality a little if needed. */
    suspend fun remake(ctx: Context, job: Job, fps: Int, rung: Rung, out: File, work: File, log: JobLog?): Boolean {
        var r = rung
        repeat(3) {
            val bytes = encode(ctx, job, fps, r, job.startS, job.lengthS, out, work, log)
            if (bytes <= MAX_BYTES && runCatching { Core.checkSticker(out.absolutePath, true) }.isSuccess) return true
            r = r.copy(q = (r.q - 10).coerceAtLeast(5))
        }
        return false
    }
}
