//! Editing stickers that already exist: edit projects, replace in place, move, emoji.
//!
//! An *edit project* is what the editor needs to reopen a sticker: the settings (JSON the app
//! writes and reads, opaque here) on the sticker itself in packs.json, plus a *source* folder
//! `sources/<source id>/` with the trimmed video, or the photo and its sound.
//!
//! Stickers saved together (fillers, cut-out + normal version, a carousel batch) point at one
//! source. Nothing counts references: after every change, source folders no sticker names any
//! more are deleted ([`Store::collect_sources`]), so a count can never be wrong. A source is
//! never changed once stored, because other stickers' settings are relative to it.

use crate::store::{find_mut, move_file, new_id, now_ms, NewSticker, AddResult, Pack, Sticker, Store, StoreData, DEFAULT_EMOJI, TRAY_FILE};
use crate::validate::{self, STICKERS_MAX, STICKERS_MIN};
use serde::{Deserialize, Deserializer, Serialize};
use serde_json::Value;
use std::collections::{HashMap, HashSet};
use std::fs;
use std::path::{Path, PathBuf};

pub(crate) const SOURCE_PREFIX: &str = "src_";

#[derive(Debug, Clone, Serialize, Deserialize, PartialEq)]
pub struct ProjectRef {
    /// Folder name under `sources/`.
    pub source: String,
    #[serde(default)]
    pub settings: Value,
}

/// A new sticker's project: either a folder to move into the store, or a source already there.
#[derive(Debug, Clone, Deserialize)]
pub struct NewProject {
    #[serde(default)]
    pub source_dir: Option<String>,
    #[serde(default)]
    pub source_id: Option<String>,
    #[serde(default)]
    pub settings: Value,
}

/// One pack's new content; see [`Store::arrange`].
#[derive(Debug, Clone, Deserialize)]
pub struct Arranged {
    pub pack: String,
    /// Its real stickers' ids in their new order.
    pub stickers: Vec<String>,
    /// Icon made from its new first sticker (96x96 PNG), when that changed.
    #[serde(default)]
    pub tray_path: Option<String>,
}

#[derive(Debug, Clone, Serialize, PartialEq)]
pub struct ProjectsUsage {
    pub bytes: u64,
    pub sources: usize,
    pub stickers: usize,
}

/// A project that doesn't parse (or names something that isn't a source) is dropped: the sticker
/// is then not editable, but the packs still load.
pub(crate) fn lenient_project<'de, D: Deserializer<'de>>(d: D) -> Result<Option<ProjectRef>, D::Error> {
    let v = Option::<Value>::deserialize(d)?;
    Ok(v.and_then(|v| serde_json::from_value::<ProjectRef>(v).ok()).filter(|p| valid_source_id(&p.source)))
}

/// `src_` + lowercase letters and digits: safe as a folder name.
pub fn valid_source_id(id: &str) -> bool {
    id.strip_prefix(SOURCE_PREFIX)
        .is_some_and(|r| (1..=32).contains(&r.len()) && r.bytes().all(|b| b.is_ascii_lowercase() || b.is_ascii_digit()))
}

/// How many more real stickers a pack takes: fillers give way, real ones don't.
pub fn room(p: &Pack) -> usize {
    STICKERS_MAX.saturating_sub(p.stickers.iter().filter(|s| s.variant_of.is_none()).count())
}

/// Files a change brought in or retired; see [`Store::transact`].
#[derive(Default)]
pub(crate) struct Txn {
    created: Vec<PathBuf>,
    retired: Vec<PathBuf>,
}

impl Txn {
    /// Moves [from] into the store as [to]; undone if the change fails.
    fn bring(&mut self, from: &Path, to: PathBuf) -> std::io::Result<()> {
        self.created.push(to.clone());
        move_file(from, &to)
    }

    fn copy(&mut self, from: &Path, to: PathBuf) -> std::io::Result<()> {
        self.created.push(to.clone());
        fs::copy(from, &to).map(|_| ())
    }

