//! Checks produced files against WhatsApp's sticker rules, ported from the official sample's
//! `StickerPackValidator.java` (github.com/WhatsApp/stickers, Android). WhatsApp rejects a whole
//! pack when one file is off, so we check before a file ever enters the store.

use serde::Serialize;

pub const STATIC_STICKER_MAX_BYTES: u64 = 100 * 1024;
pub const STICKER_SIDE: u32 = 512;
pub const TRAY_MAX_BYTES: u64 = 50 * 1024;
pub const TRAY_SIDE_MIN: u32 = 24;
pub const TRAY_SIDE_MAX: u32 = 512;
pub const SOUND_MAX_BYTES: u64 = 256 * 1024;
/// Recommended size: WhatsApp's README asks to aim for at most 100 KB.
pub const SOUND_SOFT_MAX_BYTES: u64 = 100 * 1024;
/// WhatsApp's hard limit for a sticker sound.
pub const SOUND_MAX_MS: u64 = 10_000;
/// Encoders may round the last Opus frame; allow this much over the app's clip limit
/// (never over WhatsApp's 10 s).
pub const SOUND_SLACK_MS: u64 = 60;
pub const NAME_MAX_CHARS: usize = 128;
pub const EMOJI_MAX: usize = 3;
pub const A11Y_MAX_CHARS: usize = 125;
pub const STICKERS_MIN: usize = 3;
pub const STICKERS_MAX: usize = 30;

#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct ImageInfo {
    pub width: u32,
    pub height: u32,
    pub animated: bool,
    pub bytes: u64,
}

#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct SoundInfo {
    pub duration_ms: u64,
    pub channels: u8,
    pub bytes: u64,
    /// Set when the file is valid but bigger than the recommended 100 KB.
    pub warning: Option<String>,
}

fn starts_with(b: &[u8], off: usize, s: &[u8]) -> bool {
    b.len() >= off + s.len() && &b[off..off + s.len()] == s
}

fn u32le(b: &[u8], o: usize) -> u32 {
    u32::from_le_bytes([b[o], b[o + 1], b[o + 2], b[o + 3]])
}

fn u24le(b: &[u8], o: usize) -> u32 {
    b[o] as u32 | (b[o + 1] as u32) << 8 | (b[o + 2] as u32) << 16
}

/// Reads size and animation flag of a WebP file (VP8, VP8L or VP8X).
pub fn webp_info(b: &[u8]) -> Result<ImageInfo, String> {
    if !(starts_with(b, 0, b"RIFF") && starts_with(b, 8, b"WEBP")) || b.len() < 30 {
        return Err("not a WebP file".into());
    }
    let (width, height, animated) = match &b[12..16] {
        b"VP8X" => (u24le(b, 24) + 1, u24le(b, 27) + 1, b[20] & 0x02 != 0),
        b"VP8 " => {
            // Payload at 20: 3-byte frame tag, start code 9d 01 2a, then 14-bit width/height.
            if !starts_with(b, 23, &[0x9d, 0x01, 0x2a]) {
                return Err("broken VP8 header".into());
            }
            let w = (u16::from_le_bytes([b[26], b[27]]) & 0x3fff) as u32;
            let h = (u16::from_le_bytes([b[28], b[29]]) & 0x3fff) as u32;
            (w, h, false)
        }
        b"VP8L" => {
            if b[20] != 0x2f {
                return Err("broken VP8L header".into());
            }
            let bits = u32le(b, 21);
            ((bits & 0x3fff) + 1, ((bits >> 14) & 0x3fff) + 1, false)
        }
        _ => return Err("unknown WebP chunk".into()),
    };
    Ok(ImageInfo { width, height, animated, bytes: b.len() as u64 })
}

/// A static sticker: 512x512 WebP, not animated, at most 100 KB.
pub fn check_static_sticker(b: &[u8]) -> Result<ImageInfo, String> {
    let info = webp_info(b)?;
    if info.width != STICKER_SIDE || info.height != STICKER_SIDE {
        return Err(format!("sticker must be 512x512, got {}x{}", info.width, info.height));
    }
    if info.animated {
        return Err("sticker must be static (packs here are static)".into());
    }
    if info.bytes > STATIC_STICKER_MAX_BYTES {
        return Err(format!("sticker is {} KB, limit is 100 KB", info.bytes / 1024));
    }
    Ok(info)
}

