use super::*;

const MP4: &[u8] = include_bytes!("../tests/fixtures/source_media.mp4");
const M4A: &[u8] = include_bytes!("../tests/fixtures/source_sound.m4a");

/// What the app's editor writes; a test there keeps this file in step with `EditSettings`.
fn settings(kind: &str) -> Value {
    let all: Value = serde_json::from_str(include_str!("../tests/fixtures/edit_settings.json")).unwrap();
    all[kind].clone()
}

impl Env {
    fn source(&self, id: &str, files: &[(&str, &[u8])]) {
        let dir = self.at.join("store/sources").join(id);
        fs::create_dir_all(&dir).unwrap();
        for (n, b) in files {
            fs::write(dir.join(n), b).unwrap();
        }
    }

    fn set_project(&self, pack: &str, i: usize, source: &str, settings: Value) {
        self.st
            .edit(|d| {
                let p = d.packs.iter_mut().find(|p| p.identifier == pack).unwrap();
                p.stickers[i].project = serde_json::from_value(json!({"source": source, "settings": settings})).unwrap();
                Ok(())
            })
            .unwrap();
    }

    fn import(&self, file: &Path, select: &[usize], replace: bool) -> (Value, Result<CommitResult, String>) {
        let o = self.open(file).unwrap();
        let r = super::super::commit(&self.st, &self.staging(), select, replace, &shown_settings(&o));
        (o, r)
    }

    fn project_of(&self, pack: usize, i: usize) -> Option<edits::ProjectRef> {
        self.st.read().unwrap().packs[pack].stickers[i].project.clone()
    }
}

/// What the app hands back after parsing them.
fn shown_settings(o: &Value) -> HashMap<String, Value> {
    let mut m = HashMap::new();
    for (pi, p) in o["packs"].as_array().unwrap().iter().enumerate() {
        for (si, s) in p["stickers"].as_array().unwrap().iter().enumerate() {
            if !s["project"].is_null() {
                m.insert(format!("{pi}/{si}"), s["project"]["settings"].clone());
            }
        }
    }
    m
}

fn warnings(o: &Value) -> Vec<String> {
    serde_json::from_value(o["warnings"].clone()).unwrap()
}

/// Two packs: a video shared by two stickers of "One" and one of "Two"; a photo batch in "Two".
fn full() -> (Env, [String; 2]) {
    let e = env();
    let ids = [e.pack("One", 3, false), e.pack("Two", 3, false)];
    e.source("src_vid", &[("media.mp4", MP4)]);
    e.set_project(&ids[0], 0, "src_vid", settings("video"));
    // Right before its first use: a source no sticker names goes with the next change.
    e.source("src_pics", &[("photo_0.webp", WEBP), ("photo_3.webp", WEBP), ("photo_7.webp", WEBP), ("sound.m4a", M4A)]);
    e.set_project(&ids[1], 1, "src_pics", settings("photo"));
    e.set_project(&ids[0], 1, "src_vid", settings("video"));
    e.set_project(&ids[1], 0, "src_vid", settings("video"));
    e.set_project(&ids[1], 2, "src_pics", settings("silent_photo"));
    (e, ids)
}

fn backup(e: &Env) -> (PathBuf, ExportResult) {
    let out = e.at.join("full");
    let r = super::super::export_backup(&e.st, &out, true, 0).unwrap();
    (out, r)
}

fn has(b: &[u8], s: &[u8]) -> usize {
    b.windows(s.len()).filter(|w| *w == s).count()
}

