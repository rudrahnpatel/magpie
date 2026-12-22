//! Native animated WebP encoder for animated stickers (WhatsApp: ≤500 KB, ≤10 s, ≥8 ms frames,
//! first frame covers the canvas).
//!
//! Why not ffmpeg's `libwebp_anim` (WebPAnimEncoder): it only skips pixels that are *exactly*
//! equal to the previous frame, and video noise means nothing ever is, so every frame carries a
//! full 512×512 picture. Here every frame is cut into 16×16 blocks and compared, with a
//! quality-dependent tolerance, against what the viewer currently has on screen; a frame only
//! carries the bounding rectangle of the blocks that really changed. Unchanged frames just
//! lengthen the previous one.
//!
//! Frames are assembled with the WebPMux API (not WebPAnimEncoder): the encoder decides each
//! frame's rectangle, offset, blend mode and duration itself, which WebPAnimEncoder does not
//! allow (it takes full-canvas frames and runs its own exact-match search).
//!
//! Size fitting: a few sampled frames are encoded in parallel to predict the file size at a
//! quality, `ln(size)` is treated as linear in q, and the q that hits 97 % of the budget is
//! interpolated in two steps from q 90. The real encode runs in groups of frames (in parallel)
//! and re-aims q at the remaining budget after each group; if the file is still over, the
//! largest quarter of the frames drop 8 q until it fits. Auto mode walks the fps options from
//! smooth to sharp and takes the first whose q meets a floor; a fixed fps never refuses and, as a
//! last resort, lowers the picture's detail (scale down and back up, like the ffmpeg path) before
//! encoding.
//!
//! The design follows the ideas described for lolocomotive/stickers' sticker_encoder (GPL-3.0);
//! no code of it was read or copied, this is an independent implementation (MIT, libwebp BSD).

use libwebp_sys as w;
use rayon::prelude::*;
use serde::{Deserialize, Serialize};
use std::borrow::Cow;
use std::time::Instant;

pub const BLOCK: usize = 16;
pub const MAX_FRAMES: usize = 300;
pub const MAX_MS: u32 = 10_000;
/// Highest quality the fit aims for: above this files grow fast for no visible gain.
pub const Q_MAX: f32 = 90.0;
/// Default soft threshold: below this q a fixed-fps encode lowers the detail instead of going
/// blockier (see [`Options::soft_q`]).
pub const Q_SOFT: f32 = 10.0;
const PRIOR_SLOPE: f32 = 0.025;
const PROBES: usize = 8;
const ANMF_HEADER: usize = 24;
const FILE_OVERHEAD: usize = 12 + 18 + 14; // RIFF + VP8X + ANIM
/// Detail levels (long side of the softened picture, per 512) tried when q would drop under the
/// soft threshold: the ffmpeg path's ladder showed that a lower-detail picture at a higher q
/// beats a sharp one at a very low q.
const DETAILS: [u32; 6] = [512, 448, 384, 320, 256, 192];
/// Frame-step options over the source fps (auto mode without an explicit list).
pub const FRAME_STEPS: [f32; 9] = [1.0, 1.5, 2.0, 3.0, 4.0, 5.0, 6.0, 8.0, 10.0];
pub const MIN_FPS: f32 = 10.0;

/// A clip: `frames[i]` is `w*h*4` RGBA bytes shown from `ts_ms[i]`; the clip ends at `end_ms`.
pub struct Clip<'a> {
    pub w: usize,
    pub h: usize,
    pub frames: Vec<&'a [u8]>,
    pub ts_ms: Vec<u32>,
    pub end_ms: u32,
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub enum Mode {
    /// Smoothest fps whose quality meets the floor for that fps.
    Auto,
    /// This fps; fit the quality, never refuse (soften as a last resort).
    Fps(f32),
}

#[derive(Debug, Clone)]
pub struct Options {
    pub max_bytes: usize,
    pub mode: Mode,
    /// Auto mode candidates, any order; empty = source fps / [`FRAME_STEPS`], down to [`MIN_FPS`].
    pub auto_fps: Vec<f32>,
    /// 0 = all cores.
    pub threads: usize,
    /// libwebp method (0-6); 4 is the speed/size sweet spot.
    pub method: i32,
    /// Alpha of pixel (0,0) in the first frame: makes otherwise identical files distinct
    /// (Quick-add fillers). `None` leaves the picture alone.
    pub mark_alpha: Option<u8>,
    /// Lower the detail when the predicted q at full detail is under this.
    pub soft_q: f32,
    /// [`cancel`] with this token stops the encode.
    pub token: Option<u64>,
    /// Nice value for the encoder threads (Linux/Android), e.g. 10 for background work.
    pub nice: Option<i32>,
    /// Multiplies [`tol`] (1 = the formula as described).
    pub tol_scale: f32,
}

impl Default for Options {
    fn default() -> Self {
        Options { max_bytes: 500 * 1024, mode: Mode::Auto, auto_fps: vec![], threads: 0, method: 4, mark_alpha: None, soft_q: Q_SOFT, token: None, nice: None, tol_scale: 1.0 }
    }
}

#[derive(Debug, Clone, Default, Serialize)]
pub struct Timings {
    pub probe_ms: u64,
    pub encode_ms: u64,
    pub total_ms: u64,
    /// Full encodes started (one per fps tried, plus refinements).
    pub fits: u32,
    /// Frame encodes, probes included.
    pub frame_encodes: u32,
}

#[derive(Debug, Clone, Serialize)]
pub struct Output {
    #[serde(skip)]
    pub bytes: Vec<u8>,
    pub size: usize,
    pub fps: f32,
    /// Duration-weighted mean quality of the frames.
    pub q: f32,
    pub q_min: f32,
    /// Detail of the picture (long side per 512; 512 = full, lower = softened).
    pub detail: u32,
    pub frame_count: usize,
    pub duration_ms: u32,
    pub timings: Timings,
}

// ---------------------------------------------------------------- pure helpers

/// Block tolerance: strict at high quality, loose at low (the encoder's own error is larger).
pub fn tol(q: f32) -> f32 {
    (12.0 - 10.0 * (q.clamp(0.0, 100.0) / 100.0).sqrt()).round()
}

/// Quality floor of an fps for Auto mode.
pub fn q_floor(fps: f32) -> f32 {
    if fps > 16.0 {
        50.0
    } else if fps > 9.0 {
        40.0
    } else if fps > 6.0 {
        25.0
    } else {
        0.0
    }
}

/// One output frame before planning: which source frame and how long it shows.
#[derive(Debug, Clone, Copy, PartialEq)]
pub struct Slot {
    pub src: usize,
    pub start_ms: u32,
    pub dur_ms: u32,
}

/// Output frames at `fps`: `floor(len × fps)` slots at rounded `k × 1000 / fps`, each showing the
/// source frame nearest its start. Durations come from the rounded starts, so they add up to
/// exactly `end_ms`.
pub fn schedule(ts_ms: &[u32], end_ms: u32, fps: f32) -> Vec<Slot> {
    let n = (((end_ms as f64 / 1000.0) * fps as f64 + 1e-6).floor() as usize).clamp(1, MAX_FRAMES);
    let starts: Vec<u32> = (0..n).map(|k| ((k as f64) * 1000.0 / fps as f64).round() as u32).collect();
    let mut src = 0usize;
    (0..n)
        .map(|k| {
            let t = starts[k];
            while src + 1 < ts_ms.len() && (ts_ms[src + 1] as i64 - t as i64).abs() <= (ts_ms[src] as i64 - t as i64).abs() {
                src += 1;
            }
            let end = if k + 1 < n { starts[k + 1] } else { end_ms.max(t + 1) };
            Slot { src, start_ms: t, dur_ms: end - t }
        })
        .collect()
}

