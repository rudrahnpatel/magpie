package app.share2stik.ui

import app.share2stik.core.PackFileCore
import app.share2stik.media.EditSettings
import java.io.InputStream
import java.util.Locale

/** The plain rules behind the pack file screens (unit-tested on the JVM). */
object PackFileLogic {
    data class Plan(val add: Int, val replace: Int, val keep: Int, val over: Int) {
        val changes get() = add + replace
        val allowed get() = changes > 0 && over == 0
    }

    /** What importing [selected] would do; [Plan.over] = packs above WhatsApp's limit. */
    fun plan(o: PackFileCore.Opened, selected: Set<Int>, replace: Boolean): Plan {
        val (old, new) = o.packs.filter { it.index in selected }.partition { it.exists }
        return Plan(
            add = new.size,
            replace = if (replace) old.size else 0,
            keep = if (replace) 0 else old.size,
            over = if (new.isEmpty()) 0 else (o.packsHere + new.size - o.maxPacks).coerceAtLeast(0),
        )
    }

    fun count(n: Int, one: String) = "$n $one${if (n == 1) "" else "s"}"

    fun size(bytes: Long): String =
        when {
            bytes < 1L shl 20 -> "${(bytes / 1024).coerceAtLeast(1)} KB"
            bytes < 1L shl 30 -> String.format(Locale.US, "%.1f MB", bytes / 1048576.0)
            else -> String.format(Locale.US, "%.1f GB", bytes / 1073741824.0)
        }

    fun fileName(name: String, ext: String): String =
        name.replace(Regex("[^A-Za-z0-9 _-]"), "").trim().take(40).trim().ifEmpty { "Stickers" } + "." + ext

    /** Shared content that isn't a link, photo or video: maybe a pack file. The content decides. */
    fun maybePackFile(mime: String?): Boolean =
        listOf("image/", "video/", "text/").none { mime.orEmpty().startsWith(it, ignoreCase = true) }

    fun startsLikeZip(head: ByteArray): Boolean = head.contentEquals(byteArrayOf(0x50, 0x4B, 3, 4))

    fun doneMessage(o: PackFileCore.Opened, r: PackFileCore.Committed): String {
        if (!o.isBackup) return "“${o.packs.first().name}” imported. Tap Add to WhatsApp to send it there."
        val parts = listOfNotNull(
            r.added.takeIf { it > 0 }?.let { "${count(it, "pack")} restored" },
            r.replaced.takeIf { it > 0 }?.let { "$it replaced" },
            r.skipped.takeIf { it > 0 }?.let { "$it kept as is" },
        )
        return parts.joinToString(", ") + "."
    }

    // ---------- Edit projects ----------

    /**
     * The settings of an edit project from a file, read with the type the editor uses and written
     * again by it, so nothing else from the file is stored. Null = not something the editor writes.
     */
    fun cleanSettings(p: PackFileCore.Project): PackFileCore.Project? {
        if (p.settings.optInt("v") != 1) return null
        val s = EditSettings.fromJson(p.settings)
        val max = p.seconds ?: 0.0
        val start = s.start.coerceAtMost(max)
        val end = s.end.coerceIn(start, max.coerceAtLeast(start))
        // A clip outside the stored piece: these settings belong to something else.
        if (s.hasSound && end - start < MIN_CLIP_S) return null
        val clean = s.copy(start = start, end = end, frame = s.frame.coerceIn(start, end), fps = s.fps.coerceIn(1, 60), origin = s.origin.coerceAtMost(MAX_ORIGIN_S))
        return p.copy(settings = clean.toJson())
    }

    /** [o] with every edit project cleaned; one that can't be costs its sticker only the editing. */
    fun clean(o: PackFileCore.Opened): PackFileCore.Opened {
        val warnings = o.warnings.toMutableList()
        val packs = o.packs.map { p ->
            p.copy(stickers = p.stickers.mapIndexed { i, s ->
                val project = s.project?.let(::cleanSettings)
                if (s.project != null && project == null && !s.filler) {
                    warnings += "${p.name}: ${s.title?.let { "“$it”" } ?: "sticker ${i + 1}"} can't be edited after the restore (its settings can't be read)"
                }
                s.copy(project = project)
            })
        }
        return o.copy(packs = packs, warnings = warnings)
    }

