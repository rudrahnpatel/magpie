//! Sticker packs as files: share one pack with a friend, or back up and restore all of them.
//!
//! The container is a plain zip with every entry *stored* (the media is compressed already), so
//! any zip tool can open one, but only the exact shape [write_zip] makes is read back:
//! ```text
//! manifest.json            always first: format, version, kind, the packs' metadata
//! p0/tray.png  p0/s0.webp  p0/s0.opus  p0/s1.webp ...
//! ```
//! **Files are untrusted.** The reader refuses compression, zip64, encryption, links, gaps,
//! overlaps, duplicates and unlisted entries, reads through hard caps, and never uses a name from
//! the file as a path. [open] checks everything into a staging folder; [commit] then switches it
//! into the store with one `packs.json` write.
//!
//! `store::Pack` / `store::Sticker` are never serialised into a file: the manifest has its own
//! structs, so a field added to the store can't leak into a shared pack by accident.

use crate::store::{self, Store, DEFAULT_EMOJI, MAX_PACKS, TRAY_FILE};
use crate::validate::{self, STICKERS_MAX, STICKERS_MIN};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::collections::{HashMap, HashSet};
use std::fs::{self, File};
use std::io::{BufWriter, Read, Seek, SeekFrom, Write};
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Arc, Mutex};

/// File extension. Only cosmetic (files are recognised by content), so it can change freely.
pub const FILE_EXT: &str = "stickerpack";
/// Written into every file and checked on open. Never change it, even if the app is renamed:
/// old backups would stop opening.
pub const FORMAT_ID: &str = "sound-sticker-pack";
/// Newest format this build reads, and the one it writes. A later version must keep
/// `manifest.json` as the first, stored entry with `format` and `version` in it, so that older
/// apps can still say "made by a newer version".
pub const FORMAT_VERSION: u64 = 1;
const MANIFEST: &str = "manifest.json";

const MAX_MANIFEST_BYTES: u64 = 4 * 1024 * 1024;
const MAX_ENTRIES: usize = 1 + MAX_PACKS * (1 + 2 * STICKERS_MAX);
const MAX_ENTRY_NAME: usize = 64;
/// Everything a full backup can hold, by the per-file limits.
pub const MAX_FILE_BYTES: u64 = MAX_MANIFEST_BYTES
    + (MAX_PACKS as u64)
        * (validate::TRAY_MAX_BYTES
            + STICKERS_MAX as u64 * (validate::ANIMATED_STICKER_MAX_BYTES + validate::SOUND_MAX_BYTES))
    + (MAX_ENTRIES as u64) * 256;
/// Kept free on the phone on top of what an import or export needs.
const SPACE_MARGIN: u64 = 16 * 1024 * 1024;
const TITLE_MAX: usize = 80;
const URL_MAX: usize = 2048;
const ENCODE_MAX_BYTES: usize = 2048;
const VERSION_MAX: u64 = 1 << 52;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Kind {
    Pack,
    Backup,
}

// ---------------------------------------------------------------- manifest

#[derive(Debug, Serialize, Deserialize)]
struct Manifest {
    format: String,
    version: u64,
    kind: Kind,
    /// Backup only.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    created_at: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    next_pack_number: Option<u32>,
    /// The publisher name from Settings. Backup only.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    default_publisher: Option<String>,
    packs: Vec<MPack>,
}

#[derive(Debug, Serialize, Deserialize)]
struct MPack {
    name: String,
    #[serde(default)]
    publisher: String,
    #[serde(default)]
    animated: bool,
    #[serde(default)]
    tray: Option<String>,
    stickers: Vec<MSticker>,
    // Backup only from here.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    identifier: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    publisher_custom: Option<bool>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    image_data_version: Option<u64>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    created_at: Option<u64>,
}

/// Edit projects (source segment + settings per sticker) are not in version 1. Their place: a
/// `project` object here naming its entries under `p<N>/projects/`, backup only, behind an
/// option, with [FORMAT_VERSION] raised to 2.
#[derive(Debug, Serialize, Deserialize)]
struct MSticker {
    image: String,
    #[serde(default)]
    sound: Option<String>,
    #[serde(default)]
    emojis: Vec<String>,
    #[serde(default)]
    title: Option<String>,
    #[serde(default)]
    accessibility_text: Option<String>,
    /// Quick-add filler: index of the real sticker in this pack's list.
    #[serde(default)]
    variant_of: Option<usize>,
    // Backup only from here.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    source_url: Option<String>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    encode: Option<Value>,
    #[serde(default, skip_serializing_if = "Option::is_none")]
    created_at: Option<u64>,
}

// ---------------------------------------------------------------- errors, progress, cancel

#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize)]
#[serde(rename_all = "snake_case")]
pub enum FailKind {
    /// Some other kind of file.
    NotOurs,
    /// A format version this build doesn't know.
    Newer,
    /// Ours, but cut short, altered or breaking a limit.
    Damaged,
    Cancelled,
    /// Disk full, read error and the like: nothing wrong with the file itself.
    Io,
}

#[derive(Debug, Clone, Serialize)]
pub struct Fail {
    pub kind: FailKind,
    pub message: String,
}

type Res<T> = Result<T, Fail>;

fn fail<T>(kind: FailKind, message: impl Into<String>) -> Res<T> {
    Err(Fail { kind, message: message.into() })
}
fn damaged<T>(message: impl Into<String>) -> Res<T> {
    fail(FailKind::Damaged, message)
}
fn io_err(what: &str) -> impl Fn(std::io::Error) -> Fail + '_ {
    move |e| Fail { kind: FailKind::Io, message: format!("{what}: {e}") }
}

#[derive(Default)]
struct Op {
    done: AtomicU64,
    total: AtomicU64,
    cancelled: AtomicBool,
}

static OPS: Mutex<Option<HashMap<u64, Arc<Op>>>> = Mutex::new(None);

fn op_for(token: u64) -> Arc<Op> {
    let mut g = OPS.lock().unwrap_or_else(|p| p.into_inner());
    g.get_or_insert_with(HashMap::new).entry(token).or_default().clone()
}

/// A running export/open, reachable by `token` from other threads until it is dropped.
struct Running(u64, Arc<Op>);

impl Running {
    fn start(token: u64) -> Self {
        Running(token, op_for(token))
    }
    fn step(&self, bytes: u64) -> Res<()> {
        self.1.done.fetch_add(bytes, Ordering::Relaxed);
        if self.1.cancelled.load(Ordering::Relaxed) {
            return fail(FailKind::Cancelled, "cancelled");
        }
        Ok(())
    }
    fn total(&self, bytes: u64) {
        self.1.total.store(bytes, Ordering::Relaxed);
    }
}

