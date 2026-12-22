package app.share2stik.ui

import app.share2stik.core.PackFileCore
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
        if (bytes < 1024 * 1024) "${(bytes / 1024).coerceAtLeast(1)} KB" else String.format(Locale.US, "%.1f MB", bytes / 1048576.0)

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
}
