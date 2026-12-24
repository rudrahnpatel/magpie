package app.share2stik.core

import org.json.JSONArray
import org.json.JSONObject

/** The Rust core (core/ crate). One JNI entry point: method name + JSON args -> JSON envelope. */
object NativeCore {
    init {
        // Loaded here (not in Application) because the ContentProvider can run first.
        System.loadLibrary("share2stik_core")
    }

    @JvmStatic
    external fun call(method: String, argsJson: String): String
}

class CoreException(message: String) : Exception(message)

/** Typed helpers over [NativeCore.call]. Every call is quick; store calls touch disk. */
object Core {
    internal fun invoke(method: String, args: JSONObject = JSONObject()): Any? {
        val out = JSONObject(NativeCore.call(method, args.toString()))
        if (!out.optBoolean("ok")) throw CoreException(out.optString("error", "unknown error"))
        return if (out.isNull("data")) null else out.get("data")
    }

    private fun obj(method: String, args: JSONObject = JSONObject()) = invoke(method, args) as JSONObject

    data class Limits(val maxClipS: Double, val minClipS: Double, val defaultClipS: Double, val stickersMin: Int)

    val limits: Limits by lazy {
        val o = obj("limits")
        Limits(o.getDouble("max_clip_s"), o.getDouble("min_clip_s"), o.getDouble("default_clip_s"), o.getInt("stickers_min"))
    }

    /** [startS]: the link's own timestamp (YouTube `t=`), where the section picker opens. */
    data class Link(val url: String, val platform: String, val key: String, val startS: Double? = null)

    fun extractLink(text: String): Link? {
        val o = invoke("extract_link", JSONObject().put("text", text)) as? JSONObject ?: return null
        val start = if (o.isNull("start_s")) null else o.optDouble("start_s").takeIf { !it.isNaN() }
        return Link(o.getString("url"), o.getString("platform"), o.getString("key"), start)
    }

    data class Range(val start: Double, val end: Double) {
        val length get() = end - start
    }

    enum class Handle { START, END, MOVE }

    fun adjustClip(start: Double, end: Double, duration: Double, handle: Handle): Range {
        val o = obj(
            "adjust_clip",
            JSONObject().put("start", start).put("end", end).put("duration", duration)
                .put("handle", handle.name.lowercase())
        )
        return Range(o.getDouble("start"), o.getDouble("end"))
    }

    fun defaultClip(duration: Double, peaks: FloatArray?): Range {
        val args = JSONObject().put("duration", duration)
        if (peaks != null) args.put("peaks", JSONArray().apply { peaks.forEach { put(it.toDouble()) } })
        val o = obj("default_clip", args)
        return Range(o.getDouble("start"), o.getDouble("end"))
    }

    data class Waveform(val peaks: FloatArray, val durationS: Double)

    fun waveform(pcmPath: String, sampleRate: Int, buckets: Int): Waveform {
        val o = obj("waveform", JSONObject().put("path", pcmPath).put("sample_rate", sampleRate).put("buckets", buckets))
        val a = o.getJSONArray("peaks")
        return Waveform(FloatArray(a.length()) { a.getDouble(it).toFloat() }, o.getDouble("duration_s"))
    }

    /** Throws [CoreException] with a readable reason when the sound breaks WhatsApp's rules. */
    fun checkSound(path: String): JSONObject =
        obj("check_sound", JSONObject().put("path", path).put("max_ms", (limits.maxClipS * 1000).toLong()))

    // ---- Pack store ----

    data class Sticker(
        val id: String,
        val imageFile: String,
        val soundFile: String?,
        val emojis: List<String>,
        val accessibilityText: String?,
        val title: String?,
        val variantOf: String?,
        val durationMs: Long,
        val sourceUrl: String?,
        /** How its picture was made ("kind", "crop", "fps", "cutout" …); null on the oldest stickers. */
        val encode: JSONObject?,
        /** What reopens it in the editor; null = made before edit projects, or they were cleared. */
        val project: Project?,
    ) {
        /** "animated", "still" or "photo"; null when unknown. */
        val madeAs: String? get() = encode?.optStringOrNull("kind")
        /** Its background was removed. */
        val cutout: Boolean get() = encode?.optBoolean("cutout") == true
    }

    /** An edit project: the stored source folder's id and the editor settings (EditSettings). */
    data class Project(val source: String, val settings: JSONObject)

    data class Pack(
        val identifier: String,
        val name: String,
        /** What WhatsApp shows under the name (the store resolves the default). */
        val publisher: String,
        /** True when this pack has its own publisher; false = follows Settings (or the pack name). */
        val publisherCustom: Boolean,
        val trayImageFile: String?,
        val imageDataVersion: Long,
        val addedToWhatsApp: Boolean,
        val animated: Boolean,
        val stickers: List<Sticker>,
    )

    /** [free]: how many more real stickers fit (fillers give way to them). */
    data class Status(val count: Int, val variants: Int, val ready: Boolean, val needsMore: Int, val free: Int, val issues: List<String>)

    data class PackEntry(val pack: Pack, val status: Status)

