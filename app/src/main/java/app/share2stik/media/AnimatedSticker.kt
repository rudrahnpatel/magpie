package app.share2stik.media

import android.content.Context
import android.graphics.BitmapFactory
import app.share2stik.Prefs
import app.share2stik.core.Core
import app.share2stik.core.CoreException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.File
import java.util.Locale
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/**
 * Animated stickers: the selected clip as a looping animated WebP (bundled ffmpeg, libwebp_anim)
 * that fits WhatsApp's 500 KB.
 *
 * The picture always fills the sticker: 1:1 is 512×512, 16:9 is 512×288 and so on, centred on
 * the 512 canvas with a transparent letterbox only on the short axis. To save bytes the crop is
 * scaled down to a lower *detail* resolution and back up to full size: softer frames compress far
 * better, and the sticker stays full-size.
 *
 * Everything reads the [Proxy], never the original video. A [Model] (bytes per frame for a grid
 * of detail × quality, measured once per range and crop on a 1 s sample) predicts the size of
 * any fps, so the slider's label updates without running ffmpeg; real encodes correct it.
 */
object AnimatedSticker {
    /** Smooth (0) … Sharp (4). Never below 10 fps: slower looks like a slideshow. */
    val FPS_STOPS = listOf(25, 20, 15, 12, 10)
    const val MAX_BYTES = 500 * 1024
    /** Aim just under the limit (sticker-convert / lolocomotive use 0.97 × max); a real file over it steps down. */
    const val TARGET = (MAX_BYTES * 97L / 100).toInt()
    private const val SAFETY = 1.05
    /** The sample: three short pieces spread over the clip (one busy second in the middle misled it 2×). */
    private const val PIECE_S = 0.4
    private const val SAMPLE_FPS = 12
    const val LEVEL_PROBE = 3
    /** libwebp method 6 took minutes for 120 frames on the phone and saved ~2 %: 4 it is. */
    const val LEVEL_FINAL = 4

    /** [detail]: long side of the softened picture before it is scaled back up to full size. */
    data class Rung(val q: Int, val detail: Int)

    /**
     * Picture first: big detail with q ≥ 40 beats q < 30. The normal ladder stops at q25 /
     * detail 320; the [SOFT] rungs below are only used when nothing else fits, and the editor
     * then says the picture is soft and that a shorter clip or lower fps would be sharper.
     */
    val ladder: List<Rung> = listOf(
        Rung(75, 512), Rung(60, 512), Rung(75, 448), Rung(60, 448), Rung(50, 512), Rung(50, 448),
        Rung(60, 384), Rung(50, 384), Rung(40, 512), Rung(40, 448), Rung(40, 384), Rung(50, 320),
        Rung(40, 320), Rung(30, 448), Rung(30, 384), Rung(30, 320), Rung(25, 384), Rung(25, 320),
        Rung(20, 320), Rung(20, 256), Rung(12, 256), Rung(12, 224), Rung(8, 192), Rung(5, 192),
    )
    /** Rungs below this index are under the q25 / detail 320 floor. */
    val SOFT = ladder.indexOf(Rung(20, 320))
    fun isSoft(r: Rung) = ladder.indexOf(r) >= SOFT
    private val GRID_D = listOf(512, 384, 192)
    private val GRID_Q = listOf(75, 45, 5)

    /**
     * Replaces the standard picture pipeline for a job (e.g. a background cut-out). It reads the
     * video through [Proxy.input] (frames at [Proxy.width] × [Proxy.height]), must fill the 512
     * canvas like [encode] does, and gets the same fps/rung/frame cap. Probes and real encodes
     * both go through it, so the size model measures what it makes.
     */
    interface PictureEncoder {
        /** Part of [Job.key]: different settings mean a different size model. */
        val key: String
        /** [variant] 0 = the sticker, 1..3 = Quick-add fillers: must give a distinct file at the same size. */
        suspend fun encode(ctx: Context, job: Job, fps: Int, rung: Rung, frames: Int, out: File, work: File, log: JobLog?, cpu: LongArray?, variant: Int = 0): Long
    }