impl Drop for Running {
    fn drop(&mut self) {
        if let Some(m) = OPS.lock().unwrap_or_else(|p| p.into_inner()).as_mut() {
            m.remove(&self.0);
        }
    }
}

/// Stops the operation started with `token`, also when it is only about to start.
pub fn cancel(token: u64) {
    op_for(token).cancelled.store(true, Ordering::Relaxed);
}

/// (bytes done, bytes in total); (0, 0) while unknown.
pub fn progress(token: u64) -> (u64, u64) {
    let g = OPS.lock().unwrap_or_else(|p| p.into_inner());
    g.as_ref()
        .and_then(|m| m.get(&token))
        .map_or((0, 0), |o| (o.done.load(Ordering::Relaxed), o.total.load(Ordering::Relaxed)))
}

fn check_space(dir: &Path, need: u64) -> Res<()> {
    use std::os::unix::ffi::OsStrExt;
    let Ok(c) = std::ffi::CString::new(dir.as_os_str().as_bytes()) else { return Ok(()) };
    let mut s: libc::statvfs = unsafe { std::mem::zeroed() };
    if unsafe { libc::statvfs(c.as_ptr(), &mut s) } != 0 {
        return Ok(()); // Unknown: a full disk still fails cleanly on write.
    }
    let free = (s.f_bavail as u64).saturating_mul(s.f_frsize as u64);
    if free < need.saturating_add(SPACE_MARGIN) {
        let mb = (need + SPACE_MARGIN).div_ceil(1024 * 1024);
        return fail(FailKind::Io, format!("Not enough free space on the phone: this needs about {mb} MB."));
    }
    Ok(())
}

// ---------------------------------------------------------------- zip container

const fn crc_table(poly: u32, reflected: bool) -> [u32; 256] {
    let mut t = [0u32; 256];
    let mut i = 0;
    while i < 256 {
        let mut c = if reflected { i as u32 } else { (i as u32) << 24 };
        let mut k = 0;
        while k < 8 {
            c = match (reflected, if reflected { c & 1 } else { c >> 31 }) {
                (true, 1) => (c >> 1) ^ poly,
                (true, _) => c >> 1,
                (false, 1) => (c << 1) ^ poly,
                (false, _) => c << 1,
            };
            k += 1;
        }
        t[i] = c;
        i += 1;
    }
    t
}
static ZIP_CRC: [u32; 256] = crc_table(0xEDB8_8320, true);
static OGG_CRC: [u32; 256] = crc_table(0x04C1_1DB7, false);

fn crc32(b: &[u8]) -> u32 {
    !b.iter().fold(!0u32, |c, &x| ZIP_CRC[((c ^ x as u32) & 0xff) as usize] ^ (c >> 8))
}

fn u16at(b: &[u8], o: usize) -> u16 {
    u16::from_le_bytes([b[o], b[o + 1]])
}
fn u32at(b: &[u8], o: usize) -> u32 {
    u32::from_le_bytes([b[o], b[o + 1], b[o + 2], b[o + 3]])
}

/// 1980-01-01: the zip doesn't say when it was made.
const DOS_DATE: u16 = 0x21;

struct ZipWriter<W: Write> {
    out: W,
    at: u64,
    central: Vec<u8>,
    count: u16,
}

impl<W: Write> ZipWriter<W> {
    fn new(out: W) -> Self {
        ZipWriter { out, at: 0, central: vec![], count: 0 }
    }

    fn add(&mut self, name: &str, data: &[u8]) -> std::io::Result<()> {
        // version, flags, method (stored), time, date, crc, sizes, name length, extra length
        let mut h = Vec::with_capacity(26);
        for v in [20u16, 0, 0, 0, DOS_DATE] {
            h.extend_from_slice(&v.to_le_bytes());
        }
        for v in [crc32(data), data.len() as u32, data.len() as u32] {
            h.extend_from_slice(&v.to_le_bytes());
        }
        h.extend_from_slice(&(name.len() as u16).to_le_bytes());
        h.extend_from_slice(&[0, 0]);

        self.central.extend_from_slice(b"PK\x01\x02\x14\x00");
        self.central.extend_from_slice(&h);
        self.central.extend_from_slice(&[0; 10]); // comment, disk, internal and external attributes
        self.central.extend_from_slice(&(self.at as u32).to_le_bytes());
        self.central.extend_from_slice(name.as_bytes());

        self.out.write_all(b"PK\x03\x04")?;
        self.out.write_all(&h)?;
        self.out.write_all(name.as_bytes())?;
        self.out.write_all(data)?;
        self.at += 30 + name.len() as u64 + data.len() as u64;
        self.count += 1;
        Ok(())
    }

    fn finish(mut self) -> std::io::Result<W> {
        self.out.write_all(&self.central)?;
        self.out.write_all(b"PK\x05\x06\0\0\0\0")?;
        self.out.write_all(&self.count.to_le_bytes())?;
        self.out.write_all(&self.count.to_le_bytes())?;
        self.out.write_all(&(self.central.len() as u32).to_le_bytes())?;
        self.out.write_all(&(self.at as u32).to_le_bytes())?;
        self.out.write_all(&[0, 0])?;
        self.out.flush()?;
        Ok(self.out)
    }
}

#[derive(Debug, Clone)]
struct Entry {
    data_at: u64,
    size: u64,
    crc: u32,
}

struct Archive {
    file: File,
    entries: HashMap<String, Entry>,
}

/// Reads exactly `n` bytes at `at`, or says the file is cut short.
fn read_at(f: &mut File, at: u64, n: usize) -> Res<Vec<u8>> {
    f.seek(SeekFrom::Start(at)).map_err(io_err("Couldn't read the file"))?;
    let mut b = vec![0u8; n];
    f.read_exact(&mut b).map_err(|e| match e.kind() {
        std::io::ErrorKind::UnexpectedEof => Fail { kind: FailKind::Damaged, message: "The file is cut short.".into() },
        _ => io_err("Couldn't read the file")(e),
    })?;
    Ok(b)
}

fn entry_name_ok(n: &str) -> bool {
    !n.is_empty()
        && n.len() <= MAX_ENTRY_NAME
        && !n.starts_with('/')
        && !n.ends_with('/')
        && !n.contains("..")
        && n.bytes().all(|c| c.is_ascii_lowercase() || c.is_ascii_digit() || matches!(c, b'.' | b'/' | b'_' | b'-'))
}