    private fun parseSticker(o: JSONObject): Sticker {
        val e = o.getJSONArray("emojis")
        return Sticker(
            id = o.getString("id"),
            imageFile = o.getString("image_file"),
            soundFile = o.optStringOrNull("sound_file"),
            emojis = List(e.length()) { e.getString(it) },
            accessibilityText = o.optStringOrNull("accessibility_text"),
            title = o.optStringOrNull("title"),
            variantOf = o.optStringOrNull("variant_of"),
            durationMs = o.optLong("duration_ms"),
            sourceUrl = o.optStringOrNull("source_url"),
            encode = o.optJSONObject("encode"),
            project = o.optJSONObject("project")?.let { Project(it.getString("source"), it.optJSONObject("settings") ?: JSONObject()) },
        )
    }

    fun parsePack(o: JSONObject): Pack {
        val s = o.getJSONArray("stickers")
        return Pack(
            identifier = o.getString("identifier"),
            name = o.getString("name"),
            publisher = o.getString("publisher"),
            publisherCustom = o.optBoolean("publisher_custom"),
            trayImageFile = o.optStringOrNull("tray_image_file"),
            imageDataVersion = o.getLong("image_data_version"),
            addedToWhatsApp = o.optBoolean("added_to_whatsapp"),
            animated = o.optBoolean("animated"),
            stickers = List(s.length()) { parseSticker(s.getJSONObject(it)) },
        )
    }

    private fun parseStatus(o: JSONObject): Status {
        val i = o.getJSONArray("issues")
        return Status(
            count = o.getInt("sticker_count"),
            variants = o.getInt("variant_count"),
            ready = o.getBoolean("ready"),
            needsMore = o.getInt("needs_more"),
            free = o.getInt("free"),
            issues = List(i.length()) { i.getString(it) },
        )
    }

    private fun root(root: String) = JSONObject().put("root", root)

    /** Packs only, no file checks: cheap enough for every WhatsApp provider query. */
    fun readPacks(root: String): List<Pack> {
        val a = obj("read_packs", root(root)).getJSONArray("packs")
        return List(a.length()) { parsePack(a.getJSONObject(it)) }
    }

    fun listPacks(root: String): List<PackEntry> {
        val a = obj("list_packs", root(root)).getJSONArray("packs")
        return List(a.length()) {
            val e = a.getJSONObject(it)
            PackEntry(parsePack(e.getJSONObject("pack")), parseStatus(e.getJSONObject("status")))
        }
    }

    fun createPack(root: String, name: String?, animated: Boolean): Pack =
        parsePack(obj("create_pack", root(root).put("name", name ?: JSONObject.NULL).put("animated", animated)))

    /** Throws [CoreException] when the WebP breaks WhatsApp's rules for that kind; returns its info. */
    /** Native animated WebP from a raw RGBA frames file (see core/src/anim_webp.rs); `{result, check}`. Slow: call off the main thread. */
    fun encodeAnimWebp(args: JSONObject): JSONObject = obj("encode_anim_webp", args)

    /** Stops the native encode started with [token] at its next group (it then fails with "cancelled"). */
    fun cancelAnimWebp(token: Long) { invoke("cancel_anim_webp", JSONObject().put("token", token)) }

    fun checkSticker(path: String, animated: Boolean): JSONObject =
        obj("check_sticker", JSONObject().put("path", path).put("animated", animated))

    fun renamePack(root: String, pack: String, name: String): Pack =
        parsePack(obj("rename_pack", root(root).put("pack", pack).put("name", name)))

    /** This pack's own publisher; blank = follow the Settings name again. */
    fun setPackPublisher(root: String, pack: String, publisher: String): Pack =
        parsePack(obj("set_pack_publisher", root(root).put("pack", pack).put("publisher", publisher)))

    /** Settings publisher for every pack without its own; blank = each pack's name. Returns the stored value. */
    fun setDefaultPublisher(root: String, publisher: String): String =
        invoke("set_default_publisher", root(root).put("publisher", publisher)) as String

    fun defaultPublisher(root: String): String = invoke("default_publisher", root(root)) as String

    fun deletePack(root: String, pack: String) {
        invoke("delete_pack", root(root).put("pack", pack))
    }

    fun setAdded(root: String, pack: String, added: Boolean) {
        invoke("set_added", root(root).put("pack", pack).put("added", added))
    }

    data class NewSticker(
        val imagePath: String,
        val soundPath: String,
        val trayPath: String?,
        val title: String?,
        val sourceUrl: String?,
        val variantImagePaths: List<String>,
        val emojis: List<String> = emptyList(),
        val encode: JSONObject? = null,
        val project: NewProject? = null,
        /** Put it right after this sticker instead of at the end of the pack. */
        val after: String? = null,
    )

    /** The new sticker's edit project: [sourceDir] is moved into the store, or [sourceId] is one already there. */
    data class NewProject(val settings: JSONObject, val sourceDir: String? = null, val sourceId: String? = null)

