# Remove background (v1.1)

## What

An optional **Remove background** switch in the editor's sticker card, for both sticker kinds:

- **Animated** (the headline): every frame of the clip has its subject cut out, the subject
  fills the transparent 512×512 canvas, and an 8 px white outline follows its shape on every
  frame. It still goes through the ≤500 KB fps/quality/size ladder. There are two models:
  **Person · fast** (default) and **Any subject**.
- **Still**: the chosen frame is cut out with the Any-subject model and gets the same outline,
  ≤100 KB WebP.

If the model is missing, no subject is found, or the cut-out fails, the sticker keeps its
background and the switch row says why. A blank sticker is never saved.

## How

### Segment once, encode many times (`media/MaskCache.kt`)

The expensive step is the ML model, so it runs **once per video frame**, never once per encode:

- Frames sit on a fixed grid of `BASE_FPS = 15` from the start of the video. Frame k is at
  k/15 s, and its mask is `masks_<model>/m_%06d.pgm` (8-bit grey, long side 640) in the job
  folder.
- Masks are made from the **uncropped** frame, so changing the crop never segments again. The
  mask is cropped and scaled together with the picture at encode time.
- `ensure(video, size, work, model, start, length, …)` segments only the frames of
  [clip − 2, clip + 2] that aren't cached yet:
  1. Contiguous missing runs are decoded once by ffmpeg (`-ss k0/15`, `fps=15`, scaled, JPEG).
  2. Each frame goes through the model.
  3. The mask is written as PGM, and the frame's subject box is kept in memory.
- Progress is `(done, total)`, shown as "Cutting out frame 34 of 80…". The work can be
  cancelled between frames, and finished frames stay cached. Moving the clip range only adds
  the new frames.
- Models:
  - **Person · fast**: `com.google.mlkit:segmentation-selfie` in `STREAM_MODE`. It is bundled
    in the APK, its built-in model input is 256×256, and STREAM_MODE smooths the mask across
    consecutive frames.
  - **Any subject**: `play-services-mlkit-subject-segmentation` (the Play services model, via
    `BackgroundRemover.confidence`). It processes one image at a time and needs the model
    download. That download is bounded to 20 s, so a stalled download cannot hold the preview
    or the Make button.

### Encode (`media/CutoutEncode.kt`, an `AnimatedSticker.PictureEncoder`)

After the merge with the proxy/size-model pipeline, the cut-out is a `Cutout(masks, region)`
that implements `AnimatedSticker.PictureEncoder` and is set as `Job.picture`. Everything else
is main's: the size model probes *through* it (so it measures cut-out bytes), the per-stop
variants, the never-refuse ladder and Save. `Job.key` includes the picture's key (model +
region), so a different cut-out gets its own size model.

- The video is read through `Proxy.input()` (25 fps, short side 512) and cropped in
  `proxy.width × height` pixels; the masks still come from the **source** file (`MaskCache`
  decodes it once per run of missing frames at long side 640, below the proxy's resolution for
  both models, and its k/15 grid and normalised boxes don't depend on which file is read).
- Content and outline are always full size; `Rung.detail` only softens the picture (scale down,
  back up), as in the plain encoder. The old branch sized the subject *from* the rung, so a
  low rung physically shrank the sticker.
- Both inputs start at t = 0 (`fps=…:start_time=0` on the picture). Without it a seek landing
  just past a frame boundary put the picture one slot late and frame 0 was the white ring
  alone (see [crop_handles_publisher_first_frame.md](crop_handles_publisher_first_frame.md)).
- The region is fixed per clip (held in the `Cutout`); probes on shorter pieces only change
  `-start_number`.
- The blink pixel (alpha 5 − variant on odd frames) is in the cut-out graph too: a still
  subject gives ≥2 distinct frames, and Quick-add fillers (variant 1..3) are distinct files.
- If the cut-out graph fails in ffmpeg (not for size), `MainViewModel.cutoutOrPlain` re-runs
  with the plain job and the switch row says "Cut-out encode failed".

- **Region**: the union of the per-frame subject boxes over the whole clip, intersected with
  the user's crop. Using one box for the clip keeps the subject from jumping between frames.
  Each frame's box ignores specks (`MaskOps.robustBounds`: 4-connected components under 0.5 %
  of the mask are dropped), so one stray confident pixel can't inflate it. No padding.