/// Recognises our files by content and returns the manifest, before the rest of the container
/// is looked at: that way a newer format is reported as such, not as damage.
fn read_manifest(f: &mut File, len: u64) -> Res<Manifest> {
    const NOT_OURS: &str = "This isn't a sticker pack file.";
    let head_len = 30 + MANIFEST.len();
    let mut head = vec![];
    f.seek(SeekFrom::Start(0)).map_err(io_err("Couldn't read the file"))?;
    Read::take(&mut *f, head_len as u64).read_to_end(&mut head).map_err(io_err("Couldn't read the file"))?;
    if head.len() < head_len || !head.starts_with(b"PK\x03\x04") || &head[30..] != MANIFEST.as_bytes() {
        return fail(FailKind::NotOurs, NOT_OURS);
    }
    let size = u32at(&head, 18) as u64;
    if u16at(&head, 26) as usize != MANIFEST.len() || u16at(&head, 28) != 0 || u16at(&head, 8) != 0 || size > MAX_MANIFEST_BYTES {
        // Another app's zip that happens to start with a manifest.json.
        return fail(FailKind::NotOurs, NOT_OURS);
    }
    if head_len as u64 + size > len {
        return damaged("The file is cut short.");
    }
    let bytes = read_at(f, head_len as u64, size as usize)?;
    let crc_ok = crc32(&bytes) == u32at(&head, 14);

    #[derive(Deserialize)]
    struct Head {
        format: String,
        version: u64,
    }
    let h: Head = match serde_json::from_slice(&bytes) {
        Ok(h) => h,
        Err(_) if !crc_ok => return damaged("The file is damaged."),
        Err(_) => return fail(FailKind::NotOurs, NOT_OURS),
    };
    if h.format != FORMAT_ID {
        return fail(FailKind::NotOurs, NOT_OURS);
    }
    if h.version > FORMAT_VERSION {
        return fail(FailKind::Newer, "This file was made by a newer version of the app. Update the app, then open it again.");
    }
    if h.version == 0 || !crc_ok {
        return damaged("The file is damaged.");
    }
    serde_json::from_slice(&bytes).or_else(|_| damaged("The file's list of packs is damaged."))
}

/// The strict container check: entries stored back to back from byte 0, then the directory, then
/// the end record, and nothing else. So there is no room for overlaps, hidden data or lies about
/// sizes, and nothing is allocated from a number that wasn't checked first.
fn read_directory(mut file: File, len: u64) -> Res<Archive> {
    let bad = |why: &str| Fail { kind: FailKind::Damaged, message: format!("The file is damaged or was altered ({why}).") };
    if len < 22 {
        return Err(bad("too short"));
    }
    let end = read_at(&mut file, len - 22, 22)?;
    if !end.starts_with(b"PK\x05\x06") {
        return Err(bad("its end is missing"));
    }
    if u32at(&end, 4) != 0 || u16at(&end, 8) != u16at(&end, 10) || u16at(&end, 20) != 0 {
        return Err(bad("unexpected zip layout"));
    }
    let (count, dir_size, dir_at) = (u16at(&end, 10) as usize, u32at(&end, 12) as u64, u32at(&end, 16) as u64);
    if count == 0 || count > MAX_ENTRIES || dir_size > (count * (46 + MAX_ENTRY_NAME)) as u64 {
        return Err(bad("too many files"));
    }
    if dir_at + dir_size != len - 22 {
        return Err(bad("unexpected zip layout"));
    }
    let dir = read_at(&mut file, dir_at, dir_size as usize)?;
    let mut entries = HashMap::new();
    let (mut o, mut expect_at) = (0usize, 0u64);
    for _ in 0..count {
        if dir.len() < o + 46 || &dir[o..o + 4] != b"PK\x01\x02" {
            return Err(bad("unexpected zip layout"));
        }
        let e = &dir[o..o + 46];
        let (flags, method, crc) = (u16at(e, 8), u16at(e, 10), u32at(e, 16));
        let (packed, size, name_len) = (u32at(e, 20) as u64, u32at(e, 24) as u64, u16at(e, 28) as usize);
        let (extras, unix_mode, at) = (u16at(e, 30) as u32 + u16at(e, 32) as u32 + u16at(e, 34) as u32, u32at(e, 38) >> 16, u32at(e, 42) as u64);
        if method != 0 || packed != size {
            return Err(bad("compressed entries aren't allowed"));
        }
        if flags != 0 || extras != 0 {
            return Err(bad("unexpected zip features"));
        }
        if !matches!(unix_mode & 0o170000, 0 | 0o100000) {
            return Err(bad("links and special files aren't allowed"));
        }
        if name_len > MAX_ENTRY_NAME || dir.len() < o + 46 + name_len {
            return Err(bad("bad file name"));
        }
        let raw_name = &dir[o + 46..o + 46 + name_len];
        let name = std::str::from_utf8(raw_name).ok().filter(|n| entry_name_ok(n)).ok_or_else(|| bad("bad file name"))?;
        if at != expect_at {
            return Err(bad("overlapping or hidden data"));
        }
        let data_at = at + 30 + name_len as u64;
        if data_at + size > dir_at {
            return Err(bad("unexpected zip layout"));
        }
        let local = read_at(&mut file, at, 30 + name_len)?;
        if !local.starts_with(b"PK\x03\x04") || local[4..30] != e[6..32] || &local[30..] != raw_name {
            return Err(bad("its two file lists disagree"));
        }
        if entries.insert(name.to_string(), Entry { data_at, size, crc }).is_some() {
            return Err(bad("duplicate files"));
        }
        expect_at = data_at + size;
        o += 46 + name_len;
    }
    if o != dir.len() || expect_at != dir_at {
        return Err(bad("overlapping or hidden data"));
    }
    Ok(Archive { file, entries })
}

impl Archive {
    /// Takes the entry out, so a second reference to it fails. `Ok(None)`: the bytes are damaged.
    fn take(&mut self, name: &str, cap: u64) -> Res<Option<Vec<u8>>> {
        let Some(e) = self.entries.remove(name) else {
            return damaged("The file is damaged or was altered (a listed sticker file is missing or used twice).");
        };
        if e.size > cap {
            return damaged(format!("The file breaks a size limit ({} KB, at most {} KB allowed).", e.size / 1024, cap / 1024));
        }
        let b = read_at(&mut self.file, e.data_at, e.size as usize)?;
        Ok((crc32(&b) == e.crc).then_some(b))
    }
}

// ---------------------------------------------------------------- media and text checks

fn image_cap(animated: bool) -> u64 {
    if animated { validate::ANIMATED_STICKER_MAX_BYTES } else { validate::STATIC_STICKER_MAX_BYTES }
}

