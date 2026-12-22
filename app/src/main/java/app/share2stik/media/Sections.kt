package app.share2stik.media

import android.content.Context
import android.os.SystemClock
import app.share2stik.core.Replay
import app.share2stik.core.SectionCore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/** Where a section file sits in the original video (seconds of the original). */
data class SectionInfo(val start: Double, val end: Double, val dlStart: Double, val dlEnd: Double, val duration: Double?) {
    /** "12:03–12:13 of 24:51" (the window the user marked). */
    fun label(): String = Sections.clock(start) + "–" + Sections.clock(end) + (duration?.let { " of " + Sections.clock(it) } ?: "")
}

/**
 * Long videos: download only the part the user wants.
 *
 * One yt-dlp run resolves the link, writes its info JSON (`--print-to-file pre_process:`) and,
 * thanks to `--match-filter`, downloads the video whole only when it is at most 2 minutes long
 * and not live: short reels cost exactly what they did before (one Python start, one extraction).
 * Anything longer stops right after extraction; the section picker then asks for a window and a
 * second run downloads just that window (`--download-sections`, padded, no keyframe cuts),
 * reusing the info JSON (`--load-info-json`) so the link is not extracted twice.
 */
object Sections {
    sealed interface Choice {
        data class Window(val start: Double, val end: Double) : Choice
        data object Whole : Choice
    }

    /** The last window per link (in memory), so "Try again" reopens the picker where it was. */
    private val lastWindow = HashMap<String, Choice.Window>()

    fun lastWindow(url: String): Choice.Window? = synchronized(lastWindow) { lastWindow[url] }

    /**
     * yt-dlp's filter for "download whole". A missing duration fails `duration<=120`, so unknown
     * lengths go to the picker, except on Instagram (`<=?` lets a missing duration pass): reels
     * are short, and a picker for every reel without metadata would be a regression.
     */
    fun matchFilter(platform: String?): String {
        val max = SectionCore.limits.longVideoS.toInt()
        val op = if (platform == "instagram") "<=?" else "<="
        return "duration$op$max & !is_live"
    }

    /**
     * Gets the video for [url]: whole when short, else a section picked through [ask].
     * [ask] runs without the yt-dlp file lock held (the user may take a while).
     */
    suspend fun fetch(
        ctx: Context,
        url: String,
        platform: String?,
        jobDir: File,
        log: JobLog,
        ask: suspend (SectionCore.Probe) -> Choice,
        onProgress: (DlProgress) -> Unit,
    ): SourceMedia {
        jobDir.mkdirs()
        val probeFile = File(jobDir, "probe.json")
        val t0 = SystemClock.elapsedRealtime()
        try {
            val media = YtDlp.fileLock.withLock {
                Downloader.download(
                    ctx, url, platform, jobDir, log, onProgress,
                    DlOptions(extra = listOf("--match-filter", matchFilter(platform)), probeFile = probeFile),
                )
            }
            // The same run already wrote the info JSON: the graph costs no request, only this read.
            val replay = if (platform == "youtube") replayOf(probeFile, log) else null
            probeFile.delete()
            return media.copy(replay = replay)
        } catch (e: LongVideoException) {
            log.mark("resolve", SystemClock.elapsedRealtime() - t0)
        }
        val probe = withContext(Dispatchers.IO) { runCatching { SectionCore.probe(probeFile) } }.getOrElse {
            log.add("section!", "can't read yt-dlp's info JSON (${it.message}): downloading the whole video")
            return whole(ctx, url, platform, jobDir, log, null, onProgress)
        }.let { if (platform == "youtube") it else it.copy(replay = null) }
        probe.replay?.let { log.add("replay", describe(it)) }
        log.add(
            "section",
            "long video: duration ${probe.duration?.let { clock(it) } ?: "unknown"}, live ${probe.isLive}, ${probe.formats} formats, " +
                "preview " + (probe.preview?.let { "format ${it.formatId} (${it.height ?: "?"}p)" } ?: "none (no muxed HTTP format)"),
        )
        if (probe.formats == 0) {
            log.add("section", "info JSON has no formats: downloading the whole video")
            return whole(ctx, url, platform, jobDir, log, null, onProgress)
        }
        val choice = ask(probe)
        return when (choice) {
            Choice.Whole -> {
                log.add("section", "user chose the whole video")
                whole(ctx, url, platform, jobDir, log, probeFile, onProgress).copy(replay = probe.replay)
            }
            is Choice.Window -> {
                synchronized(lastWindow) { lastWindow[url] = choice }
                val plan = SectionCore.plan(choice.start, choice.end, probe.duration)
                val range = "*" + num(plan.dlStart) + "-" + num(plan.dlEnd)
                log.add("section", "window ${clock(plan.start)}–${clock(plan.end)}, downloading $range (±${num(SectionCore.limits.padS)} s, no keyframe cuts)")
                onProgress(DlProgress(0f, "Starting download"))
                val media = try {
                    log.step("section download") {
                        YtDlp.fileLock.withLock {
                            Downloader.download(
                                ctx, url, platform, jobDir, log, onProgress,
                                DlOptions(
                                    extra = listOf("--download-sections", range),
                                    infoJson = probeFile,
                                    sectionS = plan.dlEnd - plan.dlStart,
                                ),
                            )
                        }
                    }
                } catch (e: DownloadException) {
                    // ffmpeg fetches sections itself (no -4, no chunking): point to the way out.
                    throw DownloadException(
                        "Couldn't download just this part (${e.message?.removeSuffix(".")}). Tap Try again and choose " +
                            "\"Download whole video anyway\", which uses yt-dlp's own downloader.",
                        e.raw, suggestUpdate = false, networkHint = e.networkHint,
                    )
                }
                probeFile.delete()
                media.copy(
                    title = probe.title ?: media.title,
                    section = SectionInfo(plan.start, plan.end, plan.dlStart, plan.dlEnd, probe.duration),
                    replay = probe.replay,
                )
            }
        }
    }

