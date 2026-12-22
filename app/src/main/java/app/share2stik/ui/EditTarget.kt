package app.share2stik.ui

import app.share2stik.core.Core
import app.share2stik.media.EditSettings
import app.share2stik.media.OldMake
import java.io.File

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
    /** Its background was removed. */
    val cutout: Boolean,
    /** The stored sound: used again as it is while the clip's range stays the same. */
    val sound: File?,
    val durationS: Double,
    /** Kept by a version added next to it (a replaced sticker keeps its own). */
    val emojis: List<String>,
    /** What a sticker without [settings] still tells. */
    val old: OldMake,
    /** A Quick-add copy: saving makes it a sticker of its own, the one it copies stays. */
    val copy: Boolean = false,
) {
    companion object {
        /** [again]: ignore a stored project and download the link again. */
        fun of(entry: Core.PackEntry, s: Core.Sticker, sound: File?, again: Boolean = false): EditTarget {
            val p = entry.pack
            val fillers = p.stickers.count { it.variantOf == s.id }
            val left = p.stickers.size - 1 - fillers
            // A copy is edited from what is known about its original, so it isn't named "(variant 1)".
            val from = p.originalOf(s) ?: s
            val project = from.project.takeIf { !again }
            return EditTarget(
                p.identifier, p.name, s.id, p.animated, from.title, from.sourceUrl, fillers,
                mustStay = p.addedToWhatsApp && left < Core.limits.stickersMin,
                sourceId = project?.source, settings = project?.let { EditSettings.fromJson(it.settings) },
                cutout = from.cutout, sound = sound, durationS = s.durationMs / 1000.0, emojis = from.emojis, old = OldMake.of(from.encode),
                copy = from !== s,
            )
        }
    }
}

/** The sticker [s] is a Quick-add copy of; null when it's a sticker of its own. */
fun Core.Pack.originalOf(s: Core.Sticker): Core.Sticker? = s.variantOf?.let { id -> stickers.firstOrNull { it.id == id } }

/**
 * Restore / Remove background in one tap: the sticker is made again from its stored source with
 * only that changed, without opening the editor.
 */
data class Auto(
    /** What the new version is: cut out, or with its background. */
    val removeBg: Boolean,
    /** Add it next to the old one instead of replacing it. */
    val keepBoth: Boolean,
    val since: Long,
) {
    val title get() = if (removeBg) "Removing the background" else "Restoring the background"
}

/** How a sticker can be edited again. */
enum class EditWay {
    /** Its source and settings are stored. */
    PROJECT,
    /** Only its link is known: download the video again and look the clip up by its sound. */
    LINK,
    /** No link either: the user may still have the video on the phone. */
    PICK,
    /** Made from a photo that wasn't kept. */
    NONE,
}

/** A photo sticker's link is its sound's, not the picture's, so it can't bring the sticker back. */
fun editWay(hasProject: Boolean, sourceUrl: String?, madeAs: String?): EditWay = when {
    hasProject -> EditWay.PROJECT
    madeAs == "photo" -> EditWay.NONE
    !sourceUrl.isNullOrBlank() -> EditWay.LINK
    else -> EditWay.PICK
}

fun Core.Sticker.editWay(): EditWay = editWay(project != null, sourceUrl, madeAs)

/**
 * What the editor says about a sticker reopened without its project. [crop]: the old crop was known;
 * [part]: only a picked part of a long video was searched.
 */
fun oldClipNote(found: Boolean, inVideo: Boolean, crop: Boolean, part: Boolean = false): String = when {
    found && crop -> "Found the old clip by its sound, and put the old crop back."
    found -> "Found the old clip by its sound. The old crop wasn't saved, so set it again."
    else -> (if (inVideo) "The sticker's sound repeats in this video, so the old clip couldn't be told apart: set it again."
        else if (part) "The sticker's sound isn't in the part you picked: set the clip again, or go back and pick another part."
        else "The sticker's sound wasn't found in this video: check it's the right one, and set the clip again.") +
        if (crop) " The old crop is back." else " The old crop wasn't saved either."
}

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
