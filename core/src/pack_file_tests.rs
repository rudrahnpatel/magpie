use super::*;
use crate::store::NewSticker;
use proptest::prelude::*;
use tempfile::TempDir;

const WEBP: &[u8] = include_bytes!("../tests/fixtures/real.webp");
const ANIM: &[u8] = include_bytes!("../tests/fixtures/real_anim_fill_1x1.webp");
const WHITE_FIRST: &[u8] = include_bytes!("../tests/fixtures/real_cutout_white_first.webp");
const OPUS: &[u8] = include_bytes!("../tests/fixtures/real_10s.opus");
const TRAY: &[u8] = include_bytes!("../tests/fixtures/real_tray.png");

// Without edit projects, as most tests want them.
fn export_backup(st: &Store, out: &Path, token: u64) -> Res<ExportResult> {
    super::export_backup(st, out, false, token)
}
fn commit(st: &Store, staging: &Path, select: &[usize], replace: bool) -> Result<CommitResult, String> {
    super::commit(st, staging, select, replace, &HashMap::new())
}

struct Env {
    _dir: TempDir,
    at: PathBuf,
    st: Store,
}

fn env() -> Env {
    let dir = tempfile::tempdir().unwrap();
    let at = dir.path().to_path_buf();
    Env { st: Store::new(at.join("store")), at, _dir: dir }
}

impl Env {
    fn add(&self, pack: &str, title: &str, url: Option<&str>, animated: bool, sound: bool) -> store::AddResult {
        let w = |n: &str, b: &[u8]| {
            let p = self.at.join(n);
            fs::write(&p, b).unwrap();
            p.to_string_lossy().into_owned()
        };
        let s = NewSticker {
            image_path: w("i.webp", if animated { ANIM } else { WEBP }),
            sound_path: if sound { w("s.opus", OPUS) } else { String::new() },
            tray_path: Some(w("t.png", TRAY)),
            emojis: vec!["😂".into()],
            title: Some(title.into()),
            source_url: url.map(Into::into),
            variant_image_paths: vec![],
            max_sound_ms: 10_000,
            encode: Some(json!({"kind": "still", "q": 80})),
            project: None,
            after: None,
        };
        self.st.add_sticker(pack, &s).unwrap()
    }

    /// Gives stored sticker [i] of [pack] the edit project [source].
    fn project(&self, pack: &str, i: usize, source: &str) {
        let dir = self.at.join("store/sources").join(source);
        fs::create_dir_all(&dir).unwrap();
        fs::write(dir.join("media.mp4"), b"video").unwrap();
        self.st
            .edit(|d| {
                let p = d.packs.iter_mut().find(|p| p.identifier == pack).unwrap();
                p.stickers[i].project = serde_json::from_value(json!({"source": source, "settings": {"start_s": 5}})).unwrap();
                Ok(())
            })
            .unwrap();
    }

    fn sources(&self) -> Vec<String> {
        let mut v: Vec<_> = fs::read_dir(self.at.join("store/sources")).into_iter().flatten().flatten().map(|e| e.file_name().into_string().unwrap()).collect();
        v.sort();
        v
    }

    fn pack(&self, name: &str, n: usize, animated: bool) -> String {
        let id = self.st.create_pack(Some(name), animated).unwrap().identifier;
        for i in 0..n {
            self.add(&id, &format!("Clip {i}"), Some("https://youtu.be/dQw4w9WgXcQ"), animated, i % 2 == 0);
        }
        id
    }

    fn open(&self, file: &Path) -> Res<Value> {
        let staging = self.staging();
        fs::remove_dir_all(&staging).ok();
        let r = open(&self.st, file, &staging, 0);
        assert_eq!(staging.exists(), r.is_ok(), "staging must go away with a failure");
        r
    }

    fn staging(&self) -> PathBuf {
        self.at.join("staging")
    }

    fn open_bytes(&self, b: &[u8]) -> Res<Value> {
        let p = self.at.join("in.bin");
        fs::write(&p, b).unwrap();
        self.open(&p)
    }

    /// Every file under the store with its bytes.
    fn snapshot(&self) -> Vec<(PathBuf, Vec<u8>)> {
        fn walk(d: &Path, out: &mut Vec<(PathBuf, Vec<u8>)>) {
            for e in fs::read_dir(d).into_iter().flatten().flatten() {
                if e.path().is_dir() {
                    out.push((e.path(), vec![]));
                    walk(&e.path(), out)
                } else {
                    out.push((e.path(), fs::read(e.path()).unwrap()))
                }
            }
        }
        let mut v = vec![];
        walk(&self.at.join("store"), &mut v);
        v.sort();
        v
    }
}

/// A zip entry with every field open to abuse.
#[derive(Clone)]
struct Raw {
    name: String,
    data: Vec<u8>,
    method: u16,
    flags: u16,
    mode: u32,
    size: Option<u32>,
    local_name: Option<String>,
}