/// The validators plus an actual decode of the first frame. Not the "flat first frame" rule: it
/// is for files being made, and stickers saved before it must survive a backup.
fn check_image(b: &[u8], animated: bool) -> Result<(), String> {
    validate::check_sticker(b, animated)?;
    let (w, h, frames) = crate::anim_webp::decode_anim_frames(b, 1).map_err(|_| "the picture can't be read")?;
    if frames.is_empty() || w != validate::STICKER_SIDE as usize || h != validate::STICKER_SIDE as usize {
        return Err("the picture can't be read".into());
    }
    Ok(())
}

/// Plain one-line text: no control, bidi-override or invisible formatting characters.
fn clean_text(s: &str, max: usize) -> Option<String> {
    let t: String = s
        .chars()
        .map(|c| if c.is_whitespace() { ' ' } else { c })
        .filter(|&c| {
            !c.is_control()
                && !matches!(c, '\u{061c}' | '\u{200b}' | '\u{200e}' | '\u{200f}' | '\u{202a}'..='\u{202e}' | '\u{2060}'..='\u{206f}' | '\u{feff}' | '\u{fff9}'..='\u{fffb}')
        })
        .take(max * 4)
        .collect();
    let t: String = t.split_whitespace().collect::<Vec<_>>().join(" ").chars().take(max).collect();
    let t = t.trim().to_string();
    (!t.is_empty()).then_some(t)
}

fn clean_emojis(list: &[String]) -> Vec<String> {
    let ok = |e: &&String| {
        !e.is_empty() && e.len() <= 64 && e.chars().all(|c| !c.is_control() && !c.is_whitespace() && c != ',' && !c.is_ascii_alphabetic())
    };
    let v: Vec<String> = list.iter().filter(ok).take(validate::EMOJI_MAX).cloned().collect();
    if v.is_empty() { vec![DEFAULT_EMOJI.into()] } else { v }
}

fn clean_url(u: &str) -> Option<String> {
    let p = url::Url::parse(u).ok()?;
    (u.len() <= URL_MAX && matches!(p.scheme(), "http" | "https")).then(|| p.to_string())
}

/// Identifiers become folder names on restore, so only the shape the app itself makes is taken.
fn identifier_ok(id: &str) -> bool {
    id.len() <= 64
        && id.starts_with(|c: char| c.is_ascii_alphanumeric())
        && id.bytes().all(|c| c.is_ascii_alphanumeric() || matches!(c, b'_' | b'-'))
}

/// Replaces the Ogg Opus comment header with an empty one. ffmpeg copies the source video's
/// metadata there (title, date, for phone recordings even the place), which a shared pack must
/// not give away.
fn strip_opus_tags(b: &[u8]) -> Result<Vec<u8>, String> {
    let bad = || "the sound's Ogg pages can't be read".to_string();
    let mut pages: Vec<&[u8]> = vec![];
    let mut o = 0;
    while o < b.len() {
        let h = b.get(o..o + 27).filter(|h| h.starts_with(b"OggS\0")).ok_or_else(bad)?;
        let segs = b.get(o + 27..o + 27 + h[26] as usize).ok_or_else(bad)?;
        let len = 27 + segs.len() + segs.iter().map(|&s| s as usize).sum::<usize>();
        pages.push(b.get(o..o + len).ok_or_else(bad)?);
        o += len;
    }
    // Page 0 is OpusHead; the comment packet starts on page 1 and ends its last page (RFC 7845).
    let mut last = 1;
    loop {
        let p = pages.get(last).ok_or_else(bad)?;
        let segs = &p[27..27 + p[26] as usize];
        match segs.iter().position(|&s| s < 255) {
            Some(i) if i + 1 == segs.len() => break,
            Some(_) => return Err(bad()),
            None => last += 1,
        }
    }
    if !pages[1][27 + pages[1][26] as usize..].starts_with(b"OpusTags") {
        return Err(bad());
    }
    let mut tags = b"OpusTags".to_vec();
    tags.extend_from_slice(&4u32.to_le_bytes());
    tags.extend_from_slice(b"opus");
    tags.extend_from_slice(&0u32.to_le_bytes());
    let mut tag_page = pages[1][..26].to_vec();
    tag_page[5] = 0;
    tag_page[6..14].fill(0);
    tag_page.extend_from_slice(&[1, tags.len() as u8]);
    tag_page.extend_from_slice(&tags);

    let mut out = Vec::with_capacity(b.len());
    let kept = std::iter::once(pages[0].to_vec()).chain([tag_page]).chain(pages[last + 1..].iter().map(|p| p.to_vec()));
    for (n, mut p) in kept.enumerate() {
        p[18..22].copy_from_slice(&(n as u32).to_le_bytes());
        p[22..26].fill(0);
        let crc = p.iter().fold(0u32, |c, &x| OGG_CRC[((c >> 24) ^ x as u32) as usize] ^ (c << 8));
        p[22..26].copy_from_slice(&crc.to_le_bytes());
        out.extend_from_slice(&p);
    }
    Ok(out)
}

// ---------------------------------------------------------------- export

#[derive(Debug, Serialize)]
pub struct ExportResult {
    pub bytes: u64,
    pub packs: usize,
    pub stickers: usize,
    /// Backup only: what couldn't be included, in plain words.
    pub warnings: Vec<String>,
}

/// Writes one pack for a friend: no links, identifiers, dates or sound metadata. The pack must
/// be complete (3 to 30 valid stickers).
pub fn export_pack(st: &Store, id: &str, out: &Path, token: u64) -> Res<ExportResult> {
    let d = st.read().or_else(|e| fail(FailKind::Io, e))?;
    let Some(p) = d.packs.iter().find(|p| p.identifier == id) else {
        return fail(FailKind::Io, "This pack doesn't exist any more.");
    };
    if p.stickers.len() < STICKERS_MIN {
        return fail(FailKind::Io, format!("A pack needs at least {STICKERS_MIN} stickers to be shared."));
    }
    export(st, std::slice::from_ref(p), Kind::Pack, None, out, token)
}

/// Writes every pack, unfinished ones included. A sticker whose files are missing or broken is
/// left out and named in the warnings: one bad file must not block the backup of the rest.
pub fn export_backup(st: &Store, out: &Path, token: u64) -> Res<ExportResult> {
    let d = st.read().or_else(|e| fail(FailKind::Io, e))?;
    if d.packs.is_empty() {
        return fail(FailKind::Io, "There are no packs to back up yet.");
    }
    export(st, &d.packs, Kind::Backup, Some(&d), out, token)
}

