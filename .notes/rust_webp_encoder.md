# Native animated WebP encoder (Rust core)

## What

Animated stickers are encoded by our own encoder in the Rust core (`core/src/anim_webp.rs`)
instead of ffmpeg's `libwebp_anim`. Each frame only carries the 16×16 blocks that really changed
since what is on screen. Host benchmark (4 real clips, 5 s and 10 s, time-aligned scoring), at
the same fps where both fit (8 pairs): **clearly sharper on the talking head** (SSIM
+0.014..0.028, +2.8..4.5 dB), **a tie on cooking and the concert** (±0.005), **worse on the busy
dance clip** at 10 fps (0.831 vs 0.871). It also fits 12 cases where even ffmpeg's softest rung
is over 500 KB, notably **25 fps for 5 s clips** (talking 0.931, cooking 0.866, concert 0.882),
which ffmpeg can't do at all. One native fit takes about as long as one ffmpeg encode at 4
threads (0.5-3 s on the host), without the size-model probes.

- Settings → Animated stickers → **Sharper encoder** (on by default). Off = the old ffmpeg path.
- Cut-outs (Remove background) keep their own `PictureEncoder` (ffmpeg) pipeline.
- Licence: the idea comes from lolocomotive/stickers' `sticker_encoder.cpp`, which is
  **GPL-3.0**, while this crate was MIT then (GPL-3.0 since 2026-12-22). Its code was **not read or copied**: this is an independent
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
  of the budget unused; kept only if its mean q is higher. (A trigger on an uneven q spread
  doubled the time for the same SSIM, so it was dropped.)