/// Blocks across and down.
fn grid(w: usize, h: usize) -> (usize, usize) {
    (w.div_ceil(BLOCK), h.div_ceil(BLOCK))
}

/// Whether block (bx, by) of `cur` differs from `canvas`: mean absolute difference over all four
/// channels above `tol`, or a few pixels with a big jump (a small sharp change like text).
pub fn block_changed(cur: &[u8], canvas: &[u8], w: usize, h: usize, bx: usize, by: usize, tol: f32) -> bool {
    let (x0, y0) = (bx * BLOCK, by * BLOCK);
    let (x1, y1) = ((x0 + BLOCK).min(w), (y0 + BLOCK).min(h));
    let peak = (6.0 * tol).max(40.0) as i32;
    let mut sum = 0u32;
    let mut peaks = 0;
    for y in y0..y1 {
        let row = (y * w + x0) * 4;
        let end = (y * w + x1) * 4;
        for (a, b) in cur[row..end].chunks_exact(4).zip(canvas[row..end].chunks_exact(4)) {
            let mut m = 0i32;
            for c in 0..4 {
                let d = (a[c] as i32 - b[c] as i32).abs();
                sum += d as u32;
                m = m.max(d);
            }
            if m > peak {
                peaks += 1;
                if peaks >= 4 {
                    return true;
                }
            }
        }
    }
    let n = ((x1 - x0) * (y1 - y0) * 4) as f32;
    sum as f32 / n > tol
}

/// A frame's patch: the rectangle `x,y,w,h` (block aligned, so offsets are even), whether it is
/// blended over the canvas, and which blocks of the rectangle changed (row-major over the rect's
/// blocks). With blend, unchanged blocks are sent fully transparent.
#[derive(Debug, Clone, PartialEq)]
pub struct Plan {
    pub x: usize,
    pub y: usize,
    pub w: usize,
    pub h: usize,
    pub blend: bool,
    pub changed: Vec<bool>,
}

impl Plan {
    pub fn full(w: usize, h: usize) -> Plan {
        let (gw, gh) = grid(w, h);
        Plan { x: 0, y: 0, w, h, blend: false, changed: vec![true; gw * gh] }
    }
    fn blocks(&self) -> (usize, usize) {
        (self.w.div_ceil(BLOCK), self.h.div_ceil(BLOCK))
    }
}

/// Plans one frame against `canvas` (the pixels on screen, as sent) and updates the canvas.
/// `None`: nothing changed, the previous frame just lasts longer.
pub fn plan_frame(cur: &[u8], canvas: &mut [u8], w: usize, h: usize, tol: f32) -> Option<Plan> {
    let (gw, gh) = grid(w, h);
    let mut ch = vec![false; gw * gh];
    let (mut bx0, mut by0, mut bx1, mut by1) = (usize::MAX, usize::MAX, 0, 0);
    for by in 0..gh {
        for bx in 0..gw {
            if block_changed(cur, canvas, w, h, bx, by, tol) {
                ch[by * gw + bx] = true;
                bx0 = bx0.min(bx);
                by0 = by0.min(by);
                bx1 = bx1.max(bx);
                by1 = by1.max(by);
            }
        }
    }
    if bx0 == usize::MAX {
        return None;
    }
    let (x, y) = (bx0 * BLOCK, by0 * BLOCK);
    let (pw, ph) = (((bx1 + 1) * BLOCK).min(w) - x, ((by1 + 1) * BLOCK).min(h) - y);
    let rgw = bx1 - bx0 + 1;
    let changed: Vec<bool> = (by0..=by1).flat_map(|by| (bx0..=bx1).map(move |bx| (bx, by))).map(|(bx, by)| ch[by * gw + bx]).collect();
    let n_changed = changed.iter().filter(|c| **c).count();
    // Blend only pays when part of the rect can be skipped, and is only exact where a changed
    // pixel is opaque or lands on a transparent canvas pixel (blending a semi-transparent pixel
    // over the old one would mix them).
    let mut blend = (n_changed as f32) < 0.9 * changed.len() as f32;
    if blend {
        'safe: for (i, c) in changed.iter().enumerate() {
            if !*c {
                continue;
            }
            let (bx, by) = (bx0 + i % rgw, by0 + i / rgw);
            for yy in by * BLOCK..((by + 1) * BLOCK).min(h) {
                for xx in bx * BLOCK..((bx + 1) * BLOCK).min(w) {
                    let p = (yy * w + xx) * 4 + 3;
                    if cur[p] != 255 && canvas[p] != 0 {
                        blend = false;
                        break 'safe;
                    }
                }
            }
        }
    }
    // Canvas: with blend only the changed blocks change, otherwise the whole rect is replaced.
    for (i, c) in changed.iter().enumerate() {
        if blend && !*c {
            continue;
        }
        let (bx, by) = (bx0 + i % rgw, by0 + i / rgw);
        let (xa, xb) = (bx * BLOCK, ((bx + 1) * BLOCK).min(w));
        for yy in by * BLOCK..((by + 1) * BLOCK).min(h) {
            let a = (yy * w + xa) * 4;
            let b = (yy * w + xb) * 4;
            canvas[a..b].copy_from_slice(&cur[a..b]);
        }
    }
    Some(Plan { x, y, w: pw, h: ph, blend, changed })
}

/// The patch pixels of `plan` from the full frame `cur`. Unchanged blocks of a blended patch are
/// fully transparent.
pub fn extract(cur: &[u8], w: usize, plan: &Plan) -> Vec<u8> {
    let mut out = vec![0u8; plan.w * plan.h * 4];
    for yy in 0..plan.h {
        let s = ((plan.y + yy) * w + plan.x) * 4;
        out[yy * plan.w * 4..(yy + 1) * plan.w * 4].copy_from_slice(&cur[s..s + plan.w * 4]);
    }
    if plan.blend {
        let (rgw, _) = plan.blocks();
        for (i, c) in plan.changed.iter().enumerate() {
            if *c {
                continue;
            }
            let (bx, by) = (i % rgw, i / rgw);
            for yy in by * BLOCK..((by + 1) * BLOCK).min(plan.h) {
                for xx in bx * BLOCK..((bx + 1) * BLOCK).min(plan.w) {
                    out[(yy * plan.w + xx) * 4..(yy * plan.w + xx) * 4 + 4].copy_from_slice(&[0, 0, 0, 0]);
                }
            }
        }
    }
    out
}

/// Fits a line through `(q0, size0)` and `(q1, size1)` in `ln(size)` and returns the q that hits
/// `target` and the slope (clamped to sane values).
pub fn secant_q(q0: f32, s0: f64, q1: f32, s1: f64, target: f64) -> (f32, f32) {
    let slope = if (q0 - q1).abs() < 0.5 { PRIOR_SLOPE } else { (((s0.ln() - s1.ln()) / (q0 - q1) as f64) as f32).clamp(0.005, 0.15) };
    let q = q1 + ((target / s1).ln() as f32) / slope;
    (q.clamp(0.0, Q_MAX), slope)
}

/// Next group's q from the bytes left and what the rest would cost at the current q.
pub fn adjust_q(q: f32, slope: f32, budget_left: f64, predicted_left: f64) -> f32 {
    let dq = if budget_left <= 0.0 { -12.0 } else { ((budget_left / predicted_left.max(1.0)).ln() as f32 / slope).clamp(-12.0, 3.0) };
    (q + dq).clamp(0.0, Q_MAX)
}

