# Long videos: download only the part you want

## What

Every link used to be downloaded whole (≤720p) before the editor opened: a 20-minute YouTube
video for a 5-second sticker. Now:

1. **Resolve first.** yt-dlp resolves the link and writes its info JSON (title, duration,
   thumbnail, formats). The stage reads "Checking video…".
2. **≤ 2 minutes and not live:** downloaded whole, exactly as before.
3. **Longer, live, or duration unknown:** the **section picker** opens:
   - a native stream preview (Media3 ExoPlayer) of a ≤360p muxed progressive format from the
     info JSON, with yt-dlp's `http_headers` for that format, a scrub bar with the time, and the
     marked window drawn under it;
   - **Mark start here** / **Mark end here** at the playhead, or typed `mm:ss` / `h:mm:ss`
     (`1m23s` and plain seconds work too); End defaults to Start + 10 s, the window is 1–60 s;
   - Start is prefilled from the link's own timestamp (YouTube `t=`, `start=`, `#t=1m23s`),
     parsed in the Rust core; "Try again" after a failure reopens it on the last window. With
     neither, YouTube's most replayed part ([youtube_replay_graph.md](youtube_replay_graph.md));
   - if the stream can't play (no muxed HTTP format, 403, expired, nothing after 20 s), the
     thumbnail is shown and the picker says so; the typed times still work;
   - **Download whole video anyway** as a small text button. Live streams get a note and Close.
4. **Section download:** `--download-sections "*START-END"` with 3 s of padding on each side,
   clamped to [0, duration], same format string (≤720p), no `--force-keyframes-at-cuts`. The
   editor opens on the section file with the marked part selected (not the loudest 5 s); its
   times are relative to the section, and the title bar reads "12:03–12:13 of 24:51 · Title".