    pub(crate) fn retire(&mut self, dir: &Path, s: &Sticker) {
        for f in std::iter::once(&s.image_file).chain(s.sound_file.as_ref()) {
            self.retire_file(dir, f);
        }
    }

    /// Only plain names: a tampered packs.json must not delete anything outside the pack folder.
    fn retire_file(&mut self, dir: &Path, name: &str) {
        if !name.is_empty() && !name.contains(['/', '\\']) && !name.contains("..") {
            self.retired.push(dir.join(name));
        }
    }

    pub(crate) fn commit(self) {
        for f in self.retired {
            fs::remove_file(f).ok();
        }
    }

    pub(crate) fn rollback(self) {
        for f in self.created {
            if f.is_dir() {
                fs::remove_dir_all(f).ok();
            } else {
                fs::remove_file(f).ok();
            }
        }
    }
}

/// A [`NewSticker`] whose files passed WhatsApp's checks.
pub(crate) struct Checked {
    animated: bool,
    has_sound: bool,
    sound_ms: u64,
    emojis: Vec<String>,
    title: Option<String>,
    variant_images: Vec<String>,
    tray_ok: bool,
    pub(crate) warnings: Vec<String>,
}

pub(crate) struct Inserted {
    pub id: String,
    pub added: usize,
    pub removed: usize,
}

/// Files of one stored sticker.
struct Files {
    image: String,
    sound: Option<String>,
}

fn a11y(title: &Option<String>, has_sound: bool) -> Option<String> {
    let kind = if has_sound { "Sound sticker" } else { "Sticker" };
    title.as_ref().map(|t| format!("{kind}: {t}").chars().take(validate::A11Y_MAX_CHARS).collect())
}

fn filler_emojis(emojis: &[String]) -> Vec<String> {
    let mut v = emojis.to_vec();
    if v.len() < validate::EMOJI_MAX && !v.iter().any(|e| e == "🔁") {
        v.push("🔁".into());
    }
    v
}

/// The filler number [n] (from 1) of [main], with its own files.
fn filler_of(main: &Sticker, id: String, files: Files, n: usize) -> Sticker {
    let what = main.title.as_deref().unwrap_or("a sound sticker");
    Sticker {
        id,
        image_file: files.image,
        sound_file: files.sound,
        emojis: filler_emojis(&main.emojis),
        accessibility_text: Some(format!("Variant {n} of {what}").chars().take(validate::A11Y_MAX_CHARS).collect()),
        title: main.title.as_ref().map(|t| format!("{t} (variant {n})")),
        variant_of: Some(main.id.clone()),
        ..main.clone()
    }
}

/// WhatsApp keeps serving a pack it has added; below 3 stickers it breaks there.
fn check_can_shrink(p: &Pack, left: usize) -> Result<(), String> {
    if p.added_to_whatsapp && left < STICKERS_MIN {
        return Err(format!(
            "\"{}\" is in WhatsApp and needs at least {STICKERS_MIN} stickers. Add another sticker to it first.",
            p.name
        ));
    }
    Ok(())
}

fn full() -> String {
    format!("this pack is full ({STICKERS_MAX} stickers); pick or create another pack")
}

impl Store {
    pub(crate) fn sources_root(&self) -> PathBuf {
        self.root.join("sources")
    }

    /// The folder of a stored source, or None for a bad id or a missing folder.
    pub fn source_dir(&self, id: &str) -> Option<PathBuf> {
        valid_source_id(id).then(|| self.sources_root().join(id)).filter(|p| p.is_dir())
    }

    /// Checks the new files against WhatsApp's rules. Runs before the lock: reading them can be slow.
    pub(crate) fn check_new(&self, pack_id: &str, s: &NewSticker) -> Result<Checked, String> {
        let animated =
            self.read()?.packs.iter().find(|p| p.identifier == pack_id).map(|p| p.animated).ok_or(format!("no pack {pack_id}"))?;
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
        if !s.emojis.is_empty() {
            validate::check_emojis(&s.emojis)?;
        }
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
        Ok(Checked {
            animated,
            has_sound,
            sound_ms,
            emojis: s.emojis.clone(),
            title: s.title.as_ref().map(|t| t.chars().take(80).collect()),
            variant_images,
            tray_ok,
            warnings,
        })
    }

