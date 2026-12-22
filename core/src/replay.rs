//! YouTube's "most replayed" graph: where in a video people went back to watch again.
//!
//! yt-dlp's info JSON has it as `heatmap` for some videos: ~100 equal points of
//! `{start_time, end_time, value 0..1}`. The highest point is usually useless: everyone starts at
//! 0:00, Shorts loop, and the last seconds collect replays too. So the ramp at each end is cut off
//! first, and only bumps that stand out from what is around them count. None is a normal answer.
//!
//! Times are seconds of the original video until [`open`] moves them into the downloaded file.

use crate::clip::{self, Handle, Range};
use crate::section;
use serde::{Deserialize, Serialize};
use serde_json::Value;

/// yt-dlp gives 100 points; anything far from that isn't this graph.
const MIN_POINTS: usize = 10;
const MAX_POINTS: usize = 1000;
/// Most peaks suggested for one video.
const MAX_PEAKS: usize = 5;
/// How far a peak must rise above the higher of the two dips beside it: on the graph's own scale…
const MIN_RISE: f64 = 0.05;
/// …and as a share of the peak (0.80 → 0.85 is not a moment, 0.10 → 0.16 is).
const MIN_RISE_SHARE: f64 = 0.12;
/// A rise smaller than this doesn't end the ramp at the start or end of the video.
const RAMP_SLACK: f64 = 0.04;

#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize)]
pub struct Point {
    pub start: f64,
    pub end: f64,
    /// Height to draw, 0..=1. With peaks, the highest part between the two ramps fills the height
    /// (the opening spike would flatten everything else).
    pub level: f64,
}

/// A stretch people replay, best first in [`Graph::peaks`].
#[derive(Debug, Clone, Copy, PartialEq, Serialize, Deserialize)]
pub struct Peak {
    /// The graph point it comes from: the moment is somewhere in here.
    pub start: f64,
    pub end: f64,
    /// How far it stands out (0..=1).
    pub rise: f64,
    /// The part the section picker suggests for it.
    pub window: Range,
}

impl Peak {
    pub fn mid(&self) -> f64 {
        (self.start + self.end) / 2.0
    }
}

#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
pub struct Graph {
    /// Seconds one point covers. Coarser than the clip: a peak is an area, not a moment.
    pub step: f64,
    pub points: Vec<Point>,
    pub peaks: Vec<Peak>,
}

/// Reads yt-dlp's `heatmap`. Anything malformed gives None: the app then works as without a graph.
pub fn parse(heatmap: &Value, duration: Option<f64>) -> Option<Graph> {
    let list = heatmap.as_array()?;
    if !(MIN_POINTS..=MAX_POINTS).contains(&list.len()) {
        return None;
    }
    let mut raw = Vec::with_capacity(list.len());
    for p in list {
        let get = |k: &str| p.get(k).and_then(Value::as_f64).filter(|x| x.is_finite());
        let (start, end, value) = (get("start_time")?, get("end_time")?, get("value")?);
        raw.push(Point { start, end, level: value.clamp(0.0, 1.0) });
    }
    let step = (raw.last()?.end - raw[0].start) / raw.len() as f64;
    let slack = step * 0.05;
    let ordered = raw.windows(2).all(|w| (w[1].start - w[0].end).abs() <= step + slack && w[1].start >= w[0].end - slack);
    if step <= 0.0 || raw[0].start < 0.0 || raw.iter().any(|p| p.end <= p.start) || !ordered {
        return None;
    }
    let end = raw.last()?.end;
    let duration = match duration.filter(|d| d.is_finite() && *d > 0.0) {
        // The graph is laid over a rounded-up length: a real 1791 s video had one of 1803 s.
        Some(d) if end > d + step * 2.0 => return None,
        Some(d) => d,
        None => end,
    };
    raw.retain(|p| p.start < duration);
    raw.last_mut()?.end = raw.last()?.end.min(duration);
    if raw.len() < MIN_POINTS {
        return None;
    }

    let values: Vec<f64> = raw.iter().map(|p| p.level).collect();
    let (found, top) = find_peaks(&raw, &values, step, duration);
    if !found.is_empty() {
        for p in &mut raw {
            p.level = (p.level / top).min(1.0);
        }
    }
    let peaks = found
        .into_iter()
        .map(|(i, rise)| {
            let (start, end) = (raw[i].start, raw[i].end);
            // The whole point, however coarse, with a little room, within the picker's limits.
            let len = (end - start + 2.0 * lead_in(section::DEFAULT_WINDOW_S)).max(section::DEFAULT_WINDOW_S);
            let s = (start - lead_in(section::DEFAULT_WINDOW_S)).min(duration - len).max(0.0);
            let (s, e) = section::adjust(s, Some(s + len), Some(duration));
            Peak { start, end, rise, window: Range { start: s, end: e } }
        })
        .collect();
    Some(Graph { step, points: raw, peaks })
}

