//! Edit projects in a backup file: which stored files one needs, their limits, and the checks
//! that a file is what the app itself writes. The container and the import steps are in
//! `pack_file.rs`; what a project is on disk is in `edits.rs`.
//!
//! Media is never held in memory here, only headers are read: a source can be tens of MB.

use crate::edits::ProjectRef;
use crate::store::Store;
use crate::validate;
use serde::{Deserialize, Deserializer, Serialize};
use serde_json::Value;
use std::collections::{BTreeMap, HashMap};
use std::fs::{self, File};
use std::io::{Read, Seek, SeekFrom};
use std::path::{Path, PathBuf};

/// All sources of one backup together. Keeps the whole file below 4 GB, where a plain zip (and
/// the FAT32 of many SD cards) ends.
pub const MAX_PROJECTS_BYTES: u64 = 3 << 30;
/// The app writes about 400 bytes.
pub const SETTINGS_MAX_BYTES: usize = 4096;
/// The app keeps at most 20 s.
const MAX_MEDIA_S: f64 = 60.0;
const MAX_SIDE: u32 = 4096;

/// A file of a source folder. The names on disk are made from this, never taken from a backup.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, PartialOrd, Ord)]
pub enum Role {
    Video,
    Sound,
    Photo(u16),
}

impl Role {
    pub fn file_name(self) -> String {
        match self {
            Role::Video => "media.mp4".into(),
            Role::Sound => "sound.m4a".into(),
            Role::Photo(n) => format!("photo_{n}.webp"),
        }
    }

    pub fn parse(name: &str) -> Option<Role> {
        let r = match name {
            "media.mp4" => Role::Video,
            "sound.m4a" => Role::Sound,
            _ => Role::Photo(name.strip_prefix("photo_")?.strip_suffix(".webp")?.parse().ok().filter(|n| *n <= 999)?),
        };
        (r.file_name() == name).then_some(r)
    }

    /// Well above what 20 s of 720p, 20 s of 128 kb/s sound or a 1440 px photo take: the video
    /// is encoded by quality, so a very busy one has no fixed size.
    pub fn max_bytes(self) -> u64 {
        match self {
            Role::Video => 128 << 20,
            Role::Sound => 4 << 20,
            Role::Photo(_) => 16 << 20,
        }
    }
}

/// The files the editor opens for these settings. The settings are otherwise opaque to the core:
/// the app parses them with the type its editor uses (`EditSettings`), also on import.
pub fn roles_needed(settings: &Value) -> Result<Vec<Role>, String> {
    let bad = || "its settings can't be read".to_string();
    if !settings.is_object() || settings.to_string().len() > SETTINGS_MAX_BYTES {
        return Err(bad());
    }
    let photo = settings.get("photo").filter(|p| !p.is_null());
    let is_photo = settings.get("kind").and_then(Value::as_str) == Some("photo");
    if photo.is_some() != is_photo {
        return Err(bad());
    }
    let Some(p) = photo else { return Ok(vec![Role::Video]) };
    let mut v = vec![p.as_str().and_then(Role::parse).filter(|r| matches!(r, Role::Photo(_))).ok_or_else(bad)?];
    if settings.get("has_sound").and_then(Value::as_bool).unwrap_or(true) {
        v.push(Role::Sound);
    }
    Ok(v)
}

/// Checks that the file is of the kind [role] stands for. Returns the length in seconds of a
/// video or sound.
pub fn check_media(path: &Path, role: Role) -> Result<Option<f64>, String> {
    let mut f = File::open(path).map_err(|_| "its stored video or photo is missing".to_string())?;
    let len = f.metadata().map_err(|e| e.to_string())?.len();
    if len > role.max_bytes() {
        return Err("its stored video or photo is too big".into());
    }
    let r = match role {
        Role::Photo(_) => check_photo(&mut f, len).map(|_| None),
        // A file with sound but no picture track can be made into a (placeholder) sticker too.
        Role::Video => mp4_info(&mut f, len).filter(|m| (m.video || m.audio) && m.side <= MAX_SIDE).map(|m| Some(m.seconds)),
        Role::Sound => mp4_info(&mut f, len).filter(|m| m.audio && !m.video).map(|m| Some(m.seconds)),
    };
    r.filter(|s| s.is_none_or(|s| s <= MAX_MEDIA_S)).ok_or_else(|| "its stored video or photo is damaged or of another kind".into())
}

fn check_photo(f: &mut File, len: u64) -> Option<()> {
    let mut b = [0u8; 30];
    f.read_exact(&mut b).ok()?;
    let i = validate::webp_info(&b).ok()?;
    let riff = u32::from_le_bytes([b[4], b[5], b[6], b[7]]) as u64 + 8;
    (riff == len && !i.animated && (1..=MAX_SIDE).contains(&i.width) && (1..=MAX_SIDE).contains(&i.height)).then_some(())
}

#[derive(Default)]
struct Mp4 {
    video: bool,
    audio: bool,
    side: u32,
    seconds: f64,
}

/// (type, start of the contents, end) of each box between [at] and [end]. None when they don't
/// fill that range exactly.
fn boxes(f: &mut File, mut at: u64, end: u64) -> Option<Vec<([u8; 4], u64, u64)>> {
    let mut v = vec![];
    while at < end {
        let h: [u8; 8] = bytes_at(f, at)?;
        let size = u32::from_be_bytes([h[0], h[1], h[2], h[3]]) as u64;
        // 0 ("to the end") and 1 (64-bit size) are never needed at this size.
        if size < 8 || size > end - at || v.len() == 64 {
            return None;
        }
        v.push(([h[4], h[5], h[6], h[7]], at + 8, at + size));
        at += size;
    }
    Some(v)
}

