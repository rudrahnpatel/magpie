#!/usr/bin/env bash
# Builds the signed release APK (arm64-v8a) and publishes it as a GitHub Release, which the
# in-app updater (app/src/main/java/app/share2stik/update/) picks up.
#
#   tool/release_android.sh [notes-file]
#
# Bump versionName AND versionCode in app/build.gradle.kts first: Android refuses an update
# whose versionCode doesn't go up, and the updater compares the tag v<versionName>. Nothing is
# bumped automatically.
#
# Repo: $SHARE2STIK_UPDATE_REPO, else share2stik.updateRepo in gradle.properties. The same value
# is baked into the APK, so the app checks the repo it was released to.
# Needs key.properties (release keystore); refuses to publish an unsigned or debug-signed APK.
set -euo pipefail
cd "$(dirname "$0")/.."

notes_file="${1:-}"
name="$(sed -n 's/^[[:space:]]*versionName[[:space:]]*=[[:space:]]*"\([^"]*\)".*/\1/p' app/build.gradle.kts | head -1)"
code="$(sed -n 's/^[[:space:]]*versionCode[[:space:]]*=[[:space:]]*\([0-9]*\).*/\1/p' app/build.gradle.kts | head -1)"
[[ -n "$name" && -n "$code" ]] || { echo "couldn't read versionName/versionCode from app/build.gradle.kts" >&2; exit 1; }
tag="v$name"
repo="${SHARE2STIK_UPDATE_REPO:-$(sed -n 's/^share2stik\.updateRepo[[:space:]]*=[[:space:]]*//p' gradle.properties | tr -d '[:space:]')}"

[[ -f key.properties ]] || {
  echo "key.properties missing: the APK would be unsigned and could never update an installed" >&2
  echo "release. See README › Releases & updates." >&2
  exit 1
}

echo "Building share2stik $name ($code), tag $tag, update repo ${repo:-<none: updater off>}"
./gradlew clean assembleRelease \
  -Pshare2stik.abis=arm64-v8a \
  "-Pshare2stik.updateRepo=$repo"

src="app/build/outputs/apk/release/app-release.apk"
[[ -f "$src" ]] || { echo "no signed APK at $src (is key.properties right?)" >&2; ls app/build/outputs/apk/release/ >&2; exit 1; }
mkdir -p build/release
apk="build/release/share2stik-$name.apk"
cp "$src" "$apk"

sdk="${ANDROID_HOME:-$(sed -n 's/^sdk\.dir=//p' local.properties 2>/dev/null || true)}"
apksigner="$(ls -d "${sdk:-$HOME/Android/Sdk}"/build-tools/*/apksigner 2>/dev/null | sort -V | tail -1 || true)"
if [[ -n "$apksigner" ]]; then
  certs="$("$apksigner" verify --print-certs "$apk")"
  if grep -q "CN=Android Debug" <<<"$certs"; then
    echo "APK is debug-signed; not releasing." >&2
    exit 1
  fi
  grep -E "Signer #1 certificate (DN|SHA-256)" <<<"$certs"
else
  echo "apksigner not found; signature not checked" >&2
fi
echo "APK: $apk ($(du -h "$apk" | cut -f1))"

if [[ -z "$notes_file" ]]; then
  notes_file="build/release/notes-$name.md"
  [[ -f "$notes_file" ]] || echo "share2stik $name" >"$notes_file"
fi

if [[ -n "$repo" ]] && command -v gh >/dev/null && gh auth status >/dev/null 2>&1; then
  gh release create "$tag" "$apk" \
    --repo "$repo" \
    --title "share2stik $name" \
    --notes-file "$notes_file" \
    --target "$(git rev-parse HEAD)"
  gh release view "$tag" --repo "$repo"
else
  cat <<EOF

Not publishing: ${repo:+gh is not installed/authenticated.}${repo:-no update repo set (share2stik.updateRepo in gradle.properties).}
Publish by hand:
  1. Set share2stik.updateRepo=<owner>/<name> in gradle.properties and run this script again
     (the repo is baked into the APK; an APK built without it never checks for updates).
  2. https://github.com/${repo:-<owner>/<name>}/releases/new
  3. Tag: $tag (target: $(git rev-parse --short HEAD)), title: share2stik $name
  4. Paste the notes from $notes_file, attach $apk
  5. Publish (not as draft or pre-release: the app ignores those). The repo must be public:
     the app uses no token.
EOF
fi
