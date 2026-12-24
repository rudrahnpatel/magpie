# Arranging packs

## What

*Move stickers between packs* on the home screen: choose two or more packs of one kind, then hold and drag stickers within
and between them. Two packs are two columns that scroll down; three or more are rows that scroll to the right,
under each other. The **+** at the top brings in another pack of the same kind, or makes a new one; it comes last and what was
dragged so far stays. **Save** stores everything at once.

## How

- `core/src/edits.rs` `Store::arrange` (`arrange_packs` over JNI): takes each chosen pack with the ids of all its real
  stickers in the new order. Together they must be exactly the stickers those packs hold now, else nothing changes.
  Stickers that change pack get their files copied under new names; the old files go once packs.json is written.
  A pack that stays as it is keeps its `image_data_version`.
- `ArrangeLogic.kt`: the draft (`Lane` = pack id + sticker ids) and everything about it that needs no screen: placing,
  what stops saving, which slot a finger is over, how hard an edge pulls. Tested in `ArrangeLogicTest`.
- `ArrangeScreen.kt`: the sheet that chooses packs, the screen, and `Arranger` (draft + drag).

## Why

- **A draft with Save**, not a change per drop: two full packs can swap stickers (one holds 31 for a moment; Save waits
  until every pack fits), and WhatsApp sees one new version of a pack instead of one per drop.
- **The whole area follows the finger**, not the tile: a tile dragged to another list is a new composable there, and the
  gesture of the old one would end. After the hold, moves are consumed in the *Initial* pass, before the lists can scroll.
- **`requestScrollToItem` on every move:** a lazy list keeps its first visible key in place, so a sticker dropped in front
  of it would land out of sight.
- **Copies aren't shown.** They follow their original, only as far as its new pack needs them to reach 3; one whose original was
  deleted stays in its pack.
- **The icon** is made again when a pack's first sticker changes; a new pack without one starts with the icon of the
  pack its first sticker came from.
- **A pack made with the +** is a real, empty pack at once, so it is shown and saved like the others; leaving without saving
  deletes it again (only while it is still empty).
- TalkBack: every sticker has *Move earlier*, *Move later* and *Move to "pack"* actions, since dragging needs sight.
