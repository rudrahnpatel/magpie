//! share2stik core: the app's rules and data, shared by the Android shell through one JNI call.
//!
//! The JNI surface is a single function, `NativeCore.call(method, argsJson) -> resultJson`, so
//! adding a feature never touches JNI signatures. Results are `{"ok":true,"data":...}` or
//! `{"ok":false,"error":"..."}`.

pub mod anim_webp;
pub mod clip;
pub mod edits;
pub mod links;
pub mod pack_file;
mod pack_projects;
pub mod photo_post;
pub mod replay;
pub mod section;
pub mod sound_match;
pub mod store;
pub mod validate;
pub mod waveform;

use serde::Deserialize;
use serde_json::{json, Value};
use std::path::Path;

fn arg<'a, T: Deserialize<'a>>(v: &'a Value, key: &str) -> Result<T, String> {
    T::deserialize(v.get(key).unwrap_or(&Value::Null)).map_err(|e| format!("bad argument '{key}': {e}"))
}

fn opt<'a, T: Deserialize<'a>>(v: &'a Value, key: &str) -> Result<Option<T>, String> {
    match v.get(key) {
        None | Some(Value::Null) => Ok(None),
        Some(x) => T::deserialize(x).map(Some).map_err(|e| format!("bad argument '{key}': {e}")),
    }
}

fn to_value<T: serde::Serialize>(t: T) -> Result<Value, String> {
    serde_json::to_value(t).map_err(|e| e.to_string())
}

