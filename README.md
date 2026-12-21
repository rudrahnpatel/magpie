# share2stik

Make WhatsApp **sound stickers** from reels and videos. Share an Instagram reel or a YouTube
video/short to share2stik, pick up to 10 seconds of its sound, pick the frame for the sticker
picture, and add it to WhatsApp.

## What it does

1. **Share** a reel / YouTube link to share2stik from the Android share sheet (or share a video
   file, or pick one from the gallery with the video button).
2. It **downloads** the video with yt-dlp at SD quality (720p at most) and shows a **clip
   selector**: video preview, waveform with draggable start/end, "Play clip" to hear the
   selection. The selection opens on the loudest 5 seconds and can stretch to **10 seconds**
   (WhatsApp's limit for sticker sounds from sticker apps).
3. A slider picks the **frame** used for the sticker image: centre-cropped square, rounded
   corners, white outline, 512×512 static WebP.
4. **Make sticker** encodes the clip as mono Opus (32 kbps, loudness-normalised) and saves the
   sticker into a pack you choose (or a new one, "My sounds 1", …).
5. **Add to WhatsApp** sends the pack to WhatsApp. A pack needs at least 3 stickers:
   - **Quick add** (on by default for a pack with fewer than 3) fills the gap with "filler"
     copies of the new sound that use nearby frames, so you can add it right away and then, in
     WhatsApp, long-press the sticker → *Add to favourites*. Real stickers you add later replace
     the fillers one by one.
   - Or keep adding sounds; until a pack has 3, the button stays off with a note.
   - After a pack is in WhatsApp, new stickers show **Update in WhatsApp**.
6. **Share as audio** sends just the clip as an audio file, no pack needed.
7. The **library** lists packs and stickers: tap to play, long-press to delete, rename/delete
   packs.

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
- JVM unit tests: `./gradlew testDebugUnitTest`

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
  `-Pshare2stik.updateRepo=...`), baked in as `BuildConfig.UPDATE_REPO`. Empty (the default for
  now) turns the updater off and Settings says so. The repo must be public: no token ships.
- **Signing:** release builds are signed with a dedicated key, `~/.android-keys/share2stik-release.jks`,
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

  It builds the signed arm64 release APK as `build/release/share2stik-<version>.apk`, checks it
  isn't debug-signed, and runs `gh release create v<version>` when `gh` is logged in and the repo
  is set; otherwise it prints the manual steps.
- Debug builds don't auto-check (they're debug-signed: a release APK can't install over them).
  Going from a debug build to the first release build is a one-time uninstall, which deletes
  your packs.
- R8/minify is off: youtubedl-android, the JNI core and the WhatsApp provider would need keep
  rules, and the APK is almost all native payload, so shrinking saves little.

## How it's built

- `core/` — Rust: link parsing, clip rules (10 s max, 5 s default), waveform peaks, the sticker
  pack store and checks of every file against WhatsApp's limits. One JNI call
  (`NativeCore.call(method, json)`).
- `app/` — Kotlin + Jetpack Compose (Material 3, dark): share target, screens, the WhatsApp
  ContentProvider and add intent, yt-dlp + ffmpeg via
  [youtubedl-android](https://github.com/JunkFood02/youtubedl-android).

More in [`.notes/share2stik_architecture.md`](.notes/share2stik_architecture.md).

## Known limits

- yt-dlp breaks when Instagram/YouTube change things. Use *⋮ → Update yt-dlp* (also offered on
  the error screen) to fetch the latest yt-dlp.
- The APK is large (about 80 MB for arm64) because it bundles Python, yt-dlp and ffmpeg. The first
  start of a download unpacks them, which takes a few seconds once.
- Long videos download in full before trimming, so a long YouTube video takes a while.
- Stickers are static images (no animated packs). Up to 30 stickers per pack and 10 packs (WhatsApp limits).
- WhatsApp may show only packs it can validate: if it rejects a pack, its error message is shown.
- The in-app updater is off until a GitHub repo is set (see below).

## Roadmap

- **v1.1 — Remove background:** optional on-device cut-out of the sticker image (ML Kit Subject Segmentation), saved as a transparent 512×512 WebP with the white outline. The square video frame stays as the fallback.
