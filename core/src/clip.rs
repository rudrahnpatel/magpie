//! Clip range rules. The selector UI calls these on every drag so the rules live in one place.

use serde::{Deserialize, Serialize};

/// Longest clip, in seconds. WhatsApp allows sticker sounds up to 10 s for third-party packs.
pub const MAX_CLIP_S: f64 = 10.0;
/// Shortest clip, in seconds.
pub const MIN_CLIP_S: f64 = 0.3;
/// Length of the selection when the selector opens.
pub const DEFAULT_CLIP_S: f64 = 5.0;

#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize)]
pub struct Range {
    pub start: f64,
    pub end: f64,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Handle {
    /// The start handle moved: the end follows if needed.
    Start,
    /// The end handle moved: the start follows if needed.
    End,
    /// The whole window moved: keep its length.
    Move,
}

/// Longest media time we reason about (~31 years); beyond it `x * 1000.0` in `round_ms` would
/// overflow to infinity for f64::MAX-sized values from JNI.
const MAX_TIME_S: f64 = 1e9;

fn finite(x: f64) -> f64 {
    if x.is_finite() { x.clamp(-MAX_TIME_S, MAX_TIME_S) } else { 0.0 }
}

/// Brings a proposed range back within the rules: inside [0, duration], at least MIN_CLIP_S
/// (or the whole media if it is shorter) and at most MAX_CLIP_S long. `handle` says which side
/// the user is dragging so the other side gives way.
pub fn adjust(start: f64, end: f64, duration: f64, handle: Handle) -> Range {
    let duration = finite(duration).max(0.0);
    let (mut s, mut e) = (finite(start), finite(end));
    let min_len = MIN_CLIP_S.min(duration);
    let max_len = MAX_CLIP_S.min(duration);
    match handle {
        Handle::Move => {
            let len = (e - s).clamp(min_len, max_len);
            s = s.clamp(0.0, duration - len);
            e = s + len;
        }
        Handle::Start => {
            s = s.clamp(0.0, (duration - min_len).max(0.0));
            if e - s < min_len {
                e = s + min_len;
            } else if e - s > max_len {
                e = s + max_len;
            }
            e = e.min(duration);
        }
        Handle::End => {
            e = e.clamp(min_len, duration);
            if e - s < min_len {
                s = e - min_len;
            } else if e - s > max_len {
                s = e - max_len;
            }
            s = s.max(0.0);
        }
    }
    finish(s, e, duration)
}

/// Range the selector opens with: DEFAULT_CLIP_S from `start_hint` (or the start of the media).
pub fn default_range(duration: f64, start_hint: f64) -> Range {
    let duration = finite(duration).max(0.0);
    let len = DEFAULT_CLIP_S.min(duration);
    let s = finite(start_hint).clamp(0.0, duration - len);
    finish(s, s + len, duration)
}

/// Start of the loudest `window_s`-long stretch, from waveform peaks spread evenly over `duration`.
pub fn loudest_start(peaks: &[f32], duration: f64, window_s: f64) -> f64 {
    if peaks.is_empty() || !duration.is_finite() || !window_s.is_finite() || duration <= 0.0 || window_s >= duration {
        return 0.0;
    }
    let (duration, window_s) = (duration.min(MAX_TIME_S), window_s.clamp(0.0, MAX_TIME_S));
    let per = duration / peaks.len() as f64;
    let w = ((window_s / per).round() as usize).clamp(1, peaks.len());
    let mut sum: f64 = peaks[..w].iter().map(|p| (*p as f64).powi(2)).sum();
    let (mut best, mut best_i) = (sum, 0usize);
    for i in w..peaks.len() {
        sum += (peaks[i] as f64).powi(2) - (peaks[i - w] as f64).powi(2);
        if sum > best + 1e-9 {
            best = sum;
            best_i = i + 1 - w;
        }
    }
    round_ms((best_i as f64 * per).min(duration - window_s).max(0.0))
}

/// Rounds to milliseconds without leaving [0, duration]. NaN/infinite inputs were already
/// mapped to 0 by `finite` (decision: clamp, never Err, because the selector calls this on every
/// drag and JNI can hand over NaN from an unprepared player). Media shorter than 1 ms (or of
/// unknown/negative/NaN duration) has nothing to select: the result is the empty range 0..0, the
/// only case where start < end does not hold.
fn finish(s: f64, e: f64, duration: f64) -> Range {
    if duration < 0.001 {
        return Range { start: 0.0, end: 0.0 };
    }
    let start = round_ms(s).clamp(0.0, duration);
    let end = round_ms(e).clamp(0.0, duration);
    if end > start {
        Range { start, end }
    } else {
        // Rounding made them equal: keep a valid non-empty range.
        Range { start: (end - 0.001).max(0.0).min(duration - 0.0005), end: end.max(0.0005) }
    }
}

fn round_ms(x: f64) -> f64 {
    (x * 1000.0).round() / 1000.0
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn max_is_ten_seconds() {
        assert_eq!(MAX_CLIP_S, 10.0);
        let r = adjust(0.0, 30.0, 60.0, Handle::End);
        assert_eq!(r, Range { start: 20.0, end: 30.0 });
        let r = adjust(2.0, 30.0, 60.0, Handle::Start);
        assert_eq!(r, Range { start: 2.0, end: 12.0 });
        // Exactly 10 s is allowed.
        assert_eq!(adjust(1.0, 11.0, 60.0, Handle::Start), Range { start: 1.0, end: 11.0 });
    }

    #[test]
    fn min_length() {
        assert_eq!(adjust(5.0, 5.1, 60.0, Handle::Start), Range { start: 5.0, end: 5.3 });
        assert_eq!(adjust(5.0, 5.1, 60.0, Handle::End), Range { start: 4.8, end: 5.1 });
        // End handle dragged before the start.
        assert_eq!(adjust(5.0, 1.0, 60.0, Handle::End), Range { start: 0.7, end: 1.0 });
    }

    #[test]
    fn bounds() {
        assert_eq!(adjust(-3.0, 2.0, 60.0, Handle::Start), Range { start: 0.0, end: 2.0 });
        assert_eq!(adjust(58.0, 70.0, 60.0, Handle::End), Range { start: 58.0, end: 60.0 });
        assert_eq!(adjust(40.0, 70.0, 60.0, Handle::End), Range { start: 50.0, end: 60.0 });
        assert_eq!(adjust(59.9, 60.0, 60.0, Handle::Start), Range { start: 59.7, end: 60.0 });
        assert_eq!(adjust(f64::NAN, f64::INFINITY, 60.0, Handle::Start), Range { start: 0.0, end: 0.3 });
    }

    #[test]
    fn move_keeps_length() {
        assert_eq!(adjust(55.0, 62.0, 60.0, Handle::Move), Range { start: 53.0, end: 60.0 });
        assert_eq!(adjust(-2.0, 3.0, 60.0, Handle::Move), Range { start: 0.0, end: 5.0 });
        assert_eq!(adjust(0.0, 20.0, 60.0, Handle::Move), Range { start: 0.0, end: 10.0 });
    }

    #[test]
    fn short_media() {
        assert_eq!(adjust(0.0, 9.0, 3.2, Handle::End), Range { start: 0.0, end: 3.2 });
        assert_eq!(default_range(3.2, 0.0), Range { start: 0.0, end: 3.2 });
        assert_eq!(adjust(0.0, 1.0, 0.2, Handle::Start), Range { start: 0.0, end: 0.2 });
    }

    #[test]
    fn default_is_five_seconds() {
        assert_eq!(default_range(60.0, 0.0), Range { start: 0.0, end: 5.0 });
        assert_eq!(default_range(60.0, 58.0), Range { start: 55.0, end: 60.0 });
    }

    #[test]
    fn loudest() {
        let mut p = vec![0.1f32; 100];
        for x in &mut p[60..70] {
            *x = 1.0;
        }
        // 100 peaks over 10 s: 0.1 s each; loud part is 6.0..7.0 s.
        let s = loudest_start(&p, 10.0, 1.0);
        assert!((s - 6.0).abs() < 0.11, "{s}");
        assert_eq!(loudest_start(&p, 10.0, 20.0), 0.0);
    }
}

#[cfg(test)]
mod prop_tests {
    use super::*;
    use proptest::prelude::*;