fn export(st: &Store, packs: &[store::Pack], kind: Kind, all: Option<&store::StoreData>, out: &Path, token: u64) -> Res<ExportResult> {
    let r = export_inner(st, packs, kind, all, out, token);
    if r.is_err() {
        fs::remove_file(out).ok();
    }
    r
}

fn export_inner(st: &Store, packs: &[store::Pack], kind: Kind, all: Option<&store::StoreData>, out: &Path, token: u64) -> Res<ExportResult> {
    let run = Running::start(token);
    let backup = kind == Kind::Backup;
    let size = |p: &store::Pack, f: &str| fs::metadata(st.pack_dir(&p.identifier).join(f)).map_or(0, |m| m.len());
    let total: u64 = packs
        .iter()
        .flat_map(|p| p.stickers.iter().map(move |s| size(p, &s.image_file) + s.sound_file.as_ref().map_or(0, |f| size(p, f))))
        .sum();
    run.total(total);
    check_space(out.parent().unwrap_or(Path::new("/")), total)?;

    // First pass: check every file and build the manifest. It is written first, so it has to be
    // known before the media. Second pass: write the media.
    let mut warnings = vec![];
    let mut files: Vec<(String, PathBuf, bool)> = vec![]; // entry name, source, strip sound metadata
    let mut mpacks = vec![];
    let mut count = 0;
    for (pi, p) in packs.iter().enumerate() {
        let dir = st.pack_dir(&p.identifier);
        let mut problem = |what: String| -> Res<()> {
            if !backup {
                return fail(FailKind::Io, format!("This pack can't be shared: {what}"));
            }
            warnings.push(format!("{}: {what}", p.name));
            Ok(())
        };
        if backup && !identifier_ok(&p.identifier) {
            problem("the pack's own data is damaged, so it was left out".into())?;
            continue;
        }
        let load = |f: &str, cap: u64| -> Result<Vec<u8>, String> {
            let b = fs::read(dir.join(f)).map_err(|_| "its file is missing".to_string())?;
            if b.len() as u64 > cap { Err("its file is too big".into()) } else { Ok(b) }
        };
        let tray = match p.tray_image_file.as_deref().map(|t| load(t, validate::TRAY_MAX_BYTES).and_then(|b| validate::check_tray_png(&b)).map(|_| t)) {
            Some(Ok(t)) => {
                files.push((format!("p{pi}/tray.png"), dir.join(t), false));
                Some(format!("p{pi}/tray.png"))
            }
            Some(Err(e)) => {
                problem(format!("the pack icon was left out ({e})"))?;
                None
            }
            None if !backup => return fail(FailKind::Io, "This pack can't be shared: its icon is missing"),
            None => None,
        };
        let mut stickers = vec![];
        let mut kept: HashMap<&str, usize> = HashMap::new();
        for (si, s) in p.stickers.iter().take(STICKERS_MAX).enumerate() {
            let label = s.title.clone().unwrap_or_else(|| format!("sticker {}", si + 1));
            let image = load(&s.image_file, image_cap(p.animated)).and_then(|b| check_image(&b, p.animated).map(|_| b.len()));
            if let Err(e) = image {
                problem(format!("“{label}” was left out ({e})"))?;
                continue;
            }
            let i = stickers.len();
            let image_name = format!("p{pi}/s{i}.webp");
            files.push((image_name.clone(), dir.join(&s.image_file), false));
            let mut sound = None;
            if let Some(f) = &s.sound_file {
                match load(f, validate::SOUND_MAX_BYTES).and_then(|b| validate::check_opus(&b, validate::SOUND_MAX_MS)) {
                    Ok(_) => {
                        let n = format!("p{pi}/s{i}.opus");
                        files.push((n.clone(), dir.join(f), !backup));
                        sound = Some(n);
                    }
                    Err(e) => problem(format!("the sound of “{label}” was left out ({e})"))?,
                }
            }
            // A title read from a public link is about the video; one from a local file or a voice
            // take is the sender's own file name.
            let share_text = backup || s.source_url.is_some();
            kept.insert(&s.id, i);
            stickers.push(MSticker {
                image: image_name,
                sound,
                emojis: s.emojis.clone(),
                title: s.title.clone().filter(|_| share_text),
                accessibility_text: s.accessibility_text.clone().filter(|_| share_text),
                variant_of: None,
                source_url: s.source_url.clone().filter(|_| backup),
                encode: s.encode.clone().filter(|_| backup),
                created_at: backup.then_some(s.created_at),
            });
            run.step(0)?;
        }
        for s in &p.stickers {
            if let (Some(&i), Some(v)) = (kept.get(s.id.as_str()), &s.variant_of) {
                stickers[i].variant_of = kept.get(v.as_str()).copied();
            }
        }
        count += stickers.len();
        mpacks.push(MPack {
            name: p.name.clone(),
            publisher: p.publisher.clone(),
            animated: p.animated,
            tray,
            stickers,
            identifier: backup.then(|| p.identifier.clone()),
            publisher_custom: backup.then_some(p.publisher_custom),
            image_data_version: backup.then_some(p.image_data_version),
            created_at: backup.then_some(p.created_at),
        });
    }
    let npacks = mpacks.len();
    let manifest = Manifest {
        format: FORMAT_ID.into(),
        version: FORMAT_VERSION,
        kind,
        created_at: backup.then(store::now_ms),
        next_pack_number: all.map(|d| d.next_pack_number),
        default_publisher: all.map(|d| d.default_publisher.clone()),
        packs: mpacks,
    };
    let json = serde_json::to_vec(&manifest).or_else(|e| fail(FailKind::Io, e.to_string()))?;

    let werr = "Couldn't write the file";
    let mut zip = ZipWriter::new(BufWriter::new(File::create(out).map_err(io_err(werr))?));
    zip.add(MANIFEST, &json).map_err(io_err(werr))?;
    for (name, path, strip) in &files {
        let mut b = fs::read(path).map_err(io_err("Couldn't read a sticker file"))?;
        run.step(b.len() as u64)?;
        if *strip {
            b = strip_opus_tags(&b).or_else(|e| fail(FailKind::Io, format!("This pack can't be shared: {e}")))?;
        }
        zip.add(name, &b).map_err(io_err(werr))?;
    }
    let f = zip.finish().map_err(io_err(werr))?.into_inner().or_else(|e| fail(FailKind::Io, format!("{werr}: {e}")))?;
    f.sync_all().map_err(io_err(werr))?;
    drop(f);
    // Read it back the way a restore would. The user may be about to uninstall the app.
    verify(out).map_err(|e| Fail { kind: FailKind::Io, message: format!("The new file failed its check: {}", e.message) })?;
    let bytes = fs::metadata(out).map_err(io_err(werr))?.len();
    Ok(ExportResult { bytes, packs: npacks, stickers: count, warnings })
}

