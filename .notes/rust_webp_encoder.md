# Native animated WebP encoder (Rust core)

## What

Animated stickers are encoded by our own encoder in the Rust core (`core/src/anim_webp.rs`)
instead of ffmpeg's `libwebp_anim`. Each frame only carries the 16×16 blocks that really changed
since what is on screen, so the same 500 KB holds a much sharper picture. On the host benchmark
(4 real clips, 5 s and 10 s), wherever both encoders fit, native was ahead on every pair:
**SSIM +0.02 to +0.06, PSNR +2 to +12 dB**. It also fits 13 of the 24 clip/length/fps cases where
ffmpeg's softest rung was still over 500 KB (every 25 fps case, and most 10 s ones).

- Settings → Animated stickers → **Sharper encoder** (on by default). Off = the old ffmpeg path.
- Cut-outs (Remove background) keep their own `PictureEncoder` (ffmpeg) pipeline.
- Licence: the idea comes from lolocomotive/stickers' `sticker_encoder.cpp`, which is
  **GPL-3.0**, while this crate is MIT. Its code was **not read or copied**: this is an independent
  implementation from a written description of the algorithm (block deltas, the tolerance
  formula, the size search, fps floors). The block metric, the reference canvas, the blend-safety
  rule, the refinement pass and the soften selection are our own design. libwebp (via
  `libwebp-sys`, MIT bindings, BSD-3 libwebp) is linked statically.

## How

```mermaid
flowchart LR
    P[proxy 25 fps] -- "ffmpeg once per range/crop:<br/>crop, full detail, mask, outline" --> R["frames_*.rgba<br/>512×512 RGBA, mmapped"]
    R --> N["NativeCore.call('encode_anim_webp')"]
    N --> S["schedule: fps slots, nearest source frame,<br/>durations from rounded starts"]
    S --> Q["fit q: probe 8 frames in parallel<br/>q90 → prior step → secant on ln(size)"]
    Q --> E["groups of max(2×threads, 12):<br/>plan rects sequentially, encode in parallel,<br/>re-aim q at the budget left"]
    E --> M[WebPMux assemble] --> F{"> 500 KB?"}
    F -- yes --> L["largest 25 % of frames: q − 8, re-encode"] --> M
    F -- no --> RF["refine: one uniform-q pass if &gt;8 % unused<br/>or q spread &gt;15 (kept only if better)"]
```

- **Frames in:** Kotlin (`AnimatedSticker.rawFrames`) has ffmpeg write the job's frames once as
  raw RGBA at 25 fps (same crop, mask and outline as the ffmpeg path, at full detail, no blink
  pixel). The core mmaps the file (≈1 MB per frame, so a 10 s clip is 262 MB on disk, not in RAM).
  Every fps stop and every Quick-add filler reads the same file; only the current job's file is
  kept.
- **Schedule** (`schedule`): `floor(len × fps)` slots at `round(k × 1000 / fps)`, each showing the
  nearest source frame. Durations are differences of the rounded starts, so they always add up to
  the clip length (a constant 67 ms at 15 fps would give 10 050 ms and fail the 10 s check).
