# Edit saved stickers, restore a background, save both versions, outline switch

## What

- **Edit** a sticker that already exists: the pencil on its Library tile reopens the editor with its
  clip, crop, fps stop, Animated / Still, Remove background, model and outline as they were. Saving
  puts the result in the old one's place.
- **Restore background** on a cut-out (second button on its tile) and **Remove background** on a
  normal one (in the sheet) are one tap: no editor, a progress screen, and one question first,
  *Replace* or *Keep both*.
- **Save both** (under Remove background): one tap on Make saves the cut-out and the normal version,
  side by side, same clip and sound.
- **Outline** switch for normal stickers. Off by default, then the last choice. Off = the picture runs
  to the sticker's edge; the rounded corners stay.
- Stickers from before this: their video is downloaded again (or picked from the gallery) and their
  clip is **found by its sound**.
- Emoji, and moving to another pack of the same kind, in the sheet (long-press). Settings shows the
  space edit projects take and can clear them.

## How

### An edit project on disk

```
files/stickers/
  packs.json                      sticker.project = { "source": "src_…", "settings": { … } }
  packs/<pack>/s_….webp, .opus    the finished sticker
  sources/<src_…>/
    media.mp4                     video stickers: the clip and up to 5 s on each side, ≤ 720p, ≤ 20 s
    photo_<n>.webp                photo stickers: the imported picture(s), WITH the background
    sound.m4a                     photo stickers with sound: that stretch of the sound
```

