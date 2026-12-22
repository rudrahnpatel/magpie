package app.share2stik.core

import org.json.JSONObject
import java.io.File

/** Long-video section rules from the Rust core (`core/src/section.rs`). */
object SectionCore {
    data class Limits(val longVideoS: Double, val padS: Double, val maxWindowS: Double, val defaultWindowS: Double, val minWindowS: Double)

    val limits: Limits by lazy {
        val o = Core.invoke("section_limits") as JSONObject
        Limits(o.getDouble("long_video_s"), o.getDouble("pad_s"), o.getDouble("max_window_s"), o.getDouble("default_window_s"), o.getDouble("min_window_s"))
    }

    /** A muxed progressive format the picker can stream, with the headers yt-dlp would send. */
    data class Preview(val url: String, val formatId: String, val height: Int?, val headers: Map<String, String>)

    data class Probe(
        val title: String?,
        val duration: Double?,
        val isLive: Boolean,
        val thumbnail: String?,
        val formats: Int,
        val preview: Preview?,
        val long: Boolean,
        /** YouTube's "most replayed" graph over the whole video, when there is one. */
        val replay: Replay? = null,
    )

    /** All in seconds of the original video; [offset] = where [start] sits in the downloaded file. */
    data class Plan(val start: Double, val end: Double, val dlStart: Double, val dlEnd: Double, val offset: Double)

    /** Reads yt-dlp's info JSON (first line of [file]). */
    fun probe(file: File): Probe {
        val o = Core.invoke("probe_info", JSONObject().put("path", file.absolutePath)) as JSONObject
        val p = o.optJSONObject("preview")
        val preview = p?.let {
            val h = it.optJSONObject("http_headers")
            Preview(
                it.getString("url"),
                it.optString("format_id"),
                if (it.isNull("height")) null else it.optInt("height"),
                h?.keys()?.asSequence()?.associateWith { k -> h.getString(k) }.orEmpty(),
            )
        }
        return Probe(
            o.str("title"),
            if (o.isNull("duration")) null else o.optDouble("duration"),
            o.optBoolean("is_live"),
            o.str("thumbnail"),
            o.optInt("formats"),
            preview,
            o.optBoolean("long", true),
            o.optJSONObject("replay")?.let(Replay::of),
        )
    }

    fun plan(start: Double, end: Double?, duration: Double?): Plan {
        val args = JSONObject().put("start", start)
        if (end != null) args.put("end", end)
        if (duration != null) args.put("duration", duration)
        val o = Core.invoke("plan_section", args) as JSONObject
        return Plan(o.getDouble("start"), o.getDouble("end"), o.getDouble("dl_start"), o.getDouble("dl_end"), o.getDouble("offset"))
    }

    /** "83", "1:23", "1:02:03", "1m23s" → seconds; null when unreadable. */
    fun parseTimestamp(text: String): Double? =
        (Core.invoke("parse_timestamp", JSONObject().put("text", text)) as? Number)?.toDouble()

    private fun JSONObject.str(k: String) = if (isNull(k)) null else optString(k).takeIf { it.isNotBlank() }
}
