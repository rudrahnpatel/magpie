package app.share2stik.media

import android.content.Context
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * yt-dlp + ffmpeg from youtubedl-android. `init` unpacks Python and ffmpeg on first run
 * (a few seconds once per install/upgrade), so it runs lazily off the main thread.
 */
object Tools {
    private val mutex = Mutex()
    @Volatile private var ready = false

    suspend fun ensureInit(ctx: Context) {
        if (ready) return
        mutex.withLock {
            if (ready) return
            withContext(Dispatchers.IO) {
                YoutubeDL.getInstance().init(ctx.applicationContext)
                FFmpeg.getInstance().init(ctx.applicationContext)
            }
            ready = true
        }
    }

    /** Updates yt-dlp to the latest stable release (Instagram/YouTube break old versions). */
    suspend fun updateYtDlp(ctx: Context): String = withContext(Dispatchers.IO) {
        ensureInit(ctx)
        val status = YoutubeDL.getInstance().updateYoutubeDL(ctx.applicationContext, YoutubeDL.UpdateChannel.STABLE)
        val v = YoutubeDL.getInstance().versionName(ctx.applicationContext) ?: "?"
        when (status) {
            YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE -> "yt-dlp is up to date ($v)"
            else -> "yt-dlp updated to $v"
        }
    }

    fun ytDlpVersion(ctx: Context): String? = runCatching { YoutubeDL.getInstance().versionName(ctx.applicationContext) }.getOrNull()

    class FfmpegException(message: String) : Exception(message)

    /**
     * Runs the bundled ffmpeg binary directly. The ffmpeg module only unpacks it; it lives in
     * nativeLibraryDir as libffmpeg.so and needs the unpacked libs on LD_LIBRARY_PATH,
     * mirroring what YoutubeDL.execute sets up.
     */
    suspend fun ffmpeg(ctx: Context, args: List<String>, timeoutS: Long = 180): String = withContext(Dispatchers.IO) {
        ensureInit(ctx)
        val app = ctx.applicationContext
        val bin = File(app.applicationInfo.nativeLibraryDir, "libffmpeg.so")
        val packages = File(app.noBackupFilesDir, "youtubedl-android/packages")
        val cmd = listOf(bin.absolutePath, "-hide_banner", "-nostdin", "-y") + args
        val pb = ProcessBuilder(cmd).redirectErrorStream(true)
        pb.environment()["LD_LIBRARY_PATH"] =
            listOf("ffmpeg", "python").joinToString(":") { File(packages, "$it/usr/lib").absolutePath }
        pb.environment()["TMPDIR"] = app.cacheDir.absolutePath
        val p = pb.start()
        val out = StringBuilder()
        val reader = Thread {
            p.inputStream.bufferedReader().useLines { lines -> lines.forEach { synchronized(out) { out.appendLine(it) } } }
        }.apply { start() }
        try {
            if (!p.waitFor(timeoutS, TimeUnit.SECONDS)) {
                p.destroy()
                throw FfmpegException("ffmpeg took too long")
            }
        } catch (e: InterruptedException) {
            p.destroy()
            throw e
        }
        reader.join(2000)
        val log = synchronized(out) { out.toString() }
        if (p.exitValue() != 0) {
            throw FfmpegException("ffmpeg failed: " + log.lines().filter { it.isNotBlank() }.takeLast(4).joinToString(" | "))
        }
        log
    }
}
