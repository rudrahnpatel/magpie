package app.share2stik.media

import android.content.Context
import android.os.SystemClock
import app.share2stik.Prefs
import com.yausername.youtubedl_android.YoutubeDL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * Runs yt-dlp ourselves (same python, environment and helper paths that youtubedl-android sets
 * up in [YoutubeDL.execute]) so that we get stdout and stderr live, line by line, can kill a
 * stalled run, and can pass every flag we need. youtubedl-android is still what unpacks Python,
 * ffmpeg and yt-dlp ([Tools.ensureInit]) and what updates yt-dlp.
 */
object YtDlp {
    /** Shared by downloads and updates: an update replaces the yt-dlp file. */
    val fileLock = Mutex()

    const val STALL_S = 90L
    private const val UPDATE_EVERY_MS = 24 * 3600_000L
    private const val RETRY_AFTER_FAIL_MS = 3600_000L

    class Result(val exit: Int, val stderrTail: List<String>, val stdoutTail: List<String>, val stalled: Boolean)

    private fun base(ctx: Context) = File(ctx.applicationContext.noBackupFilesDir, "youtubedl-android")
    fun file(ctx: Context) = File(base(ctx), "yt-dlp/yt-dlp")
    private fun binDir(ctx: Context) = File(ctx.applicationContext.applicationInfo.nativeLibraryDir)

    /** The fixed helper flags youtubedl-android adds to every run. */
    fun helperArgs(ctx: Context): List<String> {
        val bin = binDir(ctx)
        val out = mutableListOf("--ffmpeg-location", File(bin, "libffmpeg.so").absolutePath)
        val qjs = File(bin, "libqjs.so")
        if (qjs.exists()) out += listOf("--js-runtimes", "quickjs:" + qjs.absolutePath)
        return out
    }

    /** Network flags from Settings: IPv4 (the phone's IPv6 route can stall), timeouts, retries. */
    fun networkArgs(): List<String> {
        val out = mutableListOf("--socket-timeout", "20", "--retries", "3", "--fragment-retries", "3", "--extractor-retries", "2")
        if (Prefs.forceIpv4.value) out.add(0, "-4")
        return out
    }

    private fun processBuilder(ctx: Context, args: List<String>): ProcessBuilder {
        val app = ctx.applicationContext
        val pk = File(base(ctx), "packages")
        val bin = binDir(ctx)
        val cmd = listOf(File(bin, "libpython.so").absolutePath, file(ctx).absolutePath) + args
        val pb = ProcessBuilder(cmd)
        val env = pb.environment()
        env["LD_LIBRARY_PATH"] = listOf("python", "ffmpeg", "aria2c").joinToString(":") { File(pk, "$it/usr/lib").absolutePath }
        env["SSL_CERT_FILE"] = File(pk, "python/usr/etc/tls/cert.pem").absolutePath
        env["PATH"] = System.getenv("PATH") + ":" + bin.absolutePath
        env["PYTHONHOME"] = File(pk, "python/usr").absolutePath
        env["HOME"] = File(pk, "python/usr").absolutePath
        env["TMPDIR"] = app.cacheDir.absolutePath
        env["PYTHONUNBUFFERED"] = "1"
        return pb
    }

    fun commandLine(ctx: Context, args: List<String>): String =
        (listOf("python", file(ctx).name) + args).joinToString(" ") { if (it.any { c -> c == ' ' || c == '*' || c == '[' || c == '|' }) "'$it'" else it }

