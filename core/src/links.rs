//! Finding and normalising the video link inside text shared from another app.
//!
//! Instagram and YouTube share text like "Check this out! https://youtu.be/abc?si=xyz".
//! We pull the first usable link out, drop tracking parameters and rewrite it to one
//! canonical form so the same video always maps to the same cache key.

use serde::Serialize;
use url::Url;

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum Platform {
    Youtube,
    Instagram,
    Other,
}

#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct SharedLink {
    /// Canonical URL to hand to yt-dlp (never carries the timestamp: same video, same URL).
    pub url: String,
    pub platform: Platform,
    /// Video id / shortcode when known (used as a cache key), else a hash of the URL.
    pub key: String,
    /// Start time the link points at, in seconds (YouTube `t=`, `start=`, `#t=1m23s`).
    /// The section picker opens there for long videos.
    pub start_s: Option<f64>,
}

/// Finds the first video link in shared text and normalises it.
/// YouTube and Instagram links win over other links in the same text.
pub fn extract(text: &str) -> Option<SharedLink> {
    let candidates = candidate_urls(text);
    let mut fallback = None;
    for c in candidates {
        let Ok(u) = Url::parse(&c) else { continue };
        if !matches!(u.scheme(), "http" | "https") || u.host_str().is_none() {
            continue;
        }
        if let Some(l) = youtube(&u).or_else(|| instagram(&u)) {
            return Some(l);
        }
        if fallback.is_none() {
            let mut clean = u.clone();
            clean.set_fragment(None);
            let s = clean.to_string();
            fallback = Some(SharedLink { key: format!("u{:016x}", fnv1a(s.as_bytes())), url: s, platform: Platform::Other, start_s: None });
        }
    }
    fallback
}

fn candidate_urls(text: &str) -> Vec<String> {
    let mut out = Vec::new();
    for raw in text.split(|c: char| c.is_whitespace() || c == '<' || c == '>' || c == '"' || c == '\'') {
        let t = raw.trim_matches(|c: char| matches!(c, '(' | ')' | '[' | ']' | ',' | '.' | '!' | '?' | ';' | ':'));
        if t.is_empty() {
            continue;
        }
        let lower = t.to_ascii_lowercase();
        if lower.starts_with("http://") || lower.starts_with("https://") {
            // Strip anything glued to the end after a closing bracket etc.
            out.push(t.to_string());
        } else if looks_like_bare_link(&lower) {
            out.push(format!("https://{t}"));
        }
    }
    out
}

fn looks_like_bare_link(lower: &str) -> bool {
    const HOSTS: [&str; 8] = [
        "youtu.be/", "youtube.com/", "www.youtube.com/", "m.youtube.com/", "music.youtube.com/",
        "instagram.com/", "www.instagram.com/", "instagr.am/",
    ];
    HOSTS.iter().any(|h| lower.starts_with(h))
}

fn host(u: &Url) -> String {
    u.host_str().unwrap_or("").trim_start_matches("www.").to_ascii_lowercase()
}

fn valid_yt_id(id: &str) -> bool {
    id.len() == 11 && id.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')
}

fn youtube(u: &Url) -> Option<SharedLink> {
    let h = host(u);
    let segs: Vec<&str> = u.path_segments().map(|s| s.filter(|x| !x.is_empty()).collect()).unwrap_or_default();
    let (id, shorts) = match h.as_str() {
        "youtu.be" => (segs.first().map(|s| s.to_string())?, false),
        "youtube.com" | "m.youtube.com" | "music.youtube.com" | "youtube-nocookie.com" => match segs.as_slice() {
            ["watch"] => (u.query_pairs().find(|(k, _)| k == "v").map(|(_, v)| v.into_owned())?, false),
            ["shorts", id, ..] => (id.to_string(), true),
            ["live", id, ..] | ["embed", id, ..] | ["v", id, ..] => (id.to_string(), false),
            _ => return None,
        },
        _ => return None,
    };
    if !valid_yt_id(&id) {
        return None;
    }
    let url = if shorts {
        format!("https://www.youtube.com/shorts/{id}")
    } else {
        format!("https://www.youtube.com/watch?v={id}")
    };
    Some(SharedLink { url, platform: Platform::Youtube, key: format!("yt_{id}"), start_s: youtube_start(u) })
}

/// The timestamp of a YouTube link: `?t=83`, `?t=83s`, `?t=1m23s`, `?start=83`, `#t=1h2m3s`.
/// The query wins over the fragment; 0 and unreadable values mean none.
fn youtube_start(u: &Url) -> Option<f64> {
    let from_query = u
        .query_pairs()
        .find(|(k, _)| k == "t" || k == "start" || k == "time_continue")
        .and_then(|(_, v)| parse_timestamp(&v));
    let from_fragment = || {
        u.fragment()?
            .split('&')
            .find_map(|p| p.strip_prefix("t=").or_else(|| p.strip_prefix("start=")))
            .and_then(parse_timestamp)
    };
    from_query.or_else(from_fragment).filter(|s| *s > 0.0)
}

