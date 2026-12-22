use super::*;
use crate::store::PackStatus;
use crate::validate::fixtures::*;
use serde_json::json;
use std::cell::Cell;

struct T {
    root: tempfile::TempDir,
    src: tempfile::TempDir,
    st: Store,
    n: Cell<usize>,
}

fn t() -> T {
    let root = tempfile::tempdir().unwrap();
    let st = Store::new(root.path());
    T { root, src: tempfile::tempdir().unwrap(), st, n: Cell::new(0) }
}

impl T {
    fn file(&self, ext: &str, bytes: Vec<u8>) -> String {
        self.n.set(self.n.get() + 1);
        let p = self.src.path().join(format!("f{}.{ext}", self.n.get()));
        fs::write(&p, bytes).unwrap();
        p.to_string_lossy().into_owned()
    }

    fn image(&self, animated: bool) -> String {
        let full = (0, 0, 512, 512, 100);
        let size = 3000 + self.n.get();
        self.file("webp", if animated { webp_anim(&[full, full], size) } else { webp_vp8x(512, 512, false, size) })
    }

    fn new(&self, animated: bool, variants: usize) -> NewSticker {
        NewSticker {
            image_path: self.image(animated),
            sound_path: self.file("opus", opus(1, 4000, 9000)),
            tray_path: Some(self.file("png", png(96, 96, 2000))),
            emojis: vec![],
            title: Some("clip".into()),
            source_url: None,
            variant_image_paths: (0..variants).map(|_| self.image(animated)).collect(),
            max_sound_ms: 10_000,
            encode: None,
            project: None,
            after: None,
        }
    }

    fn source(&self) -> String {
        let d = tempfile::tempdir_in(self.src.path()).unwrap().keep();
        fs::write(d.join("media.mp4"), vec![7u8; 1000]).unwrap();
        d.to_string_lossy().into_owned()
    }

    fn with_source(&self, mut s: NewSticker, start: f64) -> NewSticker {
        s.project = Some(NewProject { source_dir: Some(self.source()), source_id: None, settings: json!({"start_s": start}) });
        s
    }

    fn sharing(&self, mut s: NewSticker, id: &str) -> NewSticker {
        s.project = Some(NewProject { source_dir: None, source_id: Some(id.into()), settings: json!({"start_s": 9.0}) });
        s
    }

    fn pack(&self, id: &str) -> Pack {
        self.st.read().unwrap().packs.into_iter().find(|p| p.identifier == id).unwrap()
    }

    fn status(&self, id: &str) -> PackStatus {
        self.st.status(id).unwrap()
    }

    fn sources(&self) -> usize {
        fs::read_dir(self.root.path().join("sources")).map(|d| d.count()).unwrap_or(0)
    }

    /// Exactly the files the pack names are on disk.
    fn assert_clean(&self, id: &str) {
        let p = self.pack(id);
        let mut want: Vec<String> = p.stickers.iter().flat_map(|s| std::iter::once(s.image_file.clone()).chain(s.sound_file.clone())).collect();
        want.extend(p.tray_image_file.clone());
        let mut have: Vec<String> = fs::read_dir(self.st.pack_dir(id)).unwrap().map(|e| e.unwrap().file_name().into_string().unwrap()).collect();
        want.sort();
        have.sort();
        assert_eq!(have, want);
    }
}