/// Runs one core method. Public so host tests (and any other shell) can use the same entry.
pub fn dispatch(method: &str, args: &Value) -> Result<Value, String> {
    match method {
        "limits" => Ok(json!({
            "max_clip_s": clip::MAX_CLIP_S,
            "min_clip_s": clip::MIN_CLIP_S,
            "default_clip_s": clip::DEFAULT_CLIP_S,
            "stickers_min": validate::STICKERS_MIN,
            "stickers_max": validate::STICKERS_MAX,
            "sticker_max_bytes": validate::STATIC_STICKER_MAX_BYTES,
            "animated_sticker_max_bytes": validate::ANIMATED_STICKER_MAX_BYTES,
            "sound_max_bytes": validate::SOUND_MAX_BYTES,
        })),
        "extract_link" => to_value(links::extract(&arg::<String>(args, "text")?)),
        "parse_timestamp" => to_value(links::parse_timestamp(&arg::<String>(args, "text")?)),
        "probe_info" => to_value(section::probe_file(Path::new(&arg::<String>(args, "path")?))?),
        "photo_post_info" => to_value(photo_post::parse_file(Path::new(&arg::<String>(args, "path")?))?),
        "plan_section" => to_value(section::plan(arg(args, "start")?, opt(args, "end")?, opt(args, "duration")?)),
        "section_limits" => Ok(json!({
            "long_video_s": section::LONG_VIDEO_S,
            "pad_s": section::PAD_S,
            "max_window_s": section::MAX_WINDOW_S,
            "default_window_s": section::DEFAULT_WINDOW_S,
            "min_window_s": section::MIN_WINDOW_S,
        })),
        "adjust_clip" => {
            let handle: clip::Handle = arg(args, "handle")?;
            to_value(clip::adjust(arg(args, "start")?, arg(args, "end")?, arg(args, "duration")?, handle))
        }
        "default_clip" => {
            let duration: f64 = arg(args, "duration")?;
            let start = match opt::<Vec<f32>>(args, "peaks")? {
                Some(p) => clip::loudest_start(&p, duration, clip::DEFAULT_CLIP_S),
                None => 0.0,
            };
            to_value(clip::default_range(duration, start))
        }
        "waveform" => {
            let path: String = arg(args, "path")?;
            let w = waveform::from_file(Path::new(&path), arg(args, "sample_rate")?, arg(args, "buckets")?)
                .map_err(|e| format!("cannot read audio samples: {e}"))?;
            Ok(json!({"peaks": w.peaks, "duration_s": w.duration_s}))
        }
        // Where a sticker's sound sits in its video, both as mono s16le PCM; null = nothing to compare.
        "match_sound" => {
            let rate: u32 = arg(args, "sample_rate")?;
            let read = |k: &str| sound_match::read_pcm(Path::new(&arg::<String>(args, k)?)).map_err(|e| format!("cannot read audio samples: {e}"));
            to_value(sound_match::find(&read("full")?, &read("clip")?, rate))
        }
        "check_sound" => {
            let b = std::fs::read(arg::<String>(args, "path")?).map_err(|e| e.to_string())?;
            let max_ms = opt::<u64>(args, "max_ms")?.unwrap_or((clip::MAX_CLIP_S * 1000.0) as u64);
            to_value(validate::check_opus(&b, max_ms)?)
        }
        "check_sticker" => {
            let b = std::fs::read(arg::<String>(args, "path")?).map_err(|e| e.to_string())?;
            if opt::<bool>(args, "animated")?.unwrap_or(false) {
                to_value(validate::check_new_animated_sticker(&b)?)
            } else {
                to_value(validate::check_static_sticker(&b)?)
            }
        }
        "webp_info" => {
            let b = std::fs::read(arg::<String>(args, "path")?).map_err(|e| e.to_string())?;
            match validate::anim_info(&b) {
                Ok(a) => to_value(a),
                Err(_) => to_value(validate::webp_info(&b)?),
            }
        }
        // Native animated WebP: raw RGBA frames file in, sticker file out (see anim_webp).
        "encode_anim_webp" => {
            let a: anim_webp::Args = serde_json::from_value(args.clone()).map_err(|e| format!("bad arguments: {e}"))?;
            let out = anim_webp::encode_file(&a)?;
            let bytes = std::fs::read(&a.out_path).map_err(|e| e.to_string())?;
            let check = if a.w == validate::STICKER_SIDE as usize && a.h == validate::STICKER_SIDE as usize {
                to_value(validate::check_new_animated_sticker(&bytes)?)?
            } else {
                to_value(validate::anim_info(&bytes)?)?
            };
            Ok(json!({"result": out, "check": check}))
        }
        "cancel_anim_webp" => {
            anim_webp::cancel(arg(args, "token")?);
            Ok(Value::Null)
        }
        "check_tray" => {
            let b = std::fs::read(arg::<String>(args, "path")?).map_err(|e| e.to_string())?;
            to_value(validate::check_tray_png(&b)?)
        }
        m if m.starts_with("replay_") => replay::dispatch(m, args),
        m if m.starts_with("pack_file_") => pack_file::dispatch(m, args),
        _ => {
            let root: String = arg(args, "root")?;
            let st = store::Store::new(root);
            match method {
                "list_packs" => {
                    let d = st.read()?;
                    let packs: Vec<Value> = d
                        .packs
                        .iter()
                        .map(|p| json!({"pack": p, "status": st.pack_status(p)}))
                        .collect();
                    Ok(json!({ "packs": packs }))
                }
                // Light: packs only, no file checks (the WhatsApp provider calls this on every query).
                "read_packs" => Ok(json!({ "packs": st.read()?.packs })),
                "create_pack" => to_value(st.create_pack(
                    opt::<String>(args, "name")?.as_deref(),
                    opt::<bool>(args, "animated")?.unwrap_or(false),
                )?),
                "set_pack_publisher" => to_value(st.set_pack_publisher(&arg::<String>(args, "pack")?, &arg::<String>(args, "publisher")?)?),
                "set_default_publisher" => to_value(st.set_default_publisher(&arg::<String>(args, "publisher")?)?),
                "default_publisher" => to_value(st.read()?.default_publisher),
                "rename_pack" => to_value(st.rename_pack(&arg::<String>(args, "pack")?, &arg::<String>(args, "name")?)?),
                "delete_pack" => to_value(st.delete_pack(&arg::<String>(args, "pack")?)?),
                "set_added" => to_value(st.set_added(&arg::<String>(args, "pack")?, arg(args, "added")?)?),
                "add_sticker" => {
                    let s: store::NewSticker = arg(args, "sticker")?;
                    to_value(st.add_sticker(&arg::<String>(args, "pack")?, &s)?)
                }
                "replace_sticker" => {
                    let s: store::NewSticker = arg(args, "sticker_data")?;
                    let pack: String = arg(args, "pack")?;
                    let target = opt::<String>(args, "target")?.unwrap_or_else(|| pack.clone());
                    to_value(st.replace_sticker(&pack, &arg::<String>(args, "sticker")?, &target, &s)?)
                }
                "move_sticker" => to_value(st.move_sticker(
                    &arg::<String>(args, "pack")?,
                    &arg::<String>(args, "sticker")?,
                    &arg::<String>(args, "target")?,
                )?),
                "arrange_packs" => to_value(st.arrange(&arg::<Vec<edits::Arranged>>(args, "packs")?)?),
                "set_emojis" => to_value(st.set_emojis_all(
                    &arg::<String>(args, "pack")?,
                    &arg::<Vec<String>>(args, "stickers")?,
                    &arg::<Vec<String>>(args, "emojis")?,
                )?),
                "source_dir" => to_value(
                    st.source_dir(&arg::<String>(args, "source")?).map(|p| p.to_string_lossy().into_owned()),
                ),
                "projects_usage" => to_value(st.projects_usage()?),
                "clear_projects" => to_value(st.clear_projects()?),
                "delete_sticker" => to_value(st.delete_sticker(&arg::<String>(args, "pack")?, &arg::<String>(args, "sticker")?)?),
                "pack_status" => to_value(st.status(&arg::<String>(args, "pack")?)?),
                "asset_path" => to_value(
                    st.asset_path(&arg::<String>(args, "pack")?, &arg::<String>(args, "file")?)
                        .map(|p| p.to_string_lossy().into_owned()),
                ),
                _ => Err(format!("unknown method '{method}'")),
            }
        }
    }
}

