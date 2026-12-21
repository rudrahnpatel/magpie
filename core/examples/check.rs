//! Checks files against WhatsApp's rules from the command line:
//! `cargo run --example check -- sticker.webp sound.opus tray.png …`
use share2stik_core::validate;

fn main() {
    let mut bad = false;
    for path in std::env::args().skip(1) {
        let b = std::fs::read(&path).expect("read");
        let r = if path.ends_with(".opus") {
            validate::check_opus(&b, validate::SOUND_MAX_MS).map(|i| format!("{i:?}"))
        } else if path.ends_with(".png") {
            validate::check_tray_png(&b).map(|i| format!("{i:?}"))
        } else if validate::webp_info(&b).map(|i| i.animated).unwrap_or(false) {
            validate::check_animated_sticker(&b).map(|i| format!("{i:?}"))
        } else {
            validate::check_static_sticker(&b).map(|i| format!("{i:?}"))
        };
        match r {
            Ok(i) => println!("ok   {path}: {i}"),
            Err(e) => {
                bad = true;
                println!("FAIL {path}: {e}")
            }
        }
    }
    std::process::exit(bad as i32);
}