/// Tray icon: PNG, 24..=512 px (WhatsApp recommends 96x96), at most 50 KB.
pub fn check_tray_png(b: &[u8]) -> Result<ImageInfo, String> {
    if b.len() < 24 || !starts_with(b, 0, &[0x89, b'P', b'N', b'G', 0x0d, 0x0a, 0x1a, 0x0a]) || !starts_with(b, 12, b"IHDR") {
        return Err("tray icon is not a PNG".into());
    }
    let w = u32::from_be_bytes([b[16], b[17], b[18], b[19]]);
    let h = u32::from_be_bytes([b[20], b[21], b[22], b[23]]);
    if !(TRAY_SIDE_MIN..=TRAY_SIDE_MAX).contains(&w) || !(TRAY_SIDE_MIN..=TRAY_SIDE_MAX).contains(&h) {
        return Err(format!("tray icon must be 24..512 px, got {w}x{h}"));
    }
    if b.len() as u64 > TRAY_MAX_BYTES {
        return Err(format!("tray icon is {} KB, limit is 50 KB", b.len() / 1024));
    }
    Ok(ImageInfo { width: w, height: h, animated: false, bytes: b.len() as u64 })
}

/// Ogg Opus sound, checked the way WhatsApp does: an "OggS" page holding "OpusHead", duration
/// from the last page's granule position minus pre-skip at 48 kHz. `max_ms` is the app's limit.
pub fn check_opus(b: &[u8], max_ms: u64) -> Result<SoundInfo, String> {
    if b.is_empty() {
        return Err("sound file is empty".into());
    }
    if !(b.len() >= 47 && starts_with(b, 0, b"OggS") && starts_with(b, 28, b"OpusHead")) {
        return Err("sound must be Opus audio in an Ogg container".into());
    }
    if b.len() as u64 > SOUND_MAX_BYTES {
        return Err(format!("sound is {} KB, limit is 256 KB", b.len() / 1024));
    }
    let channels = b[37];
    if channels != 1 {
        return Err(format!("sound must be mono, has {channels} channels"));
    }
    let pre_skip = u16::from_le_bytes([b[38], b[39]]) as u64;
    let mut duration_ms = None;
    let mut i = b.len().saturating_sub(27);
    loop {
        if starts_with(b, i, b"OggS") {
            let mut g = [0u8; 8];
            g.copy_from_slice(&b[i + 6..i + 14]);
            let granule = u64::from_le_bytes(g);
            if granule > pre_skip && granule != u64::MAX {
                duration_ms = Some((granule - pre_skip) * 1000 / 48_000);
            }
            break;
        }
        if i == 0 {
            break;
        }
        i -= 1;
    }
    let duration_ms = duration_ms.ok_or("cannot read the sound's duration")?;
    let limit = max_ms.min(SOUND_MAX_MS);
    if duration_ms > (limit + SOUND_SLACK_MS).min(SOUND_MAX_MS) {
        return Err(format!("sound is {duration_ms} ms, limit is {limit} ms"));
    }
    let warning = (b.len() as u64 > SOUND_SOFT_MAX_BYTES)
        .then(|| format!("sound is {} KB; WhatsApp recommends at most 100 KB", b.len() / 1024));
    Ok(SoundInfo { duration_ms, channels, bytes: b.len() as u64, warning })
}

/// Pack identifier, name and publisher: 1..=128 chars of `[\w-.,'\s]`, no "..".
pub fn check_pack_string(what: &str, s: &str) -> Result<(), String> {
    if s.trim().is_empty() {
        return Err(format!("{what} is empty"));
    }
    if s.chars().count() > NAME_MAX_CHARS {
        return Err(format!("{what} is longer than 128 characters"));
    }
    if !s.chars().all(allowed_pack_char) {
        return Err(format!("{what} may only use letters, digits, space and _ - . , '"));
    }
    if s.contains("..") {
        return Err(format!("{what} cannot contain .."));
    }
    Ok(())
}

/// Java's `\w` without UNICODE_CHARACTER_CLASS is ASCII only.
pub fn allowed_pack_char(c: char) -> bool {
    c.is_ascii_alphanumeric() || matches!(c, '_' | '-' | '.' | ',' | '\'' | ' ')
}

