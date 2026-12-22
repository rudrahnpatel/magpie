//! Finds where a sticker's sound sits in the video it came from.
//!
//! Stickers made before edit projects didn't keep their clip range, but their sound is an exact
//! slice of the video's. Both come in as mono PCM; the slice was loudness-normalised (a slowly
//! moving gain) and went through Opus, so both are brought to an even level first
//! ([`even_out`]), then compared at every position by normalised cross-correlation (FFT,
//! overlap-save, so memory doesn't grow with the video).
//!
//! The answer is only `confident` when the best place is a good match *and* clearly better than
//! every other place: a looped song matches equally well at each repeat, and then the picture
//! the sticker showed can't be known.

use serde::Serialize;

/// Below this the sound isn't in the video.
pub const MIN_SCORE: f32 = 0.5;
/// How much better than the runner-up the best place must be.
pub const MIN_MARGIN: f32 = 0.15;
/// Places this close to the best one are the same place.
const SAME_PLACE_S: f64 = 0.25;
/// Shorter slices say too little.
const MIN_CLIP_S: f64 = 0.3;

#[derive(Debug, Clone, Serialize, PartialEq)]
pub struct Match {
    pub start_s: f64,
    /// 0..1, how alike the slice and this place are.
    pub score: f32,
    /// The best score anywhere else.
    pub runner_up: f32,
    pub confident: bool,
}

pub fn read_pcm(path: &std::path::Path) -> std::io::Result<Vec<f32>> {
    Ok(std::fs::read(path)?.chunks_exact(2).map(|b| i16::from_le_bytes([b[0], b[1]]) as f32 / 32768.0).collect())
}

/// Removes the level: first difference (evens out the spectrum), then each sample over the RMS
/// of the 0.2 s around it. Near-silence stays near zero instead of becoming loud noise.
fn even_out(x: &[f32], rate: u32) -> Vec<f32> {
    let d: Vec<f32> = std::iter::once(0.0).chain(x.windows(2).map(|w| w[1] - w[0])).take(x.len()).collect();
    let half = (rate as usize / 10).max(1);
    let mut sum = vec![0f64; d.len() + 1];
    for (i, v) in d.iter().enumerate() {
        sum[i + 1] = sum[i] + (*v as f64) * (*v as f64);
    }
    (0..d.len())
        .map(|i| {
            let (a, b) = (i.saturating_sub(half), (i + half + 1).min(d.len()));
            let rms = ((sum[b] - sum[a]) / (b - a) as f64).max(0.0).sqrt() as f32;
            d[i] / (rms + 3e-4)
        })
        .collect()
}

/// In-place radix-2 FFT of (re, im) pairs; `inv` leaves the result unscaled.
fn fft(a: &mut [(f64, f64)], inv: bool) {
    let n = a.len();
    debug_assert!(n.is_power_of_two());
    let mut j = 0;
    for i in 1..n {
        let mut bit = n >> 1;
        while j & bit != 0 {
            j ^= bit;
            bit >>= 1;
        }
        j |= bit;
        if i < j {
            a.swap(i, j);
        }
    }
    let sign = if inv { 1.0 } else { -1.0 };
    let roots: Vec<(f64, f64)> = (0..n / 2)
        .map(|k| {
            let t = sign * 2.0 * std::f64::consts::PI * k as f64 / n as f64;
            (t.cos(), t.sin())
        })
        .collect();
    let mut len = 2;
    while len <= n {
        let step = n / len;
        for block in a.chunks_exact_mut(len) {
            let (lo, hi) = block.split_at_mut(len / 2);
            for k in 0..len / 2 {
                let w = roots[k * step];
                let v = (hi[k].0 * w.0 - hi[k].1 * w.1, hi[k].0 * w.1 + hi[k].1 * w.0);
                hi[k] = (lo[k].0 - v.0, lo[k].1 - v.1);
                lo[k] = (lo[k].0 + v.0, lo[k].1 + v.1);
            }
        }
        len *= 2;
    }
}

/// Normalised cross-correlation of `clip` with every full-length window of `full`.
fn correlate(full: &[f32], clip: &[f32]) -> Vec<f32> {
    let (n, m) = (full.len(), clip.len());
    let lags = n - m + 1;
    let size = (2 * m).next_power_of_two().max(1 << 15);
    let hop = size - m + 1;
    let mut c: Vec<(f64, f64)> = (0..size).map(|i| (clip.get(i).copied().unwrap_or(0.0) as f64, 0.0)).collect();
    fft(&mut c, false);
    let clip_energy: f64 = clip.iter().map(|v| (*v as f64).powi(2)).sum();
    let mut energy = vec![0f64; n + 1];
    for (i, v) in full.iter().enumerate() {
        energy[i + 1] = energy[i] + (*v as f64).powi(2);
    }
    let mut out = Vec::with_capacity(lags);
    let mut at = 0;
    while at < lags {
        let mut b: Vec<(f64, f64)> = (0..size).map(|i| (full.get(at + i).copied().unwrap_or(0.0) as f64, 0.0)).collect();
        fft(&mut b, false);
        for (x, k) in b.iter_mut().zip(&c) {
            *x = (x.0 * k.0 + x.1 * k.1, x.1 * k.0 - x.0 * k.1); // times conj(clip)
        }
        fft(&mut b, true);
        for (i, v) in b.iter().enumerate().take(hop.min(lags - at)) {
            let here = energy[at + i + m] - energy[at + i];
            // A window that is mostly silence can't be a match, only a division by almost nothing.
            out.push(if here < 0.05 * clip_energy || here <= 0.0 { 0.0 } else { (v.0 / size as f64 / (here * clip_energy).sqrt()) as f32 });
        }
        at += hop;
    }
    out
}