fn raw(name: &str, data: &[u8]) -> Raw {
    Raw { name: name.into(), data: data.to_vec(), method: 0, flags: 0, mode: 0, size: None, local_name: None }
}

fn build(entries: &[Raw]) -> Vec<u8> {
    let (mut out, mut dir) = (vec![], vec![]);
    for e in entries {
        let at = out.len() as u32;
        let head = |name: &str| {
            let mut h = vec![20, 0];
            h.extend(e.flags.to_le_bytes());
            h.extend(e.method.to_le_bytes());
            h.extend([0; 4]);
            h.extend(crc32(&e.data).to_le_bytes());
            h.extend((e.data.len() as u32).to_le_bytes());
            h.extend(e.size.unwrap_or(e.data.len() as u32).to_le_bytes());
            h.extend((name.len() as u16).to_le_bytes());
            h.extend([0, 0]);
            h
        };
        let local = e.local_name.as_deref().unwrap_or(&e.name);
        out.extend(b"PK\x03\x04");
        out.extend(head(local));
        out.extend(local.as_bytes());
        out.extend(&e.data);
        dir.extend(b"PK\x01\x02\x14\x03");
        dir.extend(head(&e.name));
        dir.extend([0; 6]);
        dir.extend((e.mode << 16).to_le_bytes());
        dir.extend(at.to_le_bytes());
        dir.extend(e.name.as_bytes());
    }
    let (at, n) = (out.len() as u32, entries.len() as u16);
    out.extend(&dir);
    out.extend(b"PK\x05\x06\0\0\0\0");
    out.extend(n.to_le_bytes());
    out.extend(n.to_le_bytes());
    out.extend((dir.len() as u32).to_le_bytes());
    out.extend(at.to_le_bytes());
    out.extend([0, 0]);
    out
}

fn manifest(kind: &str, stickers: usize) -> Value {
    json!({
        "format": FORMAT_ID, "version": 1, "kind": kind,
        "packs": [{
            "name": "Fun", "publisher": "Someone", "animated": false, "tray": "p0/tray.png", "identifier": "pack_abc",
            "stickers": (0..stickers).map(|i| json!({"image": format!("p0/s{i}.webp"), "sound": format!("p0/s{i}.opus"), "emojis": ["🔥"]})).collect::<Vec<_>>(),
        }]
    })
}

fn entries(m: &Value) -> Vec<Raw> {
    let mut v = vec![raw(MANIFEST, m.to_string().as_bytes()), raw("p0/tray.png", TRAY)];
    for i in 0..m["packs"][0]["stickers"].as_array().unwrap().len() {
        v.push(raw(&format!("p0/s{i}.webp"), WEBP));
        v.push(raw(&format!("p0/s{i}.opus"), OPUS));
    }
    v
}

fn refused(e: &Env, b: &[u8], kind: FailKind, text: &str) {
    let before = e.snapshot();
    let f = e.open_bytes(b).expect_err("must be refused");
    assert_eq!(f.kind, kind, "{}", f.message);
    assert!(f.message.contains(text), "'{}' lacks '{text}'", f.message);
    assert_eq!(e.snapshot(), before);
}

#[test]
fn shared_pack_round_trip_and_privacy() {
    let a = env();
    let id = a.pack("Memes", 3, false);
    a.add(&id, "VID my birthday", None, false, true);
    let mut d = a.st.read().unwrap();
    d.packs[0].publisher = "Rudy".into();
    d.packs[0].publisher_custom = true;
    d.packs[0].stickers[2].variant_of = Some(d.packs[0].stickers[0].id.clone());
    fs::write(a.at.join("store/packs.json"), serde_json::to_vec(&d).unwrap()).unwrap();
    let out = a.at.join("x.stickerpack");
    let r = export_pack(&a.st, &id, &out, 0).unwrap();
    assert_eq!((r.packs, r.stickers, r.warnings.len()), (1, 4, 0));

    let bytes = fs::read(&out).unwrap();
    assert_eq!(r.bytes, bytes.len() as u64);
    let has = |s: &str| bytes.windows(s.len()).any(|w| w == s.as_bytes());
    for secret in ["youtu", "source_url", "encode", "created_at", "birthday", "SoundHandler", "Lavf", id.as_str(), d.packs[0].stickers[0].id.as_str()] {
        assert!(!has(secret), "shared file gives away '{secret}'");
    }
    assert!(has("Rudy") && has("Clip 0"));

    let b = env();
    let o = b.open(&out).unwrap();
    assert_eq!((o["kind"].as_str(), o["packs"][0]["publisher"].as_str()), (Some("pack"), Some("Rudy")));
    assert_eq!((o["packs"][0]["exists"].as_bool(), o["warnings"].as_array().unwrap().len()), (Some(false), 0));
    assert!(Path::new(o["packs"][0]["stickers"][0]["sound"].as_str().unwrap()).exists());
    assert!(b.st.read().unwrap().packs.is_empty(), "opening must not import");
    commit(&b.st, &b.staging(), &[0], false).unwrap();
    let p = b.st.read().unwrap().packs.remove(0);
    assert_ne!(p.identifier, id);
    // Setting the receiver's own publisher name doesn't sign the friend's pack with it.
    b.st.set_default_publisher("Receiver").unwrap();
    assert_eq!(b.st.read().unwrap().packs[0].publisher, "Rudy");
    assert_eq!((p.name.as_str(), p.stickers.len(), p.added_to_whatsapp), ("Memes", 4, false));
    assert_eq!(p.stickers[2].variant_of.as_ref(), Some(&p.stickers[0].id));
    assert_eq!((p.stickers[0].duration_ms, p.stickers[1].sound_file.clone()), (10_000, None));
    let st = b.st.status(&p.identifier).unwrap();
    assert!(st.ready, "{:?}", st.issues);
    assert_eq!(fs::read(b.st.pack_dir(&p.identifier).join(&p.stickers[0].image_file)).unwrap(), WEBP);

    // Into the sender's own app: a second pack, the first one untouched.
    a.open(&out).unwrap();
    commit(&a.st, &a.staging(), &[0], true).unwrap();
    assert_eq!(a.st.read().unwrap().packs.len(), 2);
    assert_eq!(a.st.read().unwrap().packs[0], d.packs[0]);
}

