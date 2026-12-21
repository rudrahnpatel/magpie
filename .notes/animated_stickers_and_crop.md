# Animated stickers, crop and the video-first editor

## What

- Stickers are **animated by default**: the selected clip as a looping animated WebP with the
  same range's sound. "Still" (one frame) stays as a segmented option.
- A **Smooth ↔ Sharp** slider picks the frame rate (25/20/15/12/10 fps, never lower); for that fps
  the app finds the best picture that fits WhatsApp's 500 KB. Default "Auto" (Smooth end): the
  smoothest fps that still fits at ≥384 px and q40. The result shows under the preview
  ("12 fps · 384 px · q45 · 402 KB") and is stored per sticker (`encode` in packs.json).
- **Crop box** on the video: drag, pinch, dimmed outside, shape chips 1:1 · 16:9 · 4:3 · 3:4 ·
  Full. Non-square crops are letterboxed transparently on the 512 canvas; the outline and
  rounded corners go around the picture. Applies to animated and still.
- **Video-first editor**: big video with the crop box, filmstrip timeline with a thin waveform
  under it, "Play clip" loops the selection with sound, then the live sticker preview (the real
  encode, played with `AnimatedImageDrawable`), then pack controls.
- **Pack kinds**: WhatsApp packs are all-animated or all-static. Packs carry `animated`
  (serde default false, so older packs load as static); the pack picker shows only packs of the
  sticker's kind and a new pack takes the sticker's kind; the provider sends
  `animated_sticker_pack = 1` for animated packs. Tray stays a 96×96 PNG of the first frame.
- Quick-add fillers for animated packs: the same clip shifted ±0.3 s (±0.6 s…), encoded with the
  settings that fit, so every file is distinct.

## How

- `media/AnimatedSticker.kt`. One ffmpeg pass per encode:
  `-ss S -t L+0.2 -i video -i mask.png -i overlay.png -filter_complex
  "[0:v]fps=F,crop=…,scale=CW:CH,format=rgba[v];[1:v]format=gray[m];[v][m]alphamerge,
  pad=512:512:(ow-iw)/2:(oh-ih)/2:color=black@0[p];[p][2:v]overlay[o]"
  -frames:v floor(L×F) -c:v libwebp_anim -lossless 0 -q:v Q -compression_level 3 -loop 0`.
  `mask.png` (grey, CW×CH) rounds the corners; `overlay.png` (512×512) holds the white outline
  and four alpha-6 2×2 marks in the canvas corners.
- **Size search**: the ladder is ordered best-first (q75/60/45 × 512/448/384, then q30 ×
  448/384/320, q18 × 384/320/256, q8 × 320/256). Each probe encodes a 1.2 s sample from the middle
  of the clip and scales its size to the whole clip; a binary search finds the first rung
  predicted ≤470 KB; then one full encode, stepping down a rung if it still exceeds 500 KB.
  Probe results are cached per (video, sample, crop, fps, rung). Every probe and encode is in the
  debug log. Auto fps: one probe at 25 fps/q40/384 px gives KB per frame; the highest stop
  whose frames fit is used.
- The preview re-encodes 400 ms after the last change (range, crop, slider, kind); a newer change
  cancels the running ffmpeg. "Make sticker" reuses the preview file when its key matches.
- `core/src/validate.rs`: `anim_info` walks RIFF chunks (VP8X, ANIM loop count, every ANMF
  offset/size/duration); `check_animated_sticker`: 512×512 canvas, animation flag, ≤500 KB, every
  frame ≥8 ms, total ≤10 000 ms (no slack), first frame at 0,0 covering 512×512.
  `check_sticker(bytes, animated)` is what the store and `pack_status` use.
- Crop: `Crop(aspect, cx, cy, scale)` in the video's displayed (rotated) orientation;
  `norm()` gives the box as fractions (overlay + Bitmap crop), `pixels()` even pixel values for
  ffmpeg. `MediaMetadataRetriever` rotation decides displayed width/height.

## Measurements (phone, bundled ffmpeg)

- Encode speed: 125 frames at 512 px ≈ 6.4 s; a 1.2 s probe ≈ 1–1.2 s.
- A busy reel at 512 px/q60: 25 fps × 5 s = 1.9 MB, 10 fps × 10 s = 1.6 MB. So 500 KB for a
  5 s 1:1 clip of that reel came out at 10 fps · 320 px · q30 (379 KB, 50 frames, 5000 ms = sound
  5000 ms); 16:9 crop of the same clip: 12 fps · 384 px · q45 (402 KB).
- Frame durations from libwebp_anim are pts deltas in ms: 40 at 25 fps, 66/67 at 15 fps; total
  = frames × 1000/fps, so capping frames at floor(L×F) keeps it ≤ L and ≤ 10 s.

## Why

- **First-frame marks**: libwebp trims fully transparent borders from frames. With a letterbox
  or a smaller inner size the first ANMF became e.g. 384×384 at 64,64 (seen on the phone), and
  WhatsApp wants the first frame to show the whole sticker. Near-invisible corner pixels keep the
  first frame at the full canvas; later frames still use small diff rectangles.
- **Sample probes + binary search** instead of stepping the ladder with full encodes: a full
  encode costs 5–7 s, a probe ~1 s; worst case ~5 probes + 1 encode.
- **Floor at 10 fps** (the user's call): lower looks like a slideshow; when 10 fps at the
  smallest rung can't fit, the app says to shorten the clip.
- **Real encode as the preview** rather than a simulated loop: what you see is the file that
  gets saved, including its size.
