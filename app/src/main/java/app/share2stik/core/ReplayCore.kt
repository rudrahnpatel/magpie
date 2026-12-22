package app.share2stik.core

import org.json.JSONArray
import org.json.JSONObject

/** A part people went back to; [json] goes back to the core as it came. */
class ReplayPeak(val start: Double, val end: Double, val window: Core.Range, internal val json: JSONObject) {
    val mid get() = (start + end) / 2
}

/**
 * YouTube's "most replayed" graph (`core/src/replay.rs`), in seconds of the original video or, in
 * the editor, of the downloaded file. [step]: seconds per point. Peaks come best first.
 */
class Replay(val step: Double, val mids: DoubleArray, val levels: FloatArray, val start: Double, val end: Double, val peaks: List<ReplayPeak>, internal val json: JSONObject) {
    /** Height of the line at [t], 0..1, straight between the points' middles; null outside the graph. */
    fun levelAt(t: Double): Float? {
        if (mids.isEmpty() || t < start || t > end) return null
        val i = mids.binarySearch(t).let { if (it >= 0) it else -it - 1 }
        if (i == 0) return levels[0]
        if (i == mids.size) return levels.last()
        val f = ((t - mids[i - 1]) / (mids[i] - mids[i - 1])).toFloat()
        return levels[i - 1] + (levels[i] - levels[i - 1]) * f
    }

    /** The line between [from] and [to]: each point's middle, and both ends of what's covered. */
    inline fun line(from: Double, to: Double, vertex: (t: Double, level: Float) -> Unit) {
        val a = maxOf(from, start)
        val b = minOf(to, end)
        if (a >= b) return
        vertex(a, levelAt(a) ?: return)
        for (i in mids.indices) if (mids[i] > a && mids[i] < b) vertex(mids[i], levels[i])
        vertex(b, levelAt(b) ?: return)
    }

    companion object {
        fun of(o: JSONObject): Replay {
            val pts = o.getJSONArray("points").objects()
            val peaks = o.getJSONArray("peaks").objects().map {
                val w = it.getJSONObject("window")
                ReplayPeak(it.getDouble("start"), it.getDouble("end"), Core.Range(w.getDouble("start"), w.getDouble("end")), it)
            }
            return Replay(
                o.getDouble("step"), DoubleArray(pts.size) { (pts[it].getDouble("start") + pts[it].getDouble("end")) / 2 },
                FloatArray(pts.size) { pts[it].getDouble("level").toFloat() },
                pts.first().getDouble("start"), pts.last().getDouble("end"), peaks, o,
            )
        }

        private fun JSONArray.objects() = List(length()) { getJSONObject(it) }
    }
}

object ReplayCore {
    /** [range] null: nothing says where to open, so the loudest part. [replay] is in the file's times. */
    class Opening(val range: Core.Range?, val from: String?, val replay: Replay?)

    /**
     * Where the editor opens: [stored] > [marked] > the link's own time > the best peak. The file is
     * [duration] long and starts at [offset] in the video; [stored] and [marked] are in the file,
     * [graph] and [linkS] in the video. While [editing] a peak is never applied.
     */
    fun open(duration: Double, offset: Double, graph: Replay?, stored: Core.Range?, marked: Core.Range?, linkS: Double?, editing: Boolean): Opening {
        val a = JSONObject().put("duration", duration).put("offset", offset).put("editing", editing)
        graph?.let { a.put("graph", it.json) }
        stored?.let { a.put("stored", json(it)) }
        marked?.let { a.put("marked", json(it)) }
        linkS?.let { a.put("link_s", it) }
        val o = Core.invoke("replay_open", a) as JSONObject
        return Opening(o.optJSONObject("range")?.let(::range), if (o.isNull("from")) null else o.getString("from"), o.optJSONObject("graph")?.let(Replay::of))
    }

    /** A clip of [length] at [peak], in a file of [duration]. */
    fun clipAt(peak: ReplayPeak, length: Double, duration: Double): Core.Range =
        range(Core.invoke("replay_clip", JSONObject().put("peak", peak.json).put("length", length).put("duration", duration)) as JSONObject)

    private fun json(r: Core.Range) = JSONObject().put("start", r.start).put("end", r.end)
    private fun range(o: JSONObject) = Core.Range(o.getDouble("start"), o.getDouble("end"))
}
