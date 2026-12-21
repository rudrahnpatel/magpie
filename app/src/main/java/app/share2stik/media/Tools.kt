package app.share2stik.media

import android.content.Context
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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

    class FfmpegException(message: String) : Exception(message)

    /**
     * Runs the bundled ffmpeg binary directly. The ffmpeg module only unpacks it; it lives in
     * nativeLibraryDir as libffmpeg.so and needs the unpacked libs on LD_LIBRARY_PATH,
     * mirroring what YoutubeDL.execute sets up. The command and every output line go to [log].
     * [low] runs it niced; [cpuMs] receives its CPU time (sampled, so a lower bound).
     */
    suspend fun ffmpeg(ctx: Context, args: List<String>, log: JobLog? = null, timeoutS: Long = 180, low: Boolean = false, cpuMs: LongArray? = null): String = withContext(Dispatchers.IO) {
        ensureInit(ctx)
        val app = ctx.applicationContext
        val bin = File(app.applicationInfo.nativeLibraryDir, "libffmpeg.so")
        val packages = File(app.noBackupFilesDir, "youtubedl-android/packages")
        // Background work (proxy, variants) runs niced so the UI and the player stay smooth.
        val nice = if (low && File("/system/bin/nice").exists()) listOf("/system/bin/nice", "-n", "10") else emptyList()
        val cmd = nice + listOf(bin.absolutePath, "-hide_banner", "-nostdin", "-y") + args
        log?.add("ffmpeg", "$ ffmpeg " + cmd.drop(nice.size + 1).joinToString(" ") { if (' ' in it || ';' in it || '[' in it) "'$it'" else it })
        val pb = ProcessBuilder(cmd).redirectErrorStream(true)
        pb.environment()["LD_LIBRARY_PATH"] =
            listOf("ffmpeg", "python").joinToString(":") { File(packages, "$it/usr/lib").absolutePath }
        pb.environment()["TMPDIR"] = app.cacheDir.absolutePath
        val p = pb.start()
        val out = StringBuilder()
        val reader = Thread {
            runCatching {
                p.inputStream.bufferedReader().use { r ->
                    val sb = StringBuilder()
                    fun flush() {
                        if (sb.isNotBlank()) {
                            val l = sb.toString()
                            synchronized(out) { out.appendLine(l) }
                            log?.add("ffmpeg", l)
                        }
                        sb.setLength(0)
                    }
                    while (true) {
                        val c = r.read()
                        if (c < 0) break
                        if (c == '\n'.code || c == '\r'.code) flush() else sb.append(c.toChar())
                    }
                    flush()
                }
            }
        }.apply { start() }
        val pid = Regex("pid=(\\d+)").find(p.toString())?.groupValues?.get(1)
        var cpuTicks = 0L
        fun readCpu() {
            // utime + stime (fields 14, 15) in clock ticks; the last read before exit is close enough.
            pid ?: return
            runCatching {
                val f = File("/proc/$pid/stat").readText().substringAfterLast(')').trim().split(' ')
                cpuTicks = f[11].toLong() + f[12].toLong()
            }
        }
        try {
            var waited = 0L
            while (!p.waitFor(250, TimeUnit.MILLISECONDS)) {
                currentCoroutineContext().ensureActive()
                readCpu()
                waited += 250
                if (waited > timeoutS * 1000) {
                    p.destroyForcibly()
                    throw FfmpegException("ffmpeg took too long")
                }
            }
        } finally {
            if (p.isAlive) p.destroyForcibly()
        }
        reader.join(2000)
        val text = synchronized(out) { out.toString() }
        cpuMs?.set(0, cpuTicks * 10)
        log?.add("ffmpeg", "exit code ${p.exitValue()}" + if (cpuTicks > 0) " · cpu ≥${cpuTicks * 10} ms" else "")
        if (p.exitValue() != 0) {
            throw FfmpegException("ffmpeg failed: " + text.lines().filter { it.isNotBlank() }.takeLast(4).joinToString(" | "))
        }
        text
    }
}