/// A second, uniform-q pass when the first left over 8 % of the budget unused: the q that the
/// real size and the slope say would fill 97 %. `None`: keep it. (A trigger on an uneven q
/// spread was tried too; it doubled the time for the same SSIM on the benchmark, so it's gone.)
pub fn refine_q(mean_q: f32, size: f64, max: f64, slope: f32) -> Option<f32> {
    if size < 0.92 * max {
        let q2 = (mean_q + ((0.97 * max / size).ln() as f32) / slope).clamp(0.0, Q_MAX);
        if q2 > mean_q + 1.0 {
            return Some(q2);
        }
    }
    None
}

/// Tokens of encodes asked to stop ([`cancel`]); checked between groups and probe rounds.
static CANCELLED: std::sync::Mutex<Vec<u64>> = std::sync::Mutex::new(Vec::new());

/// Asks the encode started with `token` to stop at its next check (it returns "cancelled").
pub fn cancel(token: u64) {
    if let Ok(mut v) = CANCELLED.lock() {
        if !v.contains(&token) {
            v.push(token);
        }
    }
}

fn is_cancelled(token: Option<u64>) -> bool {
    token.is_some_and(|t| CANCELLED.lock().map(|v| v.contains(&t)).unwrap_or(false))
}

fn forget_token(token: Option<u64>) {
    if let (Some(t), Ok(mut v)) = (token, CANCELLED.lock()) {
        v.retain(|x| *x != t);
    }
}

/// Bytes a single-image WebP adds inside an animation: its VP8/ALPH chunks plus the ANMF header.
fn mux_cost(webp: &[u8]) -> usize {
    let vp8x = if webp.len() > 16 && &webp[12..16] == b"VP8X" { 18 } else { 0 };
    webp.len().saturating_sub(12 + vp8x) + ANMF_HEADER
}

/// Lowers the detail: area-average down to `detail/512` of the size, bilinear back up (like the
/// ffmpeg path's lanczos/bicubic pair). Colour is alpha-weighted and alpha is kept as it is, so
/// the transparent letterbox doesn't bleed into the picture.
pub fn soften(px: &[u8], w: usize, h: usize, detail: u32) -> Vec<u8> {
    if detail >= 512 {
        return px.to_vec();
    }
    let f = detail as f64 / 512.0;
    let (dw, dh) = (((w as f64 * f).round() as usize).max(1), ((h as f64 * f).round() as usize).max(1));
    // Down: premultiplied area average.
    let mut small = vec![0f32; dw * dh * 4];
    for sy in 0..dh {
        let (y0, y1) = (sy * h / dh, ((sy + 1) * h / dh).max(sy * h / dh + 1));
        for sx in 0..dw {
            let (x0, x1) = (sx * w / dw, ((sx + 1) * w / dw).max(sx * w / dw + 1));
            let mut acc = [0f32; 4];
            for y in y0..y1 {
                for x in x0..x1 {
                    let p = &px[(y * w + x) * 4..(y * w + x) * 4 + 4];
                    let a = p[3] as f32;
                    acc[0] += p[0] as f32 * a;
                    acc[1] += p[1] as f32 * a;
                    acc[2] += p[2] as f32 * a;
                    acc[3] += a;
                }
            }
            let n = ((y1 - y0) * (x1 - x0)) as f32;
            small[(sy * dw + sx) * 4..(sy * dw + sx) * 4 + 4].copy_from_slice(&[acc[0] / n, acc[1] / n, acc[2] / n, acc[3] / n]);
        }
    }
    // Up: bilinear on the premultiplied values, un-premultiply, keep the original alpha.
    let mut out = px.to_vec();
    let at = |x: usize, y: usize, c: usize| small[(y * dw + x) * 4 + c];
    for y in 0..h {
        let fy = ((y as f32 + 0.5) * dh as f32 / h as f32 - 0.5).clamp(0.0, (dh - 1) as f32);
        let (y0, ty) = (fy.floor() as usize, fy - fy.floor());
        let y1 = (y0 + 1).min(dh - 1);
        for x in 0..w {
            if px[(y * w + x) * 4 + 3] == 0 {
                continue;
            }
            let fx = ((x as f32 + 0.5) * dw as f32 / w as f32 - 0.5).clamp(0.0, (dw - 1) as f32);
            let (x0, tx) = (fx.floor() as usize, fx - fx.floor());
            let x1 = (x0 + 1).min(dw - 1);
            let v = |c: usize| {
                let top = at(x0, y0, c) * (1.0 - tx) + at(x1, y0, c) * tx;
                let bot = at(x0, y1, c) * (1.0 - tx) + at(x1, y1, c) * tx;
                top * (1.0 - ty) + bot * ty
            };
            let a = v(3);
            if a > 0.0 {
                for c in 0..3 {
                    out[(y * w + x) * 4 + c] = (v(c) / a).round().clamp(0.0, 255.0) as u8;
                }
            }
        }
    }
    out
}

// ---------------------------------------------------------------- libwebp

/// One lossy WebP of an RGBA patch (alpha kept losslessly).
pub fn encode_rgba(px: &[u8], w: usize, h: usize, q: f32, method: i32) -> Result<Vec<u8>, String> {
    if w == 0 || h == 0 || w > 16383 || h > 16383 || px.len() < w * h * 4 {
        return Err(format!("bad patch {w}x{h} with {} bytes", px.len()));
    }
    unsafe {
        let mut cfg: w::WebPConfig = std::mem::zeroed();
        if w::WebPConfigInitInternal(&mut cfg, w::WebPPreset::WEBP_PRESET_DEFAULT, q, w::WEBP_ENCODER_ABI_VERSION as i32) == 0 {
            return Err("libwebp version mismatch".into());
        }
        cfg.lossless = 0;
        cfg.quality = q.clamp(0.0, 100.0);
        cfg.method = method.clamp(0, 6);
        // Not exact: lets libwebp flatten fully transparent areas (skipped blocks, letterbox).
        cfg.exact = 0;
        cfg.alpha_quality = 100;
        cfg.thread_level = 0; // frames run in parallel instead
        let mut pic = w::WebPPicture::new().map_err(|_| "WebPPictureInit failed")?;
        pic.use_argb = 1;
        pic.width = w as i32;
        pic.height = h as i32;
        if w::WebPPictureImportRGBA(&mut pic, px.as_ptr(), (w * 4) as i32) == 0 {
            w::WebPPictureFree(&mut pic);
            return Err("out of memory importing a frame".into());
        }
        let mut wr: w::WebPMemoryWriter = std::mem::zeroed();
        w::WebPMemoryWriterInit(&mut wr);
        pic.writer = Some(w::WebPMemoryWrite);
        pic.custom_ptr = &mut wr as *mut _ as *mut std::ffi::c_void;
        let ok = w::WebPEncode(&cfg, &mut pic);
        let err = pic.error_code;
        let out = if ok != 0 { Ok(std::slice::from_raw_parts(wr.mem, wr.size).to_vec()) } else { Err(format!("WebPEncode failed: {err:?}")) };
        w::WebPMemoryWriterClear(&mut wr);
        w::WebPPictureFree(&mut pic);
        out
    }
}

pub struct MuxFrame<'a> {
    pub webp: &'a [u8],
    pub x: usize,
    pub y: usize,
    pub dur_ms: u32,
    pub blend: bool,
}

