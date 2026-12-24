<p align="center"><img src="docs/icon-512.png" width="128" alt="Magpie icon"></p>

# Magpie

Make WhatsApp **stickers with sound** from reels and videos. Share an Instagram reel or a
YouTube video/short to Magpie, pick up to 10 seconds, crop it, and add it to WhatsApp as a
looping **animated sticker** with the clip's sound (or a still one).

**[Download the latest version](https://github.com/rudrahnpatel/magpie/releases/latest)** (Android 8 or newer, arm64)

<table>
<tr>
<td align="center" width="33%"><img src="docs/screens/crop.png" width="240" alt="Pick up to 10 seconds and crop it"><br>Pick up to 10 seconds and crop it</td>
<td align="center" width="33%"><img src="docs/screens/text.png" width="240" alt="Add text and drag it anywhere"><br>Add text and drag it anywhere</td>
<td align="center" width="33%"><img src="docs/screens/cutout.png" width="240" alt="Remove the background"><br>Remove the background</td>
</tr>
<tr>
<td align="center" width="33%"><img src="docs/screens/home.png" width="240" alt="Your packs, with sound"><br>Your packs, with sound</td>
<td align="center" width="33%"><img src="docs/screens/photos.png" width="240" alt="A whole Instagram post at once"><br>A whole Instagram post at once</td>
<td align="center" width="33%"><img src="docs/screens/pack.png" width="240" alt="Edit, tag and share a pack"><br>Edit, tag and share a pack</td>
</tr>
</table>

## What it does

1. **Share** a reel / YouTube link to Magpie from the Android share sheet (or share a video
   file). Or start in the app, from the row at the bottom of the home screen: **Paste link**, **Video**
   or **Photo + sound**. Paste link reads the clipboard only when you tap it.
2. It **downloads** the video with yt-dlp at SD quality (720p at most), showing real progress
   (percent, size, speed, ETA), and opens the **editor**:
   - the video, large, with a **crop box** (drag a corner or edge to resize, drag inside to move, pinch to resize; a ratio chip keeps its ratio, Full resizes freely; outside is dimmed, thirds grid while held) and
     shape chips **1:1 · 16:9 · 4:3 · 3:4 · Full**. Non-square crops sit centred on WhatsApp's
     512×512 canvas with a transparent letterbox; the rounded corners (and the optional
     white outline) go around the picture itself;
   - a **filmstrip** timeline with a thin waveform under it and draggable start/end; "Play clip"
     loops the selection with sound. The selection opens on the loudest 5 seconds and can stretch
     to **10 seconds** (WhatsApp's limit for sticker sounds from sticker apps);
   - for YouTube videos that have one, the **most replayed** graph over the timeline: see
     [Most replayed parts](#most-replayed-parts).
3. **Animated** (default) or **Still**:
   - *Animated*: the selected clip as a looping animated WebP. The crop always **fills** the
     sticker (1:1 is 512×512, 16:9 is 512×288). WhatsApp caps animated stickers at 500 KB, so a
     **Smooth or sharp** slider (folded away under the sticker's preview) picks the frame rate (25, 20, 15, 12 or 10 fps, never lower) and
     the app finds the best picture that fits: it lowers the *detail* (renders the crop softer,
     still full size) and the quality, never the size on screen. "Auto" (the Smooth end) picks
     the smoothest frame rate that still looks good. All five stops are encoded in the
     background, so moving the slider swaps instantly (a tick marks the finished ones); until a stop
     is done the line beside the preview shows an estimate ("≈ 470 KB est."). It always compresses to fit: a long
     busy clip at a high fps just gets a softer picture, with a quiet note that a lower fps is
     sharper. Only if even the softest picture can't fit does it save at a lower fps, and say so.
   - *Still*: one frame (slider), 512×512 static WebP ≤100 KB.
   - **Remove background** (both kinds): cuts the subject out on the phone and puts it on a
     transparent 512×512 sticker, filling the canvas, with a white outline that follows its
     shape. For *Animated* every frame of the clip is cut out once (15 per second, "Cutting out
     frame 34 of 80…") and kept, so changing the crop, the Smooth or sharp slider or quality
     never cuts out again; moving the clip only cuts out the new frames. Two models:
     **Person · fast** (ML Kit Selfie Segmentation, in the app, people only, the default) and
     **Any subject** (ML Kit Subject Segmentation, objects and animals too, slower; Google Play
     services downloads it the first time). *Still* uses Any subject. When no subject is
     found, the model is missing or the cut-out fails, the sticker keeps its background and the
     editor says why.
     **Save both** (shown while Remove background is on) makes two stickers in one go, the cut-out
     and the normal one, next to each other in the pack.
   - **Outline**: a white border around a normal sticker, off by default; the app remembers your
     last choice. Also in Photo + sound and carousels. Cut-outs always have their own outline.
4. **Make sticker** encodes the clip as mono Opus (32 kbps, loudness-normalised) and saves the
   sticker into a pack of the same kind (WhatsApp packs are all-animated or all-still), or a
   new one ("My sounds 1", …). The settings used (fps, size, quality, crop) are stored with it.
5. **Add to WhatsApp** sends the pack to WhatsApp. A pack needs at least 3 stickers:
   - **Add 2 copies to fill the pack** (on by default for a pack with fewer than 3) fills the gap with
     copies of the new sticker (still: nearby frames; animated: the same clip, made distinct by an invisible pixel), so you can add it right away and then, in
     WhatsApp, hold the sticker and choose *Add to favourites*. Real stickers you add later replace
     the copies one by one.
   - Or keep adding sounds; until a pack has 3, a note says how many are missing.
   - After a pack is in WhatsApp, new stickers show **Update in WhatsApp**.
6. **Share as audio** sends just the clip as an audio file, no pack needed.
7. The **home screen** shows each pack as a shelf of big stickers: tap one to play it (an animated one
   moves while its sound plays), the pencil to edit it, hold for more (emoji, move to another pack,
   delete). Tap a pack's name to open it: all its stickers, sharing as a file, name and publisher,
   delete.
8. **Move stickers between packs** (home, once there are two packs of one kind): tick two or more packs, then hold a
   sticker and drag it to another place or another pack. Two packs stand side by side, three or more lie
   under each other and each scrolls to the right; near an edge the lists scroll by themselves. While you
   arrange, a pack may hold more than 30, so two full packs can swap stickers. The **+** at the top
   brings in another pack, or makes a new one. Nothing changes until **Save**, and then all of it at once.
   A pack's icon is its first sticker. Packs that are in WhatsApp need *Update in WhatsApp* afterwards.

## Editing a sticker

- The **pencil** reopens the editor with the sticker's clip, crop, frame rate, background and outline
  as they were. **Save changes** puts the new version in the old one's place; if the pack is in
  WhatsApp, the next screen offers *Update in WhatsApp*. Nothing changes until it's saved.
- A cut-out has a second button, **Restore background**: one tap, no editor, same crop, clip and
  sound. Choose *Replace this sticker* or *Keep both*. A normal video sticker has **Remove background**
  in the hold menu and in the editor.
- For this the app keeps a short piece of the video (the clip and 5 s on each side, 2 to 5 MB) or the
  photo with each new sticker. *Settings → Edit projects* shows the space used and can clear it;
  the stickers stay, but can't be edited any more.
- **Older or imported stickers** (and ones restored from a backup without videos) have no such piece. The app downloads the video again from the
  sticker's link, or you pick it from the phone, and it finds the old clip by its sound; the old crop
  comes back too if it was recorded. When it can't find the clip it says so. Old photo stickers
  can't be re-edited, only moved or given other emoji.
- Changing Animated to Still (or back) moves the sticker to a pack of that kind.

## Instagram photo posts

A link to a post **without video** (a meme picture, a carousel of photos; yt-dlp says "There is no
video in this post") opens Photo + sound instead of failing. One picture is pre-loaded; a carousel
shows a grid: tick the slides (Select all), tap one to crop it (default centre 1:1), **Make N
stickers**. Plain still stickers with no sound by default, or add one sound to all of them. A batch
fills the chosen pack up to 30 and continues in "name 2" (a new pack is named after the account).
yt-dlp doesn't expose a photo post's song when logged out, so the song is something you add (or type
a song name in the Link field). Video slides in a carousel are skipped. Details in
[`.notes/instagram_photo_posts.md`](.notes/instagram_photo_posts.md).

## Most replayed parts

YouTube knows which parts of a video people go back to, and gives that graph for many videos (not
all, whatever their views). When it's there:

- the editor draws it over the timeline and opens with the clip on the best peak. **Next peak** goes
  through the others (at most 5) and keeps the clip's length. Only that button moves the clip;
- in **Pick a part** (videos over 2 minutes) it runs over the whole timeline, a part around the best
  peak is marked already, and the peaks are chips with their time;
- the start and the end of a video don't count: everyone watches the first seconds and Shorts loop.
  If nothing stands out, no part is suggested;
- YouTube's graph has about 100 points, so in a 30-minute video one covers 18 s. The app says
  "approximate" when a point is longer than the clip.

A link with a time (`t=83`) opens at that time instead, in the editor too, and a sticker you edit again keeps
its own clip. Without a graph, and for other sites, nothing of this shows. Details in
[`.notes/youtube_replay_graph.md`](.notes/youtube_replay_graph.md).

## Long videos

Videos longer than **2 minutes** (and live streams, or links whose length is unknown) are not
downloaded whole. After "Checking video…" the **Pick a part** screen opens:

- a low-res preview of the video streams right there (360p at most), with a scrub bar and the
  time; **Start here** and **End here** set the part at the playhead, or type the times
  (`12:03`, `1:02:03`, `1m23s`). End starts at Start + 10 s; a part is 1 to 60 s;
- a YouTube link with a timestamp (`?t=83`, `&t=1m23s`, `#t=1m23s`) opens at that time;
- if the preview can't play (some sites, expired or blocked links), the thumbnail shows and the
  typed times still work;
- **Download this part** fetches only that part plus 3 s on each side; the editor then opens
  with the part selected and the title shows where it is ("12:03–12:13 of 24:51");
- **Download the whole video** keeps the old behaviour.

Shorter videos and reels work exactly as before, with no extra wait: the same yt-dlp run checks
the length and downloads. Measured on a computer, on a 10-minute YouTube video a 16 s part took 12 s and 7 MB at 720p
instead of 58 s and 197 MB for the whole video (2 s and 2 MB vs 10 s and 32 MB at 360p). At
720p YouTube sends a part at about real time, so expect a 16 s part to take about 16 s on the phone.
Details in [`.notes/long_video_sections.md`](.notes/long_video_sections.md).

## Sharing and backing up packs

- **Share a pack**: open the pack and tap **Share as a file** (ready packs only): it makes one `.stickerpack` file and
  opens the share sheet. It holds the stickers, sounds, icon and the publisher name shown in
  WhatsApp, and nothing else about you: no links, no dates, no file names of your own videos, and the
  sounds' hidden metadata is removed.
- **Import a pack**: the **Import pack** button on the home screen, or open / share the file into the
  app from a chat or file manager. A preview (name, publisher, stickers, tap to hear) comes first.
- **Back up**: *Settings → Back up all packs* saves all packs, unfinished ones too, to one file where
  you choose, and reads it back to check it. **Restore from a backup** brings them back with their identifiers, so
  WhatsApp recognises them; packs that are already in the app are kept unless you pick Replace.
- **Include videos for editing** is asked each time you back up, with its size (2 to 5 MB per sticker,
  off by default). With it, restored stickers can be edited just like before; without it they come back,
  but can't be fully edited, and the restore screen says so. Tick it before you uninstall the app or
  change phones. Shared packs never contain these videos. The phone needs about the backup's size free
  to make one, and twice that to restore it.

About 0.4 MB per animated sticker with sound, so a full pack of 30 is around 13 MB; still stickers
are far smaller. Some chat apps offer the file only as a download: save it, then use the Import
button. The format and its safety rules are in
[`.notes/pack_backup_and_sharing.md`](.notes/pack_backup_and_sharing.md).

## Settings

The gear on the home screen opens Settings, your own things first:

- **Your stickers**: the **publisher name** WhatsApp shows under a pack's name (empty: each pack shows
  its own name; one pack can have its own, set on the pack's page; changing either makes WhatsApp refetch
  the pack), where the editor's **Smooth or sharp** slider starts, and the **sharper encoder** switch.
- **Backup and storage**: back up and restore, **Edit projects** (the space used by the pieces kept for
  editing, with a **Clear** button) and **Clear cache** (downloaded videos, work files and yt-dlp's cache;
  packs stay).
- **Updates**: the app's own (see *Releases & updates*) and the downloader's. yt-dlp updates itself on
  first launch and then at most once a day, in the background; the first download waits for that first
  update ("Updating yt-dlp…"), because the bundled version is too old for Instagram.
- **About**: versions and the font's licence.
- **Troubleshooting**: **Force IPv4** (on by default): yt-dlp runs with `-4`. On some networks the phone
  has an IPv6 address but no working IPv6 route: Instagram and YouTube then hang for minutes. With IPv4 a
  reel resolves in a few seconds. **Debug mode** (off by default): the download and editor screens show a
  live, scrolling log of everything at CLI level: the exact yt-dlp and ffmpeg command lines, every
  stdout/stderr line, yt-dlp update attempts, every animated-sticker probe and encode, step timings and the
  full final error, with **Copy** and **Share**; the last 8 job logs stay readable under *Recent job logs*.
  The same lines go to logcat under the tags `share2stik.*` (`adb logcat -s 'share2stik.*'`).

### Photo + sound (v1.2)

Put a sound on a photo: share a photo to Magpie, or tap **Photo + sound** on the home
screen (system photo picker). Crop it with the same box and ratio chips as videos (1:1, 16:9,
4:3, 3:4, Full; transparent letterbox), then give it a sound from one of three visible tabs:

- **Link**: paste a reel or YouTube link (the paste button reads the clipboard and starts at
  once); the sound is downloaded with the same yt-dlp path as shared links.
- **File**: any audio or video file on the phone.
- **Record**: a voice take of up to 10 s with a level meter (microphone permission is asked the
  first time you tap Record).

The same clip selector (waveform, Play clip, 10 s max) trims the sound. The result is a
**still** sticker with sound, saved into a still pack with the usual checks, copies to fill the pack
(the picture made distinct by an invisible mark) and Add to WhatsApp.

Downloads and work files live in the app cache and are removed once the sticker is made (left-
overs older than 6 hours are cleaned at start).

## Requirements

- Android 8.0+ (API 26), arm64 phone (default build).
- **WhatsApp 2.26.48.10 or newer** for sticker sounds. Older versions add the pack without sounds.
- Internet for downloads. Only public reels/videos work: private, login-only or age-restricted
  ones fail with a message saying so.

## Build

Needs the Android SDK (platform 36, NDK 29.0.14206865), JDK 17+ for Gradle, and Rust via rustup
with the Android targets and cargo-ndk:

```sh
rustup target add aarch64-linux-android x86_64-linux-android
cargo install cargo-ndk
echo "sdk.dir=$HOME/Android/Sdk" > local.properties
./gradlew assembleDebug
```

`assembleDebug` runs the `buildRustCore` task first (cargo-ndk → `app/src/main/jniLibs/`).
It uses `~/.cargo/bin/cargo` unless `-Pshare2stik.cargo=/path/to/cargo` or `$CARGO` is set.

- Default ABI: `arm64-v8a` only. For an x86_64 emulator:
  `./gradlew assembleDebug -Pshare2stik.abis=arm64-v8a,x86_64`
- Rust tests: `cd core && cargo test`
- JVM unit tests: `./gradlew testDebugUnitTest` (the first run downloads an Android jar for Robolectric)
- Pictures of the real screens, drawn on the PC with made-up stickers: `(cd core && cargo build --release)`, then
  `./gradlew testDebugUnitTest --tests '*ScreenshotsTest' -Pmagpie.shots=/some/folder`

The APK lands at `app/build/outputs/apk/debug/app-debug.apk`.

## Install

```sh
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

or copy the APK to the phone and open it (allow "install unknown apps" for your file manager).

## Releases & updates

The app updates itself from **GitHub Releases**: on start (release builds, at most every 6 h) it
asks `api.github.com/repos/<repo>/releases/latest`, skips drafts and pre-releases, and if the tag
(`v1.2.3` or `v1.2.3+45`) is newer than the installed versionName/versionCode it prompts
**Later / Skip this version / Update**. Update downloads the `.apk` asset with progress and opens
Android's installer (asking for "Install unknown apps" the first time). *Settings → Check for
updates* shows the installed version and has **Check now**.

- **Repo setting:** `share2stik.updateRepo=<owner>/<name>` in `gradle.properties` (or
  `-Pshare2stik.updateRepo=...`), baked in as `BuildConfig.UPDATE_REPO`. Empty
  turns the updater off and Settings says so. The repo must be public: no token ships.
- **Signing:** release builds, and debug builds on a machine that has the key, are signed with a dedicated key, `~/.android-keys/share2stik-release.jks`,
  through the gitignored `key.properties` in the repo root:

  ```properties
  storeFile=/home/<you>/.android-keys/share2stik-release.jks
  storePassword=...
  keyAlias=share2stik
  keyPassword=...
  ```

  Without it `assembleRelease` gives an unsigned APK. **Back up the keystore and
  key.properties** somewhere safe: Android only installs an update signed with the same key, so
  a lost key means existing installs can never update again.
- **Releasing:** bump `versionName` *and* `versionCode` in `app/build.gradle.kts`, commit, then

  ```sh
  tool/release_android.sh [notes.md]
  ```

  It builds the signed arm64 release APK as `build/release/magpie-<version>.apk`, checks it
  isn't debug-signed, and runs `gh release create v<version>` when `gh` is logged in and the repo
  is set; otherwise it prints the manual steps.
- Debug builds don't auto-check for updates. When `key.properties` is there they carry the release key, so
  a release installs over them and the packs stay. A debug build made without the key can't be updated
  that way: back the packs up first (*Settings → Back up all packs*, with **Include videos for editing** ticked to keep
  them editable), uninstall, install, restore.
- R8/minify is off: youtubedl-android, the JNI core and the WhatsApp provider would need keep
  rules, and the APK is almost all native payload, so shrinking saves little.

## How it's built

- `core/` — Rust: link parsing, clip rules (10 s max, 5 s default), waveform peaks, most-replayed peaks, the sticker
  pack store and checks of every file against WhatsApp's limits. One JNI call
  (`NativeCore.call(method, json)`).
- `app/` — Kotlin + Jetpack Compose (Material 3, always dark, set in Google Sans Flex under the SIL Open Font License): share target, screens, the WhatsApp
  ContentProvider and add intent, yt-dlp + ffmpeg via
  [youtubedl-android](https://github.com/JunkFood02/youtubedl-android).

More in [`.notes/share2stik_architecture.md`](.notes/share2stik_architecture.md); the look and the screens are in
[`.notes/magpie_brand_and_ui.md`](.notes/magpie_brand_and_ui.md).

## Known limits

- yt-dlp breaks when Instagram/YouTube change things. It updates itself daily; *Settings →
  Downloader → Update* (also offered on the error screen) fetches the latest at once.
- Downloads use IPv4 by default (see Settings). Network errors and timeouts say so and point to
  *Force IPv4*; only real login/private/rate-limit errors say "needs a login".
- YouTube is fetched with yt-dlp's `android_vr` client first: it skips the JavaScript challenge
  that takes ~25 s to solve on a phone. That client often only offers 360p (format 18); if it
  fails, the app retries with yt-dlp's default clients.
- Animated WebP is not an efficient video format: a busy 8 s clip only fits 500 KB at low fps
  or reduced detail. Shorter clips look much better.
- Sticker encodes read a fast working copy of the video (25 fps, short side 512, built in the
  background in 10 s pieces, starting at the selection; whole video if ≤2 min). Right after a
  share the sticker preview can take a few seconds while the piece under the selection is made.
- The APK is large (about 80 MB for arm64) because it bundles Python, yt-dlp and ffmpeg. The first
  start of a download unpacks them, which takes a few seconds once.
- Long videos: only the picked part (up to 60 s) is downloaded; live streams can't be cut.
- Up to 30 stickers per pack and 10 packs (WhatsApp limits). A pack is animated or still, never mixed.
- WhatsApp may show only packs it can validate: if it rejects a pack, its error message is shown.
- The in-app updater checks this repo's releases (see *Releases & updates*).

## Licence

Copyright (C) 2026 Rudra Patel. Magpie is free software under the
[GNU General Public License v3.0](LICENSE): you may use, change and share it, and if you share it, changed or not,
you share its source under the same licence. It comes without any warranty.

Parts by others keep their own licences, among them youtubedl-android (GPL-3.0), libwebp (BSD-3-Clause),
Google Sans Flex (SIL Open Font License) and Google ML Kit (Google's own terms, not open source).