    /** [sourceId]: the stored source, for the next sticker saved together with this one. */
    data class AddResult(
        val pack: Pack, val stickerId: String, val variantsAdded: Int, val variantsRemoved: Int, val warnings: List<String>, val sourceId: String? = null,
    )

    private fun stickerJson(s: NewSticker): JSONObject = JSONObject()
            .put("image_path", s.imagePath)
            .put("sound_path", s.soundPath)
            .put("tray_path", s.trayPath ?: JSONObject.NULL)
            .put("title", s.title ?: JSONObject.NULL)
            .put("source_url", s.sourceUrl ?: JSONObject.NULL)
            .put("emojis", JSONArray(s.emojis))
            .put("variant_image_paths", JSONArray(s.variantImagePaths))
            .put("max_sound_ms", (limits.maxClipS * 1000).toLong())
            .put("encode", s.encode ?: JSONObject.NULL)
            .put("after", s.after ?: JSONObject.NULL)
            .put("project", s.project?.let { p ->
                JSONObject().put("settings", p.settings).put("source_dir", p.sourceDir ?: JSONObject.NULL).put("source_id", p.sourceId ?: JSONObject.NULL)
            } ?: JSONObject.NULL)

    fun addSticker(root: String, pack: String, s: NewSticker): AddResult =
        parseAdd(obj("add_sticker", root(root).put("pack", pack).put("sticker", stickerJson(s))))

    /**
     * Puts an edited sticker in the old one's place (same position, new files, fillers remade from
     * the variant images), or moves it to [target] when its kind changed. All or nothing.
     */
    fun replaceSticker(root: String, pack: String, sticker: String, target: String, s: NewSticker): AddResult =
        parseAdd(obj("replace_sticker", root(root).put("pack", pack).put("sticker", sticker).put("target", target).put("sticker_data", stickerJson(s))))

    fun moveSticker(root: String, pack: String, sticker: String, target: String) {
        invoke("move_sticker", root(root).put("pack", pack).put("sticker", sticker).put("target", target))
    }

    /** A pack's new content: every sticker it ends up with except copies, in order. [trayPath]: its new icon, when the first one changed. */
    data class Arranged(val pack: String, val stickers: List<String>, val trayPath: String?)

    /** Stores a new order of stickers across several packs of one kind, all of it or nothing. */
    fun arrangePacks(root: String, packs: List<Arranged>) {
        val a = JSONArray()
        packs.forEach { a.put(JSONObject().put("pack", it.pack).put("stickers", JSONArray(it.stickers)).put("tray_path", it.trayPath ?: JSONObject.NULL)) }
        invoke("arrange_packs", root(root).put("packs", a))
    }

    fun setEmojis(root: String, pack: String, stickers: List<String>, emojis: List<String>) {
        invoke("set_emojis", root(root).put("pack", pack).put("stickers", JSONArray(stickers)).put("emojis", JSONArray(emojis)))
    }

    /** The folder of a stored source, or null when it's gone. */
    fun sourceDir(root: String, source: String): String? = invoke("source_dir", root(root).put("source", source)) as? String

    data class ProjectsUsage(val bytes: Long, val stickers: Int)

    fun projectsUsage(root: String): ProjectsUsage =
        obj("projects_usage", root(root)).let { ProjectsUsage(it.getLong("bytes"), it.getInt("stickers")) }

    /** Makes every sticker non-editable and deletes the stored sources; returns the bytes freed. */
    fun clearProjects(root: String): Long = (invoke("clear_projects", root(root)) as Number).toLong()

    /** Where a sticker's sound sits in a video; trust [startS] only when [confident]. */
    data class SoundMatch(val startS: Double, val score: Double, val runnerUp: Double, val confident: Boolean)

    /** Both files are mono s16le PCM at [rate]. Null = nothing to compare (silent, too short). */
    fun matchSound(full: String, clip: String, rate: Int): SoundMatch? =
        (invoke("match_sound", JSONObject().put("full", full).put("clip", clip).put("sample_rate", rate)) as? JSONObject)
            ?.let { SoundMatch(it.getDouble("start_s"), it.getDouble("score"), it.getDouble("runner_up"), it.getBoolean("confident")) }

    private fun parseAdd(o: JSONObject): AddResult {
        val w = o.getJSONArray("warnings")
        return AddResult(
            parsePack(o.getJSONObject("pack")), o.getString("sticker_id"),
            o.getInt("variants_added"), o.getInt("variants_removed"), List(w.length()) { w.getString(it) }, o.optStringOrNull("source_id"),
        )
    }

    fun deleteSticker(root: String, pack: String, sticker: String): Pack =
        parsePack(obj("delete_sticker", root(root).put("pack", pack).put("sticker", sticker)))

    fun status(root: String, pack: String): Status = parseStatus(obj("pack_status", root(root).put("pack", pack)))

    /** Absolute path of a pack asset, or null if the file doesn't belong to the pack. */
    fun assetPath(root: String, pack: String, file: String): String? =
        invoke("asset_path", root(root).put("pack", pack).put("file", file)) as? String
}

private fun JSONObject.optStringOrNull(key: String): String? = if (isNull(key)) null else optString(key)
