# YouTube's "most replayed" graph helps choose the clip

## What

For YouTube videos that have the graph:

- **Editor**: the graph over the filmstrip and over the whole-video strip, the clip opens on the best
  peak, and **Next peak** cycles through the ranked peaks with the clip's current length.
- **Section picker** (over 2 minutes): the graph over the whole timeline, a part around the best peak
  marked, all peaks as chips.
- No graph, or another site: nothing is drawn and no space is taken.

## How

### Getting it: no request, no extra argument

`Sections.fetch` already has yt-dlp write its info JSON (`--print-to-file "pre_process:%()j"`) in the
run that also downloads short videos. It was deleted unread for those; now `probe_info` reads it
first. `heatmap` is in it, also with the `android_vr` client (checked on the host for Shorts and long
videos). Reading the ~540 KB file takes 1-2 ms on a PC (release build); the phone's time is in the
debug log (`replay … read in N ms`). A failure there is logged and means "no graph".

### Which place opens the editor

```mermaid
flowchart TD
    J[info JSON] --> P["replay::parse<br/>validate, peaks (video's times)"]
    P --> S{over 2 min?}
    S -- yes --> K["picker: last window > link time ><br/>best peak's window > 0"] --> M[marked part] --> O
    S -- no --> O["replay::open<br/>graph shifted to the file's times"]
    O --> R{"first that exists"}
    R --> A["1 stored range (editing)"]
    R --> B["2 marked part"]
    R --> C["3 link's t="]
    R --> D["4 best peak"]
    R --> E["5 loudest 5 s, as before"]
    A & B & C & D & E --> F[range fixed] --> G["Proxy.focus(range), then start"]
```

`MainViewModel.start` settles the range before the proxy exists. `Proxy.focus` runs before
`Proxy.start`, so the first chunk built is the one under the peak and the start of the video isn't
encoded first. (No change was needed there.) Nothing arrives later, so nothing can move a clip the
user has touched; only the button does.

An edited sticker never gets a peak: with a stored range that wins, and when its old clip isn't found the
editor opens as before. The picker doesn't preselect a peak then either (`suggest = false`), because
the part picked there is what the old clip is searched in.

### Peaks (`core/src/replay.rs`)

1. **Validate.** 10-1000 points, every number finite, in order, no big holes; one bad point drops the
   whole graph. Real graphs run past the video (1803 s for a 1791 s one), so up to 2 points over is cut
   to the length; more means it isn't this video's.
2. **Smooth** with a triangle of about ±0.6 s, at least ±1 point. One point is 18 s in a half-hour
   video and its peaks are single points: more would erase them.
3. **Cut both ramps.** From each end, starting at the highest of the outer 5 %, walk down until the
   graph rises again by 0.04. That scales by itself: a Short's loop spike is seconds, a slow decay can
   be the whole video (then there is no peak). At least 2 % / 3 % of the video is cut in any case
   (0.5-10 s / 0.5-20 s).
4. **Local tops** whose prominence (height over the higher of the two dips beside it) is ≥ 0.05 and
   ≥ 12 % of their height, ranked by prominence, at least 5 % of the video apart (5-30 s), at most 5.
5. **Clip**: starts a lead-in (20 % of the clip, 0.2-1.5 s) before the *beginning* of the peak's
   point, because the moment is anywhere inside it. The picker's window covers the whole point, 10-60 s.

The drawn height is scaled so the highest part between the ramps fills the graph; otherwise the
opening spike (1.0) flattens a real peak of 0.15 into nothing. Without peaks it is drawn as it came.

### Lining up

The graph is kept in seconds and drawn with the same `(t - windowStart) / span` as the waveform, never
by index: file, info JSON and graph lengths all differ a little. For a section, `in_file` shifts it by
the start of the *download* (padding included) and drops peaks outside the file. Over the picker's
slider the inset is 2 dp, half of the Material thumb, where its track really starts.

## Why

- **Not the maximum:** in most graphs tried it is 0:00, and in Big Buck Bunny the closing seconds.
- **Prominence, not height:** a chorus at 0.27 in a video whose body is 0.17 is the moment; a plateau
  at 0.8 isn't.
- **Rules in Rust, one call (`replay_open`)** for shifting and the order, so the tests run the code the
  app runs. The JVM tests can't load the core.
- **Link time now also counts in the editor.** It used to reach only the section picker; a 1-minute
  video shared with `t=30` opened on its loudest part. It applies with or without a graph.

## Checked

`core/tests/heatmaps/` has 12 real graphs (numbers only, no titles or ids; one video without a graph):
none for the looping Shorts, the steady decay and the closing climb, and the expected peaks for the
others (`cargo test print_real -- --ignored --nocapture` lists them). Rendered on the host at 360 dp.

Not checked on a phone: the graph over real thumbnails and above the playing preview's slider (only the
picker without a preview was rendered), the read time, and TalkBack.

## Limits

- The peak is where people *returned to*, not always the moment itself: expect to nudge the clip.
- A peak right after the opening can merge with its ramp and be skipped.
- Photo + sound downloads don't use the graph.