/// Assembles an animated WebP (loops forever, dispose none) from single-image WebPs.
pub fn assemble(w: usize, h: usize, frames: &[MuxFrame]) -> Result<Vec<u8>, String> {
    unsafe {
        let mux = w::WebPMuxNew();
        if mux.is_null() {
            return Err("WebPMuxNew failed".into());
        }
        let res = (|| {
            let ok = w::WebPMuxError::WEBP_MUX_OK;
            if w::WebPMuxSetCanvasSize(mux, w as i32, h as i32) != ok {
                return Err("bad canvas size".to_string());
            }
            if w::WebPMuxSetAnimationParams(mux, &w::WebPMuxAnimParams { bgcolor: 0, loop_count: 0 }) != ok {
                return Err("cannot set animation params".to_string());
            }
            for (i, f) in frames.iter().enumerate() {
                let info = w::WebPMuxFrameInfo {
                    bitstream: w::WebPData { bytes: f.webp.as_ptr(), size: f.webp.len() },
                    x_offset: f.x as i32,
                    y_offset: f.y as i32,
                    duration: f.dur_ms as i32,
                    id: w::WebPChunkId::WEBP_CHUNK_ANMF,
                    dispose_method: w::WebPMuxAnimDispose::WEBP_MUX_DISPOSE_NONE,
                    blend_method: if f.blend { w::WebPMuxAnimBlend::WEBP_MUX_BLEND } else { w::WebPMuxAnimBlend::WEBP_MUX_NO_BLEND },
                    pad: [0],
                };
                let e = w::WebPMuxPushFrame(mux, &info, 1);
                if e != ok {
                    return Err(format!("frame {i}: WebPMuxPushFrame {e:?}"));
                }
            }
            let mut data = w::WebPData::default();
            let e = w::WebPMuxAssemble(mux, &mut data);
            if e != ok {
                return Err(format!("WebPMuxAssemble {e:?}"));
            }
            let v = std::slice::from_raw_parts(data.bytes, data.size).to_vec();
            w::WebPDataClear(&mut data);
            Ok(v)
        })();
        w::WebPMuxDelete(mux);
        res
    }
}

/// Decodes an animated WebP into full canvases (RGBA, not premultiplied) with each frame's end
/// timestamp in ms. For tests and the benchmark.
pub fn decode_anim(b: &[u8]) -> Result<(usize, usize, Vec<(Vec<u8>, u32)>), String> {
    decode_anim_frames(b, usize::MAX)
}

/// [decode_anim] for at most the first [max] canvases (the validator's first-frame check).
pub fn decode_anim_frames(b: &[u8], max: usize) -> Result<(usize, usize, Vec<(Vec<u8>, u32)>), String> {
    unsafe {
        let mut opts: w::WebPAnimDecoderOptions = std::mem::zeroed();
        if w::WebPAnimDecoderOptionsInit(&mut opts) == 0 {
            return Err("decoder version mismatch".into());
        }
        opts.color_mode = w::WEBP_CSP_MODE::MODE_RGBA;
        opts.use_threads = 0;
        let data = w::WebPData { bytes: b.as_ptr(), size: b.len() };
        let dec = w::WebPAnimDecoderNew(&data, &opts);
        if dec.is_null() {
            return Err("not a decodable animated WebP".into());
        }
        let mut info = w::WebPAnimInfo::default();
        if w::WebPAnimDecoderGetInfo(dec, &mut info) == 0 {
            w::WebPAnimDecoderDelete(dec);
            return Err("cannot read animation info".into());
        }
        let (cw, ch) = (info.canvas_width as usize, info.canvas_height as usize);
        let mut out = vec![];
        while out.len() < max && w::WebPAnimDecoderHasMoreFrames(dec) != 0 {
            let mut buf: *mut u8 = std::ptr::null_mut();
            let mut ts: i32 = 0;
            if w::WebPAnimDecoderGetNext(dec, &mut buf, &mut ts) == 0 {
                w::WebPAnimDecoderDelete(dec);
                return Err("frame decode failed".into());
            }
            out.push((std::slice::from_raw_parts(buf, cw * ch * 4).to_vec(), ts as u32));
        }
        w::WebPAnimDecoderDelete(dec);
        Ok((cw, ch, out))
    }
}

// ---------------------------------------------------------------- the encoder

struct Source<'a> {
    clip: &'a Clip<'a>,
    detail: u32,
    mark: Option<u8>,
}

impl Source<'_> {
    /// Pixels of output frame `k` (source frame `src`): softened, and the first frame marked.
    fn pixels(&self, src: usize, k: usize) -> Cow<'_, [u8]> {
        let f = self.clip.frames[src];
        let mut px: Cow<[u8]> = if self.detail < 512 { Cow::Owned(soften(f, self.clip.w, self.clip.h, self.detail)) } else { Cow::Borrowed(f) };
        if k == 0 {
            if let Some(a) = self.mark {
                px.to_mut()[3] = a;
            }
        }
        px
    }
}

struct Encoded {
    k: usize,
    src: usize,
    plan: Plan,
    dur_ms: u32,
    q: f32,
    webp: Vec<u8>,
}

struct Fit {
    frames: Vec<Encoded>,
    bytes: Vec<u8>,
}

#[derive(Debug)]
enum FitErr {
    TooBig,
    Other(String),
}

impl From<String> for FitErr {
    fn from(s: String) -> Self {
        FitErr::Other(s)
    }
}

struct Ctx<'a> {
    opts: &'a Options,
    t: Timings,
    group: usize,
}

