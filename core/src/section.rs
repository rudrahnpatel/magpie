//! Long videos: only one section of them is downloaded.
//!
//! yt-dlp first resolves the link and writes its info JSON (title, duration, formats). Videos up
//! to [LONG_VIDEO_S] are downloaded whole as before; longer ones, live streams and ones with no
//! known duration open the section picker, which streams a low-res muxed format as a preview.
//! The chosen window is downloaded with `--download-sections`, padded by [PAD_S] on each side
//! (no keyframe-exact cuts: the editor trims exactly afterwards).

use serde::Serialize;
use serde_json::Value;
use std::collections::BTreeMap;
use std::path::Path;

/// Videos up to this long are downloaded whole.
pub const LONG_VIDEO_S: f64 = 120.0;
/// Padding downloaded before and after the chosen window.
pub const PAD_S: f64 = 3.0;
/// Longest window the picker allows.
pub const MAX_WINDOW_S: f64 = 60.0;
/// Window length when only a start is marked.
pub const DEFAULT_WINDOW_S: f64 = 10.0;
/// Shortest window.
pub const MIN_WINDOW_S: f64 = 1.0;
/// Preview formats above this height are only used when nothing smaller exists.
pub const PREVIEW_MAX_HEIGHT: i64 = 360;

/// A muxed (video + audio) progressive format the picker can stream.
#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct Preview {
    pub url: String,
    pub format_id: String,
    pub height: Option<i64>,
    pub ext: Option<String>,
    pub http_headers: BTreeMap<String, String>,
}

/// What the picker needs from yt-dlp's info JSON.
#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct Probe {
    pub title: Option<String>,
    pub duration: Option<f64>,
    pub is_live: bool,
    pub thumbnail: Option<String>,
    /// Formats in the JSON (0 means the JSON can't be used for a section download).
    pub formats: usize,
    pub preview: Option<Preview>,
    /// True when the video should go through the section picker.
    pub long: bool,
    /// YouTube's "most replayed" graph, when the site has one.
    pub replay: Option<crate::replay::Graph>,
}

/// The window to download, all in seconds of the original video.
#[derive(Debug, Clone, Copy, PartialEq, Serialize)]
pub struct Plan {
    /// What the user marked.
    pub start: f64,
    pub end: f64,
    /// What yt-dlp downloads: the window plus padding, clamped to the video.
    pub dl_start: f64,
    pub dl_end: f64,
    /// Where the marked start sits inside the downloaded file.
    pub offset: f64,
}

pub fn needs_picker(duration: Option<f64>, is_live: bool) -> bool {
    is_live || !matches!(duration, Some(d) if d > 0.0 && d <= LONG_VIDEO_S)
}

/// Keeps a window sane: start inside the video, end after it by [MIN_WINDOW_S] to
/// [MAX_WINDOW_S] ([DEFAULT_WINDOW_S] when not given), both inside the video when its length is known.
pub fn adjust(start: f64, end: Option<f64>, duration: Option<f64>) -> (f64, f64) {
    let dur = duration.filter(|d| d.is_finite() && *d > 0.0);
    let mut s = if start.is_finite() { start.max(0.0) } else { 0.0 };
    if let Some(d) = dur {
        s = s.min((d - MIN_WINDOW_S).max(0.0));
    }
    let want = end.filter(|e| e.is_finite()).unwrap_or(s + DEFAULT_WINDOW_S);
    let mut e = want.clamp(s + MIN_WINDOW_S, s + MAX_WINDOW_S);
    if let Some(d) = dur {
        e = e.min(d);
    }
    (round_ms(s), round_ms(e))
}

pub fn plan(start: f64, end: Option<f64>, duration: Option<f64>) -> Plan {
    let (s, e) = adjust(start, end, duration);
    let dl_start = (s - PAD_S).max(0.0);
    let mut dl_end = e + PAD_S;
    if let Some(d) = duration.filter(|d| d.is_finite() && *d > 0.0) {
        dl_end = dl_end.min(d);
    }
    Plan { start: s, end: e, dl_start: round_ms(dl_start), dl_end: round_ms(dl_end), offset: round_ms(s - dl_start) }
}

fn round_ms(x: f64) -> f64 {
    (x * 1000.0).round() / 1000.0
}

/// Reads yt-dlp's info JSON (written with `--print-to-file pre_process:%()j`).
pub fn probe_file(path: &Path) -> Result<Probe, String> {
    let text = std::fs::read_to_string(path).map_err(|e| format!("{}: {e}", path.display()))?;
    let v: Value = serde_json::from_str(text.lines().next().unwrap_or("")).map_err(|e| format!("info JSON: {e}"))?;
    Ok(probe(&v))
}

