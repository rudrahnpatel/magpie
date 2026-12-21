# Release signing, release script and in-app updater

## What

share2stik updates itself from GitHub Releases: a throttled start-up check (release builds, every
6 h at most) plus "Check now" in Settings → Check for updates, a prompt (Later / Skip this version /
Update), an APK download with progress and a hand-off to Android's installer. Release builds are
signed with a dedicated key, and `tool/release_android.sh` builds and publishes a release. Ported
from Donut's Flutter updater (`~/repos/timemng`, `.notes/android_github_updater.md`).

## How

```mermaid
sequenceDiagram
  participant P as UpdatePrompt (MainActivity)
  participant U as Updater
  participant GH as api.github.com
  participant A as Android
  P->>U: autoCheck() (release build, ≥6 h since last check)
  U->>GH: GET /repos/{UPDATE_REPO}/releases/latest
  GH-->>U: tag, body, assets (404 = no release yet)
  U->>U: UpdateLogic.offerFor(): no draft/prerelease, newer, pickApk(SUPPORTED_ABIS)
  U-->>P: state = Available (unless the tag was skipped)
  P->>U: download() → cache/updates/<asset>(.part), size must match
  U->>A: canRequestPackageInstalls()?
  alt not allowed
    U->>A: ACTION_MANAGE_UNKNOWN_APP_SOURCES; Ready(needsPermission)
    A-->>P: onResume → Updater.onResume() → install
  end
  U->>A: ACTION_VIEW content:// (FileProvider ${applicationId}.files)
```

- `update/UpdateLogic.kt` (pure, `UpdateLogicTest`): `AppVersion` parses `v1.2.3` / `1.2.3+45`;
  the installed version is versionName + versionCode as the build number; build numbers are only
  compared when both sides have one. `pickApk` prefers an asset named for the device's first ABI,
  else one with no ABI in its name (what the release script produces). `offerFor`, `validRepo`.
- `update/Updater.kt`: a singleton with a `StateFlow<UpdateState>` (Idle, Checking, UpToDate,
  Available(prompt), Downloading(progress), Ready(needsPermission), Failed). HttpURLConnection +
  org.json, no new dependencies. Last-check time and skipped tag in their own SharedPreferences
  file (`updater`), not `Prefs`. A finished download is reused when its size matches.
- `ui/UpdatePrompt.kt`: the dialogs; also runs `autoCheck` and the on-resume install. One line in
  `MainActivity`. `ui/UpdateRow.kt`: the Settings card, one line in `SettingsScreen`.
- Manifest: `REQUEST_INSTALL_PACKAGES`; `res/xml/file_paths.xml` shares `cache/updates/` through
  the existing FileProvider.
- `app/build.gradle.kts`: gradle property `share2stik.updateRepo` → `BuildConfig.UPDATE_REPO`
  (empty in `gradle.properties` until the repo exists); `signingConfigs.release` from
  `key.properties` when it exists and its `storeFile` is present, else the release APK stays unsigned.
- Keystore: `~/.android-keys/share2stik-release.jks` (PKCS12, RSA 4096, 100 years, alias
  `share2stik`, random password in `key.properties`). Back both up.
- `tool/release_android.sh`: reads versionName/versionCode from `app/build.gradle.kts`, builds
  `clean assembleRelease` for arm64-v8a with the repo passed as `-P`, copies to
  `build/release/share2stik-<name>.apk`, refuses a debug-signed APK (apksigner), then
  `gh release create v<name>` if `gh` is authed and a repo is set, else prints the steps.

## Why

- **Own code, no library**: the updater is ~250 lines; update libraries add dependencies and
  often lag AGP. The existing FileProvider gets one more path instead of a second provider (no
  plugin clash to avoid here, unlike Donut).
- **ACTION_VIEW, not PackageInstaller sessions**: sessions are only needed for silent or
  multi-APK installs; a single APK with the system confirm screen is what a normal app can do.
- **Tag `v<versionName>`**, compared by name first: `+` is awkward in tags and asset names, so
  every release needs a new versionName, and versionCode must still go up (Android refuses a
  lower one).
- **Repo baked in at build time**, empty by default: no repo exists yet, and an empty value makes
  the updater a no-op with no network calls. The release script passes the same repo to the build
  so the APK checks where it was published.
- **No auto-check in debug builds**: they're debug-signed, so a release APK can't install over
  them. The manual check still works (to test the flow).
- **R8 off**: youtubedl-android uses Jackson reflection, the Rust core is called via JNI from
  `NativeCore`, and WhatsApp reaches the provider by name; all would need keep rules, and they
  can't be checked without a device. The APK is ~70 MB of native payload (Python, ffmpeg), so
  shrinking dex would save little.
- **pending_tag pref**: some phones kill the app when "Install unknown apps" is toggled, losing
  the in-memory state. The tag waiting for that permission is saved, and the next start-up check
  ignores the 6 h throttle so the prompt comes back (the finished APK is reused).
- **"Skip this version" sits under the notes**, not in the button row: three buttons overflow an
  AlertDialog at ~360 dp.