#[test]
fn round_trip_with_shared_sources() {
    let (a, ids) = full();
    let sizes = backup_sizes(&a.st).unwrap();
    let (out, r) = backup(&a);
    assert_eq!((r.stickers, r.editable, r.not_editable, r.warnings.len()), (6, 5, 0, 0), "{:?}", r.warnings);
    // The size shown before is what the videos take; the shared one counts once, and the photo no
    // sticker uses (7) stays out.
    assert_eq!(sizes.projects_bytes, (MP4.len() + 2 * WEBP.len() + M4A.len()) as u64);
    assert_eq!((sizes.editable, sizes.left_out), (5, 0));
    let plain = a.at.join("plain");
    let small = export_backup(&a.st, &plain, 0).unwrap();
    assert!(r.bytes - small.bytes >= sizes.projects_bytes && r.bytes - small.bytes < sizes.projects_bytes + 6000);
    let bytes = fs::read(&out).unwrap();
    assert_eq!(has(&bytes, &MP4[MP4.len() - 64..]), 1, "a shared source is written once");

    let b = env();
    let (o, c) = b.import(&out, &[0, 1], false);
    assert_eq!((c.unwrap().added, warnings(&o).len()), (2, 0));
    let p = |i, j| b.project_of(i, j).unwrap();
    assert_eq!(p(0, 0).source, p(0, 1).source);
    assert_eq!(p(0, 0).source, p(1, 0).source, "shared across packs too");
    assert_eq!(p(1, 1).source, p(1, 2).source);
    assert_eq!((p(0, 0).settings, p(1, 1).settings, p(1, 2).settings), (settings("video"), settings("photo"), settings("silent_photo")));
    assert!(b.project_of(0, 2).is_none());
    assert_eq!(b.sources().len(), 2);
    assert!(!b.sources().iter().any(|s| s == "src_vid" || s == "src_pics"), "ids are made here");
    let file = |s: &str, n: &str| fs::read(b.st.source_dir(s).unwrap().join(n)).unwrap();
    assert_eq!(file(&p(0, 0).source, "media.mp4"), MP4);
    assert_eq!((file(&p(1, 1).source, "photo_3.webp").as_slice(), file(&p(1, 1).source, "sound.m4a").as_slice()), (WEBP, M4A));
    assert_eq!(fs::read_dir(b.st.source_dir(&p(1, 1).source).unwrap()).unwrap().count(), 3);
    // The sweep after later changes keeps them while a sticker needs them, and no longer.
    b.st.rename_pack(&ids[0], "x").unwrap();
    assert_eq!(b.sources().len(), 2);
    b.st.delete_pack(&ids[1]).unwrap();
    assert_eq!(b.sources(), [p(0, 0).source]);

    // Only one of the packs: its sources alone.
    let c = env();
    c.import(&out, &[0], false).1.unwrap();
    assert_eq!(c.sources().len(), 1);
}

#[test]
fn version_goes_up_only_with_projects() {
    let (a, ids) = full();
    let version = |p: &Path| read_manifest(&mut File::open(p).unwrap(), u64::MAX).unwrap().version;
    let (with, without, shared) = (backup(&a).0, a.at.join("w"), a.at.join("s"));
    export_backup(&a.st, &without, 0).unwrap();
    export_pack(&a.st, &ids[0], &shared, 0).unwrap();
    assert_eq!((version(&with), version(&without), version(&shared)), (2, 1, 1));
    let plain = env();
    plain.pack("x", 1, false);
    assert_eq!(version(&backup(&plain).0), 1, "no projects there are, no version 2");
}

#[test]
fn option_off_leaves_them_out() {
    let (a, _) = full();
    let out = a.at.join("w");
    let r = export_backup(&a.st, &out, 0).unwrap();
    assert_eq!((r.editable, r.not_editable, r.warnings.len()), (0, 5, 0));
    let bytes = fs::read(&out).unwrap();
    for s in [&b"project"[..], b"sources", b"start_s", b"src_", &MP4[MP4.len() - 64..], &M4A[M4A.len() - 64..]] {
        assert_eq!(has(&bytes, s), 0);
    }
    let (o, _) = a.import(&out, &[], true);
    assert_eq!((o["packs"][0]["editable_here"].as_u64(), o["packs"][1]["editable_here"].as_u64()), (Some(2), Some(3)));
    assert!(shown_settings(&o).is_empty());
}

#[test]
fn a_shared_pack_never_has_them() {
    let (a, ids) = full();
    // Through the app's own call, even when asked for them.
    for id in &ids {
        let out = a.at.join("s");
        let args = json!({"root": a.at.join("store"), "pack": id, "out": out, "token": 0, "projects": true});
        assert_eq!(crate::dispatch("pack_file_export", &args).unwrap()["editable"], 0);
        let bytes = fs::read(&out).unwrap();
        for s in [&b"project"[..], b"sources", b"settings", b"start_s", b"origin_s", b"crop", b"src_", b"media.mp4", b"photo_", b"ftyp", &MP4[MP4.len() - 64..], &M4A[M4A.len() - 64..]] {
            assert_eq!(has(&bytes, s), 0, "shared file gives away {:?}", String::from_utf8_lossy(s));
        }
        let (m, zip) = open_checked(&out).unwrap();
        assert!(m.sources.is_empty() && zip.entries.keys().all(|k| k.starts_with("p0/")));
    }
}

