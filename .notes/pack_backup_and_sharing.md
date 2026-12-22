# Pack backup and sharing

## What

Sticker packs as files (`.stickerpack`):

- **Share** one pack from the Library through the share sheet; a friend opens it in the app.
- **Back up** all packs from Settings to a file at a place the user picks, and **restore** from it.
  Needed for the move from the debug build to the release build: another signature means an
  uninstall, which deletes the packs. **Include videos for editing** (asked each time, off by
  default, with its size) also takes the edit projects, so restored stickers can be edited again.
- **Import** with the button in the Library / Restore in Settings, or by opening or sharing the file
  into the app. Always through a preview screen.

## How

| Part | Where |
|---|---|
| Format, export, checks, commit | `core/src/pack_file.rs`, tests in `pack_file_tests.rs` |
| Edit projects: files needed, media checks, limits, collecting | `core/src/pack_projects.rs`, tests in `pack_projects_tests.rs`, `core/tests/large_backup.rs` |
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

### Format, versions 1 and 2

A plain zip, every entry *stored*, back to back from byte 0, no extra fields:

```text
manifest.json      always first
p0/tray.png
p0/s0.webp  p0/s0.opus      (no .opus for a soundless sticker)
p0/s1.webp  ...   p1/...
projects/0/media.mp4   projects/1/photo_3.webp   projects/1/sound.m4a      version 2 only
```

```jsonc
{
  "format": "sound-sticker-pack",   // FORMAT_ID, permanent
  "version": 1,                     // 2 when there are "sources"
  "kind": "pack",                   // or "backup"
  "created_at": 0, "next_pack_number": 4, "default_publisher": "",   // backup only
  "packs": [{
    "name": "", "publisher": "", "animated": true, "tray": "p0/tray.png",
    "identifier": "pack_…", "publisher_custom": false, "image_data_version": 7, "created_at": 0, // backup only
    "stickers": [{
      "image": "p0/s0.webp", "sound": "p0/s0.opus", "emojis": ["🔊"],
      "title": null, "accessibility_text": null,
      "variant_of": null,           // filler: index of the real sticker in this list
      "source_url": "", "encode": {}, "created_at": 0,                 // backup only
      "project": { "source": 0, "settings": { } }   // version 2: place in "sources", editor settings
    }]
  }],
  "sources": [{ "files": [{ "as": "media.mp4", "file": "projects/0/media.mp4" }] }]   // version 2
}
```

- **Renaming the app:** the extension is `FILE_EXT` (Rust; Kotlin asks the core for it). The
  manifest's intent filter can't read a constant, so a unit test fails if the two differ. Names in
  texts come from `R.string.app_name`. `FORMAT_ID` must never change, or old backups stop opening.
- **Later versions** raise `FORMAT_VERSION` and must keep `manifest.json` first and stored, with
  `format` and `version` in it: the version is read before anything else is checked, so an old app
  says "made by a newer version" instead of "damaged".
- **Version 2 = a backup with edit projects.** A file gets the lowest version that can hold it, so
  shared packs and plain backups stay version 1 and open everywhere. A build that knows only version 1
  answers a version 2 file with "made by a newer version": left at 1, it would have found entries it
  doesn't know and called the file damaged.
- **Sources are listed for the whole file**, not per pack (the first plan was `p<N>/projects/`):
  stickers in different packs can share one, and it must be in the file once. Of a photo batch only the
  pictures that stickers still use are taken.

### What a shared pack leaves out

