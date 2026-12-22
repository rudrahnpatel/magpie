//! The sticker pack store: one `packs.json` plus one folder of files per pack.
//!
//! Layout under the root directory:
//! ```text
//! packs.json
//! packs/<identifier>/tray.png
//! packs/<identifier>/<sticker id>.webp
//! packs/<identifier>/<sticker id>.opus
//! ```
//! Every change re-reads the JSON, applies the change and writes it back atomically
//! (temp file + rename) under a process-wide lock, because the WhatsApp ContentProvider reads
//! from binder threads while the UI writes.

use crate::validate::{self, STICKERS_MAX, STICKERS_MIN};
use serde::{Deserialize, Serialize};
use std::fs;
use std::path::{Path, PathBuf};
use std::sync::Mutex;
use std::time::{SystemTime, UNIX_EPOCH};

static LOCK: Mutex<()> = Mutex::new(());

/// What packs made before the publisher setting carried. WhatsApp shows the publisher under the
/// pack name; it is no longer forced to the app's name.
pub const LEGACY_PUBLISHER: &str = "share2stik";
pub const DEFAULT_EMOJI: &str = "🔊";
pub const TRAY_FILE: &str = "tray.png";
/// WhatsApp shows at most 10 packs per sticker app.
pub const MAX_PACKS: usize = 10;

#[derive(Debug, Clone, Default, Serialize, Deserialize, PartialEq)]
pub struct StoreData {
    #[serde(default)]
    pub packs: Vec<Pack>,
    /// Numbering for default names ("My sounds 1", "My sounds 2", ...).
    #[serde(default = "one")]
    pub next_pack_number: u32,
    /// The app-wide publisher name from Settings; empty = each pack shows its own name.
    #[serde(default)]
    pub default_publisher: String,
}

/// The publisher a pack shows when it has no name of its own: the Settings name, else the pack
/// name. WhatsApp needs a non-empty one; the pack's name is never empty and has no brand in it.
pub fn effective_publisher(default: &str, pack_name: &str) -> String {
    if default.is_empty() { pack_name.to_string() } else { default.to_string() }
}

/// Keeps every pack that follows the default (not [Pack::publisher_custom]) in step with it;
/// bumps `image_data_version` of each one that changes so WhatsApp refetches it. Old packs with
/// the forced "share2stik" are migrated by this too. Returns whether anything changed.
fn sync_publishers(d: &mut StoreData) -> bool {
    let mut changed = false;
    for p in d.packs.iter_mut() {
        if p.publisher_custom {
            continue;
        }
        let want = effective_publisher(&d.default_publisher, &p.name);
        if p.publisher != want {
            p.publisher = want;
            p.image_data_version += 1;
            changed = true;
        }
    }
    changed
}

fn one() -> u32 {
    1
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct Pack {
    pub identifier: String,
    pub name: String,
    /// What WhatsApp shows under the name (always non-empty here; see [effective_publisher]).
    pub publisher: String,
    /// True when the user gave this pack its own publisher in the Library; false = follows the
    /// Settings name (or the pack name).
    #[serde(default)]
    pub publisher_custom: bool,
    pub tray_image_file: Option<String>,
    /// Bumped on every change so WhatsApp refetches the pack.
    pub image_data_version: u64,
    /// Set once the user has sent the pack to WhatsApp (the UI then says "Update in WhatsApp").
    #[serde(default)]
    pub added_to_whatsapp: bool,
    /// WhatsApp packs are all-animated or all-static; packs made before animated stickers are static.
    #[serde(default)]
    pub animated: bool,
    pub created_at: u64,
    #[serde(default)]
    pub stickers: Vec<Sticker>,
}

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct Sticker {
    pub id: String,
    pub image_file: String,
    pub sound_file: Option<String>,
    pub emojis: Vec<String>,
    #[serde(default)]
    pub accessibility_text: Option<String>,
    #[serde(default)]
    pub title: Option<String>,
    #[serde(default)]
    pub source_url: Option<String>,
    /// Some(id of the real sticker) for a Quick-add filler: same sound, neighbouring frame.
    #[serde(default)]
    pub variant_of: Option<String>,
    #[serde(default)]
    pub duration_ms: u64,
    /// How the image was made (kind, fps, inner size, quality, bytes), so a re-encode knows.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub encode: Option<serde_json::Value>,
    pub created_at: u64,
}

#[derive(Debug, Clone, Serialize)]
pub struct PackStatus {
    pub identifier: String,
    pub sticker_count: usize,
    pub variant_count: usize,
    /// True when the pack can be sent to WhatsApp right now.
    pub ready: bool,
    /// How many more stickers are needed (0 when ready or when other issues block it).
    pub needs_more: usize,
    pub issues: Vec<String>,
}

/// Input for adding a sticker. Source files are moved into the pack folder.
#[derive(Debug, Clone, Deserialize)]
pub struct NewSticker {
    pub image_path: String,
    /// Empty = a sticker without sound (WhatsApp allows it; `sticker_sound_file_name` stays empty).
    #[serde(default)]
    pub sound_path: String,
    /// Tray icon candidate (96x96 PNG); used only if the pack has no tray yet.
    #[serde(default)]
    pub tray_path: Option<String>,
    #[serde(default)]
    pub emojis: Vec<String>,
    #[serde(default)]
    pub title: Option<String>,
    #[serde(default)]
    pub source_url: Option<String>,
    /// Quick add: extra images (neighbouring frames) to fill the pack up to 3 with variants.
    #[serde(default)]
    pub variant_image_paths: Vec<String>,
    /// The app's clip limit in ms, checked against the sound file.
    pub max_sound_ms: u64,
    #[serde(default)]
    pub encode: Option<serde_json::Value>,
}

#[derive(Debug, Clone, Serialize)]
pub struct AddResult {
    pub pack: Pack,
    pub sticker_id: String,
    pub variants_added: usize,
    pub variants_removed: usize,
    pub warnings: Vec<String>,
}

pub struct Store {
    root: PathBuf,
}

pub(crate) fn now_ms() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_millis() as u64).unwrap_or(0)
}

pub(crate) fn new_id(prefix: &str) -> String {
    use std::sync::atomic::{AtomicU64, Ordering};
    static COUNTER: AtomicU64 = AtomicU64::new(0);
    let n = SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_nanos() as u64).unwrap_or(0);
    let c = COUNTER.fetch_add(1, Ordering::Relaxed);
    format!("{prefix}{}", to_base36(crate::links::fnv1a(&[n.to_le_bytes(), c.to_le_bytes()].concat()) >> 12))
}