/// Container, manifest and every checksum, without decoding or writing anything.
fn verify(path: &Path) -> Res<()> {
    let (m, mut a) = open_checked(path)?;
    let names = m.packs.iter().flat_map(|p| p.tray.iter().chain(p.stickers.iter().flat_map(|s| std::iter::once(&s.image).chain(&s.sound))));
    for n in names {
        if a.take(n, validate::ANIMATED_STICKER_MAX_BYTES)?.is_none() {
            return damaged("a checksum doesn't match");
        }
    }
    Ok(())
}

// ---------------------------------------------------------------- open (untrusted input)

/// What [open] leaves in the staging folder as `staged.json`, all of it already checked.
#[derive(Debug, Serialize, Deserialize)]
struct Staged {
    kind: Kind,
    next_pack_number: u32,
    default_publisher: String,
    packs: Vec<StagedPack>,
}

#[derive(Debug, Serialize, Deserialize)]
struct StagedPack {
    /// Backup only.
    identifier: Option<String>,
    name: String,
    publisher: String,
    publisher_custom: bool,
    animated: bool,
    image_data_version: u64,
    created_at: u64,
    tray: Option<String>,
    stickers: Vec<StagedSticker>,
}

#[derive(Debug, Serialize, Deserialize)]
struct StagedSticker {
    image: String,
    sound: Option<String>,
    duration_ms: u64,
    emojis: Vec<String>,
    title: Option<String>,
    accessibility_text: Option<String>,
    variant_of: Option<usize>,
    source_url: Option<String>,
    encode: Option<Value>,
    created_at: u64,
}

const STAGED_JSON: &str = "staged.json";

/// Manifest + container + the count rules: everything that can be refused before reading media.
fn open_checked(path: &Path) -> Res<(Manifest, Archive)> {
    let mut f = File::open(path).map_err(io_err("Couldn't read the file"))?;
    let len = f.metadata().map_err(io_err("Couldn't read the file"))?.len();
    let m = read_manifest(&mut f, len)?;
    if len > MAX_FILE_BYTES {
        return damaged("The file is bigger than any sticker backup can be.");
    }
    let mut a = read_directory(f, len)?;
    a.entries.remove(MANIFEST);

    let max_packs = if m.kind == Kind::Pack { 1 } else { MAX_PACKS };
    if m.packs.is_empty() || m.packs.len() > max_packs {
        return damaged(format!("The file lists {} packs; it can hold 1 to {max_packs}.", m.packs.len()));
    }
    let min = if m.kind == Kind::Pack { STICKERS_MIN } else { 0 };
    let mut ids = HashSet::new();
    for p in &m.packs {
        if p.stickers.len() < min || p.stickers.len() > STICKERS_MAX {
            return damaged(format!("A pack in the file has {} stickers; {STICKERS_MIN} to {STICKERS_MAX} are allowed.", p.stickers.len()));
        }
        if m.kind == Kind::Backup && !p.identifier.as_deref().is_some_and(|i| identifier_ok(i) && ids.insert(i)) {
            return damaged("The file is damaged or was altered (bad pack identifier).");
        }
    }
    // Every entry is listed exactly once, and nothing else is in there.
    let mut left: HashSet<&str> = a.entries.keys().map(|s| s.as_str()).collect();
    for n in m.packs.iter().flat_map(|p| p.tray.iter().chain(p.stickers.iter().flat_map(|s| std::iter::once(&s.image).chain(&s.sound)))) {
        if !left.remove(n.as_str()) {
            return damaged("The file is damaged or was altered (a listed sticker file is missing or used twice).");
        }
    }
    if !left.is_empty() {
        return damaged("The file is damaged or was altered (it holds files it doesn't list).");
    }
    Ok((m, a))
}

/// Checks the whole file and unpacks it into `staging` (created here, removed again on failure),
/// under names made here. Returns what the preview shows. The store is only read.
///
/// A shared pack with anything invalid in it is refused. In a backup an invalid sticker is left
/// out with a warning, so one bad file can't cost the user the rest.
pub fn open(st: &Store, path: &Path, staging: &Path, token: u64) -> Res<Value> {
    let run = Running::start(token);
    fs::create_dir(staging).map_err(io_err("Couldn't make a work folder"))?;
    let r = open_inner(st, path, staging, &run);
    if r.is_err() {
        fs::remove_dir_all(staging).ok();
    }
    r
}

