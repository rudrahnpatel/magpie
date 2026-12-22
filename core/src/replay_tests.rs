use super::*;
use serde_json::json;

/// 100 points over `duration`, heights from `f` (0..1 along the video).
fn graph(duration: f64, f: impl Fn(f64) -> f64) -> Option<Graph> {
    parse(&heat(duration, f), Some(duration))
}

fn heat(duration: f64, f: impl Fn(f64) -> f64) -> Value {
    let w = duration / 100.0;
    (0..100).map(|i| json!({"start_time": i as f64 * w, "end_time": (i + 1) as f64 * w, "value": f((i as f64 + 0.5) / 100.0)})).collect()
}

fn bump(x: f64, at: f64, width: f64, h: f64) -> f64 {
    h * (-((x - at) / width).powi(2)).exp()
}

fn spike(x: f64) -> f64 {
    (-x / 0.02).exp()
}

fn mids(g: &Graph) -> Vec<f64> {
    g.peaks.iter().map(Peak::mid).collect()
}

fn near(got: &[f64], want: &[f64], tol: f64) {
    assert!(got.len() == want.len() && got.iter().zip(want).all(|(a, b)| (a - b).abs() <= tol), "got {got:?}, want {want:?}");
}

/// A real graph (numbers only): the info JSON's duration and heatmap.
fn real(name: &str) -> Graph {
    let path = format!("{}/tests/heatmaps/{name}.json", env!("CARGO_MANIFEST_DIR"));
    let v: Value = serde_json::from_str(&std::fs::read_to_string(path).unwrap()).unwrap();
    section::probe(&v).replay.unwrap()
}

#[test]
fn shapes_without_a_moment() {
    for d in [19.0, 51.0, 635.0, 7200.0] {
        for (name, g) in [
            ("flat", graph(d, |_| 0.5)),
            ("zero", graph(d, |_| 0.0)),
            ("ripple", graph(d, |x| 0.5 + 0.02 * (x * 90.0).sin())),
            ("opening spike", graph(d, spike)),
            ("closing spike", graph(d, |x| spike(1.0 - x))),
            ("both ends", graph(d, |x| spike(x) + 0.8 * spike(1.0 - x))),
            ("decay", graph(d, |x| 1.0 - x)),
            ("climb", graph(d, |x| x)),
            ("spike just before the end", graph(d, |x| bump(x, 0.985, 0.01, 1.0))),
        ] {
            assert_eq!(g.expect(name).peaks, vec![], "{name}, {d} s");
        }
    }
}

#[test]
fn one_clear_peak() {
    for d in [19.0, 51.0, 635.0, 7200.0] {
        // Lower than the opening spike, as in real graphs.
        let g = graph(d, |x| spike(x) + 0.1 + bump(x, 0.6, 0.03, 0.3) + 0.9 * spike(1.0 - x)).unwrap();
        near(&mids(&g), &[0.6 * d], d * 0.011);
        // The peak fills the drawing, the opening is cut at the top.
        assert_eq!(g.points[0].level, 1.0);
        assert!(g.points[60].level > 0.95);
    }
}

#[test]
fn two_peaks_best_first() {
    let g = graph(300.0, |x| spike(x) + 0.1 + bump(x, 0.3, 0.02, 0.2) + bump(x, 0.7, 0.02, 0.5)).unwrap();
    near(&mids(&g), &[210.0, 90.0], 3.1);
    assert!(g.peaks[0].rise > g.peaks[1].rise);
}

#[test]
fn peaks_are_spaced_and_capped() {
    // Two tops 4 s apart in a Short are one moment.
    let g = graph(50.0, |x| bump(x, 0.46, 0.012, 0.8) + bump(x, 0.54, 0.012, 0.7)).unwrap();
    assert_eq!(g.peaks.len(), 1);
    let g = graph(1000.0, |x| 0.3 + 0.3 * (x * 80.0).sin()).unwrap();
    assert_eq!(g.peaks.len(), MAX_PEAKS);
}

#[test]
fn real_graphs() {
    // An old 19 s video people leave steadily, Shorts that loop, credits that are replayed.
    for name in ["decay_19s", "short_loop_51s", "short_loop_49s", "closing_spike_635s"] {
        assert_eq!(real(name).peaks, vec![], "{name}");
    }
    near(&mids(&real("short_middle_bump_56s")), &[30.5], 1.0);
    near(&mids(&real("opening_spike_213s")), &[43.9], 2.2);
    near(&mids(&real("two_peaks_282s"))[..2], &[86.0, 128.3], 3.0);
    near(&mids(&real("three_bumps_252s"))[..1], &[70.0], 3.0);
    let many = real("many_peaks_347s");
    assert!(many.peaks.len() >= 3 && many.peaks.iter().all(|p| p.start > 40.0 && p.end < 330.0), "{:?}", many.peaks);
    // Half an hour: one point is 18-21 s, single-point spikes.
    near(&mids(&real("spiky_1791s"))[..2], &[315.5, 640.1], 1.0);
    near(&mids(&real("spiky_2072s"))[..1], &[1046.4], 1.0);
}