    /// Moves a new source folder in, or checks the one named. A sticker whose source can't be
    /// kept is still saved, just not editable.
    pub(crate) fn take_project(&self, p: Option<&NewProject>, txn: &mut Txn, warnings: &mut Vec<String>) -> Option<ProjectRef> {
        let p = p?;
        let settings = p.settings.clone();
        if let Some(id) = &p.source_id {
            if self.source_dir(id).is_some() {
                return Some(ProjectRef { source: id.clone(), settings });
            }
        } else if let Some(dir) = &p.source_dir {
            let id = new_id(SOURCE_PREFIX);
            let to = self.sources_root().join(&id);
            txn.created.push(to.clone());
            match move_dir(Path::new(dir), &to) {
                Ok(()) => return Some(ProjectRef { source: id, settings }),
                Err(e) => {
                    fs::remove_dir_all(&to).ok();
                    warnings.push(format!("Saved, but it can't be edited later: {e}"));
                    return None;
                }
            }
        }
        warnings.push("Saved, but it can't be edited later: its source is gone".into());
        None
    }

    fn bring_files(&self, dir: &Path, base: &str, image: &str, sound: Option<&Path>, keep_sound: bool, txn: &mut Txn) -> Result<Files, String> {
        let img = format!("{base}.webp");
        validate::check_file_name(&img, ".webp")?;
        txn.bring(Path::new(image), dir.join(&img)).map_err(|e| format!("cannot store sticker: {e}"))?;
        let snd = match sound {
            Some(s) => {
                let name = format!("{base}.opus");
                validate::check_file_name(&name, ".opus")?;
                let to = dir.join(&name);
                if keep_sound { txn.copy(s, to) } else { txn.bring(s, to) }.map_err(|e| format!("cannot store sound: {e}"))?;
                Some(name)
            }
            None => None,
        };
        Ok(Files { image: img, sound: snd })
    }

    /// Adds a checked sticker at the end of [pack]: a filler gives way to it once the pack has
    /// more than 3, or fillers are added from its variant images until the pack has 3.
    /// [old] is the sticker it takes over from (a kind change moved it here).
    pub(crate) fn insert_new(
        &self, pack: &mut Pack, s: &NewSticker, c: &Checked, project: Option<ProjectRef>, old: Option<&Sticker>, txn: &mut Txn,
    ) -> Result<Inserted, String> {
        if pack.animated != c.animated {
            return Err("the pack's kind changed meanwhile; try again".into());
        }
        if room(pack) == 0 {
            return Err(full());
        }
        let dir = self.pack_dir(&pack.identifier);
        fs::create_dir_all(&dir).map_err(|e| e.to_string())?;
        let id = old.map_or_else(|| new_id("s_"), |o| o.id.clone());
        let base = if old.is_some() { new_id("s_") } else { id.clone() };
        let sound = c.has_sound.then(|| Path::new(&s.sound_path));
        let files = self.bring_files(&dir, &base, &s.image_path, sound, false, txn)?;
        let main = self.sticker_from(s, c, id.clone(), files, project, old);
        if pack.tray_image_file.as_ref().is_none_or(|t| !dir.join(t).exists()) {
            self.set_tray(pack, &dir, s, c, TRAY_FILE.into(), txn);
        }
        let at = s.after.as_ref().and_then(|a| pack.stickers.iter().position(|x| x.id == *a)).map_or(pack.stickers.len(), |i| i + 1);
        pack.stickers.insert(at, main.clone());

        let removed = usize::from(evict_filler(pack, &dir, txn));

        let mut added = 0;
        for (i, img) in c.variant_images.iter().enumerate() {
            if pack.stickers.len() >= STICKERS_MIN {
                break;
            }
            let vid = new_id("v_");
            // Distinct sound file per sticker, as a precaution: one file per sticker is what the official sample does.
            let snd = main.sound_file.as_ref().map(|f| dir.join(f));
            let Ok(files) = self.bring_files(&dir, &vid, img, snd.as_deref(), true, txn) else {
                fs::remove_file(dir.join(format!("{vid}.webp"))).ok();
                continue;
            };
            pack.stickers.push(filler_of(&main, vid, files, i + 1));
            added += 1;
        }
        for img in &c.variant_images {
            fs::remove_file(img).ok(); // the ones not moved in
        }
        pack.image_data_version += 1;
        Ok(Inserted { id, added, removed })
    }

