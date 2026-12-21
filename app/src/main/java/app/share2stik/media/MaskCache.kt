package app.share2stik.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.RectF
import android.os.SystemClock
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.Segmentation
import com.google.mlkit.vision.segmentation.Segmenter
import com.google.mlkit.vision.segmentation.selfie.SelfieSegmenterOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Which model cuts the subject out of animated stickers. */
enum class CutModel(val label: String, val dirName: String) {
    /** ML Kit Selfie Segmentation, bundled, STREAM_MODE: people only, fast. */
    PERSON("Person · fast", "person"),
    /** ML Kit Subject Segmentation (Play services model): any object, slower. */
    ANY("Any subject", "any"),
}

/**
 * Per-frame foreground masks of the **uncropped** video, made once and kept on disk, so crop,
 * fps and quality changes never segment again; a changed clip range only segments the frames
 * not cached yet.
 *
 * Frames sit on a fixed grid of [BASE_FPS] from the start of the video: frame k is at
 * k / BASE_FPS s and its mask is `m_%06d.pgm` (8-bit grey, 255 = subject) in [Masks.dir].
 * Every output fps reads the same masks (ffmpeg's `framerate` filter blends neighbours), see
 * [CutoutEncode].
 */
object MaskCache {
    const val BASE_FPS = 15
    /** Long side of the frames that are segmented (and of the masks). */
    const val MAX_SIDE = 640
    /** Frames beyond the clip on each side, so a little nudge of the range needs nothing new. */
    private const val SLACK = 2

    data class Progress(val done: Int, val total: Int)

    /** The cached masks for one video and model. Thread-safe enough: one writer at a time ([lock]). */
    class Masks internal constructor(val dir: File, val model: CutModel, val width: Int, val height: Int) {
        /** Subject box per frame index, normalised to the frame (null = no subject in that frame). */
        internal val boxes = HashMap<Int, RectF?>()
        internal val lock = Mutex()

        fun file(k: Int) = File(dir, String.format(Locale.ROOT, "m_%06d.pgm", k))
        fun has(k: Int) = synchronized(boxes) { boxes.containsKey(k) } && file(k).exists()

        /** Index of the first mask the encoder reads for a clip starting at [startS]. */
        fun firstIndex(startS: Double) = (startS * BASE_FPS).roundToInt().coerceAtLeast(0)

        /**
         * Union of the subject boxes over [startS, startS + lengthS], normalised; null when no
         * frame has a subject. One box for the whole clip, so the sticker doesn't jump around.
         */
        fun unionBox(startS: Double, lengthS: Double): RectF? {
            val (a, b) = indices(startS, lengthS)
            var u: RectF? = null
            synchronized(boxes) {
                for (k in a..b) boxes[k]?.let { r -> u = u?.apply { union(r) } ?: RectF(r) }
            }
            return u
        }
    }

    private val sets = HashMap<String, Masks>()

    /** Frame indices covering a clip (inclusive), with [SLACK] on both sides. */
    fun indices(startS: Double, lengthS: Double): Pair<Int, Int> {
        val a = (floor(startS * BASE_FPS).toInt() - SLACK).coerceAtLeast(0)
        val b = ceil((startS + lengthS) * BASE_FPS).toInt() + SLACK
        return a to b
    }

    /** Mask size for a video of [vw] x [vh] (displayed orientation): long side [MAX_SIDE], even. */
    fun maskSize(vw: Int, vh: Int): Pair<Int, Int> {
        val s = min(1f, MAX_SIDE.toFloat() / max(vw, vh))
        fun even(v: Float) = max(2, (v / 2).roundToInt() * 2)
        return even(vw * s) to even(vh * s)
    }

