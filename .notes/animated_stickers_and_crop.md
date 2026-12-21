# Animated stickers, crop and the video-first editor

## What

- Stickers are **animated by default**: the selected clip as a looping animated WebP with the
  same range's sound. "Still" (one frame) stays as a segmented option.
- A **Smooth ↔ Sharp** slider picks the frame rate (25/20/15/12/10 fps, never lower); for that fps
  the app finds the best picture that fits WhatsApp's 500 KB. Default "Auto" (Smooth end): the
  smoothest fps that still fits at detail ≥384 and q40. The result shows under the preview
  ("12 fps · detail 384 · q45 · 402 KB ✓") and is stored per sticker (`encode` in packs.json).
  All five stops are encoded in the background, so moving the slider swaps instantly.
- **Crop box** on the video: drag, pinch, dimmed outside, shape chips 1:1 · 16:9 · 4:3 · 3:4 ·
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
- Quick-add fillers for animated packs: the same clip and sound at slightly lower quality, so
  every file is distinct.

## How (current: proxy + size model + per-stop variants)

The first version re-decoded the original video (often 1080×1920 HEVC) for every probe and
encode, and re-ran a binary search of 4–5 sample encodes plus a full encode on every slider
move: 12–14 s per move, mostly thrown away by the next move. It also shrank the picture to save
bytes (a 256 px picture in the middle of an empty 512 canvas). Both are replaced:

```mermaid
flowchart LR
    D[download + waveform] --> E[editor opens]
    E --> P["Proxy (background, niced)<br/>10 s chunks, 25 fps, short side 512,<br/>H.264 superfast crf18 g5<br/>selection's chunks first, then outwards (≤2 min)"]
    E -- range/crop settles 600 ms --> M["Size model<br/>1 s sample · detail {512,384,320} × q {75,45,25}<br/>3 ffmpeg runs in parallel"]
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
- **Size model** (`AnimatedSticker.Model`): bytes per frame at 9 grid points, measured once per
  range + crop; other details/qualities are interpolated, and size ≈ bytes/frame × frames ×
  1.05 × correction. Bytes per frame barely depend on fps, so one model serves all five stops.
  After each real encode the model learns `correction = real / predicted`.
- **Picking a rung** for an fps: the first in a picture-first ladder (detail 512/448 at q≥40
  before anything at q<30; never below q25 or detail 320) predicted ≤480 KB. If the real file
  is still over 500 KB: step down, at most twice. If nothing fits: "shorten the clip or pick a
  lower fps", and the hint "lower fps or a shorter clip = sharper" whenever q<30.
- **Auto** (Smooth end, the default): the highest fps whose rung has q≥40 and detail≥384, else
  the highest fps that fits at all.
- **Variants** (`MainViewModel.scheduleAnim`): after the range/crop settles, encode every stop,
  nearest to the chosen stop first, one ffmpeg at a time. The slider never starts ffmpeg: a
  finished stop shows at once (✓ under the stop), otherwise the model's estimate ("≈ 470 KB
  est.") and the nearest finished variant plays while this one encodes. Save stops the loop,
  uses the chosen file (or encodes it now), and deletes the rest.
- **Two-frame rule**: libwebp merges identical frames, so a still video (cover art, lyric card)
  gave a one-frame "animation" that WhatsApp rejects. A near-invisible corner pixel blinks
  between alpha 5 and 6 on alternate frames (`overlay … enable='mod(n,2)'`), and the Rust
  validator rejects ≤1 frame.
- **Quick-add fillers** are the same clip and sound, re-encoded 3 and 6 q-steps lower: distinct
  files, and no lip-sync drift (shifting the picture but copying the sound put them out of sync).
- libwebp `-compression_level 6` (method 6) was measured: over 3 minutes of CPU for 120 frames and
  not finished, versus ~5 s at 3/4, for ~2 % smaller files. Final encodes use 4, probes 3.
- Validators (`core/src/validate.rs`): 512×512 canvas, animation flag, ≤500 KB, ≥2 frames, every
  frame ≥8 ms, total ≤10 000 ms, first frame at 0,0 covering 512×512.

MEASUREMENTS_PLACEHOLDER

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
