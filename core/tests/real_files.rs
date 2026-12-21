//! Files made by a real ffmpeg (host, 8.x). `real_10s.opus` uses the app's exact argument list
//! (`Audio.encodeOpus`) on an H.264/AAC mp4 with a fractional start:
//! `-ss 3.217 -i in.mp4 -t 10.000 -vn -ac 1 -b:a 32k
//!  -af "loudnorm,aresample=48000:async=1:first_pts=0" -c:a libopus -f ogg`.
//! It measures exactly 10000 ms, the edge of WhatsApp's limit.

use share2stik_core::validate;

fn fixture(name: &str) -> Vec<u8> {
    std::fs::read(format!("{}/tests/fixtures/{name}", env!("CARGO_MANIFEST_DIR"))).unwrap()
}

#[test]
fn ffmpeg_opus_10s_passes() {
    let info = validate::check_opus(&fixture("real_10s.opus"), 10_000).unwrap();
    assert_eq!(info.duration_ms, 10_000);
    assert_eq!(info.channels, 1);
    assert!(info.bytes <= validate::SOUND_MAX_BYTES);
    // A 5 s app limit would reject it.
    assert!(validate::check_opus(&fixture("real_10s.opus"), 5_000).is_err());
}

#[test]
fn ffmpeg_webp_and_png_pass() {
    let i = validate::check_static_sticker(&fixture("real.webp")).unwrap();
    assert_eq!((i.width, i.height, i.animated), (512, 512, false));
    let t = validate::check_tray_png(&fixture("real_tray.png")).unwrap();
    assert_eq!((t.width, t.height), (96, 96));
}
