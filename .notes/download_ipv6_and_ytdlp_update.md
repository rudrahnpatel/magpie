# Downloads: IPv6 stalls, yt-dlp updates, debug log

## What

A public reel (`instagram.com/share/HTZL6Nj21/`) sat on "Downloading (≤720p)…" for ~6 minutes and
then said it "needs a login". The PC downloads it in 9 s. Fixed by:

- **Force IPv4** (`-4`, a setting, on by default) plus `--socket-timeout 20 --retries 3
  --fragment-retries 3 --extractor-retries 2`, and a 90 s no-output watchdog that kills yt-dlp.
- **yt-dlp updates itself**: on first launch and then at most every 24 h in the background; a
  download that finds yt-dlp never updated waits for it ("Updating yt-dlp…"). Settings shows the
  version (from `yt-dlp --version`) and has *Update now*.
- **Honest errors**: network/timeout patterns are checked first and get "network/IPv6 issue,
  check Force IPv4"; "needs a login" only when yt-dlp's error says login/private/cookies; the
  "rate-limit reached or login required" message (what an outdated yt-dlp prints for Instagram)
  gets "refused … update yt-dlp". The stderr tail is always kept for debug mode.
- **Real progress**: a determinate bar and "45% · 3.2 of 7.1 MB · 1.2 MB/s · ETA 0:03" from
  `--progress-template`, combined over video + audio streams.
- **CPU**: the waiting screen used ~43% CPU (main thread 28% + RenderThread 18% in `top -H`,
  ~31k frames in gfxinfo): the indeterminate `LinearProgressIndicator` animating at the display's
  refresh rate for minutes. Now no endless animation: a determinate bar (0 while unknown) and an
  elapsed-seconds text that ticks once a second. Measured afterwards during a download: main
  thread ~7%, RenderThread not in the top list.
- **Debug mode** (Settings, off by default): live log panel (commands, every stdout/stderr line,
  update attempts, ffmpeg output, step timings, the final error), Copy/Share, last 8 job logs in
  Settings, all mirrored to logcat as `share2stik.<tag>` (Log.i: this phone's ROM hides Log.d).
- **YouTube speed**: `--extractor-args youtube:player_client=android_vr` first. With default
  clients yt-dlp spends ~24 s in quickjs solving the JS challenge on this phone; `android_vr`
  needs none (5 s total at CLI level). It often gives only format 18 (360p); on failure the app
  retries with default clients.

## Findings (on the phone, app's own libpython.so via `adb run-as`)

| Test | Result |
|---|---|
| bundled yt-dlp 2025.11.12, no `-4` | hangs at "[Instagram] …: Downloading webpage" (75 s timeout) |
| latest yt-dlp 2026.12.x, no `-4` | also hangs there |
| latest + `-4` | reel resolved, format picked in ~11 s |
| 2025.11.12 + `-4` | fails fast: "Requested content is not available, rate-limit reached or login required" |
| `curl -6` to instagram/youtube | times out (8 s); `curl -4` answers in <1 s; `ping6` 100% loss |
| `curl -6` to api.github.com / githubusercontent | fails instantly (no AAAA), so GitHub always goes over IPv4 |
| library `updateYoutubeDL` on this network | DONE in 1.6 s (2025.11.12 → 2026.12.12) |

So both changes were needed: IPv4 **and** a current yt-dlp.

Measured in the app afterwards (step timings from the job logs):

- Instagram reel: share → clip selector **13.9 s** (yt-dlp 11.6 s, of which ~6.7 s is Python
  start-up before the first line, resolve 9.7 s incl. that, download 1.9 s; waveform 1.1 s).
- YouTube Short: **~10.7 s** (resolve 8.1 s, download 0.9 s, waveform 1.5 s) into an app that
  was already running.
- Open: the first YouTube share right after an install (cold app) printed nothing from yt-dlp
  for 58 s before it was cancelled by a second share; not reproduced or explained yet. The
  90 s watchdog would have stopped it.

## How

- `media/YtDlp.kt` runs yt-dlp itself with the same python binary, env (`LD_LIBRARY_PATH`,
  `SSL_CERT_FILE`, `PYTHONHOME`, `HOME`, `TMPDIR`, `PATH`) and helper flags (`--ffmpeg-location`,
  `--js-runtimes quickjs:…`) that youtubedl-android's `executeImpl` sets up (read from the AAR's
  bytecode). Reason: the library's 3-arg `execute` gives a callback only for stdout and feeds
  stderr to a silent `StreamGobbler`; its progress regex misses `100%` and `ETA Unknown`; and a
  stalled run can't be killed by time. The library still unpacks Python/ffmpeg (`init`) and
  updates yt-dlp.