fn open_inner(st: &Store, path: &Path, staging: &Path, run: &Running) -> Res<Value> {
    let (m, mut a) = open_checked(path)?;
    let backup = m.kind == Kind::Backup;
    let total: u64 = a.entries.values().map(|e| e.size).sum();
    run.total(total);
    check_space(staging, total)?;
    let write = |name: &str, b: &[u8]| -> Res<()> {
        let mut f = fs::OpenOptions::new().write(true).create_new(true).open(staging.join(name)).map_err(io_err("Couldn't unpack the file"))?;
        f.write_all(b).map_err(io_err("Couldn't unpack the file"))
    };
    let here = st.read().or_else(|e| fail(FailKind::Io, e))?;
    let mut warnings: Vec<String> = vec![];
    let (mut staged, mut shown) = (vec![], vec![]);
    for (pi, p) in m.packs.iter().enumerate() {
        let name = validate::sanitize_pack_string(&p.name, "Sticker pack");
        let mut problem = |what: String| -> Res<()> {
            if !backup {
                return damaged(format!("This pack can't be imported: {what}."));
            }
            warnings.push(format!("{name}: {what}"));
            Ok(())
        };
        let mut bytes = 0u64;
        let mut tray = None;
        if let Some(t) = &p.tray {
            let b = a.take(t, validate::TRAY_MAX_BYTES)?;
            match b.ok_or("damaged".to_string()).and_then(|b| validate::check_tray_png(&b).map(|_| b)) {
                Ok(b) => {
                    run.step(b.len() as u64)?;
                    bytes += b.len() as u64;
                    let n = format!("{pi}_tray.png");
                    write(&n, &b)?;
                    tray = Some(n);
                }
                Err(e) => problem(format!("the pack icon can't be used ({e})"))?,
            }
        } else if !backup {
            problem("its icon is missing".into())?;
        }
        let mut stickers: Vec<StagedSticker> = vec![];
        let mut index: HashMap<usize, usize> = HashMap::new(); // place in the file -> place kept
        for (si, s) in p.stickers.iter().enumerate() {
            let label = s.title.as_deref().and_then(|t| clean_text(t, 40)).map_or(format!("sticker {}", si + 1), |t| format!("“{t}”"));
            let image = a.take(&s.image, image_cap(p.animated))?;
            let sound = s.sound.as_ref().map(|n| a.take(n, validate::SOUND_MAX_BYTES)).transpose()?;
            run.step(image.as_ref().map_or(0, |b| b.len() as u64) + sound.iter().flatten().map(|b| b.len() as u64).sum::<u64>())?;
            let image = match image.ok_or("damaged".to_string()).and_then(|b| check_image(&b, p.animated).map(|_| b)) {
                Ok(b) => b,
                Err(e) => {
                    problem(format!("{label} can't be used ({e})"))?;
                    continue;
                }
            };
            let sound = match sound.map(|b| b.ok_or("damaged".to_string()).and_then(|b| validate::check_opus(&b, validate::SOUND_MAX_MS).map(|i| (b, i.duration_ms)))) {
                Some(Ok(x)) => Some(x),
                Some(Err(e)) => {
                    problem(format!("the sound of {label} can't be used ({e})"))?;
                    None
                }
                None => None,
            };
            let image_name = format!("{pi}_{si}.webp");
            write(&image_name, &image)?;
            bytes += image.len() as u64;
            let mut duration_ms = 0;
            let sound_name = match &sound {
                Some((b, ms)) => {
                    let n = format!("{pi}_{si}.opus");
                    write(&n, b)?;
                    bytes += b.len() as u64;
                    duration_ms = *ms;
                    Some(n)
                }
                None => None,
            };
            index.insert(si, stickers.len());
            stickers.push(StagedSticker {
                image: image_name,
                sound: sound_name,
                duration_ms,
                emojis: clean_emojis(&s.emojis),
                title: s.title.as_deref().and_then(|t| clean_text(t, TITLE_MAX)),
                accessibility_text: s.accessibility_text.as_deref().and_then(|t| clean_text(t, validate::A11Y_MAX_CHARS)),
                // A filler points at a real sticker, never at itself or another filler.
                variant_of: s.variant_of.filter(|&v| v != si && p.stickers.get(v).is_some_and(|x| x.variant_of.is_none())),
                source_url: s.source_url.as_deref().filter(|_| backup).and_then(clean_url),
                encode: s.encode.clone().filter(|e| backup && e.is_object() && e.to_string().len() <= ENCODE_MAX_BYTES),
                created_at: s.created_at.filter(|_| backup).unwrap_or_else(store::now_ms).min(VERSION_MAX),
            });
        }
        for s in &mut stickers {
            s.variant_of = s.variant_of.and_then(|v| index.get(&v).copied());
        }
        let publisher = validate::sanitize_pack_string(&p.publisher, &name);
        let identifier = p.identifier.clone().filter(|_| backup);
        let path_of = |n: &str| staging.join(n).to_string_lossy().into_owned();
        shown.push(json!({
            "index": pi,
            "name": name,
            "publisher": publisher,
            "animated": p.animated,
            "bytes": bytes,
            "exists": identifier.as_ref().is_some_and(|i| here.packs.iter().any(|x| &x.identifier == i)),
            "stickers": stickers.iter().map(|s| json!({
                "image": path_of(&s.image),
                "sound": s.sound.as_deref().map(path_of),
                "title": s.title,
                "filler": s.variant_of.is_some(),
            })).collect::<Vec<_>>(),
        }));
        staged.push(StagedPack {
            identifier,
            publisher,
            // A friend's pack keeps the friend's name, whatever the publisher in Settings here is.
            publisher_custom: !backup || p.publisher_custom.unwrap_or(false),
            animated: p.animated,
            image_data_version: p.image_data_version.filter(|_| backup).unwrap_or(1).clamp(1, VERSION_MAX),
            created_at: p.created_at.filter(|_| backup).unwrap_or_else(store::now_ms).min(VERSION_MAX),
            tray,
            stickers,
            name,
        });
    }
    let s = Staged {
        kind: m.kind,
        next_pack_number: m.next_pack_number.unwrap_or(1).clamp(1, 1_000_000),
        default_publisher: m.default_publisher.as_deref().filter(|_| backup).map_or(String::new(), |p| validate::sanitize_pack_string(p, "")),
        packs: staged,
    };
    write(STAGED_JSON, &serde_json::to_vec(&s).or_else(|e| fail(FailKind::Io, e.to_string()))?)?;
    run.step(0)?;
    Ok(json!({
        "kind": m.kind,
        "bytes": fs::metadata(path).map_or(0, |m| m.len()),
        "created_at": m.created_at.filter(|_| backup).map(|t| t.min(VERSION_MAX)),
        "packs": shown,
        "warnings": warnings,
        "packs_here": here.packs.len(),
        "max_packs": MAX_PACKS,
    }))
}

// ---------------------------------------------------------------- commit

#[derive(Debug, Default, Serialize)]
pub struct CommitResult {
    pub added: usize,
    pub replaced: usize,
    pub skipped: usize,
}