    data class Job(
        val proxy: Proxy,
        val startS: Double,
        val lengthS: Double,
        val crop: Crop,
        val picture: PictureEncoder? = null,
        /** White border around the picture (a cut-out's own outline is part of [picture]). */
        val outline: Boolean = false,
        /** Cleaned ([Caption.clean]): it names files and encodes. Drawn over every frame. */
        val caption: Caption = Caption(),
    ) {
        val ratio get() = crop.ratio(proxy.width, proxy.height)
        /** Content box on the 512 canvas: fills it on the long axis. */
        val content get() = StickerImage.contentSize(ratio, StickerImage.SIDE)
        val key get() = "$modelKey|$caption"
        /** The size model's: a caption costs next to nothing (it doesn't move), so it needs no new measuring. */
        val modelKey get() = "${proxy.dir}|${Audio.fmt(startS)}|${Audio.fmt(lengthS)}|$crop|${picture?.key}|$outline"
        /** Names the mask and overlay files: they depend on the content size, the border and the caption. */
        val assets get() = "${content.first}x${content.second}${if (outline) "_o" else ""}${if (caption.isEmpty) "" else "_" + Integer.toHexString(caption.hashCode())}"
    }

    data class Result(
        val file: File, val fps: Int, val rung: Rung, val bytes: Long, val frames: Int, val durationMs: Long, val cpuMs: Long = 0,
        /** Made with a [PictureEncoder] (background cut out). */
        val cutout: Boolean = false,
        /** Made by the Rust encoder ([makeNative]); [rung] holds its fitted q and detail. */
        val native: Boolean = false,
    ) {
        fun label() = String.format(Locale.ROOT, "%d fps · detail %d · q%d · %d KB", fps, rung.detail, rung.q, bytes / 1024)
        fun encodeJson(): JSONObject = JSONObject()
            .put("kind", "animated").put("fps", fps).put("detail", rung.detail).put("q", rung.q)
            .put("bytes", bytes).put("frames", frames).put("duration_ms", durationMs)
            .apply { if (cutout) put("cutout", true) }
            .apply { if (native) put("encoder", "native") }
    }

    /** Only when even the softest picture is over 500 KB (practically never for ≤10 s). */
    class TooBigException(fps: Int) : Exception(
        "Too long for $fps fps even with the softest picture"
    )

    /** Auto's quality floor per fps: q ≥ 50 above 16 fps, ≥ 40 above 9, ≥ 25 above 6. */
    fun qFloor(fps: Int) = when {
        fps > 16 -> 50
        fps > 9 -> 40
        fps > 6 -> 25
        else -> 0
    }

    fun frames(lengthS: Double, fps: Int) = max(1, floor(lengthS * fps + 1e-6).toInt())

    // ---------- Size model ----------

    /** Bytes per frame measured on a sample, per (detail, q) grid point. */
    class Model(val key: String, private val bpf: Map<Pair<Int, Int>, Double>) {
        /** Real size / predicted, learned from full encodes (sample and level differences). */
        @Volatile var correction = 1.0

        private fun lerp(a: Double, b: Double, t: Double) = a + (b - a) * t
        private fun around(list: List<Int>, v: Int): Pair<Int, Int> {
            val s = list.sorted()
            val lo = s.lastOrNull { it <= v } ?: s.first()
            val hi = s.firstOrNull { it >= v } ?: s.last()
            return lo to hi
        }

        fun bytesPerFrame(r: Rung): Double {
            val (q0, q1) = around(GRID_Q, r.q)
            val (d0, d1) = around(GRID_D, r.detail)
            fun at(d: Int, q: Int) = bpf.getValue(d to q)
            fun alongQ(d: Int) = if (q0 == q1) at(d, q0) else lerp(at(d, q0), at(d, q1), (r.q - q0).toDouble() / (q1 - q0))
            return if (d0 == d1) alongQ(d0) else lerp(alongQ(d0), alongQ(d1), (r.detail - d0).toDouble() / (d1 - d0))
        }

