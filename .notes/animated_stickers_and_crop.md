# Animated stickers, crop and the video-first editor

## What

- Stickers are **animated by default**: the selected clip as a looping animated WebP with the
  same range's sound. "Still" (one frame) stays as a segmented option.
- A **Smooth ↔ Sharp** slider picks the frame rate (25/20/15/12/10 fps, never lower); for that fps
  the app finds the best picture that fits WhatsApp's 500 KB. Default "Auto" (Smooth end): the
  smoothest fps whose fitted quality meets that fps's floor (q50 above 16 fps, q40 above 9). The result shows under the preview
  ("12 fps · detail 384 · q45 · 402 KB ✓") and is stored per sticker (`encode` in packs.json).
  All five stops are encoded in the background, so moving the slider swaps instantly.
- **Crop box** on the video: drag, pinch, corner/edge handles (see
  [crop_handles_publisher_first_frame.md](crop_handles_publisher_first_frame.md)), dimmed outside, shape chips 1:1 · 16:9 · 4:3 · 3:4 ·
  Full. The crop always **fills** the sticker on its long axis (1:1 = 512×512, 16:9 = 512×288);
  only the short axis gets a transparent letterbox. The outline and rounded corners go around
  the picture. Applies to animated and still.
- **Video-first editor**: big video with the crop box, filmstrip timeline with a thin waveform
  under it, "Play clip" loops the selection with sound, then the live sticker preview (the real
  encode, played with `AnimatedImageDrawable`), then pack controls.
- **Pack kinds**: WhatsApp packs are all-animated or all-static. Packs carry `animated`
  (serde default false, so older packs load as static); the pack picker shows only packs of the
  sticker's kind and a new pack takes the sticker's kind; the provider sends
  `animated_sticker_pack = 1` for animated packs. Tray stays a 96×96 PNG of the first frame.
- Quick-add fillers for animated packs: the same clip and sound, made distinct by an invisible
  pixel.

## How (current: proxy + size model + per-stop variants)

The first version re-decoded the original video (often 1080×1920 HEVC) for every probe and
encode, and re-ran a binary search of 4–5 sample encodes plus a full encode on every slider
move: 12–14 s per move, mostly thrown away by the next move. It also shrank the picture to save
bytes (a 256 px picture in the middle of an empty 512 canvas). Both are replaced:

```mermaid
flowchart LR
    D[download + waveform] --> E[editor opens]
    E --> P["Proxy (background, niced)<br/>10 s chunks, 25 fps, short side 512,<br/>H.264 superfast crf18 g5<br/>selection's chunks first, then outwards (≤2 min)"]
    E -- range/crop settles 600 ms --> M["Size model<br/>3 × 0.4 s pieces at 12 fps · detail {512,384,192} × q {75,45,5}<br/>3 ffmpeg runs in parallel"]
    P --> M
    M --> V["Variants: every fps stop,<br/>chosen stop first, then neighbours,<br/>one ffmpeg at a time, niced"]
    V -- slider --> S[swap to finished file / show estimate]
    V -- Save --> K[keep the chosen file, delete the rest]
```

- **Fill the canvas** (`StickerImage.contentSize(ratio, 512)`): 1:1 → 512×512, 16:9 → 512×288,
  4:3 → 512×384, 3:4 → 384×512, centred with a transparent letterbox on the short axis only.
  Bytes are saved by **detail**: crop → scale down to the detail size (lanczos) → scale back up
  to the full content size (bicubic) → encode at full size. Softer frames compress much better.
  Guards: `AnimatedSticker.checkFills` decodes every new sticker's first frame and checks the
  non-transparent box spans the content box (throws otherwise); a unit test pins the content
  sizes; a host Rust test decodes a real phone sticker with `image-webp` and checks the box.
- **Proxy** (`media/Proxy.kt`): 10 s chunks so the part under the selection is ready in a few
  seconds; any clip ≤10 s spans at most two chunks, read through the concat demuxer. Long videos
  (>2 min) only get the chunks the selection touches. ffmpeg runs under `nice -n 10`.
- **Size model** (`AnimatedSticker.Model`): bytes per frame at 9 grid points (detail 512/384/192
  × q 75/45/5), measured once per range + crop on three 0.4 s pieces at 12 fps; other details/qualities are interpolated, and size ≈ bytes/frame × frames ×
  1.05 × correction. Bytes per frame barely depend on fps, so one model serves all five stops.
  After each real encode the model learns `correction = real / predicted`.