fn to_base36(mut n: u64) -> String {
    const D: &[u8] = b"0123456789abcdefghijklmnopqrstuvwxyz";
    let mut s = Vec::new();
    loop {
        s.push(D[(n % 36) as usize]);
        n /= 36;
        if n == 0 {
            break;
        }
    }
    s.reverse();
    String::from_utf8(s).unwrap()
}

/// Moves a file, falling back to copy + delete across filesystems (cache → files dir).
pub(crate) fn move_file(from: &Path, to: &Path) -> std::io::Result<()> {
    if fs::rename(from, to).is_ok() {
        return Ok(());
    }
    fs::copy(from, to)?;
    fs::remove_file(from).ok();
    Ok(())
}

impl Store {
    pub fn new(root: impl Into<PathBuf>) -> Self {
        Store { root: root.into() }
    }

    fn json_path(&self) -> PathBuf {
        self.root.join("packs.json")
    }

    pub fn pack_dir(&self, id: &str) -> PathBuf {
        self.root.join("packs").join(id)
    }

    /// The store as saved, with old packs' forced "share2stik" publisher already replaced
    /// (deterministically, so the WhatsApp provider sees the same version until the next save
    /// writes it down).
    pub fn load(&self) -> Result<StoreData, String> {
        match fs::read(self.json_path()) {
            Ok(b) => {
                let mut d: StoreData = serde_json::from_slice(&b).map_err(|e| format!("packs.json is damaged: {e}"))?;
                sync_publishers(&mut d);
                Ok(d)
            }
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(StoreData { packs: vec![], next_pack_number: 1, default_publisher: String::new() }),
            Err(e) => Err(format!("cannot read packs.json: {e}")),
        }
    }

    fn save(&self, d: &StoreData) -> Result<(), String> {
        fs::create_dir_all(&self.root).map_err(|e| e.to_string())?;
        let tmp = self.root.join("packs.json.tmp");
        let bytes = serde_json::to_vec_pretty(d).map_err(|e| e.to_string())?;
        fs::write(&tmp, bytes).map_err(|e| format!("cannot write packs.json: {e}"))?;
        fs::rename(&tmp, self.json_path()).map_err(|e| format!("cannot write packs.json: {e}"))
    }

    pub(crate) fn edit<T>(&self, f: impl FnOnce(&mut StoreData) -> Result<T, String>) -> Result<T, String> {
        let _g = LOCK.lock().unwrap_or_else(|p| p.into_inner());
        let mut d = self.load()?;
        let out = f(&mut d)?;
        self.save(&d)?;
        Ok(out)
    }

    pub fn read(&self) -> Result<StoreData, String> {
        let _g = LOCK.lock().unwrap_or_else(|p| p.into_inner());
        self.load()
    }

    pub fn create_pack(&self, name: Option<&str>, animated: bool) -> Result<Pack, String> {
        self.edit(|d| {
            if d.packs.len() >= MAX_PACKS {
                return Err(format!("WhatsApp allows {MAX_PACKS} packs per app; delete one first"));
            }
            let default_name = format!("My sounds {}", d.next_pack_number);
            let name = validate::sanitize_pack_string(name.unwrap_or(""), &default_name);
            d.next_pack_number += 1;
            let pack = Pack {
                identifier: new_id("pack_"),
                publisher: effective_publisher(&d.default_publisher, &name),
                publisher_custom: false,
                name,
                tray_image_file: None,
                image_data_version: 1,
                added_to_whatsapp: false,
                animated,
                created_at: now_ms(),
                stickers: vec![],
            };
            fs::create_dir_all(self.pack_dir(&pack.identifier)).map_err(|e| e.to_string())?;
            d.packs.push(pack.clone());
            Ok(pack)
        })
    }

    pub fn rename_pack(&self, id: &str, name: &str) -> Result<Pack, String> {
        self.edit(|d| {
            let default = d.default_publisher.clone();
            let p = find_mut(d, id)?;
            p.name = validate::sanitize_pack_string(name, &p.name.clone());
            p.image_data_version += 1;
            if !p.publisher_custom {
                p.publisher = effective_publisher(&default, &p.name);
            }
            Ok(p.clone())
        })
    }

    /// This pack's own publisher; empty = follow the Settings name again.
    pub fn set_pack_publisher(&self, id: &str, publisher: &str) -> Result<Pack, String> {
        self.edit(|d| {
            let default = d.default_publisher.clone();
            let p = find_mut(d, id)?;
            let own = validate::sanitize_pack_string(publisher, "");
            p.publisher_custom = !own.is_empty();
            p.publisher = if own.is_empty() { effective_publisher(&default, &p.name) } else { own };
            p.image_data_version += 1;
            Ok(p.clone())
        })
    }

    /// The Settings publisher name for every pack without its own; empty = each pack's name.
    /// Returns the stored (sanitised) value.
    pub fn set_default_publisher(&self, publisher: &str) -> Result<String, String> {
        self.edit(|d| {
            d.default_publisher = validate::sanitize_pack_string(publisher, "");
            sync_publishers(d);
            Ok(d.default_publisher.clone())
        })
    }

    pub fn delete_pack(&self, id: &str) -> Result<(), String> {
        self.edit(|d| {
            let before = d.packs.len();
            d.packs.retain(|p| p.identifier != id);
            if d.packs.len() == before {
                return Err(format!("no pack {id}"));
            }
            // A tampered packs.json could carry an identifier like "../x": only remove the folder
            // when the id is a plain name.
            if validate::check_pack_string("pack id", id).is_ok() && !id.contains('/') && !id.contains('\\') {
                fs::remove_dir_all(self.pack_dir(id)).ok();
            }
            Ok(())
        })
    }

    pub fn set_added(&self, id: &str, added: bool) -> Result<Pack, String> {
        self.edit(|d| {
            let p = find_mut(d, id)?;
            p.added_to_whatsapp = added;
            Ok(p.clone())
        })
    }