#[test]
fn stripped_sound_is_still_a_valid_ogg() {
    let s = strip_opus_tags(OPUS).unwrap();
    assert_eq!(validate::check_opus(&s, 10_000).unwrap().duration_ms, 10_000);
    assert!(s.len() < OPUS.len());
    // The page checksum code agrees with ffmpeg's: a page nobody touched gets the same one.
    assert_eq!(s[..47], OPUS[..47]);
    assert_eq!(strip_opus_tags(&s).unwrap(), s);
    assert!(strip_opus_tags(&OPUS[..OPUS.len() - 5]).is_err());
    assert!(strip_opus_tags(b"").is_err());
}

#[test]
fn backup_round_trip_keeps_everything() {
    let a = env();
    let ids = [a.pack("Anim", 3, true), a.pack("Started", 1, false), a.pack("Empty", 0, false)];
    a.st.set_added(&ids[0], true).unwrap();
    a.st.set_default_publisher("Me").unwrap();
    a.st.set_pack_publisher(&ids[1], "Own").unwrap();
    let was = a.st.read().unwrap();
    let out = a.at.join("b.stickerpack");
    let r = export_backup(&a.st, &out, 0).unwrap();
    assert_eq!((r.packs, r.stickers, r.warnings.len()), (3, 4, 0));

    let b = env();
    let o = b.open(&out).unwrap();
    assert_eq!(o["kind"], "backup");
    let c = commit(&b.st, &b.staging(), &[0, 1, 2], false).unwrap();
    assert_eq!((c.added, c.replaced, c.skipped), (3, 0, 0));
    let now = b.st.read().unwrap();
    assert_eq!((now.next_pack_number, now.default_publisher.as_str()), (was.next_pack_number, "Me"));
    assert_eq!(now.packs.iter().map(|p| p.publisher.as_str()).collect::<Vec<_>>(), ["Me", "Own", "Me"]);
    for (x, y) in was.packs.iter().zip(&now.packs) {
        assert_eq!((&x.identifier, &x.name, x.animated, x.created_at), (&y.identifier, &y.name, y.animated, y.created_at));
        assert!(y.image_data_version > x.image_data_version && !y.added_to_whatsapp);
        assert_eq!(x.stickers.len(), y.stickers.len());
        for (s, t) in x.stickers.iter().zip(&y.stickers) {
            assert_eq!((&s.source_url, &s.title, &s.encode, &s.emojis, s.duration_ms, s.created_at), (&t.source_url, &t.title, &t.encode, &t.emojis, t.duration_ms, t.created_at));
            let f = |st: &Store, p: &store::Pack, f: &str| fs::read(st.pack_dir(&p.identifier).join(f)).unwrap();
            assert_eq!(f(&a.st, x, &s.image_file), f(&b.st, y, &t.image_file));
            if let Some(snd) = &s.sound_file {
                assert_eq!(f(&a.st, x, snd), f(&b.st, y, t.sound_file.as_ref().unwrap()));
            }
        }
    }
    assert!(b.st.status(&ids[0]).unwrap().ready);
    // A started pack goes on as before after the restore.
    b.add(&ids[1], "next", None, false, true);
    b.add(&ids[1], "next", None, false, true);
    assert!(b.st.status(&ids[1]).unwrap().ready);
}