`settings` (`EditSettings.kt`): `v`, `kind` (video | photo), `photo` (file name), `has_sound`,
`start_s` / `end_s` / `frame_s` (seconds **in the stored file**), `origin_s` (where that file starts in
the original video, only for showing the original's times), `crop` {aspect, cx, cy, scale, free} as
fractions of the frame, `animated`, `fps`, `remove_bg`, `cut_model`, `outline`.

**Sharing.** Several stickers may name the same `source`: both versions, a carousel batch, a sticker
kept next to its restored version. There is no counter: the packs *are* the references. After every
successful store change `collect_sources` deletes the `src_*` folders no sticker names. A stored
source never changes; an edit keeps its id and only writes new settings, unless the media itself
is new (another photo or sound, a re-download). Quick-add fillers have no project of their own; they
are remade with the sticker they copy (`variant_of`).

The source is always the original picture. The cut-out is made from it, never stored in it, which is
what makes restoring the background possible.

### Store (Rust, `edits.rs`)

```mermaid
flowchart LR
  A[check files, no lock] --> B[transact: lock, load]
  B --> C[bring new files in]
  C --> D[change packs in memory]
  D --> E{write packs.json}
  E -- ok --> F[delete retired files] --> G[collect sources]
  E -- fails --> H[delete what was brought in]
```

`Store::edit` is the same transaction without files of its own, so everything that changes packs
(also pack import with *replace*) releases sources the same way. A restore brings its sources in
under the same lock, before `packs.json` is written, so the sweep can't take them.

`replace_sticker` keeps the position, writes new file names, remakes the fillers and bumps
`image_data_version`. Into another pack (Animated ↔ Still, since a pack is one kind) the sticker
leaves with its fillers; a pack in WhatsApp may not drop below 3.

### Keeping the source (`EditSource.kt`)

Stream copy when it is exact, else a cheap x264 re-encode. A copy starts at the keyframe before the
wanted time and ffmpeg doesn't say where that was, so the first packet's size and CRC (`-f framecrc`)
is looked up on both sides and the difference of its times is the offset. Copied only from mp4 with
h264 / hevc / vp9, ≤ 720p, ≤ 3.5 Mb/s, and when the keyframe keeps the file within 20 s.

Measured on a PC with four real clips: 5 s clip + padding (15 s) = 1.7–3.4 MB copied, 2.4–4.8 MB
re-encoded; 10 s clip (20 s) = 2.2–5.0 MB copied, 3.5–7.4 MB re-encoded.

If the source can't be kept the sticker is still saved, and the saved screen says it can't be edited.

### One-tap background change

`MainViewModel.start(…, auto)` opens the project like an edit, flips only `removeBg`, and calls `save`
without showing the editor. The sticker's own Opus file is used again whenever the clip didn't move,
so the sound is bit-identical (also in a normal edit). If no subject is found, nothing is saved.

### Finding an old sticker's clip (`sound_match.rs`)

The sticker's sound is a slice of the video's. Both are decoded to 8 kHz mono, brought to an even
level (first difference, divided by the local RMS over 0.2 s, because `loudnorm` moved the gain), and
compared at every position by normalised cross-correlation (FFT, overlap-save). It counts only with
score ≥ 0.5 **and** ≥ 0.15 better than any other place: looped music matches at each repeat.

| real files, Opus 32k + loudnorm slices | best score | runner-up |
|---|---|---|
| 20 slices of 1.5–10 s from 5 videos | 0.75–0.99 | 0.02–0.70 |
| sound of another video | 0.02–0.05 | same |

Found within 8 ms on four of the videos. The fifth has a late-starting audio track, so matching decodes with
`first_pts=0`; it is then within 45 ms. A repeated loop scores > 0.9 twice and is refused.

The old **crop** is not lost for most of them: `encode.crop` has been written since stickers could be
cropped, so `OldMake` reads it back. The editor says what was found and what wasn't.

### Outline

`StickerImage.edge()` decides it for every path: the still canvas, and the mask + overlay PNGs both
animated encoders (ffmpeg and Rust) use. It is part of `AnimatedSticker.Job.key` and the asset names, so
previews, raw frames and size models never mix. Checked by decoding real encodes (1:1 and 16:9, both
encoders): off, every pixel along the picture's straight edges is opaque video in every frame; on, white. Cut-outs keep their shape-following outline.
Stickers without a stored value had the border, so they keep it when edited.

## Why

- **Trimmed source, not the whole video**: a few MB per sticker against tens. 5 s each side leaves
  room to move the clip.
- **References instead of a counter**: a counter can drift after a crash; the packs can't disagree
  with themselves.
- **New file names on replace**: WhatsApp caches by name, and the old files survive a failed save.
- **Both versions encoded before either is stored**: a failure of one leaves the other, and the number
  of fillers is known.
- **Robolectric in the unit tests**: the outline is about edge pixels, so the tests draw with real
  Skia. Its first run downloads the Android jar.

## Limits

- Photo stickers have no Remove background, so no one-tap change either.
- In a copied source the picture starts up to a few frames after the sound (B-frames); a player that
  reads edit lists differently could be off by 2–3 frames when re-editing. Not checked on a phone.
- Clip matching reads the first 15 minutes of a video. For a link over 2 minutes the part picker comes
  first, so only the picked part is searched.
- Backups carry edit projects only with **Include videos for editing** on
  ([pack_backup_and_sharing.md](pack_backup_and_sharing.md)); without it, and in shared packs, stickers count as
  made before this feature. A new kind of source file needs a `Role` in `pack_projects.rs`, and a new
  settings version an update of `PackFileLogic.cleanSettings`, or backups leave those projects out.

## Copies can be edited (22 Dec 2026)

A Quick-add copy is only there to reach WhatsApp's 3, so it can now be turned into a sticker of its own (the
usual case: the original keeps its background, the copy loses it). `Store::replace_sticker` drops `variant_of`
and gives it the original's emoji (`on_its_own`); the original and other copies are untouched. The app edits a copy
from its original's title, link, project and record (`EditTarget.of`, `Pack.originalOf`), so older copies
work too. In the copy's sheet, Remove / Restore background runs without the replace-or-keep question.

## Emoji are picked by tapping (22 Dec 2026)

Every sticker used to get only the core's default 🔊, which nobody searches for. `EmojiPick` (`ui/EmojiRow.kt`) is
in the editor, Photo + sound (one choice for a whole batch) and the pencil's sheet; up to 3, and none picked still
stores 🔊. An edit doesn't show it: a stored sticker's emoji change in its sheet without making it again.
Checked on a phone with WhatsApp 2.26.49: its sticker search finds a sticker by its tag, but the suggestion
while typing may not offer it. That choice is WhatsApp's, so the app's text only promises the search.

Many at once: the pack page's "Tag stickers with emoji" (`ui/TagSheet.kt`, `Store::set_emojis_all`: all or none,
one version bump). It opens with the untagged stickers chosen and stays open with what's left, so a pack is tagged in
groups; one emoji on a whole pack would make every search return all of it. There are no keywords: WhatsApp's
sticker API only takes 1-3 emoji for search (its accessibility text is for screen readers).
