# share2stik architecture

## What

An Android app that turns a shared Instagram reel / YouTube video (or a local video) into a
WhatsApp **sound sticker**: download at ≤720p, pick a clip of up to 10 s on a waveform, pick the
frame for the sticker image, save it into a sticker pack and send the pack to WhatsApp. A single
clip can also be shared as plain audio right away, and "Quick add" makes a 1-sticker pack
addable at once (see below).

## How

Two layers:

- **Rust core** (`core/`, crate `share2stik_core`, cdylib + rlib). Built by cargo-ndk from the
  Gradle task `buildRustCore` (runs before `preBuild`) into `app/src/main/jniLibs/<abi>/`.
  One JNI function, `NativeCore.call(method, argsJson) -> {"ok":..,"data"|"error":..}`, so new
  features never change JNI signatures. Modules:
  - `links.rs`: finds the video link in shared text, canonicalises YouTube (watch/youtu.be/
    shorts/live/embed, music/m. hosts) and Instagram (reel/reels/p/tv, with or without a
    username segment), strips tracking params (`si`, `igsh`, `utm_*`, `feature`, `pp`).
  - `clip.rs`: the only place the clip rules live: `MAX_CLIP_S = 10.0`, `MIN_CLIP_S = 0.3`,
    `DEFAULT_CLIP_S = 5.0`; `adjust()` per dragged handle (start / end / move) and
    `loudest_start()` to open the selector on the loudest 5 s.
  - `waveform.rs`: peaks from raw mono s16le PCM that ffmpeg writes at 8 kHz.
  - `validate.rs`: ports of the official sample's `StickerPackValidator.java` checks (Ogg Opus:
    `OggS` + `OpusHead`, mono, ≤256 KB, duration = last granule − pre-skip at 48 kHz; WebP
    512×512 static ≤100 KB via VP8/VP8L/VP8X headers; tray PNG 24–512 px ≤50 KB; pack strings
    `[\w-.,'\s]`, no `..`, ≤128 chars; 1–3 emoji).
  - `store.rs`: `packs.json` + `packs/<id>/` files; atomic writes under a process-wide mutex;
    bumps `image_data_version` on every change; `asset_path()` only returns files that belong to
    the pack (what the ContentProvider serves).