        fun predict(r: Rung, fps: Int, lengthS: Double): Long =
            (bytesPerFrame(r) * frames(lengthS, fps) * SAFETY * correction).toLong()

        /** Best rung that should fit at [fps], or null (too big even at the bottom of the ladder). */
        fun pick(fps: Int, lengthS: Double, from: Int = 0): Int? =
            (from..ladder.lastIndex).firstOrNull { predict(ladder[it], fps, lengthS) <= TARGET }

        /**
         * Smoothest stop whose fitted quality meets that fps's floor ([qFloor], lolocomotive's
         * rule: below it, fewer frames look better than more blurry ones); else the smoothest
         * whose picture isn't soft; else 10 fps (the sharpest the clip can be).
         */
        fun autoStop(lengthS: Double): Int {
            fun rung(i: Int) = pick(FPS_STOPS[i], lengthS)
            return FPS_STOPS.indices.firstOrNull { i -> rung(i)?.let { ladder[it].q >= qFloor(FPS_STOPS[i]) } == true }
                ?: FPS_STOPS.indices.firstOrNull { i -> rung(i)?.let { it < SOFT } == true }
                ?: FPS_STOPS.lastIndex
        }

        fun estimateLabel(fps: Int, lengthS: Double): String {
            val i = pick(fps, lengthS) ?: ladder.lastIndex
            val r = ladder[i]
            return String.format(Locale.ROOT, "%d fps · detail %d · q%d · ≈%d KB est.", fps, r.detail, r.q, predict(r, fps, lengthS) / 1024)
        }
    }

    private val models = HashMap<String, Model>()

    /**
     * Measures the grid on a sample of three 0.4 s pieces (at 1/6, 1/2 and 5/6 of the clip),
     * 3 ffmpeg runs in parallel, each one decode split into three qualities.
     */
    suspend fun model(ctx: Context, job: Job, work: File, log: JobLog?): Model {
        synchronized(models) { models[job.modelKey] }?.let { return it }
        job.proxy.await(job.startS, job.lengthS)
        val t0 = System.nanoTime()
        work.mkdirs()
        val pieces = if (job.lengthS <= 3 * PIECE_S) listOf(0.0 to job.lengthS)
        else listOf(1.0 / 6, 0.5, 5.0 / 6).map { f -> (job.lengthS * f - PIECE_S / 2).coerceIn(0.0, job.lengthS - PIECE_S) to PIECE_S }
        val select = pieces.joinToString("+") { (a, l) -> "between(t,${Audio.fmt(a)},${Audio.fmt(a + l - 1e-3)})" }
        val len = pieces.sumOf { it.second }
        val n = frames(len, SAMPLE_FPS)
        val bpf = if (job.picture != null) {
            // Custom pipeline: probe through it, the three detail rows in parallel (one after
            // another took 13 s for a cut-out on the phone).
            val sample = job.copy(startS = job.startS + (job.lengthS - len) / 2, lengthS = len)
            coroutineScope {
                GRID_D.map { d ->
                    async {
                        GRID_Q.map { q ->
                            val f = File(work, "probe_${d}_$q.webp")
                            val bytes = encode(ctx, sample, SAMPLE_FPS, Rung(q, d), f, work, null)
                            f.delete()
                            (d to q) to bytes.toDouble() / n
                        }
                    }
                }.flatMap { it.await() }.toMap()
            }
        } else coroutineScope {
            GRID_D.map { d ->
                async {
                    val outs = GRID_Q.map { q -> File(work, "probe_${d}_$q.webp") }
                    val (cw, ch) = job.content
                    val (dw, dh) = StickerImage.contentSize(job.ratio, d)
                    val split = GRID_Q.indices.joinToString("") { "[s$it]" }
                    val graph = "[0:v]fps=$SAMPLE_FPS,select='$select',setpts=N/($SAMPLE_FPS*TB)," +
                        "${cropFilter(job)},scale=$dw:$dh:flags=lanczos,scale=$cw:$ch:flags=bicubic,format=rgba,split=${GRID_Q.size}$split"
                    val args = mutableListOf("-loglevel", "error", "-threads", "2")
                    args += job.proxy.input(job.startS, job.lengthS, work)
                    args += listOf("-filter_complex", graph)
                    GRID_Q.forEachIndexed { i, q ->
                        args += listOf("-map", "[s$i]", "-frames:v", n.toString(), "-c:v", "libwebp_anim", "-lossless", "0",
                            "-q:v", q.toString(), "-compression_level", LEVEL_PROBE.toString(), "-loop", "0", "-f", "webp", outs[i].absolutePath)
                    }
                    Tools.ffmpeg(ctx, args, null, low = true)
                    GRID_Q.mapIndexed { i, q -> (d to q) to outs[i].length().toDouble() / n }.also { outs.forEach(File::delete) }
                }
            }.flatMap { it.await() }.toMap()
        }
        val m = Model(job.modelKey, bpf)
        log?.add("anim", String.format(Locale.ROOT, "size model in %.1f s (%d pieces, %d frames): ", (System.nanoTime() - t0) / 1e9, pieces.size, n) +
            bpf.entries.joinToString(" · ") { (k, v) -> "d${k.first} q${k.second} ${"%.1f".format(Locale.ROOT, v / 1024)} KB/f" })
        synchronized(models) { models[job.modelKey] = m }
        return m
    }