/// A version 2 backup of one pack of 3; [f] changes its manifest and entries (the last ones are
/// the source's).
fn crafted(kind: &str, f: impl Fn(&mut Value, &mut Vec<Raw>)) -> Vec<u8> {
    let mut m = manifest(kind, 3);
    m["version"] = json!(2);
    m["sources"] = json!([
        {"files": [{"as": "media.mp4", "file": "projects/0/media.mp4"}]},
        {"files": [{"as": "photo_3.webp", "file": "projects/1/a"}, {"as": "sound.m4a", "file": "projects/1/b"}]},
    ]);
    m["packs"][0]["stickers"][0]["project"] = json!({"source": 0, "settings": settings("video")});
    m["packs"][0]["stickers"][1]["project"] = json!({"source": 1, "settings": settings("photo")});
    let mut v = entries(&m);
    v.extend([raw("projects/0/media.mp4", MP4), raw("projects/1/a", WEBP), raw("projects/1/b", M4A)]);
    f(&mut m, &mut v);
    v[0].data = m.to_string().into_bytes();
    build(&v)
}

/// Everything but the named stickers' projects survives, with one warning for each.
fn loses(what: &str, b: &[u8], lost: &[usize]) {
    let e = env();
    let p = e.at.join("in");
    fs::write(&p, b).unwrap();
    let (o, r) = e.import(&p, &[0], false);
    assert_eq!(r.unwrap().added, 1, "{what}");
    assert_eq!(warnings(&o).len(), lost.len(), "{what}: {:?}", warnings(&o));
    assert!(warnings(&o).iter().all(|w| w.contains("can't be edited after the restore")), "{what}: {:?}", warnings(&o));
    for i in 0..3 {
        assert_eq!(e.project_of(0, i).is_some(), i < 2 && !lost.contains(&i), "{what}: sticker {i}");
    }
    assert_eq!(e.sources().len(), 2 - lost.len(), "{what}");
    assert!(e.st.status("pack_abc").unwrap().ready, "{what}");
    // Nothing but the app's own names, wherever it was unpacked.
    for d in fs::read_dir(e.at.join("store/sources")).into_iter().flatten().flatten() {
        assert!(edits::valid_source_id(&d.file_name().to_string_lossy()));
        assert!(fs::read_dir(d.path()).unwrap().flatten().all(|f| Role::parse(&f.file_name().to_string_lossy()).is_some()));
    }
}

#[test]
fn bad_sources_cost_only_their_project() {
    const VIDEO: usize = 8;
    loses("untouched", &crafted("backup", |_, _| {}), &[]);
    loses("missing", &crafted("backup", |_, v| drop(v.remove(VIDEO))), &[0]);
    loses("missing sound", &crafted("backup", |_, v| drop(v.pop())), &[1]);
    let with = |b: &[u8]| crafted("backup", |_, v| v[VIDEO].data = b.to_vec());
    let playlist = b"#EXTM3U\n#EXT-X-TARGETDURATION:9\n#EXTINF:9,\nfile:///data/data/x/packs.json\n";
    let mut no_moov = MP4.to_vec();
    let at = no_moov.windows(4).position(|w| w == b"moov").unwrap();
    no_moov[at..at + 4].copy_from_slice(b"free");
    let mut long = MP4.to_vec();
    let at = long.windows(4).position(|w| w == b"mvhd").unwrap();
    long[at + 20..at + 24].copy_from_slice(&4_000_000_000u32.to_be_bytes());
    let mut wide = MP4.to_vec();
    let at = wide.windows(4).position(|w| w == b"tkhd").unwrap();
    wide[at + 80..at + 82].copy_from_slice(&16_000u16.to_be_bytes());
    for (what, b) in [
        ("empty", &b""[..]), ("playlist", playlist), ("picture", WEBP), ("cut short", &MP4[..MP4.len() - 9]),
        ("first box only", &MP4[..32]), ("no moov", &no_moov), ("minutes long", &long), ("16000 px wide", &wide),
    ] {
        loses(what, &with(b), &[0]);
    }
    loses("a video without a picture track", &with(M4A), &[]);
    loses("video as photo", &crafted("backup", |_, v| v[9].data = MP4.to_vec()), &[1]);
    loses("animated photo", &crafted("backup", |_, v| v[9].data = ANIM.to_vec()), &[1]);
    loses("video as sound", &crafted("backup", |_, v| v[10].data = MP4.to_vec()), &[1]);
    loses("sound too big", &crafted("backup", |_, v| v[10].data.resize(5 << 20, 0)), &[1]);
    // A flipped byte in the video: only the checksum can tell.
    let mut b = crafted("backup", |_, _| {});
    let at = b.windows(64).position(|w| w == &MP4[MP4.len() - 64..]).unwrap();
    b[at] ^= 0x55;
    loses("checksum", &b, &[0]);
}

