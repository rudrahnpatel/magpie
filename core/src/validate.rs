//! Checks produced files against WhatsApp's sticker rules, ported from the official sample's
//! `StickerPackValidator.java` (github.com/WhatsApp/stickers, Android). WhatsApp rejects a whole
//! pack when one file is off, so we check before a file ever enters the store.

use serde::Serialize;

pub const STATIC_STICKER_MAX_BYTES: u64 = 100 * 1024;
pub const ANIMATED_STICKER_MAX_BYTES: u64 = 500 * 1024;
/// WhatsApp: every frame of an animated sticker lasts at least 8 ms ...
pub const ANIMATED_FRAME_MIN_MS: u32 = 8;
/// ... and the whole animation at most 10 s.
pub const ANIMATED_TOTAL_MAX_MS: u64 = 10_000;
/// Upper bound on ANMF frames we will collect (10 s at the 8 ms minimum is 1250); bounds memory
/// for hostile files.
pub const ANIMATED_MAX_FRAMES: usize = 5_000;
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

/// One ANMF frame of an animated WebP.
#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct AnimFrame {
    pub x: u32,
    pub y: u32,
    pub width: u32,
    pub height: u32,
    pub duration_ms: u32,
}

#[derive(Debug, Clone, PartialEq, Serialize)]
pub struct AnimInfo {
    pub width: u32,
    pub height: u32,
    pub bytes: u64,
    pub loop_count: u16,
    pub frame_count: usize,
    pub duration_ms: u64,
    pub min_frame_ms: u32,
    pub max_frame_ms: u32,
    pub first_frame: Option<AnimFrame>,
}

/// Walks the RIFF chunks of an animated WebP: VP8X canvas, ANIM loop count, every ANMF frame.
pub fn anim_info(b: &[u8]) -> Result<AnimInfo, String> {
    let base = webp_info(b)?;
    if !base.animated {
        return Err("not an animated WebP".into());
    }
    let mut loop_count = 0u16;
    let mut frames: Vec<AnimFrame> = Vec::new();
    let mut i = 12usize;
    while i + 8 <= b.len() {
        let id = &b[i..i + 4];
        let size = u32le(b, i + 4) as usize;
        let data = i + 8;
        if data.checked_add(size).is_none_or(|end| end > b.len()) {
            return Err(format!("WebP chunk {} runs past the end of the file", String::from_utf8_lossy(id)));
        }
        match id {
            b"ANIM" if size >= 6 => loop_count = u16::from_le_bytes([b[data + 4], b[data + 5]]),
            b"ANMF" => {
                if size < 16 {
                    return Err("broken ANMF frame".into());
                }
                if frames.len() >= ANIMATED_MAX_FRAMES {
                    return Err("animated WebP has too many frames".into());
                }
                frames.push(AnimFrame {
                    x: u24le(b, data) * 2,
                    y: u24le(b, data + 3) * 2,
                    width: u24le(b, data + 6) + 1,
                    height: u24le(b, data + 9) + 1,
                    duration_ms: u24le(b, data + 12),
                });
            }
            _ => {}
        }
        i = data + size + (size & 1); // fits: checked above
    }
    if frames.is_empty() {
        return Err("animated WebP has no frames".into());
    }
    Ok(AnimInfo {
        width: base.width,
        height: base.height,
        bytes: base.bytes,
        loop_count,
        frame_count: frames.len(),
        duration_ms: frames.iter().map(|f| f.duration_ms as u64).sum(),
        min_frame_ms: frames.iter().map(|f| f.duration_ms).min().unwrap_or(0),
        max_frame_ms: frames.iter().map(|f| f.duration_ms).max().unwrap_or(0),
        first_frame: frames.first().cloned(),
    })
}

