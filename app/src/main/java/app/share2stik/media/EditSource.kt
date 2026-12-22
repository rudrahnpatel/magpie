package app.share2stik.media

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import app.share2stik.core.Core
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The media half of an edit project: a small folder made next to the job's work files, which the
 * store then takes over ([Core.NewProject]). Video: the clip plus [PAD_S] on each side, at most
 * 720p. Photo: the imported picture(s) and that stretch of the sound.
 */
object EditSource {
    /** Kept before and after the clip, so its range can still move when it is edited. */
    const val PAD_S = 5.0
    /** The longest source: a 10 s clip and its padding. */
    const val MAX_S = 20.0
    const val VIDEO = "media.mp4"
    const val SOUND = "sound.m4a"
    private const val MAX_SHORT_SIDE = 720
    private const val MAX_COPY_KBPS = 3500

    /** [offset]: where the stored file starts, in seconds of the file it was made from. */
    data class Staged(val dir: File, val offset: Double)

    /** The stretch to keep for a clip, inside the file. */
    fun window(start: Double, end: Double, duration: Double): Core.Range {
        val a = max(0.0, start - PAD_S)
        return Core.Range(a, max(a + 0.1, min(duration, end + PAD_S)))
    }

    /** What ffmpeg says about a file and the first video packet a copy would start with. */
    data class Probe(val mp4: Boolean, val startS: Double, val kbps: Int?, val codec: String, val keyS: Double, val packet: String)

    private val INPUT = Regex("""(?m)^Input #0, (\S+),""")
    private val DURATION = Regex("""Duration: [^,]+, start: (-?[\d.]+), bitrate: (\d+|N/A)""")
    private val CODEC = Regex("""Stream #0:\d+.*?: Video: (\w+)""")
    private val TIME_BASE = Regex("""(?m)^#tb 0: (\d+)/(\d+)""")
    /** stream, dts, pts, duration, size, crc */
    private val PACKET = Regex("""(?m)^0,\s*-?\d+,\s*(-?\d+),\s*\d+,\s*(\d+),\s*(0x[0-9a-f]+)""")

    fun parseProbe(out: String): Probe? {
        val d = DURATION.find(out) ?: return null
        val tb = TIME_BASE.find(out) ?: return null
        val p = PACKET.find(out) ?: return null
        return Probe(
            mp4 = INPUT.find(out)?.groupValues?.get(1)?.split(',')?.contains("mp4") == true,
            startS = d.groupValues[1].toDouble(),
            kbps = d.groupValues[2].toIntOrNull(),
            codec = CODEC.find(out)?.groupValues?.get(1) ?: return null,
            keyS = p.groupValues[1].toLong() * tb.groupValues[1].toDouble() / tb.groupValues[2].toDouble(),
            packet = p.groupValues[2] + "/" + p.groupValues[3],
        )
    }

    /**
     * Why the streams can't just be copied for the stretch [w], or null when they can. A copy
     * starts at the keyframe before [w], which must not make the source longer than [MAX_S].
     */
    fun copyProblem(p: Probe?, size: VideoSize, w: Core.Range): String? = when {
        p == null -> "unreadable"
        !p.mp4 || p.codec !in setOf("h264", "hevc", "vp9") -> "${p.codec} in another container"
        abs(p.startS) > 0.002 -> "starts at ${p.startS}"
        min(size.width, size.height) > MAX_SHORT_SIDE -> "over 720p"
        p.kbps == null || p.kbps > MAX_COPY_KBPS -> "${p.kbps} kb/s"
        p.keyS > w.start + 0.002 || w.end - p.keyS > MAX_S -> "keyframe at ${p.keyS}"
        else -> null
    }

    /** Lists the first video packet a copy from [startS] gives, with its time in the file ([startS] null = from the top). */
    fun probeArgs(file: File, startS: Double?): List<String> =
        listOf("-nostats", "-copyts") + (startS?.let { listOf("-ss", Audio.fmt(it)) } ?: emptyList()) +
            listOf("-i", file.absolutePath, "-map", "0:v:0", "-c", "copy", "-frames:v", "1", "-f", "framecrc", "-")

    fun copyArgs(src: File, w: Core.Range, out: File): List<String> = listOf(
        "-loglevel", "error", "-ss", Audio.fmt(w.start), "-i", src.absolutePath, "-t", Audio.fmt(w.length),
        "-map", "0:v:0", "-map", "0:a:0?", "-c", "copy", "-avoid_negative_ts", "make_zero", "-movflags", "+faststart", out.absolutePath,
    )