impl Ctx<'_> {
    /// Predicted file size at `q`: the first frame plus the mean of a spread of delta frames
    /// (each planned against the frame before it) times the frame count.
    fn predict(&mut self, src: &Source, slots: &[Slot], q: f32) -> Result<f64, String> {
        if is_cancelled(self.opts.token) {
            return Err("cancelled".into());
        }
        let t0 = Instant::now();
        let (w, h) = (src.clip.w, src.clip.h);
        let n = slots.len();
        let mut ks: Vec<usize> = vec![0];
        if n > 1 {
            let m = (PROBES - 1).min(n - 1);
            for i in 0..m {
                ks.push(1 + (i * (n - 1)) / m);
            }
            ks.dedup();
        }
        let tl = tol(q) * self.opts.tol_scale;
        let method = self.opts.method;
        let costs: Vec<Result<usize, String>> = ks
            .par_iter()
            .map(|&k| {
                let cur = src.pixels(slots[k].src, k);
                if k == 0 {
                    return encode_rgba(&cur, w, h, q, method).map(|b| mux_cost(&b));
                }
                let mut canvas = src.pixels(slots[k - 1].src, k - 1).into_owned();
                match plan_frame(&cur, &mut canvas, w, h, tl) {
                    None => Ok(0),
                    Some(p) => encode_rgba(&extract(&cur, w, &p), p.w, p.h, q, method).map(|b| mux_cost(&b)),
                }
            })
            .collect();
        self.t.frame_encodes += ks.len() as u32;
        let costs: Vec<usize> = costs.into_iter().collect::<Result<_, _>>()?;
        let first = costs[0] as f64;
        let rest = if costs.len() > 1 { costs[1..].iter().sum::<usize>() as f64 / (costs.len() - 1) as f64 } else { 0.0 };
        self.t.probe_ms += t0.elapsed().as_millis() as u64;
        Ok(FILE_OVERHEAD as f64 + first + rest * (n - 1) as f64)
    }

    /// The q predicted to fill 97 % of the budget: probe q 90, then a prior-slope step, then a
    /// secant step. Returns (q, slope).
    fn fit_q(&mut self, src: &Source, slots: &[Slot]) -> Result<(f32, f32), String> {
        let target = 0.97 * self.opts.max_bytes as f64;
        let s0 = self.predict(src, slots, Q_MAX)?;
        if s0 <= target {
            return Ok((Q_MAX, PRIOR_SLOPE));
        }
        let q1 = (Q_MAX - (s0 / target).ln() as f32 / PRIOR_SLOPE).clamp(0.0, Q_MAX - 5.0);
        let s1 = self.predict(src, slots, q1)?;
        Ok(secant_q(Q_MAX, s0, q1, s1, target))
    }

    /// Full encode of `slots` starting at `q0`, re-aiming q after each group, then shrinking the
    /// largest frames until the file fits.
    fn encode(&mut self, src: &Source, slots: &[Slot], q0: f32, slope: f32) -> Result<Fit, FitErr> {
        let t0 = Instant::now();
        self.t.fits += 1;
        let (w, h) = (src.clip.w, src.clip.h);
        let max = self.opts.max_bytes as f64;
        let n = slots.len();
        let method = self.opts.method;
        let mut canvas = vec![0u8; w * h * 4];
        let mut done: Vec<Encoded> = Vec::new();
        let mut spent = FILE_OVERHEAD as f64;
        let mut q = q0;
        let mut i = 0;
        while i < n {
            if is_cancelled(self.opts.token) {
                return Err(FitErr::Other("cancelled".into()));
            }
            let end = (i + self.group).min(n);
            let pix: Vec<Cow<[u8]>> = (i..end).into_par_iter().map(|k| src.pixels(slots[k].src, k)).collect();
            let tl = tol(q) * self.opts.tol_scale;
            let mut todo: Vec<(usize, Plan, Vec<u8>)> = Vec::new();
            for k in i..end {
                let cur = &pix[k - i];
                let plan = if k == 0 {
                    canvas.copy_from_slice(cur);
                    Some(Plan::full(w, h))
                } else {
                    plan_frame(cur, &mut canvas, w, h, tl)
                };
                // No plan: nothing changed, the previous frame lasts longer (durations below).
                if let Some(p) = plan {
                    let patch = extract(cur, w, &p);
                    todo.push((k, p, patch));
                }
            }
            drop(pix);
            let enc: Vec<Result<Vec<u8>, String>> = todo.par_iter().map(|(_, p, px)| encode_rgba(px, p.w, p.h, q, method)).collect();
            self.t.frame_encodes += todo.len() as u32;
            let mut group_cost = 0usize;
            let mut first_cost = 0usize;
            for ((k, plan, _), webp) in todo.into_iter().zip(enc) {
                let webp = webp?;
                let c = mux_cost(&webp);
                group_cost += c;
                if k == 0 {
                    first_cost = c;
                }
                done.push(Encoded { k, src: slots[k].src, plan, dur_ms: 0, q, webp });
            }
            spent += group_cost as f64;
            let left = n - end;
            if left > 0 {
                let counted = (end - i) - usize::from(i == 0);
                let per = if counted > 0 { (group_cost - first_cost) as f64 / counted as f64 } else { 0.0 };
                q = adjust_q(q, slope, max * 0.985 - spent, per * left as f64);
            }
            i = end;
        }
        // Durations: each output frame lasts until the next changed slot.
        for j in 0..done.len() {
            let from = done[j].k;
            let to = if j + 1 < done.len() { done[j + 1].k } else { n };
            done[j].dur_ms = slots[from..to].iter().map(|s| s.dur_ms).sum();
        }
        // A still clip gives one frame: WhatsApp wants two. Repeat its first block for half the time.
        if done.len() == 1 {
            let d = done[0].dur_ms;
            let first_half = (d / 2).max(8);
            done[0].dur_ms = first_half;
            let plan = Plan { x: 0, y: 0, w: BLOCK.min(w), h: BLOCK.min(h), blend: false, changed: vec![true] };
            let px = extract(&src.pixels(slots[0].src, 0), w, &plan);
            let webp = encode_rgba(&px, plan.w, plan.h, done[0].q, method)?;
            done.push(Encoded { k: 0, src: slots[0].src, plan, dur_ms: d - first_half, q: done[0].q, webp });
        }
        // Shrink: the largest quarter of the frames lose 8 q until the file fits.
        loop {
            let mux: Vec<MuxFrame> = done.iter().map(|e| MuxFrame { webp: &e.webp, x: e.plan.x, y: e.plan.y, dur_ms: e.dur_ms, blend: e.plan.blend }).collect();
            let bytes = assemble(w, h, &mux)?;
            if bytes.len() <= self.opts.max_bytes {
                self.t.encode_ms += t0.elapsed().as_millis() as u64;
                return Ok(Fit { frames: done, bytes });
            }
            let mut idx: Vec<usize> = (0..done.len()).filter(|&j| done[j].q > 0.0).collect();
            if idx.is_empty() {
                self.t.encode_ms += t0.elapsed().as_millis() as u64;
                return Err(FitErr::TooBig);
            }
            idx.sort_by_key(|&j| std::cmp::Reverse(done[j].webp.len()));
            idx.truncate(done.len().div_ceil(4).max(1));
            let redo: Vec<(usize, Result<Vec<u8>, String>, f32)> = idx
                .par_iter()
                .map(|&j| {
                    let e = &done[j];
                    let q = (e.q - 8.0).max(0.0);
                    let px = extract(&src.pixels(e.src, e.k), w, &e.plan);
                    (j, encode_rgba(&px, e.plan.w, e.plan.h, q, method), q)
                })
                .collect();
            self.t.frame_encodes += redo.len() as u32;
            for (j, webp, q) in redo {
                done[j].webp = webp?;
                done[j].q = q;
            }
        }
    }

    /// The first encode can miss: groups that overspend push later ones (and the shrink loop)
    /// far down, leaving budget unused. One more pass at a single q aimed from the real result;
    /// kept only when its quality is higher.
    fn encode_refined(&mut self, src: &Source, slots: &[Slot], q: f32, slope: f32) -> Result<Fit, FitErr> {
        let fit = self.encode(src, slots, q, slope)?;
        let (mq, _) = q_stats(&fit.frames);
        let max = self.opts.max_bytes as f64;
        let size = fit.bytes.len() as f64;
        if let Some(q2) = refine_q(mq, size, max, slope) {
            if let Ok(g) = self.encode(src, slots, q2, slope) {
                if q_stats(&g.frames).0 > mq {
                    return Ok(g);
                }
            }
        }
        Ok(fit)
    }

    /// Fit at one fps: the first detail level whose predicted q reaches the soft threshold (the
    /// last level whatever its q), then one encode.
    fn at_fps(&mut self, clip: &Clip, fps: f32) -> Result<(Fit, f32, u32), FitErr> {
        let slots = schedule(&clip.ts_ms, clip.end_ms, fps);
        let mut last_err = FitErr::TooBig;
        for (bi, &detail) in DETAILS.iter().enumerate() {
            let last = bi + 1 == DETAILS.len();
            let src = Source { clip, detail, mark: self.opts.mark_alpha };
            let (q, slope) = self.fit_q(&src, &slots)?;
            if q < self.opts.soft_q && !last {
                continue;
            }
            // Hopeless even at q 0: don't spend a full encode finding out.
            if q < 0.5 && self.predict(&src, &slots, 0.0)? > 1.1 * self.opts.max_bytes as f64 {
                continue;
            }
            // The probes chose this level; one encode (plus at most one refinement), no cascade
            // of full encodes per level (that took 7-9 s for a 10 s clip on the host).
            match self.encode_refined(&src, &slots, q, slope) {
                Ok(f) => return Ok((f, fps, detail)),
                Err(FitErr::TooBig) => last_err = FitErr::TooBig,
                Err(e) => return Err(e),
            }
        }
        Err(last_err)
    }
}