    /**
     * Runs yt-dlp with [args]. Every line goes to [log] (tag ytdlp / ytdlp!) and stdout lines
     * also to [onStdout], stderr lines to [onStderr] (ffmpeg's progress during section downloads).
     * The run is killed when the coroutine is cancelled or when nothing is printed for [STALL_S]
     * seconds. Callers hold [fileLock].
     */
    suspend fun run(ctx: Context, args: List<String>, log: JobLog, onStderr: (String) -> Unit = {}, onStdout: (String) -> Unit = {}): Result = withContext(Dispatchers.IO) {
        Tools.ensureInit(ctx)
        log.add("ytdlp", "$ " + commandLine(ctx, args))
        val p = processBuilder(ctx, args).start()
        val lastOutput = java.util.concurrent.atomic.AtomicLong(SystemClock.elapsedRealtime())
        val errTail = ArrayDeque<String>()
        val outTail = ArrayDeque<String>()
        fun keep(q: ArrayDeque<String>, l: String) = synchronized(q) { q.addLast(l); if (q.size > 60) q.removeFirst() }
        val tOut = Thread {
            readLines(p.inputStream) { l ->
                lastOutput.set(SystemClock.elapsedRealtime())
                keep(outTail, l)
                log.add("ytdlp", l)
                onStdout(l)
            }
        }.apply { start() }
        val tErr = Thread {
            readLines(p.errorStream) { l ->
                lastOutput.set(SystemClock.elapsedRealtime())
                keep(errTail, l)
                log.add("ytdlp!", l)
                onStderr(l)
            }
        }.apply { start() }
        var stalled = false
        try {
            // Wake every 500 ms only to notice cancellation or a stall; the process does the work.
            while (!p.waitFor(500, TimeUnit.MILLISECONDS)) {
                currentCoroutineContext().ensureActive()
                if (SystemClock.elapsedRealtime() - lastOutput.get() > STALL_S * 1000) {
                    stalled = true
                    log.add("ytdlp!", "no output for $STALL_S s: stopping yt-dlp")
                    kill(p)
                    break
                }
            }
        } finally {
            if (p.isAlive) {
                log.add("ytdlp", "stopping yt-dlp (cancelled)")
                kill(p)
            }
        }
        tOut.join(2000)
        tErr.join(2000)
        val exit = runCatching { p.exitValue() }.getOrDefault(-1)
        log.add("ytdlp", "exit code $exit")
        Result(exit, synchronized(errTail) { errTail.toList() }, synchronized(outTail) { outTail.toList() }, stalled)
    }

    private fun kill(p: Process) {
        // Merges run ffmpeg as a child of python: take the children down too.
        runCatching { pidOf(p)?.let { Runtime.getRuntime().exec(arrayOf("/system/bin/pkill", "-9", "-P", it.toString())).waitFor(2, TimeUnit.SECONDS) } }
        p.destroyForcibly()
    }

    /** Android's process toString is "Process[pid=1234, hasExited=false]". */
    private fun pidOf(p: Process): Int? = Regex("pid=(\\d+)").find(p.toString())?.groupValues?.get(1)?.toIntOrNull()

    /** Splits a stream on \n and \r (progress lines use either). */
    private fun readLines(stream: InputStream, onLine: (String) -> Unit) {
        runCatching {
            stream.bufferedReader().use { r ->
                val sb = StringBuilder()
                while (true) {
                    val c = r.read()
                    if (c < 0) break
                    if (c == '\n'.code || c == '\r'.code) {
                        if (sb.isNotBlank()) onLine(sb.toString())
                        sb.setLength(0)
                    } else sb.append(c.toChar())
                }
                if (sb.isNotBlank()) onLine(sb.toString())
            }
        }
    }

    // ---------- Version and updates ----------

    /** `yt-dlp --version` of the file in use (stored in Prefs). Takes a few seconds (Python start). */
    suspend fun readVersion(ctx: Context, log: JobLog? = null): String? = withContext(Dispatchers.IO) {
        Tools.ensureInit(ctx)
        val l = log ?: JobLog("version")
        val r = run(ctx, listOf("--version"), l)
        val v = r.stdoutTail.lastOrNull()?.trim()?.takeIf { r.exit == 0 && it.isNotEmpty() }
        if (v != null) Prefs.ytDlpVersion = v
        v
    }

    /**
     * The saved version and check time only count for the file they were saved for. Settings can
     * outlive it: they were copied to another app id once, and a newer app can unpack its own
     * bundled copy over it. That one is old, and sites refuse it.
     */
    fun stateFits(savedSize: Long, fileSize: Long): Boolean = savedSize > 0 && savedSize == fileSize
    private fun stateFits(ctx: Context) = stateFits(Prefs.ytDlpSize, file(ctx).length())

