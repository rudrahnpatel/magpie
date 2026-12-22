# Text on stickers, silent photos, the editor in two steps

## Text (`media/Caption.kt`, `ui/CaptionRow.kt`)
- **What:** up to 4 text layers (60 characters each) on photo, still and animated stickers, cut-outs included. Drag to
  move, pinch or slider to resize, snaps to the middle. In a carousel each slide has its own.
- **Where:** a Crop | Text switch. In Text the stage shows the sticker's 512 canvas (`TextStage`), because a place on the
  picture isn't a place on the sticker: a wide crop has empty strips a text may use. While typing the stage shrinks
  instead of hiding (`MakeLayout(keep)`).
- **Live:** previews are kept without words (`Editor.Ready.preview`, `PhotoState.preview`) and the screen draws the words
  over them (`Captioned`), with the same code that draws the saved sticker. Moving a text makes no picture and no encode.
- White letters with a black edge, readable on any picture and on light and dark chats, so no colour control.
  `StaticLayout` shapes Gujarati, Hindi and emoji. A size at which words would break or leave the canvas is lowered;
  the check uses the laid out line widths, since `measureText` came out too small for Gujarati.
- `Caption.settled`: a drag starts from the place and size as drawn, not as stored.
- Animated: part of the overlay PNG that already carries the outline and the corner marks, so neither encoder changed.
  For cut-outs it is in the layer above the subject.
- `Job.caption` is part of `Job.key` (decoded frames, files) but not of `Job.modelKey`: the size model isn't measured again.
- Stored in `EditSettings.caption` as layers; `fromJson` cleans it (shared pack files are untrusted) and still reads the
  first version's top/bottom pair.

## Remove background for photos (`PhotoSoundViewModel.picture`)
The still cut-out of the video editor (Play services subject model), on the photo's crop. Waits 350 ms after the crop
rests; saving reuses the picture on screen. If nothing is found the background stays, the screen says why, and the
sticker is stored as not cut out. The tile's one-tap "Restore background" stays video only: a photo opens its editor.

Carousels: `PostUi.looks` holds each slide's crop, texts and cut-out (`SlideLook`); while a slide is open they live in
`PhotoState`, so the single-photo code works on it unchanged. The grid's tile switches the cut-out for all ticked
slides. The batch goes on when one slide can't be cut out and says how many kept their background.

## Photos without a sound (`PhotoState.silent`)
The core and the carousel batch already allowed it; only the single photo screen insisted. The button then says
"Make silent" ("Save without sound" when an edit would drop a sound), so it never happens unnoticed. While a sound is
loading the button waits. Screen reader text says "Sticker: …" instead of "Sound sticker: …".

## Two steps (`Editor.Ready.finishing`, `MainViewModel.next` / `back`)
- **Why:** every crop or trim change restarted an encode whose result was below the fold.
- Step 1: crop, clip, text layers. Only a cheap still preview is drawn. The proxy (working copy) still builds, so step 2 starts fast.
- Step 2: the sticker fills the stage; kind, background, outline, fps, emoji, copies, pack. Encoding and cutting out
  start here, at once; later changes wait 600 ms as before.
- Back returns to step 1 and keeps finished encodes: Next with nothing changed shows them again.
- One-tap background changes skip both steps, as before.
