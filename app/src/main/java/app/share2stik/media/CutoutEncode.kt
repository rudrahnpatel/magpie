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
 * What the animated encoder needs to cut the subject out: the cached masks and the part of the
 * frame the sticker shows ([region], normalised; the subject's box over the whole clip inside
 * the user's crop, so the subject fills the canvas and doesn't jump between frames).
 */
data class Cutout(val masks: MaskCache.Masks, val region: RectF) {
    val key: String get() = "${masks.model}|${region.left},${region.top},${region.right},${region.bottom}"
}

/**
 * Animated cut-out encode, all in ffmpeg (bundled build has every filter used here):
 *
 * video → fps → crop to region → scale to the content box → RGBA ─┐
 * masks (PGM, [MaskCache.BASE_FPS]) → framerate (blends neighbouring masks to the output fps)
 *   → same crop/scale → soft threshold ─┬─ alphamerge with the video → pad on the 512 canvas = subject
 *                                       └─ pad → dilation × outline px (3×3 and plus kernels
 *                                          alternating ≈ a round brush) = white ring
 * ring under subject, then the almost-invisible corner marks (libwebp trims transparent edges,
 * WhatsApp wants the first frame to cover the canvas) → libwebp_anim.
 *
 * No `tmix` on the masks: it stamps the averaged frame with an end frame's time, which put the
 * mask a step behind the picture (a visible background fringe on moving subjects in host tests).
 * Temporal smoothing comes from the Person model's STREAM_MODE and the `framerate` blend.
 */
object CutoutEncode {
    /** Extra room around the subject's box (fraction of its size) so soft edges aren't cut. */
    private const val BOX_PAD = 0.04f

    /** The sticker's region for this clip and crop, or null when no subject is found in it. */
    fun region(masks: MaskCache.Masks, crop: Crop, size: VideoSize, startS: Double, lengthS: Double): RectF? {
        val box = masks.unionBox(startS, lengthS) ?: return null
        val px = box.width() * BOX_PAD
        val py = box.height() * BOX_PAD
        box.inset(-px, -py)
        val c = crop.norm(size.width, size.height)
        if (!box.intersect(c)) return null
        if (box.width() * box.height() < 0.001f) return null
        return box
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
        startS: Double, lengthS: Double, frames: Int, out: File, work: File, log: JobLog?,
    ): Long {
        work.mkdirs()
        val side = StickerImage.SIDE
        val vw = job.videoSize.width
        val vh = job.videoSize.height
        val vpx = pixels(cut.region, vw, vh)
        val mpx = pixels(cut.region, cut.masks.width, cut.masks.height)
        val o = outlinePx(rung.side)
        val ratio = vpx.width().toFloat() / vpx.height()
        val (cw, ch) = StickerImage.contentSize(ratio, max(64, rung.side - 2 * (o + 2)))
        val dots = File(work, "cut_dots.png")
        if (!dots.exists()) writeDots(dots)
        val k0 = cut.masks.firstIndex(startS)
        val pad = "pad=$side:$side:(ow-iw)/2:(oh-ih)/2"
        val graph =
            "[0:v]fps=$fps,crop=${vpx.width()}:${vpx.height()}:${vpx.left}:${vpx.top},scale=$cw:$ch:flags=lanczos,format=rgba[v];" +
                "[1:v]format=gray,framerate=fps=$fps:scene=100," +
                "crop=${mpx.width()}:${mpx.height()}:${mpx.left}:${mpx.top},scale=$cw:$ch:flags=bicubic," +
                "lut=y='clip((val-89)*255/77,0,255)',split[ma][mb];" +
                "[v][ma]alphamerge,$pad:color=black@0[s];" +
                "[mb]$pad:color=black,${dilations(o)},split[r1][r2];" +
                "[r1]lut=y=255[wh];[wh][r2]alphamerge[ring];" +
                "[ring][s]overlay=0:0:format=auto[o0];[o0][2:v]overlay=0:0:format=auto[o]"
        Tools.ffmpeg(
            ctx,
            listOf(
                "-loglevel", "error", "-stats",
                "-ss", Audio.fmt(startS), "-t", Audio.fmt(lengthS + 0.2), "-i", job.video.absolutePath,
                "-framerate", MaskCache.BASE_FPS.toString(), "-start_number", k0.toString(),
                "-i", File(cut.masks.dir, "m_%06d.pgm").absolutePath,
                "-i", dots.absolutePath,
                "-filter_complex", graph, "-map", "[o]", "-frames:v", frames.toString(), "-an",
                "-c:v", "libwebp_anim", "-lossless", "0", "-q:v", rung.q.toString(), "-compression_level", "3",
                "-loop", "0", "-f", "webp", out.absolutePath,
            ),
            log,
        )
        return out.length()
    }

    private fun writeDots(f: File) {
        val o = Bitmap.createBitmap(StickerImage.SIDE, StickerImage.SIDE, Bitmap.Config.ARGB_8888)
        val s = StickerImage.SIDE.toFloat()
        Canvas(o).apply {
            val dot = Paint().apply { color = Color.argb(6, 255, 255, 255) }
            for ((x, y) in listOf(0f to 0f, s - 2f to 0f, 0f to s - 2f, s - 2f to s - 2f)) drawRect(x, y, x + 2, y + 2, dot)
        }
        f.outputStream().use { o.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