    /** The "most replayed" graph in yt-dlp's info JSON; null when there is none or it can't be read. */
    private suspend fun replayOf(probeFile: File, log: JobLog): Replay? = withContext(Dispatchers.IO) {
        val t0 = SystemClock.elapsedRealtime()
        runCatching { SectionCore.probe(probeFile).replay }
            .onFailure { log.add("replay!", "can't read the info JSON: ${it.message}") }.getOrNull()
            .also { log.add("replay", (it?.let(::describe) ?: "no most-replayed graph") + " · read in ${SystemClock.elapsedRealtime() - t0} ms") }
    }

    private fun describe(r: Replay) = "most-replayed graph, ${num(r.step)} s per point, peaks at " +
        (r.peaks.joinToString { clock(it.mid) }.ifEmpty { "none" })

    private suspend fun whole(
        ctx: Context, url: String, platform: String?, jobDir: File, log: JobLog, probeFile: File?, onProgress: (DlProgress) -> Unit,
    ): SourceMedia {
        val media = YtDlp.fileLock.withLock {
            Downloader.download(ctx, url, platform, jobDir, log, onProgress, DlOptions(infoJson = probeFile))
        }
        probeFile?.delete()
        return media
    }

    private val TIME = Regex("""time=\s*(-?)(\d+):(\d{2}):(\d{2}(?:\.\d+)?)""")

    /** ffmpeg's "frame=… time=00:00:05.46 …" during a section of [lengthS] seconds → progress. */
    fun ffmpegProgress(line: String, lengthS: Double): DlProgress? {
        val m = TIME.find(line) ?: return null
        if (m.groupValues[1] == "-") return null
        val t = m.groupValues[2].toDouble() * 3600 + m.groupValues[3].toDouble() * 60 + m.groupValues[4].toDouble()
        if (lengthS <= 0) return null
        val f = (t / lengthS).coerceIn(0.0, 1.0)
        return DlProgress(f.toFloat(), String.format(Locale.ROOT, "%d%% · %.1f of %.1f s", (f * 100).toInt(), t.coerceAtMost(lengthS), lengthS))
    }

    /** 83 → "1:23", 3723 → "1:02:03" (whole seconds, floored). */
    fun clock(s: Double): String {
        val t = s.coerceAtLeast(0.0).toLong()
        return if (t >= 3600) String.format(Locale.ROOT, "%d:%02d:%02d", t / 3600, (t / 60) % 60, t % 60)
        else String.format(Locale.ROOT, "%d:%02d", t / 60, t % 60)
    }

    /** yt-dlp section bounds: plain seconds, at most 3 decimals, no locale commas. */
    fun num(s: Double): String = String.format(Locale.ROOT, "%.3f", s).trimEnd('0').trimEnd('.')
}