    private const val NO_VIDEO = "To edit one later, the app has to download its video again or ask you for it; photo stickers can't be edited any more."

    /** Under "Include videos for editing": what it adds, and what it can't. */
    fun videosChoice(s: PackFileCore.BackupSizes): String {
        val adds = if (s.editable > 0) "Adds ${size(s.projectsBytes)} for ${count(s.editable, "sticker")}." else null
        val not = if (s.leftOut > 0) "${count(s.leftOut, "sticker")} can't be included: the stored video or photo is missing, damaged or too big." else null
        return listOfNotNull(adds, not).joinToString(" ").ifEmpty { "No sticker has one stored." }
    }

    /** The saved notice's word on editing; null when no sticker has a project. */
    fun backupEditNote(r: PackFileCore.Exported): String? = when {
        r.editable == 0 && r.notEditable == 0 -> null
        r.notEditable == 0 -> "The videos for editing are in it: ${count(r.editable, "sticker")} can be edited after a restore."
        r.editable == 0 -> "The videos for editing are not in it: after a restore, ${count(r.notEditable, "sticker")} can't be fully edited."
        else -> "${count(r.editable, "sticker")} can be edited after a restore, ${r.notEditable} can't be fully edited."
    }

    /** The restore preview's word on editing; null when every sticker comes with its project. */
    fun restoreEditNote(o: PackFileCore.Opened): String? {
        val without = o.packs.sumOf { it.notEditable }
        val with = o.packs.sumOf { it.editable }
        return when {
            without == 0 -> null
            with == 0 -> "This backup has no videos for editing, so restored stickers can't be fully edited. $NO_VIDEO"
            else -> "${count(without, "sticker")} of ${with + without} came without a video for editing and can't be fully edited. $NO_VIDEO"
        }
    }

    /** What Replace costs: stickers that can be edited now and couldn't be afterwards. Null = nothing. */
    fun replaceEditNote(o: PackFileCore.Opened, selected: Set<Int>): String? {
        val lost = o.packs.filter { it.exists && it.index in selected && it.notEditable > 0 }.sumOf { (it.editableHere - it.editable).coerceAtLeast(0) }
        return if (lost == 0) null
        else "${count(lost, "sticker")} you can edit now can't be fully edited afterwards: the backup doesn't have ${if (lost == 1) "its video" else "their videos"}."
    }

    /** Bytes a file that says it has [size] needs free: the copy taken in, and what it unpacks to. */
    fun spaceToOpen(size: Long): Long = size.coerceIn(0, 1L shl 40) * 2

    /** Compares piece by piece ([onBytes] gets the running total), and stops when the thread is interrupted. */
    fun sameBytes(a: InputStream, b: InputStream, onBytes: (Long) -> Unit = {}): Boolean {
        val x = ByteArray(256 * 1024)
        val y = ByteArray(x.size)
        var total = 0L
        while (true) {
            if (Thread.interrupted()) throw InterruptedException()
            val n = fill(a, x)
            if (n != fill(b, y)) return false
            // Beyond n both hold the piece before, which was the same.
            if (!x.contentEquals(y)) return false
            total += n
            onBytes(total)
            if (n < x.size) return true
        }
    }

    /** Fills [buf] as far as the stream goes; a single read may bring less. */
    private fun fill(i: InputStream, buf: ByteArray): Int {
        var n = 0
        while (n < buf.size) {
            val r = i.read(buf, n, buf.size - n)
            if (r < 0) break
            n += r
        }
        return n
    }

    private const val MIN_CLIP_S = 0.1
    private const val MAX_ORIGIN_S = 7 * 24 * 3600.0
}