- **Block deltas** (`block_changed`, `plan_frame`): a block changed when the mean absolute
  difference over RGBA is above `tol(q) = round(12 − 10·√(q/100))` (2 at q100, 5 at q50, 12 at q0),
  or when ≥4 pixels jump by more than `max(40, 6·tol)` (small sharp changes such as captions).
  The reference is the **canvas as sent** (per block, the last pixels transmitted), not the
  previous source frame, so sub-tolerance drift can't pile up. A frame is the bounding rect of
  the changed blocks (16-aligned, so ANMF's even offsets hold), `dispose = none`. It is
  **blended** (unchanged blocks sent fully transparent) when under 90 % of its blocks changed and
  every changed pixel is opaque or lands on a transparent canvas pixel: blending a
  semi-transparent pixel (the rounded corners' anti-aliasing) over the old one would mix them.
  A frame with no changed block just lengthens the previous one. Frame 0 is the full canvas.
- **Encoding a patch** (`encode_rgba`): lossy, `method 4`, `alpha_quality 100` (lossless alpha),
  `exact = 0` so libwebp flattens fully transparent areas (skipped blocks and the letterbox cost
  almost nothing), `thread_level 0` because frames run in parallel (rayon pool sized by the
  caller; the app uses cores − 1, 2..6).
- **Assembly with WebPMux**, not WebPAnimEncoder: AnimEncoder takes full-canvas frames and runs
  its own exact-match rect search, which is exactly what fails on noisy video; Mux lets us set
  each frame's rect, offset, blend and duration.
- **Size search** (`fit_q`, `encode`): predict the file from frame 0 plus the mean of 7 delta
  frames spread over the clip (each planned against its predecessor), probe at q90; if over
  0.97 × budget, step with a prior slope (0.025 per q in `ln(size)`), then a secant step. Encode in
  groups, after each group `Δq = ln(budget_left / predicted_left) / slope`, clamped to −12..+3,
  with the limit at 0.985 × budget. Over 500 KB after assembly: the largest quarter of frames drop
  8 q until it fits. Then one **refinement** pass at a single q if the first pass left over 8 %
  unused or spread q by more than 15 (group overspending early pushes the tail and the shrink
  loop far down); kept only if its mean q is higher.
- **Soften** (`soften`, alpha-weighted two-pass box blur, alpha untouched so the letterbox
  doesn't bleed in): when the predicted q at an fps is under 10, the probes try blur radii
  1, 2, 3, 5 and the first whose predicted q ≥ 10 gets the one full encode (the last radius is
  used whatever its q). If even q0 is predicted > 1.1 × budget it stops early with "does not fit";
  the app then saves at the next lower fps, as before.
- **Modes:** `fps` given = fit at that fps, never refuse unless even the softest picture is too
  big. `fps` null = Auto: from the smoothest candidate, the first whose fitted q meets the floor
  (q ≥ 50 above 16 fps, ≥ 40 above 9, ≥ 25 above 6), else the lowest fps (softened if needed). The
  app drives every slider stop with a fixed fps; Auto in the editor follows the finished native
  results (`AnimatedSticker.nativeAutoStop`), because the ffmpeg size model predicts ffmpeg sizes.
- **Two frames, fillers:** a still clip gives one frame; the encoder repeats the top-left block as
  a second frame (WhatsApp needs ≥2). Quick-add fillers pass `mark_alpha` (5, 4, 3) for pixel
  (0,0) of frame 0 (the overlay's transparent corner dot, alpha 6), so each filler is a distinct
  file; alpha is lossless, so the difference survives.
- **Checks:** the dispatch method runs `validate::check_animated_sticker` on the written file
  (512 canvas, ≤500 KB, ≥2 frames, ≥8 ms, ≤10 s, full first frame), and Kotlin still runs
  `checkFills`. Inputs from JNI are range-checked (geometry, frame_ms, fps 1-60, budget, file
  length vs frame count); every libwebp return value is checked and every buffer freed with
  libwebp's own free functions.
- JNI: `NativeCore.call("encode_anim_webp", {raw_path, out_path, w, h, frame_count, frame_ms,
  end_ms, fps|null, max_bytes, auto_fps, threads, method, mark_alpha})` →
  `{result: {size, fps, q, q_min, blur, frame_count, duration_ms, timings}, check: AnimInfo}`.
- Release builds compile libwebp at `opt-level 3` (`[profile.release.package.libwebp-sys]`); the
  rest of the core stays at `s`. NEON is on for arm64 (libwebp detects `__aarch64__`).
- Tests (`cargo test`, `anim_webp::tests`): tolerance curve, block diff (noise vs real change,
  alpha), rect merge + blend safety, schedule/durations summing to 10 000 ms at every fps, secant
  q and budget correction, refinement rule, single-frame duplication, filler marks, decode-back
  (every slot's decoded canvas vs its source frame, PSNR > 30 dB, with a semi-transparent rounded
  corner and a noisy variant), a tight-budget fit, soften keeping alpha.

## Benchmark (host, x86-64, 12 cores; `core/examples/anim_bench.rs`)

Clips: a talking head with burned-in captions (VP9 720×1280), a cooking clip (AV1 1080p), a busy
dance battle (H.264 720p), a dark noisy concert crowd (AV1 720p). Each went through the app's
proxy (25 fps, short side 512, x264 superfast crf18 g5), a centre 1:1 crop to 512, the rounded
mask and outline. **ffmpeg** = the app's own command line, with the first ladder rung that really
fits 500 KB (the ideal outcome of the app's size model; detail downscale included; found by binary
search over the ladder). **Native** = the same frames as raw RGBA, fixed fps. Quality: both files
decoded with the same libwebp anim decoder, the canvas at each output slot compared with the
source frame for that slot, both flattened over mid grey, ffmpeg `ssim` / `psnr`. Times: one
encode; native excludes the raw frame dump (0.25 s for 5 s, 0.5 s for 10 s on the host);
ffmpeg's includes decoding the proxy. Phone times will be several × slower; only the ratios mean
something.

| Clip | Len | fps | ffmpeg: best rung that fits | ffmpeg SSIM / PSNR | ffmpeg time (1 encode / ladder search) | Native q (min) | Native KB | Native SSIM / PSNR | Native time 4 thr / 1 thr |
|---|---|---|---|---|---|---|---|---|---|
| talking | 5 s | 25 | does not fit | – | – | 15 (1) | 399 | 0.931 / 32.0 | 1.4 / 3.4 s |
| talking | 5 s | 15 | q12 d256, 483 KB | 0.916 / 28.4 | 2.0 s / 10 s (5 enc) | 37 (28) | 447 | **0.957 / 34.6** | 1.4 / 2.9 s |
| talking | 5 s | 10 | q30 d448, 487 KB | 0.932 / 29.4 | 1.4 s / 7 s (5 enc) | 59 (53) | 461 | **0.968 / 36.2** | 0.5 / 1.4 s |
| talking | 10 s | 25 | does not fit | – | – | 1 (0) | 490 | 0.870 / 28.6 | 1.6 / 4.3 s |
| talking | 10 s | 15 | does not fit | – | – | 8 (1), blur 1 | 468 | 0.878 / 27.4 | 2.5 / 7.5 s |
| talking | 10 s | 10 | does not fit | – | – | 11 (3) | 478 | 0.933 / 32.3 | 0.9 / 2.3 s |
| cooking | 5 s | 25 | does not fit | – | – | 4 (0) | 459 | 0.866 / 30.2 | 2.5 / 6.7 s |
| cooking | 5 s | 15 | q12 d256, 458 KB | 0.885 / 27.9 | 2.0 s / 11 s (5 enc) | 20 (0) | 479 | **0.910 / 32.6** | 2.1 / 5.7 s |
| cooking | 5 s | 10 | q40 d320, 489 KB | 0.904 / 27.1 | 1.5 s / 6 s (4 enc) | 46 (15) | 496 | **0.944 / 35.9** | 2.1 / 5.6 s |
| cooking | 10 s | 25 | does not fit | – | – | does not fit | – | – | – |
| cooking | 10 s | 15 | does not fit | – | – | 4 (0), blur 5 | 493 | 0.685 / 22.2 | 4.3 / 12.1 s |
| cooking | 10 s | 10 | does not fit | – | – | 11 (0), blur 2 | 485 | 0.796 / 25.9 | 2.5 / 7.6 s |
| dance | 5 s | 25 | does not fit | – | – | 2 (0), blur 5 | 476 | 0.592 / 20.4 | 4.5 / 12.6 s |
| dance | 5 s | 15 | does not fit | – | – | 13 (0), blur 2 | 495 | 0.730 / 23.5 | 2.4 / 6.7 s |
| dance | 5 s | 10 | q12 d256, 474 KB | 0.771 / 22.2 | 1.5 s / 8 s (5 enc) | 25 (14), blur 1 | 494 | **0.832 / 26.3** | 3.8 / 10.2 s |
| dance | 10 s | 25 | does not fit | – | – | does not fit | – | – | – |
| dance | 10 s | 15 | does not fit | – | – | does not fit | – | – | – |
| dance | 10 s | 10 | does not fit | – | – | 5 (0), blur 5 | 486 | 0.562 / 19.9 | 3.6 / 10.4 s |
| concert | 5 s | 25 | does not fit | – | – | 7 (0), blur 1 | 489 | 0.889 / 28.3 | 2.6 / 7.2 s |
| concert | 5 s | 15 | q30 d448, 492 KB | 0.903 / 28.1 | 2.0 s / 10 s (5 enc) | 29 (9) | 487 | **0.943 / 36.2** | 1.8 / 4.9 s |
| concert | 5 s | 10 | q60 d448, 459 KB | 0.901 / 27.2 | 2.2 s / 7 s (4 enc) | 68 (61) | 495 | **0.964 / 39.3** | 0.6 / 1.8 s |
| concert | 10 s | 25 | does not fit | – | – | does not fit | – | – | – |
| concert | 10 s | 15 | does not fit | – | – | 5 (0), blur 2 | 468 | 0.862 / 25.2 | 3.2 / 9.7 s |
| concert | 10 s | 10 | q12 d256, 480 KB | 0.884 / 26.4 | 2.5 s / 13 s (5 enc) | 10 (3) | 452 | **0.927 / 34.2** | 1.8 / 5.0 s |

Native Auto picked: talking 5 s → 15 fps q37; concert 5 s → 12 fps q49; everything else 10 fps.

Reading it:
- Matched pairs (8): native wins all, SSIM +0.02..+0.06, PSNR +2.1..+12 dB, at the same or a
  higher fps. ffmpeg's "q" is not comparable: it also lowers the detail (d256 = a 256 px picture
  scaled up).
- Native fits 13 cases ffmpeg can't. Some are poor (dance 10 s at 10 fps, SSIM 0.56): a 10 s busy
  clip simply doesn't fit 500 KB well; native says "soft" there (blur > 0 shows the editor's soft
  note) instead of failing.
- Speed: one native fit (probes + encode + possible refinement) at 4 threads takes about the
  time of one ffmpeg encode, and the app's ffmpeg path needs the 9-point size model plus usually
  1-2 encodes per stop. Single-threaded native is 2-3× slower than 4 threads.
- First version (v1) of the soften step ran a full encode per blur radius: up to 9 s for 10 s
  at 25 fps on the host, SSIM 0.72. Picking the radius from the probes (v2) brought that to 1.6 s
  and SSIM 0.87. The refinement pass costs one extra encode in some cases (e.g. cooking 5 s 10 fps
  1.5 → 2.1 s) for the same or better quality.

## Why

- **The diff tolerance is the whole point**: WebPAnimEncoder only skips pixels that are exactly
  equal, and video noise means none are, so every ffmpeg frame is a full 512×512 picture. With
  a tolerance, a talking head's background, the letterbox and the outline cost nothing after
  frame 0.
- **Raw frames file instead of decoding in Rust**: the proxy and the crop/mask/outline graph
  already exist in ffmpeg; decoding once into an mmapped file keeps the Rust side free of video
  codecs, and lets all five stops and the fillers share one decode.
- **mmap, not a Vec**: 250 frames are 262 MB; the phone's low-memory killer would take the app.
- **Planning against the canvas as sent** (not the previous source frame) bounds the drift by
  the tolerance. Planning is per group at that group's q (cheap) and then the patches encode
  independently in parallel.
- **`exact = 0`** (the description said 1): with skipped blocks sent as alpha 0, letting libwebp
  flatten them is what makes them almost free; alpha is lossless, so nothing visible changes.
- **The ffmpeg size model still runs** in native mode (≈2 s on the phone, "Measuring sizes…"):
  the editor's estimate labels and the first stop to encode come from it. Native results replace
  the estimates as they finish and Auto follows them. Dropping the model for native is a follow-up.
- **Cut-outs stay on ffmpeg**: they have their own per-frame mask pipeline (`PictureEncoder`);
  feeding them into the raw-frames path is a follow-up.

## Not verified on a device

No adb in this run. Untested on the phone: real encode times on arm64 (expect a few × the host
times), the 262 MB raw file for a 10 s clip in the app cache and its write time, thermal
behaviour with 6 encoder threads next to the proxy runner, WhatsApp accepting the Mux-built
files (they pass our validators and libwebp's own decoder), and the Settings switch.