- **Fit (fills the canvas)**: `MaskOps.layout` scales the box up until it touches the canvas on
  its long axis, leaving only outline + 2 px (10 px at 512) on uncut sides. A side where the
  subject reaches the crop's edge (within 1.5 %; `MaskOps.cutSides`), like a bust cut flat at
  the bottom, gets no room and sits flush on that canvas edge, so the outline (drawn on the 512
  canvas) runs off the canvas there instead of tracing the cut. Same rule for still cut-outs.
  Before this, the box was padded 4 % and fitted inside 12+ px on every side, and in WhatsApp
  a cut-out bust looked clearly smaller than the old full-square stickers. sticker-convert's
  WhatsApp preset uses 0 % padding for the same reason (WhatsApp shows the whole 512 canvas in
  a fixed bubble, so every transparent pixel of margin shrinks the sticker); 16 px is Signal's
  rule, not WhatsApp's.
- **Filter graph**, all in the bundled ffmpeg. Every filter used here was checked to be present
  in its `libavfilter`, and the PGM decoder in its `libavcodec`:

```mermaid
flowchart LR
    V[video -ss start] --> F[fps=F, crop region, scale cw×ch, rgba]
    M[m_%06d.pgm @15 fps<br/>-start_number round start×15] --> R[framerate=F blend<br/>crop region, scale cw×ch<br/>lut soft threshold]
    R --> A[alphamerge with video<br/>pad 512 transparent]
    F --> A
    R --> D[pad 512<br/>dilation ×o, 3×3 and plus alternating]
    D --> W[white with ring as alpha]
    W --> O[ring under subject<br/>+ corner marks]
    A --> O
    O --> E[libwebp_anim, ladder ≤500 KB]
```

- The **outline** is `o = side/64` px (8 at 512). It alternates 3×3 and plus-shaped
  `dilation` passes, which gives an octagon close to a round brush, the same width on every
  frame. The still path keeps the exact distance transform in `MaskOps`.
- **Anti-flicker**: Person uses STREAM_MODE smoothing, and every model gets the `framerate`
  blend between 15 fps masks.
- A `tmix 1-2-1` was tried and dropped. It stamps the averaged mask with an end frame's time.
  In a host test where the picture moved with the mask, that left a background fringe about 5×
  bigger (avg 562 vs 102 sampled fringe pixels per frame). Start-number alignment was also
  checked: frame round(start×15) is clearly best (±1 frame gives about 6× more fringe).

### Wiring (small hooks)

- `Editor.Ready`: `removeBg`, `cutoutNote`, `cutModel`, `cutProgress`.
- `MainViewModel.animJobFor()` runs `MaskCache.ensure` and the region, and returns the plain job
  with a note on "no subject" or any failure. `cutoutOrPlain()` retries without the cut-out if
  the cut-out encode fails in ffmpeg (but not on TooBig). Quick-add fillers are main's: the same
  clip with a different blink-pixel alpha (passed to the picture encoder as `variant`).
- `animKey` includes the cut-out, so the live preview re-encodes when the switch or the model
  changes. A crop change re-encodes from the cached masks with no new segmentation.
- `ui/RemoveBgRow.kt` holds the switch, the model chips (animated only), and the
  progress/status line. `EditorScreen` calls it with one line.

### Still path (`media/BackgroundRemover.kt`, `media/MaskOps.kt`)

The still path does this:
1. Crops the frame at up to 1280 px.
2. Gets the subject model's confidence and turns it into a soft alpha (smoothstep 0.35…0.65).
3. Fits the subject's box onto 512.
4. Draws the ring from an exact Euclidean distance transform, so it is round.
5. Composites the subject over the white ring.

