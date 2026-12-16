---
name: hidenav-release
description: Build the signed R8 release APK for HideNav, publish a GitHub Release with notes comparing changes since the previous version, and install and verify the release on the developer's Pixel phone. Use when cutting/publishing a new version, building release APKs, or installing R8 builds on the Pixel.
---

# HideNav Release

Build the R8-minified phone release, publish a GitHub Release with notes comparing changes since the previous release, and install the release on the developer's Pixel phone.

### Preconditions

- Clean `main` synced with `origin` (`git status --short --branch`), on JDK 17. HideNav has a single `:app` module — there is no Wear OS companion to bump or build.
- `app/build.gradle.kts` has the next `versionCode` (+1) and matching `versionName`.
- Release signing: `app/build.gradle.kts` reads the gitignored `keystore.properties` at the repo root and signs the release with it; if the file is missing it falls back to the debug key, which installs but is not suitable for a published release. Make sure `keystore.properties` is present before publishing and never commit it or its passwords.
- `gh` is authenticated for the repo (`gh auth status`) and `adb` sees the phone (`adb devices -l`).

### 1. Build the release APK

```bash
./gradlew :app:assembleRelease
```

This runs `minifyReleaseWithR8`, resource shrinking and `lintVitalRelease`.

Output:

- `app/build/outputs/apk/release/app-release.apk`

### 2. Verify the APK signature

```bash
APKSIGNER=$(ls -d ~/Android/Sdk/build-tools/*/apksigner | sort -V | tail -1)
"$APKSIGNER" verify --print-certs app/build/outputs/apk/release/app-release.apk | grep -E "certificate SHA-256|DN"
```

Confirm the certificate is the release key, not the debug key.

### 3. Stage the release asset

Match the existing release asset naming (`hidenav-<version>-release.apk`):

```bash
VERSION=1.0.2    # versionName from app/build.gradle.kts
mkdir -p dist
cp app/build/outputs/apk/release/app-release.apk "dist/hidenav-${VERSION}-release.apk"
```

### 4. Tag and publish the GitHub Release

Inspect what changed since the previous release tag so the notes summarise the delta honestly:

```bash
PREV=1.0.1      # previous release tag (`git tag --sort=-creatordate | head -1` or `gh release list -L 3`)
git log --oneline "${PREV}..HEAD"
```

Write the release notes to a temp file (e.g. `/tmp/opencode/release-notes-${VERSION}.md`). Recent HideNav notes start with `# HideNav v<version>` and a short summary, then `## What's Changed` with sections for user-visible changes (Reliability & Background Survival, Bug Fixes, etc.) and a `### Downloads` section listing `hidenav-${VERSION}-release.apk`.

Recent releases use bare tags (`1.0.0`, `1.0.1`, `1.0.2`), so publish the same way:

```bash
git tag "$VERSION"
git push origin "$VERSION"
gh release create "$VERSION" \
  "dist/hidenav-${VERSION}-release.apk" \
  --title "$VERSION" \
  --notes-file "/tmp/opencode/release-notes-${VERSION}.md" \
  --latest
```

Verify the release and its asset (do not use unsupported `--json isLatest`; `isLatest` is not a field):

```bash
gh release view "$VERSION" --json tagName,name,isPrerelease,isDraft,publishedAt,url,assets
gh release list -L 3
```

### 5. Install the R8 release on the Pixel phone

Discover the serial from `adb devices -l` by model (`Pixel_9`) — serials change between sessions. The release package id is `xyz.draumaz.hidenav` and the launcher activity is `io.github.draumaz.hidenav.MainActivity`:

```bash
PIXEL=adb-52220DLAQ001KK-Yiyw5t._adb-tls-connect._tcp

adb -s "$PIXEL" install -r "dist/hidenav-${VERSION}-release.apk"
adb -s "$PIXEL" shell am start -n xyz.draumaz.hidenav/io.github.draumaz.hidenav.MainActivity
adb -s "$PIXEL" shell dumpsys package xyz.draumaz.hidenav | grep -m2 -E "versionCode|versionName"
```

Confirm on the device:

- Install prints `Success`.
- `dumpsys package` shows the new `versionCode` and `versionName` (no `-debug` suffix).
- The app launches (`pidof xyz.draumaz.hidenav` non-empty) and Shizuku shows connected before announcing success; HideNav is Shizuku-backed, so verify its shell service starts.

### 6. Commit follow-up docs

If this skill or other docs were edited after tagging, commit and push them on `main` without moving the release tag. Keep `dist/` untracked/uncommitted (build artifact).

### Gotchas

- Release builds are minified + shrunk; verify R8 output on device (launch, check logcat, and make sure the Shizuku shell service starts) before announcing success — reflection and AIDL calls in the Shizuku path are the kind of code R8 can strip.
- `app` debug builds use package id `xyz.draumaz.hidenav.debug`; release uses `xyz.draumaz.hidenav`. Installing release with `-r` replaces the user's release copy, not the debug copy.
- Never commit `keystore.properties` or any signing keystore/passwords; it is listed in `.gitignore` for a reason.