/// Where `clip` is in `full` (both mono at `rate`), or None when there is nothing to compare
/// (too short, silent, or longer than the video).
pub fn find(full: &[f32], clip: &[f32], rate: u32) -> Option<Match> {
    // Opus padding and a cut at the very end of the video can make the slice a hair too long.
    let slack = rate as usize / 5;
    let clip = if clip.len() > full.len() && clip.len() <= full.len() + slack { &clip[..full.len()] } else { clip };
    if rate == 0 || clip.len() > full.len() || (clip.len() as f64) < MIN_CLIP_S * rate as f64 {
        return None;
    }
    let loud = clip.iter().map(|v| (*v as f64).powi(2)).sum::<f64>() / clip.len() as f64;
    if loud.sqrt() < 1e-3 {
        return None;
    }
    let scores = correlate(&even_out(full, rate), &even_out(clip, rate));
    let best = (0..scores.len()).max_by(|a, b| scores[*a].total_cmp(&scores[*b]))?;
    let same = (SAME_PLACE_S * rate as f64) as usize;
    let runner_up = scores.iter().enumerate().filter(|(i, _)| i.abs_diff(best) > same).map(|(_, v)| *v).fold(0.0, f32::max);
    let score = scores[best];
    Some(Match {
        start_s: best as f64 / rate as f64,
        score,
        runner_up,
        confident: score >= MIN_SCORE && score - runner_up >= MIN_MARGIN,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    const RATE: u32 = 8000;

    /// Deterministic noise with a changing colour and level: speech-like enough, never repeats.
    fn sound(seed: u64, seconds: f64) -> Vec<f32> {
        let mut s = seed.wrapping_mul(0x9E37_79B9_7F4A_7C15) | 1;
        let mut low = 0f32;
        (0..(seconds * RATE as f64) as usize)
            .map(|i| {
                s ^= s << 13;
                s ^= s >> 7;
                s ^= s << 17;
                let white = (s >> 40) as f32 / (1u64 << 23) as f32 - 1.0;
                let t = i as f32 / RATE as f32;
                let k = 0.3 + 0.25 * (t * 1.7 + seed as f32).sin();
                low += k * (white - low);
                low * (0.35 + 0.3 * (t * 2.3).sin())
            })
            .collect()
    }

    fn slice(x: &[f32], start: f64, len: f64) -> Vec<f32> {
        let a = (start * RATE as f64) as usize;
        x[a..a + (len * RATE as f64) as usize].to_vec()
    }

    #[test]
    fn finds_a_slice_despite_gain_changes() {
        let full = sound(1, 45.0);
        for (start, len) in [(0.0, 5.0), (18.25, 5.0), (33.5, 10.0), (40.0, 5.0), (7.125, 0.6)] {
            let clip: Vec<f32> = slice(&full, start, len).iter().enumerate().map(|(i, v)| v * (0.5 + 1.5 * i as f32 / (len as f32 * 8000.0))).collect();
            let m = find(&full, &clip, RATE).unwrap();
            assert!((m.start_s - start).abs() < 0.001 && m.confident, "{start}+{len}: {m:?}");
        }
    }

    #[test]
    fn repeated_music_is_ambiguous() {
        let bar = sound(2, 4.0);
        let looped: Vec<f32> = bar.iter().cycle().take(bar.len() * 6).copied().collect();
        let m = find(&looped, &slice(&looped, 5.0, 5.0), RATE).unwrap();
        assert!(m.score > 0.9 && m.runner_up > 0.9 && !m.confident, "{m:?}");
    }

    #[test]
    fn another_video_is_not_a_match() {
        let m = find(&sound(3, 60.0), &slice(&sound(4, 60.0), 10.0, 5.0), RATE).unwrap();
        assert!(!m.confident && m.score < 0.3, "{m:?}");
    }

    #[test]
    fn nothing_to_compare() {
        let full = sound(5, 10.0);
        assert_eq!(find(&full, &vec![0.0; 16000], RATE), None);
        assert_eq!(find(&full, &sound(5, 0.1), RATE), None);
        assert_eq!(find(&full, &sound(5, 12.0), RATE), None);
        assert_eq!(find(&[], &[], RATE), None);
        // The whole video as the clip: one place only.
        let m = find(&full, &full, RATE).unwrap();
        assert!(m.start_s == 0.0 && m.confident);
    }
}
