//! Host benchmark for the native animated WebP encoder.
//!
//! encode: anim_bench encode <raw.rgba> <w> <h> <frames> <frame_ms> <out.webp> <fps|auto> [threads] [max_bytes]
//! decode: anim_bench decode <in.webp> <src_frames> <frame_ms> <out.rgba>
//!   writes, for every source timestamp, the canvas shown at that time (so it lines up 1:1 with
//!   the source frames for SSIM/PSNR).
use share2stik_core::anim_webp;
use std::io::Write;

fn main() {
    let a: Vec<String> = std::env::args().collect();
    match a[1].as_str() {
        "encode" => {
            let args = anim_webp::Args {
                raw_path: a[2].clone(),
                w: a[3].parse().unwrap(),
                h: a[4].parse().unwrap(),
                frame_count: a[5].parse().unwrap(),
                frame_ms: a[6].parse().unwrap(),
                out_path: a[7].clone(),
                fps: if a[8] == "auto" { None } else { Some(a[8].parse().unwrap()) },
                auto_fps: vec![25.0, 20.0, 15.0, 12.0, 10.0],
                threads: a.get(9).map(|t| t.parse().unwrap()).unwrap_or(0),
                max_bytes: a.get(10).map(|t| t.parse().unwrap()),
                end_ms: None,
                method: None,
                mark_alpha: None,
                soft_q: std::env::var("SOFT_Q").ok().map(|v| v.parse().unwrap()),
                token: None,
                nice: None,
                tol_scale: std::env::var("TOL_SCALE").ok().map(|v| v.parse().unwrap()),
            };
            match anim_webp::encode_file(&args) {
                Ok(o) => {
                    let check = share2stik_core::validate::check_animated_sticker(&std::fs::read(&args.out_path).unwrap());
                    println!("{}", serde_json::json!({"ok": true, "out": o, "valid": check.is_ok(), "check": check.err()}));
                }
                Err(e) => println!("{}", serde_json::json!({"ok": false, "error": e})),
            }
        }
        "decode" => {
            let b = std::fs::read(&a[2]).unwrap();
            let n: usize = a[3].parse().unwrap();
            let ms: f64 = a[4].parse().unwrap();
            let (_, _, frames) = anim_webp::decode_anim(&b).unwrap();
            let mut out = std::io::BufWriter::new(std::fs::File::create(&a[5]).unwrap());
            for i in 0..n {
                let t = (i as f64 * ms).round() as u32;
                let f = frames.iter().find(|(_, end)| *end > t).unwrap_or(frames.last().unwrap());
                out.write_all(&f.0).unwrap();
            }
            eprintln!("decoded {} frames -> {} canvases", frames.len(), n);
        }
        // compare <in.webp> <src.rgba> <src_frames> <frame_ms> <fps> <dec.rgb> <ref.rgb>
        // At each output slot time of <fps>: the decoded canvas and the source frame the
        // schedule picks, both flattened over mid grey (rgb24), for ffmpeg's ssim/psnr.
        "compare" => {
            let b = std::fs::read(&a[2]).unwrap();
            let src = std::fs::read(&a[3]).unwrap();
            let n: usize = a[4].parse().unwrap();
            let ms: f64 = a[5].parse().unwrap();
            let fps: f32 = a[6].parse().unwrap();
            let (w, h, frames) = anim_webp::decode_anim(&b).unwrap();
            let ts: Vec<u32> = (0..n).map(|i| (i as f64 * ms).round() as u32).collect();
            let slots = anim_webp::schedule(&ts, (n as f64 * ms).round() as u32, fps);
            let flat = |px: &[u8], out: &mut Vec<u8>| {
                for p in px.chunks_exact(4) {
                    for c in 0..3 {
                        out.push(((p[c] as u32 * p[3] as u32 + 128 * (255 - p[3] as u32) + 127) / 255) as u8);
                    }
                }
            };
            let (mut d, mut r) = (Vec::new(), Vec::new());
            for s in &slots {
                let f = frames.iter().find(|(_, end)| *end > s.start_ms).unwrap_or(frames.last().unwrap());
                flat(&f.0, &mut d);
                flat(&src[s.src * w * h * 4..(s.src + 1) * w * h * 4], &mut r);
            }
            std::fs::write(&a[7], d).unwrap();
            std::fs::write(&a[8], r).unwrap();
            println!("{}", slots.len());
        }
        _ => panic!("encode | decode | compare"),
    }
}
