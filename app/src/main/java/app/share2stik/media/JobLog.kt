package app.share2stik.media

import android.content.Context
import android.os.SystemClock
import android.util.Log
import app.share2stik.Paths
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Everything one job does at CLI level: commands, every stdout/stderr line, step timings and
 * the final error. Always mirrored to logcat (tags `share2stik.<tag>`); shown live in the
 * debug panel when debug mode is on, and saved under files/logs when the job ends.
 *
 * Lines are kept in memory (capped); the UI reads [snapshot] when [version] changes and
 * throttles itself, so a chatty process never drives recomposition per line.
 */
class JobLog(val title: String) {
    private val t0 = SystemClock.elapsedRealtime()
    private val started = System.currentTimeMillis()
    private val lines = ArrayList<String>()
    private val timings = LinkedHashMap<String, Long>()
    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version
    @Volatile var savedTo: File? = null
        private set

    fun add(tag: String, msg: String) {
        val t = (SystemClock.elapsedRealtime() - t0) / 1000.0
        val line = String.format(Locale.ROOT, "%7.2f %-6s %s", t, tag, msg)
        Log.i("share2stik.$tag", msg)
        synchronized(lines) {
            lines += line
            if (lines.size > MAX_LINES) lines.subList(0, lines.size - MAX_LINES).clear()
        }
        _version.value = _version.value + 1
    }

    fun snapshot(): List<String> = synchronized(lines) { ArrayList(lines) }

    fun text(): String = buildString {
        append("share2stik job: ").append(title).append('\n')
        append("started: ").append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(Date(started))).append('\n')
        snapshot().forEach { append(it).append('\n') }
    }

    /** Runs [block] as a named step, logging its start, end and duration. */
    suspend fun <T> step(name: String, block: suspend () -> T): T {
        add("step", "▶ $name")
        val s = SystemClock.elapsedRealtime()
        try {
            val r = block()
            val ms = SystemClock.elapsedRealtime() - s
            synchronized(timings) { timings[name] = ms }
            add("step", String.format(Locale.ROOT, "✓ %s %.2f s", name, ms / 1000.0))
            return r
        } catch (e: Throwable) {
            val ms = SystemClock.elapsedRealtime() - s
            add("step", String.format(Locale.ROOT, "✗ %s after %.2f s: %s", name, ms / 1000.0, e.message ?: e.javaClass.simpleName))
            throw e
        }
    }

    /** Records a timing measured elsewhere (e.g. resolve vs download inside one yt-dlp run). */
    fun mark(name: String, ms: Long) {
        synchronized(timings) { timings[name] = ms }
        add("step", String.format(Locale.ROOT, "✓ %s %.2f s", name, ms / 1000.0))
    }

    fun timingSummary(): String = synchronized(timings) {
        timings.entries.joinToString(" · ") { String.format(Locale.ROOT, "%s %.1f s", it.key, it.value / 1000.0) }
    }

    /** Writes the log to files/logs and keeps the newest [KEEP] logs. */
    fun save(ctx: Context): File? = runCatching {
        val dir = Paths.logsDir(ctx)
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date(started))
        val safe = title.replace(Regex("[^A-Za-z0-9_-]+"), "_").trim('_').take(40).ifBlank { "job" }
        val f = File(dir, "${stamp}_$safe.log")
        f.writeText(text())
        savedTo = f
        dir.listFiles()?.sortedByDescending { it.name }?.drop(KEEP)?.forEach { it.delete() }
        f
    }.getOrNull()

    companion object {
        const val MAX_LINES = 5000
        const val KEEP = 8

        fun saved(ctx: Context): List<File> =
            Paths.logsDir(ctx).listFiles()?.filter { it.name.endsWith(".log") }?.sortedByDescending { it.name }.orEmpty()
    }
}