/// Moves the staged packs numbered `select` into the store. `replace`: what to do with a pack
/// that is already here (false = leave the one here alone).
///
/// New files get new names, also inside the folder of a pack being replaced, and the single
/// `packs.json` rename switches over to them. Before it, the store doesn't know the new files
/// (they go back to staging on failure, so Import can be tried again); after it, the replaced files are unused (and removed).
pub fn commit(st: &Store, staging: &Path, select: &[usize], replace: bool) -> Result<CommitResult, String> {
    let gone = |_| "The unpacked files are gone (was the cache cleared?). Open the file again.".to_string();
    let s: Staged = serde_json::from_slice(&fs::read(staging.join(STAGED_JSON)).map_err(gone)?).map_err(|e| e.to_string())?;
    let mut placed: Vec<(PathBuf, PathBuf)> = vec![]; // staged file, its place in the store
    let mut dirs: Vec<PathBuf> = vec![];
    let mut old: Vec<PathBuf> = vec![];
    let r = st.edit(|d| {
        // Only a fresh install takes the backup's Settings name: with packs here it would rename them.
        if d.default_publisher.is_empty() && d.packs.is_empty() {
            d.default_publisher = s.default_publisher.clone();
        }
        let mut res = CommitResult::default();
        let mut todo = vec![];
        for (i, p) in s.packs.iter().enumerate() {
            if !select.contains(&i) {
                continue;
            }
            let existing = p.identifier.as_ref().and_then(|id| d.packs.iter().position(|x| &x.identifier == id));
            match existing {
                Some(_) if !replace => res.skipped += 1,
                Some(at) => {
                    if d.packs[at].added_to_whatsapp && p.stickers.len() < STICKERS_MIN {
                        return Err(format!(
                            "“{}” is in WhatsApp, and the backup's copy has fewer than {STICKERS_MIN} stickers. Untick it, or delete the pack first.",
                            d.packs[at].name
                        ));
                    }
                    res.replaced += 1;
                    todo.push((p, existing));
                }
                None => {
                    res.added += 1;
                    todo.push((p, None));
                }
            }
        }
        if d.packs.len() + res.added > MAX_PACKS {
            return Err(format!("WhatsApp allows {MAX_PACKS} packs per app and you have {}. Delete one first, or choose fewer.", d.packs.len()));
        }
        for (p, existing) in todo {
            let id = p.identifier.clone().unwrap_or_else(|| store::new_id("pack_"));
            let dir = st.pack_dir(&id);
            if !dir.exists() {
                fs::create_dir_all(&dir).map_err(|e| e.to_string())?;
                dirs.push(dir.clone());
            }
            let mut place = |from: &str, to: String| -> Result<String, String> {
                let target = dir.join(&to);
                let from = staging.join(from);
                placed.push((from.clone(), target.clone()));
                store::move_file(&from, &target).map_err(|e| format!("Couldn't store the pack: {e}"))?;
                Ok(to)
            };
            let tray = match &p.tray {
                Some(t) if existing.is_none() && !dir.join(TRAY_FILE).exists() => Some(place(t, TRAY_FILE.into())?),
                Some(t) => Some(place(t, format!("{}.png", store::new_id("tray_")))?),
                None => None,
            };
            let ids: Vec<String> = p.stickers.iter().map(|s| store::new_id(if s.variant_of.is_some() { "v_" } else { "s_" })).collect();
            let mut stickers = vec![];
            for (s, sid) in p.stickers.iter().zip(&ids) {
                let image = place(&s.image, format!("{sid}.webp"))?;
                let sound = s.sound.as_ref().map(|f| place(f, format!("{sid}.opus"))).transpose()?;
                stickers.push(json!({
                    "id": sid,
                    "image_file": image,
                    "sound_file": sound,
                    "emojis": s.emojis,
                    "accessibility_text": s.accessibility_text,
                    "title": s.title,
                    "source_url": s.source_url,
                    "variant_of": s.variant_of.and_then(|v| ids.get(v)),
                    "duration_ms": s.duration_ms,
                    "encode": s.encode,
                    "created_at": s.created_at,
                }));
            }
            // WhatsApp refetches a pack when this number changes. After a reinstall it may still
            // hold a newer version than the backup's, so go past anything it can have seen.
            let version = match (&p.identifier, existing) {
                (None, _) => 1,
                (_, at) => (p.image_data_version + 1).max(at.map_or(0, |a| d.packs[a].image_data_version + 1)).max(store::now_ms() / 1000),
            };
            // Built from JSON, not a struct literal: fields added to the store later get their defaults.
            let pack: store::Pack = serde_json::from_value(json!({
                "identifier": id,
                "name": p.name,
                "publisher": p.publisher,
                "publisher_custom": p.publisher_custom,
                "tray_image_file": tray,
                "image_data_version": version,
                // The app asks WhatsApp itself; a file's word doesn't count.
                "added_to_whatsapp": false,
                "animated": p.animated,
                "created_at": p.created_at,
                "stickers": stickers,
            }))
            .map_err(|e| e.to_string())?;
            match existing {
                Some(at) => {
                    let was = std::mem::replace(&mut d.packs[at], pack);
                    let names = was.stickers.iter().flat_map(|s| std::iter::once(&s.image_file).chain(&s.sound_file)).chain(&was.tray_image_file);
                    old.extend(names.filter(|n| !n.contains('/') && !n.contains("..")).map(|n| dir.join(n)));
                }
                None => d.packs.push(pack),
            }
        }
        d.next_pack_number = d.next_pack_number.max(s.next_pack_number);
        Ok(res)
    });
    if r.is_ok() {
        for f in &old {
            fs::remove_file(f).ok();
        }
    } else {
        for (from, to) in &placed {
            // `from` still exists when that very move failed: then `to` is at most a partial copy.
            if !from.exists() {
                store::move_file(to, from).ok();
            }
            fs::remove_file(to).ok();
        }
        for d in &dirs {
            fs::remove_dir(d).ok(); // only when empty
        }
    }
    r
}

// ---------------------------------------------------------------- JSON calls

/// `pack_file_*` methods. A refused file is a normal answer (`{"fail": {kind, message}}`), so
/// the app can word it by kind.
pub fn dispatch(method: &str, args: &Value) -> Result<Value, String> {
    let s = |k: &str| args.get(k).and_then(Value::as_str).ok_or(format!("bad argument '{k}'"));
    let token = args.get("token").and_then(Value::as_u64).unwrap_or(0);
    fn answer<T: Serialize>(r: Res<T>) -> Result<Value, String> {
        match r {
            Ok(v) => serde_json::to_value(v).map_err(|e| e.to_string()),
            Err(f) => Ok(json!({ "fail": f })),
        }
    }
    match method {
        "pack_file_info" => Ok(json!({ "ext": FILE_EXT, "max_bytes": MAX_FILE_BYTES })),
        "pack_file_progress" => {
            let (done, total) = progress(token);
            Ok(json!({ "done": done, "total": total }))
        }
        "pack_file_cancel" => {
            cancel(token);
            Ok(Value::Null)
        }
        "pack_file_export" => answer(export_pack(&Store::new(s("root")?), s("pack")?, Path::new(s("out")?), token)),
        "pack_file_backup" => answer(export_backup(&Store::new(s("root")?), Path::new(s("out")?), token)),
        "pack_file_open" => answer(open(&Store::new(s("root")?), Path::new(s("path")?), Path::new(s("staging")?), token)),
        "pack_file_commit" => {
            let select: Vec<usize> = Vec::deserialize(args.get("select").unwrap_or(&Value::Null)).map_err(|e| format!("bad argument 'select': {e}"))?;
            let replace = args.get("replace").and_then(Value::as_bool).unwrap_or(false);
            let r = commit(&Store::new(s("root")?), Path::new(s("staging")?), &select, replace)?;
            serde_json::to_value(r).map_err(|e| e.to_string())
        }
        _ => Err(format!("unknown method '{method}'")),
    }
}

#[cfg(test)]
#[path = "pack_file_tests.rs"]
mod tests;