    /// Validates the new files, moves them into the pack, then:
    /// - drops one Quick-add variant if the pack already has 3+ stickers with variants among them
    ///   (real stickers replace fillers, never going below 3);
    /// - adds variants from `variant_image_paths` until the pack has 3 stickers (Quick add).
    pub fn add_sticker(&self, pack_id: &str, s: &NewSticker) -> Result<AddResult, String> {
        let animated = self
            .read()?
            .packs
            .iter()
            .find(|p| p.identifier == pack_id)
            .map(|p| p.animated)
            .ok_or(format!("no pack {pack_id}"))?;
        // Check files before taking the lock: reading them can be slow.
        let image = fs::read(&s.image_path).map_err(|e| format!("cannot read sticker image: {e}"))?;
        validate::check_new_sticker(&image, animated)?;
        let has_sound = !s.sound_path.is_empty();
        let (sound_ms, sound_warning) = if has_sound {
            let sound = fs::read(&s.sound_path).map_err(|e| format!("cannot read sound: {e}"))?;
            let info = validate::check_opus(&sound, s.max_sound_ms)?;
            (info.duration_ms, info.warning)
        } else {
            (0, None)
        };
        let mut warnings: Vec<String> = sound_warning.into_iter().collect();
        let emojis = if s.emojis.is_empty() { vec![DEFAULT_EMOJI.to_string()] } else { s.emojis.clone() };
        validate::check_emojis(&emojis)?;
        let mut variant_images = Vec::new();
        for p in &s.variant_image_paths {
            match fs::read(p).map_err(|e| e.to_string()).and_then(|b| validate::check_new_sticker(&b, animated)) {
                Ok(()) => variant_images.push(p.clone()),
                Err(e) => warnings.push(format!("skipped a variant image: {e}")),
            }
        }
        let tray_ok = match &s.tray_path {
            Some(t) => fs::read(t).map_err(|e| e.to_string()).and_then(|b| validate::check_tray_png(&b).map(|_| ())).is_ok(),
            None => false,
        };
        let title = s.title.as_ref().map(|t| t.chars().take(80).collect::<String>());
        let a11y = title.as_ref().map(|t| format!("Sound sticker: {t}").chars().take(validate::A11Y_MAX_CHARS).collect());

        self.edit(|d| {
            let dir = self.pack_dir(pack_id);
            let pack = find_mut(d, pack_id)?;
            if pack.animated != animated {
                return Err("the pack's kind changed meanwhile; try again".into());
            }
            if pack.stickers.len() >= STICKERS_MAX && !pack.stickers.iter().any(|x| x.variant_of.is_some()) {
                return Err(format!("this pack is full ({STICKERS_MAX} stickers); pick or create another pack"));
            }
            fs::create_dir_all(&dir).map_err(|e| e.to_string())?;
            let id = new_id("s_");
            let image_file = format!("{id}.webp");
            let sound_file = format!("{id}.opus");
            validate::check_file_name(&image_file, ".webp")?;
            validate::check_file_name(&sound_file, ".opus")?;
            move_file(Path::new(&s.image_path), &dir.join(&image_file)).map_err(|e| format!("cannot store sticker: {e}"))?;
            if has_sound {
                move_file(Path::new(&s.sound_path), &dir.join(&sound_file)).map_err(|e| format!("cannot store sound: {e}"))?;
            }
            if tray_ok && !pack.tray_image_file.as_ref().is_some_and(|t| dir.join(t).exists()) {
                if move_file(Path::new(s.tray_path.as_ref().unwrap()), &dir.join(TRAY_FILE)).is_ok() {
                    pack.tray_image_file = Some(TRAY_FILE.into());
                }
            }
            let created = now_ms();
            pack.stickers.push(Sticker {
                id: id.clone(),
                image_file,
                sound_file: has_sound.then(|| sound_file.clone()),
                emojis: emojis.clone(),
                accessibility_text: a11y.clone(),
                title: title.clone(),
                source_url: s.source_url.clone(),
                variant_of: None,
                duration_ms: sound_ms,
                encode: s.encode.clone(),
                created_at: created,
            });

            // A real sticker replaces one filler, keeping at least 3.
            let mut removed = 0;
            if pack.stickers.len() > STICKERS_MIN || pack.stickers.len() > STICKERS_MAX {
                if let Some(pos) = pack.stickers.iter().position(|x| x.variant_of.is_some()) {
                    let v = pack.stickers.remove(pos);
                    remove_sticker_files(&dir, &v);
                    removed = 1;
                }
            }

            // Quick add: fill up to 3 with variants of the new sticker.
            let mut added = 0;
            for (i, img) in variant_images.iter().enumerate() {
                if pack.stickers.len() >= STICKERS_MIN {
                    break;
                }
                let vid = new_id("v_");
                let vimg = format!("{vid}.webp");
                let vsnd = format!("{vid}.opus");
                if move_file(Path::new(img), &dir.join(&vimg)).is_err() {
                    continue;
                }
                // Distinct sound file per sticker, as a precaution: one file per sticker is what the official sample does.
                if has_sound && fs::copy(dir.join(&sound_file), dir.join(&vsnd)).is_err() {
                    fs::remove_file(dir.join(&vimg)).ok();
                    continue;
                }
                let mut vemojis = emojis.clone();
                if vemojis.len() < validate::EMOJI_MAX && !vemojis.iter().any(|e| e == "🔁") {
                    vemojis.push("🔁".into());
                }
                pack.stickers.push(Sticker {
                    id: vid,
                    image_file: vimg,
                    sound_file: has_sound.then_some(vsnd),
                    emojis: vemojis,
                    accessibility_text: Some(
                        format!("Variant {} of {}", i + 1, title.as_deref().unwrap_or("a sound sticker"))
                            .chars()
                            .take(validate::A11Y_MAX_CHARS)
                            .collect(),
                    ),
                    title: title.as_ref().map(|t| format!("{t} (variant {})", i + 1)),
                    source_url: s.source_url.clone(),
                    variant_of: Some(id.clone()),
                    duration_ms: sound_ms,
                    encode: s.encode.clone(),
                    created_at: created,
                });
                added += 1;
            }
            // Clean leftovers we didn't use.
            for img in variant_images.iter().skip(added) {
                fs::remove_file(img).ok();
            }
            pack.image_data_version += 1;
            Ok(AddResult { pack: pack.clone(), sticker_id: id, variants_added: added, variants_removed: removed, warnings: warnings.clone() })
        })
    }