/// JSON in, JSON out; never panics across the FFI boundary.
pub fn call_json(method: &str, args_json: &str) -> String {
    let result = std::panic::catch_unwind(|| {
        let args: Value = if args_json.trim().is_empty() {
            Value::Null
        } else {
            serde_json::from_str(args_json).map_err(|e| format!("bad JSON arguments: {e}"))?
        };
        dispatch(method, &args)
    });
    let out = match result {
        Ok(Ok(data)) => json!({"ok": true, "data": data}),
        Ok(Err(e)) => json!({"ok": false, "error": e}),
        Err(_) => json!({"ok": false, "error": format!("internal error in '{method}'")}),
    };
    out.to_string()
}

mod ffi {
    use jni::objects::{JClass, JString};
    use jni::sys::jstring;
    use jni::JNIEnv;

    /// `app.share2stik.core.NativeCore.call(String, String): String`
    #[no_mangle]
    pub extern "system" fn Java_app_share2stik_core_NativeCore_call<'l>(
        mut env: JNIEnv<'l>,
        _class: JClass<'l>,
        method: JString<'l>,
        args: JString<'l>,
    ) -> jstring {
        let method: String = env.get_string(&method).map(Into::into).unwrap_or_default();
        let args: String = env.get_string(&args).map(Into::into).unwrap_or_default();
        let out = super::call_json(&method, &args);
        match env.new_string(out) {
            Ok(s) => s.into_raw(),
            Err(_) => std::ptr::null_mut(),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn call(m: &str, a: Value) -> Value {
        serde_json::from_str(&call_json(m, &a.to_string())).unwrap()
    }

    #[test]
    fn envelope() {
        let r = call("extract_link", json!({"text": "https://youtu.be/dQw4w9WgXcQ?si=1"}));
        assert_eq!(r["ok"], true);
        assert_eq!(r["data"]["platform"], "youtube");
        assert_eq!(r["data"]["start_s"], Value::Null);
        let r = call("extract_link", json!({"text": "https://youtu.be/dQw4w9WgXcQ?t=1m5s"}));
        assert_eq!(r["data"]["start_s"], 65.0);
        assert_eq!(call("parse_timestamp", json!({"text": "12:03"}))["data"], 723.0);
        assert_eq!(call("parse_timestamp", json!({"text": "zz"}))["data"], Value::Null);
        let p = call("plan_section", json!({"start": 723.0, "duration": 1491.0}));
        assert_eq!(p["data"]["dl_start"], 720.0);
        assert_eq!(p["data"]["dl_end"], 736.0);
        assert_eq!(call("probe_info", json!({"path": "/nonexistent/probe.json"}))["ok"], false);
        let r = call("nope", json!({"root": "/tmp/x"}));
        assert_eq!(r["ok"], false);
        let r: Value = serde_json::from_str(&call_json("adjust_clip", "{not json")).unwrap();
        assert_eq!(r["ok"], false);
        assert_eq!(call("limits", Value::Null)["data"]["max_clip_s"], 10.0);
    }

    #[test]
    fn clip_calls() {
        let r = call("adjust_clip", json!({"start": 0.0, "end": 30.0, "duration": 60.0, "handle": "end"}));
        assert_eq!(r["data"], json!({"start": 20.0, "end": 30.0}));
        let r = call("default_clip", json!({"duration": 60.0}));
        assert_eq!(r["data"], json!({"start": 0.0, "end": 5.0}));
    }

    /// The exact keys AnimatedSticker.makeNative sends, read back the way Kotlin reads them.
    #[test]
    fn encode_anim_webp_call() {
        let dir = std::env::temp_dir().join(format!("s2s_anim_{}", std::process::id()));
        std::fs::create_dir_all(&dir).unwrap();
        let raw = dir.join("frames.rgba");
        let out = dir.join("out.webp");
        let mut bytes = Vec::new();
        for t in 0..10u32 {
            for y in 0..512u32 {
                for x in 0..512u32 {
                    let moving = x / 32 == t;
                    bytes.extend_from_slice(&[(x / 2) as u8, (y / 2) as u8, if moving { 250 } else { 40 }, 255]);
                }
            }
        }
        std::fs::write(&raw, &bytes).unwrap();
        let r = call(
            "encode_anim_webp",
            json!({"raw_path": raw, "out_path": out, "w": 512, "h": 512, "frame_count": 10, "frame_ms": 40.0,
                   "end_ms": 400, "fps": 25, "max_bytes": 512000, "threads": 2, "token": 42, "nice": 10, "mark_alpha": 4}),
        );
        assert_eq!(r["ok"], true, "{r}");
        let res = &r["data"]["result"];
        assert!(res["q"].as_f64().unwrap() > 0.0);
        assert!(res["q_min"].is_number() && res["detail"].is_number() && res["size"].is_number() && res["frame_count"].is_number());
        assert_eq!(r["data"]["check"]["duration_ms"], 400);
        assert!(r["data"]["check"]["frame_count"].as_u64().unwrap() >= 2);
        // Short file / bad geometry come back as errors, not panics.
        let r = call("encode_anim_webp", json!({"raw_path": raw, "out_path": out, "w": 512, "h": 512, "frame_count": 99, "frame_ms": 40.0}));
        assert_eq!(r["ok"], false);
        let r = call("encode_anim_webp", json!({"raw_path": raw, "out_path": out, "w": 0, "h": 512, "frame_count": 1, "frame_ms": 40.0}));
        assert_eq!(r["ok"], false);
        let r = call("encode_anim_webp", json!({"raw_path": raw, "out_path": out, "w": 512, "h": 512, "frame_count": 10, "frame_ms": 40.0, "fps": 0}));
        assert_eq!(r["ok"], false);
        assert_eq!(call("cancel_anim_webp", json!({"token": 5}))["ok"], true);
        std::fs::remove_dir_all(dir).ok();
    }

    #[test]
    fn store_calls() {
        let root = std::env::temp_dir().join(format!("s2s_lib_{}", std::process::id()));
        let r = call("create_pack", json!({"root": root, "name": null}));
        assert_eq!(r["ok"], true, "{r}");
        let id = r["data"]["identifier"].as_str().unwrap().to_string();
        let l = call("list_packs", json!({"root": root}));
        assert_eq!(l["data"]["packs"][0]["status"]["needs_more"], 3);
        let light = call("read_packs", json!({"root": root}));
        assert_eq!(light["data"]["packs"][0]["identifier"], id.as_str());
        assert_eq!(call("pack_status", json!({"root": root, "pack": id}))["data"]["ready"], false);
        assert_eq!(call("delete_pack", json!({"root": root, "pack": id}))["ok"], true);
        std::fs::remove_dir_all(root).ok();
    }
}
