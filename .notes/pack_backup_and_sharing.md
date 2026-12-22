# Pack backup and sharing

## What

Sticker packs as files (`.stickerpack`):

- **Share** one pack from the Library through the share sheet; a friend opens it in the app.
- **Back up** all packs from Settings to a file at a place the user picks, and **restore** from it.
  Needed for the move from the debug build to the release build: another signature means an
  uninstall, which deletes the packs.
- **Import** with the button in the Library / Restore in Settings, or by opening or sharing the file
  into the app. Always through a preview screen.

## How

| Part | Where |
|---|---|
| Format, export, checks, commit | `core/src/pack_file.rs`, tests in `pack_file_tests.rs` |
| JSON calls (`pack_file_*`) | `core/PackFileCore.kt` |
| Copying from/to `content://`, progress, cancel | `ui/PackFileViewModel.kt` |
| Preview / restore screen | `ui/PackFileScreen.kt` |
| Buttons, Settings card, dialogs, share sheet | `ui/PackFileButtons.kt` |
| Counting rules and texts (JVM-tested) | `ui/PackFileLogic.kt` |

```mermaid
flowchart LR
    U[content:// file] -->|capped copy| C[cache/jobs/packfile_N/in]
    C --> O[Rust open:<br/>container, manifest, every file]
    O -->|refused| N[message, folder deleted]
    O --> S[staging folder:<br/>checked files, new names]
    S --> P[preview screen]
    P -->|Cancel| D[folder deleted]
    P -->|Import| M[Rust commit under the store lock:<br/>move files in, write packs.json once]
    M -->|any error| R[new files moved back,<br/>store as before]
```

### Format, version 1

A plain zip, every entry *stored*, back to back from byte 0, no extra fields:

```text
manifest.json      always first
p0/tray.png
p0/s0.webp  p0/s0.opus      (no .opus for a soundless sticker)
p0/s1.webp  ...   p1/...
```

```jsonc
{
  "format": "sound-sticker-pack",   // FORMAT_ID, permanent
  "version": 1,
  "kind": "pack",                   // or "backup"
  "created_at": 0, "next_pack_number": 4, "default_publisher": "",   // backup only
  "packs": [{
    "name": "", "publisher": "", "animated": true, "tray": "p0/tray.png",
    "identifier": "pack_…", "publisher_custom": false, "image_data_version": 7, "created_at": 0, // backup only
    "stickers": [{
      "image": "p0/s0.webp", "sound": "p0/s0.opus", "emojis": ["🔊"],
      "title": null, "accessibility_text": null,
      "variant_of": null,           // filler: index of the real sticker in this list
      "source_url": "", "encode": {}, "created_at": 0                  // backup only
    }]
  }]
}
```

- **Renaming the app:** the extension is `FILE_EXT` (Rust; Kotlin asks the core for it). The
  manifest's intent filter can't read a constant, so a unit test fails if the two differ. Names in
  texts come from `R.string.app_name`. `FORMAT_ID` must never change, or old backups stop opening.
- **Later versions** raise `FORMAT_VERSION` and must keep `manifest.json` first and stored, with
  `format` and `version` in it: the version is read before anything else is checked, so an old app
  says "made by a newer version" instead of "damaged".
- **Edit projects** (source segment + settings per sticker) are not in version 1. Their place: a
  `project` object on the sticker, files under `p<N>/projects/`, backup only, an option that is off
  by default and shows the size, and version 2. `MAX_FILE_BYTES` has to grow with them. Until then
  restored stickers can be used but not re-edited.

### What a shared pack leaves out

`source_url`, `encode`, identifiers, dates. Titles stay only for stickers made from a link (the
public video's title); for local videos and voice takes the title is the sender's own file name.
ffmpeg copies the source's metadata into the Opus comment header (for phone recordings that can include
date and place), so `strip_opus_tags` rewrites that Ogg page. The manifest has its own structs, not
`store::Pack`, so a new store field can't slip into a shared file.

