//! Sticker packs as files: share one pack with a friend, or back up and restore all of them.
//!
//! The container is a plain zip with every entry *stored* (the media is compressed already), so
//! any zip tool can open one, but only the exact shape [write_zip] makes is read back:
//! ```text
//! manifest.json            always first: format, version, kind, the packs' metadata
//! p0/tray.png  p0/s0.webp  p0/s0.opus  p0/s1.webp ...
//! projects/0/media.mp4 ...  only in a backup made with "Include videos for editing" (version 2)
//! ```
//! **Files are untrusted.** The reader refuses compression, zip64, encryption, links, gaps,
//! overlaps, duplicates and unlisted entries, reads through hard caps, and never uses a name from
//! the file as a path. [open] checks everything into a staging folder; [commit] then switches it
//! into the store with one `packs.json` write.
//!
//! `store::Pack` / `store::Sticker` are never serialised into a file: the manifest has its own
//! structs, so a field added to the store can't leak into a shared pack by accident.

use crate::edits;
use crate::pack_projects::{self as projects, Collector, MProject, MSource, Role, MAX_PROJECTS_BYTES};
use crate::store::{self, Store, DEFAULT_EMOJI, MAX_PACKS, TRAY_FILE};
use crate::validate::{self, STICKERS_MAX, STICKERS_MIN};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::collections::{BTreeSet, HashMap, HashSet};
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
/// Newest format this build reads. Files get the lowest version that can hold them: 1, or 2 when
/// edit projects are in them, so builds that know only version 1 ask for an update there instead
/// of calling the file damaged. A later version must keep
/// `manifest.json` as the first, stored entry with `format` and `version` in it, so that older
/// apps can still say "made by a newer version".
pub const FORMAT_VERSION: u64 = 2;
const VERSION_PLAIN: u64 = 1;
const VERSION_PROJECTS: u64 = 2;
const MANIFEST: &str = "manifest.json";

const MAX_MANIFEST_BYTES: u64 = 4 * 1024 * 1024;
const MAX_ENTRIES: usize = 1 + MAX_PACKS * (1 + 2 * STICKERS_MAX);
/// Each sticker's project adds at most a photo and a sound.
const MAX_PROJECT_ENTRIES: usize = 2 * MAX_PACKS * STICKERS_MAX;
const MAX_ENTRY_NAME: usize = 64;
/// Everything the packs themselves can take, by the per-file limits.
const MAX_PLAIN_BYTES: u64 = MAX_MANIFEST_BYTES
    + (MAX_PACKS as u64)
        * (validate::TRAY_MAX_BYTES
            + STICKERS_MAX as u64 * (validate::ANIMATED_STICKER_MAX_BYTES + validate::SOUND_MAX_BYTES))
    + ((MAX_ENTRIES + MAX_PROJECT_ENTRIES) as u64) * 256;
/// The biggest file there can be: a backup with edit projects.
pub const MAX_FILE_BYTES: u64 = MAX_PLAIN_BYTES + MAX_PROJECTS_BYTES;
// Offsets in a plain zip are 32 bits, and FAT32 cards end one byte below 4 GB.
const _: () = assert!(MAX_FILE_BYTES < u32::MAX as u64);
/// So much of a file's start always holds the whole manifest, for [size_limit].
const HEAD_BYTES: u64 = MAX_MANIFEST_BYTES + 1024;
const CHUNK: usize = 256 * 1024;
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
    /// Backup only: the media behind the stickers' `project`s.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    sources: Vec<MSource>,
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
    /// What the editor needs to reopen it; version 2.
    #[serde(default, skip_serializing_if = "Option::is_none", deserialize_with = "projects::lenient")]
    project: Option<MProject>,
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

/// Feeds more bytes into a running checksum; it starts at `!0` and ends inverted.
fn crc_more(crc: u32, b: &[u8]) -> u32 {
    b.iter().fold(crc, |c, &x| ZIP_CRC[((c ^ x as u32) & 0xff) as usize] ^ (c >> 8))
}
fn crc32(b: &[u8]) -> u32 {
    !crc_more(!0, b)
}