    /// Any f64 a JNI caller could send, including NaN and the infinities.
    fn any_f64() -> impl Strategy<Value = f64> {
        prop_oneof![
            Just(f64::NAN),
            Just(f64::INFINITY),
            Just(f64::NEG_INFINITY),
            Just(0.0),
            Just(-0.0),
            Just(f64::MAX),
            Just(f64::MIN),
            Just(f64::MIN_POSITIVE),
            -100.0f64..100_000.0,
            any::<f64>(),
        ]
    }

    fn handle() -> impl Strategy<Value = Handle> {
        prop_oneof![Just(Handle::Start), Just(Handle::End), Just(Handle::Move)]
    }

    fn check(r: Range, duration: f64) {
        assert!(r.start.is_finite() && r.end.is_finite(), "{r:?}");
        let d = if duration.is_finite() { duration.max(0.0) } else { 0.0 };
        if d >= 0.001 {
            assert!(r.start >= 0.0 && r.start < r.end && r.end <= d, "{r:?} in {d}");
            assert!(r.end - r.start <= MAX_CLIP_S + 1e-9, "{r:?}");
            assert!(r.end - r.start >= MIN_CLIP_S.min(d) - 1e-3, "{r:?} in {d}");
        } else {
            // Nothing to select in empty or unknown media (NaN/inf/negative duration): empty range.
            assert_eq!(r, Range { start: 0.0, end: 0.0 });
        }
    }

    proptest! {
        #![proptest_config(ProptestConfig::with_cases(4000))]

        #[test]
        fn adjust_always_valid(s in any_f64(), e in any_f64(), d in any_f64(), h in handle()) {
            check(adjust(s, e, d, h), d);
        }

        #[test]
        fn adjust_is_idempotent(s in -10.0f64..200.0, e in -10.0f64..200.0, d in 0.01f64..200.0, h in handle()) {
            let r = adjust(s, e, d, h);
            let r2 = adjust(r.start, r.end, d, h);
            prop_assert!((r.start - r2.start).abs() < 2e-3 && (r.end - r2.end).abs() < 2e-3, "{:?} {:?}", r, r2);
        }

        #[test]
        fn default_range_always_valid(d in any_f64(), hint in any_f64()) {
            let r = default_range(d, hint);
            check(r, d);
            if d.is_finite() && d >= 0.001 {
                prop_assert!(r.end - r.start <= DEFAULT_CLIP_S + 1e-9);
            }
        }

        #[test]
        fn loudest_start_in_bounds(
            peaks in proptest::collection::vec(prop_oneof![Just(f32::NAN), Just(f32::INFINITY), -2.0f32..2.0], 0..200),
            d in any_f64(),
            w in any_f64(),
        ) {
            let s = loudest_start(&peaks, d, w);
            prop_assert!(s.is_finite() && s >= 0.0, "{s}");
        }
    }
}