    /**
     * Makes sure masks exist for every frame of the clip (plus a little slack), segmenting only
     * the missing ones. [onProgress] gets (done, total) for the frames that needed work.
     * Cancellable between frames; finished frames stay cached.
     */
    suspend fun ensure(
        ctx: Context, video: File, size: VideoSize, work: File, model: CutModel,
        startS: Double, lengthS: Double, log: JobLog?, onProgress: (Progress) -> Unit,
    ): Masks {
        val (mw, mh) = maskSize(size.width, size.height)
        val masks = synchronized(sets) {
            sets.getOrPut("${video.absolutePath}|${model.name}") {
                Masks(File(work, "masks_${model.dirName}").apply { mkdirs() }, model, mw, mh)
            }
        }
        masks.dir.mkdirs()
        val duration = StickerImage.durationS(video) ?: (startS + lengthS)
        val lastFrame = max(0, floor(duration * BASE_FPS - 1e-6).toInt())
        val (a, b0) = indices(startS, lengthS)
        val b = min(b0, lastFrame)
        masks.lock.withLock {
            val missing = (a..b).filter { !masks.has(it) }
            if (missing.isEmpty()) return masks
            // Bounded: a stalled Play services download must not hold the preview or the Make button.
            if (model == CutModel.ANY && withTimeoutOrNull(20_000) { BackgroundRemover.prepare(ctx, log) } != true) {
                throw IllegalStateException(
                    (BackgroundRemover.state.value as? BackgroundRemover.ModelState.Unavailable)?.reason
                        ?: "The cut-out model is still downloading, try again in a moment",
                )
            }
            onProgress(Progress(0, missing.size))
            log?.add("cutout", "segmenting ${missing.size} frames (${mw}x$mh, $BASE_FPS fps, ${model.label})")
            val frames = File(work, "cut_frames").apply { deleteRecursively(); mkdirs() }
            val seg: FrameSegmenter = if (model == CutModel.PERSON) SelfieFrames() else SubjectFrames()
            var done = 0
            var msTotal = 0L
            try {
                for (run in runs(missing)) {
                    // Decode once per run of missing frames: ffmpeg seeks to frame k0 exactly, then
                    // the fps filter keeps one frame per grid step.
                    val k0 = run.first
                    val n = run.last - run.first + 1
                    Tools.ffmpeg(
                        ctx,
                        listOf(
                            "-loglevel", "error",
                            "-ss", Audio.fmt(k0.toDouble() / BASE_FPS), "-i", video.absolutePath,
                            "-vf", "fps=$BASE_FPS,scale=$mw:$mh:flags=bilinear", "-frames:v", n.toString(),
                            "-an", "-q:v", "3", "-start_number", k0.toString(), File(frames, "f_%06d.jpg").absolutePath,
                        ),
                        log,
                    )
                    for (k in run) {
                        coroutineContext.ensureActive()
                        val jpg = File(frames, String.format(Locale.ROOT, "f_%06d.jpg", k))
                        val bmp = withContext(Dispatchers.IO) { BitmapFactory.decodeFile(jpg.absolutePath) }
                        if (bmp == null) {
                            // Past the real end of the video: an empty mask keeps the sequence whole.
                            writeMask(masks, k, FloatArray(mw * mh))
                        } else {
                            val src = if (bmp.width == mw && bmp.height == mh) bmp else Bitmap.createScaledBitmap(bmp, mw, mh, true)
                            val t0 = SystemClock.elapsedRealtime()
                            val conf = seg.confidence(src)
                            msTotal += SystemClock.elapsedRealtime() - t0
                            withContext(Dispatchers.Default) { writeMask(masks, k, conf) }
                        }
                        jpg.delete()
                        done++
                        onProgress(Progress(done, missing.size))
                    }
                }
            } finally {
                seg.close()
                frames.deleteRecursively()
                if (done > 0) log?.add(
                    "cutout",
                    String.format(Locale.ROOT, "segmented %d frames %dx%d in %d ms (%.0f ms/frame, %s)", done, mw, mh, msTotal, msTotal.toDouble() / done, model.label),
                )
            }
        }
        return masks
    }

    private fun writeMask(masks: Masks, k: Int, conf: FloatArray) {
        val w = masks.width
        val h = masks.height
        val header = "P5\n$w $h\n255\n".toByteArray()
        val bytes = ByteArray(header.size + w * h)
        System.arraycopy(header, 0, bytes, 0, header.size)
        for (i in 0 until w * h) bytes[header.size + i] = (conf[i].coerceIn(0f, 1f) * 255f).roundToInt().toByte()
        val tmp = File(masks.dir, "tmp_$k.pgm")
        tmp.writeBytes(bytes)
        tmp.renameTo(masks.file(k))
        val box = MaskOps.robustBounds(conf, w, h)?.let { RectF(it[0].toFloat() / w, it[1].toFloat() / h, it[2].toFloat() / w, it[3].toFloat() / h) }
        synchronized(masks.boxes) { masks.boxes[k] = box }
    }

    /** Consecutive runs of indices. */
    internal fun runs(ks: List<Int>): List<IntRange> {
        val out = mutableListOf<IntRange>()
        var s = -1
        var p = -1
        for (k in ks.sorted()) {
            if (s < 0) { s = k; p = k; continue }
            if (k == p + 1) { p = k; continue }
            out += s..p; s = k; p = k
        }
        if (s >= 0) out += s..p
        return out
    }

    /** One frame in, foreground confidence (0..1, w*h, row-major) out. */
    private interface FrameSegmenter {
        suspend fun confidence(bmp: Bitmap): FloatArray
        fun close()
    }

    /** People only, fast; STREAM_MODE smooths the mask across consecutive frames. */
    private class SelfieFrames : FrameSegmenter {
        private val client: Segmenter = Segmentation.getClient(
            SelfieSegmenterOptions.Builder().setDetectorMode(SelfieSegmenterOptions.STREAM_MODE).build(),
        )

        override suspend fun confidence(bmp: Bitmap): FloatArray {
            val m = client.process(InputImage.fromBitmap(bmp, 0)).await()
            val n = m.width * m.height
            val fb = m.buffer.apply { rewind() }.asFloatBuffer()
            if (fb.remaining() < n) throw IllegalStateException("Selfie mask is ${fb.remaining()} values for ${m.width}x${m.height}")
            val conf = FloatArray(n).also { fb.get(it) }
            return if (m.width == bmp.width && m.height == bmp.height) conf else resize(conf, m.width, m.height, bmp.width, bmp.height)
        }

        override fun close() = client.close()
    }

    /** Any subject (Play services model), one image at a time. */
    private class SubjectFrames : FrameSegmenter {
        override suspend fun confidence(bmp: Bitmap): FloatArray = BackgroundRemover.confidence(bmp)
        override fun close() {}
    }

    /** Nearest-neighbour resize of a mask (only if a model returns a different size). */
    private fun resize(src: FloatArray, sw: Int, sh: Int, dw: Int, dh: Int): FloatArray = FloatArray(dw * dh) { i ->
        val x = (i % dw) * sw / dw
        val y = (i / dw) * sh / dh
        src[y * sw + x]
    }

    private suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { cont ->
        addOnSuccessListener { cont.resume(it) }
        addOnFailureListener { cont.resumeWithException(it) }
        addOnCanceledListener { cont.cancel() }
    }
}