    fun cachedModel(job: Job): Model? = synchronized(models) { models[job.modelKey] }

    // ---------- Encoding ----------

    private fun cropFilter(job: Job): String {
        val px = job.crop.pixels(job.proxy.width, job.proxy.height)
        return "crop=${px.width()}:${px.height()}:${px.left}:${px.top}"
    }

    /**
     * Encodes [job] at [fps] with [rung] into [out]: crop → detail size → back to full content
     * size → rounded mask → centred on 512 → outline, if on. Frames are capped at floor(length × fps)
     * so the animation never runs past the sound. A near-invisible corner pixel blinks between
     * two alphas so a still video still gives ≥2 distinct frames (libwebp merges equal ones).
     */
    suspend fun encode(ctx: Context, job: Job, fps: Int, rung: Rung, out: File, work: File, log: JobLog?, cpu: LongArray? = null, variant: Int = 0): Long {
        work.mkdirs()
        job.picture?.let {
            await(job)
            return it.encode(ctx, job, fps, rung, frames(job.lengthS, fps), out, work, log, cpu, variant)
        }
        val sz = job.assets
        val mask = File(work, "mask_$sz.png")
        val overlay = File(work, "overlay_$sz.png")
        // Quick-add fillers differ only in the blink pixel's alpha: distinct files, same picture and size.
        val blink = File(work, "blink_${sz}_$variant.png")
        val (cw, ch) = withContext(Dispatchers.IO) { StickerImage.writeAnimAssets(job.ratio, mask, overlay, blink, job.outline, blinkAlpha = 5 - variant, caption = job.caption) }
        val (dw, dh) = StickerImage.contentSize(job.ratio, rung.detail)
        val down = if (dw < cw) "scale=$dw:$dh:flags=lanczos,scale=$cw:$ch:flags=bicubic" else "scale=$cw:$ch:flags=lanczos"
        val n = frames(job.lengthS, fps)
        await(job)
        val graph = "[0:v]fps=$fps,${cropFilter(job)},$down,format=rgba[v];" +
            "[1:v]format=gray[m];[v][m]alphamerge,pad=${StickerImage.SIDE}:${StickerImage.SIDE}:(ow-iw)/2:(oh-ih)/2:color=black@0[p];" +
            "[p][2:v]overlay=0:0:format=auto[o];[o][3:v]overlay=0:0:format=auto:enable='mod(n,2)'[b]"
        Tools.ffmpeg(
            ctx,
            listOf("-loglevel", "error") + job.proxy.input(job.startS, job.lengthS, work) + listOf(
                "-i", mask.absolutePath, "-i", overlay.absolutePath, "-i", blink.absolutePath,
                "-filter_complex", graph, "-map", "[b]", "-frames:v", n.toString(), "-an",
                "-c:v", "libwebp_anim", "-lossless", "0", "-q:v", rung.q.toString(), "-compression_level", LEVEL_FINAL.toString(),
                "-loop", "0", "-f", "webp", out.absolutePath,
            ),
            log, low = true, cpuMs = cpu,
        )
        return out.length()
    }