fn u16at(b: &[u8], o: usize) -> u16 {
    u16::from_le_bytes([b[o], b[o + 1]])
}
fn u32at(b: &[u8], o: usize) -> u32 {
    u32::from_le_bytes([b[o], b[o + 1], b[o + 2], b[o + 3]])
}

/// 1980-01-01: the zip doesn't say when it was made.
const DOS_DATE: u16 = 0x21;

struct ZipWriter<W: Write + Seek> {
    out: W,
    at: u64,
    central: Vec<u8>,
    count: u16,
}

impl<W: Write + Seek> ZipWriter<W> {
    fn new(out: W) -> Self {
        ZipWriter { out, at: 0, central: vec![], count: 0 }
    }

    fn header(name: &str, crc: u32, size: u32) -> Vec<u8> {
        // version, flags, method (stored), time, date, crc, sizes, name length, extra length
        let mut h = Vec::with_capacity(26);
        for v in [20u16, 0, 0, 0, DOS_DATE] {
            h.extend_from_slice(&v.to_le_bytes());
        }
        for v in [crc, size, size] {
            h.extend_from_slice(&v.to_le_bytes());
        }
        h.extend_from_slice(&(name.len() as u16).to_le_bytes());
        h.extend_from_slice(&[0, 0]);
        h
    }

    fn add(&mut self, name: &str, data: &[u8]) -> std::io::Result<()> {
        self.add_from(name, &mut &data[..], data.len() as u64, |_| Ok(())).map_err(|e| std::io::Error::other(e.message))
    }

    /// Adds an entry of exactly [size] bytes without holding it in memory. The reader takes no
    /// checksum behind the data, so the header is filled in afterwards.
    fn add_from(&mut self, name: &str, data: &mut dyn Read, size: u64, step: impl Fn(u64) -> Res<()>) -> Res<()> {
        let werr = io_err("Couldn't write the file");
        let (start, data_at) = (self.at, self.at + 30 + name.len() as u64);
        // Plain zip fields are 32 bits (16 for the count); the size caps stay well below that.
        let (Ok(start32), Ok(size32), Ok(_), Some(count)) =
            (u32::try_from(start), u32::try_from(size), u32::try_from(data_at + size), self.count.checked_add(1))
        else {
            return fail(FailKind::Io, "The file would be too big.");
        };
        self.out.write_all(b"PK\x03\x04").map_err(&werr)?;
        self.out.write_all(&Self::header(name, 0, size32)).map_err(&werr)?;
        self.out.write_all(name.as_bytes()).map_err(&werr)?;
        let (mut crc, mut left) = (!0, size);
        let mut buf = vec![0u8; CHUNK.min(size as usize)];
        while left > 0 {
            let n = buf.len().min(left as usize);
            data.read_exact(&mut buf[..n]).map_err(io_err("Couldn't read a sticker's files"))?;
            crc = crc_more(crc, &buf[..n]);
            self.out.write_all(&buf[..n]).map_err(&werr)?;
            left -= n as u64;
            step(n as u64)?;
        }
        let h = Self::header(name, !crc, size32);
        self.out.seek(SeekFrom::Start(start + 4)).map_err(&werr)?;
        self.out.write_all(&h).map_err(&werr)?;
        self.out.seek(SeekFrom::Start(data_at + size)).map_err(&werr)?;

        self.central.extend_from_slice(b"PK\x01\x02\x14\x00");
        self.central.extend_from_slice(&h);
        self.central.extend_from_slice(&[0; 10]); // comment, disk, internal and external attributes
        self.central.extend_from_slice(&start32.to_le_bytes());
        self.central.extend_from_slice(name.as_bytes());
        self.at = data_at + size;
        self.count = count;
        Ok(())
    }