    fun encodeArgs(src: File, w: Core.Range, size: VideoSize?, out: File): List<String> = buildList {
        addAll(listOf("-loglevel", "error", "-ss", Audio.fmt(w.start), "-i", src.absolutePath, "-t", Audio.fmt(w.length)))
        if (size != null) {
            val k = min(1.0, MAX_SHORT_SIDE.toDouble() / min(size.width, size.height))
            fun even(v: Int) = max(2, (v * k / 2).roundToInt() * 2)
            addAll(listOf("-map", "0:v:0", "-vf", "scale=${even(size.width)}:${even(size.height)}"))
            addAll(listOf("-c:v", "libx264", "-preset", "superfast", "-crf", "23", "-g", "30", "-pix_fmt", "yuv420p"))
        }
        addAll(listOf("-map", "0:a:0?", "-c:a", "aac", "-b:a", "128k", "-movflags", "+faststart", out.absolutePath))
    }

    /**
     * Keeps the part of [video] around [clip] in [dir]. Copies the streams when they allow it
     * (ffmpeg then starts at the keyframe before; the first packet, found again in the copy, says
     * exactly where that is), else re-encodes.
     */
    suspend fun video(ctx: Context, video: File, size: VideoSize?, duration: Double, clip: Core.Range, dir: File, log: JobLog?): Staged {
        fresh(dir)
        val w = window(clip.start, clip.end, duration)
        val out = File(dir, VIDEO)
        if (size != null) {
            val problem = try {
                val p = parseProbe(Tools.ffmpeg(ctx, probeArgs(video, w.start), log))
                copyProblem(p, size, w) ?: run {
                    Tools.ffmpeg(ctx, copyArgs(video, w, out), log)
                    val q = parseProbe(Tools.ffmpeg(ctx, probeArgs(out, null), log))
                    if (q != null && q.packet == p!!.packet && abs(q.startS) < 0.002) {
                        return Staged(dir, p.keyS - q.keyS).also { report(log, it, "copied") }
                    }
                    "the copy starts somewhere else"
                }
            } catch (e: Tools.FfmpegException) {
                e.message
            }
            log?.add("project", "re-encoding the source: $problem")
        }
        Tools.ffmpeg(ctx, encodeArgs(video, w, size, out), log)
        return Staged(dir, w.start).also { report(log, it, "re-encoded") }
    }

    /** The sound of a photo sticker (or batch), kept the same way as a video's. Returns its offset. */
    suspend fun sound(ctx: Context, src: File, duration: Double, clip: Core.Range, dir: File, log: JobLog?): Double {
        val w = window(clip.start, clip.end, duration)
        dir.mkdirs()
        Tools.ffmpeg(ctx, listOf("-loglevel", "error", "-ss", Audio.fmt(w.start), "-i", src.absolutePath, "-t", Audio.fmt(w.length),
            "-vn", "-c:a", "aac", "-b:a", "128k", "-movflags", "+faststart", File(dir, SOUND).absolutePath), log)
        return w.start
    }

    /** Writes the imported picture; returns its name in [dir]. */
    suspend fun photo(bmp: Bitmap, index: Int, dir: File): String = withContext(Dispatchers.IO) {
        dir.mkdirs()
        val name = "photo_$index.webp"
        @Suppress("DEPRECATION")
        val fmt = if (Build.VERSION.SDK_INT >= 30) Bitmap.CompressFormat.WEBP_LOSSY else Bitmap.CompressFormat.WEBP
        val ok = File(dir, name).outputStream().use { bmp.compress(fmt, 92, it) }
        check(ok) { "couldn't write the picture" }
        name
    }

    fun fresh(dir: File) {
        dir.deleteRecursively()
        dir.mkdirs()
    }

    /** Runs [f]; a source that can't be kept never stops the sticker from being saved: null, and why in the log. */
    suspend fun <T> orNull(log: JobLog?, f: suspend () -> T): T? = try {
        f()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log?.add("project!", "couldn't keep the source for later edits: ${e.message}")
        null
    }

    private fun report(log: JobLog?, s: Staged, how: String) {
        val kb = s.dir.listFiles()?.sumOf { it.length() }?.div(1024)
        log?.add("project", String.format(Locale.ROOT, "source kept for later edits: %s, %d KB, starts at %.3f s", how, kb, s.offset))
    }
}