#[test]
fn tampered_projects() {
    let case = |f: &dyn Fn(&mut Value)| crafted("backup", |m, _| f(m));
    let project = |i: usize, p: Value| case(&move |m| m["packs"][0]["stickers"][i]["project"] = p.clone());
    let set = |k: &str, v: Value| {
        let mut s = settings("photo");
        s[k] = v;
        project(1, json!({"source": 1, "settings": s}))
    };
    for name in ["../../packs.json", "photo_3.webp/../x", "/etc/passwd", "photo_03.webp", "photo_3.jpg", "photo_+3.webp", "media.mp4", ""] {
        loses(name, &set("photo", json!(name)), &[1]);
    }
    loses("another photo", &set("photo", json!("photo_4.webp")), &[1]);
    loses("number for a name", &set("photo", json!(7)), &[1]);
    loses("kind and photo disagree", &set("kind", json!("video")), &[1]);
    loses("big settings", &set("crop", json!("x".repeat(5000))), &[1]);
    loses("source out of range", &project(1, json!({"source": 99, "settings": settings("photo")})), &[1]);
    loses("someone else's source", &project(1, json!({"source": 0, "settings": settings("photo")})), &[1]);
    loses("settings as text", &project(1, json!({"source": 1, "settings": "{}"})), &[1]);
    loses("role unknown", &case(&|m| m["sources"][0]["files"][0]["as"] = json!("../media.mp4")), &[0]);
    // A sticker's picture offered as the video as well.
    let twice = crafted("backup", |m, v| {
        m["sources"][0]["files"][0]["file"] = json!("p0/s0.webp");
        v.remove(8);
    });
    loses("used twice", &twice, &[0]);

    // A project that doesn't parse is no project.
    let e = env();
    let o = e.open_bytes(&project(1, json!({"source": "src_x", "settings": {}}))).unwrap();
    assert!(o["packs"][0]["stickers"][1]["project"].is_null());
    // Files nobody lists, projects in a shared pack or under version 1: not what the app writes.
    refused(&e, &crafted("backup", |_, v| v.push(raw("projects/9/media.mp4", MP4))), FailKind::Damaged, "doesn't list");
    refused(&e, &crafted("pack", |_, _| {}), FailKind::Damaged, "doesn't list");
    refused(&e, &crafted("backup", |m, _| m["version"] = json!(1)), FailKind::Damaged, "doesn't list");
    let mut m = manifest("pack", 3);
    m["version"] = json!(2);
    m["packs"][0]["stickers"][0]["project"] = json!({"source": 0, "settings": settings("video")});
    let o = e.open_bytes(&build(&entries(&m))).unwrap();
    assert!(shown_settings(&o).is_empty());
}

/// The app decides on the settings; the core stores a project only for the files it checked.
#[test]
fn commit_takes_only_settings_that_fit() {
    let e = env();
    let o = e.open_bytes(&crafted("backup", |_, _| {})).unwrap();
    let mut s = shown_settings(&o);
    s.remove("0/0");
    s.insert("0/1".into(), settings("silent_photo"));
    s.insert("0/2".into(), settings("video"));
    super::super::commit(&e.st, &e.staging(), &[0], false, &s).unwrap();
    assert!((0..3).all(|i| e.project_of(0, i).is_none()));
    assert!(e.sources().is_empty());
}