5. **Debug mode** logs the resolve command and time, the picker's verdict (duration, live,
   formats, chosen preview format), preview errors, and the section command with all its
   output (ffmpeg's lines included) through the job's `JobLog`.

## How

- `core/src/links.rs`: `SharedLink.start_s` (the URL and cache key stay timestamp-free) and
  `parse_timestamp()` (`83`, `83.5`, `1m23s`, `1h2m3s`, `1:23`, `1:02:03`).
- `core/src/section.rs`: the rules: `LONG_VIDEO_S = 120`, `PAD_S = 3`, window 1–60 s (10 s
  default), `plan()` (window → padded download range + where the window starts in the file),
  `probe_file()` (reads the info JSON) and `pick_preview()` (muxed = both codecs named, or no
  codec info but a height as on Instagram; plain `http(s)` only, not HLS/DASH manifests; the
  tallest ≤360p, else the smallest). JNI methods `probe_info`, `plan_section`,
  `parse_timestamp`, `section_limits`. Kotlin wrapper: `core/SectionCore.kt`.
- `media/Sections.kt` runs the flow:
  1. one yt-dlp run with `--match-filter "duration<=120 & !is_live"` and
     `--print-to-file "pre_process:%()j" probe.json` (Instagram uses `duration<=?120`: a missing
     duration passes). A short video downloads in that same run. A long one is skipped by the
     filter ("does not pass filter" on stdout, no media file): `LongVideoException`.
  2. `SectionCore.probe(probe.json)`; no formats (playlist, odd extractor) → whole download.
  3. `ask(probe)` suspends the job until the picker answers (the yt-dlp file lock is **not**
     held meanwhile, so an update can run).
  4. `Downloader.download(..., DlOptions(extra = --download-sections, infoJson = probe.json,
     sectionS = length))`: `--load-info-json` skips the second extraction; if that fails (links
     expired or tied to another IP) it resolves the URL again (android_vr, then default clients).
- `media/Media.kt`: `DlOptions` (extra args, info JSON, probe file, section length),
  `LongVideoException`, `SourceMedia.section`. ffmpeg prints progress on stderr, so
  `YtDlp.run` gained an `onStderr` callback; `time=` lines become "34% · 5.5 of 16.0 s".
- `media/StreamClient.kt`: OkHttp with an IPv4-only `Dns` when *Force IPv4* is on, used by
  the preview (`media3-datasource-okhttp`) and the thumbnail.
- `ui/SectionPicker.kt`: `SectionPickerHost` (a `StateFlow<SectionRequest?>` +
  `CompletableDeferred` answer) and the screen. Hooks elsewhere: `MainViewModel.download()`
  calls `Sections.fetch`, `MainActivity` shows the picker while a request is open, `start()`
  opens the editor on the marked part, `EditorScreen` prefixes the title with the label.

```mermaid
flowchart TD
    A[Shared link<br/>Rust: url + start_s] --> B["yt-dlp run 1<br/>--match-filter 'duration&lt;=120 & !is_live'<br/>--print-to-file pre_process → probe.json"]
    B -->|passes filter| C[Downloaded whole<br/>same run, as before]
    B -->|does not pass filter| D[Rust: probe_info<br/>duration, live, preview format, thumbnail]
    D -->|no formats| W
    D --> E[Section picker<br/>ExoPlayer stream ≤360p muxed<br/>or thumbnail + typed times]
    E -->|Download this part| F["Rust: plan_section<br/>window ± 3 s, clamped"]
    F --> G["yt-dlp run 2<br/>--load-info-json probe.json<br/>--download-sections *A-B"]
    G -->|fails: links expired| G2[same, resolving the URL again]
    E -->|Download whole video anyway| W[yt-dlp --load-info-json<br/>whole video]
    E -->|Close / live stream| X[cancelled]
    C --> H[Editor: loudest 5 s]
    G --> I[Editor on the section file<br/>marked part selected<br/>title 12:03–12:13 of 24:51]
    G2 --> I
    W --> H
```

## Host measurements

Host: Arch Linux, yt-dlp 2026.12.06, ffmpeg n9.1, Cloudflare WARP. Video: Big Buck Bunny
(public, `aqz-KE-bpKQ`, 10:35). Window 4:57–5:13 (a 10 s pick plus 3 s padding each side =
16 s). "Received" is the WARP interface's byte counter (other traffic on the machine is
included, so it's an upper bound); "file" is the saved video.

| Run | Time | Received | File |
|---|---|---|---|
| resolve only (filter rejects it, info JSON written), web clients | 4.7 s | 1.1 MB | info JSON 670 KB |
| resolve only, `android_vr` client | 1.8 s | 0.2 MB | info JSON 526 KB |
| **section**, DASH 720p60 H.264 + AAC (298+258) | **12.2 s** | **7.3 MB** | 5.9 MB, 16.0 s |
| **full**, same formats | **57.8 s** | **197 MB** | 182 MB |
| **section**, format 18 (360p muxed, what `android_vr` usually gives the phone) | **2.1 s** | **2.2 MB** | 0.8 MB, 16.1 s |
| **full**, format 18 | **10.0 s** | **31.7 MB** | 28.7 MB |

So a 16 s section costs ~4 % of the data of the full 720p download (3 % by file size) and ~7 %
of the full 360p one (3 % by file size: ffmpeg reads a little ahead), and the 720p section is
4.7× faster than the full download (the 360p one 4.8×). The gap grows with the
video's length: the section's cost stays fixed.

Notes from the runs:

- **YouTube throttles a DASH section to about real time.** yt-dlp hands sections to ffmpeg, which
  reads each stream in one HTTP request; YouTube serves un-chunked requests at roughly playback
  speed (yt-dlp's own downloader avoids that with 10 MB range chunks). With the host's
  ffmpeg n9.1 and `--downloader-args "ffmpeg_i:-request_size 10485760"` the same section took
  2.6 s, but the **bundled ffmpeg is 7.1.4** (libavformat 61.7) and its http protocol has no
  `request_size` option (not in its strings), so the phone gets the ~1× real-time path for DASH:
  expect about the section's length (16 s for a 10 s pick). Progressive format 18 is not
  throttled (2 s).
- The section file starts at 0 with no A/V offset (`ffprobe`: both streams start 0.000,
  16.0 s). ffmpeg starts at the keyframe before the cut and marks the lead-in as discarded (an
  edit list), so t=0 is the requested start within a frame; the editor trims exactly anyway.
- The bundled ffmpeg is built with GnuTLS, so it can fetch `https` stream URLs itself.
- The host's IPv4 exit (WARP) is bot-blocked by YouTube ("Sign in to confirm you're not a
  bot"), so the host runs used `-6`. `android_vr` format 18 links returned 403 to ffmpeg here
  (no PO token on this IP), so the `android_vr` section/full rows used the web client's format 18
  of the same video; on the phone `android_vr` worked before (see
  [download_ipv6_and_ytdlp_update.md](download_ipv6_and_ytdlp_update.md)).

## Why

- **One yt-dlp run for resolve + short download, not `-J` then download.** On the phone ~7 s
  of every yt-dlp run is Python start-up before the first line. A separate `-J` would add that
  (plus a second extraction) to every short reel, the app's main case. `--match-filter` lets
  the same run decide: short videos download straight away, long ones stop after extraction
  with the info JSON written (`pre_process` prints run before the filter; checked on the host).
  The section run then reuses that JSON with `--load-info-json`, so a long video is also only
  extracted once. Unknown durations go to the picker, except on Instagram (reels are short and
  the picker for a reel without metadata would be a regression).
- **Native ExoPlayer, not a WebView / YouTube iframe.** Embeds are often disabled by the
  uploader, the iframe needs Google's player JS and its consent/ads flow, and it can't play
  Instagram or other sites. The muxed format URL from the info JSON plays in the same player
  the editor uses, looks like the rest of the app, and gives exact positions for "Mark start
  here". The cost is that the URL must be fetched like yt-dlp did: same headers, and the same IP
  family (YouTube signs `ip=` into the URL; on this phone's network IPv6 hangs), hence OkHttp
  with an IPv4-only resolver when *Force IPv4* is on. When it fails, typed times still work.
- **Padding without keyframe cuts.** `--force-keyframes-at-cuts` re-encodes the video around
  both cuts (slow on a phone, and a quality loss); without it ffmpeg copies the streams and the
  cut lands on the keyframe before the start (with an edit list hiding the lead-in). The 3 s of
  padding means a slightly early or late keyframe never eats into the marked window, and
  leaves room to nudge the clip in the editor, which trims exactly when it makes the sticker.
- **60 s window cap.** A sticker clip is ≤10 s; 60 s is plenty of room to look around in the
  editor and keeps a DASH section (≈ real time on the phone) under a minute.
- **Picker as a suspended step of the download job**, not a new `Editor` state: the job's
  coroutine waits on a `CompletableDeferred`, so Close/back cancel it like any download, the
  retry path stays the same, and `Editor`'s exhaustive `when`s didn't change.
- **A section file is just the source video for the proxy.** After the merge with the animated
  sticker pipeline, `Proxy` is built from `SourceMedia.video` whatever it is: the padded section
  (≤ ~70 s) is short, so it gets a full proxy, and the editor's clip opens at
  `section.start − section.dlStart` inside it. Progress callbacks keep main's `jobSeq` guard so a
  late yt-dlp/ffmpeg line never brings "Downloading…" back after Back.

## Not checked on a device

- The whole flow on the phone (built and unit-tested only; no adb in this session).
- The bundled ffmpeg 7.1.4 doing the section download on the phone (GnuTLS is there; YouTube
  DASH should run ~1× real time as above).
- **IPv4 for the section download:** yt-dlp doesn't pass `-4` to ffmpeg. ffmpeg tries addresses
  in parallel (happy eyeballs), so a dead IPv6 route should lose to IPv4, but if the phone's IPv6
  *connects* and the URL is signed for its IPv4 address, YouTube answers 403. Then the
  `--load-info-json` run fails, the app resolves again and retries, and if it still fails, the
  error screen's "Try again" reopens the picker where "Download whole video anyway" (yt-dlp's
  own downloader, which honours `-4`) remains.
- The preview over OkHttp with `android_vr`'s headers on the phone, and Instagram long videos.
- Whether the section file's t=0 lines up the same in ExoPlayer, MediaMetadataRetriever (frame
  grabs) and the bundled ffmpeg (PCM/Opus/animated encode), given the negative-pts lead-in.
- Reading a failed section download in the debug log: a TLS/certificate error → the bundled
  ffmpeg's https; `HTTP error 403` → IP-family mismatch or `android_vr` links; "no output for
  90 s" → the IPv6 route. A failure says "Couldn't download just this part…" and points to
  "Download whole video anyway".