- **Soften = lower detail** (`soften`: area-average down to detail/512, bilinear back up,
  alpha-weighted, alpha untouched so the letterbox doesn't bleed in), like the ffmpeg path's
  detail rungs. When the predicted q at full detail is under `soft_q` (10), the probes try detail
  448, 384, 320, 256, 192 and the first whose predicted q ≥ 10 gets the one full encode (192 is
  used whatever its q). If even q0 is predicted > 1.1 × budget it stops early with "does not
  fit"; the app then saves at the next lower fps, as before. Tuned: soft_q 10 / 25 / 40 gave mean
  SSIM 0.891 / 0.883 / 0.876 over 18 cases. A box blur (first version) was worse on 10 s clips.
- **Cancel and priority:** the JNI call blocks, so `makeNative` registers a token and cancelling
  its coroutine calls `cancel_anim_webp(token)`; the encoder checks between groups and probe
  rounds and returns "cancelled". One native encode runs at a time (a Mutex), and its rayon
  threads set nice 10 (`setpriority` per thread), like the ffmpeg runs' `nice -n 10`.
- **Modes:** `fps` given = fit at that fps, never refuse unless even the softest picture is too
  big. `fps` null = Auto: from the smoothest candidate, the first whose fitted q meets the floor
  (q ≥ 50 above 16 fps, ≥ 40 above 9, ≥ 25 above 6), else the lowest fps (softened if needed). The
  app drives every slider stop with a fixed fps; Auto in the editor follows the finished native
  results (`AnimatedSticker.nativeAutoStop`: smoothest stop with q ≥ floor at detail ≥ 384,
  skipping failed stops), because the ffmpeg size model predicts ffmpeg sizes. It can only
  switch once the smoother stops have finished (stops encode nearest-first).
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
  end_ms, fps|null, max_bytes, auto_fps, threads, method, mark_alpha, soft_q, token, nice})` →
  `{result: {size, fps, q, q_min, detail, frame_count, duration_ms, timings}, check: AnimInfo}; `cancel_anim_webp({token})``.
- APK: `libshare2stik_core.so` 900 KB → 1452 KB (arm64), ≈ +300 KB compressed in the APK.
- Release builds compile libwebp at `opt-level 3` (`[profile.release.package.libwebp-sys]`); the
  rest of the core stays at `s`. NEON is on for arm64 (libwebp detects `__aarch64__`).
- Tests (`cargo test`, `anim_webp::tests`): tolerance curve, block diff (noise vs real change,
  alpha), rect merge + blend safety, schedule/durations summing to 10 000 ms at every fps, secant
  q and budget correction, refinement rule, single-frame duplication, filler marks, decode-back
  (every slot's decoded canvas vs its source frame, PSNR > 30 dB, with a semi-transparent rounded
  corner and a noisy variant), a tight-budget fit, soften keeping alpha, cancel tokens, and a
  `dispatch("encode_anim_webp")` test with exactly the keys Kotlin sends (plus bad geometry, a
  short file and fps 0 coming back as errors). JVM: `nativeAutoStop`.

## Benchmark (host, x86-64, 12 cores; `core/examples/anim_bench.rs`, `tool/anim_bench/`)

Clips (public YouTube, `tool/anim_bench/make_assets.py`): a talking head with burned-in captions
(VP9 720×1280), a cooking clip (AV1 1080p), a busy dance battle (H.264 720p), a dark noisy concert
crowd (AV1 720p). Each went through the app's proxy (25 fps, short side 512, x264 superfast crf18
g5), a centre 1:1 crop to 512, the rounded mask and outline. **ffmpeg** = the app's own command
line with the first ladder rung that really fits 500 KB (the ideal outcome of the app's size
model; detail downscale included; binary search over the ladder). **Native** = the same frames as
raw RGBA, fixed fps, soft_q 10. **Scoring:** both files decoded by libwebp's anim decoder, flattened
over mid grey, each output frame compared with the source frame *that encoder picked for it*
(ffmpeg's `fps` filter for ffmpeg, our schedule for native), ffmpeg `ssim` / `psnr`.

A first scoring pass compared ffmpeg's frames with our schedule's picks, which can be one source
frame off: it under-scored ffmpeg by 1.5-11 dB (a q75/d512 control read 30.5 dB instead of
37.3 dB) and made native look like a win everywhere. The table uses the aligned scoring.

Times: one encode; native excludes the raw frame dump (0.25 s for 5 s on the host), ffmpeg's
includes decoding the proxy. Phone times will be several times slower; only ratios mean
something. Single-thread native times exist only for the first rows (the last run was cut short).

| Clip | Len | fps | ffmpeg: best rung that fits | ffmpeg SSIM / PSNR | ffmpeg 1 encode | Native detail, q (min) | Native KB | Native SSIM / PSNR | Native time 4 thr / 1 thr |
|---|---|---|---|---|---|---|---|---|---|
| talking | 5 s | 25 | does not fit | – | – | d512 q15 (1) | 399 | 0.931 / 32.0 | 1.7 / 3.5 s |
| talking | 5 s | 15 | q12 d256, 483 KB | 0.929 / 30.1 | 2.0 s | d512 q37 (28) | 447 | 0.957 / 34.6 | 1.4 / 2.8 s |
| talking | 5 s | 10 | q30 d448, 487 KB | 0.954 / 33.4 | 1.4 s | d512 q59 (53) | 461 | 0.968 / 36.2 | 0.5 / 1.4 s |
| cooking | 5 s | 25 | does not fit | – | – | d512 q4 (0) | 459 | 0.866 / 30.2 | 2.5 / 6.9 s |
| cooking | 5 s | 15 | q12 d256, 458 KB | 0.910 / 32.5 | 2.0 s | d512 q20 (0) | 479 | 0.910 / 32.6 | 1.4 / 3.1 s |
| cooking | 5 s | 10 | q40 d320, 489 KB | 0.943 / 35.6 | 1.5 s | d512 q46 (15) | 496 | 0.944 / 35.9 | 1.4 / 3.5 s |
| dance | 5 s | 25 | does not fit | – | – | does not fit | – | – | – |
| dance | 5 s | 15 | does not fit | – | – | d192 q7 (0) | 495 | 0.761 / 24.2 | 2.8 / – |
| dance | 5 s | 10 | q12 d256, 474 KB | 0.871 / 28.3 | 1.5 s | d448 q13 (0) | 463 | 0.831 / 25.7 | 3.0 / – |
| concert | 5 s | 25 | does not fit | – | – | d192 q7 (1) | 494 | 0.882 / 26.1 | 2.7 / – |
| concert | 5 s | 15 | q30 d448, 492 KB | 0.943 / 36.2 | 2.0 s | d512 q29 (8) | 487 | 0.943 / 36.2 | 2.0 / – |
| concert | 5 s | 10 | q60 d448, 459 KB | 0.959 / 38.5 | 2.2 s | d512 q68 (61) | 495 | 0.964 / 39.3 | 0.7 / – |
| talking | 10 s | 25 | does not fit | – | – | d512 q1 (0) | 490 | 0.870 / 28.6 | 1.8 / – |
| talking | 10 s | 15 | does not fit | – | – | d256 q8 (1) | 475 | 0.892 / 28.6 | 2.3 / – |
| talking | 10 s | 10 | does not fit | – | – | d512 q11 (3) | 478 | 0.933 / 32.3 | 1.6 / – |
| cooking | 10 s | 25 | does not fit | – | – | does not fit | – | – | – |
| cooking | 10 s | 15 | does not fit | – | – | d192 q0 (0) | 488 | 0.768 / 25.7 | 3.3 / – |
| cooking | 10 s | 10 | does not fit | – | – | d192 q5 (0) | 482 | 0.816 / 26.6 | 2.5 / – |
| dance | 10 s | 25 | does not fit | – | – | does not fit | – | – | – |
| dance | 10 s | 15 | does not fit | – | – | does not fit | – | – | – |
| dance | 10 s | 10 | does not fit | – | – | does not fit | – | – | – |
| concert | 10 s | 25 | does not fit | – | – | does not fit | – | – | – |
| concert | 10 s | 15 | does not fit | – | – | d192 q3 (0) | 471 | 0.868 / 25.9 | 3.1 / – |
| concert | 10 s | 10 | q12 d256, 480 KB | 0.931 / 34.5 | 2.5 s | d512 q10 (2) | 452 | 0.927 / 34.2 | 2.1 / – |

Reading it:
- Matched pairs (8): talking head native +0.028 / +0.014 SSIM (+4.5 / +2.8 dB): the static
  background and letterbox cost nothing after frame 0. Cooking and concert: a tie (within
  ±0.005). Dance at 10 fps: native **−0.040** (0.831 vs 0.871): ffmpeg's d256 q12 beats native's
  d448 q13, so the soft rule picks too much detail on very busy footage. A stricter block
  tolerance (×0.6, ×0.3) changed nothing there.
- Native fits 12 cases ffmpeg can't: 25 fps for 5 s talking/cooking/concert clips at SSIM
  0.87-0.93, and most 10 s clips at 10-15 fps (some only at detail 192, SSIM 0.77-0.87). Six
  cases fit neither (10 s busy clips at 25 fps and all dance 10 s): the app falls back to a lower
  fps or, for dance 10 s, fails as before.
- Speed: one native fit at 4 threads is 0.5-3.3 s, about one ffmpeg encode; the app's ffmpeg
  path also runs the 9-point size model and often a second encode. Single thread: 2-2.8× slower.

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
- **Integrated, default on, despite the dance loss:** the talking-head gain and 25 fps for short
  clips are the common case for stickers; busy-motion clips tie or lose a little. The default is
  one line (`Prefs`, `native_encoder`) if a device test says otherwise.
- **The ffmpeg size model still runs** in native mode (≈2 s on the phone, "Measuring sizes…"):
  the editor's estimate labels and the first stop to encode come from it. Native results replace
  the estimates as they finish and Auto follows them. Dropping the model for native is a follow-up.
- **Cut-outs stay on ffmpeg**: they have their own per-frame mask pipeline (`PictureEncoder`);
  feeding them into the raw-frames path is a follow-up.

## Still open

- Busy-motion softening: choose the detail level by measured probe quality (decode the probe
  patches, PSNR against the source) instead of the q ≥ 10 rule, to close the dance gap.
- Skip the ffmpeg size model in native mode; encode smoothest-first when Auto is on.
- Cut-outs through the raw-frames path.

## Not verified on a device

No adb in this run. Untested on the phone: real encode times on arm64 (expect a few × the host
times), the 262 MB raw file for a 10 s clip in the app cache and its write time, thermal
behaviour with 6 encoder threads next to the proxy runner, WhatsApp accepting the Mux-built
files (they pass our validators and libwebp's own decoder), and the Settings switch.
