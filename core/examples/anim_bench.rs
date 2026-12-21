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
        _ => panic!("encode | decode"),
    }
}