fn q_stats(frames: &[Encoded]) -> (f32, f32) {
    let total: u64 = frames.iter().map(|e| e.dur_ms as u64).sum();
    let mean = frames.iter().map(|e| e.q as f64 * e.dur_ms as f64).sum::<f64>() / total.max(1) as f64;
    let min = frames.iter().map(|e| e.q).fold(f32::MAX, f32::min);
    (mean as f32, min)
}

/// Source fps from the clip's timestamps.
pub fn source_fps(clip: &Clip) -> f32 {
    if clip.ts_ms.len() < 2 {
        return 25.0;
    }
    let span = (clip.ts_ms[clip.ts_ms.len() - 1] - clip.ts_ms[0]) as f32;
    if span <= 0.0 {
        25.0
    } else {
        (clip.ts_ms.len() - 1) as f32 * 1000.0 / span
    }
}

/// Encodes `clip` as an animated WebP within `opts.max_bytes`.
pub fn encode(clip: &Clip, opts: &Options) -> Result<Output, String> {
    if clip.frames.is_empty() || clip.w == 0 || clip.h == 0 {
        return Err("no frames".into());
    }
    if let Mode::Fps(f) = opts.mode {
        if !(1.0..=60.0).contains(&f) {
            return Err(format!("fps {f} out of range 1-60"));
        }
    }
    if opts.auto_fps.iter().any(|f| !(1.0..=60.0).contains(f)) || opts.max_bytes < 1024 {
        return Err("bad auto fps list or byte budget".into());
    }
    if clip.frames.len() > MAX_FRAMES || clip.end_ms > MAX_MS {
        return Err(format!("clip too long: {} frames, {} ms (max {MAX_FRAMES}, {MAX_MS} ms)", clip.frames.len(), clip.end_ms));
    }
    if clip.frames.iter().any(|f| f.len() != clip.w * clip.h * 4) || clip.ts_ms.len() != clip.frames.len() {
        return Err("frame buffers don't match the size".into());
    }
    let threads = if opts.threads == 0 { std::thread::available_parallelism().map(|n| n.get()).unwrap_or(4) } else { opts.threads };
    let nice = opts.nice;
    let pool = rayon::ThreadPoolBuilder::new()
        .num_threads(threads)
        .start_handler(move |_| {
            // who = 0: the calling thread (Linux threads carry their own nice value).
            #[cfg(any(target_os = "linux", target_os = "android"))]
            if let Some(n) = nice {
                unsafe { libc::setpriority(libc::PRIO_PROCESS, 0, n.clamp(0, 19)) };
            }
        })
        .build()
        .map_err(|e| e.to_string())?;
    let t0 = Instant::now();
    let mut cx = Ctx { opts, t: Timings::default(), group: (2 * threads).max(12) };
    let res = pool.install(|| -> Result<(Fit, f32, u32), FitErr> {
        match opts.mode {
            Mode::Fps(f) => cx.at_fps(clip, f),
            Mode::Auto => {
                let sfps = source_fps(clip);
                let mut cands: Vec<f32> = if opts.auto_fps.is_empty() {
                    FRAME_STEPS.iter().map(|s| sfps / s).filter(|f| *f >= MIN_FPS - 0.01).collect()
                } else {
                    opts.auto_fps.iter().copied().filter(|f| *f <= sfps + 0.01).collect()
                };
                if cands.is_empty() {
                    cands.push(sfps.min(MIN_FPS));
                }
                cands.sort_by(|a, b| b.total_cmp(a));
                let lowest = *cands.last().unwrap();
                for &f in &cands {
                    if f == lowest {
                        break;
                    }
                    let slots = schedule(&clip.ts_ms, clip.end_ms, f);
                    let src = Source { clip, detail: 512, mark: opts.mark_alpha };
                    let (q, slope) = cx.fit_q(&src, &slots)?;
                    if q < q_floor(f) {
                        continue;
                    }
                    match cx.encode_refined(&src, &slots, q, slope) {
                        Ok(fit) if q_stats(&fit.frames).0 >= q_floor(f) - 5.0 => return Ok((fit, f, 0)),
                        Ok(_) | Err(FitErr::TooBig) => continue,
                        Err(e) => return Err(e),
                    }
                }
                cx.at_fps(clip, lowest)
            }
        }
    });
    forget_token(opts.token);
    let (fit, fps, detail) = match res {
        Ok(r) => r,
        Err(FitErr::TooBig) => return Err(format!("does not fit {} KB even with the softest picture", opts.max_bytes / 1024)),
        Err(FitErr::Other(e)) => return Err(e),
    };
    let (q, q_min) = q_stats(&fit.frames);
    cx.t.total_ms = t0.elapsed().as_millis() as u64;
    Ok(Output {
        size: fit.bytes.len(),
        duration_ms: fit.frames.iter().map(|e| e.dur_ms).sum(),
        frame_count: fit.frames.len(),
        bytes: fit.bytes,
        fps,
        q,
        q_min,
        detail,
        timings: cx.t,
    })
}

/// JNI / dispatch arguments.
#[derive(Debug, Deserialize)]
pub struct Args {
    pub raw_path: String,
    pub out_path: String,
    pub w: usize,
    pub h: usize,
    pub frame_count: usize,
    pub frame_ms: f64,
    /// Clip length; default `frame_count × frame_ms`.
    pub end_ms: Option<u32>,
    pub max_bytes: Option<usize>,
    /// `null` = auto.
    pub fps: Option<f32>,
    #[serde(default)]
    pub auto_fps: Vec<f32>,
    #[serde(default)]
    pub threads: usize,
    pub method: Option<i32>,
    pub mark_alpha: Option<u8>,
    pub soft_q: Option<f32>,
    /// See [`Options::token`] / [`Options::nice`].
    pub token: Option<u64>,
    pub nice: Option<i32>,
    pub tol_scale: Option<f32>,
}

