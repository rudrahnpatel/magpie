package app.share2stik.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.os.SystemClock
import com.google.android.gms.common.moduleinstall.InstallStatusListener
import com.google.android.gms.common.moduleinstall.ModuleInstall
import com.google.android.gms.common.moduleinstall.ModuleInstallRequest
import com.google.android.gms.common.moduleinstall.ModuleInstallStatusUpdate
import com.google.android.gms.common.moduleinstall.ModuleInstallStatusUpdate.InstallState
import com.google.android.gms.tasks.Task
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.segmentation.subject.SubjectSegmentation
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenter
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenterOptions
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToInt

/**
 * "Remove background" for still stickers: ML Kit Subject Segmentation cuts the main subject out
 * of the cropped frame on the phone, it is fitted onto a transparent 512x512 canvas and gets a
 * white outline that follows its shape ([MaskOps]).
 *
 * The model is not in the APK: Google Play services downloads it on first use. [state] says
 * where that is, so the editor can show "downloading" or "not available".
 */
object BackgroundRemover {
    sealed interface ModelState {
        data object Unknown : ModelState
        data object Checking : ModelState
        /** [progress] 0..1, or null while pending/installing. */
        data class Downloading(val progress: Float?) : ModelState
        data object Ready : ModelState
        data class Unavailable(val reason: String) : ModelState
    }

    class NoSubjectException : Exception("No clear subject found in this frame")

    /** White outline width on the 512 canvas. */
    const val OUTLINE = 8f
    /** Below this share of the picture the "subject" is noise: keep the normal frame. */
    private const val MIN_COVERAGE = 0.005f
    /** Longest side the frame is segmented at (ML Kit wants at least 512 px). */
    const val GRAB_MAX = 1280

    private val _state = MutableStateFlow<ModelState>(ModelState.Unknown)
    val state: StateFlow<ModelState> = _state

    private val lock = Mutex()
    private var client: SubjectSegmenter? = null

    @Synchronized
    private fun segmenter(): SubjectSegmenter = client ?: SubjectSegmentation.getClient(
        SubjectSegmenterOptions.Builder().enableForegroundConfidenceMask().build(),
    ).also { client = it }