    fn finish(mut self) -> std::io::Result<W> {
        let at = u32::try_from(self.at).map_err(std::io::Error::other)?;
        self.out.write_all(&self.central)?;
        self.out.write_all(b"PK\x05\x06\0\0\0\0")?;
        self.out.write_all(&self.count.to_le_bytes())?;
        self.out.write_all(&self.count.to_le_bytes())?;
        self.out.write_all(&(self.central.len() as u32).to_le_bytes())?;
        self.out.write_all(&at.to_le_bytes())?;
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
    let mut m: Manifest = serde_json::from_slice(&bytes).or_else(|_| damaged("The file's list of packs is damaged."))?;
    if m.version < VERSION_PROJECTS || m.kind != Kind::Backup {
        // They have no place there. Media that came along anyway is then an unlisted entry.
        m.sources.clear();
        m.packs.iter_mut().flat_map(|p| &mut p.stickers).for_each(|s| s.project = None);
    }
    Ok(m)
}

/// The size a file like this can have, from its first [HEAD_BYTES] (or all of it), so that other
/// files and newer versions are refused before gigabytes are copied in.
pub fn size_limit(head: &Path) -> Res<u64> {
    let mut f = File::open(head).map_err(io_err("Couldn't read the file"))?;
    let len = f.metadata().map_err(io_err("Couldn't read the file"))?.len();
    read_manifest(&mut f, len).map(|m| m.size_limit())
}

impl Manifest {
    fn size_limit(&self) -> u64 {
        if self.sources.is_empty() { MAX_PLAIN_BYTES } else { MAX_FILE_BYTES }
    }
    fn max_entries(&self) -> usize {
        if self.sources.is_empty() { MAX_ENTRIES } else { MAX_ENTRIES + MAX_PROJECT_ENTRIES }
    }
    /// The entries of every pack: icons, pictures and sounds.
    fn pack_entries(&self) -> impl Iterator<Item = &String> {
        self.packs.iter().flat_map(|p| p.tray.iter().chain(p.stickers.iter().flat_map(|s| std::iter::once(&s.image).chain(&s.sound))))
    }
}

/// The strict container check: entries stored back to back from byte 0, then the directory, then
/// the end record, and nothing else. So there is no room for overlaps, hidden data or lies about
/// sizes, and nothing is allocated from a number that wasn't checked first.
fn read_directory(mut file: File, len: u64, max_entries: usize) -> Res<Archive> {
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
    if count == 0 || count > max_entries || dir_size > (count * (46 + MAX_ENTRY_NAME)) as u64 {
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

    /// Like [take] for a big file: goes through it in pieces, into [to] when there is one.
    /// Ok(Err(why)): the entry can't be used, but the rest of the file can.
    fn copy(&mut self, name: &str, cap: u64, to: Option<&Path>, run: &Running) -> Res<Result<(), String>> {
        let Some(e) = self.entries.remove(name) else { return Ok(Err("its stored video or photo is missing".into())) };
        if e.size > cap {
            run.step(e.size)?;
            return Ok(Err("its stored video or photo is too big".into()));
        }
        let mut out = to
            .map(|p| fs::OpenOptions::new().write(true).create_new(true).open(p))
            .transpose()
            .map_err(io_err("Couldn't unpack the file"))?;
        self.file.seek(SeekFrom::Start(e.data_at)).map_err(io_err("Couldn't read the file"))?;
        let mut buf = vec![0u8; CHUNK.min(e.size as usize)];
        let (mut crc, mut left) = (!0, e.size);
        while left > 0 {
            let n = buf.len().min(left as usize);
            self.file.read_exact(&mut buf[..n]).map_err(io_err("Couldn't read the file"))?;
            crc = crc_more(crc, &buf[..n]);
            if let Some(o) = &mut out {
                o.write_all(&buf[..n]).map_err(io_err("Couldn't unpack the file"))?;
            }
            left -= n as u64;
            run.step(n as u64)?;
        }
        Ok(if !crc == e.crc { Ok(()) } else { Err("its stored video or photo is damaged".into()) })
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
    /// Stickers (without fillers) whose edit project is in the file, and whose isn't.
    pub editable: usize,
    pub not_editable: usize,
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
    export(st, std::slice::from_ref(p), Kind::Pack, None, false, out, token)
}

/// Writes every pack, unfinished ones included. A sticker whose files are missing or broken is
/// left out and named in the warnings: one bad file must not block the backup of the rest.
/// [with_projects] adds what editing the stickers needs, several MB for each.
pub fn export_backup(st: &Store, out: &Path, with_projects: bool, token: u64) -> Res<ExportResult> {
    let d = st.read().or_else(|e| fail(FailKind::Io, e))?;
    if d.packs.is_empty() {
        return fail(FailKind::Io, "There are no packs to back up yet.");
    }
    export(st, &d.packs, Kind::Backup, Some(&d), with_projects, out, token)
}

#[derive(Debug, Serialize)]
pub struct BackupSizes {
    /// The packs alone.
    pub bytes: u64,
    /// What "Include videos for editing" adds.
    pub projects_bytes: u64,
    /// Stickers (without fillers) it keeps editable.
    pub editable: usize,
    /// Stickers with a project that can't be included.
    pub left_out: usize,
}

/// What a backup made now would take, for the choice before it is made. Reads only file sizes and
/// media headers.
pub fn backup_sizes(st: &Store) -> Res<BackupSizes> {
    let d = st.read().or_else(|e| fail(FailKind::Io, e))?;
    let mut c = Collector::new(st, MAX_PROJECTS_BYTES);
    let mut r = BackupSizes { bytes: stored_bytes(st, &d.packs), projects_bytes: 0, editable: 0, left_out: 0 };
    for s in d.packs.iter().flat_map(|p| &p.stickers) {
        let Some(p) = &s.project else { continue };
        let ok = c.add(p).is_ok();
        if s.variant_of.is_none() {
            *if ok { &mut r.editable } else { &mut r.left_out } += 1;
        }
    }
    r.projects_bytes = c.bytes;
    Ok(r)
}

/// The size of the packs' pictures and sounds.
fn stored_bytes(st: &Store, packs: &[store::Pack]) -> u64 {
    let size = |p: &store::Pack, f: &str| fs::metadata(st.pack_dir(&p.identifier).join(f)).map_or(0, |m| m.len());
    packs.iter().flat_map(|p| p.stickers.iter().map(move |s| size(p, &s.image_file) + s.sound_file.as_ref().map_or(0, |f| size(p, f)))).sum()
}

fn export(st: &Store, packs: &[store::Pack], kind: Kind, all: Option<&store::StoreData>, with_projects: bool, out: &Path, token: u64) -> Res<ExportResult> {
    let r = export_inner(st, packs, kind, all, with_projects, out, token);
    if r.is_err() {
        fs::remove_file(out).ok();
    }
    r
}

fn export_inner(
    st: &Store, packs: &[store::Pack], kind: Kind, all: Option<&store::StoreData>, with_projects: bool, out: &Path, token: u64,
) -> Res<ExportResult> {
    let run = Running::start(token);
    let backup = kind == Kind::Backup;
    // Without one no sticker's project is even looked at; a shared pack never gets one.
    let mut collector = (backup && with_projects).then(|| Collector::new(st, MAX_PROJECTS_BYTES));
    let (mut editable, mut not_editable) = (0, 0);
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
            let mut project = None;
            if let Some(p) = s.project.as_ref().filter(|_| backup) {
                match collector.as_mut().map(|c| c.add(p)) {
                    Some(Ok(m)) => project = Some(m),
                    Some(Err(e)) if s.variant_of.is_none() => problem(format!("“{label}” can't be edited after a restore ({e})"))?,
                    _ => {}
                }
                if s.variant_of.is_none() {
                    *if project.is_some() { &mut editable } else { &mut not_editable } += 1;
                }
            }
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
                project,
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
    let mut media = vec![]; // entry name, file, size
    let mut sources = vec![];
    for (i, src) in collector.map_or(vec![], |c| c.sources).into_iter().enumerate() {
        let mut m = MSource::default();
        for (role, (path, len)) in src {
            let file = format!("projects/{i}/{}", role.file_name());
            m.files.push(projects::MFile { role: role.file_name(), file: file.clone() });
            media.push((file, path, len));
        }
        sources.push(m);
    }
    let manifest = Manifest {
        format: FORMAT_ID.into(),
        version: if sources.is_empty() { VERSION_PLAIN } else { VERSION_PROJECTS },
        kind,
        created_at: backup.then(store::now_ms),
        next_pack_number: all.map(|d| d.next_pack_number),
        default_publisher: all.map(|d| d.default_publisher.clone()),
        packs: mpacks,
        sources,
    };
    let json = serde_json::to_vec(&manifest).or_else(|e| fail(FailKind::Io, e.to_string()))?;
    let total = stored_bytes(st, packs) + media.iter().map(|m| m.2).sum::<u64>();
    check_space(out.parent().unwrap_or(Path::new("/")), total + json.len() as u64)?;
    run.total(total * 2); // written, then read back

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
    for (name, path, len) in &media {
        let mut f = File::open(path).map_err(io_err("Couldn't read a sticker's stored video"))?;
        zip.add_from(name, &mut f, *len, |n| run.step(n))?;
    }
    let f = zip.finish().map_err(io_err(werr))?.into_inner().or_else(|e| fail(FailKind::Io, format!("{werr}: {e}")))?;
    f.sync_all().map_err(io_err(werr))?;
    drop(f);
    // Read it back the way a restore would. The user may be about to uninstall the app.
    verify(out, media.len(), &run).map_err(|e| match e.kind {
        FailKind::Cancelled => e,
        _ => Fail { kind: FailKind::Io, message: format!("The new file failed its check: {}", e.message) },
    })?;
    let bytes = fs::metadata(out).map_err(io_err(werr))?.len();
    Ok(ExportResult { bytes, packs: npacks, stickers: count, editable, not_editable, warnings })
}

/// Container, manifest and every checksum, without decoding or writing anything.
fn verify(path: &Path, media: usize, run: &Running) -> Res<()> {
    let (m, mut a) = open_checked(path)?;
    let sources: Vec<&String> = m.sources.iter().flat_map(|s| s.files.iter().map(|f| &f.file)).collect();
    if sources.len() != media {
        return damaged("a stored video is missing");
    }
    let packs = m.pack_entries().map(|n| (n, validate::ANIMATED_STICKER_MAX_BYTES));
    for (n, cap) in packs.chain(sources.into_iter().map(|n| (n, Role::Video.max_bytes()))) {
        a.copy(n, cap, None, run)?.or_else(|_| damaged("a checksum doesn't match"))?;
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

/// A project whose files are unpacked and checked, in the folder `src_<source>`.
#[derive(Debug, Serialize, Deserialize)]
struct StagedProject {
    source: usize,
    /// The files its settings name.
    files: Vec<String>,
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
    project: Option<StagedProject>,
}

const STAGED_JSON: &str = "staged.json";

fn source_folder(i: usize) -> String {
    format!("src_{i}")
}

/// Manifest + container + the count rules: everything that can be refused before reading media.
///
/// A source's file that isn't there is taken off the list: that costs its stickers their project,
/// not the user the backup.
fn open_checked(path: &Path) -> Res<(Manifest, Archive)> {
    let mut f = File::open(path).map_err(io_err("Couldn't read the file"))?;
    let len = f.metadata().map_err(io_err("Couldn't read the file"))?.len();
    let mut m = read_manifest(&mut f, len)?;
    if len > m.size_limit() {
        return damaged("The file is bigger than any sticker backup can be.");
    }
    let mut a = read_directory(f, len, m.max_entries())?;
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
    for n in m.pack_entries() {
        if !left.remove(n.as_str()) {
            return damaged("The file is damaged or was altered (a listed sticker file is missing or used twice).");
        }
    }
    for s in &mut m.sources {
        s.files.retain(|f| left.remove(f.file.as_str()));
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
    // Unpacked source files, or why not: each once, however many stickers share it.
    let mut unpacked: HashMap<(usize, Role), Result<Option<f64>, String>> = HashMap::new();
    let mut budget = MAX_PROJECTS_BYTES;
    let mut unpack = |a: &mut Archive, source: usize, role: Role| -> Res<Result<Option<f64>, String>> {
        if let Some(r) = unpacked.get(&(source, role)) {
            return Ok(r.clone());
        }
        let name = role.file_name();
        let r = match m.sources.get(source).and_then(|s| s.files.iter().find(|f| f.role == name)) {
            None => Err("its stored video or photo is missing".to_string()),
            Some(f) => {
                let size = a.entries.get(&f.file).map_or(0, |e| e.size);
                let dir = staging.join(source_folder(source));
                fs::create_dir_all(&dir).map_err(io_err("Couldn't unpack the file"))?;
                let to = dir.join(&name);
                let r = a.copy(&f.file, role.max_bytes().min(budget), Some(&to), run)?.and_then(|()| projects::check_media(&to, role));
                match r {
                    Ok(_) => budget -= size,
                    Err(_) => drop(fs::remove_file(&to)),
                }
                r
            }
        };
        unpacked.insert((source, role), r.clone());
        Ok(r)
    };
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
        let mut shown_projects: Vec<Value> = vec![];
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
            let mut project = None;
            let mut shown_project = Value::Null;
            if let Some(p) = &s.project {
                let mut usable = projects::roles_needed(&p.settings);
                let mut seconds: Option<f64> = None;
                for r in usable.clone().unwrap_or_default() {
                    match unpack(&mut a, p.source, r)? {
                        Ok(s) => seconds = s.or(seconds),
                        Err(e) => usable = Err(e),
                    }
                }
                match usable {
                    Ok(roles) => {
                        project = Some(StagedProject { source: p.source, files: roles.iter().map(|r| r.file_name()).collect() });
                        shown_project = json!({ "settings": p.settings, "seconds": seconds });
                    }
                    Err(e) if s.variant_of.is_none() => problem(format!("{label} can't be edited after the restore ({e})"))?,
                    Err(_) => {}
                }
            }
            shown_projects.push(shown_project);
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
                project,
            });
        }
        for s in &mut stickers {
            s.variant_of = s.variant_of.and_then(|v| index.get(&v).copied());
        }
        let publisher = validate::sanitize_pack_string(&p.publisher, &name);
        let identifier = p.identifier.clone().filter(|_| backup);
        let existing = identifier.as_ref().and_then(|i| here.packs.iter().find(|x| &x.identifier == i));
        let path_of = |n: &str| staging.join(n).to_string_lossy().into_owned();
        shown.push(json!({
            "index": pi,
            "name": name,
            "publisher": publisher,
            "animated": p.animated,
            "bytes": bytes,
            "exists": existing.is_some(),
            // Stickers of the pack here that can be edited: what replacing it may cost.
            "editable_here": existing.map_or(0, |x| x.stickers.iter().filter(|s| s.project.is_some() && s.variant_of.is_none()).count()),
            "stickers": stickers.iter().zip(shown_projects).map(|(s, project)| json!({
                "image": path_of(&s.image),
                "sound": s.sound.as_deref().map(path_of),
                "title": s.title,
                "filler": s.variant_of.is_some(),
                "project": project,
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
///
/// `settings`: the editor settings to store, by "pack/sticker" place in what [open] returned. The
/// app has put the file's settings through the type its editor uses; a sticker without an entry
/// here is stored without its project.
pub fn commit(st: &Store, staging: &Path, select: &[usize], replace: bool, settings: &HashMap<String, Value>) -> Result<CommitResult, String> {
    let gone = |_| "The unpacked files are gone (was the cache cleared?). Open the file again.".to_string();
    let s: Staged = serde_json::from_slice(&fs::read(staging.join(STAGED_JSON)).map_err(gone)?).map_err(|e| e.to_string())?;
    let mut placed: Vec<(PathBuf, PathBuf)> = vec![]; // staged file, its place in the store
    let mut dirs: Vec<PathBuf> = vec![];
    let mut old: Vec<PathBuf> = vec![];
    // Under the store's lock from here on, like the sweep of unused sources: that one runs after
    // packs.json is written, when the new folders are in it.
    let r = st.edit(|d| {
        let mut sources: HashMap<usize, String> = HashMap::new(); // staged source -> its new id
        // Only a fresh install takes the backup's Settings name: with packs here it would rename them.
        if d.default_publisher.is_empty() && d.packs.is_empty() {
            d.default_publisher = s.default_publisher.clone();
        }
        let mut res = CommitResult::default();
        let mut todo = vec![];
        let sources_root = st.sources_root();
        if !sources_root.exists() {
            dirs.push(sources_root.clone()); // made by the first move
        }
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
                    todo.push((i, p, existing));
                }
                None => {
                    res.added += 1;
                    todo.push((i, p, None));
                }
            }
        }
        if d.packs.len() + res.added > MAX_PACKS {
            return Err(format!("WhatsApp allows {MAX_PACKS} packs per app and you have {}. Delete one first, or choose fewer.", d.packs.len()));
        }
        for (pi, p, existing) in todo {
            let id = p.identifier.clone().unwrap_or_else(|| store::new_id("pack_"));
            let dir = st.pack_dir(&id);
            if !dir.exists() {
                fs::create_dir_all(&dir).map_err(|e| e.to_string())?;
                dirs.push(dir.clone());
            }
            // First the sources, each only once, whichever of the chosen packs use it.
            let mut stored: Vec<Option<Value>> = vec![];
            for (si, s) in p.stickers.iter().enumerate() {
                let (Some(sp), Some(set)) = (&s.project, settings.get(&format!("{pi}/{si}"))) else {
                    stored.push(None);
                    continue;
                };
                if !names_exactly(set, &sp.files) {
                    stored.push(None);
                    continue;
                }
                let id = match sources.get(&sp.source) {
                    Some(id) => id.clone(),
                    None => {
                        let id = store::new_id(edits::SOURCE_PREFIX);
                        let (from, to) = (staging.join(source_folder(sp.source)), sources_root.join(&id));
                        placed.push((from.clone(), to.clone()));
                        edits::move_dir(&from, &to).map_err(|e| format!("Couldn't store the videos for editing: {e}"))?;
                        sources.insert(sp.source, id.clone());
                        id
                    }
                };
                stored.push(Some(json!({ "source": id, "settings": set })));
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
            for ((s, sid), project) in p.stickers.iter().zip(&ids).zip(stored) {
                let image = place(&s.image, format!("{sid}.webp"))?;
                let sound = s.sound.as_ref().map(|f| place(f, format!("{sid}.opus"))).transpose()?;
                stickers.push(json!({
                    "project": project,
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
            if to.is_dir() {
                if !from.exists() {
                    edits::move_dir(to, from).ok();
                }
                fs::remove_dir_all(to).ok();
                continue;
            }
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

/// The settings name the very files that were unpacked and checked for this sticker.
fn names_exactly(settings: &Value, files: &[String]) -> bool {
    let of = |v: Vec<String>| v.into_iter().collect::<BTreeSet<_>>();
    projects::roles_needed(settings).is_ok_and(|r| of(r.iter().map(|r| r.file_name()).collect()) == of(files.to_vec()))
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
        "pack_file_info" => Ok(json!({ "ext": FILE_EXT, "head_bytes": HEAD_BYTES })),
        // The start of a file on its way in: is it ours, and how big can it be?
        "pack_file_size_limit" => answer(size_limit(Path::new(s("path")?)).map(|n| json!({ "max_bytes": n }))),
        "pack_file_backup_sizes" => answer(backup_sizes(&Store::new(s("root")?))),
        "pack_file_progress" => {
            let (done, total) = progress(token);
            Ok(json!({ "done": done, "total": total }))
        }
        "pack_file_cancel" => {
            cancel(token);
            Ok(Value::Null)
        }
        "pack_file_export" => answer(export_pack(&Store::new(s("root")?), s("pack")?, Path::new(s("out")?), token)),
        "pack_file_backup" => {
            let projects = args.get("projects").and_then(Value::as_bool).unwrap_or(false);
            answer(export_backup(&Store::new(s("root")?), Path::new(s("out")?), projects, token))
        }
        "pack_file_open" => answer(open(&Store::new(s("root")?), Path::new(s("path")?), Path::new(s("staging")?), token)),
        "pack_file_commit" => {
            let select: Vec<usize> = Vec::deserialize(args.get("select").unwrap_or(&Value::Null)).map_err(|e| format!("bad argument 'select': {e}"))?;
            let replace = args.get("replace").and_then(Value::as_bool).unwrap_or(false);
            let settings = args.get("settings").map_or(Ok(HashMap::new()), HashMap::deserialize).map_err(|e| format!("bad argument 'settings': {e}"))?;
            let r = commit(&Store::new(s("root")?), Path::new(s("staging")?), &select, replace, &settings)?;
            serde_json::to_value(r).map_err(|e| e.to_string())
        }
        _ => Err(format!("unknown method '{method}'")),
    }
}

#[cfg(test)]
#[path = "pack_file_tests.rs"]
mod tests;