- Both streams are read char by char and split on `\n` and `\r`; each line goes to the
  `JobLog`; stdout lines also drive progress. A 500 ms `waitFor` loop only checks for
  cancellation/stall. Cancel kills python's children (`pkill -P`, pid from `Process.toString()`)
  then the process.
- `YtDlp.fileLock` (a Mutex) is held by downloads and updates: the library's updater deletes the
  yt-dlp folder and copies the new file in, so a download must never start in between.
- Update: our own downloader only: GitHub API → `yt-dlp` asset with `HttpURLConnection`
  (10 s connect / 20 s read timeouts), temp file, rename over
  `no_backup/youtubedl-android/yt-dlp/yt-dlp`. The library's `updateYoutubeDL` was used first at
  one point, but a review found it reads the API with `ObjectMapper.readTree(URL)` (no socket
  timeout): a blocking read that `withTimeoutOrNull` + `runInterruptible` cannot break, held
  under the download lock. Every attempt is recorded in a `finally`; a failure retries after an
  hour instead of before every download.
- Worst case on a dead network: 20 s socket timeout × (1 + 2 extractor retries) ≈ 1 min before
  yt-dlp gives up, and the 90 s silence watchdog caps anything else.
- `JobLog` keeps up to 5000 lines in memory; the panel re-reads it at most every 250 ms
  (`StateFlow` conflation + `delay`) and uses `scrollToItem`, so a chatty process never drives a
  recomposition per line. It follows new lines until the user scrolls up. Its 4 px scrollbar is
  drawn from the `LazyListState` (Compose draws none).
- Settings live in `Prefs` (SharedPreferences + StateFlows).

```mermaid
sequenceDiagram
    participant UI as Editor (Preparing)
    participant VM as MainViewModel
    participant U as YtDlp.update
    participant Y as YtDlp.run (python yt-dlp)
    VM->>U: never updated? (holds fileLock)
    U-->>VM: library updater (45 s cap) or fallback
    VM->>Y: -4 --socket-timeout 20 … --progress-template (holds fileLock)
    Y-->>VM: stdout lines → progress + JobLog
    Y-->>VM: stderr lines → JobLog (+ error tail)
    VM-->>UI: Preparing(stage, fraction, detail)
    Y-->>VM: exit ≠ 0 → classify(stderr tail) → Failed(message, raw)
```

## Why

- **IPv4 forced by default, not detected**: detecting a broken IPv6 route means a probe per
  start; `-4` costs nothing on networks where IPv6 works, and it is a visible setting.
- **Own runner over the library's `execute`**: needed for live stderr, a stall watchdog and
  correct progress; the environment is a few lines and was copied exactly.
- **Updating before the first download** rather than only in the background: the bundled
  yt-dlp is what produced the false "login" error.
- **android_vr first for YouTube**: 25 s of JS solving on every download is the single biggest
  delay; the retry keeps compatibility when that client breaks.

## The saved version belongs to one file (22 Dec 2026)

Settings copied from the old app id said "checked, 2026.12.12" while the new install still had the bundled
2025.11.12, so the update before the first download was skipped and Instagram refused the reel. The saved
version and check time now carry the size of the yt-dlp file they describe (`Prefs.ytDlpSize`,
`YtDlp.stateFits`); if it doesn't match the file on disk, it counts as never updated.