/// Indexes of the peaks with their rise, best first, and the highest value between the two ramps.
fn find_peaks(pts: &[Point], values: &[f64], step: f64, duration: f64) -> (Vec<(usize, f64)>, f64) {
    // A video hardly longer than a clip needs no suggestion.
    if duration <= clip::DEFAULT_CLIP_S * 1.5 {
        return (Vec::new(), 1.0);
    }
    let n = values.len();
    let radius = ((0.6 / step).round() as usize).clamp(1, n / 20 + 1);
    let v = smooth(values, radius);
    let mid = |i: usize| (pts[i].start + pts[i].end) / 2.0;

    // Cut the ramps, and in any case the first and last moments.
    let skip_open = (duration * 0.02).clamp(0.5, 10.0);
    let skip_close = (duration * 0.03).clamp(0.5, 20.0);
    let back: Vec<f64> = v.iter().rev().copied().collect();
    let lo = ramp(&v).max((0..n).find(|&i| mid(i) >= skip_open).unwrap_or(n));
    let hi = (n - 1 - ramp(&back)).min((0..n).rev().find(|&i| mid(i) <= duration - skip_close).unwrap_or(0));
    if hi < lo + 2 {
        return (Vec::new(), 1.0);
    }

    let mut found: Vec<(usize, f64)> = Vec::new();
    let mut i = lo + 1;
    while i < hi {
        // j: end of a flat top.
        let mut j = i;
        while j + 1 < hi && v[j + 1] == v[i] {
            j += 1;
        }
        if v[i] > v[i - 1] && v[j + 1] < v[i] {
            // Topographic prominence: down to the higher of the two dips before higher ground.
            let dip = |range: &mut dyn Iterator<Item = usize>| {
                let mut low = v[i];
                for k in range {
                    if v[k] > v[i] {
                        break;
                    }
                    low = low.min(v[k]);
                }
                low
            };
            let rise = v[i] - dip(&mut (lo..i).rev()).max(dip(&mut (j + 1..=hi)));
            if rise >= MIN_RISE && rise >= v[i] * MIN_RISE_SHARE {
                // Smoothing can shift the top by a point: back to the highest real one.
                let c = (i + j) / 2;
                let best = (c.saturating_sub(radius).max(lo)..=(c + radius).min(hi)).fold(c, |b, k| if values[k] > values[b] { k } else { b });
                found.push((best, rise));
            }
        }
        i = j + 1;
    }
    found.sort_by(|a, b| b.1.total_cmp(&a.1).then(values[b.0].total_cmp(&values[a.0])));

    // Apart by at least a clip, more on long videos, so "next" goes somewhere else.
    let gap = (duration * 0.05).clamp(clip::DEFAULT_CLIP_S, 30.0);
    let mut kept: Vec<(usize, f64)> = Vec::new();
    for f in found {
        if kept.len() < MAX_PEAKS && kept.iter().all(|k| (mid(k.0) - mid(f.0)).abs() >= gap) {
            kept.push(f);
        }
    }
    let top = values[lo..=hi].iter().copied().fold(0.0, f64::max);
    (kept, if top > 0.0 { top } else { 1.0 })
}

/// Triangular moving average, `radius` points each side.
fn smooth(v: &[f64], radius: usize) -> Vec<f64> {
    let r = radius as isize;
    (0..v.len() as isize)
        .map(|i| {
            let (mut sum, mut weight) = (0.0, 0.0);
            for d in -r..=r {
                if let Some(x) = usize::try_from(i + d).ok().and_then(|k| v.get(k)) {
                    let w = (r + 1 - d.abs()) as f64;
                    sum += x * w;
                    weight += w;
                }
            }
            sum / weight
        })
        .collect()
}

/// How far the slope down from the beginning of `v` reaches: the index of its lowest point before
/// the graph really rises again. Starts at the highest of the first 5 %.
fn ramp(v: &[f64]) -> usize {
    let mut low = (0..(v.len() / 20).max(1)).fold(0, |b, k| if v[k] > v[b] { k } else { b });
    for i in low + 1..v.len() {
        if v[i] < v[low] {
            low = i;
        } else if v[i] > v[low] + RAMP_SLACK {
            break;
        }
    }
    low
}