#[test]
fn a_video_without_the_graph_has_none() {
    let v: Value = serde_json::from_str(include_str!("../tests/heatmaps/none_54s.json")).unwrap();
    assert_eq!(section::probe(&v).replay, None);
    assert_eq!(section::probe(&json!({"duration": 54})).replay, None);
}

#[test]
fn malformed_graphs_are_no_graph() {
    let good = heat(100.0, |x| bump(x, 0.5, 0.03, 0.8));
    assert_eq!(parse(&good, Some(100.0)).unwrap().peaks.len(), 1);
    assert!(parse(&good, None).is_some() && parse(&good, Some(f64::NAN)).is_some());
    let with = |i: usize, k: &str, x: Value| {
        let mut h = good.clone();
        h[i][k] = x;
        parse(&h, Some(100.0))
    };
    for bad in [Value::Null, json!("0.5"), json!({})] {
        assert_eq!(with(40, "value", bad.clone()), None);
        assert_eq!(with(40, "start_time", bad), None);
    }
    assert_eq!(with(40, "start_time", json!(10.0)), None); // backwards
    assert_eq!(with(40, "end_time", json!(40.0)), None); // empty point
    assert_eq!(with(99, "end_time", json!(1e300)), None);
    assert_eq!(with(0, "start_time", json!(-3.0)), None);
    assert!(with(40, "value", json!(7.5)).is_some()); // clamped
    for bad in [Value::Null, json!("x"), json!({}), json!([]), json!([1, 2, 3]), json!([null]), json!([[0, 1, 2]])] {
        assert_eq!(parse(&bad, Some(100.0)), None);
    }
    assert_eq!(parse(&good.as_array().unwrap()[..5].into(), Some(100.0)), None);
    assert_eq!(parse(&Value::Array(vec![good[0].clone(); 5000]), Some(100.0)), None);
    // Of another video: far longer than this one.
    assert_eq!(parse(&good, Some(60.0)), None);
    // One bad graph leaves the rest of the info JSON usable.
    let p = section::probe(&json!({"title": "T", "duration": 300, "heatmap": [{"start_time": "x"}]}));
    assert_eq!((p.replay, p.duration), (None, Some(300.0)));
}

#[test]
fn points_stay_inside_the_video() {
    let g = parse(&heat(102.0, |x| bump(x, 0.5, 0.03, 0.8)), Some(100.5)).unwrap();
    assert_eq!(g.points.last().unwrap().end, 100.5);
    assert!(g.points.iter().all(|p| p.start < 100.5));
}

#[test]
fn clips_start_a_little_before_the_peak() {
    let p = |start, end| Peak { start, end, rise: 0.5, window: Range { start, end } };
    assert_eq!(clip_at(&p(30.0, 30.5), 5.0, 60.0), Range { start: 29.0, end: 34.0 });
    assert_eq!(clip_at(&p(30.0, 30.5), 10.0, 60.0), Range { start: 28.5, end: 38.5 });
    // Coarser than the clip: its beginning.
    assert_eq!(clip_at(&p(30.0, 48.0), 5.0, 60.0), Range { start: 29.0, end: 34.0 });
    // Clamped at both ends.
    assert_eq!(clip_at(&p(0.2, 0.8), 5.0, 60.0), Range { start: 0.0, end: 5.0 });
    assert_eq!(clip_at(&p(59.0, 59.5), 5.0, 60.0), Range { start: 55.0, end: 60.0 });
}

#[test]
fn section_windows_cover_the_point() {
    let coarse = real("spiky_1791s");
    let p = coarse.peaks[0];
    assert!(p.window.start < p.start && p.window.end > p.end && p.window.end - p.window.start < 25.0, "{p:?}");
    // A two hour video's point is over the picker's 60 s.
    let long = graph(7200.0, |x| bump(x, 0.5, 0.02, 0.8)).unwrap().peaks[0];
    assert_eq!(long.window.end - long.window.start, section::MAX_WINDOW_S);
    let fine = graph(200.0, |x| bump(x, 0.5, 0.02, 0.8)).unwrap().peaks[0];
    assert_eq!(fine.window.end - fine.window.start, section::DEFAULT_WINDOW_S);
}

