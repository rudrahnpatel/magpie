package app.share2stik.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import java.io.File
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Remove background for animated stickers, as an [AnimatedSticker.PictureEncoder]: the cached
 * masks and the part of the frame the sticker shows ([region], normalised; the subject's box over
 * the whole clip inside the user's crop, so the subject fills the canvas and doesn't jump between
 * frames). The region is fixed for the clip: probes of the size model use shorter pieces of the
 * same clip and must show the same picture.
 */
data class Cutout(
    val masks: MaskCache.Masks,
    val region: RectF,
    /** Sides (left, top, right, bottom) where the crop cuts the subject: flush on the canvas, no outline. */
    val cut: List<Boolean> = listOf(false, false, false, false),
) : AnimatedSticker.PictureEncoder {
    override val key: String get() = "cut|${masks.model}|${region.left},${region.top},${region.right},${region.bottom}|$cut"

    override suspend fun encode(
        ctx: Context, job: AnimatedSticker.Job, fps: Int, rung: AnimatedSticker.Rung, frames: Int,
        out: File, work: File, log: JobLog?, cpu: LongArray?, variant: Int,
    ): Long = CutoutEncode.encode(ctx, job, this, fps, rung, frames, out, work, log, cpu, variant)
}

/**
 * Animated cut-out encode, all in ffmpeg (bundled build has every filter used here):
 *
 * proxy video → fps → crop to region → detail size → content size → RGBA ─┐
 * masks (PGM, [MaskCache.BASE_FPS]) → framerate (blends neighbouring masks to the output fps)
 *   → same crop → content size → soft threshold ─┬─ alphamerge with the video → pad on the 512 canvas = subject
 *                                                └─ pad → dilation × outline px (3×3 and plus kernels
 *                                                   alternating ≈ a round brush) = white ring
 * ring under subject, then the almost-invisible corner marks (libwebp trims transparent edges,
 * WhatsApp wants the first frame to cover the canvas) and the blink pixel on alternate frames
 * (a still subject still gives ≥2 distinct frames; its alpha makes Quick-add fillers distinct)
 * → libwebp_anim.
 *
 * The content and the outline are always full size (the subject's box fills the canvas); like the
 * plain encoder, [AnimatedSticker.Rung.detail] only softens the picture (down, then back up).
 *
 * Both streams start at t = 0: `fps=…:start_time=0` on the picture. After `-ss` into the 25 fps
 * proxy the first picture frame lands up to one frame *after* 0 (e.g. -ss 0.41 → first frame at
 * 0.01 s, which `fps` rounds to its slot 1), while the mask sequence starts at exactly 0. The
 * final `overlay` takes the ring as its main input and emits a frame as soon as the ring has one,
 * so frame 0 used to be the white ring alone: a solid white silhouette as WhatsApp's still
 * preview and the loop's resting frame. `start_time=0` fills slot 0 with the first picture frame.
 *
 * No `tmix` on the masks: it stamps the averaged frame with an end frame's time, which put the
 * mask a step behind the picture (a visible background fringe on moving subjects in host tests).
 * Temporal smoothing comes from the Person model's STREAM_MODE and the `framerate` blend.
 */
object CutoutEncode {
    /**
     * The sticker's region for this clip and crop (the subject's box over the clip, specks
     * ignored, inside the crop) and which of its sides the crop cuts; null when no subject is
     * found. No padding: the box is what gets scaled up to touch the canvas edges.
     */
    fun region(masks: MaskCache.Masks, crop: Crop, size: VideoSize, startS: Double, lengthS: Double): Pair<RectF, List<Boolean>>? {
        val box = masks.unionBox(startS, lengthS) ?: return null
        val c = crop.norm(size.width, size.height)
        val cut = MaskOps.cutSides(floatArrayOf(box.left, box.top, box.right, box.bottom), floatArrayOf(c.left, c.top, c.right, c.bottom))
        if (!box.intersect(c)) return null
        if (box.width() * box.height() < 0.001f) return null
        return box to cut.toList()
    }

    /** Even pixel rect of a normalised [r] in a [w] x [h] frame, at least 2x2, inside the frame. */
    fun pixels(r: RectF, w: Int, h: Int): Rect {
        fun even(v: Float) = (v / 2).roundToInt() * 2
        val cw = even(r.width() * w).coerceIn(2, w - w % 2)
        val ch = even(r.height() * h).coerceIn(2, h - h % 2)
        val x = even(r.left * w).coerceIn(0, w - cw)
        val y = even(r.top * h).coerceIn(0, h - ch)
        return Rect(x, y, x + cw, y + ch)
    }

    /** Outline width in px for an inner size (8 px at 512), as an integer number of dilation passes. */
    fun outlinePx(inner: Int) = StickerImage.outlineFor(inner).roundToInt()

    /** The ffmpeg filter that grows a grey mask by [r] px: full 3×3 and plus-shaped passes alternating (an octagon). */
    fun dilations(r: Int): String = (0 until r).joinToString(",") { if (it % 2 == 0) "dilation" else "dilation=coordinates=90" }