/// Reads a raw RGBA file (mmapped, never copied whole), encodes and writes `out_path`.
pub fn encode_file(a: &Args) -> Result<Output, String> {
    let f = std::fs::File::open(&a.raw_path).map_err(|e| format!("cannot open frames: {e}"))?;
    let map = unsafe { memmap2::Mmap::map(&f) }.map_err(|e| format!("cannot map frames: {e}"))?;
    if a.w == 0 || a.h == 0 || a.w > 4096 || a.h > 4096 || !(a.frame_ms.is_finite() && a.frame_ms >= 1.0 && a.frame_ms <= 1000.0) {
        return Err(format!("bad frame geometry {}x{} / {} ms", a.w, a.h, a.frame_ms));
    }
    let fsz = a.w * a.h * 4;
    if a.frame_count == 0 || map.len() / fsz < a.frame_count {
        return Err(format!("frames file has {} bytes, expected {} frames of {}x{}", map.len(), a.frame_count, a.w, a.h));
    }
    let n = a.frame_count.min(MAX_FRAMES);
    let clip = Clip {
        w: a.w,
        h: a.h,
        frames: (0..n).map(|i| &map[i * fsz..(i + 1) * fsz]).collect(),
        ts_ms: (0..n).map(|i| (i as f64 * a.frame_ms).round() as u32).collect(),
        end_ms: a.end_ms.unwrap_or((a.frame_count as f64 * a.frame_ms).round() as u32).min(MAX_MS),
    };
    let opts = Options {
        max_bytes: a.max_bytes.unwrap_or(500 * 1024),
        mode: a.fps.map(Mode::Fps).unwrap_or(Mode::Auto),
        auto_fps: a.auto_fps.clone(),
        threads: a.threads,
        method: a.method.unwrap_or(4),
        mark_alpha: a.mark_alpha,
        soft_q: a.soft_q.unwrap_or(Q_SOFT).clamp(0.0, Q_MAX),
        token: a.token,
        nice: a.nice,
        tol_scale: a.tol_scale.unwrap_or(1.0).clamp(0.0, 4.0),
    };
    let out = encode(&clip, &opts)?;
    std::fs::write(&a.out_path, &out.bytes).map_err(|e| format!("cannot write sticker: {e}"))?;
    Ok(out)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn frame(w: usize, h: usize, f: impl Fn(usize, usize) -> [u8; 4]) -> Vec<u8> {
        let mut v = vec![0u8; w * h * 4];
        for y in 0..h {
            for x in 0..w {
                v[(y * w + x) * 4..(y * w + x) * 4 + 4].copy_from_slice(&f(x, y));
            }
        }
        v
    }

    /// Deterministic noise in -n..=n.
    fn noise(x: usize, y: usize, t: usize, n: i32) -> i32 {
        let mut s = (x as u32).wrapping_mul(73856093) ^ (y as u32).wrapping_mul(19349663) ^ (t as u32).wrapping_mul(83492791);
        s ^= s >> 13;
        s = s.wrapping_mul(0x5bd1e995);
        s ^= s >> 15;
        (s % (2 * n as u32 + 1)) as i32 - n
    }

    fn scene(w: usize, h: usize, t: usize, noisy: i32) -> Vec<u8> {
        // Gradient background, a moving square, a rounded transparent corner region.
        frame(w, h, |x, y| {
            let r = 12i32;
            let (cx, cy) = (x.min(w - 1 - x) as i32, y.min(h - 1 - y) as i32);
            if cx < r && cy < r && (r - cx) * (r - cx) + (r - cy) * (r - cy) > r * r {
                return [0, 0, 0, 0];
            }
            let a = if cx < r && cy < r && (r - cx) * (r - cx) + (r - cy) * (r - cy) > (r - 2) * (r - 2) { 128 } else { 255 };
            let bx = 20 + t * 6;
            let inside = x >= bx && x < bx + 40 && (40..80).contains(&y);
            let base = if inside { [230, 40, 40] } else { [(x * 255 / w) as u8, (y * 255 / h) as u8, 120] };
            let n = if noisy > 0 { noise(x, y, t, noisy) } else { 0 };
            [(base[0] as i32 + n).clamp(0, 255) as u8, (base[1] as i32 + n).clamp(0, 255) as u8, (base[2] as i32 + n).clamp(0, 255) as u8, a]
        })
    }

    fn psnr(a: &[u8], b: &[u8]) -> f64 {
        // over a grey background, so alpha counts
        let mut se = 0f64;
        for (p, q) in a.chunks_exact(4).zip(b.chunks_exact(4)) {
            for c in 0..3 {
                let fa = (p[c] as f64 * p[3] as f64 + 128.0 * (255.0 - p[3] as f64)) / 255.0;
                let fb = (q[c] as f64 * q[3] as f64 + 128.0 * (255.0 - q[3] as f64)) / 255.0;
                se += (fa - fb) * (fa - fb);
            }
        }
        let mse = se / (a.len() / 4 * 3) as f64;
        10.0 * (255.0 * 255.0 / mse.max(1e-9)).log10()
    }

    #[test]
    fn tolerance_curve() {
        assert_eq!(tol(100.0), 2.0);
        assert_eq!(tol(0.0), 12.0);
        assert_eq!(tol(50.0), 5.0);
        assert!(tol(90.0) <= tol(40.0));
    }

    #[test]
    fn block_diff() {
        let (w, h) = (64, 32);
        let a = frame(w, h, |x, y| [(x * 3) as u8, (y * 5) as u8, 10, 255]);
        // Noise of ±2 stays under the tolerance of q50 (5).
        let b = frame(w, h, |x, y| {
            let n = noise(x, y, 1, 2);
            [((x * 3) as i32 + n).clamp(0, 255) as u8, ((y * 5) as i32 + n).clamp(0, 255) as u8, (10 + n).clamp(0, 255) as u8, 255]
        });
        for by in 0..2 {
            for bx in 0..4 {
                assert!(!block_changed(&b, &a, w, h, bx, by, tol(50.0)));
            }
        }
        // A small sharp change (5 pixels) in one block is caught even though the mean is low.
        let mut d = a.clone();
        for i in 0..5 {
            let p = ((3 + i) * w + 40) * 4;
            d[p] = d[p].wrapping_add(200);
        }
        assert!(block_changed(&d, &a, w, h, 2, 0, tol(50.0)));
        assert!(!block_changed(&d, &a, w, h, 1, 0, tol(50.0)));
        // An alpha change counts.
        let mut e = a.clone();
        for y in 16..32 {
            for x in 0..16 {
                e[(y * w + x) * 4 + 3] = 0;
            }
        }
        assert!(block_changed(&e, &a, w, h, 0, 1, tol(90.0)));
    }

    #[test]
    fn rect_merge_and_blend() {
        let (w, h) = (128, 64);
        let a = frame(w, h, |_, _| [50, 60, 70, 255]);
        let mut canvas = a.clone();
        // Change blocks (1,0) and (4,2) → rect covers blocks x 1..=4, y 0..=2 (but h=64 → 4 rows).
        let mut b = a.clone();
        for (bx, by) in [(1usize, 0usize), (4, 2)] {
            for y in by * 16..by * 16 + 16 {
                for x in bx * 16..bx * 16 + 16 {
                    b[(y * w + x) * 4] = 250;
                }
            }
        }
        let p = plan_frame(&b, &mut canvas, w, h, tol(75.0)).unwrap();
        assert_eq!((p.x, p.y, p.w, p.h), (16, 0, 64, 48));
        assert_eq!(p.changed.len(), 4 * 3);
        assert_eq!(p.changed.iter().filter(|c| **c).count(), 2);
        assert!(p.blend, "2 of 12 blocks changed and all opaque: blend");
        assert_eq!(p.x % 2, 0);
        // Canvas took only the changed blocks.
        assert_eq!(canvas, b);
        // Patch: unchanged blocks transparent, changed ones carry the pixels.
        let px = extract(&b, w, &p);
        assert_eq!(&px[0..4], &[250, 60, 70, 255]);
        assert_eq!(px[(0 * p.w + 16) * 4 + 3], 0);
        // Same frame again: nothing changed.
        assert!(plan_frame(&b, &mut canvas, w, h, tol(75.0)).is_none());
        // Semi-transparent changed pixels over a visible canvas: no blend.
        let mut c = b.clone();
        for y in 0..16 {
            for x in 0..16 {
                c[(y * w + x) * 4..(y * w + x) * 4 + 4].copy_from_slice(&[0, 0, 0, 100]);
            }
        }
        let p = plan_frame(&c, &mut canvas, w, h, tol(75.0)).unwrap();
        assert!(!p.blend);
    }

    #[test]
    fn durations_and_schedule() {
        // 25 fps source, 10 s; at 15 fps the durations must add up to exactly 10 000 ms.
        let ts: Vec<u32> = (0..250).map(|i| i * 40).collect();
        for fps in [25.0, 20.0, 15.0, 12.0, 10.0, 16.7] {
            let s = schedule(&ts, 10_000, fps);
            assert_eq!(s.iter().map(|x| x.dur_ms).sum::<u32>(), 10_000, "{fps}");
            assert!(s.iter().all(|x| x.dur_ms >= 8));
        }
        let s = schedule(&ts, 10_000, 10.0);
        assert_eq!(s.len(), 100);
        // 100 ms lies between source frames at 80 and 120 ms: a tie takes the later one.
        assert_eq!(s[1].src, 3);
        assert_eq!(s[5].src, 13);
    }

    #[test]
    fn q_interpolation_and_budget() {
        // size = e^(10 + 0.03 q): the secant step hits the target exactly.
        let s = |q: f32| (10.0 + 0.03 * q as f64).exp();
        let target = s(55.0);
        let (q, slope) = secant_q(90.0, s(90.0), 60.0, s(60.0), target);
        assert!((q - 55.0).abs() < 0.01, "{q}");
        assert!((slope - 0.03).abs() < 1e-4);
        assert_eq!(secant_q(90.0, s(90.0), 60.0, s(60.0), s(200.0)).0, Q_MAX);
        // Budget correction: overspending lowers q (at most 12), underspending raises it (at most 3).
        assert_eq!(adjust_q(50.0, 0.03, 100.0, 1e6), 38.0);
        assert_eq!(adjust_q(50.0, 0.03, 1e6, 100.0), 53.0);
        assert_eq!(adjust_q(50.0, 0.03, -5.0, 100.0), 38.0);
        let q = adjust_q(50.0, 0.03, 1000.0, 1100.0);
        assert!(q < 50.0 && q > 45.0);
    }

    #[test]
    fn refine_only_when_it_helps() {
        // Used 80 % of the budget: aim higher.
        let q = refine_q(15.0, 400_000.0, 512_000.0, 0.03).unwrap();
        assert!(q > 20.0 && q <= Q_MAX, "{q}");
        // Full: keep, even if uneven.
        assert_eq!(refine_q(40.0, 500_000.0, 512_000.0, 0.03), None);
        // Already at the top.
        assert_eq!(refine_q(Q_MAX, 100_000.0, 512_000.0, 0.03), None);
    }

    #[test]
    fn cancel_stops_an_encode() {
        let (w, h) = (64, 64);
        let frames: Vec<Vec<u8>> = (0..10).map(|t| scene(w, h, t, 0)).collect();
        let clip = Clip { w, h, frames: frames.iter().map(|v| v.as_slice()).collect(), ts_ms: (0..10).map(|i| i * 40).collect(), end_ms: 400 };
        cancel(777);
        let e = encode(&clip, &Options { mode: Mode::Fps(25.0), token: Some(777), ..Default::default() }).unwrap_err();
        assert_eq!(e, "cancelled");
        // The token is forgotten afterwards: the same token encodes again.
        assert!(encode(&clip, &Options { mode: Mode::Fps(25.0), token: Some(777), nice: Some(5), ..Default::default() }).is_ok());
    }

    #[test]
    fn single_frame_duplicated() {
        let (w, h) = (64, 64);
        let f = scene(w, h, 0, 0);
        let clip = Clip { w, h, frames: vec![&f; 20], ts_ms: (0..20).map(|i| i * 40).collect(), end_ms: 800 };
        let out = encode(&clip, &Options { mode: Mode::Fps(25.0), ..Default::default() }).unwrap();
        assert_eq!(out.frame_count, 2);
        assert_eq!(out.duration_ms, 800);
        let (_, _, frames) = decode_anim(&out.bytes).unwrap();
        assert_eq!(frames.len(), 2);
        let (p0, p1) = (psnr(&frames[0].0, &f), psnr(&frames[1].0, &f));
        assert!(p1 > 30.0 && (p0 - p1).abs() < 1.0, "{p0} {p1} q{}", out.q);
    }

    #[test]
    fn mark_makes_files_distinct() {
        let (w, h) = (64, 64);
        let f = scene(w, h, 0, 0);
        let clip = Clip { w, h, frames: vec![&f; 10], ts_ms: (0..10).map(|i| i * 40).collect(), end_ms: 400 };
        let a = encode(&clip, &Options { mode: Mode::Fps(25.0), mark_alpha: Some(5), ..Default::default() }).unwrap();
        let b = encode(&clip, &Options { mode: Mode::Fps(25.0), mark_alpha: Some(4), ..Default::default() }).unwrap();
        assert_ne!(a.bytes, b.bytes);
    }

    /// Decode-back: every source timestamp's canvas matches the source frame.
    #[test]
    fn decode_back_matches_source() {
        let (w, h) = (160, 128);
        for noisy in [0, 2] {
            let frames: Vec<Vec<u8>> = (0..25).map(|t| scene(w, h, t / 2, noisy)).collect();
            let clip = Clip { w, h, frames: frames.iter().map(|v| v.as_slice()).collect(), ts_ms: (0..25).map(|i| i * 40).collect(), end_ms: 1000 };
            for fps in [25.0, 12.0] {
                let out = encode(&clip, &Options { mode: Mode::Fps(fps), ..Default::default() }).unwrap();
                assert_eq!(out.duration_ms, 1000);
                assert!(out.frame_count < 25, "static frames merged: {}", out.frame_count);
                let (cw, ch, dec) = decode_anim(&out.bytes).unwrap();
                assert_eq!((cw, ch), (w, h));
                let slots = schedule(&clip.ts_ms, 1000, fps);
                for s in &slots {
                    let shown = dec.iter().find(|(_, end)| *end > s.start_ms).unwrap();
                    let p = psnr(&shown.0, &frames[s.src]);
                    assert!(p > 30.0, "fps {fps} noisy {noisy} at {} ms: psnr {p:.1}", s.start_ms);
                }
            }
        }
    }

    #[test]
    fn fits_a_tight_budget() {
        let (w, h) = (128, 128);
        let frames: Vec<Vec<u8>> = (0..50).map(|t| scene(w, h, t % 15, 20)).collect();
        let clip = Clip { w, h, frames: frames.iter().map(|v| v.as_slice()).collect(), ts_ms: (0..50).map(|i| i * 40).collect(), end_ms: 2000 };
        let out = encode(&clip, &Options { max_bytes: 40 * 1024, mode: Mode::Fps(25.0), ..Default::default() }).unwrap();
        assert!(out.size <= 40 * 1024);
        let auto = encode(&clip, &Options { max_bytes: 40 * 1024, mode: Mode::Auto, auto_fps: vec![25.0, 20.0, 15.0, 12.0, 10.0], ..Default::default() }).unwrap();
        assert!(auto.size <= 40 * 1024 && auto.fps >= 10.0);
    }

    #[test]
    fn soften_keeps_alpha_and_flat_areas() {
        let (w, h) = (32, 32);
        let f = frame(w, h, |x, _| if x < 8 { [0, 0, 0, 0] } else { [200, 100, 50, 255] });
        let s = soften(&f, w, h, 256);
        for i in 0..w * h {
            assert_eq!(s[i * 4 + 3], f[i * 4 + 3]);
        }
        // The transparent black doesn't bleed into the opaque edge.
        assert_eq!(&s[(5 * w + 8) * 4..(5 * w + 8) * 4 + 3], &[200, 100, 50]);
    }
}
