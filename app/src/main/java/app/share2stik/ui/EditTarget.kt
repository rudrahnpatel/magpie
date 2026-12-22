package app.share2stik.ui

import app.share2stik.core.Core
import app.share2stik.media.EditSettings

/** The stored sticker an editor session changes; saving puts the result in its place. */
data class EditTarget(
    val packId: String,
    val packName: String,
    val stickerId: String,
    /** The pack's kind. Editing it into the other kind means another pack. */
    val animated: Boolean,
    val title: String?,
    val sourceUrl: String?,
    /** Quick-add copies of this sticker in the pack: they are remade with it. */
    val fillers: Int,
    /** Its pack is in WhatsApp and would drop below 3 stickers without it. */
    val mustStay: Boolean,
    /** The stored source; null = the video is downloaded again and becomes a new one. */
    val sourceId: String?,
    /** How it was made; null = unknown, the editor opens at its defaults. */
    val settings: EditSettings?,
) {
    companion object {
        /** [again]: ignore a stored project and download the link again. */
        fun of(entry: Core.PackEntry, s: Core.Sticker, again: Boolean = false): EditTarget {
            val p = entry.pack
            val fillers = p.stickers.count { it.variantOf == s.id }
            val left = p.stickers.size - 1 - fillers
            val project = s.project.takeIf { !again }
            return EditTarget(
                p.identifier, p.name, s.id, p.animated, s.title, s.sourceUrl, fillers,
                mustStay = p.addedToWhatsApp && left < Core.limits.stickersMin,
                sourceId = project?.source, settings = project?.let { EditSettings.fromJson(it.settings) },
            )
        }
    }
}

/** How a sticker can be edited again. */
enum class EditWay {
    /** Its source and settings are stored. */
    PROJECT,
    /** Only its link is known: download again, start from the defaults. */
    LINK,
    /** Neither. */
    NONE,
}

/** A photo sticker's link is its sound's, not the picture's, so it can't bring the sticker back. */
fun editWay(hasProject: Boolean, sourceUrl: String?, madeAs: String?): EditWay = when {
    hasProject -> EditWay.PROJECT
    !sourceUrl.isNullOrBlank() && madeAs != "photo" -> EditWay.LINK
    else -> EditWay.NONE
}

fun Core.Sticker.editWay(): EditWay = editWay(project != null, sourceUrl, madeAs)

/** Stickers Quick add must make up: the pack has [have], [adding] real ones are coming. */
fun fillersNeeded(have: Int, adding: Int): Int = (3 - have - adding).coerceAtLeast(0)

/** The emoji typed in a field: at most 3, one per symbol, letters and punctuation left out. */
fun parseEmojis(text: String): List<String> {
    val it = java.text.BreakIterator.getCharacterInstance().apply { setText(text) }
    val out = mutableListOf<String>()
    var a = it.first()
    var b = it.next()
    while (b != java.text.BreakIterator.DONE && out.size < 3) {
        val c = text.substring(a, b)
        // One symbol outside ASCII, or a keycap like 1️⃣ (a digit plus combining marks).
        if (c.any { ch -> ch.code > 0x2000 } && c.none { ch -> ch.isWhitespace() || ch == ',' }) out += c
        a = b
        b = it.next()
    }
    return out
}