    /**
     * Makes sure the model is on the phone, downloading it through Play services if needed.
     * Returns true when it is ready. Safe to call repeatedly.
     */
    suspend fun prepare(ctx: Context, log: JobLog? = null): Boolean = lock.withLock {
        if (_state.value == ModelState.Ready) return@withLock true
        _state.value = ModelState.Checking
        val installer = ModuleInstall.getClient(ctx.applicationContext)
        try {
            val seg = segmenter()
            if (installer.areModulesAvailable(seg).await().areModulesAvailable()) {
                _state.value = ModelState.Ready
                return@withLock true
            }
            log?.add("cutout", "model not on the phone yet: asking Play services to download it")
            _state.value = ModelState.Downloading(null)
            val done = CompletableDeferred<Int>()
            val listener = InstallStatusListener { u: ModuleInstallStatusUpdate ->
                when (u.installState) {
                    InstallState.STATE_DOWNLOADING -> {
                        val p = u.progressInfo
                        val f = if (p != null && p.totalBytesToDownload > 0) p.bytesDownloaded.toFloat() / p.totalBytesToDownload else null
                        _state.value = ModelState.Downloading(f)
                    }
                    InstallState.STATE_COMPLETED, InstallState.STATE_FAILED, InstallState.STATE_CANCELED -> done.complete(u.installState)
                    else -> {}
                }
            }
            val req = ModuleInstallRequest.Builder().addApi(seg).setListener(listener).build()
            val resp = installer.installModules(req).await()
            if (resp.areModulesAlreadyInstalled()) {
                _state.value = ModelState.Ready
                return@withLock true
            }
            val end = withTimeoutOrNull(5 * 60_000L) { done.await() }
            try { installer.unregisterListener(listener) } catch (_: Exception) {}
            if (end == InstallState.STATE_COMPLETED) {
                log?.add("cutout", "model downloaded")
                _state.value = ModelState.Ready
                true
            } else {
                val why = when (end) {
                    null -> "The cut-out model download is taking too long. Try again on Wi-Fi."
                    InstallState.STATE_CANCELED -> "The cut-out model download was cancelled."
                    else -> "Couldn't download the cut-out model."
                }
                log?.add("cutout!", "model download ended: state $end")
                // Not permanent: a later toggle retries.
                _state.value = ModelState.Unavailable(why)
                false
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            if (_state.value !is ModelState.Ready) _state.value = ModelState.Unknown
            throw e
        } catch (e: Exception) {
            log?.add("cutout!", "model check failed: ${e.javaClass.simpleName}: ${e.message}")
            _state.value = ModelState.Unavailable("Needs Google Play services, which this phone doesn't have or couldn't reach.")
            false
        }
    }

    /**
     * The still sticker with the background removed: [frame] cropped by [crop], subject cut out,
     * fitted into 512x512 on transparent, white outline [OUTLINE] px around its shape.
     * Throws [NoSubjectException] when nothing clear is found, or ML Kit's error.
     */
    suspend fun cutout(frame: Bitmap, crop: Crop, video: VideoSize?, log: JobLog?): Bitmap {
        val vw = video?.width ?: frame.width
        val vh = video?.height ?: frame.height
        val n = crop.norm(vw, vh)
        val from = Rect(
            (n.left * frame.width).roundToInt(), (n.top * frame.height).roundToInt(),
            (n.right * frame.width).roundToInt(), (n.bottom * frame.height).roundToInt(),
        )
        val src = Bitmap.createBitmap(frame, from.left, from.top, from.width().coerceAtLeast(1), from.height().coerceAtLeast(1))
            .let { if (it.config == Bitmap.Config.ARGB_8888) it else it.copy(Bitmap.Config.ARGB_8888, false) }
        val w = src.width
        val h = src.height

        val t0 = SystemClock.elapsedRealtime()
        val conf = confidence(src)
        val ms = SystemClock.elapsedRealtime() - t0
        log?.add("cutout", "segmented ${w}x$h in $ms ms")

        return withContext(Dispatchers.Default) {
            val alpha = MaskOps.alphaFromConfidence(conf)
            val cov = MaskOps.coverage(alpha)
            val box = MaskOps.robustBounds(alpha, w, h)
            if (box == null || cov < MIN_COVERAGE) throw NoSubjectException()
            log?.add("cutout", "subject covers ${(cov * 100).roundToInt()} % of the crop, box ${box.joinToString(",")}")

            // Subject with its soft alpha, at source size.
            val px = IntArray(w * h)
            src.getPixels(px, 0, w, 0, 0, w, h)
            for (i in px.indices) {
                val a = (alpha[i] * 255f).roundToInt()
                px[i] = (a shl 24) or (px[i] and 0x00FFFFFF)
            }
            val subject = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)

            // Scale its box up until it touches the canvas edges (outline + 2 px left), and let a side
            // cut by the crop (a bust's bottom) sit flush on the canvas edge with no outline there.
            val side = StickerImage.SIDE
            val cut = MaskOps.cutSides(floatArrayOf(box[0].toFloat(), box[1].toFloat(), box[2].toFloat(), box[3].toFloat()), floatArrayOf(0f, 0f, w.toFloat(), h.toFloat()))
            val (dl, dt, dw, dh) = MaskOps.layout((box[2] - box[0]).toFloat(), (box[3] - box[1]).toFloat(), side, OUTLINE.roundToInt(), cut).toList()
            log?.add("cutout", "placed ${dw}x$dh at $dl,$dt, cut by the crop: ${cut.joinToString()}")
            val canvas = Bitmap.createBitmap(side, side, Bitmap.Config.ARGB_8888)
            Canvas(canvas).drawBitmap(subject, Rect(box[0], box[1], box[2], box[3]), Rect(dl, dt, dl + dw, dt + dh), Paint(Paint.FILTER_BITMAP_FLAG))

            // Outline: grow the placed subject's shape with a round brush, white under the subject.
            val placed = IntArray(side * side)
            canvas.getPixels(placed, 0, side, 0, 0, side, side)
            val a = FloatArray(placed.size) { ((placed[it] ushr 24) and 0xFF) / 255f }
            val ring = MaskOps.outline(a, side, side, OUTLINE)
            val out = MaskOps.overWhite(placed, ring)
            Bitmap.createBitmap(out, side, side, Bitmap.Config.ARGB_8888)
        }
    }

    /** Foreground confidence (0..1, row-major, one per pixel of [src]) from the subject model. */
    internal suspend fun confidence(src: Bitmap): FloatArray {
        val result = segmenter().process(InputImage.fromBitmap(src, 0)).await()
        _state.value = ModelState.Ready
        val buf = result.foregroundConfidenceMask ?: throw NoSubjectException()
        buf.rewind()
        val n = src.width * src.height
        if (buf.remaining() != n) throw IllegalStateException("Mask is ${buf.remaining()} values for a ${src.width}x${src.height} picture")
        return FloatArray(n).also { buf.get(it) }
    }

    private suspend fun <T> Task<T>.await(): T = suspendCancellableCoroutine { cont ->
        addOnSuccessListener { cont.resume(it) }
        addOnFailureListener { cont.resumeWithException(it) }
        addOnCanceledListener { cont.cancel() }
    }
}
