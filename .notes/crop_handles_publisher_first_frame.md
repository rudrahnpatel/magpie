# Cut-out first frame, crop handles, pack publisher (2026-12-22)

Three fixes from one round of phone feedback.

## 1. Animated cut-out showed a white silhouette as its first frame

### What
A Remove-background animated sticker (Person · fast) showed, when idle in WhatsApp, a solid
white figure of the person with no picture. WhatsApp shows frame 0 whenever the sticker isn't
playing, and the loop comes to rest on it.

### Evidence
- The sticker from the phone (`pack_12uqdp3090b/s_9qaghnr7np.webp`, 25 fps, 39 frames, q75,
  ffmpeg path) decodes to frame 0 = 129 890 opaque pixels, **100 % pure white**, carried by a
  508-byte VP8 chunk; frames 1+ are the real picture (8-11 % white = only the outline ring).
- The native-encoder sticker from the same pack (`s_wygw943lsm`) has a normal frame 0.
- Reproduced on the host with the exact `CutoutEncode` graph under ffmpeg 7.1.3 (the phone's
  major version) and n9.1: a testsrc2 proxy chunk, a moving round PGM mask sequence,
  `-ss 0.41 / 0.42 / 0.45` → frame 0 all white; `-ss 0.40 / 0.43 / 0.47` → fine.

### Root cause
The picture comes from `-ss rel` into the 25 fps proxy chunk. After the seek, the first frame
the decoder keeps sits up to one frame *after* 0 (e.g. 0.01-0.03 s); `fps=25` rounds that to
output slot 1 when it is past half a frame. The mask input (`image2`, `-start_number k0`)
starts exactly at 0. The final `overlay` has the **ring as its main input**, and framesync
emits a main frame even when the secondary (the alphamerged subject) has nothing yet. So frame
0 was the dilated mask filled white, alone. Whether a clip hit it depended on the start time
modulo 40 ms, which is why only some cut-outs showed it.

### Fix
`[0:v]fps=$fps:start_time=0,...`: the fps filter fills slot 0 with the first picture frame, so
both streams start at 0 and stay aligned (mask frame k ↔ picture frame k, as the fringe tests
in remove_background.md require). `setpts=PTS-STARTPTS` would also work but shifts the picture
by up to a frame against the masks.

### Guard
`validate::check_new_animated_sticker` (= `check_animated_sticker` + `check_first_frame_content`)
runs where a file is made or accepted: the post-encode `check_sticker` JNI call,
`encode_anim_webp`, and `Store::add_sticker` (`check_new_sticker`). Stored packs
(`pack_status`, every Library listing) stay structural only, so a pack already in WhatsApp
never turns "not ready" under the newer rule and listing decodes nothing. The content check
decodes the
first 7 canvases (libwebp `WebPAnimDecoder`) and rejects a file whose frame 0 is ≥ 90 % one
colour (4 bits per channel) over its opaque pixels, **shaped like a subject** (opaque count
< 97 % of its bounding box), while some later frame is < 60 % one colour. A clip that opens
on a flat full-frame card (fade from black) is still allowed. Undecodable files are left to
the structural checks. In the app a rejection during a cut-out encode falls into
`cutoutOrPlain`'s fallback (plain sticker + "Cut-out encode failed"), so it never ships
silently. Fixtures: `core/tests/fixtures/real_cutout_white_first.webp` (bug) and
`real_cutout_ok.webp` (fixed graph), both ffmpeg 7.1.

## 2. Crop box: corner and edge handles

### What / how
`ui/CropOverlay.kt` (moved out of EditorScreen; used by the video editor, Photo + sound and
the carousel's per-slide crop) has one `awaitEachGesture` loop:
- touch down → `CropDrag.hit` picks a corner (a square reaching 40 dp each way from the corner,
  so even a box flush with the picture's edge, as Full or 1:1 on a portrait video, has a full
  40 × 40 dp area on screen; capped at a third of a small box so its middle stays grabbable),
  an edge's middle part (28 dp each side of the line), or nothing (= move);
- past the touch slop, a handle drag calls `CropDrag.drag(startCrop, …, totalTravel)`
  (absolute from the start, so clamping never accumulates drift); a move pans as before;
- a second finger switches the gesture to pinch/pan for the rest of it;
- thirds grid while a finger is down, the held handle drawn thicker.

`media/CropDrag.kt` is pure maths on `Crop` (unit-tested in `CropDragTest`):
- **Ratio chip**: corner scales about the opposite corner by the mean of the two axes' factors
  (follows the diagonal); edge scales about the opposite edge, centred across it, slid back
  inside the frame. Clamped to the room from the anchor and to `MIN_SCALE`.
- **Full**: free resize; only the dragged sides move, each ≥ `MIN_SCALE` of the frame (keeps
  `scale ≥ MIN_SCALE`, so `Crop.box` reproduces it exactly). The shape is stored as
  `Crop.free` (pixel w/h); `Crop.ratio()` uses it only for Full, and a chip tap (`Crop(a)`)
  clears it. Everything downstream (`job.ratio`, content size, ffmpeg/native crop, cut-out
  region) reads `ratio()`/`norm()`, so a free box needs no other change.
- `Crop.box()` returns plain floats (`norm()` wraps it in RectF), because JVM unit tests have no
  working `RectF`.

## 3. Pack publisher

### What
WhatsApp shows `sticker_pack_publisher` under the pack name; it was hard-coded "share2stik".
Now: Settings → **Publisher name** (stored as `default_publisher` in packs.json), a per-pack
publisher in the Library's **Edit pack** dialog (`publisher_custom`), and when both are empty
the **pack's own name**.

### Why the pack name as the fallback
WhatsApp requires a non-empty publisher (the official validator rejects an empty one, ≤ 128
chars). The pack name is always valid (already sanitised), carries no brand, and needs no
setup. "Me" was the other candidate, but recipients see the publisher too and "Me" reads as
them. A blank-looking string (a lone space) would pass the sample validator's `isEmpty` check
but is untested in WhatsApp and could be trimmed and rejected, so it wasn't used.

### How
- `store.rs`: `effective_publisher(default, name)`; `sync_publishers` keeps every
  non-custom pack in step and bumps `image_data_version` for each one that changes. It runs on
  `load()`, so old packs with "share2stik" are migrated deterministically (same bumped version on
  every read until the next save writes it), and in `set_default_publisher`. `rename_pack`
  carries the publisher along for non-custom packs; `set_pack_publisher` sets/clears an
  override. New JNI methods: `set_pack_publisher`, `set_default_publisher`, `default_publisher`.
- Other WhatsApp-visible strings were checked: pack names default to "My sounds N", the tray icon
  is `StickerImage.writeTray` of the first sticker's bitmap, accessibility text is "Sound sticker: <title>". None carry the app
  name. The app's own label ("share2stik") still shows where WhatsApp names the source app;
  that is the app name, not pack data.
- Package id and provider authority are unchanged.

## Untested on a device
- The repro used synthetic footage (testsrc2 + a round moving mask), not a person clip; the
  buggy sticker's own job log was already rotated out, so its exact `-ss` is not confirmed.
- Stickers made before the fix keep their white frame 0; they have to be made again.
- The fixed cut-out graph on the phone's ffmpeg (same filter, `start_time` exists since 4.x).
- Corner/edge dragging feel, touch areas and scroll interplay on the phone.
- WhatsApp refreshing the publisher of already-added packs after the version bump.