    fun neverUpdated(ctx: Context): Boolean = Prefs.ytDlpCheckedAt == 0L || !stateFits(ctx)
    fun updateDue(ctx: Context): Boolean = neverUpdated(ctx) || System.currentTimeMillis() - Prefs.ytDlpCheckedAt > UPDATE_EVERY_MS

    /**
     * Updates yt-dlp to the latest stable release with our own downloader (GitHub API → asset →
     * temp file → rename), which has hard connect/read timeouts. youtubedl-android's updater is
     * not used: it reads the API with no socket timeout, a blocking read no coroutine timeout can
     * break, and it would hold [fileLock] (and every download) for as long as it hangs.
     * Every attempt is recorded, so a failing update is retried after [RETRY_AFTER_FAIL_MS] instead
     * of before every download. Returns a message for the user.
     */
    suspend fun update(ctx: Context, log: JobLog): String = fileLock.withLock {
        withContext(Dispatchers.IO) {
            Tools.ensureInit(ctx)
            if (!stateFits(ctx)) Prefs.ytDlpVersion = null
            val before = Prefs.ytDlpVersion
            log.add("update", "checking for a new yt-dlp (stable), current ${before ?: "bundled"}")
            var ok = false
            try {
                runInterruptible { fallbackUpdate(ctx, log) }
                ok = true
            } finally {
                // Success: next check in a day. Failure: try again in an hour, not on every download.
                Prefs.ytDlpCheckedAt = System.currentTimeMillis() - if (ok) 0 else UPDATE_EVERY_MS - RETRY_AFTER_FAIL_MS
                Prefs.ytDlpSize = file(ctx).length()
            }
            val v = readVersion(ctx, log)
            log.add("update", "yt-dlp in use: ${v ?: "?"}")
            when {
                v == null -> "yt-dlp update finished (version unknown)"
                v == before -> "yt-dlp is up to date ($v)"
                else -> "yt-dlp updated to $v"
            }
        }
    }

    /** Own updater: GitHub API → asset "yt-dlp" → temp file → rename over the old one. */
    private fun fallbackUpdate(ctx: Context, log: JobLog) {
        val t0 = SystemClock.elapsedRealtime()
        val api = "https://api.github.com/repos/yt-dlp/yt-dlp/releases/latest"
        log.add("update", "GET $api")
        val json = JSONObject(http(api).use { it.readBytes().decodeToString() })
        val tag = json.optString("tag_name")
        val assets = json.getJSONArray("assets")
        val url = (0 until assets.length()).map { assets.getJSONObject(it) }
            .firstOrNull { it.optString("name") == "yt-dlp" }?.optString("browser_download_url")
            ?: error("release $tag has no yt-dlp asset")
        if (tag.isNotEmpty() && tag == Prefs.ytDlpVersion) {
            log.add("update", "already at $tag")
            return
        }
        log.add("update", "GET $url")
        val target = file(ctx)
        val tmp = File(target.parentFile, "yt-dlp.download")
        http(url).use { input -> tmp.outputStream().use { input.copyTo(it) } }
        if (tmp.length() < 500_000) { tmp.delete(); error("downloaded yt-dlp looks broken (${tmp.length()} bytes)") }
        if (!tmp.renameTo(target)) { tmp.delete(); error("cannot replace yt-dlp") }
        log.add("update", "fallback updater: $tag, ${target.length() / 1024} KB in ${SystemClock.elapsedRealtime() - t0} ms")
    }

    private fun http(url: String): InputStream {
        var u = URL(url)
        repeat(5) {
            val c = (u.openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000
                readTimeout = 20_000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "share2stik")
            }
            val code = c.responseCode
            if (code in 300..399) {
                u = URL(u, c.getHeaderField("Location"))
                c.disconnect()
            } else if (code == 200) {
                return c.inputStream
            } else {
                c.disconnect()
                error("HTTP $code from ${u.host}")
            }
        }
        error("too many redirects")
    }
}