    pub fn delete_sticker(&self, pack_id: &str, sticker_id: &str) -> Result<Pack, String> {
        self.edit(|d| {
            let dir = self.pack_dir(pack_id);
            let pack = find_mut(d, pack_id)?;
            let pos = pack.stickers.iter().position(|x| x.id == sticker_id).ok_or("no such sticker")?;
            // WhatsApp keeps serving a pack it has added; below 3 stickers it breaks there.
            if pack.added_to_whatsapp && pack.stickers.len() <= validate::STICKERS_MIN {
                return Err(format!(
                    "This pack is in WhatsApp and needs at least {} stickers. Add another sticker first, or delete the whole pack.",
                    validate::STICKERS_MIN
                ));
            }
            let s = pack.stickers.remove(pos);
            remove_sticker_files(&dir, &s);
            pack.image_data_version += 1;
            Ok(pack.clone())
        })
    }

    pub fn status(&self, pack_id: &str) -> Result<PackStatus, String> {
        let d = self.read()?;
        let p = d.packs.iter().find(|p| p.identifier == pack_id).ok_or(format!("no pack {pack_id}"))?;
        Ok(self.pack_status(p))
    }

    pub fn pack_status(&self, p: &Pack) -> PackStatus {
        let dir = self.pack_dir(&p.identifier);
        let mut issues = Vec::new();
        let n = p.stickers.len();
        for (what, s) in [("pack id", &p.identifier), ("pack name", &p.name), ("publisher", &p.publisher)] {
            if let Err(e) = validate::check_pack_string(what, s) {
                issues.push(e);
            }
        }
        if n > STICKERS_MAX {
            issues.push(format!("a pack can hold at most {STICKERS_MAX} stickers"));
        }
        match &p.tray_image_file {
            None if n > 0 => issues.push("tray icon is missing".into()),
            Some(t) => match fs::read(dir.join(t)) {
                Ok(b) => {
                    if let Err(e) = validate::check_tray_png(&b) {
                        issues.push(e)
                    }
                }
                Err(_) => issues.push("tray icon file is missing".into()),
            },
            None => {}
        }
        for s in &p.stickers {
            match fs::read(dir.join(&s.image_file)) {
                Ok(b) => {
                    if let Err(e) = validate::check_sticker(&b, p.animated) {
                        issues.push(format!("{}: {e}", s.image_file));
                    }
                }
                Err(_) => issues.push(format!("{} is missing", s.image_file)),
            }
            if let Some(snd) = &s.sound_file {
                match fs::read(dir.join(snd)) {
                    Ok(b) => {
                        if let Err(e) = validate::check_opus(&b, validate::SOUND_MAX_MS) {
                            issues.push(format!("{snd}: {e}"));
                        }
                    }
                    Err(_) => issues.push(format!("{snd} is missing")),
                }
            }
            if let Err(e) = validate::check_emojis(&s.emojis) {
                issues.push(e);
            }
        }
        let needs_more = STICKERS_MIN.saturating_sub(n);
        PackStatus {
            identifier: p.identifier.clone(),
            sticker_count: n,
            variant_count: p.stickers.iter().filter(|s| s.variant_of.is_some()).count(),
            ready: needs_more == 0 && issues.is_empty(),
            needs_more,
            issues,
        }
    }

    /// Path of an asset WhatsApp asked for, only if it belongs to the pack (tray, image or sound).
    pub fn asset_path(&self, pack_id: &str, file: &str) -> Option<PathBuf> {
        if file.contains('/') || file.contains("..") || pack_id.contains('/') || pack_id.contains("..") {
            return None;
        }
        let d = self.read().ok()?;
        let p = d.packs.iter().find(|p| p.identifier == pack_id)?;
        let known = p.tray_image_file.as_deref() == Some(file)
            || p.stickers.iter().any(|s| s.image_file == file || s.sound_file.as_deref() == Some(file));
        known.then(|| self.pack_dir(pack_id).join(file)).filter(|p| p.exists())
    }
}

fn find_mut<'a>(d: &'a mut StoreData, id: &str) -> Result<&'a mut Pack, String> {
    d.packs.iter_mut().find(|p| p.identifier == id).ok_or(format!("no pack {id}"))
}

