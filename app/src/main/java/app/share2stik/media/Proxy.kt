package app.share2stik.media

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * A fast-seeking working copy of the video for sticker encodes: 25 fps, short side ≤ 512,
 * H.264 with a keyframe every 5 frames, cut into 10 s chunks.
 *
 * Decoding the original (often 1080×1920 HEVC) for every probe and encode was most of the
 * slider's cost. The proxy is built in the background, low priority, starting with the chunks
 * under the selection and then spreading outwards; videos over [FULL_MAX_S] only get the chunks
 * that the selection touches. Encodes wait for the chunks they need (one chunk ≈ 3 s).
 */
class Proxy(
    private val ctx: Context,
    private val src: File,
    val dir: File,
    video: VideoSize,
    val durationS: Double,
    private val log: JobLog?,
) {
    companion object {
        const val FPS = 25
        const val CHUNK_S = 10.0
        const val FULL_MAX_S = 120.0
        private const val SHORT_SIDE = 512
    }

    /** Proxy frame size: the video's shape, short side ≤ 512, even numbers. */
    val width: Int
    val height: Int

    init {
        val short = min(video.width, video.height)
        val k = min(1.0, SHORT_SIDE.toDouble() / short)
        fun even(v: Double) = max(2, (v / 2).roundToInt() * 2)
        width = even(video.width * k)
        height = even(video.height * k)
        dir.mkdirs()
    }

    // A tail under 0.3 s gets no chunk of its own (ffmpeg makes nothing useful of it); the
    // last chunk is read past its end instead, which ffmpeg handles.
    private val count = max(1, ceil((durationS - 0.3) / CHUNK_S).toInt())
    /** Chunks that failed to build, with why: [await] reports them instead of waiting forever. */
    private val failed = HashMap<Int, String>()
    private val done = BooleanArray(count)
    private val _ready = MutableStateFlow(0) // bumps when a chunk lands
    private val focus = MutableStateFlow(0 until 1)
    private val _progress = MutableStateFlow(0f)

    /** Share of the chunks that matter (all for short videos, the selection's for long ones). */
    val progress: StateFlow<Float> = _progress
    private var runner: Job? = null

    private fun chunkFile(i: Int) = File(dir, "chunk_$i.mp4")
    private fun chunksFor(startS: Double, lenS: Double): IntRange {
        val a = floor(startS / CHUNK_S).toInt().coerceIn(0, count - 1)
        val b = floor((startS + lenS + 0.25) / CHUNK_S).toInt().coerceIn(0, count - 1)
        return a..b
    }

    /** Tells the builder where the selection is: those chunks go first. */
    fun focus(startS: Double, lenS: Double) {
        focus.value = chunksFor(startS, lenS)
        updateProgress()
    }

    private fun wanted(): List<Int> {
        val f = focus.value
        val first = f.filter { !done[it] && it !in failed }
        if (first.isNotEmpty() || durationS > FULL_MAX_S) return first
        // Spread outwards from the selection.
        return (0 until count).filter { !done[it] && it !in failed }.sortedBy { i -> min(abs(i - f.first), abs(i - f.last)) }
    }

    private fun updateProgress() {
        val scope = if (durationS > FULL_MAX_S) focus.value.toList() else (0 until count).toList()
        _progress.value = scope.count { done[it] }.toFloat() / scope.size
    }

    fun start(scope: CoroutineScope) {
        if (runner != null) return
        runner = scope.launch {
            while (true) {
                val next = wanted().firstOrNull()
                if (next == null) {
                    // Nothing to do until the selection moves somewhere new.
                    val f = focus.value
                    focus.first { it != f }
                    continue
                }
                try {
                    build(next)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Never crash the app from the background: remember it, let waiters fail.
                    failed[next] = e.message ?: e.javaClass.simpleName
                    done[next] = false
                    log?.add("error", "proxy chunk $next failed: ${failed[next]}")
                    _ready.value++
                }
            }
        }
    }

    fun stop() {
        runner?.cancel()
        runner = null
    }

    private suspend fun build(i: Int) {
        val t0 = System.nanoTime()
        val tmp = File(dir, "chunk_$i.tmp.mp4")
        val start = i * CHUNK_S
        val cpu = LongArray(1)
        Tools.ffmpeg(
            ctx,
            listOf(
                "-loglevel", "error", "-threads", "4",
                "-ss", Audio.fmt(start), "-t", Audio.fmt(CHUNK_S), "-i", src.absolutePath, "-an",
                "-vf", "fps=$FPS,scale=$width:$height:flags=bicubic",
                "-c:v", "libx264", "-preset", "superfast", "-crf", "18", "-g", "5", "-bf", "0", "-pix_fmt", "yuv420p",
                "-f", "mp4", tmp.absolutePath,
            ),
            null, timeoutS = 600, low = true, cpuMs = cpu,
        )
        tmp.renameTo(chunkFile(i))
        done[i] = true
        updateProgress()
        log?.add(
            "proxy", String.format(
                Locale.ROOT, "chunk %d (%.0f–%.0f s) %d KB in %.1f s, cpu ≥%.1f s · %.0f%% ready",
                i, start, min(durationS, start + CHUNK_S), chunkFile(i).length() / 1024, (System.nanoTime() - t0) / 1e9, cpu[0] / 1000.0, progress.value * 100,
            ),
        )
        _ready.value++
    }

    /** True if the proxy already covers [startS, startS + lenS]. */
    fun covers(startS: Double, lenS: Double) = chunksFor(startS, lenS).all { done[it] }

    /** Waits until the chunks for [startS, startS + lenS] exist (asks for them first). */
    suspend fun await(startS: Double, lenS: Double) {
        if (covers(startS, lenS)) return
        focus(startS, lenS)
        val need = chunksFor(startS, lenS)
        _ready.first { covers(startS, lenS) || need.any { it in failed } }
        need.firstOrNull { it in failed }?.let { throw IllegalStateException("Couldn't prepare the video for stickers: ${failed[it]}") }
    }

    /**
     * ffmpeg input arguments reading [startS, startS + lenS] from the proxy: one chunk directly,
     * or several through the concat demuxer. Call after [await].
     */
    fun input(startS: Double, lenS: Double, work: File): List<String> {
        val r = chunksFor(startS, lenS)
        val rel = startS - r.first * CHUNK_S
        val src = if (r.first == r.last) chunkFile(r.first).absolutePath else {
            val list = File(work, "concat_${r.first}_${r.last}.txt")
            // Parallel probes build the same list: write aside and rename, so ffmpeg never reads a half-written one.
            val tmp = File(work, list.name + "." + Thread.currentThread().id + ".tmp")
            tmp.writeText(r.joinToString("") { "file '${chunkFile(it).absolutePath}'\n" })
            tmp.renameTo(list)
            list.absolutePath
        }
        val demux = if (r.first == r.last) emptyList() else listOf("-f", "concat", "-safe", "0")
        return listOf("-ss", Audio.fmt(rel), "-t", Audio.fmt(lenS + 0.2)) + demux + listOf("-i", src)
    }
}