#[test]
fn replace_keeps_place_and_id_with_new_files() {
    let t = t();
    let id = t.st.create_pack(None, true).unwrap().identifier;
    let a = t.st.add_sticker(&id, &t.with_source(t.new(true, 2), 1.0)).unwrap();
    t.st.set_emojis(&id, &a.sticker_id, &["🔥".into()]).unwrap();
    let before = t.pack(&id);
    let r = t.st.replace_sticker(&id, &a.sticker_id, &id, &t.sharing(t.new(true, 2), a.source_id.as_ref().unwrap())).unwrap();
    let after = t.pack(&id);
    assert_eq!(r.pack, after);
    assert_eq!((r.sticker_id.as_str(), r.variants_added), (a.sticker_id.as_str(), 2));
    assert_eq!(after.image_data_version, before.image_data_version + 1);
    assert_eq!(after.stickers.len(), 3);
    for (o, n) in before.stickers.iter().zip(&after.stickers) {
        assert_eq!((&o.id, &o.variant_of, &o.emojis), (&n.id, &n.variant_of, &n.emojis));
        assert_ne!(o.image_file, n.image_file);
        assert_ne!(o.sound_file, n.sound_file);
        assert_eq!(n.project.as_ref().unwrap().settings["start_s"], 9.0);
    }
    assert_eq!(after.stickers[0].emojis, vec!["🔥".to_string()]);
    assert_eq!(after.stickers[0].created_at, before.stickers[0].created_at);
    assert_ne!(after.tray_image_file, before.tray_image_file, "the first sticker is the icon");
    assert!(t.status(&id).ready, "{:?}", t.status(&id).issues);
    assert_eq!(t.sources(), 1);
    t.assert_clean(&id);

    // A sticker in the middle: neighbours and the icon stay as they were.
    let b = t.st.add_sticker(&id, &t.new(true, 0)).unwrap();
    let c = t.st.add_sticker(&id, &t.new(true, 0)).unwrap();
    let r = t.st.replace_sticker(&id, &b.sticker_id, &id, &t.new(true, 0)).unwrap();
    let pos = |p: &Pack| p.stickers.iter().map(|s| s.id.clone()).collect::<Vec<_>>();
    assert_eq!(pos(&r.pack), pos(&c.pack));
    assert_eq!(r.pack.tray_image_file, c.pack.tray_image_file);
    t.assert_clean(&id);
}

#[test]
fn failed_replace_leaves_everything_as_it_was() {
    let t = t();
    let id = t.st.create_pack(None, false).unwrap().identifier;
    let a = t.st.add_sticker(&id, &t.with_source(t.new(false, 2), 1.0)).unwrap();
    let still = t.st.create_pack(None, true).unwrap().identifier;
    let json = || fs::read(t.root.path().join("packs.json")).unwrap();
    let before = json();
    let check = |what: &str| {
        assert_eq!(json(), before, "{what}");
        t.assert_clean(&id);
        assert_eq!(t.sources(), 1, "{what}");
    };

    // Writing packs.json fails after all the files were moved in.
    let block = t.root.path().join("packs.json.tmp");
    fs::create_dir(&block).unwrap();
    assert!(t.st.replace_sticker(&id, &a.sticker_id, &id, &t.with_source(t.new(false, 2), 2.0)).is_err());
    fs::remove_dir(&block).unwrap();
    check("packs.json not writable");

    let mut bad = t.with_source(t.new(false, 2), 2.0);
    bad.image_path = t.file("webp", vec![1, 2, 3]);
    assert!(t.st.replace_sticker(&id, &a.sticker_id, &id, &bad).is_err());
    check("bad image");
    // Wrong kind for the pack.
    assert!(t.st.replace_sticker(&id, &a.sticker_id, &id, &t.new(true, 0)).is_err());
    assert!(t.st.replace_sticker(&id, &a.sticker_id, &still, &t.new(false, 0)).is_err());
    check("wrong kind");
    assert!(t.st.replace_sticker(&id, "s_nope", &id, &t.with_source(t.new(false, 0), 2.0)).is_err());
    check("no such sticker");

    // In WhatsApp, a replace that would lose fillers and drop below 3 is refused too.
    t.st.set_added(&id, true).unwrap();
    let before = json();
    assert!(t.st.replace_sticker(&id, &a.sticker_id, &id, &t.new(false, 1)).unwrap_err().contains("at least 3"));
    assert_eq!(json(), before);
    t.assert_clean(&id);
}