    private suspend fun await(job: Job) = job.proxy.await(job.startS, job.lengthS)

    /**
     * Encodes the clip at [fps] with the best rung the [model] predicts to fit, stepping down at
     * most twice if the real file is still over 500 KB, and teaches the model the real size.
     */
    suspend fun make(ctx: Context, job: Job, model: Model, fps: Int, out: File, work: File, log: JobLog?): Result {
        if (useNative(job)) return makeNative(ctx, job, fps, out, work, log)
        // Never refuse on a prediction: if nothing is predicted to fit, try the softest rung for real.
        var i = model.pick(fps, job.lengthS) ?: ladder.lastIndex
        repeat(4) { attempt ->
            val rung = ladder[i]
            val predicted = model.predict(rung, fps, job.lengthS)
            val cpu = LongArray(1)
            val t0 = System.nanoTime()
            val bytes = encode(ctx, job, fps, rung, out, work, log, cpu)
            // Learn: real / raw prediction (without the old correction).
            model.correction = (bytes.toDouble() / (predicted / model.correction)).coerceIn(0.5, 2.0)
            log?.add("anim", String.format(Locale.ROOT, "encode %d fps detail %d q%d: %d KB (predicted %d KB) in %.1f s, cpu ≥%.1f s",
                fps, rung.detail, rung.q, bytes / 1024, predicted / 1024, (System.nanoTime() - t0) / 1e9, cpu[0] / 1000.0))
            if (bytes <= MAX_BYTES) {
                var used = rung
                var size = bytes
                // Over-predicted (the sample was busier than the clip): with the learned correction a
                // sharper rung may fit. One try; keep it only if it really fits.
                val better = model.pick(fps, job.lengthS)
                if (bytes < TARGET * 3 / 4 && better != null && better < i) {
                    val up = File(out.parentFile, out.name + ".up.webp")
                    val r2 = ladder[better]
                    val t1 = System.nanoTime()
                    val b2 = encode(ctx, job, fps, r2, up, work, log, cpu)
                    log?.add("anim", String.format(Locale.ROOT, "step up %d fps detail %d q%d: %d KB in %.1f s%s",
                        fps, r2.detail, r2.q, b2 / 1024, (System.nanoTime() - t1) / 1e9, if (b2 <= MAX_BYTES) "" else ", over: kept the first"))
                    if (b2 <= MAX_BYTES && up.renameTo(out)) { used = r2; size = b2 } else up.delete()
                }
                val info = Core.checkSticker(out.absolutePath, animated = true)
                if (job.picture == null) checkFills(out, job.content) // a cut-out is shaped by its subject
                log?.add("check", "animated sticker ok: $info")
                return Result(out, fps, used, size, info.optInt("frame_count"), info.optLong("duration_ms"), cpu[0], cutout = job.picture != null)
            }
            if (i == ladder.lastIndex) throw TooBigException(fps)
            i = model.pick(fps, job.lengthS, i + 1) ?: ladder.lastIndex
        }
        throw TooBigException(fps)
    }

    /**
     * The picture must fill the canvas on its long axis: the first frame's non-transparent area
     * spans the content box. Guards against ever shrinking the picture again.
     */
    fun checkFills(file: File, content: Pair<Int, Int>) {
        val bmp = BitmapFactory.decodeFile(file.absolutePath) ?: return
        try {
            val w = bmp.width
            val h = bmp.height
            var minX = w; var minY = h; var maxX = -1; var maxY = -1
            val row = IntArray(w)
            for (y in 0 until h) {
                bmp.getPixels(row, 0, w, 0, y, w, 1)
                for (x in 0 until w) if ((row[x] ushr 24) > 32) {
                    if (x < minX) minX = x; if (x > maxX) maxX = x
                    if (y < minY) minY = y; if (y > maxY) maxY = y
                }
            }
            val bw = maxX - minX + 1
            val bh = maxY - minY + 1
            val (cw, ch) = content
            // Allow the anti-aliased rounded corners: the box spans within a few px of the content.
            check(bw >= cw - 8 && bh >= ch - 8 && (bw >= w - 8 || bh >= h - 8)) {
                "sticker picture is ${bw}x$bh on a ${w}x$h canvas, expected ${cw}x$ch filling it"
            }
        } finally {
            bmp.recycle()
        }
    }

