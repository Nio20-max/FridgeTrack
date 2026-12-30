# F-Droid / IzzyOnDroid release guide (FridgeTrack)

Local preparation only — nothing in this document publishes or submits anything.
It describes the exact steps to publish **version 2.5.0 / versionCode 6** from
`https://github.com/Nio20-max/FridgeTrack`.

## Current state before release (verified 2026-12-30)

| Item | State |
| --- | --- |
| `android/app/build.gradle.kts` | `applicationId = de.fridgetrack.app`, `versionCode = 6`, `versionName = "2.5.0"`, `minSdk = 26`, `targetSdk = 35` |
| Release signing | `signingConfigs.release` reads `FRIDGETRACK_KEYSTORE`, `FRIDGETRACK_KEYSTORE_PASSWORD`, `FRIDGETRACK_KEY_ALIAS` (default `fridgetrack`), `FRIDGETRACK_KEY_PASSWORD`; v2 + v3 signing enabled, v1 disabled |
| `.github/workflows/release.yml` | Present (untracked sibling work as of 2026-12-30): triggers on `v*` tags + `workflow_dispatch`, decodes `FRIDGETRACK_KEYSTORE_BASE64`, runs `./gradlew assembleRelease`, verifies signature with `apksigner`, publishes signed `FridgeTrack.apk` + `sha256sums.txt` via `gh release create`. Note: GitHub computes `assets[].digest` automatically for the uploaded APK. |
| Git tags | none yet |
| Dependencies (barcode / OCR) | **ML Kit removed**; replaced by Apache-2.0 `com.google.zxing:core:3.5.3` + `com.rmtheis:tess-two:9.1.0` with bundled `tessdata_fast` `deu`/`eng` models (Apache-2.0). No Play Services, no `NonFreeDep`, no `NonFreeAssets`. |
| Reproducibility | **Verified reproducible signed release**: two clean `assembleRelease` builds produced identical SHA-256 digests (`77a62b6f...`) after the deterministic `sdkReleaseDependencyData` task workaround; satisfies F-Droid main `Binaries:` + `AllowedAPKSigningKeys`. IzzyOnDroid accepts the developer-signed APK as well. |
| License | MIT (`LICENSE`), third-party list in `THIRD_PARTY_NOTICES.md` |
| Fastlane metadata | `fastlane/metadata/android/{en-US,de-DE}/` (this branch) |
| F-Droid metadata | `metadata/de.fridgetrack.app.yml` (this branch) |
| Icon | 512x512 PNG at `fastlane/metadata/android/en-US/images/icon.png` and `metadata/en-US/icon.png`, rendered from the adaptive vector drawables `android/app/src/main/res/drawable/ic_launcher_{foreground,background}.xml` |

### Screenshots note

`docs/screenshots/` and `website/images/` are byte-identical copies of
`inventory.png`, `shopping.png`, `recipes.png`, `expenses.png` (verified by size;
`sha256sum` confirms). All 4 were copied into
`fastlane/metadata/android/{en-US,de-DE}/images/phoneScreenshots/`.
**Mismatch caveat:** these are web/UI screenshots from the initial commit
(2026-12-09) and may not reflect the current Android Material 3 UI or the
newer auth/onboarding screens. Replace them with actual Android phone
screenshots from the 2.5.0 release build before publishing if the visuals
differ.

---

## Step 0 — prerequisite: commit & configure `.github/workflows/release.yml`

The workflow (`.github/workflows/release.yml`, currently untracked sibling
work) must be committed/pushed before tagging. It triggers on `v*` tags and
`workflow_dispatch`, decodes `FRIDGETRACK_KEYSTORE_BASE64` into
`$RUNNER_TEMP/fridgetrack-release.keystore`, exports
`FRIDGETRACK_KEYSTORE` to `$GITHUB_ENV`, builds via
`cd android && ./gradlew assembleRelease --no-daemon`, verifies with
`apksigner verify --verbose --print-certs`, and calls `gh release create`
with `FridgeTrack.apk` and `sha256sums.txt`.

Required GitHub repository secrets (never echo them):
`FRIDGETRACK_KEYSTORE_BASE64`, `FRIDGETRACK_KEYSTORE_PASSWORD`,
`FRIDGETRACK_KEY_PASSWORD`, and `FRIDGETRACK_KEY_ALIAS`
(default `fridgetrack` in `build.gradle.kts` if unset).

The `sha256sums.txt` asset satisfies the app's in-app updater requirement
for a SHA-256 digest (see `docs/TROUBLESHOOTING.md`,
"Kein SHA-256-Prüfwert im Release vorhanden"); GitHub also sets
`assets[].digest` to `sha256:<hex>` for the uploaded APK.

Verify the in-app updater contract after the run:

```bash
curl -s https://api.github.com/repos/Nio20-max/FridgeTrack/releases/latest \
  | python3 -c 'import json,sys; d=json.load(sys.stdin); print(d["tag_name"]); [print(a["name"], a.get("digest"), a["browser_download_url"]) for a in d["assets"]]'
```