/// Makes any user-typed name pass `check_pack_string`.
pub fn sanitize_pack_string(s: &str, fallback: &str) -> String {
    let mut out: String = s.chars().map(|c| if allowed_pack_char(c) { c } else { ' ' }).collect();
    while out.contains("..") {
        out = out.replace("..", ".");
    }
    let out: String = out.split_whitespace().collect::<Vec<_>>().join(" ");
    let out: String = out.chars().take(NAME_MAX_CHARS).collect();
    let out = out.trim().to_string();
    if out.is_empty() || out.chars().all(|c| matches!(c, '.' | ',' | '\'' | '-' | '_')) {
        fallback.to_string()
    } else {
        out
    }
}

/// Asset file names: 1..=128 chars, no '/', no "..", expected extension.
pub fn check_file_name(name: &str, ext: &str) -> Result<(), String> {
    if name.is_empty() || name.chars().count() > NAME_MAX_CHARS {
        return Err(format!("file name '{name}' must be 1..128 characters"));
    }
    if name.contains('/') || name.contains('\\') || name.contains("..") {
        return Err(format!("file name '{name}' cannot contain / or .."));
    }
    if !name.ends_with(ext) || name.len() <= ext.len() {
        return Err(format!("file name '{name}' must end in {ext}"));
    }
    Ok(())
}

pub fn check_emojis(emojis: &[String]) -> Result<(), String> {
    if emojis.is_empty() {
        return Err("a sticker needs at least one emoji".into());
    }
    if emojis.len() > EMOJI_MAX {
        return Err("a sticker can have at most 3 emoji".into());
    }
    if emojis.iter().any(|e| e.trim().is_empty() || e.contains(',')) {
        return Err("emoji entries cannot be empty or contain commas".into());
    }
    Ok(())
}

#[cfg(test)]
pub(crate) mod fixtures {
    /// Minimal VP8X WebP header, as Android's Bitmap.compress writes for images with alpha.
    pub fn webp_vp8x(w: u32, h: u32, animated: bool, total: usize) -> Vec<u8> {
        let mut b = Vec::new();
        b.extend_from_slice(b"RIFF");
        b.extend_from_slice(&((total as u32) - 8).to_le_bytes());
        b.extend_from_slice(b"WEBPVP8X");
        b.extend_from_slice(&10u32.to_le_bytes());
        b.push(if animated { 0x12 } else { 0x10 });
        b.extend_from_slice(&[0, 0, 0]);
        b.extend_from_slice(&(w - 1).to_le_bytes()[..3]);
        b.extend_from_slice(&(h - 1).to_le_bytes()[..3]);
        b.resize(total, 0);
        b
    }

    pub fn webp_vp8(w: u16, h: u16) -> Vec<u8> {
        let mut b = Vec::new();
        b.extend_from_slice(b"RIFF\0\0\0\0WEBPVP8 ");
        b.extend_from_slice(&100u32.to_le_bytes());
        b.extend_from_slice(&[0, 0, 0, 0x9d, 0x01, 0x2a]);
        b.extend_from_slice(&w.to_le_bytes());
        b.extend_from_slice(&h.to_le_bytes());
        b.resize(120, 0);
        b
    }

    pub fn png(w: u32, h: u32, total: usize) -> Vec<u8> {
        let mut b = vec![0x89, b'P', b'N', b'G', 0x0d, 0x0a, 0x1a, 0x0a, 0, 0, 0, 13];
        b.extend_from_slice(b"IHDR");
        b.extend_from_slice(&w.to_be_bytes());
        b.extend_from_slice(&h.to_be_bytes());
        b.resize(total, 0);
        b
    }

    fn ogg_page(granule: u64, payload: &[u8]) -> Vec<u8> {
        let mut p = b"OggS\0\0".to_vec();
        p.extend_from_slice(&granule.to_le_bytes());
        p.extend_from_slice(&[0u8; 12]);
        p.push(1);
        p.push(payload.len() as u8);
        p.extend_from_slice(payload);
        p
    }