- **Picking a rung** for an fps: the first in a picture-first ladder (detail 512/448 at q≥40
  before anything at q<30) predicted ≤ 0.97 × 500 KB (485 KB; was 480 KB; a real file over 500 KB
  still steps down). Below q25 / detail 320 are "soft" rungs (down to
  detail 192, q5) used only when nothing else fits. **It never refuses on a prediction**: if
  nothing is predicted to fit, the softest rung is tried for real; if the real file is over
  500 KB it steps down. A soft picture gets a neutral note ("Soft picture at 25 fps; a lower fps
  is sharper"). Only if even the softest picture can't fit does that stop fail, and Save then
  uses the next lower fps and says so. (An earlier version refused below q25 / detail 320 and
  showed a red "can't fit" for a 5 s 1:1 clip at 25 fps; the user rightly expected it to
  compress instead.)
- **Auto** (Smooth end, the default): the highest fps whose fitted q meets its floor
  (`AnimatedSticker.qFloor`: q≥50 above 16 fps, ≥40 above 9, ≥25 above 6; lolocomotive/stickers'
  rule, since below it fewer frames look better than more blurry ones), else the highest fps
  that isn't soft, else 10 fps. Manual slider stops still never refuse.
- **Variants** (`MainViewModel.scheduleAnim`): after the range/crop settles, encode every stop,
  nearest to the chosen stop first, one ffmpeg at a time. The slider never starts ffmpeg: a
  finished stop shows at once (✓ under the stop), otherwise the model's estimate ("≈ 470 KB
  est.") and the nearest finished variant plays while this one encodes. Save stops the loop,
  uses the chosen file (or encodes it now), and deletes the rest.
- **Two-frame rule**: libwebp merges identical frames, so a still video (cover art, lyric card)
  gave a one-frame "animation" that WhatsApp rejects. A near-invisible corner pixel blinks
  between alpha 5 and 6 on alternate frames (`overlay … enable='mod(n,2)'`), and the Rust
  validator rejects ≤1 frame.
- **Quick-add fillers** are the same clip, sound and settings with a different blink-pixel alpha
  (4, 3 instead of 5): distinct files of the same size at any quality, and no lip-sync drift
  (shifting the picture but copying the sound put them out of sync; lowering q failed for
  stickers already at the softest quality).
- **Auto** tiers: quality floor per fps → not soft → 10 fps (the first tier was q≥40 and
  detail≥384 for every fps until the research into sticker-convert / lolocomotive). Without the middle tier
  the soft rungs made Auto pick 25 fps at detail 192 / q5 for busy clips.
- The proxy runner never throws into the app: a failed chunk is remembered and encodes waiting
  for it fail with a message; Save stops the runner before deleting the job folder.
- libwebp `-compression_level 6` (method 6) was measured: over 3 minutes of CPU for 120 frames and
  not finished, versus ~5 s at 3/4, for ~2 % smaller files. Final encodes use 4, probes 3.
- **No `exact`**: the bundled ffmpeg's `libwebp_anim` exposes only `lossless`, `preset`,
  `cr_threshold`, `cr_size` and `quality` (checked with `-h encoder=libwebp_anim` on the phone),
  so libwebp's `exact` (keep RGB under transparent pixels) can't be set; transparent areas come
  from `pad … color=black@0`, which is already clean. `cr_threshold`/`cr_size` (conditional
  replenishment: reuse unchanged 16 px blocks from the previous frame) is ffmpeg's own
  block-delta knob and hasn't been measured yet.
- Validators (`core/src/validate.rs`): 512×512 canvas, animation flag, ≤500 KB, ≥2 frames, every
  frame ≥8 ms, total ≤10 000 ms, first frame at 0,0 covering 512×512.

## Measurements (phone, bundled ffmpeg, 1080×1920 HEVC 30 fps test video)

CLI runs on the phone (`run-as`, the app's libffmpeg.so), screen on:

| Step | Time |
|---|---|
| proxy of a whole 60 s video (x264 superfast crf18 g5, 512×910, + thumbnails) | 16.7 s (≈ 35 s for 2 min), 29 MB |
| proxy of a 20 s window | 5.9 s |
| decode 8 s of the original HEVC (seek + decode only) | 1.6 s |
| decode 8 s of the proxy | 0.4 s |
| full encode 8 s × 15 fps (120 frames) at 512, compression level 3 / 4 | 4.8 s / 5.0 s |
| same, level 6 | >3 min CPU, killed (saved ~2 % in an earlier 120-frame test) |
| one probe (1.2 s, 18 frames at 512) | 0.8–1.0 s |

In the app (local 120 s video, screen on): share → editor 2.2 s (copy 0.3 s, waveform 1.4 s);
size model (9 grid points, 3 parallel runs) 1.9–2.4 s. With the screen off (doze) the same
waveform took 14 s and one 10 s proxy chunk used 30 s of CPU without finishing, so timings
only mean something with the phone awake.

The first size model sampled one second from the middle of the clip and predicted 444 KB for
a file that came out 858 KB (12 fps, detail 384, q40, ~8 s busy clip): one quiet second is not
the clip. It now samples three 0.4 s pieces spread over the clip at 12 fps. Busy clips are
expensive at full size: this reel needs about 9.5 KB per frame at detail 320 / q25, so an 8 s
clip only fits at low fps or with the soft rungs (detail 256–192, q ≤ 20).

Not measured yet (installs are scheduled by the coordinator): proxy coverage time for the
selection in the app, time until all five stops are ready, slider-swap latency on the device,
and the new three-piece model's accuracy.

## Why

- **Proxy in the background, not during "Preparing"**: building a proxy of a 2 min 1080p HEVC
  video takes ~35 s on the phone; making every share wait for it would cost more than it saves
  for a 5 s sticker. Chunks around the selection are ready in a few seconds.
- **All stops encoded up front** instead of on slider release: the slider is a preview of a
  choice, so swaps must be instant; one ffmpeg at a time, niced, keeps the phone responsive.
- **Detail, not displayed size**: a sticker that is small inside WhatsApp's frame looks broken;
  a slightly soft full-size one doesn't.
- **First-frame marks**: libwebp trims fully transparent borders, so a letterboxed first frame
  became smaller than the canvas (seen on the phone); the corner pixels keep it full-size.
- **Floor at 10 fps** (the user's call).