#[test]
fn restore_onto_existing_packs_skips_or_replaces() {
    let a = env();
    let id = a.pack("One", 3, false);
    let out = a.at.join("b");
    export_backup(&a.st, &out, 0).unwrap();
    let extra = a.add(&id, "newer", None, false, true);
    a.st.rename_pack(&id, "Renamed").unwrap();
    let before = a.snapshot();

    assert_eq!(a.open(&out).unwrap()["packs"][0]["exists"], true);
    let c = commit(&a.st, &a.staging(), &[0], false).unwrap();
    assert_eq!((c.added, c.replaced, c.skipped), (0, 0, 1));
    assert_eq!(a.snapshot(), before);

    a.open(&out).unwrap();
    let c = commit(&a.st, &a.staging(), &[0], true).unwrap();
    assert_eq!((c.added, c.replaced, c.skipped), (0, 1, 0));
    let p = a.st.read().unwrap().packs.remove(0);
    assert_eq!((p.identifier.as_str(), p.name.as_str(), p.stickers.len()), (id.as_str(), "One", 3));
    assert!(p.image_data_version > extra.pack.image_data_version + 1);
    // Old files are gone, new ones are complete: tray + 3 images + 2 sounds.
    assert_eq!(fs::read_dir(a.st.pack_dir(&id)).unwrap().count(), 6);
    assert!(a.st.status(&id).unwrap().ready);
    // The next sticker leaves the restored icon alone.
    let tray = p.tray_image_file.clone();
    assert_eq!(a.add(&id, "later", None, false, true).pack.tray_image_file, tray);
    assert_eq!(fs::read_dir(a.st.pack_dir(&id)).unwrap().count(), 8);
}

#[test]
fn a_whatsapp_pack_is_not_replaced_by_an_unfinished_copy() {
    let a = env();
    let id = a.pack("One", 2, false);
    let out = a.at.join("b");
    export_backup(&a.st, &out, 0).unwrap();
    a.add(&id, "third", None, false, true);
    a.st.set_added(&id, true).unwrap();
    a.open(&out).unwrap();
    let before = a.snapshot();
    assert!(commit(&a.st, &a.staging(), &[0], true).unwrap_err().contains("is in WhatsApp"));
    assert_eq!(a.snapshot(), before);
}

#[test]
fn failed_commit_leaves_the_store_as_it_was() {
    let a = env();
    let id = a.pack("One", 3, false);
    a.pack("Two", 3, false);
    let out = a.at.join("b");
    export_backup(&a.st, &out, 0).unwrap();
    a.st.delete_pack(&a.st.read().unwrap().packs[1].identifier.clone()).unwrap();
    let before = a.snapshot();

    // A staged file is missing halfway through: one pack replaced, one new.
    a.open(&out).unwrap();
    fs::remove_file(a.staging().join("1_1.webp")).unwrap();
    assert!(commit(&a.st, &a.staging(), &[0, 1], true).is_err());
    assert_eq!(a.snapshot(), before);

    // packs.json can't be written.
    a.open(&out).unwrap();
    fs::create_dir(a.at.join("store/packs.json.tmp")).unwrap();
    assert!(commit(&a.st, &a.staging(), &[0, 1], true).is_err());
    fs::remove_dir(a.at.join("store/packs.json.tmp")).unwrap();
    assert_eq!(a.snapshot(), before);
    // The same opened file can be imported once the obstacle is gone.
    let c = commit(&a.st, &a.staging(), &[0, 1], true).unwrap();
    assert_eq!((c.added, c.replaced), (1, 1));
    assert!(a.st.read().unwrap().packs.iter().all(|p| a.st.status(&p.identifier).unwrap().ready));
    assert!(a.st.status(&id).unwrap().ready);

    // The staging folder is gone.
    fs::remove_dir_all(a.staging()).unwrap();
    assert!(commit(&a.st, &a.staging(), &[0], true).unwrap_err().contains("Open the file again"));
}

#[test]
fn ten_pack_limit() {
    let a = env();
    for _ in 0..9 {
        a.st.create_pack(None, false).unwrap();
    }
    let b = env();
    b.pack("x", 3, false);
    b.pack("y", 3, false);
    let out = b.at.join("b");
    export_backup(&b.st, &out, 0).unwrap();
    a.open(&out).unwrap();
    let before = a.snapshot();
    assert!(commit(&a.st, &a.staging(), &[0, 1], false).unwrap_err().contains("10 packs"));
    assert_eq!(a.snapshot(), before);
    // Choosing one of them fits; nothing was used up by the refusal.
    assert_eq!(commit(&a.st, &a.staging(), &[1], false).unwrap().added, 1);
    assert_eq!(a.st.read().unwrap().packs[9].name, "y");
}