    fn sticker_from(&self, s: &NewSticker, c: &Checked, id: String, files: Files, project: Option<ProjectRef>, old: Option<&Sticker>) -> Sticker {
        let title = c.title.clone().or_else(|| old.and_then(|o| o.title.clone()));
        Sticker {
            id,
            image_file: files.image,
            sound_file: files.sound,
            emojis: match old {
                _ if !c.emojis.is_empty() => c.emojis.clone(),
                Some(o) if !o.emojis.is_empty() => o.emojis.clone(),
                _ => vec![DEFAULT_EMOJI.to_string()],
            },
            accessibility_text: a11y(&title, c.has_sound),
            title,
            source_url: s.source_url.clone(),
            variant_of: None,
            duration_ms: c.sound_ms,
            encode: s.encode.clone(),
            project,
            created_at: old.map_or_else(now_ms, |o| o.created_at),
        }
    }

    fn set_tray(&self, pack: &mut Pack, dir: &Path, s: &NewSticker, c: &Checked, name: String, txn: &mut Txn) {
        let Some(t) = s.tray_path.as_ref().filter(|_| c.tray_ok) else { return };
        if txn.bring(Path::new(t), dir.join(&name)).is_ok() {
            if let Some(old) = pack.tray_image_file.replace(name.clone()).filter(|o| *o != name) {
                txn.retire_file(dir, &old);
            }
        }
    }

    /// Puts an edited sticker in the place of [sticker_id]: same id and position, new file names
    /// (WhatsApp caches files by name). Its fillers are replaced one for one from the new variant
    /// images. With another [target] pack (the kind changed, and packs never mix kinds) it leaves
    /// its pack together with its fillers and is added to the target like a new sticker.
    /// A filler can be replaced too: it becomes a sticker of its own, the one it copied stays.
    /// On any error the old sticker and all its files are untouched.
    pub fn replace_sticker(&self, pack_id: &str, sticker_id: &str, target: &str, s: &NewSticker) -> Result<AddResult, String> {
        let checked = self.check_new(target, s)?;
        self.transact(|d, txn| {
            let mut warnings = checked.warnings.clone();
            let project = self.take_project(s.project.as_ref(), txn, &mut warnings);
            let source_id = project.as_ref().map(|p| p.source.clone());
            if target != pack_id {
                let from = &find_mut(d, pack_id)?.stickers;
                let as_own = from.iter().position(|x| x.id == sticker_id).map(|i| on_its_own(from, i));
                let (old, _) = self.take_out(d, pack_id, sticker_id, txn)?;
                let old = as_own.unwrap_or(old);
                let pack = find_mut(d, target)?;
                let ins = self.insert_new(pack, s, &checked, project, Some(&old), txn)?;
                return Ok(AddResult {
                    pack: pack.clone(), sticker_id: ins.id, variants_added: ins.added, variants_removed: ins.removed, warnings, source_id,
                });
            }
            let dir = self.pack_dir(pack_id);
            let pack = find_mut(d, pack_id)?;
            if pack.animated != checked.animated {
                return Err("the pack's kind changed meanwhile; try again".into());
            }
            let pos = pack.stickers.iter().position(|x| x.id == sticker_id).ok_or("this sticker isn't in the pack any more")?;
            let old = on_its_own(&pack.stickers, pos);
            let base = new_id("s_");
            let sound = checked.has_sound.then(|| Path::new(&s.sound_path));
            let files = self.bring_files(&dir, &base, &s.image_path, sound, false, txn)?;
            let main = self.sticker_from(s, &checked, old.id.clone(), files, project, Some(&old));
            txn.retire(&dir, &old);
            pack.stickers[pos] = main.clone();
            // The first sticker is the pack's icon.
            if pos == 0 || pack.tray_image_file.as_ref().is_none_or(|t| !dir.join(t).exists()) {
                self.set_tray(pack, &dir, s, &checked, format!("tray_{base}.png"), txn);
            }

            let mut images = checked.variant_images.iter();
            let mut added = 0;
            let before = pack.stickers.len();
            let mut kept = Vec::with_capacity(before);
            for st in std::mem::take(&mut pack.stickers) {
                if st.variant_of.as_deref() != Some(sticker_id) {
                    kept.push(st);
                    continue;
                }
                txn.retire(&dir, &st);
                if let Some(img) = images.next() {
                    let snd = main.sound_file.as_ref().map(|f| dir.join(f));
                    let files = self.bring_files(&dir, &new_id("v_"), img, snd.as_deref(), true, txn)?;
                    added += 1;
                    kept.push(filler_of(&main, st.id.clone(), files, added));
                }
            }
            // A filler of the old picture is never kept; without a new one the pack gets smaller.
            pack.stickers = kept;
            if pack.stickers.len() < before {
                check_can_shrink(pack, pack.stickers.len())?;
                warnings.push("Couldn't remake every filler of this sticker".into());
            }
            for img in images {
                fs::remove_file(img).ok();
            }
            pack.image_data_version += 1;
            Ok(AddResult { pack: pack.clone(), sticker_id: old.id, variants_added: added, variants_removed: 0, warnings, source_id })
        })
    }

