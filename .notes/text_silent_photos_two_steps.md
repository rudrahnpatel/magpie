# Text on stickers, silent photos, the editor in two steps

## Text (`media/Caption.kt`, `ui/CaptionRow.kt`)
- **What:** a top and a bottom text (60 characters each) on photo, still and animated stickers, cut-outs included.
  Not on carousel batches: one text for ten different pictures is rarely wanted.
- **How:** white letters with a black edge, readable on any picture and on light and dark chats. The size fits itself
  (72 px down to 28, whole words, at most 152 px high), so there is no size or colour control. Drawn with
  `StaticLayout`, so Gujarati, Hindi and emoji are shaped by the system font.
- A text sits in the empty strip next to a wide picture as far as it fits, and only then covers the picture.
- Animated: it is part of the overlay PNG that already carries the outline and the corner marks, so neither encoder
  changed and it doesn't move between frames (cheap to encode). For cut-outs it is in the layer above the subject.
- `Job.caption` is part of `Job.key` (decoded frames, files) but not of `Job.modelKey`: the size model isn't measured again.
- Stored in `EditSettings.caption`. `fromJson` cleans it, because shared pack files are untrusted.

## Photos without a sound (`PhotoState.silent`)
The core and the carousel batch already allowed it; only the single photo screen insisted. The button then says
"Make silent" ("Save without sound" when an edit would drop a sound), so it never happens unnoticed. While a sound is
loading the button waits. Screen reader text says "Sticker: …" instead of "Sound sticker: …".

## Two steps (`Editor.Ready.finishing`, `MainViewModel.next` / `back`)
- **Why:** every crop or trim change restarted an encode whose result was below the fold.
- Step 1: crop, clip, text. Only a cheap still preview is drawn. The proxy (working copy) still builds, so step 2 starts fast.
- Step 2: the sticker fills the stage; kind, background, outline, fps, emoji, copies, pack. Encoding and cutting out
  start here, at once; later changes wait 600 ms as before.
- Back returns to step 1 and keeps finished encodes: Next with nothing changed shows them again.
- One-tap background changes skip both steps, as before.