    /**
     * Quick-add fillers: the same clip, sound and settings, with a different blink-pixel alpha
     * ([step] 1..3), so each is a distinct file of the same size at any quality.
     */
    suspend fun remake(ctx: Context, job: Job, base: Result, step: Int, out: File, work: File, log: JobLog?): Boolean {
        if (base.native) {
            return runCatching { makeNative(ctx, job, base.fps, out, work, log, variant = step.coerceIn(1, 3)) }
                .onFailure { log?.add("anim", "filler $step: ${it.message}") }.isSuccess
        }
        val bytes = encode(ctx, job, base.fps, base.rung, out, work, log, variant = step.coerceIn(1, 3))
        return bytes <= MAX_BYTES && runCatching { Core.checkSticker(out.absolutePath, true) }.isSuccess
    }

    // ---------- Native encoder (Rust core, anim_webp.rs) ----------

    /**
     * The Rust encoder sends only the 16×16 blocks that changed in each frame, so the same
     * 500 KB holds a much sharper picture (host benchmark in .notes/rust_webp_encoder.md).
     * Cut-outs keep their own [PictureEncoder] pipeline.
     */
    fun useNative(job: Job) = job.picture == null && Prefs.nativeEncoder.value

    /**
     * Auto for native results: the smoothest stop whose real quality meets its fps's floor
     * ([qFloor]) at detail ≥ 384; stops in [failed] are skipped; null while a smoother stop is
     * still being encoded, or when none qualifies (the size model's pick stays).
     */
    fun nativeAutoStop(results: Map<Int, Result>, failed: Set<Int> = emptySet()): Int? {
        for (i in FPS_STOPS.indices) {
            if (i in failed) continue
            val r = results[i] ?: return null
            if (r.rung.detail >= 384 && r.rung.q >= qFloor(FPS_STOPS[i])) return i
        }
        return null
    }

    private const val RAW_FPS = 25
    private val rawLock = Mutex()
    /** One native encode at a time (it uses several cores); a cancelled one stops at its next group. */
    private val nativeLock = Mutex()
    private val nativeTokens = java.util.concurrent.atomic.AtomicLong(1)

    /**
     * The job's frames as raw 512×512 RGBA at 25 fps, cropped, at full detail, with the rounded
     * mask and outline: decoded from the proxy once per job; every fps and filler reads it
     * (mmapped by the core). Only the current job's file is kept (≈100 MB per 4 s).
     */
    private suspend fun rawFrames(ctx: Context, job: Job, work: File, log: JobLog?): Pair<File, Int> = rawLock.withLock {
        work.mkdirs()
        val side = StickerImage.SIDE
        val frameBytes = side.toLong() * side * 4
        val f = File(work, "frames_${Integer.toHexString(job.key.hashCode())}.rgba")
        if (f.length() > 0 && f.length() % frameBytes == 0L) return@withLock f to (f.length() / frameBytes).toInt()
        work.listFiles { x -> x.name.startsWith("frames_") }?.forEach(File::delete)
        val sz = job.assets
        val mask = File(work, "mask_$sz.png")
        val overlay = File(work, "overlay_$sz.png")
        val blink = File(work, "blink_${sz}_0.png")
        val (cw, ch) = withContext(Dispatchers.IO) { StickerImage.writeAnimAssets(job.ratio, mask, overlay, blink, job.outline, caption = job.caption) }
        await(job)
        val tmp = File(work, "frames.tmp")
        val graph = "[0:v]fps=$RAW_FPS,${cropFilter(job)},scale=$cw:$ch:flags=lanczos,format=rgba[v];" +
            "[1:v]format=gray[m];[v][m]alphamerge,pad=$side:$side:(ow-iw)/2:(oh-ih)/2:color=black@0[p];" +
            "[p][2:v]overlay=0:0:format=auto[o]"
        val t0 = System.nanoTime()
        Tools.ffmpeg(
            ctx,
            listOf("-loglevel", "error") + job.proxy.input(job.startS, job.lengthS, work) + listOf(
                "-i", mask.absolutePath, "-i", overlay.absolutePath, "-filter_complex", graph, "-map", "[o]",
                "-frames:v", frames(job.lengthS, RAW_FPS).toString(), "-an", "-f", "rawvideo", "-pix_fmt", "rgba", "-y", tmp.absolutePath,
            ),
            log, low = true,
        )
        val n = (tmp.length() / frameBytes).toInt()
        check(n > 0) { "no frames decoded for the sticker" }
        tmp.renameTo(f)
        log?.add("anim", String.format(Locale.ROOT, "native: %d frames decoded in %.1f s", n, (System.nanoTime() - t0) / 1e9))
        f to n
    }

