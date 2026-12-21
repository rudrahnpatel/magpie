# Instagram photo posts (single picture and carousel)

## What

A shared Instagram link whose post has **no video** (a meme picture, a photo carousel, often with a
song attached in the app) no longer ends in "Couldn't get the video". It opens **Photo + sound**:

- **one picture**: the picture is pre-loaded in the normal Photo + sound flow (a sound is needed). If
  yt-dlp named the post's song it is looked up on YouTube and pre-filled; otherwise a note says
  "This post has no video. Pick a sound: Link / File / Record";
- **a carousel**: a grid of every picture with a checkbox, "Select all / none", "N selected". Tap a
  picture to open the crop box (ratio chips; default is the centre 1:1), then one **"Make N stickers"**.
  Default is **no sound** (plain still stickers, `sticker_sound_file_name` empty). The switch "Add the
  post's song to all" (or "Add a sound to all") shows the usual Link / File / Record panel and puts one
  chosen clip on every sticker.

## What yt-dlp exposes (host run, yt-dlp 2026.12.06, `-4` and `-6` both fine)

Post `https://www.instagram.com/p/Dfv4-SDKXyd/` (also through its `/share/HBHQ53rBk/` link):

- plain run: `ERROR: [Instagram] Dfv4-SDKXyd: There is no video in this post`, exit 1;
- `--ignore-no-formats-error --skip-download` (+ `-J`, or `--print-to-file '%()j' file`): exit 0, an info JSON
  with `"_type": "video"`, `"formats": []`, `"title": "Video by <account>"`, `channel`, `uploader`,
  `like_count`, `comment_count`, `thumbnail` and **`thumbnails`**: 14 entries `{url, id}` (no width/height),
  all the same picture: Instagram's `stp=` token carries the size (`s150x150`, `s240x240`, `s320x320`,
  `s480x480`, `s640x640`, `s720x720`, `s750x750`, `s1080x1080`, and the last, with no size token, is the
  original; yt-dlp reverses Instagram's list so the largest comes last, and `thumbnail` is that one). The
  original was a 2048x2048 progressive JPEG, 201 KB, fetched with a plain GET from `scontent-*.cdninstagram.com`
  (200, `image/jpeg`, no cookies, no Referer needed);
- **no music anywhere**: no `track`, `artist`, `description` or audio URL in the info JSON. The extractor
  (`yt_dlp/extractor/instagram.py`, `_extract_product`) reads no music field at all, and the logged-out
  web payload that `--dump-pages` shows has `"seo_original_audio": null` and no music object. The caption
  does appear in the page but yt-dlp doesn't export it either. So **logged out, the song of a photo post
  can't be known**; case (c) ("pick a sound") is what happens in practice;
- a carousel is `"_type": "playlist"` with `entries`, one per slide, each with `formats` (video slides) or an
  empty list and its own `thumbnails` (photo slides) (`_extract_product` in the same extractor). I had no
  public photo carousel to run, so `core/tests/fixtures/instagram_carousel_post.json` is built to that shape;
  the single-post fixture `instagram_photo_post.json` is the real JSON with account names and signed URL
  parts replaced.

## How

```mermaid
flowchart TD
    L[Shared link] --> D[Downloader: yt-dlp download]
    D -- exit 0 --> E[Video editor, as before]
    D -- "no video in this post" --> X[PhotoPostException]
    X --> MV[MainViewModel: closes the editor, sends the URL on a channel]
    MV --> PV[PhotoSoundViewModel.openPost]
    PV --> I["yt-dlp --ignore-no-formats-error --skip-download --print-to-file → info JSON"]
    I --> R[Rust photo_post::parse: slides, best image URL, song query]
    R --> N{pictures}
    N -- one --> S[download, open Photo + sound, song lookup or note]
    N -- many --> G[download each, grid + crops + optional sound]
    G --> B[saveBatch: one sticker at a time into packs of 30]
```

- `media/Media.kt`: `DownloadException` is `open`; a failed download whose stderr says "no video in this post"
  (or, for Instagram links, "No video formats found" / "Requested format is not available") throws
  `PhotoPostException` (`InstagramPhoto.isNoVideoError`). The first run is not slowed: the second yt-dlp run
  happens only for these posts (about one extra Python start and extraction, a few seconds).
- `media/InstagramPhoto.kt`: `fetchInfo` (arguments only, `YtDlp.fileLock`, network flags incl. `-4`),
  `parse` (calls the core), `downloadImage` (OkHttp with the IPv4 rule, **no redirects**, https and Instagram
  CDN hosts only, 20 MB cap checked on `Content-Length` and while streaming, type sniffed from the first bytes:
  jpg, png, webp), `BatchPlan` (pack splitting and names).
- `core/src/photo_post.rs`: info JSON → slides (`image_url`, `video`), `author`, `track`/`artist`/`song_query` if
  a future yt-dlp gives them. Best image = largest claimed area (explicit width/height, else the `sNNNxNNN`
  token, else no token = original). URLs outside `https://*.cdninstagram.com|fbcdn.net|instagram.com` (no
  userinfo, no port) are dropped. More than 20 slides is refused.
- `core/src/store.rs`: `add_sticker` takes an empty `sound_path` = a sticker without sound (no `.opus`, no
  duration, soundless Quick-add fillers).
- `ui/PhotoSoundViewModel.kt`: `openPost`, `toggleSlide`, `selectAllSlides`, `editSlide`/`doneEditing` (per-slide
  crop kept in `PostUi.crops`), `setWithSound`, `soundFromSearch` (`ytsearch1:<query>`, audio only `-f ba/b`,
  `--match-filter duration<=900 & !is_live`, `--no-write-playlist-metafiles` so the found video's title, not the
  query, is shown), `saveBatch`. The Link field also accepts a plain song name (search). `ui/PhotoSoundScreen.kt`:
  `BatchGrid`, `BatchSound`, `PostNote`. `MainActivity`: collects `MainViewModel.photoPosts`; Back from a crop box
  returns to the grid.
- **Batch save**: sequential, one sticker at a time (decode, compose, WebP ≤100 KB, core validators), progress
  "Making sticker 4 of 7…"; the sound (if any) is encoded once and copied per sticker; the first sticker of each
  new pack supplies the tray. Packs: the chosen pack until 30, then "name 2", "name 3" … (a new pack is named
  after the post's author, e.g. "rewindcartoon"); a snackbar says when it spilled. A batch of 3+ turns Quick add
  off; 1 or 2 selected still use it. A failure keeps the stickers already saved and says "Saved k of n".
- **Video slides in a carousel are skipped** with a note ("N video slides skipped"): a pack is all-still or
  all-animated, and routing slides one by one into the video editor would make the batch screen a second home
  for the editor. (A mixed carousel that yt-dlp can download as video doesn't reach this flow at all.)

## Why

- Re-run on failure instead of always passing `--ignore-no-formats-error`: videos keep exactly today's single
  run and error handling; the photo path costs time only for the posts that need it.
- No custom Instagram scraping and no login: the info JSON from yt-dlp is the only source, and the music is
  honestly "unknown" rather than guessed from the caption.
- The song lookup, the soundless sticker and the batch code are in place for when a yt-dlp release exposes
  `track`/`artist` (the parser reads them; tested on synthetic JSON only) and for people who type a song name.
- Parsing in the Rust core, like the section picker's info JSON: unit-testable on the host with real fixtures
  (org.json is stubbed in JVM tests).
- Not tested on a device: see the report that came with this change (download, grid, crops, batch, spill).
