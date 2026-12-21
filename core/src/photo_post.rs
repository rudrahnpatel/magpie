//! Instagram photo posts: what yt-dlp's info JSON says about a post that has no video.
//!
//! yt-dlp fails such a post with "There is no video in this post", but with
//! `--ignore-no-formats-error --skip-download` it still writes the info JSON: `thumbnails` hold
//! the image (several sizes, smallest first in the JSON as yt-dlp 2026.12 reverses Instagram's
//! list, the last one the original), a carousel is a `playlist` whose `entries` each carry their
//! own thumbnails and, for video slides, formats. Logged out, yt-dlp exposes no music for the
//! post (no `track`/`artist`/audio URL); the fields are read anyway in case a later version does.

use serde::Serialize;
use serde_json::Value;
use std::path::Path;

/// Longest carousel Instagram allows is 20; more than that is not a post we understand.
pub const MAX_SLIDES: usize = 20;
/// A song query longer than this is cut.
pub const MAX_QUERY: usize = 120;

#[derive(Debug, Serialize, PartialEq)]
pub struct Slide {
    /// Best (largest) image of the slide; None for a video slide.
    pub image_url: Option<String>,
    pub video: bool,
}

#[derive(Debug, Serialize, PartialEq)]
pub struct PhotoPost {
    pub title: Option<String>,
    /// Account name, for naming a pack.
    pub author: Option<String>,
    pub slides: Vec<Slide>,
    pub track: Option<String>,
    pub artist: Option<String>,
    /// "artist track" for a YouTube search, when yt-dlp knew the song.
    pub song_query: Option<String>,
}

pub fn parse_file(path: &Path) -> Result<PhotoPost, String> {
    let text = std::fs::read_to_string(path).map_err(|e| format!("{}: {e}", path.display()))?;
    parse_lines(&text)
}

/// `--print-to-file '%()j'` writes one JSON line per *video*: a single post gives one line, a
/// carousel gives one line per slide (not the playlist). Several lines are folded back into a
/// playlist-shaped value, with the post's title/account/song taken from the first slide.
pub fn parse_lines(text: &str) -> Result<PhotoPost, String> {
    let mut vals = Vec::new();
    for line in text.lines().map(str::trim).filter(|l| !l.is_empty()) {
        if vals.len() >= MAX_SLIDES {
            return Err(format!("more than {MAX_SLIDES} slides: not an Instagram post"));
        }
        vals.push(serde_json::from_str::<Value>(line).map_err(|e| format!("info JSON: {e}"))?);
    }
    match vals.len() {
        0 => Err("info JSON: empty".into()),
        1 => parse(&vals[0]),
        _ => {
            let mut post = serde_json::Map::new();
            for k in ["title", "playlist_title", "channel", "uploader", "track", "artist", "artists"] {
                if let Some(x) = vals[0].get(k) {
                    post.insert(k.to_string(), x.clone());
                }
            }
            if let Some(t) = vals[0].get("playlist_title").filter(|t| t.is_string()) {
                post.insert("title".into(), t.clone());
            }
            post.insert("entries".into(), Value::Array(vals));
            parse(&Value::Object(post))
        }
    }
}

pub fn parse(v: &Value) -> Result<PhotoPost, String> {
    let entries: Vec<&Value> = match v.get("entries").and_then(Value::as_array) {
        Some(e) if !e.is_empty() => e.iter().filter(|x| x.is_object()).collect(),
        _ => vec![v],
    };
    if entries.len() > MAX_SLIDES {
        return Err(format!("{} slides: not an Instagram post", entries.len()));
    }
    let slides: Vec<Slide> = entries
        .iter()
        .map(|e| {
            let video = e.get("formats").and_then(Value::as_array).is_some_and(|f| !f.is_empty());
            Slide { image_url: if video { None } else { best_image(e) }, video }
        })
        .collect();
    if !slides.iter().any(|s| s.image_url.is_some()) {
        return Err("The post has no picture I can read.".into());
    }
    let text = |k: &str| v.get(k).and_then(Value::as_str).map(clean).filter(|s| !s.is_empty());
    let track = text("track");
    let artist = text("artist").or_else(|| {
        let a = v.get("artists")?.as_array()?;
        Some(clean(&a.iter().filter_map(Value::as_str).collect::<Vec<_>>().join(", "))).filter(|s| !s.is_empty())
    });
    let song_query = track.as_ref().map(|t| {
        let q = match &artist {
            Some(a) => format!("{a} {t}"),
            None => t.clone(),
        };
        q.chars().take(MAX_QUERY).collect::<String>()
    });
    Ok(PhotoPost { title: text("title"), author: text("channel").or_else(|| text("uploader")), slides, track, artist, song_query })
}