/// "83", "83s", "83.5", "1m23s", "1h2m3s", "2m", "1:23", "1:02:03" → seconds.
pub fn parse_timestamp(text: &str) -> Option<f64> {
    let t = text.trim().to_ascii_lowercase();
    if t.is_empty() {
        return None;
    }
    if t.contains(':') {
        let parts: Vec<&str> = t.split(':').collect();
        if parts.len() > 3 || parts.iter().any(|p| p.is_empty()) {
            return None;
        }
        let mut total = 0.0;
        for (i, p) in parts.iter().enumerate() {
            let v: f64 = p.parse().ok()?;
            // Minutes and seconds after the first field must be < 60.
            if v < 0.0 || (i > 0 && v >= 60.0) {
                return None;
            }
            total = total * 60.0 + v;
        }
        return Some(total);
    }
    if let Ok(v) = t.parse::<f64>() {
        return (v.is_finite() && v >= 0.0).then_some(v);
    }
    let mut total = 0.0;
    let mut num = String::new();
    let mut seen_unit = false;
    for c in t.chars() {
        if c.is_ascii_digit() || c == '.' {
            num.push(c);
            continue;
        }
        let mult = match c {
            'h' => 3600.0,
            'm' => 60.0,
            's' => 1.0,
            _ => return None,
        };
        let v: f64 = num.parse().ok()?;
        total += v * mult;
        num.clear();
        seen_unit = true;
    }
    if !num.is_empty() || !seen_unit {
        return None;
    }
    Some(total)
}

fn instagram(u: &Url) -> Option<SharedLink> {
    let h = host(u);
    if !matches!(h.as_str(), "instagram.com" | "m.instagram.com" | "instagr.am") {
        return None;
    }
    let segs: Vec<&str> = u.path_segments().map(|s| s.filter(|x| !x.is_empty()).collect()).unwrap_or_default();
    // /share/reel/<token>, /share/r/<token>, /share/p/<token>: the token is a redirect id, not a
    // shortcode, so keep the link as is (minus tracking query) and let yt-dlp follow it.
    if segs.first() == Some(&"share") {
        if segs.len() < 2 || !segs.iter().all(|s| s.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_')) {
            return None;
        }
        let path = segs.join("/");
        return Some(SharedLink {
            url: format!("https://www.instagram.com/{path}/"),
            platform: Platform::Instagram,
            key: format!("igs_{}", segs.last().unwrap()),
            start_s: None,
        });
    }
    // /reel/<code>, /reels/<code>, /p/<code>, /tv/<code>, optionally preceded by /<username>/
    let pos = segs.iter().position(|s| matches!(*s, "reel" | "reels" | "p" | "tv"))?;
    let kind = segs[pos];
    let code = segs.get(pos + 1)?;
    if code.is_empty() || code.len() > 64 || !code.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-' || b == b'_') {
        return None;
    }
    let kind = match kind {
        "reels" => "reel",
        k => k,
    };
    Some(SharedLink {
        url: format!("https://www.instagram.com/{kind}/{code}/"),
        platform: Platform::Instagram,
        key: format!("ig_{code}"),
        start_s: None,
    })
}

pub(crate) fn fnv1a(bytes: &[u8]) -> u64 {
    let mut h: u64 = 0xcbf29ce484222325;
    for b in bytes {
        h ^= *b as u64;
        h = h.wrapping_mul(0x100000001b3);
    }
    h
}

#[cfg(test)]
mod tests {
    use super::*;

    fn url_of(t: &str) -> String {
        extract(t).expect("link").url
    }

    #[test]
    fn youtube_forms() {
        assert_eq!(url_of("https://youtu.be/dQw4w9WgXcQ?si=abc123"), "https://www.youtube.com/watch?v=dQw4w9WgXcQ");
        assert_eq!(
            url_of("watch this https://www.youtube.com/watch?v=dQw4w9WgXcQ&feature=share&pp=xyz"),
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ"
        );
        assert_eq!(url_of("https://m.youtube.com/watch?app=desktop&v=dQw4w9WgXcQ"), "https://www.youtube.com/watch?v=dQw4w9WgXcQ");
        assert_eq!(url_of("https://youtube.com/shorts/abcdefghijk?si=Zz"), "https://www.youtube.com/shorts/abcdefghijk");
        assert_eq!(url_of("youtu.be/dQw4w9WgXcQ"), "https://www.youtube.com/watch?v=dQw4w9WgXcQ");
        let l = extract("https://music.youtube.com/watch?v=dQw4w9WgXcQ&list=RD").unwrap();
        assert_eq!(l.platform, Platform::Youtube);
        assert_eq!(l.key, "yt_dQw4w9WgXcQ");
    }