    /// Removes a sticker and its fillers from a pack's list (files are retired, so still readable now).
    fn take_out(&self, d: &mut StoreData, pack_id: &str, sticker_id: &str, txn: &mut Txn) -> Result<(Sticker, Vec<Sticker>), String> {
        let dir = self.pack_dir(pack_id);
        let pack = find_mut(d, pack_id)?;
        let pos = pack.stickers.iter().position(|x| x.id == sticker_id).ok_or("this sticker isn't in the pack any more")?;
        let old = pack.stickers.remove(pos);
        let (fillers, rest): (Vec<_>, Vec<_>) = std::mem::take(&mut pack.stickers).into_iter().partition(|x| x.variant_of.as_deref() == Some(sticker_id));
        pack.stickers = rest;
        check_can_shrink(pack, pack.stickers.len())?;
        for s in std::iter::once(&old).chain(&fillers) {
            txn.retire(&dir, s);
        }
        pack.image_data_version += 1;
        Ok((old, fillers))
    }

    /// Moves a real sticker to the end of another pack of the same kind. Its fillers come along
    /// only as far as the new pack needs them to reach 3; the others are deleted.
    pub fn move_sticker(&self, pack_id: &str, sticker_id: &str, target: &str) -> Result<Pack, String> {
        if pack_id == target {
            return Err("the sticker is already in this pack".into());
        }
        self.transact(|d, txn| {
            let from = self.pack_dir(pack_id);
            let animated = find_mut(d, pack_id)?.animated;
            let (old, fillers) = self.take_out(d, pack_id, sticker_id, txn)?;
            if old.variant_of.is_some() {
                return Err("a filler can't be moved; move the sticker it copies".into());
            }
            let to = self.pack_dir(target);
            let pack = find_mut(d, target)?;
            if pack.animated != animated {
                return Err("WhatsApp packs are all-animated or all-still; pick a pack of the same kind".into());
            }
            if room(pack) == 0 {
                return Err(full());
            }
            fs::create_dir_all(&to).map_err(|e| e.to_string())?;
            let had_tray = pack.tray_image_file.as_ref().is_some_and(|t| to.join(t).exists());
            for (i, s) in std::iter::once(old).chain(fillers).enumerate() {
                if i > 0 && pack.stickers.len() >= STICKERS_MIN {
                    break;
                }
                pack.stickers.push(copy_over(s, &from, &to, txn)?);
                if i == 0 {
                    evict_filler(pack, &to, txn);
                }
            }
            pack.image_data_version += 1;
            let out = pack.clone();
            if had_tray {
                return Ok(out);
            }
            // A new pack has no icon yet: start with the one of the pack it came from.
            let tray = d.packs.iter().find(|p| p.identifier == pack_id).and_then(|p| p.tray_image_file.clone());
            let pack = find_mut(d, target)?;
            if let Some(t) = tray.filter(|t| validate::check_file_name(t, ".png").is_ok()) {
                if txn.copy(&from.join(t), to.join(TRAY_FILE)).is_ok() {
                    pack.tray_image_file = Some(TRAY_FILE.into());
                }
            }
            Ok(pack.clone())
        })
    }