/// Control characters out, whitespace collapsed, length capped (these end up in a UI, a file name and a search).
fn clean(s: &str) -> String {
    s.chars().filter(|c| !c.is_control()).collect::<String>().split_whitespace().collect::<Vec<_>>().join(" ").chars().take(200).collect()
}

/// Only Instagram's own image CDNs over https (the URL comes out of a web page).
pub fn allowed_image_url(u: &str) -> bool {
    let Some(rest) = u.strip_prefix("https://") else { return false };
    let host = rest.split(['/', '?', '#']).next().unwrap_or("");
    if host.contains('@') || host.contains(':') || host.is_empty() {
        return false;
    }
    ["cdninstagram.com", "fbcdn.net", "instagram.com"].iter().any(|d| host == *d || host.ends_with(&format!(".{d}")))
}

/// The pixel area a thumbnail claims: explicit width x height, else the `sNNNxNNN` in Instagram's
/// `stp=` query, else (no size token: the original) as large as it gets.
fn area(t: &Value) -> u64 {
    let w = t.get("width").and_then(Value::as_u64);
    let h = t.get("height").and_then(Value::as_u64);
    if let (Some(w), Some(h)) = (w, h) {
        return w * h;
    }
    let url = t.get("url").and_then(Value::as_str).unwrap_or("");
    let stp = url.split(['?', '&']).find_map(|p| p.strip_prefix("stp=")).unwrap_or("");
    for tok in stp.split('_') {
        if let Some(sz) = tok.strip_prefix('s') {
            if let Some((a, b)) = sz.split_once('x') {
                if let (Ok(a), Ok(b)) = (a.parse::<u64>(), b.parse::<u64>()) {
                    return a * b;
                }
            }
        }
    }
    u64::MAX / 2
}

