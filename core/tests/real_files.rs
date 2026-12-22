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

/// Made on the phone with the app's bundled ffmpeg (libwebp_anim, 15 fps, 2 s, q40, 512 px).
#[test]
fn phone_animated_webp_passes() {
    let a = validate::check_animated_sticker(&fixture("real_anim_15fps.webp")).unwrap();
    assert_eq!(a.frame_count, 30);
    assert!(a.duration_ms <= 2000 && a.min_frame_ms >= 66, "{a:?}");
    assert_eq!(a.loop_count, 0);
}

/// Content padded onto the 512 canvas with transparent edges: libwebp trims the first frame to
/// the visible box, which the first-frame rule rejects (the app adds corner marks to prevent it).
#[test]
fn trimmed_first_frame_is_rejected() {
    let e = validate::check_animated_sticker(&fixture("real_anim_padded.webp")).unwrap_err();
    assert!(e.contains("first frame") || e.contains("500 KB"), "{e}");
}

/// Bounding box (w, h) of the visible part (alpha > 32) of an animated WebP's first frame.
fn first_frame_box(b: &[u8]) -> (u32, u32) {
    let mut d = image_webp::WebPDecoder::new(std::io::Cursor::new(b)).unwrap();
    let (w, h) = d.dimensions();
    let mut buf = vec![0u8; d.output_buffer_size().unwrap()];
    d.read_frame(&mut buf).unwrap();
    let (mut x0, mut y0, mut x1, mut y1) = (w, h, 0, 0);
    for y in 0..h {
        for x in 0..w {
            if buf[((y * w + x) * 4 + 3) as usize] > 32 {
                x0 = x0.min(x);
                y0 = y0.min(y);
                x1 = x1.max(x);
                y1 = y1.max(y);
            }
        }
    }
    (x1 + 1 - x0, y1 + 1 - y0)
}

/// The sticker picture must fill the canvas on its long axis (the user's crop *is* the sticker).
/// The old "shrink to save bytes" output (phone-made) fails this. The `real_anim_fill_*` files
/// were made by host ffmpeg 8 with the app's exact filter graph (`AnimatedSticker.encode`:
/// crop → detail 384/320 → back up to 512×512 / 512×288 → rounded mask → pad → outline →
/// blink pixel), 12 fps, 3 s, q30.
#[test]
fn picture_fills_the_canvas() {
    let (w, h) = first_frame_box(&fixture("real_anim_padded.webp"));
    assert!(w < 500 && h < 500, "old shrunk sticker should fail: {w}x{h}");
    for (name, want) in [("real_anim_fill_1x1.webp", (512, 512)), ("real_anim_fill_16x9.webp", (512, 288))] {
        let (w, h) = first_frame_box(&fixture(name));
        assert!(w >= want.0 - 8 && h >= want.1 - 8 && (w >= 504 || h >= 504), "{name}: {w}x{h}, want {want:?}");
        validate::check_animated_sticker(&fixture(name)).unwrap();
    }
}

/// The animated cut-out graph (`CutoutEncode`) run by ffmpeg 7.1 (the phone's major version) on a
/// testsrc2 proxy chunk with a moving round mask, `-ss 0.41`. Before the fix the picture stream
/// started one 25 fps slot after the mask stream, so `overlay` emitted the white outline ring
/// alone as frame 0: a flat white silhouette, which WhatsApp shows as the still sticker.
#[test]
fn cutout_white_silhouette_first_frame_is_rejected() {
    let e = validate::check_new_animated_sticker(&fixture("real_cutout_white_first.webp")).unwrap_err();
    assert!(e.contains("first frame is a flat silhouette"), "{e}");
    // Stored packs are checked structurally only: an existing pack never turns "not ready".
    validate::check_animated_sticker(&fixture("real_cutout_white_first.webp")).unwrap();
}

/// Same graph with `fps=25:start_time=0` on the picture: frame 0 is the real picture.
#[test]
fn cutout_with_aligned_streams_passes() {
    validate::check_new_animated_sticker(&fixture("real_cutout_ok.webp")).unwrap();
}

/// Ordinary stickers (ffmpeg, phone-made, padded 16:9 and 1:1) keep passing the first-frame check.
#[test]
fn plain_first_frames_pass_content_check() {
    for f in ["real_anim_15fps.webp", "real_anim_fill_16x9.webp", "real_anim_fill_1x1.webp"] {
        validate::check_first_frame_content(&fixture(f)).unwrap_or_else(|e| panic!("{f}: {e}"));
    }
}