    /// Puts the real stickers of several packs of one kind in a new order, across the packs too: all
    /// of it or, on any error, nothing. [order] names each pack with every real sticker it ends up
    /// with; together that must be exactly what these packs hold now, so a change made from an old
    /// view of them fails instead of losing a sticker. Fillers follow the sticker they copy, only as
    /// far as its pack needs them to reach 3. A pack that stays as it is isn't touched.
    pub fn arrange(&self, order: &[Arranged]) -> Result<Vec<Pack>, String> {
        self.transact(|d, txn| {
            let stale = || "these packs changed meanwhile; look at them again and rearrange".to_string();
            let mut were: Vec<Pack> = Vec::with_capacity(order.len());
            for a in order {
                if were.iter().any(|p| p.identifier == a.pack) {
                    return Err("a pack is listed twice".into());
                }
                were.push(find_mut(d, &a.pack)?.clone());
            }
            if were.windows(2).any(|w| w[0].animated != w[1].animated) {
                return Err("WhatsApp packs are all-animated or all-still; pick packs of the same kind".into());
            }
            // Every real sticker with the pack it is in now; what's left in here at the end was forgotten.
            let mut pool: HashMap<&str, (usize, &Sticker)> = HashMap::new();
            for (i, p) in were.iter().enumerate() {
                pool.extend(real(p).map(|s| (s.id.as_str(), (i, s))));
            }
            let mut wanted: Vec<Vec<(usize, &Sticker)>> = Vec::with_capacity(order.len());
            for a in order {
                wanted.push(a.stickers.iter().map(|id| pool.remove(id.as_str()).ok_or_else(stale)).collect::<Result<_, _>>()?);
            }
            if !pool.is_empty() {
                return Err(stale());
            }

            for (i, (a, mains)) in order.iter().zip(&wanted).enumerate() {
                let was = &were[i];
                if real(was).map(|s| &s.id).eq(&a.stickers) {
                    continue;
                }
                if mains.len() > STICKERS_MAX {
                    return Err(format!("\"{}\" would have {} stickers; WhatsApp allows {STICKERS_MAX}", was.name, mains.len()));
                }
                let same = mains.len() == real(was).count() && mains.iter().all(|(from, _)| *from == i);
                // One whose original was deleted stays where it is.
                let fillers = were.iter().enumerate().flat_map(|(j, p)| p.stickers.iter().map(move |s| (j, p, s))).filter(|(j, p, s)| {
                    s.variant_of.as_ref().is_some_and(|of| {
                        if p.stickers.iter().any(|x| x.id == *of) { a.stickers.contains(of) } else { *j == i }
                    })
                });
                let need = if same { usize::MAX } else { STICKERS_MIN.saturating_sub(mains.len()) };
                let to = self.pack_dir(&a.pack);
                fs::create_dir_all(&to).map_err(|e| e.to_string())?;
                let mut stickers = Vec::with_capacity(mains.len());
                for (from, s) in mains.iter().copied().chain(fillers.map(|(j, _, s)| (j, s)).take(need)) {
                    stickers.push(if from == i { s.clone() } else { copy_over(s.clone(), &self.pack_dir(&were[from].identifier), &to, txn)? });
                }
                if !same {
                    check_can_shrink(was, stickers.len())?;
                }
                // What isn't here any more: moved on (its files were copied) or a filler not needed.
                for s in was.stickers.iter().filter(|s| !stickers.iter().any(|x| x.image_file == s.image_file)) {
                    txn.retire(&to, s);
                }
                let pack = find_mut(d, &a.pack)?;
                pack.stickers = stickers;
                pack.image_data_version += 1;
                self.arrange_tray(pack, a, mains.first().map(|(from, _)| &were[*from]), txn);
            }
            order.iter().map(|a| find_mut(d, &a.pack).map(|p| p.clone())).collect()
        })
    }