fn bytes_at<const N: usize>(f: &mut File, at: u64) -> Option<[u8; N]> {
    let mut b = [0u8; N];
    f.seek(SeekFrom::Start(at)).ok()?;
    f.read_exact(&mut b).ok()?;
    Some(b)
}

/// The mp4 / m4a layout ffmpeg writes: `ftyp` first, a whole `moov` and `mdat`. Because of the
/// first box ffmpeg can only take it for an mp4, never for a playlist naming other files.
fn mp4_info(f: &mut File, len: u64) -> Option<Mp4> {
    let top = boxes(f, 0, len)?;
    let one = |t: &[u8; 4]| Some(top.iter().filter(|b| &b.0 == t)).and_then(|mut i| i.next().filter(|_| i.next().is_none()));
    if &top.first()?.0 != b"ftyp" || !top.iter().any(|b| &b.0 == b"mdat") {
        return None;
    }
    let &(_, start, end) = one(b"moov")?;
    let mut m = Mp4::default();
    let mut timed = false;
    let be = |b: &[u8]| b.iter().fold(0u64, |n, &x| n << 8 | x as u64);
    for (t, a, e) in boxes(f, start, end)? {
        match &t {
            b"mvhd" if e - a >= 32 => {
                let b: [u8; 32] = bytes_at(f, a)?;
                let (scale, dur) = if b[0] == 1 { (be(&b[20..24]), be(&b[24..32])) } else { (be(&b[12..16]), be(&b[16..20])) };
                m.seconds = dur as f64 / scale as f64;
                timed = scale > 0;
            }
            b"trak" => {
                let mut side = 0;
                for (t, a, e) in boxes(f, a, e)? {
                    match &t {
                        // Width and height, 16.16 fixed point, are its last 8 bytes.
                        b"tkhd" if e - a >= 8 => {
                            let b: [u8; 8] = bytes_at(f, e - 8)?;
                            side = be(&b[..2]).max(be(&b[4..6])) as u32;
                        }
                        b"mdia" => {
                            for (t, a, e) in boxes(f, a, e)? {
                                if &t == b"hdlr" && e - a >= 12 {
                                    let b: [u8; 12] = bytes_at(f, a)?;
                                    m.video |= &b[8..] == b"vide";
                                    m.audio |= &b[8..] == b"soun";
                                }
                            }
                        }
                        _ => {}
                    }
                }
                m.side = m.side.max(side);
            }
            _ => {}
        }
    }
    timed.then_some(m)
}

// ---------------------------------------------------------------- in the manifest

/// One source folder; stickers refer to it by its place in the list, so a shared one is in the
/// file once, whichever packs its stickers are in.
#[derive(Debug, Default, Serialize, Deserialize)]
pub struct MSource {
    pub files: Vec<MFile>,
}

#[derive(Debug, Serialize, Deserialize)]
pub struct MFile {
    /// What it is, as the app's own file name (see [Role]).
    #[serde(rename = "as")]
    pub role: String,
    /// Its entry in the zip.
    pub file: String,
}

#[derive(Debug, Serialize, Deserialize)]
pub struct MProject {
    pub source: usize,
    pub settings: Value,
}

/// A project that doesn't parse costs the sticker its project, not the user the backup.
pub fn lenient<'de, D: Deserializer<'de>>(d: D) -> Result<Option<MProject>, D::Error> {
    Ok(Option::<Value>::deserialize(d)?.and_then(|v| serde_json::from_value(v).ok()))
}

// ---------------------------------------------------------------- collecting them for a backup

/// The sources a backup takes along: each one once, and of a photo batch only the pictures its
/// stickers still use.
pub struct Collector<'a> {
    st: &'a Store,
    max: u64,
    pub bytes: u64,
    index: HashMap<String, usize>,
    pub sources: Vec<BTreeMap<Role, (PathBuf, u64)>>,
}

impl<'a> Collector<'a> {
    pub fn new(st: &'a Store, max: u64) -> Self {
        Collector { st, max, bytes: 0, index: HashMap::new(), sources: vec![] }
    }

    /// Err: why this sticker's project can't be in the backup.
    pub fn add(&mut self, p: &ProjectRef) -> Result<MProject, String> {
        let roles = roles_needed(&p.settings)?;
        let dir = self.st.source_dir(&p.source).ok_or("its stored video or photo is missing")?;
        let have = self.index.get(&p.source).copied();
        let mut new = vec![];
        for r in roles {
            if have.is_some_and(|i| self.sources[i].contains_key(&r)) {
                continue;
            }
            let path = dir.join(r.file_name());
            check_media(&path, r)?;
            let len = fs::metadata(&path).map_err(|e| e.to_string())?.len();
            new.push((r, (path, len)));
        }
        let more: u64 = new.iter().map(|(_, (_, n))| n).sum();
        if self.bytes + more > self.max {
            return Err(format!("the videos are over the {} GB a backup can hold", self.max >> 30));
        }
        self.bytes += more;
        let i = have.unwrap_or_else(|| {
            self.sources.push(BTreeMap::new());
            self.index.insert(p.source.clone(), self.sources.len() - 1);
            self.sources.len() - 1
        });
        self.sources[i].extend(new);
        Ok(MProject { source: i, settings: p.settings.clone() })
    }
}