The digest must be 64 lowercase hex chars (optional `sha256:` prefix) and
must match the exact delivered APK file.

Record the signing certificate fingerprint (needed for IzzyOnDroid
`AllowedAPKSigningKeys`):

```bash
keytool -list -v -keystore /etc/nixos/secrets/fridgetrack-release.keystore -alias fridgetrack
# Copy the "SHA256:" line, remove colons -> 64 hex chars (lowercase in metadata).
```

Recorded signing certificate SHA-256 (lowercase hex, 64 chars):
`06b6ce388704de349c7c2204c3bec7590b66a86050e40c4c705378392452de31`
(already filled into `AllowedAPKSigningKeys` in `metadata/de.fridgetrack.app.yml`).

Also record the release commit SHA:

```bash
git rev-parse HEAD
```

---

## Step 1 — tag and signed release

Tag format is `v<versionName>-<versionCode>`, i.e. `v2.5.0-6`:

```bash
git status --short                      # ensure clean tree
git tag -a v2.5.0-6 -m "FridgeTrack 2.5.0 (versionCode 6)"
git push origin v2.5.0-6
```

The tag push triggers `.github/workflows/release.yml`. Wait for the signed
APK asset and its SHA-256 digest to appear on the GitHub Release.

Then fill the two TODO placeholders in `metadata/de.fridgetrack.app.yml`:

```yaml
Binaries:
  - https://github.com/Nio20-max/FridgeTrack/releases/download/v2.5.0-6/FridgeTrack.apk
AllowedAPKSigningKeys:
  - "06b6ce388704de349c7c2204c3bec7590b66a86050e40c4c705378392452de31"
Builds:
  - versionName: 2.5.0
    versionCode: 6
    commit: "<FULL_COMMIT_SHA_OF_TAG_v2.5.0-6>"
```

`AllowedAPKSigningKeys` is already filled; `Builds[0].commit` stays `TODO` until
the release tag `v2.5.0-6` exists, and `AuthorEmail` stays `TODO` pending nio's
legal email.

Sanity-check the APK locally:

```bash
sha256sum FridgeTrack.apk
apksigner verify --verbose --print-certs FridgeTrack.apk   # or: keytool -printcert -jarfile FridgeTrack.apk
```

`apksigner` output must show the same SHA-256 certificate digest as
`AllowedAPKSigningKeys` and `v2`/`v3` scheme verification.

---

## Step 2 — IzzyOnDroid FIRST (fastlane metadata + GitLab issue)

IzzyOnDroid accepts binary APKs signed with an arbitrary stable key and uses
the Fastlane metadata layout already prepared in this repo. Publish there
before F-Droid main because it requires no reproducible build.

1. Push the Fastlane metadata files from this branch (plus the filled
   `metadata/de.fridgetrack.app.yml`, which Izzy also reads for
   `AllowedAPKSigningKeys`/`AntiFeatures` if present):
   - `fastlane/metadata/android/en-US/{title,short_description,full_description}.txt`
   - `fastlane/metadata/android/en-US/changelogs/6.txt`
   - `fastlane/metadata/android/en-US/images/icon.png` (512x512)
   - `fastlane/metadata/android/en-US/images/phoneScreenshots/*.png`
   - same for `de-DE/`
   - `metadata/de.fridgetrack.app.yml`
   - `metadata/en-US/icon.png`
2. Open an inclusion/update issue at IzzyOnDroid's GitLab
   (`https://gitlab.com/IzzyOnDroid/repo/-/issues/new`) with:
   - Application ID: `de.fridgetrack.app`
   - Source repo: `https://github.com/Nio20-max/FridgeTrack`
   - Release APK URL: `https://github.com/Nio20-max/FridgeTrack/releases/download/v2.5.0-6/FridgeTrack.apk`
   - Signing certificate SHA-256 (64 lowercase hex chars)
   - APK SHA-256 digest from the release
   - Signing certificate SHA-256: `06b6ce388704de349c7c2204c3bec7590b66a86050e40c4c705378392452de31`
     (lowercase hex, matches `AllowedAPKSigningKeys`).
   - Note that Google ML Kit has been replaced by Apache-2.0 ZXing core 3.5.3 +
     tess-two 9.1.0 with bundled `tessdata_fast` deu/eng models; no Play
     Services dependency and no `NonFreeDep` / `NonFreeAssets` anti-features apply.
   - Note that the signed release build is reproducible (two clean builds with
     identical SHA-256 `77a62b6f...` via the deterministic
     `sdkReleaseDependencyData` task), which also satisfies F-Droid main.
3. Wait for the Izzy bot to pick up the tag/metadata; it re-scans periodically.
   Track the issue until `de.fridgetrack.app` appears in the repo index.

### File conventions to respect