    #[test]
    fn instagram_forms() {
        assert_eq!(
            url_of("https://www.instagram.com/reel/C1a2B3c4D5e/?igsh=MWQ1ZGUxMzBkMA=="),
            "https://www.instagram.com/reel/C1a2B3c4D5e/"
        );
        assert_eq!(url_of("https://instagram.com/reels/C1a2B3c4D5e"), "https://www.instagram.com/reel/C1a2B3c4D5e/");
        assert_eq!(url_of("https://www.instagram.com/p/Cxyz_-123/?utm_source=ig_web_copy_link"), "https://www.instagram.com/p/Cxyz_-123/");
        assert_eq!(url_of("https://www.instagram.com/someuser/reel/ABCdef123/"), "https://www.instagram.com/reel/ABCdef123/");
        assert_eq!(url_of("https://www.instagram.com/tv/ABC/"), "https://www.instagram.com/tv/ABC/");
        assert_eq!(extract("https://www.instagram.com/reel/ABC/").unwrap().key, "ig_ABC");
        // Share links carry a redirect token: kept as is, only the query goes.
        assert_eq!(
            url_of("https://www.instagram.com/share/reel/BAabc123XyZ?igsh=abc"),
            "https://www.instagram.com/share/reel/BAabc123XyZ/"
        );
        assert_eq!(url_of("https://instagram.com/share/r/_abc-1/"), "https://www.instagram.com/share/r/_abc-1/");
        assert_eq!(extract("https://www.instagram.com/share/r/_abc-1/").unwrap().platform, Platform::Instagram);
    }

    #[test]
    fn youtube_timestamps_kept_apart_from_url() {
        let l = extract("https://youtu.be/dQw4w9WgXcQ?t=83&si=abc").unwrap();
        assert_eq!(l.url, "https://www.youtube.com/watch?v=dQw4w9WgXcQ");
        assert_eq!(l.key, "yt_dQw4w9WgXcQ");
        assert_eq!(l.start_s, Some(83.0));
        assert_eq!(extract("https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=1m23s").unwrap().start_s, Some(83.0));
        assert_eq!(extract("https://www.youtube.com/watch?v=dQw4w9WgXcQ&t=83s").unwrap().start_s, Some(83.0));
        assert_eq!(extract("https://www.youtube.com/watch?v=dQw4w9WgXcQ#t=1h2m3s").unwrap().start_s, Some(3723.0));
        assert_eq!(extract("https://www.youtube.com/embed/dQw4w9WgXcQ?start=45").unwrap().start_s, Some(45.0));
        assert_eq!(extract("https://youtube.com/live/dQw4w9WgXcQ?t=2m").unwrap().start_s, Some(120.0));
        // Query wins over the fragment.
        assert_eq!(extract("https://youtu.be/dQw4w9WgXcQ?t=10#t=20").unwrap().start_s, Some(10.0));
        // No / zero / junk timestamps: none.
        assert_eq!(extract("https://youtu.be/dQw4w9WgXcQ").unwrap().start_s, None);
        assert_eq!(extract("https://youtu.be/dQw4w9WgXcQ?t=0").unwrap().start_s, None);
        assert_eq!(extract("https://youtu.be/dQw4w9WgXcQ?t=abc").unwrap().start_s, None);
        assert_eq!(extract("https://www.instagram.com/reel/ABC/?t=5").unwrap().start_s, None);
    }

    #[test]
    fn timestamp_forms() {
        assert_eq!(parse_timestamp("83"), Some(83.0));
        assert_eq!(parse_timestamp("83.5"), Some(83.5));
        assert_eq!(parse_timestamp("1m23s"), Some(83.0));
        assert_eq!(parse_timestamp("1H2M3S"), Some(3723.0));
        assert_eq!(parse_timestamp("1:23"), Some(83.0));
        assert_eq!(parse_timestamp("1:02:03"), Some(3723.0));
        assert_eq!(parse_timestamp(" 12:03 "), Some(723.0));
        assert_eq!(parse_timestamp("1:75"), None);
        assert_eq!(parse_timestamp("1::2"), None);
        assert_eq!(parse_timestamp("1:2:3:4"), None);
        assert_eq!(parse_timestamp("12x"), None);
        assert_eq!(parse_timestamp("5m3"), None);
        assert_eq!(parse_timestamp(""), None);
        assert_eq!(parse_timestamp("-5"), None);
    }

    #[test]
    fn prefers_video_link_and_trims_punctuation() {
        let t = "See https://example.com/blog and (https://youtu.be/dQw4w9WgXcQ).";
        assert_eq!(url_of(t), "https://www.youtube.com/watch?v=dQw4w9WgXcQ");
    }

    #[test]
    fn other_and_none() {
        let l = extract("https://vimeo.com/22439234#t=3").unwrap();
        assert_eq!(l.platform, Platform::Other);
        assert_eq!(l.url, "https://vimeo.com/22439234");
        assert!(extract("no links here").is_none());
        assert!(extract("ftp://youtube.com/watch?v=dQw4w9WgXcQ").is_none());
        // Instagram profile is not a video: falls back to "other".
        assert_eq!(extract("https://www.instagram.com/someuser/").unwrap().platform, Platform::Other);
        // Bad YouTube id: not treated as YouTube.
        assert_eq!(extract("https://youtu.be/short").unwrap().platform, Platform::Other);
    }
}