pub fn probe(v: &Value) -> Probe {
    let duration = v.get("duration").and_then(Value::as_f64).filter(|d| d.is_finite() && *d > 0.0);
    let live_status = v.get("live_status").and_then(Value::as_str).unwrap_or("");
    let is_live = v.get("is_live").and_then(Value::as_bool).unwrap_or(false) || matches!(live_status, "is_live" | "is_upcoming");
    let formats = v.get("formats").and_then(Value::as_array).map(Vec::as_slice).unwrap_or(&[]);
    let thumbnail = v
        .get("thumbnail")
        .and_then(Value::as_str)
        .map(str::to_string)
        .or_else(|| {
            v.get("thumbnails")?.as_array()?.iter().rev().find_map(|t| t.get("url")?.as_str().map(str::to_string))
        })
        .filter(|u| u.starts_with("http"));
    let is_playlist = v.get("_type").and_then(Value::as_str) == Some("playlist");
    Probe {
        title: v.get("title").and_then(Value::as_str).map(str::to_string).filter(|t| !t.trim().is_empty()),
        duration,
        is_live,
        thumbnail,
        formats: if is_playlist { 0 } else { formats.len() },
        preview: pick_preview(formats),
        long: needs_picker(duration, is_live),
        replay: v.get("heatmap").filter(|_| !is_live).and_then(|h| crate::replay::parse(h, duration)),
    }
}

/// 2 = known muxed (both codecs named), 1 = probably muxed (no codec info at all but a height,
/// as Instagram's progressive files), 0 = not muxed. yt-dlp writes "none" for a missing stream.
fn muxed(f: &Value) -> u8 {
    let v = f.get("vcodec").and_then(Value::as_str);
    let a = f.get("acodec").and_then(Value::as_str);
    match (v, a) {
        (Some("none"), _) | (_, Some("none")) => 0,
        (Some(_), Some(_)) => 2,
        (None, None) if f.get("height").and_then(Value::as_i64).is_some() => 1,
        _ => 0,
    }
}