Edit projects (the export of a pack has no way to add them, whatever it is asked), `source_url`,
`encode`, identifiers, dates. Titles stay only for stickers made from a link (the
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
- Caps: 4 MB manifest, WhatsApp's own limits per file, 611 entries, 237 MB per file; with edit
  projects 1211 entries and 3 GB more. The Kotlin copy asks the core after the first 4 MB (which hold
  the manifest) whether the file is ours and how big it can be, and stops there whatever size the sender
  claims. Free space is checked first: opening needs twice the file (the copy and what it unpacks to).
- Every image, sound and icon goes through `validate.rs`, plus a real decode of the first frame.
- Strings are cleaned (control and bidi characters, lengths); numbers clamped (a huge
  `image_data_version` would overflow later). Restored identifiers must be plain
  `[A-Za-z0-9_-]`: they become folder names, and `.` would pass the normal pack-string check.
- `added_to_whatsapp` is always false after an import; the library refresh asks WhatsApp.

### Edit projects in a file

- **Files:** only `media.mp4`, `sound.m4a` and `photo_<n>.webp` exist (`Role`); the name on disk is
  made from the parsed role, the folder is a new `src_` id. At most 128 / 4 / 16 MB each. Those are far
  above normal (2 to 7 MB a video), because the video is encoded by quality and has no fixed ceiling.
- **Content:** ffmpeg and the player open these later, so each must be what the app writes. Video and
  sound: an mp4 with `ftyp` first, one whole `moov` and an `mdat`, boxes that fill the file exactly, the
  right kind of track (`media.mp4` may lack the picture: the app accepts such files), at most 60 s and 4096 px. `ftyp` first also means ffmpeg can't take it for a
  playlist that names other files. Photo: a still WebP of at most 4096 px whose size field is right.
  Only headers are read; the content of the streams isn't decoded.
- **Settings:** at most 4 KB of JSON. The core reads only which files they name. The app parses them
  with the editor's own `EditSettings`, clamps the clip to the stored piece's length and writes them again
  (`PackFileLogic.clean`), and hands *those* to the commit. A sticker the app gives no settings for,
  or settings naming other files than the checked ones, is stored without a project. This way there is no
  second copy of the settings type in Rust to drift; a fixture both test suites read guards the rest.
- **Anything wrong costs only that sticker's project**, with a warning in the preview. Media under
  version 1 or in a shared pack is refused as an unlisted file.
- **Streaming:** 256 KB pieces on export, read-back, import and in the Kotlin copies, with cancel and
  progress at each piece. The reader refuses checksums behind the data, so the writer goes back and
  fills in the header. A test sends a 100 MB source through and checks the most memory held (under 8 MB).
- **4 GB:** a plain zip has 32-bit offsets, and FAT32 cards end there too. 3 GB of sources + 237 MB stays
  below (checked at compile time), and the writer fails instead of wrapping. Projects over the 3 GB
  are left out with a warning; the stickers are always in.

### Commit

New files get new names, also inside the folder of a pack being replaced. The one `packs.json` rename
switches to them. Before it the store doesn't know them (moved back to staging on failure, so Import can be tried again), after it the old files are
unused (removed). There is no moment with a half-replaced pack. If Android kills the app in the middle,
`packs.json` is still whole, but unused files can stay in the pack folder; nothing sweeps those.

- Edit sources are moved in inside the same transaction, so under the store's lock. The sweep that
  deletes unreferenced sources runs under it too, after `packs.json` is written: it sees the new ones
  as used, and it removes the ones a replaced pack let go of. On failure they go back to staging.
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
  save deletes the file it started. A backup with videos needs its size free in the app's cache, and
  again at the place where it is saved.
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

- **The choice is a dialog before the file picker**, not a setting: whoever is about to uninstall sees it,
  with the sizes. Off by default because of the size; the text says what is lost without it. The preview
  and Replace say it again when stickers come back without their videos.

## Checked, and not

The mp4 fixtures were made with the PC's ffmpeg and the app's own arguments, not on a phone. Host tests cover zip slip, bombs, truncation, tampering, counts, bad media, rollback, round trips and
random plus mutated bytes. `unzip` opens the files and ffmpeg plays a stripped sound. Not tried on
a phone: the intent filters with real chat apps, the file pickers, the screens, a large
backup on real storage (speed, cancel, full disk), and editing a restored sticker.