fn best_image(e: &Value) -> Option<String> {
    let thumbs = e.get("thumbnails").and_then(Value::as_array).map(Vec::as_slice).unwrap_or(&[]);
    let best = thumbs
        .iter()
        .filter(|t| t.get("url").and_then(Value::as_str).is_some_and(allowed_image_url))
        .enumerate()
        .max_by_key(|(i, t)| (area(t), *i)) // ties: the later one (yt-dlp lists the largest last)
        .and_then(|(_, t)| t.get("url")?.as_str().map(str::to_string));
    best.or_else(|| e.get("thumbnail").and_then(Value::as_str).filter(|u| allowed_image_url(u)).map(str::to_string))
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    const REAL: &str = include_str!("../tests/fixtures/instagram_photo_post.json");
    const CAROUSEL: &str = include_str!("../tests/fixtures/instagram_carousel_post.json");

    #[test]
    fn real_single_photo_post() {
        let p = parse(&serde_json::from_str(REAL).unwrap()).unwrap();
        assert_eq!(p.slides.len(), 1);
        assert!(!p.slides[0].video);
        // The original (no size token), not the 1080 or 150 px variants.
        let u = p.slides[0].image_url.as_deref().unwrap();
        assert!(u.contains("stp=dst-jpg_e35_tt6"), "{u}");
        assert!(!u.contains("s1080x1080"));
        assert_eq!(p.author.as_deref(), Some("example.account"));
        // Logged out, yt-dlp exposes no music for this post.
        assert_eq!((p.track, p.artist, p.song_query), (None, None, None));
    }

    #[test]
    fn carousel_with_a_video_slide() {
        let p = parse(&serde_json::from_str(CAROUSEL).unwrap()).unwrap();
        assert_eq!(p.slides.len(), 4);
        assert_eq!(p.slides.iter().filter(|s| s.video).count(), 1);
        assert!(p.slides[2].video && p.slides[2].image_url.is_none());
        assert!(p.slides[0].image_url.as_deref().unwrap().contains("slide0"));
        assert_eq!(p.author.as_deref(), Some("example.account"));
    }

    #[test]
    fn music_fields_when_present() {
        let v = json!({"channel": "a", "thumbnail": "https://scontent.cdninstagram.com/x.jpg", "track": "No  Signal\n", "artists": ["dreamsoda", "x"]});
        let p = parse(&v).unwrap();
        assert_eq!(p.song_query.as_deref(), Some("dreamsoda, x No Signal"));
        let only = parse(&json!({"thumbnail": "https://scontent.cdninstagram.com/x.jpg", "track": "Song"})).unwrap();
        assert_eq!(only.song_query.as_deref(), Some("Song"));
    }

    #[test]
    fn explicit_sizes_and_ties() {
        let v = json!({"thumbnails": [
            {"url": "https://a.cdninstagram.com/small.jpg", "width": 320, "height": 320},
            {"url": "https://a.cdninstagram.com/big.jpg", "width": 1080, "height": 1350},
            {"url": "https://a.cdninstagram.com/mid.jpg", "width": 640, "height": 800},
        ]});
        assert_eq!(parse(&v).unwrap().slides[0].image_url.as_deref(), Some("https://a.cdninstagram.com/big.jpg"));
    }

    #[test]
    fn hostile_urls_are_dropped() {
        for bad in [
            "http://scontent.cdninstagram.com/a.jpg",
            "https://evil.example/a.jpg",
            "https://cdninstagram.com.evil.example/a.jpg",
            "https://user@scontent.cdninstagram.com/a.jpg",
            "https://scontent.cdninstagram.com:8080/a.jpg",
            "file:///etc/passwd",
            "https://notcdninstagram.com/a.jpg",
        ] {
            assert!(!allowed_image_url(bad), "{bad}");
            assert!(parse(&json!({"thumbnails": [{"url": bad}]})).is_err(), "{bad}");
        }
        assert!(allowed_image_url("https://scontent-bom2-1.cdninstagram.com/v/a.jpg?x=1"));
        assert!(allowed_image_url("https://scontent.xx.fbcdn.net/v/a.jpg"));
    }

    #[test]
    fn nothing_to_show_is_an_error() {
        assert!(parse(&json!({"formats": [], "thumbnails": []})).is_err());
        assert!(parse(&json!({"_type": "playlist", "entries": [{"formats": [{"url": "x"}]}]})).is_err());
        let too_many: Vec<Value> = (0..21).map(|_| json!({"thumbnail": "https://a.cdninstagram.com/a.jpg"})).collect();
        assert!(parse(&json!({"_type": "playlist", "entries": too_many})).is_err());
    }

    #[test]
    fn parse_file_reads_every_slide_line() {
        let dir = std::env::temp_dir().join(format!("s2s_pp_{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let f = dir.join("p.json");
        let line = REAL.replace('\n', "");
        // One line: a single post.
        std::fs::write(&f, format!("{line}\n")).unwrap();
        assert_eq!(parse_file(&f).unwrap().slides.len(), 1);
        // A carousel: --print-to-file writes one line per slide.
        std::fs::write(&f, format!("{line}\n{line}\n\n{line}\n")).unwrap();
        let p = parse_file(&f).unwrap();
        assert_eq!(p.slides.len(), 3);
        assert!(p.slides.iter().all(|s| s.image_url.is_some()));
        // Too many lines and broken lines are errors, not panics.
        std::fs::write(&f, format!("{line}\n").repeat(MAX_SLIDES + 1)).unwrap();
        assert!(parse_file(&f).is_err());
        std::fs::write(&f, format!("{line}\n{{broken\n")).unwrap();
        assert!(parse_file(&f).is_err());
        assert!(parse_file(&dir.join("missing.json")).is_err());
        std::fs::remove_dir_all(&dir).ok();
    }
}