- **Kotlin + Compose shell** (`app/`):
  - `ui/MainActivity` is the share target (`ACTION_SEND` text/plain and video/*), plus the
    launcher. `MainViewModel` runs the pipeline; `EditorScreen`, `ClipSelector`, `LibraryScreen`.
  - `media/Tools.kt`: youtubedl-android (`library` + `ffmpeg` 0.18.1) init, yt-dlp update, and
    running the bundled ffmpeg binary directly (`nativeLibraryDir/libffmpeg.so` with
    `LD_LIBRARY_PATH` pointing at the unpacked libs, as the library itself does for yt-dlp).
  - `media/YtDlp.kt` runs yt-dlp directly (live stdout/stderr, `-4`, watchdog, updates);
    `media/JobLog.kt` is the per-job debug log; `media/AnimatedSticker.kt` the animated encode.
  - `media/Media.kt`: yt-dlp download (`-f "bv*[height<=720]+ba/b[height<=720]/b"`,
    `-S res:720,vcodec:h264,acodec:m4a`, `--no-playlist`, info JSON for the title), local copy,
    PCM extract and the Opus encode
    (`-ss S -i V -t L -vn -ac 1 -b:a 32k -af loudnorm,aresample=48000:async=1:first_pts=0 -c:a libopus -f ogg`).
  - `media/StickerImage.kt`: frame grab (MediaMetadataRetriever), centre square crop, rounded
    corners, 8 px white outline, WebP quality loop to ≤100 KB, 96×96 PNG tray.
  - `wa/StickerContentProvider.kt`: the sample provider's URIs and columns (incl.
    `sticker_sound_file_name`), reading the store on every call and matching
    `stickers_asset/*/*` generically. `wa/WhatsApp.kt`: add intent, whitelist check, audio share.
    On every library refresh (and on resume) the whitelist check decides "Add" vs "Update in
    WhatsApp", so a pack removed inside WhatsApp flips back to "Add".
  - Instagram `/share/reel/<token>` and `/share/r/<token>` links are passed through as is: the
    token is a redirect id, not a shortcode, and yt-dlp follows it.
  - The store caps packs at 10 (WhatsApp shows at most 10 per app) and stickers at 30.

```mermaid
flowchart LR
    A[Instagram / YouTube<br/>share sheet] -->|ACTION_SEND text| B[MainActivity]
    A2[Gallery / picker] -->|video uri| B
    B --> C[Rust: extract_link<br/>canonical URL]
    C --> D[yt-dlp ≤720p<br/>cache/jobs/…]
    A2 --> D2[copy to cache]
    D --> E[ffmpeg → 8 kHz PCM]
    D2 --> E
    E --> F[Rust: waveform peaks<br/>+ loudest 5 s default]
    F --> G[Clip selector<br/>Rust adjust_clip ≤10 s]
    G --> H[ffmpeg → mono Opus 32k<br/>Rust check_opus]
    G --> I[frame → 512 WebP + tray PNG]
    H --> J[Rust store: add_sticker<br/>validate, move files,<br/>bump image_data_version]
    I --> J
    J --> K[StickerContentProvider]
    K -->|ENABLE_STICKER_PACK intent| L[WhatsApp]
    H -->|Share as audio| L
```

### Quick add (single sticker → addable pack)

WhatsApp only accepts packs of 3–30 stickers. When the chosen pack would have fewer than 3,
"Quick add" (on by default) fills the gap with **variants** of the new sticker: same sound (copied
to its own file name), image from a neighbouring frame (±0.5 s, then ±1 s…, deduplicated by
bytes) so every file is distinct, emoji `🔁` added and accessibility text "Variant n of …".
They are stored with `variant_of = <real sticker id>`.

Later real stickers replace variants: after each real add, if the pack has more than 3 stickers
and still holds a variant, one variant is deleted (so the count never drops below 3). Each change
bumps `image_data_version`. The UI marks variants as "filler" and shows the hint
"In WhatsApp, long-press the sticker → Add to favourites."

## Why

- **Not pure Rust.** yt-dlp is Python; the share target, ContentProvider and the add-pack intent
  are JVM APIs. Rust holds the rules and data that are easy to get subtly wrong (clip limits,
  WhatsApp file checks, pack invariants) and is unit-tested on the host with `cargo test`,
  including real ffmpeg-made Opus/WebP/PNG fixtures.
- **youtubedl-android kept** (user's call: keep what's needed rather than strip for size). It
  brings Python + yt-dlp + ffmpeg; ffmpeg is reused for PCM and Opus, which was checked to be
  built with `--enable-libopus`, `--enable-libwebp` and the `loudnorm` filter.
- **Size tweak:** only `arm64-v8a` is built and packaged by default (`share2stik.abis` Gradle
  property adds `x86_64` for emulators), since the youtubedl AARs ship 4 ABIs of ~35 MB each.
- **10 s limit.** WhatsApp allows 10 s for third-party sticker sounds; the 5 s limit the user hit
  is WhatsApp's own in-app sticker maker. Default selection is still 5 s.
- **Animated and static packs**: animated stickers came later (see
  [animated_stickers_and_crop.md](animated_stickers_and_crop.md)); packs carry a kind because
  WhatsApp never mixes them. Downloads and the debug log: see
  [download_ipv6_and_ytdlp_update.md](download_ipv6_and_ytdlp_update.md).
- **Images in Kotlin** (Canvas + `Bitmap.compress(WEBP)`) rather than an ffmpeg filtergraph or a
  Rust image stack: Android has a native WebP encoder and rounded clipping is trivial there.
- **Waveform via ffmpeg PCM** rather than symphonia: YouTube audio is often Opus/WebM, which
  symphonia does not decode.
- **Generic asset matching in the provider**: the sample registers each file in a UriMatcher at
  `onCreate`, which breaks when packs change at runtime.
- **JSON over one JNI call**: tiny, stable JNI surface; the cost is negligible at UI rates.