/// Picks the format to stream in the picker: muxed (video + audio), plain HTTP(S) (not HLS or
/// DASH manifests, which need more than a URL), the tallest at or under 360p, else the smallest.
pub fn pick_preview(formats: &[Value]) -> Option<Preview> {
    let usable: Vec<&Value> = formats
        .iter()
        .filter(|f| {
            let proto = f.get("protocol").and_then(Value::as_str).unwrap_or("");
            let url = f.get("url").and_then(Value::as_str).unwrap_or("");
            matches!(proto, "https" | "http")
                && url.starts_with("http")
                && muxed(f) > 0
                && f.get("ext").and_then(Value::as_str) != Some("mhtml")
        })
        .collect();
    // Known-muxed formats first; the guessed ones only when there is nothing else.
    let top = usable.iter().map(|f| muxed(f)).max()?;
    let usable: Vec<&Value> = usable.into_iter().filter(|f| muxed(f) == top).collect();
    let height = |f: &Value| f.get("height").and_then(Value::as_i64);
    let small = usable.iter().filter(|f| height(f).is_some_and(|h| h <= PREVIEW_MAX_HEIGHT)).max_by_key(|f| height(f));
    let best = small.or_else(|| usable.iter().min_by_key(|f| height(f).unwrap_or(i64::MAX)))?;
    let headers = best
        .get("http_headers")
        .and_then(Value::as_object)
        .map(|m| m.iter().filter_map(|(k, v)| Some((k.clone(), v.as_str()?.to_string()))).collect())
        .unwrap_or_default();
    Some(Preview {
        url: best.get("url")?.as_str()?.to_string(),
        format_id: best.get("format_id").and_then(Value::as_str).unwrap_or("?").to_string(),
        height: height(best),
        ext: best.get("ext").and_then(Value::as_str).map(str::to_string),
        http_headers: headers,
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn fmt(id: &str, proto: &str, v: &str, a: &str, h: Option<i64>) -> Value {
        json!({"format_id": id, "protocol": proto, "vcodec": v, "acodec": a, "height": h, "ext": "mp4",
               "url": format!("https://example.com/{id}"), "http_headers": {"User-Agent": "UA", "Accept": "*/*"}})
    }

    #[test]
    fn long_or_unknown_goes_to_picker() {
        assert!(!needs_picker(Some(30.0), false));
        assert!(!needs_picker(Some(120.0), false));
        assert!(needs_picker(Some(120.5), false));
        assert!(needs_picker(None, false));
        assert!(needs_picker(Some(0.0), false));
        assert!(needs_picker(Some(30.0), true));
    }

    #[test]
    fn window_rules() {
        assert_eq!(adjust(100.0, None, Some(1000.0)), (100.0, 110.0));
        assert_eq!(adjust(100.0, Some(300.0), Some(1000.0)), (100.0, 160.0));
        assert_eq!(adjust(100.0, Some(100.2), Some(1000.0)), (100.0, 101.0));
        assert_eq!(adjust(-5.0, None, Some(1000.0)), (0.0, 10.0));
        assert_eq!(adjust(995.0, None, Some(1000.0)), (995.0, 1000.0));
        assert_eq!(adjust(2000.0, None, Some(1000.0)), (999.0, 1000.0));
        assert_eq!(adjust(50.0, None, None), (50.0, 60.0));
        assert_eq!(adjust(f64::NAN, None, None), (0.0, 10.0));
    }

    #[test]
    fn plan_pads_and_clamps() {
        let p = plan(723.0, Some(733.0), Some(1491.0));
        assert_eq!((p.dl_start, p.dl_end, p.offset), (720.0, 736.0, 3.0));
        let p = plan(1.0, None, Some(1491.0));
        assert_eq!((p.start, p.end, p.dl_start, p.dl_end, p.offset), (1.0, 11.0, 0.0, 14.0, 1.0));
        let p = plan(1485.0, None, Some(1491.0));
        assert_eq!((p.end, p.dl_start, p.dl_end), (1491.0, 1482.0, 1491.0));
        let p = plan(60.0, None, None);
        assert_eq!((p.dl_start, p.dl_end), (57.0, 73.0));
    }

    #[test]
    fn preview_prefers_muxed_http_up_to_360() {
        let formats = vec![
            fmt("sb0", "mhtml", "none", "none", Some(180)),
            fmt("hls", "m3u8_native", "avc1", "mp4a", Some(360)),
            fmt("140", "https", "none", "mp4a", None),
            fmt("134", "https", "avc1", "none", Some(360)),
            fmt("18", "https", "avc1.42001E", "mp4a.40.2", Some(360)),
            fmt("22", "https", "avc1", "mp4a", Some(720)),
            fmt("17", "https", "mp4v", "mp4a", Some(144)),
        ];
        let p = pick_preview(&formats).unwrap();
        assert_eq!(p.format_id, "18");
        assert_eq!(p.http_headers.get("User-Agent").map(String::as_str), Some("UA"));
        // Only a big muxed one: take it.
        let p = pick_preview(&[fmt("22", "https", "avc1", "mp4a", Some(720)), fmt("37", "https", "avc1", "mp4a", Some(1080))]).unwrap();
        assert_eq!(p.format_id, "22");
        // No codec info at all but a height (Instagram's progressive files): used when nothing better.
        let mut ig = fmt("ig", "https", "", "", Some(640));
        ig.as_object_mut().unwrap().remove("vcodec");
        ig.as_object_mut().unwrap().remove("acodec");
        assert_eq!(pick_preview(&[ig.clone(), fmt("773", "https", "none", "none", None)]).unwrap().format_id, "ig");
        assert_eq!(pick_preview(&[ig, fmt("22", "https", "avc1", "mp4a", Some(720))]).unwrap().format_id, "22");
        // Nothing muxed over HTTP: no preview.
        assert!(pick_preview(&[fmt("134", "https", "avc1", "none", Some(360)), fmt("hls", "m3u8_native", "avc1", "mp4a", Some(360))]).is_none());
    }

    #[test]
    fn probe_reads_info_json() {
        let v = json!({"title": "Big video", "duration": 1491.2, "live_status": "not_live",
            "thumbnail": "https://i.ytimg.com/vi/x/hq.jpg", "formats": [fmt("18", "https", "avc1", "mp4a", Some(360))]});
        let p = probe(&v);
        assert_eq!(p.title.as_deref(), Some("Big video"));
        assert!(p.long);
        assert_eq!(p.formats, 1);
        assert_eq!(p.preview.unwrap().format_id, "18");
        let live = probe(&json!({"title": "Live", "is_live": true, "formats": []}));
        assert!(live.is_live && live.long && live.duration.is_none() && live.preview.is_none());
        let short = probe(&json!({"duration": 30, "thumbnails": [{"url": "https://a/1.jpg"}, {"url": "https://a/2.jpg"}]}));
        assert!(!short.long);
        assert_eq!(short.thumbnail.as_deref(), Some("https://a/2.jpg"));
        let pl = probe(&json!({"_type": "playlist", "entries": [], "formats": [fmt("18", "https", "a", "b", Some(360))]}));
        assert_eq!(pl.formats, 0);
    }

    #[test]
    fn probe_file_reads_first_line() {
        let dir = std::env::temp_dir().join(format!("s2s_probe_{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let f = dir.join("probe.json");
        std::fs::write(&f, format!("{}\n", json!({"title": "T", "duration": 300}))).unwrap();
        let p = probe_file(&f).unwrap();
        assert_eq!(p.duration, Some(300.0));
        assert!(probe_file(&dir.join("missing.json")).is_err());
        std::fs::remove_dir_all(&dir).ok();
    }

    /// Manual check against a real info JSON: `S2S_PROBE=/path/probe.json cargo test real_probe -- --ignored --nocapture`.
    #[test]
    #[ignore]
    fn real_probe() {
        let path = std::env::var("S2S_PROBE").expect("set S2S_PROBE");
        let p = probe_file(Path::new(&path)).unwrap();
        println!("title {:?} duration {:?} live {} formats {} long {} thumb {:?}", p.title, p.duration, p.is_live, p.formats, p.long, p.thumbnail);
        if let Some(pv) = &p.preview {
            println!("preview {} {:?} headers {:?}", pv.format_id, pv.height, pv.http_headers.keys().collect::<Vec<_>>());
        }
    }
}