`MaskOps` is plain Kotlin and is unit-tested.

## Why

- **Animated is the point.** WhatsApp's own sticker maker already cuts out stills, so a
  still-only feature added little.
- **The earlier "too slow" objection** assumed segmenting on every slider move and every encode.
  With the cache, cost scales with *video frames*, not encodes. A clip costs about
  `length × 15 + 5` model runs once (≈80 for 5 s, ≈155 for 10 s). After that, crop, fps,
  quality and ladder probes reuse the masks.
- **15 fps masks for a 25 fps sticker**: this cuts model runs by 40 %. The `framerate` blend
  covers the in-between frames, and the host test with a moving subject showed a small fringe
  only at fast-moving edges.
- **Person as the default**: the selfie model is bundled (no download), small (256×256 input)
  and has temporal smoothing. It is expected to be much faster than Subject Segmentation, but
  it is not measured on the phone yet. Most sound stickers are people. "Any subject" is one tap
  away.
- **ffmpeg does the per-frame compositing** rather than Kotlin bitmaps, so crop and ladder
  changes never touch Kotlin pixel loops. Dilation is about 8 passes on a 512² grey frame.
- **Host measurements** (ffmpeg n9.1, 1 thread, 5 s clip, 125 frames at 25 fps, 1080×1920
  source with a busy background and a subject covering about 40 % of the frame):

| | cut-out | plain |
|---|---|---|
| q75 encode | 4.9 s, 934 KB | 3.9 s, 988 KB |
| q45 encode | 2.7 s, 614 KB | 2.4 s, 744 KB |

  With a busy background the transparent result was 5–17 % smaller. On flat-colour synthetic
  footage (testsrc2) it was **larger** (1197 vs 1125 KB at q75), because the alpha plane and the
  outline edges cost bytes. Size depends on the content, and the ladder keeps the result ≤500 KB
  either way. Frame extraction for segmentation (78 JPEGs at 360×640 from 1080p H.264) took
  1.7 s on the host.

- **On-demand Subject model** (no `com.google.mlkit.vision.DEPENDENCIES` manifest entry): that
  entry only downloads for Play Store installs, and it would fetch the model for people who
  never use the switch.
- **APK size**: the debug arm64 APK went from 79.43 MB to 85.04 MB, about +2.9 MB for Subject
  Segmentation's Play services/ML Kit code and about +2.7 MB for the selfie model with its
  MediaPipe runtime.

## Phone measurements (2026-12-22, merged build)

Instagram reel, 720×1280, 27 s, 1:1 crop, ~7 s clip, Person · fast:

- `segmented 109 frames 360x640 in 1984 ms (18 ms/frame, Person · fast)`, plus ~2 s of ffmpeg
  frame decoding (cpu ≥2.2 s) from the source.
- The cut-out size model took **13.3 s** when its 9 probes ran one after another, and predicted
  546 KB for a 10 fps file that came out 312 KB (the busy middle 1.2 s). The probes now run the
  three detail rows in parallel like the plain model.
- Encodes: 10 fps / detail 192 / q5 → 312 KB in 3.4 s; 12 fps / detail 320 / q20 → 487 KB in
  4.1 s. The phone's ffmpeg runs the whole graph (framerate, lut, dilation, alphamerge).

## Open / untested on a device

- Per-frame model time on the phone (the job log prints `segmented N frames WxH in T ms
  (X ms/frame, model)`; the still path prints `segmented WxH in N ms`). Cost per clip is
  `frames × X` plus about 1–2 s of frame decoding.
- Whether the phone's ffmpeg build runs the graph. A failure falls back to the plain encode
  with "Cut-out encode failed".
- Mask quality on real footage. "Any subject" runs at 360×640, below ML Kit's recommended
  512 px. The video and mask crop
  rectangles are rounded separately, so they can be off by a pixel.
- Any subject has no temporal smoothing beyond the `framerate` blend. A centred 1-2-1 average
  done in Kotlin would be the next step if it flickers.