/// An animated sticker: 512x512 animated WebP, at most 500 KB, every frame at least 8 ms, at
/// most 10 s in total, and a first frame that covers the whole canvas (WhatsApp shows the first
/// frame as the still preview).
pub fn check_animated_sticker(b: &[u8]) -> Result<AnimInfo, String> {
    let info = webp_info(b)?;
    if info.width != STICKER_SIDE || info.height != STICKER_SIDE {
        return Err(format!("sticker must be 512x512, got {}x{}", info.width, info.height));
    }
    if !info.animated {
        return Err("sticker must be animated (this pack is animated)".into());
    }
    if info.bytes > ANIMATED_STICKER_MAX_BYTES {
        return Err(format!("animated sticker is {} KB, limit is 500 KB", info.bytes / 1024));
    }
    let a = anim_info(b)?;
    if a.min_frame_ms < ANIMATED_FRAME_MIN_MS {
        return Err(format!("a frame lasts {} ms, minimum is {ANIMATED_FRAME_MIN_MS} ms", a.min_frame_ms));
    }
    if a.duration_ms > ANIMATED_TOTAL_MAX_MS {
        return Err(format!("animation lasts {} ms, limit is {ANIMATED_TOTAL_MAX_MS} ms", a.duration_ms));
    }
    if a.frame_count < 2 {
        // libwebp merges identical frames: a video that never changes ends up as one frame,
        // which WhatsApp's validator rejects as not animated.
        return Err("animated sticker has only one frame".into());
    }
    let f = a.first_frame.as_ref().unwrap();
    if f.x != 0 || f.y != 0 || f.width != STICKER_SIDE || f.height != STICKER_SIDE {
        return Err(format!(
            "first frame must cover the whole 512x512 sticker, it is {}x{} at {},{}",
            f.width, f.height, f.x, f.y
        ));
    }
    Ok(a)
}

/// [check_animated_sticker] plus [check_first_frame_content]: for files being made or added.
/// Stored packs are only checked structurally ([check_sticker]), so a pack already in WhatsApp
/// never turns "not ready" under a newer content rule, and listing packs decodes nothing.
pub fn check_new_animated_sticker(b: &[u8]) -> Result<AnimInfo, String> {
    let a = check_animated_sticker(b)?;
    check_first_frame_content(b)?;
    Ok(a)
}

/// [check_sticker] for a file being made or added (animated: also the first-frame content check).
pub fn check_new_sticker(b: &[u8], animated: bool) -> Result<(), String> {
    if animated {
        check_new_animated_sticker(b).map(|_| ())
    } else {
        check_static_sticker(b).map(|_| ())
    }
}

/// Frames looked at after the first one by [check_first_frame_content].
const FIRST_FRAME_COMPARE: usize = 6;

/// Share of the opaque pixels in the most common colour (4 bits per channel), the opaque count,
/// and whether the opaque area is a shape rather than its bounding rectangle. RGBA canvas.
fn flatness(px: &[u8], w: usize) -> (f64, usize, bool) {
    let mut bins = vec![0u32; 4096];
    let (mut n, mut x0, mut y0, mut x1, mut y1) = (0usize, usize::MAX, usize::MAX, 0usize, 0usize);
    for (i, p) in px.chunks_exact(4).enumerate() {
        if p[3] < 128 {
            continue;
        }
        n += 1;
        bins[((p[0] as usize >> 4) << 8) | ((p[1] as usize >> 4) << 4) | (p[2] as usize >> 4)] += 1;
        let (x, y) = (i % w, i / w);
        x0 = x0.min(x);
        y0 = y0.min(y);
        x1 = x1.max(x);
        y1 = y1.max(y);
    }
    if n == 0 {
        return (0.0, 0, false);
    }
    let top = *bins.iter().max().unwrap() as f64 / n as f64;
    let rect = (x1 - x0 + 1) * (y1 - y0 + 1);
    (top, n, (n as f64) < rect as f64 * 0.97)
}

/// WhatsApp shows an animated sticker's first frame whenever it isn't playing, and the loop rests
/// on it, so that frame must be the real picture. Rejects a first frame whose visible area is one
/// flat colour *in the shape of a subject* (not a rectangle: a clip that opens on a black or white
/// card is a legit, if dull, sticker) while the frames after it are not flat: the "white
/// silhouette" a cut-out showed when its picture stream started a frame after its outline stream.
/// Files libwebp can't decode were already judged on their structure and are left alone here.
pub fn check_first_frame_content(b: &[u8]) -> Result<(), String> {
    let Ok((w, _h, frames)) = crate::anim_webp::decode_anim_frames(b, 1 + FIRST_FRAME_COMPARE) else {
        return Ok(());
    };
    if frames.len() < 2 || w == 0 {
        return Ok(());
    }
    let (top0, n0, shaped) = flatness(&frames[0].0, w);
    // Tiny visible areas (a few marks on a transparent canvas) say nothing about the picture.
    if n0 < frames[0].0.len() / 4 / 100 || top0 < 0.9 || !shaped {
        return Ok(());
    }
    let later = frames[1..].iter().map(|(f, _)| flatness(f, w).0).fold(1.0f64, f64::min);
    if later < 0.6 {
        return Err(format!(
            "first frame is a flat silhouette ({:.0}% one colour) while the animation is not ({:.0}%): WhatsApp would show it as the sticker",
            top0 * 100.0,
            later * 100.0
        ));
    }
    Ok(())
}