### Import rules (every file is hostile)

- Only the container shape above is read: no compression (so no zip bomb: 1 byte in, 1 byte out), no
  zip64, encryption, data descriptors, gaps, overlaps, duplicates, links or unlisted entries, and
  both of the zip's file lists must agree. Entry count and directory size are checked before
  anything is allocated from them.
- Entry names only look up entries; files on disk get names made here.
- Caps: 4 MB manifest, WhatsApp's own limits per file, 611 entries, 237 MB per file. The Kotlin copy
  stops at the same number whatever size the sender claims. Free space is checked first.
- Every image, sound and icon goes through `validate.rs`, plus a real decode of the first frame.
- Strings are cleaned (control and bidi characters, lengths); numbers clamped (a huge
  `image_data_version` would overflow later). Restored identifiers must be plain
  `[A-Za-z0-9_-]`: they become folder names, and `.` would pass the normal pack-string check.
- `added_to_whatsapp` is always false after an import; the library refresh asks WhatsApp.

### Commit

New files get new names, also inside the folder of a pack being replaced. The one `packs.json` rename
switches to them. Before it the store doesn't know them (moved back to staging on failure, so Import can be tried again), after it the old files are
unused (removed). There is no moment with a half-replaced pack. If Android kills the app in the middle,
`packs.json` is still whole, but unused files can stay in the pack folder; nothing sweeps those.

- Shared pack: new identifier, and the friend's publisher name is kept as the pack's own.
- Restore: original identifier. `image_data_version` jumps past both copies and the clock, because
  WhatsApp may still hold a newer version than the backup's.
- Packs already here: skipped unless Replace was chosen; checked again at commit time. The 10-pack
  limit refuses the whole restore before anything moves; the screen lets packs be unticked.
- A pack that is in WhatsApp isn't replaced by a copy with fewer than 3 stickers.

### Android side

- **Sending:** from `cache/shared/` through the FileProvider with a read grant, as
  `application/octet-stream` (a zip type makes some apps append `.zip`).
- **Saving and opening:** Storage Access Framework, no permission. The backup is finished and
  checked in the cache first, then copied out and read back byte for byte. A failed or cancelled
  save deletes the file it started.
- **Receiving:** chat apps give a `content://` link with a generic type and often no name. So the app
  registers for VIEW and SEND of `application/octet-stream`, `application/zip` and
  `application/x-zip-compressed`, plus VIEW of any type when the link ends in `.stickerpack`. It
  therefore appears as "Open sticker pack" for other unknown files and zips too; that is the price of
  appearing at all. `*/*` without the extension was left out as too wide. The content decides
  (first bytes, then the manifest), and a wrong file gets a plain message.
- Only `content://` links are taken from intents: a `file://` one from another app could point into
  the app's own folder.

## Why

- **Own zip reader and writer** (about 200 lines) instead of a crate: the media is compressed already,
  so stored entries cost nothing, and "only what we write is accepted" is far easier to check
  than a general zip library that hides duplicates or allocates from the header.
- **Backup is lenient, sharing is strict.** The store holds packs with 0 to 2 stickers (work in
  progress). Dropping them from a backup, right before an uninstall, would lose work, so the 3 minimum
  applies to shared packs only; such packs stay "not ready" for WhatsApp as before. For the same
  reason a broken sticker is left out of a backup with a warning, on export and on restore.
- **Preview from checked files:** opening unpacks and validates everything first, so the screen never
  decodes something that hasn't passed.
- **Pack structs built from JSON at commit:** store fields added later get their defaults without
  touching this file.

## Checked, and not

Host tests cover zip slip, bombs, truncation, tampering, counts, bad media, rollback, round trips and
random plus mutated bytes. `unzip` opens the files and ffmpeg plays a stripped sound. Not tried on
a phone: the intent filters with real chat apps, the file pickers and the screens.