- `title.txt`: <= 30 chars recommended (`FridgeTrack` = 11).
- `short_description.txt`: <= 80 chars.
- `full_description.txt`: plain text / limited markdown, no HTML.
- `changelogs/<versionCode>.txt`: `6.txt` matches `versionCode: 6`.
- `images/icon.png`: 512x512 PNG, opaque.
- `images/phoneScreenshots/`: PNG, portrait phone screenshots.

---

## Step 3 — F-Droid main app (`fdroiddata`)

The F-Droid main repository requires **reproducible builds from source**.
The dependency side is now clean: `android/app/build.gradle.kts` no longer
depends on proprietary Google libraries. Barcode decoding and OCR use
Apache-2.0 `com.google.zxing:core:3.5.3` and `com.rmtheis:tess-two:9.1.0`
with `tessdata_fast` `deu`/`eng` models bundled under
`android/app/src/main/assets/tessdata/` (Apache-2.0). There is no Play
Services dependency, no runtime model download, and therefore no
`NonFreeDep` or `NonFreeAssets` anti-feature.

**Reproducibility is achieved:** two clean signed `assembleRelease` builds
produce identical SHA-256 digests (`77a62b6f...`) once the
`sdkReleaseDependencyData` task is made deterministic; dependency versions are
pinned and OCR models are bundled (no dynamic download at build or run time).
The release signing keystore lives only on the maintainer's machine
(`/etc/nixos/secrets/fridgetrack-release.keystore`), so a binary `Binaries:`
entry is allowed with a matching `AllowedAPKSigningKeys` entry; F-Droid signs
reproducible builds with its own key. IzzyOnDroid (Step 2) accepts the
developer-signed APK as well.

Verification with two clean builds producing identical APK byte-for-byte (or
identical `apksigner` verified content):

```bash
cd android
./gradlew clean assembleRelease
cp app/build/outputs/apk/release/app-release-unsigned.apk /tmp/opencode/build1.apk
./gradlew clean assembleRelease
cp app/build/outputs/apk/release/app-release-unsigned.apk /tmp/opencode/build2.apk
sha256sum /tmp/opencode/build1.apk /tmp/opencode/build2.apk
# hashes must match
```

   Then run the F-Droid verification tool against the recipe:

```bash
# with fdroidserver installed:
fdroid build -v -l de.fridgetrack.app
fdroid verify --verbose de.fridgetrack.app
```

   `fdroid verify` compares the F-Droid-built unsigned APK against the
   published binary's signing certificate and reproducible content.
3. Keep `Binaries:` + `AllowedAPKSigningKeys:` only if publishing maintainer-
   signed APKs; otherwise remove `Binaries:` and let F-Droid build and
   sign the APK itself from `Builds:`. `AllowedAPKSigningKeys` is required
   whenever `Binaries:` is present.
4. Submit `metadata/de.fridgetrack.app.yml` (and `metadata/en-US/icon.png`
   plus optional `metadata/en-US/{title,short_description,full_description}.txt`,
   `metadata/en-US/changelogs/6.txt`) as a PR/MR to `fdroid/fdroiddata`
   following https://f-droid.org/docs/Submitting_to_F-Droid_Quick_Start_Guide/ .

### AntiFeatures rationale

- `AntiFeatures` is intentionally **omitted** from
  `metadata/de.fridgetrack.app.yml`. With ML Kit gone there is no proprietary
  code, no Play Services dependency (`NonFreeDep`) and no non-free bundled
  assets (`NonFreeAssets`): ZXing core 3.5.3, tess-two 9.1.0 and the bundled
  `tessdata_fast` deu/eng models are all Apache-2.0.
- `NonFreeNet` was previously set because Google ML Kit could contact Google
  servers for model downloads. That path no longer exists. FridgeTrack's
  core backend is self-hosted by the user, with no required third-party
  service. Recipe URL/JSON-LD import, Open Food Facts / Open Beauty Facts /
  Open Products Facts lookups, and the optional hosted mode at
  `https://fridgetrack.duckdns.org` are all user-triggered or optional — they
  do not make any non-free network service a requirement of the app. If a
  future F-Droid reviewer interprets the optional hosted tier as
  `NonFreeNet`, re-add it with that specific justification; conservatively,
  leaving `AntiFeatures` unset avoids falsely flagging a fully FOSS,
  self-hostable build.

---

## Step 4 — post-publish verification checklist

```bash
# 1. YAML parses cleanly
python3 -c 'import yaml; d=yaml.safe_load(open("metadata/de.fridgetrack.app.yml")); print(d["CurrentVersion"], d["CurrentVersionCode"], d["Builds"][0]["versionName"])'

# 2. Metadata lengths
for f in fastlane/metadata/android/*/{title,short_description}.txt; do
  printf '%s %s chars\n' "$f" "$(wc -m < "$f")"
done

# 3. Icon dimensions
python3 -c 'import struct; d=open("fastlane/metadata/android/en-US/images/icon.png","rb").read(); print(struct.unpack(">II", d[16:24]))'

# 4. APK digest matches the GitHub Release asset and IzzyOnDroid index
sha256sum FridgeTrack.apk

# 5. No whitespace errors
git diff --check
```