#[test]
fn damaged_sources_are_named_when_backing_up() {
    let (a, ids) = full();
    let dir = a.at.join("store/sources");
    fs::write(dir.join("src_vid/media.mp4"), b"junk").unwrap();
    fs::remove_file(dir.join("src_pics/sound.m4a")).unwrap();
    assert_eq!(backup_sizes(&a.st).unwrap().left_out, 4);
    let (out, r) = backup(&a);
    assert_eq!((r.stickers, r.editable, r.not_editable, r.warnings.len()), (6, 1, 4, 4), "{:?}", r.warnings);
    let b = env();
    b.import(&out, &[0, 1], false).1.unwrap();
    assert!(b.project_of(1, 2).is_some() && b.project_of(1, 1).is_none());
    assert_eq!(fs::read_dir(a.st.pack_dir(&ids[0])).unwrap().count(), fs::read_dir(b.st.pack_dir(&ids[0])).unwrap().count());
}

#[test]
fn failed_commit_puts_sources_back() {
    let (a, ids) = full();
    let (out, _) = backup(&a);
    a.st.delete_pack(&ids[1]).unwrap();
    for e in [&a, &env()] {
        fs::create_dir_all(e.at.join("store/packs")).unwrap(); // an empty one stays; sources/ may not
        let before = e.snapshot();
        let set = shown_settings(&e.open(&out).unwrap());
        let go = || super::super::commit(&e.st, &e.staging(), &[0, 1], true, &set);
        // A file of the second pack is gone, when both packs' sources are in already.
        let img = e.staging().join("1_1.webp");
        fs::rename(&img, e.at.join("aside")).unwrap();
        assert!(go().is_err());
        assert_eq!(e.snapshot(), before);
        fs::rename(e.at.join("aside"), &img).unwrap();
        // packs.json can't be written.
        fs::create_dir_all(e.at.join("store/packs.json.tmp")).unwrap();
        assert!(go().is_err());
        fs::remove_dir(e.at.join("store/packs.json.tmp")).unwrap();
        // The same opened file still goes in whole.
        go().unwrap();
        assert_eq!(e.sources().len(), 2);
        assert_eq!(fs::read(e.st.source_dir(&e.project_of(0, 0).unwrap().source).unwrap().join("media.mp4")).unwrap(), MP4);
        assert!(e.project_of(1, 1).is_some());
    }
}

#[test]
fn replace_releases_the_old_sources() {
    let (a, ids) = full();
    let (out, _) = backup(&a);
    let (o, r) = a.import(&out, &[0], true);
    assert_eq!((r.unwrap().replaced, o["packs"][0]["editable_here"].as_u64()), (1, Some(2)));
    let now = a.sources();
    assert_eq!(now.len(), 3, "the other pack still uses the old video: {now:?}");
    a.import(&out, &[1], true).1.unwrap();
    assert!(!a.sources().iter().any(|s| s == "src_vid" || s == "src_pics"));
    // From a backup without them: nothing is left behind.
    let plain = a.at.join("plain");
    export_backup(&a.st, &plain, 0).unwrap();
    a.import(&plain, &[0, 1], true).1.unwrap();
    assert!(a.sources().is_empty() && a.st.status(&ids[0]).unwrap().ready);
}

#[test]
fn quick_add_fillers_keep_sharing_it() {
    let (a, ids) = full();
    a.st.edit(|d| {
        let id = d.packs[0].stickers[0].id.clone();
        d.packs[0].stickers[1].variant_of = Some(id);
        Ok(())
    })
    .unwrap();
    let (out, r) = backup(&a);
    assert_eq!(r.editable, 4);
    let b = env();
    b.import(&out, &[0], false).1.unwrap();
    assert_eq!(b.project_of(0, 0), b.project_of(0, 1));
    assert_eq!(b.st.read().unwrap().packs[0].identifier, ids[0]);
}

#[test]
fn cancel_in_the_middle_of_a_source() {
    let (a, _) = full();
    let (out, _) = backup(&a);
    let mut zip = open_checked(&out).unwrap().1;
    let run = Running::start(4242);
    cancel(4242);
    let to = a.at.join("part");
    assert_eq!(zip.copy("projects/0/media.mp4", 1 << 20, Some(&to), &run).unwrap_err().kind, FailKind::Cancelled);
    let mut w = ZipWriter::new(std::io::Cursor::new(vec![]));
    assert_eq!(w.add_from("x", &mut &MP4[..], MP4.len() as u64, |n| run.step(n)).unwrap_err().kind, FailKind::Cancelled);
    drop(run);
    let before = a.snapshot();
    cancel(4243);
    assert_eq!(super::super::export_backup(&a.st, &a.at.join("y"), true, 4243).unwrap_err().kind, FailKind::Cancelled);
    cancel(4244);
    assert_eq!(super::super::open(&a.st, &out, &a.at.join("s"), 4244).unwrap_err().kind, FailKind::Cancelled);
    assert!(!a.at.join("y").exists() && !a.at.join("s").exists());
    assert_eq!(a.snapshot(), before);
}