#[test]
fn kind_change_moves_to_the_other_pack() {
    let t = t();
    let an = t.st.create_pack(None, true).unwrap().identifier;
    let st = t.st.create_pack(None, false).unwrap().identifier;
    let a = t.st.add_sticker(&an, &t.with_source(t.new(true, 2), 1.0)).unwrap();
    // In WhatsApp with 3 stickers: it can't leave.
    t.st.set_added(&an, true).unwrap();
    assert!(t.st.replace_sticker(&an, &a.sticker_id, &st, &t.new(false, 2)).unwrap_err().contains("at least 3"));
    t.assert_clean(&an);
    t.st.set_added(&an, false).unwrap();
    let r = t.st.replace_sticker(&an, &a.sticker_id, &st, &t.sharing(t.new(false, 2), a.source_id.as_ref().unwrap())).unwrap();
    assert_eq!((r.pack.identifier.as_str(), r.pack.stickers.len(), r.variants_added), (st.as_str(), 3, 2));
    assert_eq!(r.sticker_id, a.sticker_id);
    assert!(t.pack(&an).stickers.is_empty(), "its fillers go with it");
    assert!(t.status(&st).ready);
    assert_eq!(t.sources(), 1);
    t.assert_clean(&an);
    t.assert_clean(&st);
}

#[test]
fn a_shared_source_lives_as_long_as_its_last_sticker() {
    let t = t();
    let p = t.st.create_pack(None, false).unwrap().identifier;
    let q = t.st.create_pack(None, false).unwrap().identifier;
    let a = t.st.add_sticker(&p, &t.with_source(t.new(false, 0), 1.0)).unwrap();
    let src = a.source_id.clone().unwrap();
    let b = t.st.add_sticker(&p, &t.sharing(t.new(false, 1), &src)).unwrap(); // + a filler
    let c = t.st.add_sticker(&q, &t.sharing(t.new(false, 0), &src)).unwrap();
    assert_eq!((b.pack.stickers.len(), t.sources()), (3, 1));
    assert_eq!(t.st.projects_usage().unwrap(), ProjectsUsage { bytes: 1000, sources: 1, stickers: 3 });

    t.st.delete_sticker(&p, &a.sticker_id).unwrap();
    assert!(t.st.source_dir(&src).is_some());
    t.st.delete_pack(&p).unwrap();
    assert!(t.st.source_dir(&src).is_some());
    // An edit that brings its own source lets go of the old one.
    let e = t.st.replace_sticker(&q, &c.sticker_id, &q, &t.with_source(t.new(false, 0), 3.0)).unwrap();
    assert!(t.st.source_dir(&src).is_none());
    assert_eq!(t.sources(), 1);
    // A source that's gone doesn't stop the save, the sticker just isn't editable.
    let g = t.st.add_sticker(&q, &t.sharing(t.new(false, 0), &src)).unwrap();
    assert!(g.source_id.is_none() && g.warnings.iter().any(|w| w.contains("can't be edited")));
    t.st.delete_sticker(&q, &e.sticker_id).unwrap();
    assert_eq!(t.sources(), 0);
}

#[test]
fn an_evicted_filler_lets_go_of_its_source() {
    let t = t();
    let p = t.st.create_pack(None, false).unwrap().identifier;
    let a = t.st.add_sticker(&p, &t.with_source(t.new(false, 2), 1.0)).unwrap();
    for _ in 0..2 {
        t.st.add_sticker(&p, &t.new(false, 0)).unwrap();
        assert_eq!(t.sources(), 1);
    }
    t.st.delete_sticker(&p, &a.sticker_id).unwrap();
    assert_eq!(t.sources(), 0);
}

#[test]
fn clearing_projects_keeps_the_stickers() {
    let t = t();
    let p = t.st.create_pack(None, false).unwrap().identifier;
    t.st.add_sticker(&p, &t.with_source(t.new(false, 2), 1.0)).unwrap();
    let v = t.pack(&p).image_data_version;
    assert_eq!(t.st.clear_projects().unwrap(), 1000);
    let k = t.pack(&p);
    assert!(k.stickers.len() == 3 && k.stickers.iter().all(|s| s.project.is_none()));
    assert_eq!(k.image_data_version, v, "nothing changed for WhatsApp");
    assert_eq!(t.sources(), 0);
    assert!(t.status(&p).ready);
}