    suspend fun encode(
        ctx: Context, job: AnimatedSticker.Job, cut: Cutout, fps: Int, rung: AnimatedSticker.Rung,
        frames: Int, out: File, work: File, log: JobLog?, cpu: LongArray?, variant: Int,
    ): Long {
        work.mkdirs()
        val side = StickerImage.SIDE
        val vpx = pixels(cut.region, job.proxy.width, job.proxy.height)
        val mpx = pixels(cut.region, cut.masks.width, cut.masks.height)
        val o = outlinePx(side)
        val place = MaskOps.layout(vpx.width().toFloat(), vpx.height().toFloat(), side, o, cut.cut.toBooleanArray(), even = true)
        val cw = place[2]
        val ch = place[3]
        val down = if (rung.detail < side) {
            val k = rung.detail.toFloat() / side
            fun even(v: Float) = max(2, (v / 2).roundToInt() * 2)
            "scale=${even(cw * k)}:${even(ch * k)}:flags=lanczos,scale=$cw:$ch:flags=bicubic"
        } else "scale=$cw:$ch:flags=lanczos"
        // The layer over the subject: the corner marks and the caption, so it's named by both the caption and its place.
        val top = place[1].toFloat()
        val bottom = (place[1] + ch).toFloat()
        val dots = File(work, if (job.caption.isEmpty) "cut_dots.png" else "cut_dots_${Integer.toHexString("${job.caption}|$top|$bottom".hashCode())}.png")
        if (!dots.exists()) writeDots(dots, job.caption, top, bottom)
        val blink = File(work, "cut_blink_$variant.png")
        if (!blink.exists()) writeBlink(blink, 5 - variant)
        val k0 = cut.masks.firstIndex(job.startS)
        val pad = "pad=$side:$side:${place[0]}:${place[1]}"
        val graph =
            "[0:v]fps=$fps:start_time=0,crop=${vpx.width()}:${vpx.height()}:${vpx.left}:${vpx.top},$down,format=rgba[v];" +
                "[1:v]format=gray,framerate=fps=$fps:scene=100," +
                "crop=${mpx.width()}:${mpx.height()}:${mpx.left}:${mpx.top},scale=$cw:$ch:flags=bicubic," +
                "lut=y='clip((val-89)*255/77,0,255)',split[ma][mb];" +
                "[v][ma]alphamerge,$pad:color=black@0[s];" +
                "[mb]$pad:color=black,${dilations(o)},split[r1][r2];" +
                "[r1]lut=y=255[wh];[wh][r2]alphamerge[ring];" +
                "[ring][s]overlay=0:0:format=auto[o0];[o0][2:v]overlay=0:0:format=auto[o1];" +
                "[o1][3:v]overlay=0:0:format=auto:enable='mod(n,2)'[o]"
        job.proxy.await(job.startS, job.lengthS)
        Tools.ffmpeg(
            ctx,
            listOf("-loglevel", "error") + job.proxy.input(job.startS, job.lengthS, work) + listOf(
                "-framerate", MaskCache.BASE_FPS.toString(), "-start_number", k0.toString(),
                "-i", File(cut.masks.dir, "m_%06d.pgm").absolutePath,
                "-i", dots.absolutePath, "-i", blink.absolutePath,
                "-filter_complex", graph, "-map", "[o]", "-frames:v", frames.toString(), "-an",
                "-c:v", "libwebp_anim", "-lossless", "0", "-q:v", rung.q.toString(),
                "-compression_level", AnimatedSticker.LEVEL_FINAL.toString(),
                "-loop", "0", "-f", "webp", out.absolutePath,
            ),
            log, low = true, cpuMs = cpu,
        )
        return out.length()
    }

    private fun writeBlink(f: File, alpha: Int) {
        val b = Bitmap.createBitmap(StickerImage.SIDE, StickerImage.SIDE, Bitmap.Config.ARGB_8888)
        Canvas(b).drawRect(0f, 0f, 2f, 2f, Paint().apply { color = Color.argb(alpha.coerceIn(1, 5), 255, 255, 255) })
        val tmp = File(f.parentFile, f.name + "." + Thread.currentThread().id + ".tmp")
        tmp.outputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it) }
        tmp.renameTo(f)
    }

    private fun writeDots(f: File, caption: Caption, top: Float, bottom: Float) {
        val o = Bitmap.createBitmap(StickerImage.SIDE, StickerImage.SIDE, Bitmap.Config.ARGB_8888)
        val s = StickerImage.SIDE.toFloat()
        Canvas(o).apply {
            caption.draw(this, top, bottom)
            val dot = Paint().apply { color = Color.argb(6, 255, 255, 255) }
            for ((x, y) in listOf(0f to 0f, s - 2f to 0f, 0f to s - 2f, s - 2f to s - 2f)) drawRect(x, y, x + 2, y + 2, dot)
        }
        // Parallel probes may race here: write aside, then rename into place.
        val tmp = File(f.parentFile, f.name + "." + Thread.currentThread().id + ".tmp")
        tmp.outputStream().use { o.compress(Bitmap.CompressFormat.PNG, 100, it) }
        tmp.renameTo(f)
    }
}