#[test]
fn size_limits() {
    // Zip offsets have 32 bits: past them it is an error, never a wrapped number.
    let mut w = ZipWriter::new(std::io::Cursor::new(vec![]));
    w.at = u32::MAX as u64 - 40;
    assert!(w.add("abc", b"0123456789").unwrap_err().to_string().contains("too big"));
    w.at = 0;
    w.count = u16::MAX;
    assert!(w.add("abc", b"").is_err());
    let mut w = ZipWriter::new(std::io::Cursor::new(vec![]));
    assert!(w.add_from("x", &mut &b"abc"[..], 5, |_| Ok(())).is_err(), "a file that shrank meanwhile");

    // The total for all sources: what doesn't fit is left out, a shared one never counts twice.
    let (a, _) = full();
    let mut c = Collector::new(&a.st, MP4.len() as u64);
    let p = |i, j| a.project_of(i, j).unwrap();
    assert!(c.add(&p(0, 0)).is_ok() && c.add(&p(0, 1)).is_ok());
    assert!(c.add(&p(1, 1)).unwrap_err().contains("GB"));
    assert_eq!((c.bytes, c.sources.len()), (MP4.len() as u64, 1));

    // Files that only claim to be a backup are stopped by their size, from the first bytes on.
    let e = env();
    let head = |b: &[u8]| {
        let p = e.at.join("head");
        fs::write(&p, b).unwrap();
        size_limit(&p)
    };
    assert_eq!(head(&crafted("backup", |_, _| {})).unwrap(), MAX_FILE_BYTES);
    assert_eq!(head(&build(&entries(&manifest("backup", 3)))).unwrap(), MAX_PLAIN_BYTES);
    assert_eq!(head(&crafted("pack", |_, _| {})).unwrap(), MAX_PLAIN_BYTES);
    assert_eq!(head(b"PK\x03\x04 some other zip").unwrap_err().kind, FailKind::NotOurs);
    for (b, over) in [(crafted("backup", |_, _| {}), MAX_FILE_BYTES + 1), (build(&entries(&manifest("pack", 3))), MAX_PLAIN_BYTES + 1)] {
        let p = e.at.join("sparse");
        fs::write(&p, b).unwrap();
        fs::OpenOptions::new().write(true).open(&p).unwrap().set_len(over).unwrap();
        assert!(e.open(&p).unwrap_err().message.contains("bigger than any"));
    }
}

proptest! {
    #![proptest_config(ProptestConfig::with_cases(96))]

    #[test]
    fn mutated_backups_with_projects(edits in proptest::collection::vec((any::<prop::sample::Index>(), any::<u8>()), 1..6), media_only: bool) {
        let e = env();
        let mut b = crafted("backup", |_, _| {});
        let from = if media_only { b.len() - MP4.len() - WEBP.len() - M4A.len() } else { 0 };
        for (i, x) in edits {
            let i = from + i.index(b.len() - from);
            b[i] = x;
        }
        let p = e.at.join("in");
        fs::write(&p, &b).unwrap();
        if e.open(&p).is_ok() {
            e.import(&p, &[0], false).1.unwrap();
            for s in &e.st.read().unwrap().packs[0].stickers {
                if let Some(pr) = &s.project {
                    let dir = e.st.source_dir(&pr.source).unwrap();
                    for r in projects::roles_needed(&pr.settings).unwrap() {
                        prop_assert!(projects::check_media(&dir.join(r.file_name()), r).is_ok());
                    }
                }
            }
        }
    }

    #[test]
    fn media_checks_never_panic(b in proptest::collection::vec(any::<u8>(), 0..200), cut in any::<prop::sample::Index>(), at in any::<prop::sample::Index>(), x: u8) {
        let e = env();
        let mut m = MP4[..cut.index(MP4.len())].to_vec();
        if !m.is_empty() { let i = at.index(m.len()); m[i] = x; }
        for data in [b, m] {
            let p = e.at.join("f");
            fs::write(&p, &data).unwrap();
            for r in [Role::Video, Role::Sound, Role::Photo(1)] { projects::check_media(&p, r).ok(); }
        }
    }
}