    /// The first sticker is the pack's icon. Without a good new one a pack keeps the icon it has, or
    /// starts with that of the pack its first sticker came from.
    fn arrange_tray(&self, pack: &mut Pack, a: &Arranged, first_from: Option<&Pack>, txn: &mut Txn) {
        let dir = self.pack_dir(&pack.identifier);
        let has = pack.tray_image_file.as_ref().is_some_and(|t| dir.join(t).exists());
        let name = format!("{}.png", new_id("tray_"));
        let given = a.tray_path.as_ref().map(Path::new).filter(|t| fs::read(t).is_ok_and(|b| validate::check_tray_png(&b).is_ok()));
        let done = match (given, first_from) {
            (Some(t), _) => txn.bring(t, dir.join(&name)).is_ok(),
            (None, Some(p)) if !has => p
                .tray_image_file
                .as_ref()
                .filter(|t| validate::check_file_name(t, ".png").is_ok())
                .is_some_and(|t| txn.copy(&self.pack_dir(&p.identifier).join(t), dir.join(&name)).is_ok()),
            _ => false,
        };
        if done {
            if let Some(old) = pack.tray_image_file.replace(name) {
                txn.retire_file(&dir, &old);
            }
        }
    }

    /// Changes a sticker's emoji (and its fillers').
    pub fn set_emojis(&self, pack_id: &str, sticker_id: &str, emojis: &[String]) -> Result<Pack, String> {
        self.set_emojis_all(pack_id, &[sticker_id.to_string()], emojis)
    }

    /// The same emoji for several stickers of a pack: all of them or, on any error, none.
    pub fn set_emojis_all(&self, pack_id: &str, sticker_ids: &[String], emojis: &[String]) -> Result<Pack, String> {
        validate::check_emojis(emojis)?;
        self.transact(|d, _| {
            let pack = find_mut(d, pack_id)?;
            for id in sticker_ids {
                pack.stickers.iter_mut().find(|x| x.id == *id).ok_or("no such sticker")?.emojis = emojis.to_vec();
                for f in pack.stickers.iter_mut().filter(|x| x.variant_of.as_ref() == Some(id)) {
                    f.emojis = filler_emojis(emojis);
                }
            }
            pack.image_data_version += 1;
            Ok(pack.clone())
        })
    }

    pub fn projects_usage(&self) -> Result<ProjectsUsage, String> {
        let d = self.read()?;
        let used = referenced(&d);
        Ok(ProjectsUsage {
            bytes: used.iter().filter_map(|id| self.source_dir(id)).map(|p| dir_size(&p)).sum(),
            sources: used.iter().filter(|id| self.source_dir(id).is_some()).count(),
            stickers: d.packs.iter().flat_map(|p| &p.stickers).filter(|s| s.project.is_some() && s.variant_of.is_none()).count(),
        })
    }

    /// Forgets every edit project; the stickers stay as they are. Returns the bytes freed.
    pub fn clear_projects(&self) -> Result<u64, String> {
        let bytes = self.projects_usage()?.bytes;
        self.transact(|d, _| {
            for s in d.packs.iter_mut().flat_map(|p| p.stickers.iter_mut()) {
                s.project = None;
            }
            Ok(())
        })?;
        Ok(bytes)
    }

