# Photo + sound (v1.2)

## What

A second way to make a sticker: a **photo** (shared to the app as `image/*`, or picked with the
system photo picker from the home screen's photo button) plus a **sound** from one of:

- (a) a reel / YouTube link, pasted or from the clipboard, downloaded with the existing yt-dlp path;
- (b) a local audio or video file (`OpenDocument` with `audio/*`, `video/*`);
- (c) a voice take recorded in the app (MediaRecorder, max 10 s, level meter).

The photo gets the same crop box and ratio chips as the video editor (transparent letterbox,
rounded corners, white outline); the sound gets the same clip selector and Rust clip rules. The
result is a **still** sticker with sound, saved into a still pack through the existing store,
validators and Quick add, then handed to the existing saved screen (Add to WhatsApp, Share as audio).

## How

- `ui/PhotoSoundViewModel.kt`: its own `AndroidViewModel` with a nullable `PhotoState` flow
  (null = flow closed). State: the decoded photo, crop, 512 preview, chosen `SoundSource` tab and a
  `PhotoSound` (None / Loading / Recording / Failed / Ready with waveform and range).
  - Link: `Core.extractLink` → `Downloader.download` under `YtDlp.fileLock` (with the first-run
    yt-dlp update), own progress callback.
  - File: `LocalImport.copy`.
  - Voice: `media/VoiceRecorder.kt`, file in the job dir; opens on the whole take
    (`Core.adjustClip(0, d, d, END)`), not the loudest 5 s.
  - All three then share one path: ffmpeg PCM → `Core.waveform` → range → `PhotoSound.Ready`.
  - Save: `Audio.encodeOpus` on the sound file, `StickerImage.compose(photo, crop, size)` →
    WebP + tray, fillers are the same full-size sticker with a near-invisible corner mark (distinct bytes, hash-deduped), `Core.addSticker`
    into a still pack (`createPack(..., animated = false)` for a new one), then
    `MainViewModel.showSaved(Editor.Saved, log)`.
- `ui/PhotoSoundScreen.kt`: photo with `CropOverlay` (made `internal` in `EditorScreen.kt`), ratio
  chips, live sticker preview, a segmented Link / File / Record row, the clip selector with an
  audio-only ExoPlayer, still packs as chips (+ "New pack"), Quick add, Make sticker, debug log.
- `media/PhotoImport.kt`: decodes the URI at once (share grants don't last), long side ≤1440 px,
  upright: `ImageDecoder` on API 28+ (applies EXIF), `BitmapFactory` + `ExifInterface` below.
- `media/VoiceRecorder.kt`: AAC/MP4 mono 44.1 kHz, `setMaxDuration(10 000)` + info listener,
  `maxAmplitude` mapped to a 50 dB meter, too-short takes (stop() throws) dropped.
- Hooks: manifest (`image/*` share filter, `RECORD_AUDIO`, optional microphone feature),
  `MainActivity` (route + back + image share; a video/link share closes the photo flow and a photo
  closes the video editor), `LibraryScreen` (photo button in the top bar and empty state),
  `MainViewModel.showSaved`.

```mermaid
flowchart LR
    P1[Share image/*] --> O[PhotoImport.load<br/>≤1440 px, upright]
    P2[Home photo button<br/>photo picker] --> O
    O --> C[Crop box + ratio chips]
    S1[Link / clipboard] --> Y[yt-dlp download]
    S2[Audio/video file] --> L[LocalImport.copy]
    S3[Record ≤10 s] --> V[VoiceRecorder m4a]
    Y --> W[ffmpeg PCM → Rust waveform]
    L --> W
    V --> W
    W --> R[Clip selector<br/>Rust adjust_clip ≤10 s]
    R --> E[ffmpeg → Opus]
    C --> I[compose → 512 WebP + tray<br/>fillers: corner mark]
    E --> A[Rust add_sticker<br/>still pack]
    I --> A
    A --> S[MainViewModel.showSaved<br/>→ saved screen, Add to WhatsApp]
```

## Why

- **Separate view model, not new `Editor` states.** The video editor is being changed in
  parallel (animation, remove-bg); keeping the photo flow in new files leaves only small hooks in
  shared files and avoids `MainViewModel.download()`, which writes `Editor.Preparing` and would
  fight the photo screen. A failed sound fetch stays on the photo screen (photo and crop kept)
  instead of going to the editor's failure page.
- **Still only.** A photo has no motion; WhatsApp packs are all-still or all-animated, so these go
  into still packs.
- **Fillers as marked copies.** Quick add's video fillers use neighbouring frames; a photo has
  none, and the fillers must be distinct files. They first drew the crop at 504/496 px, which broke
  the fill-the-canvas rule; now each carries a 2x2 alpha-6 mark in a different corner.
- **Clipboard read on tap only**: Android shows a "pasted from clipboard" notice; reading it
  silently when the screen opens would be surprising.
- **Recordings open on the whole take** because a ≤10 s voice note is already the clip you want;
  `defaultClip` (loudest 5 s) is for long videos.
