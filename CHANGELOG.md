# Changelog

All notable changes to FridgeTrack are documented here.
Format: [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), versions follow
[Semantic Versioning](https://semver.org/).

## [Unreleased]

### Added
- OSS polish: `CONTRIBUTING.md`, `SECURITY.md` (responsible disclosure), this
  changelog, GitHub issue/PR templates, Dependabot (pip + GitHub Actions, weekly),
  CI workflow (Python 3.14 + pytest, JS syntax, `git diff --check`, optional
  Android `assembleDebug`), and `docs/PRIVACY.md` for the optional hosted
  accounts tier.
- **Static legal pages** (`datenschutz.html`, `impressum.html` in both `web/`
  and `website/`): German privacy notice (Art. 13 DSGVO, § 25 Abs. 2 Nr. 2
  TDDDG) and imprint (§ 5 DDG), strict CSP-compatible (no inline `<style>`),
  linked from the footer and hosted auth sections. Drafts pending nio's
  operator facts; served at `/datenschutz.html` and `/impressum.html`.
- **Signed reproducible release workflow:** `.github/workflows/release.yml`
  produces a signed `FridgeTrack.apk` + `sha256sums.txt` for GitHub Releases;
  two clean builds verified byte-identical (SHA-256 `77a62b6f...`) via the
  deterministic `sdkReleaseDependencyData` task. `docs/FDROID.md` updated.

### Changed
- **FOSS Android OCR/barcode migration:** removed Google ML Kit / Play Services
  in favour of Apache-2.0 `com.google.zxing:core:3.5.3` and
  `com.rmtheis:tess-two:9.1.0` with bundled `tessdata_fast` `deu`/`eng` models
  — ML-Kit-free and Play-Services-free (no `NonFreeDep` / `NonFreeAssets`).
- Updated `docs/HOSTED-TIER.md` to the live two-instance topology
  (WG-only `fridge.agents.nikolai-linschmann.de` + public accounts on
  `fridgetrack.duckdns.org`, PR #403/#404, Let's Encrypt cert, separate DB).

### Fixed
- Legal pages: externalized all inline CSS into `styles.css` so `style-src
  'self'` is effective; all legal links use `.html` suffixes (FastAPI
  `StaticFiles` returns 404 for extensionless paths); corrected the documented
  Web-PWA theme `localStorage` key to `fridgetrack_theme`.
- UX fixes: German/English wording cleanups and consistent legal/privacy
  documentation across README, docs, Fastlane metadata and Android strings.

## [2.5.0] - 2026-12-30

### Added
- **Optional hosted accounts tier (`FRIDGETRACK_AUTH_MODE=accounts`)**: username +
  password registration/login, per-user isolated SQLite databases under
  `<data_dir>/users/<user_id>/fridgetrack.db`, central `users`/`sessions` registry,
  Bearer-only auth (`Authorization: Bearer <token>`), no cookies, no CSRF surface.
- **Self-service account management**: `POST /api/auth/register`,
  `POST /api/auth/login`, `POST /api/auth/logout`, `DELETE /api/auth/sessions`
  (revoke all devices), `GET /api/auth/me`, `DELETE /api/auth/me` (delete account
  + all sessions + per-user DB including `-wal`/`-shm`), `GET /api/auth/config`.
- **Registration gate**: `FRIDGETRACK_REGISTRATION_ENABLED=0` closes sign-ups for
  invite-only / existing-account instances.
- `FRIDGETRACK_DATA_DIR` + `FRIDGETRACK_DB_PATH` to run a private and a public
  instance side by side with completely separate databases.
- `FRIDGETRACK_AUTH_ORIGIN` exact HTTPS origin allowlist plus hostile-Origin
  rejection on `/api/auth/register` and `/api/auth/login`.
- `FRIDGETRACK_SESSION_TTL_SECONDS` (default 86400 = 24 h).
- **Web PWA login/register overlay** and 401 handling for `accounts` mode;
  no-login `off` mode remains the default.
- **Static landing page** (`website/`) with optional hosted sign-up/login form;
  Bearer token held in tab memory only (not `localStorage`/`sessionStorage`),
  strict CSP, fixed HTTPS API base; GitHub Pages deployment workflow
  (`.github/workflows/pages.yml`, SHA-pinned actions).
- **Android conditional login screen** (only in `accounts` mode), Keystore-backed
  AES-GCM `TokenCipher`, encrypted token storage, logout and Keystore invalidation
  recovery; first-run onboarding, server URL configuration, connection test
  feedback and opt-in **„LAN-Klartext erlauben“** (default OFF, RFC1918 / `*.local`
  only).
- **Verified in-app APK updater**: GitHub Releases `/api/app/latest` proxy with
  direct fallback, HTTPS GitHub host pinning, no-redirect download and mandatory
  SHA-256 digest verification.
- **Docker one-command start**: `Dockerfile`, `docker-compose.yml`,
  `docs/QUICKSTART.md` and `docs/TROUBLESHOOTING.md`.
- `docs/HOSTED-TIER.md` (hosted tier design, security checklist, decisions) and
  `THIRD_PARTY_NOTICES.md` (dependency/font licenses and upstream links).

### Changed
- Bumped Android `versionName` to `2.5.0` (`versionCode = 6`).
- Exact-pinned Python dependencies in `backend/requirements.txt` (tested on
  Python 3.14.10); SHA-pinned GitHub Actions in `.github/workflows/pages.yml`.
- Updated `README.md` with the single auth switch and all deployment modes.

### Security
- **Fail-closed auth config**: unknown `FRIDGETRACK_AUTH_MODE` aborts startup
  instead of downgrading to `off`; accounts mode requires a valid exact HTTPS
  `FRIDGETRACK_AUTH_ORIGIN` (no `*`, no plain HTTP, no path).
- **No wildcard CORS on non-loopback Hosts** in `off`/`token` mode; `Vary: Origin`
  always set; hostile Origin rejected on state-changing requests.
- **SSRF hardening**: DNS-rebinding-safe pinned-IP connections, `https`-only
  outbound requests and redirects, RFC1918/loopback/link-local/metadata blocking,
  normalized/numeric IPv4 alternate forms, redirect/body/decompression caps,
  strict Instagram URL matching.
- **Auth hardening**: scrypt `N=2**16` with bounded `verify_password` parameters,
  256-bit random session tokens stored as SHA-256 hashes, constant-time password
  and token comparison, keyed rate-limit buckets for login/register, atomic user
  DB initialization on registration (no orphan accounts), expiry purge,
  ContextVar reset in `finally` for tenant isolation.
- **Web/Android transport hardening**: self-hosted QR libs and fonts (no third-party
  CDN), `safeRecipeUrl` sanitization, credentials never sent to third-party
  origins, absolute HTTPS enforcement for login endpoint and APK downloads.

## [2.4.0] - 2026-12-29

### Added
- Android shopping-list +/- quantity stepper with pending-ID guard against
  concurrent taps (`PUT /api/shopping/{id}` quantity validation, nullable field
  clearing while rejecting NOT NULL nulls).
- Initial public release of the complete self-hosted FridgeTrack stack:
  FastAPI + SQLite REST API, zero-build German Web PWA, and native Kotlin /
  Jetpack Compose / Material 3 Android app.
- Inventory & expiration tracking (Kühlschrank, Gefrierfach, Vorrat, Bad &
  Haushalt) with multi-batch grouping, colorblind-safe status indicators and
  favorites / auto-restock (Mindestbestand).
- Barcode & QR scanning (camera + USB/Bluetooth HID), FEFO scan-out, printable
  mode QR codes, and Open Food Facts / Open Beauty Facts / Open Products Facts
  lookup with local cache and remembered renames.
- Recipes & weekly meal planning: JSON-LD / Microdata / OpenGraph multi-site URL
  import, Instagram Reel background import (`yt-dlp` + embed fallback), photo/OCR
  cookbook import on Android, portion scaler, „Reste verwerten“ filter and
  „Wocheneinkauf erstellen“.
- Shopping list, receipt OCR (German supermarket parser) and monthly spending
  dashboard / category breakdown.
- Dark / Light / System theme.

[Unreleased]: https://github.com/Nio20-max/FridgeTrack/compare/v2.5.0...HEAD
[2.5.0]: https://github.com/Nio20-max/FridgeTrack/compare/v2.4.0...v2.5.0
[2.4.0]: https://github.com/Nio20-max/FridgeTrack/releases/tag/v2.4.0