/// "Save both" needs two places: fillers give way, real stickers don't.
#[test]
fn room_for_both_versions() {
    let t = t();
    let p = t.st.create_pack(None, false).unwrap().identifier;
    assert_eq!(t.status(&p).free, 30);
    // Both into an empty pack need one filler, made from the second.
    let a = t.st.add_sticker(&p, &t.with_source(t.new(false, 0), 1.0)).unwrap();
    let b = t.st.add_sticker(&p, &t.sharing(t.new(false, 1), a.source_id.as_ref().unwrap())).unwrap();
    assert_eq!((b.pack.stickers.len(), b.variants_added, t.status(&p).free), (3, 1, 28));
    assert_eq!((&b.pack.stickers[0].id, &b.pack.stickers[1].id), (&a.sticker_id, &b.sticker_id));
    assert!(t.status(&p).ready);
    for left in (0..28).rev() {
        t.st.add_sticker(&p, &t.new(false, 0)).unwrap();
        assert_eq!(t.status(&p).free, left);
    }
    assert_eq!(t.pack(&p).stickers.len(), 30);
    assert!(t.st.add_sticker(&p, &t.new(false, 0)).unwrap_err().contains("full"));
    t.assert_clean(&p);

    let mut k = t.pack(&p);
    k.stickers[4].variant_of = Some("x".into());
    assert_eq!(room(&k), 1, "a full pack with a filler takes one more");
}

#[test]
fn move_and_emoji() {
    let t = t();
    let p = t.st.create_pack(None, false).unwrap().identifier;
    let q = t.st.create_pack(None, false).unwrap().identifier;
    let anim = t.st.create_pack(None, true).unwrap().identifier;
    let a = t.st.add_sticker(&p, &t.with_source(t.new(false, 2), 1.0)).unwrap();
    let k = t.st.set_emojis(&p, &a.sticker_id, &["😂".into(), "🔥".into()]).unwrap();
    assert_eq!(k.stickers[1].emojis, ["😂", "🔥", "🔁"]);
    assert!(t.st.set_emojis(&p, &a.sticker_id, &[]).is_err());

    assert!(t.st.move_sticker(&p, &a.sticker_id, &p).is_err());
    assert!(t.st.move_sticker(&p, &a.sticker_id, &anim).unwrap_err().contains("same kind"));
    let filler = k.stickers[1].id.clone();
    assert!(t.st.move_sticker(&p, &filler, &q).unwrap_err().contains("filler"));
    t.st.set_added(&p, true).unwrap();
    assert!(t.st.move_sticker(&p, &a.sticker_id, &q).unwrap_err().contains("at least 3"));
    t.st.set_added(&p, false).unwrap();
    t.assert_clean(&p);

    // Into an empty pack the fillers come along, so it stays ready.
    let m = t.st.move_sticker(&p, &a.sticker_id, &q).unwrap();
    assert_eq!((m.stickers.len(), m.stickers[0].id.as_str()), (3, a.sticker_id.as_str()));
    assert!(t.status(&q).ready, "{:?}", t.status(&q).issues);
    assert!(t.pack(&p).stickers.is_empty());
    assert_eq!(t.sources(), 1);
    // Into a pack with 3 real ones they don't.
    for _ in 0..3 {
        t.st.add_sticker(&p, &t.new(false, 0)).unwrap();
    }
    assert_eq!(t.st.move_sticker(&q, &a.sticker_id, &p).unwrap().stickers.len(), 4);
    assert!(t.pack(&q).stickers.is_empty());
    t.assert_clean(&p);
    t.assert_clean(&q);
}

