package app.share2stik.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Sticker pack files from the Rust core (`core/src/pack_file.rs`): share, back up, restore. */
object PackFileCore {
    enum class FailKind { NOT_OURS, NEWER, DAMAGED, CANCELLED, IO }

    /** The core refused the file or couldn't finish; [message] is ready to show. */
    class Refused(val kind: FailKind, message: String) : Exception(message)

    data class Info(val ext: String, val maxBytes: Long)

    /** The file extension and the size no valid file can exceed; both are defined in Rust only. */
    val info: Info by lazy {
        val o = Core.invoke("pack_file_info") as JSONObject
        Info(o.getString("ext"), o.getLong("max_bytes"))
    }

    data class Exported(val bytes: Long, val packs: Int, val stickers: Int, val warnings: List<String>)

    data class Sticker(val image: File, val sound: File?, val title: String?, val filler: Boolean)

    data class Pack(
        val index: Int,
        val name: String,
        val publisher: String,
        val animated: Boolean,
        val bytes: Long,
        /** Restoring: this pack is in the app already. */
        val exists: Boolean,
        val stickers: List<Sticker>,
    )

    /** A checked and unpacked file, not imported yet. */
    data class Opened(
        val isBackup: Boolean,
        val bytes: Long,
        val createdAt: Long?,
        val packs: List<Pack>,
        val warnings: List<String>,
        val packsHere: Int,
        val maxPacks: Int,
    )

    data class Committed(val added: Int, val replaced: Int, val skipped: Int)

    /** A refused file is a normal answer from the core: `{"fail": {kind, message}}`. */
    private fun call(method: String, args: JSONObject): JSONObject {
        val o = Core.invoke(method, args) as JSONObject
        val f = o.optJSONObject("fail") ?: return o
        val kind = FailKind.entries.firstOrNull { it.name.equals(f.optString("kind"), ignoreCase = true) } ?: FailKind.IO
        throw Refused(kind, f.optString("message"))
    }

    private fun args(root: String, token: Long = 0) = JSONObject().put("root", root).put("token", token)
    private fun JSONArray.strings() = List(length()) { getString(it) }

    private fun exported(o: JSONObject) =
        Exported(o.getLong("bytes"), o.getInt("packs"), o.getInt("stickers"), o.getJSONArray("warnings").strings())

    fun exportPack(root: String, pack: String, out: File, token: Long): Exported =
        exported(call("pack_file_export", args(root, token).put("pack", pack).put("out", out.absolutePath)))

    fun backup(root: String, out: File, token: Long): Exported =
        exported(call("pack_file_backup", args(root, token).put("out", out.absolutePath)))

    /** Checks [file] and unpacks it into [staging] (must not exist yet). Imports nothing. */
    fun open(root: String, file: File, staging: File, token: Long): Opened {
        val o = call("pack_file_open", args(root, token).put("path", file.absolutePath).put("staging", staging.absolutePath))
        val p = o.getJSONArray("packs")
        return Opened(
            isBackup = o.getString("kind") == "backup",
            bytes = o.getLong("bytes"),
            createdAt = if (o.isNull("created_at")) null else o.getLong("created_at"),
            packs = List(p.length()) { pack(p.getJSONObject(it)) },
            warnings = o.getJSONArray("warnings").strings(),
            packsHere = o.getInt("packs_here"),
            maxPacks = o.getInt("max_packs"),
        )
    }

    private fun pack(o: JSONObject): Pack {
        val s = o.getJSONArray("stickers")
        return Pack(
            o.getInt("index"), o.getString("name"), o.getString("publisher"), o.getBoolean("animated"),
            o.getLong("bytes"), o.getBoolean("exists"),
            List(s.length()) {
                val x = s.getJSONObject(it)
                Sticker(
                    File(x.getString("image")),
                    if (x.isNull("sound")) null else File(x.getString("sound")),
                    if (x.isNull("title")) null else x.getString("title"),
                    x.getBoolean("filler"),
                )
            },
        )
    }

    /** Puts the chosen packs into the store, all or nothing. Throws [CoreException] with the reason. */
    fun commit(root: String, staging: File, select: Collection<Int>, replace: Boolean): Committed {
        val o = call(
            "pack_file_commit",
            args(root).put("staging", staging.absolutePath).put("select", JSONArray(select)).put("replace", replace),
        )
        return Committed(o.getInt("added"), o.getInt("replaced"), o.getInt("skipped"))
    }

    /** 0..1, or null while the total isn't known. */
    fun progress(token: Long): Float? {
        val o = Core.invoke("pack_file_progress", JSONObject().put("token", token)) as JSONObject
        val total = o.getLong("total")
        return if (total <= 0) null else (o.getLong("done").toFloat() / total).coerceIn(0f, 1f)
    }

    fun cancel(token: Long) { Core.invoke("pack_file_cancel", JSONObject().put("token", token)) }
}