    /**
     * Encodes the clip at [fps] with the Rust encoder: it fits the quality to 500 KB itself and
     * lowers the detail as a last resort, so it never needs the [Model]'s ladder. [variant]
     * 1..3 (Quick-add fillers) changes one transparent corner pixel of the first frame. The JNI
     * call blocks, so cancelling the coroutine asks the core to stop (`cancel_anim_webp`).
     */
    suspend fun makeNative(ctx: Context, job: Job, fps: Int, out: File, work: File, log: JobLog?, variant: Int = 0): Result {
        val (raw, n) = rawFrames(ctx, job, work, log)
        val token = nativeTokens.getAndIncrement()
        val args = JSONObject()
            .put("raw_path", raw.absolutePath).put("out_path", out.absolutePath)
            .put("w", StickerImage.SIDE).put("h", StickerImage.SIDE)
            .put("frame_count", n).put("frame_ms", 1000.0 / RAW_FPS)
            .put("end_ms", min(10_000L, (job.lengthS * 1000).roundToLong()))
            .put("fps", fps).put("max_bytes", MAX_BYTES)
            // Leave a core for the UI and the proxy runner; background priority like ffmpeg's `nice -n 10`.
            .put("threads", (Runtime.getRuntime().availableProcessors() - 1).coerceIn(2, 6))
            .put("token", token).put("nice", 10)
        if (variant > 0) args.put("mark_alpha", 6 - variant) // the overlay's corner dot has alpha 6
        val t0 = System.nanoTime()
        val r = try {
            nativeLock.withLock {
                coroutineScope {
                    var done = false
                    val watcher = launch {
                        try { awaitCancellation() } finally { if (!done) Core.cancelAnimWebp(token) }
                    }
                    try {
                        withContext(Dispatchers.Default) { Core.encodeAnimWebp(args) }
                    } finally {
                        done = true
                        watcher.cancel()
                    }
                }
            }
        } catch (e: CoreException) {
            currentCoroutineContext().ensureActive()
            if (e.message?.contains("does not fit") == true) throw TooBigException(fps)
            throw e
        }
        val res = r.getJSONObject("result")
        val check = r.getJSONObject("check")
        val q = res.getDouble("q").roundToInt()
        val detail = res.optInt("detail", StickerImage.SIDE)
        log?.add("anim", String.format(Locale.ROOT, "native %d fps: detail %d q%d (min %d), %d KB, %d frames in %.1f s, timings %s",
            fps, detail, q, res.getDouble("q_min").roundToInt(), res.getLong("size") / 1024,
            res.getInt("frame_count"), (System.nanoTime() - t0) / 1e9, res.optJSONObject("timings")))
        checkFills(out, job.content)
        return Result(out, fps, Rung(q, detail), out.length(), check.optInt("frame_count"), check.optLong("duration_ms"), native = true)
    }
}