#[test]
fn backup_survives_one_bad_sticker() {
    let a = env();
    let id = a.pack("One", 3, false);
    let an = a.pack("Anim", 3, true);
    let d = a.st.read().unwrap();
    fs::remove_file(a.st.pack_dir(&id).join(&d.packs[0].stickers[1].image_file)).unwrap();
    fs::write(a.st.pack_dir(&id).join(d.packs[0].stickers[2].sound_file.as_ref().unwrap()), b"junk").unwrap();
    // Saved before the first-frame rule existed: WhatsApp takes it, so the backup must too.
    fs::write(a.st.pack_dir(&an).join(&d.packs[1].stickers[0].image_file), WHITE_FIRST).unwrap();
    let out = a.at.join("b");
    let r = export_backup(&a.st, &out, 0).unwrap();
    assert_eq!((r.stickers, r.warnings.len()), (5, 2), "{:?}", r.warnings);
    let b = env();
    assert_eq!(b.open(&out).unwrap()["warnings"].as_array().unwrap().len(), 0);
    commit(&b.st, &b.staging(), &[0, 1], false).unwrap();
    assert_eq!(b.st.read().unwrap().packs[1].stickers.len(), 3);
    // Sharing is strict instead, and leaves no half file.
    let out = a.at.join("s");
    assert!(export_pack(&a.st, &id, &out, 0).is_err());
    assert!(!out.exists());
}

#[test]
fn unfinished_packs_are_not_shared() {
    let a = env();
    let id = a.pack("One", 2, false);
    assert!(export_pack(&a.st, &id, &a.at.join("x"), 0).unwrap_err().message.contains("at least 3"));
    assert!(export_backup(&env().st, &a.at.join("x"), 0).unwrap_err().message.contains("no packs"));
}

#[test]
fn the_raw_builder_makes_a_file_we_accept() {
    let e = env();
    let o = e.open_bytes(&build(&entries(&manifest("pack", 3)))).unwrap();
    assert_eq!(o["packs"][0]["stickers"].as_array().unwrap().len(), 3);
}

