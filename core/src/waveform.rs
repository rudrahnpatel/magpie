//! Waveform peaks from raw PCM written by ffmpeg (`-ac 1 -f s16le`).

use std::path::Path;

/// Peak level (0..=1) for each of `buckets` equal slices of mono signed 16-bit little-endian PCM,
/// scaled so the loudest bucket is 1.0 (quiet clips still draw a visible waveform).
pub fn peaks_s16le(pcm: &[u8], buckets: usize) -> Vec<f32> {
    let n = pcm.len() / 2;
    if buckets == 0 {
        return Vec::new();
    }
    if n == 0 {
        return vec![0.0; buckets];
    }
    let mut out = vec![0f32; buckets];
    for (i, chunk) in pcm.chunks_exact(2).enumerate() {
        let v = i16::from_le_bytes([chunk[0], chunk[1]]);
        let a = (v as i32).unsigned_abs() as f32 / 32768.0;
        let b = (i * buckets / n).min(buckets - 1);
        if a > out[b] {
            out[b] = a;
        }
    }
    let max = out.iter().cloned().fold(0f32, f32::max);
    if max > 0.0 {
        for x in &mut out {
            *x /= max;
        }
    }
    out
}

pub struct Waveform {
    pub peaks: Vec<f32>,
    pub duration_s: f64,
}

pub fn from_file(path: &Path, sample_rate: u32, buckets: usize) -> std::io::Result<Waveform> {
    let bytes = std::fs::read(path)?;
    let duration_s = if sample_rate == 0 { 0.0 } else { (bytes.len() / 2) as f64 / sample_rate as f64 };
    Ok(Waveform { peaks: peaks_s16le(&bytes, buckets), duration_s })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn pcm(samples: &[i16]) -> Vec<u8> {
        samples.iter().flat_map(|s| s.to_le_bytes()).collect()
    }

    #[test]
    fn peaks_basic() {
        let p = peaks_s16le(&pcm(&[0, 100, -200, 50, 16000, -32768, 0, 10]), 4);
        assert_eq!(p.len(), 4);
        assert_eq!(p[2], 1.0);
        assert!(p[0] > 0.0 && p[0] < 0.01);
        assert!(p[1] > p[0]);
    }

    #[test]
    fn empty_and_silent() {
        assert_eq!(peaks_s16le(&[], 3), vec![0.0; 3]);
        assert_eq!(peaks_s16le(&pcm(&[0, 0, 0]), 2), vec![0.0; 2]);
        assert!(peaks_s16le(&pcm(&[1]), 0).is_empty());
        // More buckets than samples: no panic.
        assert_eq!(peaks_s16le(&pcm(&[1000]), 5).len(), 5);
    }

    #[test]
    fn duration_from_file() {
        let dir = std::env::temp_dir().join(format!("s2s_wf_{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let f = dir.join("a.pcm");
        std::fs::write(&f, pcm(&vec![1000i16; 16000])).unwrap();
        let w = from_file(&f, 8000, 10).unwrap();
        assert!((w.duration_s - 2.0).abs() < 1e-9);
        assert_eq!(w.peaks.len(), 10);
        std::fs::remove_dir_all(dir).ok();
    }
}