#[test]
fn packs_from_before_edit_projects_load_unchanged() {
    let old = include_str!("../tests/fixtures/packs_before_edit.json");
    for fixture in [old, include_str!("../tests/fixtures/packs_before_animated.json")] {
        let d: StoreData = serde_json::from_str(fixture).unwrap();
        assert!(d.packs.iter().flat_map(|p| &p.stickers).all(|s| s.project.is_none()));
    }
    let root = tempfile::tempdir().unwrap();
    fs::write(root.path().join("packs.json"), old).unwrap();
    let st = Store::new(root.path());
    // Any change writes the whole file back: nothing else may differ.
    st.set_added("pack_a1", true).unwrap();
    let now: Value = serde_json::from_slice(&fs::read(root.path().join("packs.json")).unwrap()).unwrap();
    let mut want: Value = serde_json::from_str(old).unwrap();
    // The forced publisher of old packs is replaced on load (see store.rs), which is a change for WhatsApp.
    want["packs"][0]["publisher"] = json!("Reels");
    want["packs"][0]["image_data_version"] = now["packs"][0]["image_data_version"].clone();
    // Fields added on main since the fixture was taken may appear, but every old value stays.
    fn subset(want: &mut Value, now: &Value, path: String) {
        match (want, now) {
            (Value::Object(w), Value::Object(n)) => w.iter_mut().for_each(|(k, v)| subset(v, n.get(k).unwrap_or(&Value::Null), format!("{path}.{k}"))),
            (Value::Array(w), Value::Array(n)) => {
                assert_eq!(w.len(), n.len(), "{path}");
                w.iter_mut().zip(n).enumerate().for_each(|(i, (w, n))| subset(w, n, format!("{path}[{i}]")))
            }
            (w, n) => assert_eq!(w, n, "{path}"),
        }
    }
    subset(&mut want, &now, String::new());
    assert!(!now.to_string().contains("\"project\""));
}

#[test]
fn a_damaged_or_hostile_project_costs_only_the_project() {
    let root = tempfile::tempdir().unwrap();
    let victim = root.path().join("victim");
    fs::create_dir_all(&victim).unwrap();
    let st = Store::new(root.path());
    for bad in [json!(5), json!({}), json!({"source": 3}), json!({"source": "../victim"}), json!({"source": "src_../../victim"}), json!({"source": "src_"})] {
        let mut d: Value = serde_json::from_str(include_str!("../tests/fixtures/packs_before_edit.json")).unwrap();
        d["packs"][0]["stickers"][0]["project"] = bad.clone();
        fs::write(root.path().join("packs.json"), d.to_string()).unwrap();
        assert!(st.read().unwrap().packs[0].stickers[0].project.is_none(), "{bad}");
        st.clear_projects().unwrap();
        assert!(victim.exists());
    }
    for id in ["", "src_", "src_A", "src_a/b", "src_..", "../src_a", "victim"] {
        assert!(!valid_source_id(id) && st.source_dir(id).is_none(), "{id}");
    }
    // Unknown things under sources/ are left alone.
    fs::create_dir_all(root.path().join("sources/other")).unwrap();
    fs::create_dir_all(root.path().join("sources/src_orphan")).unwrap();
    st.clear_projects().unwrap();
    assert!(root.path().join("sources/other").exists() && !root.path().join("sources/src_orphan").exists());
}

/// Keeping the old sticker next to the one with its background back.
#[test]
fn a_second_version_goes_right_after_the_first() {
    let t = t();
    let p = t.st.create_pack(None, true).unwrap().identifier;
    let a = t.st.add_sticker(&p, &t.with_source(t.new(true, 2), 1.0)).unwrap();
    let mut n = t.sharing(t.new(true, 0), a.source_id.as_ref().unwrap());
    n.after = Some(a.sticker_id.clone());
    let b = t.st.add_sticker(&p, &n).unwrap();
    let ids: Vec<_> = b.pack.stickers.iter().map(|s| s.id.as_str()).collect();
    assert_eq!((ids.len(), ids[0], ids[1]), (3, a.sticker_id.as_str(), b.sticker_id.as_str()));
    let c = t.st.add_sticker(&p, &t.new(true, 0)).unwrap();
    assert_eq!(c.pack.stickers[2].id, c.sticker_id);
    let mut n = t.new(true, 0);
    n.after = Some(a.sticker_id.clone());
    let d = t.st.add_sticker(&p, &n).unwrap();
    assert_eq!(d.pack.stickers[1].id, d.sticker_id);
    assert_eq!(t.sources(), 1);
    t.assert_clean(&p);
}

