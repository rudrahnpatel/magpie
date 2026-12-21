package app.share2stik.media

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import java.io.File
import kotlin.math.log10

/**
 * Voice takes for photo stickers: AAC in MP4, mono, stopped automatically at [MAX_MS] (WhatsApp's
 * 10 s sticker-sound limit). [level] is polled by the UI for the meter. Not thread-safe: use it
 * from the main thread.
 */
class VoiceRecorder(private val ctx: Context) {
    private var rec: MediaRecorder? = null
    private var file: File? = null
    private var startedAt = 0L

    val recording get() = rec != null

    /** Starts a take into [out]. [onMaxReached] runs when the 10 s cap stops it. */
    fun start(out: File, onMaxReached: () -> Unit) {
        release()
        out.parentFile?.mkdirs()
        out.delete()
        @Suppress("DEPRECATION")
        val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(ctx) else MediaRecorder()
        try {
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioChannels(1)
            r.setAudioSamplingRate(44_100)
            r.setAudioEncodingBitRate(96_000)
            r.setMaxDuration(MAX_MS)
            r.setOutputFile(out.absolutePath)
            r.setOnInfoListener { _, what, _ ->
                if (what == MediaRecorder.MEDIA_RECORDER_INFO_MAX_DURATION_REACHED) onMaxReached()
            }
            r.prepare()
            r.start()
        } catch (e: Exception) {
            runCatching { r.release() }
            out.delete()
            throw e
        }
        rec = r
        file = out
        startedAt = android.os.SystemClock.elapsedRealtime()
    }

    fun elapsedMs(): Long = if (rec == null) 0 else android.os.SystemClock.elapsedRealtime() - startedAt

    /** Meter level 0..1 since the last call. */
    fun level(): Float = levelOf(runCatching { rec?.maxAmplitude ?: 0 }.getOrDefault(0))

    /** Stops the take. Returns the file, or null when it was too short to keep (MediaRecorder throws then). */
    fun stop(): File? {
        val r = rec ?: return null
        val f = file
        rec = null
        file = null
        val ok = runCatching { r.stop() }.isSuccess
        runCatching { r.release() }
        if (!ok || f == null || f.length() == 0L) {
            f?.delete()
            return null
        }
        return f
    }

    /** Drops any take in progress. */
    fun release() {
        val r = rec ?: return
        rec = null
        runCatching { r.stop() }
        runCatching { r.release() }
        file?.delete()
        file = null
    }

    companion object {
        const val MAX_MS = 10_000

        /** Maps MediaRecorder's 0..32767 amplitude to 0..1 on a 50 dB scale, so speech moves the meter. */
        fun levelOf(amplitude: Int): Float {
            if (amplitude <= 0) return 0f
            val db = 20 * log10(amplitude.coerceAtMost(32767) / 32767.0)
            return ((db + 50) / 50).toFloat().coerceIn(0f, 1f)
        }
    }
}