    /// Ogg Opus with `channels`, pre-skip 312 and a last page ending at `duration_ms`.
    pub fn opus(channels: u8, duration_ms: u64, total: usize) -> Vec<u8> {
        let mut head = b"OpusHead".to_vec();
        head.push(1);
        head.push(channels);
        head.extend_from_slice(&312u16.to_le_bytes());
        head.extend_from_slice(&48000u32.to_le_bytes());
        head.extend_from_slice(&[0, 0, 0]);
        let mut b = ogg_page(0, &head);
        b.extend(ogg_page(0, b"OpusTags\0\0\0\0\0\0\0\0"));
        let filler = total.saturating_sub(b.len() + 28 + 1);
        b.extend(std::iter::repeat_n(0x55u8, filler));
        b.extend(ogg_page(312 + duration_ms * 48, &[0]));
        b
    }
}

#[cfg(test)]
mod tests {
    use super::fixtures::*;
    use super::*;

    #[test]
    fn webp_variants() {
        let i = check_static_sticker(&webp_vp8x(512, 512, false, 4000)).unwrap();
        assert_eq!((i.width, i.height, i.animated), (512, 512, false));
        assert!(check_static_sticker(&webp_vp8x(512, 512, true, 4000)).unwrap_err().contains("static"));
        assert!(check_static_sticker(&webp_vp8x(500, 512, false, 4000)).unwrap_err().contains("512x512"));
        assert!(check_static_sticker(&webp_vp8x(512, 512, false, 101 * 1024)).unwrap_err().contains("100 KB"));
        assert_eq!(webp_info(&webp_vp8(512, 512)).unwrap().width, 512);
        assert!(webp_info(b"RIFF....WAVEfmt ................").is_err());
    }

    #[test]
    fn tray() {
        assert!(check_tray_png(&png(96, 96, 3000)).is_ok());
        assert!(check_tray_png(&png(600, 600, 3000)).is_err());
        assert!(check_tray_png(&png(96, 96, 51 * 1024)).is_err());
        assert!(check_tray_png(&webp_vp8(96, 96)).is_err());
    }

    #[test]
    fn opus_rules() {
        let ok = check_opus(&opus(1, 4000, 20_000), 10_000).unwrap();
        assert_eq!(ok.duration_ms, 4000);
        assert!(ok.warning.is_none());
        // Exactly 10 s passes; over WhatsApp's 10 s never does.
        assert!(check_opus(&opus(1, 10_000, 40_000), 10_000).is_ok());
        assert!(check_opus(&opus(1, 10_040, 40_000), 10_000).unwrap_err().contains("limit"));
        // Slack applies under a lower app limit.
        assert!(check_opus(&opus(1, 5_040, 40_000), 5_000).is_ok());
        assert!(check_opus(&opus(2, 3000, 20_000), 10_000).unwrap_err().contains("mono"));
        assert!(check_opus(&opus(1, 3000, 257 * 1024), 10_000).unwrap_err().contains("256 KB"));
        assert!(check_opus(&opus(1, 3000, 120 * 1024), 10_000).unwrap().warning.is_some());
        assert!(check_opus(b"", 10_000).is_err());
        assert!(check_opus(&png(1, 1, 100), 10_000).is_err());
    }

    #[test]
    fn pack_strings() {
        assert!(check_pack_string("name", "My sounds 1").is_ok());
        assert!(check_pack_string("name", "Bad/name").is_err());
        assert!(check_pack_string("name", "a..b").is_err());
        assert!(check_pack_string("name", "").is_err());
        assert!(check_pack_string("name", "Gaana 🎵").is_err());
        assert_eq!(sanitize_pack_string("Gaana 🎵  hits!!", "x"), "Gaana hits");
        assert_eq!(sanitize_pack_string("🎵🎵", "My sounds 2"), "My sounds 2");
        assert_eq!(sanitize_pack_string("a...b", "x"), "a.b");
        assert!(check_pack_string("name", &sanitize_pack_string(&"x".repeat(300), "y")).is_ok());
    }

    #[test]
    fn file_names_and_emoji() {
        assert!(check_file_name("abc.opus", ".opus").is_ok());
        assert!(check_file_name(".opus", ".opus").is_err());
        assert!(check_file_name("a/b.opus", ".opus").is_err());
        assert!(check_file_name("a..b.opus", ".opus").is_err());
        assert!(check_file_name(&format!("{}.opus", "a".repeat(130)), ".opus").is_err());
        assert!(check_emojis(&["🔊".into()]).is_ok());
        assert!(check_emojis(&[]).is_err());
        assert!(check_emojis(&["a".into(), "b".into(), "c".into(), "d".into()]).is_err());
    }
}
