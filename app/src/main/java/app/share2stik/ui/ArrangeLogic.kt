package app.share2stik.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import app.share2stik.core.Core
import app.share2stik.media.BatchPlan.PACK_MAX

/** A pack while stickers are being moved about: their ids in order. Copies aren't listed, they follow their original. */
data class Lane(val pack: String, val stickers: List<String>)

/** Its stickers without the copies that only fill it. */
internal fun Core.Pack.own(): List<Core.Sticker> = stickers.filter { it.variantOf == null }

/** Rearranging several packs of one kind at once: a draft of [Lane]s, stored in one go (Store::arrange in the core). */
internal object Arrange {
    fun lanes(packs: List<Core.PackEntry>): List<Lane> = packs.map { e -> Lane(e.pack.identifier, e.pack.own().map { it.id }) }

    /** Two packs of one kind exist, so there is something to move between. */
    fun possible(packs: List<Core.PackEntry>): Boolean = packs.groupingBy { it.pack.animated }.eachCount().values.any { it > 1 }

    /** [id] taken from where it is and put at [index] of [lane]; an index past the end is the end. */
    fun place(lanes: List<Lane>, id: String, lane: Int, index: Int): List<Lane> = lanes.mapIndexed { i, l ->
        val rest = l.stickers - id
        when {
            i == lane -> l.copy(stickers = rest.toMutableList().apply { add(index.coerceIn(0, rest.size), id) })
            rest.size < l.stickers.size -> l.copy(stickers = rest)
            else -> l
        }
    }

    /** The draft after the packs were read again: what's gone is left out, what's new stands in the pack it is in. */
    fun renew(draft: List<Lane>, packs: List<Core.PackEntry>): List<Lane> {
        val now = lanes(packs)
        val there = now.flatMapTo(HashSet()) { it.stickers }
        val kept = draft.filter { d -> now.any { it.pack == d.pack } }.associate { d -> d.pack to d.stickers.filter { it in there } }
        val placed = kept.values.flatMapTo(HashSet()) { it }
        return now.map { n -> Lane(n.pack, kept[n.pack].orEmpty() + n.stickers.filter { it !in placed }) }
    }

    /** The copies a pack is left with: as they are while it holds the same stickers, else as many as it needs to reach 3. */
    fun copies(l: Lane, packs: List<Core.PackEntry>): Int {
        val was = packs.firstOrNull { it.pack.identifier == l.pack }?.pack ?: return 0
        val own = was.own()
        if (own.mapTo(HashSet()) { it.id } == l.stickers.toSet()) return was.stickers.size - own.size
        val here = packs.sumOf { (p) ->
            // One whose original was deleted stays in its pack.
            p.stickers.count { it.variantOf != null && if (p.originalOf(it) != null) it.variantOf in l.stickers else p.identifier == l.pack }
        }
        return minOf(here, fillersNeeded(l.stickers.size, 0))
    }

    /** Why the draft can't be saved as it is; null when it can. */
    fun problem(draft: List<Lane>, packs: List<Core.PackEntry>): String? {
        val before = lanes(packs)
        for (l in draft) {
            val p = packs.firstOrNull { it.pack.identifier == l.pack }?.pack ?: continue
            val over = l.stickers.size - PACK_MAX
            if (over > 0) return "“${p.name}” has $over too many: WhatsApp allows $PACK_MAX stickers in a pack."
            val missing = fillersNeeded(l.stickers.size, copies(l, packs))
            if (p.addedToWhatsApp && missing > 0 && l !in before) return "“${p.name}” is in WhatsApp and needs at least 3 stickers: put $missing more in it."
        }
        return null
    }

    fun savedNote(draft: List<Lane>, packs: List<Core.PackEntry>): String {
        val before = lanes(packs)
        val there = packs.filter { e -> e.pack.addedToWhatsApp && draft.any { it.pack == e.pack.identifier && it !in before } }
        return when (there.size) {
            0 -> "Saved."
            1 -> "Saved. Tap Update in WhatsApp on “${there[0].pack.name}” to see it there."
            else -> "Saved. Tap Update in WhatsApp on the packs you changed to see it there."
        }
    }

    /**
     * The place in a lane for a sticker held at [p], among the [slots] on the screen (index and box, in
     * order) of [count] stickers. Null = it is [inside] already and between two others, so it stays.
     * [row]: the lane runs to the right instead of down.
     */
    fun slotAt(p: Offset, slots: List<Pair<Int, Rect>>, count: Int, row: Boolean, inside: Boolean): Int? {
        if (slots.isEmpty()) return 0
        slots.firstOrNull { it.second.contains(p) }?.let { return it.first }
        val (i, end) = slots.last()
        if (i == count - 1 && (if (row) p.x >= end.right else p.y >= end.bottom || p.y >= end.top && p.x >= end.right)) return count
        return if (inside) null else slots.minBy { (it.second.center - p).getDistanceSquared() }.first
    }

    /** How hard a finger at [p] pulls a list that reaches from [lo] to [hi]: -1 to 1, 0 away from its ends. */
    fun pull(p: Float, lo: Float, hi: Float, zone: Float): Float {
        val z = minOf(zone, (hi - lo) / 3)
        return when {
            z <= 0f -> 0f
            p < lo + z -> -((lo + z - p) / z).coerceAtMost(1f)
            p > hi - z -> ((p - hi + z) / z).coerceAtMost(1f)
            else -> 0f
        }
    }
}