/// Seconds to start before a peak, so its moment isn't cut into.
fn lead_in(clip_s: f64) -> f64 {
    (clip_s * 0.2).clamp(0.2, 1.5)
}

/// A clip of `length` for `peak`. The graph only says "somewhere in this point", so the clip starts
/// a little before the point does; one longer than the clip is covered from its beginning.
pub fn clip_at(peak: &Peak, length: f64, duration: f64) -> Range {
    let s = peak.start - lead_in(length);
    clip::adjust(s, s + length, duration, Handle::Move)
}

/// The graph in the times of a file that starts at `offset` in the video and is `duration` long.
/// Peaks outside the file are dropped, and points except one beside each end (the drawn line runs
/// on to it); None when nothing of the graph is left.
pub fn in_file(g: &Graph, offset: f64, duration: f64) -> Option<Graph> {
    if !offset.is_finite() || !duration.is_finite() {
        return None;
    }
    let points: Vec<Point> = g
        .points
        .iter()
        .map(|p| Point { start: p.start - offset, end: p.end - offset, level: p.level })
        .filter(|p| p.end > -g.step && p.start < duration + g.step)
        .collect();
    let peaks = g
        .peaks
        .iter()
        .map(|p| Peak {
            start: p.start - offset,
            end: p.end - offset,
            rise: p.rise,
            window: Range { start: p.window.start - offset, end: p.window.end - offset },
        })
        .filter(|p| p.mid() >= 0.0 && p.mid() < duration)
        .collect();
    points.iter().any(|p| p.end > 0.0 && p.start < duration).then_some(Graph { step: g.step, points, peaks })
}

/// Why the editor opens where it does.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum From {
    Stored,
    Marked,
    Link,
    Peak,
}

#[derive(Debug, Default, Deserialize)]
#[serde(default)]
pub struct OpenArgs {
    /// Length of the downloaded file.
    pub duration: f64,
    /// Where the file starts in the video (a downloaded section).
    pub offset: f64,
    pub graph: Option<Graph>,
    /// The range of the sticker being edited, in the file.
    pub stored: Option<Range>,
    /// The part marked in the section picker, in the file.
    pub marked: Option<Range>,
    /// The link's own time (`t=`), in the video.
    pub link_s: Option<f64>,
    /// An existing sticker is being edited: a peak never moves it.
    pub editing: bool,
}

#[derive(Debug, Serialize)]
pub struct Opening {
    /// None: nothing says where, the caller takes the loudest part.
    pub range: Option<Range>,
    pub from: Option<From>,
    /// The graph in the file's times.
    pub graph: Option<Graph>,
}

/// Where the editor opens: stored range > marked part > link time > best peak > (caller's default).
pub fn open(a: &OpenArgs) -> Opening {
    let graph = a.graph.as_ref().and_then(|g| in_file(g, a.offset, a.duration));
    let link = a.link_s.map(|t| t - a.offset).filter(|t| *t >= 0.0 && *t < a.duration);
    let peak = graph.as_ref().and_then(|g| g.peaks.first()).filter(|_| !a.editing);
    let (range, from) = if let Some(r) = a.stored {
        // As it is: the sticker's sound is reused only while the range stays exactly the same.
        (Some(r), Some(From::Stored))
    } else if let Some(r) = a.marked {
        (Some(clip::adjust(r.start, r.end, a.duration, Handle::Start)), Some(From::Marked))
    } else if let Some(t) = link {
        (Some(clip::default_range(a.duration, t)), Some(From::Link))
    } else if let Some(p) = peak {
        (Some(clip_at(p, clip::DEFAULT_CLIP_S, a.duration)), Some(From::Peak))
    } else {
        (None, None)
    };
    Opening { range, from, graph }
}

pub fn dispatch(method: &str, args: &Value) -> Result<Value, String> {
    let bad = |e: serde_json::Error| format!("bad arguments: {e}");
    match method {
        "replay_open" => serde_json::to_value(open(&serde_json::from_value(args.clone()).map_err(bad)?)).map_err(|e| e.to_string()),
        "replay_clip" => {
            #[derive(Deserialize)]
            struct A {
                peak: Peak,
                length: f64,
                duration: f64,
            }
            let a: A = serde_json::from_value(args.clone()).map_err(bad)?;
            serde_json::to_value(clip_at(&a.peak, a.length, a.duration)).map_err(|e| e.to_string())
        }
        _ => Err(format!("unknown method '{method}'")),
    }
}

#[cfg(test)]
#[path = "replay_tests.rs"]
mod tests;