#[test]
fn a_section_has_its_own_clock() {
    let g = graph(600.0, |x| 0.1 + bump(x, 0.5, 0.02, 0.8) + bump(x, 0.8, 0.02, 0.4)).unwrap();
    let w = g.peaks[0].window;
    let plan = section::plan(w.start, Some(w.end), Some(600.0));
    let local = in_file(&g, plan.dl_start, plan.dl_end - plan.dl_start).unwrap();
    assert_eq!(local.peaks.len(), 1); // the other one isn't in the file
    assert!((local.peaks[0].start + plan.dl_start - g.peaks[0].start).abs() < 1e-9);
    for p in &local.points {
        let same = g.points.iter().find(|q| (q.start - p.start - plan.dl_start).abs() < 1e-6).unwrap();
        assert_eq!(same.level, p.level);
    }
    let len = plan.dl_end - plan.dl_start;
    assert!(local.points[0].end > -g.step && local.points.last().unwrap().start < len + g.step);
    assert!(local.points[0].start <= 0.0 && local.points.last().unwrap().end >= len);
    // A part without a peak keeps the line, a file outside the graph has nothing.
    assert_eq!(in_file(&g, 100.0, 20.0).unwrap().peaks, vec![]);
    assert_eq!(in_file(&g, 900.0, 20.0), None);
}

#[test]
fn opening_order() {
    let g = graph(100.0, |x| bump(x, 0.5, 0.03, 0.8));
    let r = |start, end| Some(Range { start, end });
    let all = OpenArgs { duration: 100.0, offset: 0.0, graph: g, stored: r(7.123, 9.5), marked: r(20.0, 28.0), link_s: Some(70.0), editing: false };
    let o = open(&all);
    assert_eq!((o.range, o.from), (r(7.123, 9.5), Some(From::Stored)));
    let o = open(&OpenArgs { stored: None, ..clone(&all) });
    assert_eq!((o.range, o.from), (r(20.0, 28.0), Some(From::Marked)));
    let no_mark = OpenArgs { stored: None, marked: None, ..clone(&all) };
    let o = open(&no_mark);
    assert_eq!((o.range, o.from), (r(70.0, 75.0), Some(From::Link)));
    let peak_only = OpenArgs { link_s: None, ..clone(&no_mark) };
    let o = open(&peak_only);
    assert_eq!(o.from, Some(From::Peak));
    let (s, e) = o.range.map(|r| (r.start, r.end)).unwrap();
    assert!(s < 50.0 && e > 51.0 && e - s == clip::DEFAULT_CLIP_S);
    // A link time past the end says nothing.
    assert_eq!(open(&OpenArgs { link_s: Some(500.0), ..clone(&no_mark) }).from, Some(From::Peak));
    // Nothing known, and an edited sticker whose clip wasn't found: the caller's default.
    let o = open(&OpenArgs { graph: None, ..clone(&peak_only) });
    assert!(o.range.is_none() && o.from.is_none() && o.graph.is_none());
    let o = open(&OpenArgs { editing: true, ..clone(&peak_only) });
    assert!(o.range.is_none() && o.graph.unwrap().peaks.len() == 1);
    // The link's time is the video's, the range the file's.
    let o = open(&OpenArgs { offset: 60.0, duration: 30.0, ..clone(&no_mark) });
    assert_eq!(o.range, r(10.0, 15.0));
}

fn clone(a: &OpenArgs) -> OpenArgs {
    OpenArgs { duration: a.duration, offset: a.offset, graph: a.graph.clone(), stored: a.stored, marked: a.marked, link_s: a.link_s, editing: a.editing }
}

/// The JSON Kotlin sends: absent keys, and a graph that went through JSON once.
#[test]
fn over_json() {
    let g = serde_json::to_value(graph(100.0, |x| bump(x, 0.5, 0.03, 0.8))).unwrap();
    let o = crate::dispatch("replay_open", &json!({"duration": 100.0, "graph": g})).unwrap();
    assert_eq!(o["from"], "peak");
    let c = crate::dispatch("replay_clip", &json!({"peak": o["graph"]["peaks"][0], "length": 5.0, "duration": 100.0})).unwrap();
    assert_eq!(c, o["range"]);
    assert_eq!(crate::dispatch("replay_open", &json!({"duration": 9.0})).unwrap(), json!({"range": null, "from": null, "graph": null}));
    assert!(crate::dispatch("replay_clip", &json!({})).is_err() && crate::dispatch("replay_x", &json!({})).is_err());
}

/// `cargo test print_real -- --ignored --nocapture`: what each real graph gives.
#[test]
#[ignore]
fn print_real() {
    let dir = concat!(env!("CARGO_MANIFEST_DIR"), "/tests/heatmaps");
    let mut names: Vec<_> = std::fs::read_dir(dir).unwrap().map(|f| f.unwrap().path()).collect();
    names.sort();
    for f in names {
        let v: Value = serde_json::from_str(&std::fs::read_to_string(&f).unwrap()).unwrap();
        let g = section::probe(&v).replay;
        println!("{}", f.file_stem().unwrap().to_string_lossy());
        for p in g.iter().flat_map(|g| &g.peaks) {
            println!("   {:.1}-{:.1} s (point {:.0}) rise {:.2} window {:?}", p.start, p.end, p.start / g.as_ref().unwrap().step, p.rise, p.window);
        }
    }
}
