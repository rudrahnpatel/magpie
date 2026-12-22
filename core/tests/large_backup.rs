//! A big stored video goes through backup and restore in pieces. In a test binary of its own: the
//! allocator counts everything, and the files are too big for a /tmp that lives in memory.

use serde_json::{json, Value};
use share2stik_core::dispatch;
use std::alloc::{GlobalAlloc, Layout, System};
use std::fs::{self, File};
use std::io::{Read, Seek, SeekFrom, Write};
use std::path::Path;
use std::sync::atomic::{AtomicUsize, Ordering::Relaxed};

static NOW: AtomicUsize = AtomicUsize::new(0);
static PEAK: AtomicUsize = AtomicUsize::new(0);

struct Counting;
// SAFETY: every call goes to the system allocator unchanged; realloc uses the default, which
// comes back here.
unsafe impl GlobalAlloc for Counting {
    unsafe fn alloc(&self, l: Layout) -> *mut u8 {
        let n = NOW.fetch_add(l.size(), Relaxed) + l.size();
        PEAK.fetch_max(n, Relaxed);
        System.alloc(l)
    }
    unsafe fn dealloc(&self, p: *mut u8, l: Layout) {
        NOW.fetch_sub(l.size(), Relaxed);
        System.dealloc(p, l)
    }
}
#[global_allocator]
static ALLOC: Counting = Counting;

/// Runs [f]; the most memory it held on top of what was in use before.
fn peak<T>(f: impl FnOnce() -> T) -> (T, usize) {
    let before = NOW.load(Relaxed);
    PEAK.store(before, Relaxed);
    let r = f();
    (r, PEAK.load(Relaxed) - before)
}

const MB: usize = 1 << 20;
const SOURCE: u64 = 100 * MB as u64;

/// A real small mp4 whose last box (mdat) is stretched to [SOURCE] with a pattern.
fn big_video(to: &Path) {
    let small = include_bytes!("fixtures/source_media.mp4");
    let mdat = small.windows(4).rposition(|w| w == b"mdat").unwrap() - 4;
    let mut f = File::create(to).unwrap();
    f.write_all(small).unwrap();
    let mut left = SOURCE as usize - small.len();
    let mut n = 0u32;
    while left > 0 {
        let chunk: Vec<u8> = (0..left.min(MB) as u32).map(|i| (i.wrapping_mul(2654435761).wrapping_add(n) >> 13) as u8).collect();
        f.write_all(&chunk).unwrap();
        left -= chunk.len();
        n += 1;
    }
    f.seek(SeekFrom::Start(mdat as u64)).unwrap();
    f.write_all(&(SOURCE as u32 - mdat as u32).to_be_bytes()).unwrap();
}

fn same(a: &Path, b: &Path) -> bool {
    let (mut a, mut b) = (File::open(a).unwrap(), File::open(b).unwrap());
    let (mut x, mut y) = (vec![0; MB], vec![0; MB]);
    loop {
        let n = a.read(&mut x).unwrap();
        if n == 0 {
            return b.read(&mut y).unwrap() == 0;
        }
        if b.read_exact(&mut y[..n]).is_err() || x[..n] != y[..n] {
            return false;
        }
    }
}

#[test]
fn a_big_source_is_streamed() {
    let dir = tempfile::tempdir_in(env!("CARGO_TARGET_TMPDIR")).unwrap();
    let at = |n: &str| dir.path().join(n);
    let call = |m: &str, a: Value| {
        let r = dispatch(m, &a).unwrap();
        assert!(r.get("fail").is_none(), "{r}");
        r
    };
    let settings: Value = serde_json::from_str::<Value>(include_str!("fixtures/edit_settings.json")).unwrap()["video"].clone();
    fs::create_dir(at("src")).unwrap();
    big_video(&at("src/media.mp4"));
    fs::write(at("i.webp"), include_bytes!("fixtures/real.webp")).unwrap();
    fs::write(at("s.opus"), include_bytes!("fixtures/real_10s.opus")).unwrap();
    let pack = call("create_pack", json!({"root": at("a"), "name": "Big"}))["identifier"].clone();
    call("add_sticker", json!({"root": at("a"), "pack": pack, "sticker": {
        "image_path": at("i.webp"), "sound_path": at("s.opus"), "max_sound_ms": 10_000,
        "project": {"source_dir": at("src"), "settings": settings},
    }}));

    let (r, used) = peak(|| call("pack_file_backup", json!({"root": at("a"), "out": at("file"), "projects": true, "token": 1})));
    assert!(r["editable"] == 1 && r["bytes"].as_u64().unwrap() > SOURCE, "{r}");
    assert!(used < 8 * MB, "backing up held {} MB", used / MB);

    let (o, used) = peak(|| call("pack_file_open", json!({"root": at("b"), "path": at("file"), "staging": at("staging"), "token": 2})));
    assert_eq!(o["warnings"], json!([]));
    assert!(used < 8 * MB, "opening held {} MB", used / MB);

    let args = json!({"root": at("b"), "staging": at("staging"), "select": [0], "replace": false, "settings": {"0/0": settings}});
    let (_, used) = peak(|| call("pack_file_commit", args));
    assert!(used < MB, "importing held {} KB", used / 1024);
    let source = |root: &str| fs::read_dir(at(root).join("sources")).unwrap().next().unwrap().unwrap().path().join("media.mp4");
    assert!(same(&source("a"), &source("b")));
}