/// Editing a filler gives a sticker of its own; the one it copied and the other filler stay.
#[test]
fn an_edited_filler_becomes_its_own_sticker() {
    let t = t();
    let id = t.st.create_pack(None, true).unwrap().identifier;
    let a = t.st.add_sticker(&id, &t.with_source(t.new(true, 2), 1.0)).unwrap();
    t.st.set_emojis(&id, &a.sticker_id, &["🔥".into()]).unwrap();
    let before = t.pack(&id);
    let filler = before.stickers[1].id.clone();
    let r = t.st.replace_sticker(&id, &filler, &id, &t.sharing(t.new(true, 0), a.source_id.as_ref().unwrap())).unwrap();
    let after = r.pack;
    assert_eq!((&after.stickers[0], &after.stickers[2]), (&before.stickers[0], &before.stickers[2]));
    assert_eq!(after.tray_image_file, before.tray_image_file);
    let own = &after.stickers[1];
    assert_eq!((&own.id, &own.variant_of), (&filler, &None));
    assert_eq!(own.emojis, vec!["🔥".to_string()], "the original's, without the filler mark");
    assert_ne!(own.image_file, before.stickers[1].image_file);
    assert!(t.status(&id).ready);
    t.assert_clean(&id);

    // Later edits of the original leave it alone, and a new sticker takes the other filler's place.
    t.st.replace_sticker(&id, &a.sticker_id, &id, &t.new(true, 1)).unwrap();
    assert_eq!(&t.pack(&id).stickers[1], own);
    let k = t.st.add_sticker(&id, &t.new(true, 0)).unwrap().pack;
    assert_eq!((k.stickers.len(), k.stickers.iter().filter(|s| s.variant_of.is_some()).count()), (3, 0));
    t.assert_clean(&id);
}

/// The same when the edit changes its kind, so it goes to another pack.
#[test]
fn a_filler_edited_into_the_other_kind_moves_alone() {
    let t = t();
    let id = t.st.create_pack(None, true).unwrap().identifier;
    let still = t.st.create_pack(None, false).unwrap().identifier;
    let a = t.st.add_sticker(&id, &t.new(true, 2)).unwrap();
    t.st.set_emojis(&id, &a.sticker_id, &["🔥".into()]).unwrap();
    let filler = t.pack(&id).stickers[1].id.clone();
    t.st.replace_sticker(&id, &filler, &still, &t.new(false, 0)).unwrap();
    assert_eq!(t.pack(&id).stickers.len(), 2, "the original and its other filler stay");
    let moved = &t.pack(&still).stickers[0];
    assert_eq!((&moved.variant_of, &moved.emojis), (&None, &vec!["🔥".to_string()]));
    t.assert_clean(&id);
    t.assert_clean(&still);
}

#[test]
fn emojis_for_several_stickers_at_once() {
    let t = t();
    let id = t.st.create_pack(None, true).unwrap().identifier;
    let a = t.st.add_sticker(&id, &t.new(true, 1)).unwrap().sticker_id; // + a filler
    let b = t.st.add_sticker(&id, &t.new(true, 0)).unwrap().sticker_id;
    let before = t.pack(&id);
    let laugh = ["😂".to_string()];
    assert!(t.st.set_emojis_all(&id, &[a.clone(), "s_nope".into()], &laugh).is_err());
    assert_eq!(t.pack(&id), before, "all or none");
    let k = t.st.set_emojis_all(&id, &[a.clone(), b.clone()], &laugh).unwrap();
    assert_eq!(k.image_data_version, before.image_data_version + 1);
    for s in &k.stickers {
        let want: Vec<String> = if s.variant_of.is_some() { vec!["😂".into(), "🔁".into()] } else { laugh.to_vec() };
        assert_eq!(s.emojis, want);
    }
}