#[test]
fn wrong_files() {
    let e = env();
    refused(&e, b"", FailKind::NotOurs, "isn't a sticker pack");
    refused(&e, b"hello", FailKind::NotOurs, "isn't");
    refused(&e, WEBP, FailKind::NotOurs, "isn't");
    refused(&e, &build(&[raw("word/document.xml", b"<x/>")]), FailKind::NotOurs, "isn't");
    // A browser extension's zip also starts with a manifest.json.
    refused(&e, &build(&[raw(MANIFEST, br#"{"manifest_version":3,"name":"x","version":"1.0"}"#)]), FailKind::NotOurs, "isn't");
    // The name doesn't matter: content decides.
    let p = e.at.join("holiday.jpg");
    fs::write(&p, build(&entries(&manifest("pack", 3)))).unwrap();
    assert!(e.open(&p).is_ok());
}

#[test]
fn newer_format_is_named_as_such() {
    let e = env();
    // Whatever else changed in it: other fields, a container this version would refuse.
    let mut b = build(&[raw(MANIFEST, json!({"format": FORMAT_ID, "version": FORMAT_VERSION + 1, "kind": "album"}).to_string().as_bytes()), raw("NEW thing", b"x")]);
    b.extend(b"tail");
    refused(&e, &b, FailKind::Newer, "newer version");
    refused(&e, &build(&[raw(MANIFEST, json!({"format": FORMAT_ID, "version": 0}).to_string().as_bytes())]), FailKind::Damaged, "");
}

#[test]
fn truncated_at_any_point() {
    let e = env();
    let good = build(&entries(&manifest("pack", 3)));
    for cut in [1, 21, 22, 60, 500, good.len() / 2, good.len() - 60, good.len() - 400] {
        let f = e.open_bytes(&good[..good.len() - cut]).unwrap_err();
        assert!(matches!(f.kind, FailKind::Damaged | FailKind::NotOurs), "{f:?}");
    }
    refused(&e, &good[..good.len() / 2], FailKind::Damaged, "");
}

#[test]
fn zip_slip_and_links() {
    let e = env();
    for name in ["../evil.webp", "/etc/evil.webp", "p0/../../evil.webp", "p0\\evil.webp", "p0/..", "P0/s0.webp", "p0/s\0.webp", "", "p0/"] {
        let mut m = manifest("pack", 3);
        m["packs"][0]["stickers"][0]["image"] = json!(name);
        let mut v = entries(&m);
        v[2].name = name.into();
        refused(&e, &build(&v), FailKind::Damaged, "file name");
    }
    assert!(!e.at.join("evil.webp").exists());
    for mode in [0o120777, 0o040755, 0o010644, 0o020644] {
        let mut v = entries(&manifest("pack", 3));
        v[2].mode = mode;
        refused(&e, &build(&v), FailKind::Damaged, "links");
    }
    let mut v = entries(&manifest("pack", 3));
    v[2].local_name = Some("p0/s9.webp".into());
    refused(&e, &build(&v), FailKind::Damaged, "disagree");
}

#[test]
fn bombs_and_lies_about_size() {
    let e = env();
    let good = entries(&manifest("pack", 3));
    let with = |f: &dyn Fn(&mut Vec<Raw>)| {
        let mut v = good.clone();
        f(&mut v);
        build(&v)
    };
    // Deflated, or stored with a declared size that isn't the real one.
    refused(&e, &with(&|v| v[2].method = 8), FailKind::Damaged, "compressed");
    refused(&e, &with(&|v| v[2].size = Some(u32::MAX)), FailKind::Damaged, "compressed");
    refused(&e, &with(&|v| v[2].flags = 1), FailKind::Damaged, "features"); // encrypted
    refused(&e, &with(&|v| v[2].flags = 8), FailKind::Damaged, "features"); // sizes after the data
    // Over the per-file caps.
    refused(&e, &with(&|v| v[2].data.resize(101 * 1024, 0)), FailKind::Damaged, "size limit");
    refused(&e, &with(&|v| v[3].data.resize(257 * 1024, 0)), FailKind::Damaged, "size limit");
    refused(&e, &with(&|v| v[1].data.resize(51 * 1024, 0)), FailKind::Damaged, "size limit");
    // Overlap: the second entry's directory record points at the first one's data.
    let mut b = with(&|_| {});
    let dir_at = u32at(&b, b.len() - 6) as usize;
    let second = dir_at + 46 + MANIFEST.len();
    b[second + 42..second + 46].fill(0);
    refused(&e, &b, FailKind::Damaged, "overlapping");
    // Hidden data between the entries and the directory.
    let mut b = with(&|_| {});
    let at = u32at(&b, b.len() - 6);
    b.splice(at as usize..at as usize, [7u8; 100]);
    let n = b.len();
    b[n - 6..n - 2].copy_from_slice(&(at + 100).to_le_bytes());
    refused(&e, &b, FailKind::Damaged, "hidden");
}

#[test]
fn huge_counts() {
    let e = env();
    let mut v = entries(&manifest("pack", 3));
    v.extend((0..MAX_ENTRIES).map(|i| raw(&format!("x{i}"), b"")));
    refused(&e, &build(&v), FailKind::Damaged, "too many");
    // A count in the end record that nothing backs up.
    let mut b = build(&entries(&manifest("pack", 3)));
    let n = b.len();
    b[n - 14..n - 10].fill(0xff);
    refused(&e, &b, FailKind::Damaged, "too many");
    refused(&e, &build(&entries(&manifest("pack", 31))), FailKind::Damaged, "31 stickers");
    refused(&e, &build(&entries(&manifest("pack", 2))), FailKind::Damaged, "2 stickers");
    for (kind, n) in [("pack", 2), ("backup", 11)] {
        let mut m = manifest(kind, 3);
        m["packs"] = json!(vec![m["packs"][0].clone(); n]);
        refused(&e, &build(&entries(&m)), FailKind::Damaged, "packs");
    }
    let mut m = manifest("pack", 3);
    m["packs"][0]["name"] = json!("x".repeat(5 << 20));
    refused(&e, &build(&entries(&m)), FailKind::NotOurs, "");
}

#[test]
fn tampered_manifest() {
    let e = env();
    let case = |f: &dyn Fn(&mut Value)| {
        let mut m = manifest("pack", 3);
        f(&mut m);
        let mut v = entries(&manifest("pack", 3));
        v[0] = raw(MANIFEST, m.to_string().as_bytes());
        build(&v)
    };
    refused(&e, &case(&|m| m["packs"][0]["stickers"][0]["image"] = json!("p0/nope.webp")), FailKind::Damaged, "missing or used twice");
    refused(&e, &case(&|m| m["packs"][0]["stickers"][0]["image"] = json!("p0/s1.webp")), FailKind::Damaged, "used twice");
    refused(&e, &case(&|m| m["packs"][0]["stickers"][0]["image"] = json!(MANIFEST)), FailKind::Damaged, "missing or used");
    refused(&e, &case(&|m| m["packs"][0]["stickers"][0]["sound"] = Value::Null), FailKind::Damaged, "doesn't list");
    refused(&e, &case(&|m| m["packs"] = json!(5)), FailKind::Damaged, "list of packs");
    refused(&e, &case(&|m| m["kind"] = json!("album")), FailKind::Damaged, "list of packs");
    refused(&e, &case(&|m| m["packs"][0]["animated"] = json!(true)), FailKind::Damaged, "can't be imported");
    refused(&e, &case(&|m| m["packs"][0]["stickers"][0]["sound"] = json!(7)), FailKind::Damaged, "");
    // The same name twice in the zip.
    let mut v = entries(&manifest("pack", 3));
    v.push(v[2].clone());
    refused(&e, &build(&v), FailKind::Damaged, "duplicate");
    // Flipped bytes in a picture.
    let mut b = build(&entries(&manifest("pack", 3)));
    let at = b.windows(8).position(|w| w == b"s0.webpR").unwrap() + 100;
    b[at] ^= 0x55;
    refused(&e, &b, FailKind::Damaged, "damaged");
}

#[test]
fn hostile_identifiers_and_text() {
    let e = env();
    let precious = e.pack("Mine", 3, false);
    for id in ["", ".", "..", "../x", "a/b", "/abs", "-x", "a b", "a.b", &"x".repeat(65)] {
        let mut m = manifest("backup", 3);
        m["packs"][0]["identifier"] = json!(id);
        refused(&e, &build(&entries(&m)), FailKind::Damaged, "identifier");
    }
    let mut m = manifest("backup", 3);
    let p = &mut m["packs"][0];
    p["name"] = json!("../../Évil\u{202e}\n<b>");
    p["publisher"] = json!("\0\0");
    p["image_data_version"] = json!(u64::MAX);
    p["created_at"] = json!(u64::MAX);
    p["added_to_whatsapp"] = json!(true);
    p["tray_image_file"] = json!("../../packs.json");
    let s = &mut p["stickers"][0];
    s["title"] = json!(format!("a\u{202e}b\nc{}", "x".repeat(5000)));
    s["accessibility_text"] = json!("\u{0}\u{7}");
    s["emojis"] = json!(["a,b", "", "🔥".repeat(100), "😂", "👨‍👩‍👧", "1", "2"]);
    s["source_url"] = json!("javascript:alert(1)");
    s["encode"] = json!({"x": "y".repeat(9000)});
    s["variant_of"] = json!(0);
    p["stickers"][1]["variant_of"] = json!(u32::MAX);
    p["stickers"][2]["variant_of"] = json!(1);
    m["next_pack_number"] = json!(u32::MAX);
    e.open_bytes(&build(&entries(&m))).unwrap();
    commit(&e.st, &e.staging(), &[0, 0, 99], true).unwrap();
    let d = e.st.read().unwrap();
    assert_eq!(d.packs.len(), 2);
    assert!(e.st.status(&precious).unwrap().ready);
    let p = &d.packs[1];
    assert!(validate::check_pack_string("name", &p.name).is_ok(), "{}", p.name);
    assert_eq!((p.publisher.as_str(), p.added_to_whatsapp), (p.name.as_str(), false));
    assert!(p.image_data_version <= VERSION_MAX + 1 && p.created_at <= VERSION_MAX);
    let s = &p.stickers[0];
    assert!(s.title.as_ref().unwrap().starts_with("ab c") && s.title.as_ref().unwrap().chars().count() == TITLE_MAX);
    assert_eq!((&s.accessibility_text, &s.source_url, &s.encode), (&None, &None, &None));
    assert_eq!(s.emojis, ["😂", "👨‍👩‍👧", "1"]);
    assert!(p.stickers.iter().all(|s| s.variant_of.is_none()));
    // The store still works on it: no overflow, no odd names.
    e.st.create_pack(None, false).unwrap();
    e.st.rename_pack(&p.identifier, "ok").unwrap();
    assert!(e.st.status(&p.identifier).unwrap().ready);
}

#[test]
fn shared_pack_ignores_backup_only_fields() {
    let e = env();
    let mut m = manifest("pack", 3);
    m["packs"][0]["stickers"][0]["source_url"] = json!("https://example.com/x");
    m["packs"][0]["stickers"][0]["encode"] = json!({"a": 1});
    m["packs"][0]["image_data_version"] = json!(900);
    e.open_bytes(&build(&entries(&m))).unwrap();
    commit(&e.st, &e.staging(), &[0], true).unwrap();
    let p = e.st.read().unwrap().packs.remove(0);
    assert_ne!(p.identifier, "pack_abc");
    assert_eq!((p.image_data_version, &p.stickers[0].source_url, &p.stickers[0].encode), (1, &None, &None));
}

#[test]
fn invalid_media() {
    let e = env();
    let with = |kind: &str, i: usize, data: &[u8]| {
        let mut v = entries(&manifest(kind, 3));
        v[i].data = data.to_vec();
        build(&v)
    };
    let fake = crate::validate::fixtures::webp_vp8x(512, 512, false, 3000); // right header, no picture
    let stereo = crate::validate::fixtures::opus(2, 3000, 9000);
    let long = crate::validate::fixtures::opus(1, 11_000, 9000);
    for (i, bad) in [(2, &b"RIFFxxxxWEBP"[..]), (2, &fake), (2, ANIM), (2, OPUS), (3, WEBP), (3, &stereo), (3, &long), (3, b""), (1, WEBP)] {
        let f = e.open_bytes(&with("pack", i, bad)).unwrap_err();
        assert_eq!(f.kind, FailKind::Damaged, "{f:?}");
        // The same in a backup costs only that item, and says so (over a size cap it is refused).
        if bad.len() < 100 * 1024 {
            let o = e.open_bytes(&with("backup", i, bad)).unwrap();
            assert_eq!(o["warnings"].as_array().unwrap().len(), 1, "{o}");
            assert_eq!(o["packs"][0]["stickers"].as_array().unwrap().len(), if i == 2 { 2 } else { 3 });
        }
    }
}

#[test]
fn cancel_and_progress() {
    let a = env();
    let id = a.pack("One", 3, false);
    let out = a.at.join("x");
    export_pack(&a.st, &id, &out, 71).unwrap();
    assert_eq!(progress(71), (0, 0), "finished operations are forgotten");
    // A cancel that arrives before the start counts too.
    cancel(72);
    let r = open(&a.st, &out, &a.staging(), 72).unwrap_err();
    assert_eq!(r.kind, FailKind::Cancelled);
    assert!(!a.staging().exists());
    cancel(73);
    assert_eq!(export_backup(&a.st, &a.at.join("y"), 73).unwrap_err().kind, FailKind::Cancelled);
    assert!(!a.at.join("y").exists());
}

#[test]
fn json_calls() {
    let a = env();
    let id = a.pack("One", 3, false);
    let root = a.at.join("store");
    let call = |m: &str, v: Value| crate::dispatch(m, &v).unwrap();
    assert_eq!(call("pack_file_info", json!({}))["ext"], FILE_EXT);
    let out = a.at.join("x");
    assert_eq!(call("pack_file_export", json!({"root": root, "pack": id, "out": out, "token": 5}))["stickers"], 3);
    let o = call("pack_file_open", json!({"root": root, "path": out, "staging": a.staging(), "token": 6}));
    assert_eq!(o["packs"][0]["name"], "One");
    let c = call("pack_file_commit", json!({"root": root, "staging": a.staging(), "select": [0], "replace": false}));
    assert_eq!(c["added"], 1);
    let f = call("pack_file_open", json!({"root": root, "path": root.join("packs.json"), "staging": a.at.join("s2"), "token": 7}));
    assert_eq!(f["fail"]["kind"], "not_ours");
    assert!(crate::dispatch("pack_file_nope", &json!({})).is_err());
}

proptest! {
    #![proptest_config(ProptestConfig::with_cases(96))]

    #[test]
    fn random_bytes_never_panic_or_import(b in proptest::collection::vec(any::<u8>(), 0..2000)) {
        let e = env();
        prop_assert!(e.open_bytes(&b).is_err());
        // Behind a valid first entry they reach the container checks.
        let mut v = build(&[raw(MANIFEST, manifest("pack", 3).to_string().as_bytes())]);
        v.extend(&b);
        prop_assert!(e.open_bytes(&v).is_err());
        prop_assert!(!e.at.join("store").exists());
    }

    #[test]
    fn mutated_files_are_refused_or_still_valid(edits in proptest::collection::vec((any::<prop::sample::Index>(), any::<u8>()), 1..6), dir_only: bool, cut in proptest::option::of(any::<prop::sample::Index>())) {
        let e = env();
        let mut b = build(&entries(&manifest("backup", 3)));
        let dir = u32at(&b, b.len() - 6) as usize;
        for (i, x) in edits {
            let i = if dir_only { dir + i.index(b.len() - dir) } else { i.index(b.len()) };
            b[i] = x;
        }
        if let Some(c) = cut {
            b.truncate(c.index(b.len()));
        }
        if e.open_bytes(&b).is_ok() {
            // Whatever got through left a store the app can use.
            commit(&e.st, &e.staging(), &[0], false).unwrap();
            let p = e.st.read().unwrap().packs.remove(0);
            prop_assert!(e.st.status(&p.identifier).unwrap().issues.iter().all(|i| i.contains("tray")));
        }
    }
}

/// Replacing a pack lets go of its stickers' edit projects: a source nobody names any more goes,
/// one that a sticker elsewhere still uses stays. Restored stickers have no project.
#[test]
fn replacing_a_pack_releases_its_edit_projects() {
    let a = env();
    let one = a.pack("One", 3, false);
    let two = a.pack("Two", 3, false);
    a.project(&one, 0, "src_shared1");
    a.project(&two, 0, "src_shared1");
    a.project(&one, 1, "src_own1");
    a.project(&one, 2, "src_own1");
    assert_eq!(a.sources(), ["src_own1", "src_shared1"]);
    let file = a.at.join("all.zip");
    export_backup(&a.st, &file, 0).unwrap();

    // A failed replace lets go of nothing.
    a.open(&file).unwrap();
    fs::remove_file(a.staging().join("1_1.webp")).unwrap();
    assert!(commit(&a.st, &a.staging(), &[0, 1], true).is_err());
    assert_eq!(a.sources(), ["src_own1", "src_shared1"]);

    let packs = a.st.read().unwrap().packs;
    let at = |id: &str| packs.iter().position(|p| p.identifier == id).unwrap();
    a.open(&file).unwrap();
    assert_eq!(commit(&a.st, &a.staging(), &[at(&one)], true).unwrap().replaced, 1);
    assert_eq!(a.sources(), ["src_shared1"], "Two still uses the shared one");
    let d = a.st.read().unwrap();
    let restored = d.packs.iter().find(|p| p.identifier == one).unwrap();
    assert!(restored.stickers.iter().all(|s| s.project.is_none() && s.source_url.is_some() && s.encode.is_some()));

    a.open(&file).unwrap();
    assert_eq!(commit(&a.st, &a.staging(), &[at(&two)], true).unwrap().replaced, 1);
    assert!(a.sources().is_empty());
}

/// Backups with edit projects.
#[path = "pack_projects_tests.rs"]
mod projects_tests;