/// The check that matches a pack's kind.
pub fn check_sticker(b: &[u8], animated: bool) -> Result<(), String> {
    if animated {
        check_animated_sticker(b).map(|_| ())
    } else {
        check_static_sticker(b).map(|_| ())
    }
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
            // -1 means "no packet ends on this page": keep looking at earlier pages.
            if granule != u64::MAX {
                if granule > pre_skip {
                    duration_ms = Some(((granule - pre_skip) as u128 * 1000 / 48_000) as u64);
                }
                break;
            }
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

    /// Animated WebP: VP8X (animation flag) + ANIM + one ANMF per (x, y, w, h, duration).
    pub fn webp_anim(frames: &[(u32, u32, u32, u32, u32)], pad_to: usize) -> Vec<u8> {
        fn chunk(id: &[u8], data: &[u8]) -> Vec<u8> {
            let mut c = id.to_vec();
            c.extend_from_slice(&(data.len() as u32).to_le_bytes());
            c.extend_from_slice(data);
            if data.len() % 2 == 1 {
                c.push(0);
            }
            c
        }
        let mut body = b"WEBP".to_vec();
        let mut vp8x = vec![0x12u8, 0, 0, 0];
        vp8x.extend_from_slice(&511u32.to_le_bytes()[..3]);
        vp8x.extend_from_slice(&511u32.to_le_bytes()[..3]);
        body.extend(chunk(b"VP8X", &vp8x));
        body.extend(chunk(b"ANIM", &[0, 0, 0, 0, 0, 0]));
        for &(x, y, w, h, d) in frames {
            let mut f = Vec::new();
            f.extend_from_slice(&(x / 2).to_le_bytes()[..3]);
            f.extend_from_slice(&(y / 2).to_le_bytes()[..3]);
            f.extend_from_slice(&(w - 1).to_le_bytes()[..3]);
            f.extend_from_slice(&(h - 1).to_le_bytes()[..3]);
            f.extend_from_slice(&d.to_le_bytes()[..3]);
            f.push(0);
            f.extend_from_slice(&[0u8; 20]);
            body.extend(chunk(b"ANMF", &f));
        }
        if body.len() + 8 < pad_to {
            let fill = pad_to - body.len() - 8 - 8;
            body.extend(chunk(b"XPAD", &vec![0u8; fill]));
        }
        let mut b = b"RIFF".to_vec();
        b.extend_from_slice(&(body.len() as u32).to_le_bytes());
        b.extend(body);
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

    pub fn ogg_page(granule: u64, payload: &[u8]) -> Vec<u8> {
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
    fn animated_rules() {
        let full = (0, 0, 512, 512, 100);
        let ok = check_animated_sticker(&webp_anim(&[full, (10, 20, 100, 50, 100), full], 4000)).unwrap();
        assert_eq!((ok.frame_count, ok.duration_ms, ok.min_frame_ms), (3, 300, 100));
        assert_eq!(ok.first_frame.unwrap().width, 512);
        // A static file is not an animated sticker and vice versa.
        assert!(check_animated_sticker(&webp_vp8x(512, 512, false, 4000)).unwrap_err().contains("animated"));
        assert!(check_static_sticker(&webp_anim(&[full], 4000)).unwrap_err().contains("static"));
        // Limits.
        assert!(check_animated_sticker(&webp_anim(&[full, (0, 0, 512, 512, 5)], 4000)).unwrap_err().contains("8 ms"));
        let long: Vec<_> = (0..101).map(|_| full).collect();
        assert!(check_animated_sticker(&webp_anim(&long, 40_000)).unwrap_err().contains("10000"));
        let exact: Vec<_> = (0..100).map(|_| full).collect();
        assert_eq!(check_animated_sticker(&webp_anim(&exact, 40_000)).unwrap().duration_ms, 10_000);
        assert!(check_animated_sticker(&webp_anim(&[full], 501 * 1024)).unwrap_err().contains("500 KB"));
        assert!(check_animated_sticker(&webp_anim(&[(64, 64, 384, 384, 40), full], 4000)).unwrap_err().contains("first frame"));
        assert!(check_sticker(&webp_anim(&[full, full], 4000), true).is_ok());
        assert!(check_sticker(&webp_anim(&[full, full], 4000), false).is_err());
        // One frame (a video that never changes, merged by libwebp) is not an animated sticker.
        assert!(check_animated_sticker(&webp_anim(&[(0, 0, 512, 512, 5000)], 4000)).unwrap_err().contains("one frame"));
        // A chunk size that would overflow is an error, not a panic.
        let mut bad = webp_anim(&[full, full], 4000);
        let at = bad.windows(4).position(|w| w == b"ANMF").unwrap();
        bad[at + 4..at + 8].copy_from_slice(&u32::MAX.to_le_bytes());
        assert!(anim_info(&bad).is_err());
    }

    /// A flat first frame is only rejected when it is a subject-shaped silhouette and the frames
    /// after it are real pictures. Built with the core's own encoder.
    #[test]
    fn first_frame_silhouette() {
        use crate::anim_webp::{encode, Clip, Mode, Options};
        let (w, h) = (512usize, 512usize);
        let disc = |x: usize, y: usize| (x as i64 - 256).pow(2) + (y as i64 - 256).pow(2) < 200 * 200;
        let frame = |flat: bool, shape: bool, t: usize| -> Vec<u8> {
            let mut v = vec![0u8; w * h * 4];
            for y in 0..h {
                for x in 0..w {
                    let i = (y * w + x) * 4;
                    // Corner marks keep the first frame full size, as the app's encoders do.
                    let corner = (x < 2 || x >= w - 2) && (y < 2 || y >= h - 2);
                    if corner {
                        v[i..i + 4].copy_from_slice(&[255, 255, 255, 6]);
                    } else if !shape || disc(x, y) {
                        let c = if flat { [255, 255, 255] } else { [((x * 7 + t * 13) % 256) as u8, ((y * 5) % 256) as u8, ((x ^ y) % 256) as u8] };
                        v[i..i + 4].copy_from_slice(&[c[0], c[1], c[2], 255]);
                    }
                }
            }
            v
        };
        let make = |first_flat: bool, shape: bool| {
            let fs: Vec<Vec<u8>> = (0..6).map(|t| frame(t == 0 && first_flat, shape, t)).collect();
            let clip = Clip { w, h, frames: fs.iter().map(|f| f.as_slice()).collect(), ts_ms: (0..6).map(|i| i * 100).collect(), end_ms: 600 };
            encode(&clip, &Options { mode: Mode::Fps(10.0), ..Default::default() }).unwrap().bytes
        };
        let e = check_first_frame_content(&make(true, true)).unwrap_err();
        assert!(e.contains("flat silhouette"), "{e}");
        check_first_frame_content(&make(false, true)).unwrap();
        // A clip opening on a flat full card is a dull but real sticker.
        check_first_frame_content(&make(true, false)).unwrap();
        // Not decodable (synthetic structure only): left to the structural checks.
        check_first_frame_content(&webp_anim(&[(0, 0, 512, 512, 100), (0, 0, 512, 512, 100)], 4000)).unwrap();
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
        // A last page with granule -1 (no packet ends there) falls back to the page before.
        let mut cont = opus(1, 4000, 20_000);
        cont.extend(ogg_page(u64::MAX, &[0]));
        assert_eq!(check_opus(&cont, 10_000).unwrap().duration_ms, 4000);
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

#[cfg(test)]
mod fuzz_tests {
    use super::fixtures::*;
    use super::*;
    use proptest::prelude::*;

    fn fixture(name: &str) -> Vec<u8> {
        std::fs::read(format!("{}/tests/fixtures/{name}", env!("CARGO_MANIFEST_DIR"))).unwrap()
    }

    /// Every parser, on arbitrary bytes: must return (Ok or Err), never panic.
    fn run_all(b: &[u8]) {
        let _ = webp_info(b);
        let _ = anim_info(b);
        let _ = check_static_sticker(b);
        let _ = check_animated_sticker(b);
        let _ = check_new_animated_sticker(b);
        let _ = check_tray_png(b);
        let _ = check_opus(b, 10_000);
        let _ = check_opus(b, 0);
    }

    /// Valid files to mutate: real ffmpeg/libwebp output plus synthetic ones.
    fn corpus() -> Vec<Vec<u8>> {
        let full = (0, 0, 512, 512, 100);
        vec![
            fixture("real.webp"),
            fixture("real_anim_15fps.webp"),
            fixture("real_anim_padded.webp"),
            fixture("real_tray.png"),
            fixture("real_10s.opus"),
            webp_anim(&[full, full, full], 4000),
            webp_vp8x(512, 512, false, 4000),
            webp_vp8(512, 512),
            png(96, 96, 3000),
            opus(1, 4000, 20_000),
        ]
    }

    proptest! {
        #![proptest_config(ProptestConfig::with_cases(512))]

        #[test]
        fn random_bytes_never_panic(b in proptest::collection::vec(any::<u8>(), 0..2048)) {
            run_all(&b);
        }

        /// Random bytes behind a valid magic reach the deeper code paths.
        #[test]
        fn random_bytes_after_magic(tail in proptest::collection::vec(any::<u8>(), 0..1024), which in 0usize..3) {
            let mut b = match which {
                0 => b"RIFF\x10\x00\x00\x00WEBPVP8X".to_vec(),
                1 => vec![0x89, b'P', b'N', b'G', 0x0d, 0x0a, 0x1a, 0x0a, 0, 0, 0, 13, b'I', b'H', b'D', b'R'],
                _ => b"OggS\0\0".to_vec(),
            };
            b.extend(tail);
            run_all(&b);
        }

        #[test]
        fn truncation_never_panics(idx in 0usize..10, cut in 0.0f64..1.0) {
            let c = corpus();
            let f = &c[idx % c.len()];
            let n = (f.len() as f64 * cut) as usize;
            run_all(&f[..n]);
        }

        #[test]
        fn byte_flips_never_panic(idx in 0usize..10, flips in proptest::collection::vec((any::<usize>(), any::<u8>()), 1..8)) {
            let c = corpus();
            let mut f = c[idx % c.len()].clone();
            for (pos, v) in flips {
                let n = f.len();
                f[pos % n] = v;
            }
            run_all(&f);
        }

        /// Overwrite a 4-byte field (chunk size, canvas, granule...) with huge or zero values.
        #[test]
        fn field_overwrite_never_panics(idx in 0usize..10, pos in any::<usize>(), v in prop_oneof![Just(0u32), Just(u32::MAX), Just(u32::MAX - 1), Just(0x8000_0000), any::<u32>()]) {
            let c = corpus();
            let mut f = c[idx % c.len()].clone();
            let n = f.len();
            let p = pos % n.saturating_sub(4).max(1);
            f[p..p + 4].copy_from_slice(&v.to_le_bytes());
            run_all(&f);
        }
    }

    /// Every chunk-size field in every webp corpus file set to 0, 1, odd, huge.
    #[test]
    fn every_chunk_size_mutated() {
        for f in corpus().iter().filter(|f| f.starts_with(b"RIFF")) {
            let mut i = 12;
            while i + 8 <= f.len() {
                let size = u32le(f, i + 4) as usize;
                for v in [0u32, 1, 7, 15, 16, 17, 0x7fff_ffff, u32::MAX, u32::MAX - 7, (f.len() as u32) + 1] {
                    let mut m = f.clone();
                    m[i + 4..i + 8].copy_from_slice(&v.to_le_bytes());
                    run_all(&m);
                }
                i += 8 + size + (size & 1);
            }
        }
    }

    #[test]
    fn zero_length_chunks_terminate() {
        // 100k zero-length chunks: must finish and report no frames.
        let mut b = b"RIFF\0\0\0\0WEBPVP8X\x0a\0\0\0\x12\0\0\0\xff\x01\0\xff\x01\0".to_vec();
        for _ in 0..100_000 {
            b.extend_from_slice(b"JUNK\0\0\0\0");
        }
        assert!(anim_info(&b).is_err());
        // Many tiny frames hit the frame cap instead of growing without bound.
        let mut b = webp_anim(&[], 0);
        for _ in 0..(ANIMATED_MAX_FRAMES + 10) {
            b.extend_from_slice(b"ANMF\x10\0\0\0");
            b.extend_from_slice(&[0u8; 16]);
        }
        assert!(anim_info(&b).unwrap_err().contains("too many"));
    }

    #[test]
    fn huge_ogg_granule_does_not_overflow() {
        let mut b = opus(1, 4000, 20_000);
        let n = b.len();
        // Last page granule = u64::MAX - 1 (largest value that is not "no packet").
        b[n - 28 + 6..n - 28 + 14].copy_from_slice(&(u64::MAX - 1).to_le_bytes());
        assert!(check_opus(&b, 10_000).unwrap_err().contains("limit"));
    }

    #[test]
    fn tiny_inputs() {
        for n in 0..64 {
            for fill in [0u8, 0xff, b'R'] {
                run_all(&vec![fill; n]);
            }
        }
    }

    #[test]
    fn truncated_real_files_are_err() {
        // Cutting an animated file mid-chunk is an error, not a silent success.
        let f = fixture("real_anim_15fps.webp");
        assert!(anim_info(&f[..f.len() / 2]).is_err());
        assert!(check_animated_sticker(&f[..40]).is_err());
    }
}