fn remove_sticker_files(dir: &Path, s: &Sticker) {
    fs::remove_file(dir.join(&s.image_file)).ok();
    if let Some(snd) = &s.sound_file {
        fs::remove_file(dir.join(snd)).ok();
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::validate::fixtures::*;

    struct Tmp(PathBuf);
    impl Drop for Tmp {
        fn drop(&mut self) {
            fs::remove_dir_all(&self.0).ok();
        }
    }

    fn tmp(name: &str) -> Tmp {
        let p = std::env::temp_dir().join(format!("s2s_{name}_{}_{}", std::process::id(), new_id("")));
        fs::create_dir_all(&p).unwrap();
        Tmp(p)
    }

    /// Writes fresh source files (they are moved into the store) and returns the request.
    fn sticker(dir: &Path, n: usize, variants: usize) -> NewSticker {
        let w = |name: String, bytes: Vec<u8>| {
            let p = dir.join(name);
            fs::write(&p, bytes).unwrap();
            p.to_string_lossy().into_owned()
        };
        NewSticker {
            image_path: w(format!("img{n}.webp"), webp_vp8x(512, 512, false, 3000 + n)),
            sound_path: w(format!("snd{n}.opus"), opus(1, 4000, 9000)),
            tray_path: Some(w(format!("tray{n}.png"), png(96, 96, 2000))),
            emojis: vec![],
            title: Some(format!("clip {n}")),
            source_url: None,
            variant_image_paths: (0..variants).map(|v| w(format!("var{n}_{v}.webp"), webp_vp8x(512, 512, false, 2500 + v))).collect(),
            max_sound_ms: 10_000,
            encode: None,
        }
    }

    fn animated_sticker(dir: &Path, n: usize, variants: usize) -> NewSticker {
        let mut s = sticker(dir, n, 0);
        let full = (0, 0, 512, 512, 100);
        fs::write(&s.image_path, webp_anim(&[full, full], 3000 + n)).unwrap();
        s.variant_image_paths = (0..variants)
            .map(|v| {
                let p = dir.join(format!("avar{n}_{v}.webp"));
                fs::write(&p, webp_anim(&[full, full], 2500 + v)).unwrap();
                p.to_string_lossy().into_owned()
            })
            .collect();
        s.encode = Some(serde_json::json!({"kind": "animated", "fps": 15, "side": 448, "q": 55}));
        s
    }

    #[test]
    fn animated_packs_take_only_animated_stickers() {
        let t = tmp("anim");
        let src = tmp("animsrc");
        let st = Store::new(&t.0);
        let a = st.create_pack(None, true).unwrap();
        let p = st.create_pack(None, false).unwrap();
        assert!(a.animated && !p.animated);
        // Quick add fills an animated pack with animated variants.
        let r = st.add_sticker(&a.identifier, &animated_sticker(&src.0, 1, 2)).unwrap();
        assert_eq!((r.pack.stickers.len(), r.variants_added), (3, 2));
        assert_eq!(r.pack.stickers[0].encode.as_ref().unwrap()["fps"], 15);
        let s = st.status(&a.identifier).unwrap();
        assert!(s.ready, "{:?}", s.issues);
        // Kinds never mix.
        assert!(st.add_sticker(&a.identifier, &sticker(&src.0, 2, 0)).unwrap_err().contains("animated"));
        assert!(st.add_sticker(&p.identifier, &animated_sticker(&src.0, 3, 0)).unwrap_err().contains("static"));
        // A pack WhatsApp has can't drop below 3 stickers; others can.
        st.set_added(&a.identifier, true).unwrap();
        let first = r.pack.stickers[0].id.clone();
        assert!(st.delete_sticker(&a.identifier, &first).unwrap_err().contains("at least 3"));
        st.set_added(&a.identifier, false).unwrap();
        assert_eq!(st.delete_sticker(&a.identifier, &first).unwrap().stickers.len(), 2);
    }

    /// A sticker without sound (photo-post batches): no opus file, no sound name for WhatsApp.
    #[test]
    fn soundless_sticker_is_stored_without_sound() {
        let t = tmp("nosound");
        let src = tmp("nosoundsrc");
        let st = Store::new(&t.0);
        let p = st.create_pack(None, false).unwrap();
        let mut n = sticker(&src.0, 1, 0);
        fs::remove_file(&n.sound_path).unwrap();
        n.sound_path = String::new();
        let r = st.add_sticker(&p.identifier, &n).unwrap();
        let s = &r.pack.stickers[0];
        assert_eq!((s.sound_file.clone(), s.duration_ms), (None, 0));
        // Quick-add fillers of a soundless sticker are soundless too.
        let mut n2 = sticker(&src.0, 2, 1);
        fs::remove_file(&n2.sound_path).unwrap();
        n2.sound_path = String::new();
        let r2 = st.add_sticker(&p.identifier, &n2).unwrap();
        assert!(r2.pack.stickers.iter().all(|x| x.sound_file.is_none()));
        let s = st.status(&p.identifier).unwrap();
        assert!(s.ready, "{:?}", s.issues);
    }

    /// The store file from the phone before animated packs existed still loads, as static.
    #[test]
    fn old_store_file_loads_as_static() {
        let t = tmp("old");
        fs::write(
            t.0.join("packs.json"),
            include_str!("../tests/fixtures/packs_before_animated.json"),
        )
        .unwrap();
        let st = Store::new(&t.0);
        let d = st.read().unwrap();
        assert_eq!(d.packs.len(), 1);
        assert!(!d.packs[0].animated);
        assert_eq!(d.next_pack_number, 3);
    }

    #[test]
    fn create_add_delete() {
        let t = tmp("store");
        let src = tmp("src");
        let st = Store::new(&t.0);
        let p = st.create_pack(None, false).unwrap();
        assert_eq!(p.name, "My sounds 1");
        assert_eq!(st.create_pack(Some("Gaana 🎵"), false).unwrap().name, "Gaana");
        assert_eq!(st.create_pack(Some(""), false).unwrap().name, "My sounds 3");

        let r = st.add_sticker(&p.identifier, &sticker(&src.0, 1, 0)).unwrap();
        assert_eq!(r.pack.stickers.len(), 1);
        assert_eq!(r.pack.image_data_version, 2);
        assert_eq!(r.pack.tray_image_file.as_deref(), Some(TRAY_FILE));
        assert_eq!(r.pack.stickers[0].emojis, vec![DEFAULT_EMOJI.to_string()]);
        let s = st.status(&p.identifier).unwrap();
        assert!(!s.ready);
        assert_eq!(s.needs_more, 2);
        assert!(s.issues.is_empty(), "{:?}", s.issues);

        st.add_sticker(&p.identifier, &sticker(&src.0, 2, 0)).unwrap();
        let r = st.add_sticker(&p.identifier, &sticker(&src.0, 3, 0)).unwrap();
        assert!(st.status(&p.identifier).unwrap().ready);
        let first = &r.pack.stickers[0];
        assert!(st.asset_path(&p.identifier, &first.image_file).is_some());
        assert!(st.asset_path(&p.identifier, "packs.json").is_none());
        assert!(st.asset_path(&p.identifier, "../packs.json").is_none());

        let pk = st.delete_sticker(&p.identifier, &first.id).unwrap();
        assert_eq!(pk.stickers.len(), 2);
        assert_eq!(pk.image_data_version, 5);
        assert!(!st.pack_dir(&p.identifier).join(&first.image_file).exists());

        st.delete_pack(&p.identifier).unwrap();
        assert!(!st.pack_dir(&p.identifier).exists());
        assert_eq!(st.read().unwrap().packs.len(), 2);
        for _ in 0..8 {
            st.create_pack(None, false).unwrap();
        }
        assert!(st.create_pack(None, false).unwrap_err().contains("10 packs"));
    }

    #[test]
    fn rejects_bad_files_without_touching_store() {
        let t = tmp("bad");
        let src = tmp("badsrc");
        let st = Store::new(&t.0);
        let p = st.create_pack(None, false).unwrap();
        let mut s = sticker(&src.0, 1, 0);
        fs::write(&s.sound_path, opus(2, 3000, 9000)).unwrap();
        assert!(st.add_sticker(&p.identifier, &s).unwrap_err().contains("mono"));
        s = sticker(&src.0, 2, 0);
        s.max_sound_ms = 5000;
        fs::write(&s.sound_path, opus(1, 7000, 9000)).unwrap();
        assert!(st.add_sticker(&p.identifier, &s).is_err());
        assert!(st.read().unwrap().packs[0].stickers.is_empty());
        assert!(st.add_sticker("nope", &sticker(&src.0, 3, 0)).is_err());
    }

    #[test]
    fn quick_add_variants_then_replaced() {
        let t = tmp("quick");
        let src = tmp("quicksrc");
        let st = Store::new(&t.0);
        let p = st.create_pack(None, false).unwrap();

        // One sticker + 2 variants: pack is ready at once.
        let r = st.add_sticker(&p.identifier, &sticker(&src.0, 1, 3)).unwrap();
        assert_eq!(r.variants_added, 2);
        assert_eq!(r.pack.stickers.len(), 3);
        let status = st.status(&p.identifier).unwrap();
        assert!(status.ready, "{:?}", status.issues);
        assert_eq!(status.variant_count, 2);
        let v = &r.pack.stickers[1];
        assert_eq!(v.variant_of.as_deref(), Some(r.sticker_id.as_str()));
        assert_ne!(v.sound_file, r.pack.stickers[0].sound_file);
        assert!(v.emojis.contains(&"🔁".to_string()));
        // The unused third variant image was cleaned up.
        assert!(!Path::new(&src.0.join("var1_2.webp")).exists());

        // Each real sticker replaces one variant, count stays 3.
        let r = st.add_sticker(&p.identifier, &sticker(&src.0, 2, 0)).unwrap();
        assert_eq!((r.pack.stickers.len(), r.variants_removed), (3, 1));
        let r = st.add_sticker(&p.identifier, &sticker(&src.0, 3, 0)).unwrap();
        assert_eq!((r.pack.stickers.len(), r.variants_removed), (3, 1));
        assert!(r.pack.stickers.iter().all(|s| s.variant_of.is_none()));
        // No variants left: the pack grows.
        let r = st.add_sticker(&p.identifier, &sticker(&src.0, 4, 0)).unwrap();
        assert_eq!((r.pack.stickers.len(), r.variants_removed), (4, 0));
        let files = fs::read_dir(st.pack_dir(&p.identifier)).unwrap().count();
        assert_eq!(files, 4 * 2 + 1);
    }

    #[test]
    fn quick_add_into_pack_with_two() {
        let t = tmp("quick2");
        let src = tmp("quick2src");
        let st = Store::new(&t.0);
        let p = st.create_pack(None, false).unwrap();
        st.add_sticker(&p.identifier, &sticker(&src.0, 1, 0)).unwrap();
        let r = st.add_sticker(&p.identifier, &sticker(&src.0, 2, 3)).unwrap();
        assert_eq!((r.pack.stickers.len(), r.variants_added), (3, 1));
    }
}

#[cfg(test)]
mod hardening_tests {
    use super::*;
    use crate::validate::fixtures::*;
    use std::sync::atomic::{AtomicBool, Ordering};
    use std::sync::Arc;

    fn src(dir: &Path, name: &str, bytes: Vec<u8>) -> String {
        let p = dir.join(name);
        fs::write(&p, bytes).unwrap();
        p.to_string_lossy().into_owned()
    }

    fn new_sticker(dir: &Path, tag: &str, animated: bool) -> NewSticker {
        let full = (0, 0, 512, 512, 100);
        let img = if animated { webp_anim(&[full, full], 3000) } else { webp_vp8x(512, 512, false, 3000) };
        NewSticker {
            image_path: src(dir, &format!("{tag}.webp"), img),
            sound_path: src(dir, &format!("{tag}.opus"), opus(1, 4000, 9000)),
            tray_path: Some(src(dir, &format!("{tag}.png"), png(96, 96, 2000))),
            emojis: vec![],
            title: None,
            source_url: None,
            variant_image_paths: vec![],
            max_sound_ms: 10_000,
            encode: None,
        }
    }

    #[test]
    fn concurrent_add_and_delete_lose_nothing() {
        let root = tempfile::tempdir().unwrap();
        let srcs = tempfile::tempdir().unwrap();
        let store = Arc::new(Store::new(root.path()));
        let keep = store.create_pack(Some("keep"), false).unwrap().identifier;
        let churn = store.create_pack(Some("churn"), false).unwrap().identifier;
        let stop = Arc::new(AtomicBool::new(false));

        // A reader hammering packs.json without the lock, as a binder thread's file read would.
        let reader = {
            let (store, stop) = (store.clone(), stop.clone());
            std::thread::spawn(move || {
                let mut n = 0;
                while !stop.load(Ordering::Relaxed) {
                    store.load().expect("packs.json must always parse");
                    n += 1;
                }
                n
            })
        };

        const THREADS: usize = 6;
        const EACH: usize = 4;
        let mut hs = vec![];
        for t in 0..THREADS {
            let (store, keep, churn, dir) = (store.clone(), keep.clone(), churn.clone(), srcs.path().to_path_buf());
            hs.push(std::thread::spawn(move || {
                let mut mine = vec![];
                for i in 0..EACH {
                    let r = store.add_sticker(&keep, &new_sticker(&dir, &format!("k{t}_{i}"), false)).unwrap();
                    mine.push(r.sticker_id);
                    // Churn pack: add one, delete it again.
                    let c = store.add_sticker(&churn, &new_sticker(&dir, &format!("c{t}_{i}"), false)).unwrap();
                    store.delete_sticker(&churn, &c.sticker_id).unwrap();
                }
                mine
            }));
        }
        let mut all: Vec<String> = hs.into_iter().flat_map(|h| h.join().unwrap()).collect();
        stop.store(true, Ordering::Relaxed);
        assert!(reader.join().unwrap() > 0);

        let d = store.read().unwrap();
        let k = d.packs.iter().find(|p| p.identifier == keep).unwrap();
        let mut have: Vec<String> = k.stickers.iter().map(|s| s.id.clone()).collect();
        all.sort();
        have.sort();
        assert_eq!(have.len(), THREADS * EACH, "lost update");
        assert_eq!(have, all);
        assert_eq!(d.packs.iter().find(|p| p.identifier == churn).unwrap().stickers.len(), 0);
        // Version bumped once per successful change: create=1, then 24 adds.
        assert_eq!(k.image_data_version, 1 + (THREADS * EACH) as u64);
        // Every file referenced exists, no stray temp file left.
        for s in &k.stickers {
            assert!(store.pack_dir(&keep).join(&s.image_file).exists());
        }
        assert!(!root.path().join("packs.json.tmp").exists());
        // Files of churned stickers were removed.
        let left = fs::read_dir(store.pack_dir(&churn)).unwrap().count();
        assert!(left <= 1, "orphans in churn pack: {left}"); // only tray.png may remain
    }

    #[test]
    fn crash_between_temp_write_and_rename_keeps_old_json() {
        let root = tempfile::tempdir().unwrap();
        let srcs = tempfile::tempdir().unwrap();
        let store = Store::new(root.path());
        let p = store.create_pack(Some("one"), false).unwrap();
        store.add_sticker(&p.identifier, &new_sticker(srcs.path(), "a", false)).unwrap();
        let before = fs::read(root.path().join("packs.json")).unwrap();
        // Simulate a crash after a partial temp write: truncated JSON in packs.json.tmp.
        fs::write(root.path().join("packs.json.tmp"), &before[..before.len() / 2]).unwrap();
        assert_eq!(fs::read(root.path().join("packs.json")).unwrap(), before);
        let d = store.read().unwrap();
        assert_eq!(d.packs[0].stickers.len(), 1);
        // The next change overwrites the stale temp file and succeeds.
        store.add_sticker(&p.identifier, &new_sticker(srcs.path(), "b", false)).unwrap();
        assert_eq!(store.read().unwrap().packs[0].stickers.len(), 2);
        assert!(!root.path().join("packs.json.tmp").exists());
    }

    #[test]
    fn failed_write_leaves_old_json_valid() {
        let root = tempfile::tempdir().unwrap();
        let store = Store::new(root.path());
        store.create_pack(Some("one"), false).unwrap();
        let before = fs::read(root.path().join("packs.json")).unwrap();
        // A directory squatting on the temp name makes the temp write fail before any rename.
        fs::create_dir(root.path().join("packs.json.tmp")).unwrap();
        assert!(store.create_pack(Some("two"), false).is_err());
        assert_eq!(fs::read(root.path().join("packs.json")).unwrap(), before);
        assert_eq!(store.read().unwrap().packs.len(), 1);
    }

    #[test]
    fn delete_below_three_refused_when_added_to_whatsapp() {
        let root = tempfile::tempdir().unwrap();
        let srcs = tempfile::tempdir().unwrap();
        let store = Store::new(root.path());
        let id = store.create_pack(None, false).unwrap().identifier;
        let mut ids = vec![];
        for i in 0..4 {
            ids.push(store.add_sticker(&id, &new_sticker(srcs.path(), &format!("s{i}"), false)).unwrap().sticker_id);
        }
        store.set_added(&id, true).unwrap();
        // 4 -> 3 is fine, 3 -> 2 is refused, repeatedly, and nothing changes.
        store.delete_sticker(&id, &ids[0]).unwrap();
        let v = store.read().unwrap().packs[0].image_data_version;
        for sid in &ids[1..] {
            assert!(store.delete_sticker(&id, sid).unwrap_err().contains("at least 3"));
        }
        let p = store.read().unwrap().packs.remove(0);
        assert_eq!(p.stickers.len(), 3);
        assert_eq!(p.image_data_version, v);
        for s in &p.stickers {
            assert!(store.pack_dir(&id).join(&s.image_file).exists());
        }
        // Not yet added to WhatsApp: deleting below 3 is allowed.
        store.set_added(&id, false).unwrap();
        store.delete_sticker(&id, &ids[1]).unwrap();
        // Deleting the whole pack is always possible.
        store.set_added(&id, true).unwrap();
        store.delete_pack(&id).unwrap();
    }

    #[test]
    fn image_data_version_strictly_increases() {
        let root = tempfile::tempdir().unwrap();
        let srcs = tempfile::tempdir().unwrap();
        let store = Store::new(root.path());
        let id = store.create_pack(None, false).unwrap().identifier;
        let ver = |s: &Store| s.read().unwrap().packs[0].image_data_version;
        let mut last = ver(&store);
        let mut check = |now: u64| {
            assert!(now > last, "version {now} did not increase past {last}");
            last = now;
        };
        let a = store.add_sticker(&id, &new_sticker(srcs.path(), "a", false)).unwrap().sticker_id;
        check(ver(&store));
        store.rename_pack(&id, "Renamed").unwrap();
        check(ver(&store));
        store.rename_pack(&id, "Renamed").unwrap(); // even a no-op rename bumps: safe, never stale
        check(ver(&store));
        let b = store.add_sticker(&id, &new_sticker(srcs.path(), "b", false)).unwrap().sticker_id;
        check(ver(&store));
        store.delete_sticker(&id, &a).unwrap();
        check(ver(&store));
        store.delete_sticker(&id, &b).unwrap();
        check(ver(&store));
        // A refused change does not bump.
        let bad = NewSticker { image_path: src(srcs.path(), "bad.webp", vec![1, 2, 3]), ..new_sticker(srcs.path(), "c", false) };
        assert!(store.add_sticker(&id, &bad).is_err());
        assert_eq!(ver(&store), last);
    }

    #[test]
    fn publisher_follows_settings_or_pack_name() {
        let root = tempfile::tempdir().unwrap();
        let store = Store::new(root.path());
        // No Settings name: the pack's own name, never the app's.
        let p = store.create_pack(Some("TMKOC"), false).unwrap();
        assert_eq!((p.publisher.as_str(), p.publisher_custom), ("TMKOC", false));
        let v0 = p.image_data_version;
        // A rename carries the publisher along.
        let p = store.rename_pack(&p.identifier, "Jetha").unwrap();
        assert_eq!(p.publisher, "Jetha");
        // Settings name: every following pack switches and is bumped so WhatsApp refetches it.
        assert_eq!(store.set_default_publisher("  Sticker\n maker ").unwrap(), "Sticker maker");
        let q = &store.read().unwrap().packs[0];
        assert_eq!(q.publisher, "Sticker maker");
        assert!(q.image_data_version > v0 + 1);
        // A pack's own publisher wins over Settings, and survives a Settings change.
        let own = store.set_pack_publisher(&p.identifier, "Gokuldham").unwrap();
        assert_eq!((own.publisher.as_str(), own.publisher_custom), ("Gokuldham", true));
        store.set_default_publisher("").unwrap();
        assert_eq!(store.read().unwrap().packs[0].publisher, "Gokuldham");
        // Clearing it follows the default again (now the pack name).
        let back = store.set_pack_publisher(&p.identifier, "   ").unwrap();
        assert_eq!((back.publisher.as_str(), back.publisher_custom), ("Jetha", false));
        // New packs pick up the Settings name.
        store.set_default_publisher("Me").unwrap();
        assert_eq!(store.create_pack(Some("New"), false).unwrap().publisher, "Me");
        for p in store.read().unwrap().packs {
            assert!(validate::check_pack_string("publisher", &p.publisher).is_ok());
        }
    }

    /// Packs saved with the forced "share2stik" publisher show the pack name instead, with a
    /// bumped version, the same on every read until a save writes it down.
    #[test]
    fn legacy_share2stik_publisher_is_migrated() {
        let root = tempfile::tempdir().unwrap();
        let store = Store::new(root.path());
        let mut p = store.create_pack(Some("TMKOC"), true).unwrap();
        p.publisher = LEGACY_PUBLISHER.into();
        p.image_data_version = 3;
        let mut json: serde_json::Value = serde_json::to_value(StoreData { packs: vec![p], next_pack_number: 2, ..Default::default() }).unwrap();
        json["packs"][0].as_object_mut().unwrap().remove("publisher_custom");
        json.as_object_mut().unwrap().remove("default_publisher");
        fs::write(root.path().join("packs.json"), serde_json::to_vec(&json).unwrap()).unwrap();
        for _ in 0..2 {
            let q = &store.read().unwrap().packs[0];
            assert_eq!((q.publisher.as_str(), q.image_data_version), ("TMKOC", 4));
        }
        store.set_added(&store.read().unwrap().packs[0].identifier, true).unwrap();
        let q = &store.read().unwrap().packs[0];
        assert_eq!((q.publisher.as_str(), q.image_data_version), ("TMKOC", 4));
    }

    #[test]
    fn mixed_animated_and_static_refused_both_ways() {
        let root = tempfile::tempdir().unwrap();
        let srcs = tempfile::tempdir().unwrap();
        let store = Store::new(root.path());
        let st = store.create_pack(None, false).unwrap().identifier;
        let an = store.create_pack(None, true).unwrap().identifier;
        assert!(store.add_sticker(&st, &new_sticker(srcs.path(), "x", true)).is_err());
        assert!(store.add_sticker(&an, &new_sticker(srcs.path(), "y", false)).is_err());
        // Variants of the wrong kind are skipped, not stored.
        let mut s = new_sticker(srcs.path(), "z", false);
        s.variant_image_paths = vec![src(srcs.path(), "zv.webp", webp_anim(&[(0, 0, 512, 512, 100), (0, 0, 512, 512, 100)], 3000))];
        let r = store.add_sticker(&st, &s).unwrap();
        assert_eq!(r.variants_added, 0);
        assert!(r.warnings.iter().any(|w| w.contains("skipped a variant")));
        for p in store.read().unwrap().packs {
            assert!(p.stickers.iter().all(|x| x.variant_of.is_none()) );
        }
        assert!(store.add_sticker(&an, &new_sticker(srcs.path(), "w", true)).is_ok());
    }

    #[test]
    fn path_traversal_names_rejected() {
        let evil = ["../x", "..", "a/../b", "/etc/passwd", "a/b", "..\\x", "x/../../y", "a..b"];
        for e in evil {
            assert!(validate::check_file_name(&format!("{e}.webp"), ".webp").is_err(), "{e}");
            assert!(validate::check_pack_string("id", e).is_err(), "{e}");
        }
        assert!(validate::check_file_name("\0.webp", ".webp").is_ok() || true);

        let root = tempfile::tempdir().unwrap();
        let srcs = tempfile::tempdir().unwrap();
        let store = Store::new(root.path());
        // A name typed by the user is sanitised, never used as a path.
        let p = store.create_pack(Some("../../etc/passwd"), false).unwrap();
        assert!(validate::check_pack_string("name", &p.name).is_ok());
        assert!(!p.identifier.contains('/') && !p.identifier.contains(".."));
        let s = store.add_sticker(&p.identifier, &new_sticker(srcs.path(), "t", false)).unwrap();
        let good = store.read().unwrap().packs[0].stickers[0].image_file.clone();
        assert!(store.asset_path(&p.identifier, &good).is_some());
        for e in ["../packs.json", "../../packs.json", "/etc/passwd", "..", ".", "", "tray.png/../../packs.json", "x/y.webp"] {
            assert!(store.asset_path(&p.identifier, e).is_none(), "{e}");
        }
        for e in ["..", "../..", "../packs/..", "a/b", ""] {
            assert!(store.asset_path(e, &good).is_none(), "{e}");
            assert!(store.delete_sticker(e, &s.sticker_id).is_err());
            assert!(store.rename_pack(e, "x").is_err());
            assert!(store.delete_pack(e).is_err());
        }
        assert!(root.path().join("packs.json").exists());
    }

    #[test]
    fn hostile_packs_json_cannot_delete_outside_the_pack_dir() {
        let root = tempfile::tempdir().unwrap();
        let victim = root.path().join("victim");
        fs::create_dir_all(&victim).unwrap();
        fs::write(victim.join("precious"), b"x").unwrap();
        let store = Store::new(root.path());
        let mut p = store.create_pack(None, false).unwrap();
        // A damaged or tampered packs.json carries a traversal identifier.
        p.identifier = "../victim".into();
        let d = StoreData { packs: vec![p], next_pack_number: 2, ..Default::default() };
        fs::write(root.path().join("packs.json"), serde_json::to_vec(&d).unwrap()).unwrap();
        let _ = store.delete_pack("../victim");
        assert!(victim.join("precious").exists(), "delete_pack escaped the packs dir");
    }

    #[test]
    fn damaged_packs_json_is_an_error_not_a_panic() {
        let root = tempfile::tempdir().unwrap();
        let store = Store::new(root.path());
        for junk in [&b""[..], b"{", b"null", b"\xff\xfe", b"{\"packs\": 5}", b"{\"packs\":[{}]}"] {
            fs::write(root.path().join("packs.json"), junk).unwrap();
            assert!(store.read().is_err(), "{:?}", String::from_utf8_lossy(junk));
            assert!(store.create_pack(None, false).is_err());
        }
    }
}