    /// Deletes the source folders no sticker names any more. Called under the lock, after
    /// packs.json was written, so a source always outlives its last sticker's entry.
    pub(crate) fn collect_sources(&self, d: &StoreData) {
        let Ok(list) = fs::read_dir(self.sources_root()) else { return };
        let used = referenced(d);
        for e in list.flatten() {
            let name = e.file_name().to_string_lossy().into_owned();
            if valid_source_id(&name) && !used.contains(name.as_str()) {
                fs::remove_dir_all(e.path()).ok();
            }
        }
    }
}

/// A pack's stickers without its fillers.
fn real(p: &Pack) -> impl Iterator<Item = &Sticker> {
    p.stickers.iter().filter(|s| s.variant_of.is_none())
}

/// [s] for another pack: its files are copied there under new names (WhatsApp caches files by name).
fn copy_over(s: Sticker, from: &Path, to: &Path, txn: &mut Txn) -> Result<Sticker, String> {
    let base = new_id(if s.variant_of.is_none() { "s_" } else { "v_" });
    let mut copy = |name: &str, ext: &str| -> Result<String, String> {
        validate::check_file_name(name, ext)?;
        let n = format!("{base}{ext}");
        txn.copy(&from.join(name), to.join(&n)).map_err(|e| format!("cannot move sticker: {e}"))?;
        Ok(n)
    };
    let image_file = copy(&s.image_file, ".webp")?;
    let sound_file = s.sound_file.as_deref().map(|f| copy(f, ".opus")).transpose()?;
    Ok(Sticker { image_file, sound_file, ..s })
}

/// The sticker at [i] as an edit sees it: a filler gets the emoji and title of the one it copies,
/// without the marks that tell it's a filler.
fn on_its_own(stickers: &[Sticker], i: usize) -> Sticker {
    let mut s = stickers[i].clone();
    if let Some(main) = s.variant_of.take().and_then(|m| stickers.iter().find(|x| x.id == m)) {
        s.emojis = main.emojis.clone();
        s.title = main.title.clone();
    }
    s
}

/// One filler leaves when the pack has more than 3 stickers. True if it did.
fn evict_filler(pack: &mut Pack, dir: &Path, txn: &mut Txn) -> bool {
    if pack.stickers.len() <= STICKERS_MIN {
        return false;
    }
    let Some(pos) = pack.stickers.iter().position(|x| x.variant_of.is_some()) else { return false };
    let v = pack.stickers.remove(pos);
    txn.retire(dir, &v);
    true
}

fn referenced(d: &StoreData) -> HashSet<&str> {
    d.packs.iter().flat_map(|p| &p.stickers).filter_map(|s| s.project.as_ref()).map(|p| p.source.as_str()).collect()
}

fn dir_size(p: &Path) -> u64 {
    fs::read_dir(p).map(|l| l.flatten().filter_map(|e| e.metadata().ok()).filter(|m| m.is_file()).map(|m| m.len()).sum()).unwrap_or(0)
}

/// Moves a flat folder of files, copying when the target is on another filesystem.
pub(crate) fn move_dir(from: &Path, to: &Path) -> std::io::Result<()> {
    if fs::read_dir(from)?.next().is_none() {
        return Err(std::io::Error::other("nothing to keep"));
    }
    if let Some(p) = to.parent() {
        fs::create_dir_all(p)?;
    }
    if fs::rename(from, to).is_ok() {
        return Ok(());
    }
    fs::create_dir_all(to)?;
    for e in fs::read_dir(from)? {
        let e = e?;
        if e.metadata()?.is_file() {
            fs::copy(e.path(), to.join(e.file_name()))?;
        }
    }
    fs::remove_dir_all(from).ok();
    Ok(())
}

#[cfg(test)]
#[path = "edits_tests.rs"]
mod tests;
