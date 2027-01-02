# FridgeTrack

> **Note / Hinweis:** This entire codebase (backend, installable web app, and native Android app) was written with AI assistance.

A **self-hosted, local-only** kitchen & household inventory tracker with barcode/QR scanning, expiration tracking, meal planning, recipe management (with multi-site & Instagram Reel import), receipt OCR & cost tracking, and a native Android app.

The web interface is an **installable web app** (browser "Add to Home Screen" via `manifest.json`) with **no offline caching / service worker** — it requires a reachable server. The native Android app provides an **offline outbox** for queued actions while disconnected.

**There is no author-operated public hosted service and no account required.** Everything runs on your own machine or LAN. `FRIDGETRACK_AUTH_MODE` defaults to `off` (no login); optional `token` (shared Bearer token) and `accounts` (self-hosted multi-user accounts for LAN/VPN instances) modes are available. Because no public service is offered by the author, no Impressum / Datenschutzerklärung is required — you are the operator of your own instance.

## Documentation

- [F-Droid / IzzyOnDroid release guide](docs/FDROID.md)
- [Quick Start (local/Docker)](docs/QUICKSTART.md)
- [Troubleshooting](docs/TROUBLESHOOTING.md)

## Features

- **Inventory & Expiration Tracking (Kühlschrank, Gefrierfach, Vorrat, Bad & Haushalt)**
  - Track food, freezer items, pantry staples, and household/drugstore products (shampoo, toilet paper, detergent, etc.).
  - Automatic grouping of multiple batches of the same product with different expiration dates (showing combined total, soonest expiry, and expandable per-batch controls).
  - Colorblind-safe status indicators (high-contrast Teal / Amber / Magenta paired with distinct icons and labels).
  - **Favorites & Auto-Restock (Mindestbestand):** Set a minimum stock quantity on staples — when stock drops below the threshold, the shortfall is automatically added to your shopping list.
- **Barcode & QR Scanning (In / Out)**
  - Camera scanning (Android ZXing `core` 3.5.3 + Web `html5-qrcode`) and USB/Bluetooth HID barcode scanner support.
  - FEFO (*First Expired, First Out*) scan-out mode.
  - Printable action QR codes (`FRIDGE:MODE:IN` / `FRIDGE:MODE:OUT`) to switch modes by scanning a sticker on the fridge door.
  - Automatic product lookup via **Open Food Facts**, **Open Beauty Facts**, and **Open Products Facts** with local caching and one-tap renaming (renamed products are remembered for future scans).
- **Recipes & Meal Planning (Rezepte & Essensplan)**
  - Full recipe detail view with step-by-step checkable cooking instructions and a live **portion/person scaler**.
  - **"Reste verwerten" filter:** Highlights and sorts recipes that use ingredients expiring soon.
  - **Multi-site URL import:** Supports Schema.org JSON-LD, Microdata, and OpenGraph (e.g. Einfach Backen, EatSmarter, Bianca Zapatka, Gaumenfreundin, BBC Good Food, Chefkoch, etc.).
  - **Instagram Reel background import:** Share a Reel directly from Instagram to FridgeTrack on Android (`ACTION_SEND`) — the server extracts the recipe in the background using `yt-dlp` + embed fallback.
  - **Photo/OCR recipe import:** Photograph a cookbook or magazine page on Android to parse ingredients and steps via on-device `tess-two` 9.1.0 OCR (Apache-2.0, no Google Play Services).
  - **Weekly Meal Plan (Essensplan):** Plan Breakfast, Lunch, Dinner, and Snacks by day with per-meal servings and one-tap **"Wocheneinkauf erstellen"** to add all missing ingredients for the week to the shopping list.
- **Shopping List & Receipt Cost Tracking (Einkaufsliste & Ausgaben)**
  - Check off items and move them straight into inventory on checkout.
  - Full-resolution receipt camera capture & gallery import with on-device `tess-two` 9.1.0 OCR (Apache-2.0, no Google Play Services) + German supermarket receipt parser (REWE, EDEKA, Aldi, Lidl, Kaufland, dm, Rossmann, etc.).
  - Monthly spending dashboard and category breakdown.
- **Dark / Light / System Theme** & **In-App Self-Update** for self-hosted Android APKs.

## Screenshots

<p align="center">
  <img src="docs/screenshots/inventory.png" width="220" alt="Inventory" />
  <img src="docs/screenshots/shopping.png" width="220" alt="Shopping List" />
  <img src="docs/screenshots/recipes.png" width="220" alt="Recipes" />
  <img src="docs/screenshots/expenses.png" width="220" alt="Expenses" />
</p>

## Architecture

```text
fridgetrack/
├── backend/   # Python FastAPI + SQLite REST API (serves the web app at /)
├── web/       # Zero-build German installable web app (HTML/CSS/JS; no offline caching)
└── android/   # Native Kotlin + Jetpack Compose + Material 3 + CameraX + ZXing + tess-two (FOSS, no Play Services)
```

## Quick Start

### 1. Backend & Web UI

```bash
cd backend
python3 -m venv .venv
source .venv/bin/activate
pip install -r requirements.txt

# Optional: install yt-dlp for Instagram Reel recipe extraction
# pip install yt-dlp

uvicorn app:app --host 0.0.0.0 --port 8790
```

Open `http://localhost:8790` in your browser.

#### Environment Variables
| Variable | Default | Description |
| --- | --- | --- |
| **`FRIDGETRACK_AUTH_MODE`** | **`off`** | **Auth switch: `off` (no login) \| `token` (one shared Bearer token for LAN) \| `accounts` (optional self-hosted multi-user accounts for LAN/VPN, HTTPS + `FRIDGETRACK_AUTH_ORIGIN` required)** |
| `FRIDGETRACK_DATA_DIR` | `.` (parent of `FRIDGETRACK_DB_PATH`) | Base data directory: DB and `app/` |
| `FRIDGETRACK_DB_PATH` | `<data_dir>/fridgetrack.db` | Central SQLite DB path |
| `FRIDGETRACK_API_TOKEN` | *(unset)* | Shared Bearer token for `FRIDGETRACK_AUTH_MODE=token` (required in that mode) |
| `FRIDGETRACK_AUTH_ORIGIN` | *(unset)* | Exact HTTPS origin allowed for state-changing browser requests (`https://host[:port]`, never `*`); for non-loopback Hosts |
| `FRIDGETRACK_HOST` | `127.0.0.1` | Bind host |
| `FRIDGETRACK_PORT` | `8790` | Bind port |
| `FRIDGETRACK_WEB_DIR` | `../web` | Static Web UI directory |
| `FRIDGETRACK_APP_DIR` | `<db_dir>/app` | Directory for `latest.json` & `FridgeTrack.apk` self-updates |
| `FRIDGETRACK_REGISTRATION_ENABLED` | `1` | In `accounts` mode: set to `0` / `false` / `no` / `off` to close self-registration (invite-only / existing accounts) |
| `FRIDGETRACK_SESSION_TTL_SECONDS` | `86400` (24 h) | In `accounts` mode: Bearer session lifetime in seconds (minimum 60; invalid values fall back to 86400) |
| `FRIDGETRACK_ALLOW_INSECURE_IMPORT` | *(unset)* | Opt-in (`1`, `true`, `yes`, `on`) to allow plain-HTTP / private-IP recipe & barcode import URLs; off by default for SSRF safety |
| `FRIDGETRACK_DISABLE_YTDLP` | *(unset)* | Set to `1` / `true` / `yes` / `on` to disable `yt-dlp` Instagram Reel metadata extraction (forces embed/HTML fallback) |

An unknown `FRIDGETRACK_AUTH_MODE` value fails startup closed — it never silently downgrades to `off`.

#### Run Backend Tests
```bash
cd backend
pytest -q
```

## Authentication & Deployment Modes

Everything is controlled by **one switch**, `FRIDGETRACK_AUTH_MODE`. Leave it unset (or set `off`) for local no-login use; set `token` for a shared secret on a private LAN, or `accounts` for optional self-hosted multi-user accounts on a LAN/VPN instance (HTTPS + `FRIDGETRACK_AUTH_ORIGIN` required). There is no author-operated public hosted service; optional self-hosted accounts mode is for multi-user LAN/VPN instances, and `off` remains the default with no login required.

### (a) Local, no login (`off`, default)

No user accounts, no login screen, no schema or behaviour changes — the whole app talks to one SQLite file. Recommended for loopback, WireGuard-only, or trusted LAN installations.

```bash
export FRIDGETRACK_AUTH_MODE=off          # optional: this is the default
export FRIDGETRACK_DATA_DIR=/var/lib/fridgetrack
export FRIDGETRACK_PORT=8790
uvicorn app:app --host 127.0.0.1 --port "$FRIDGETRACK_PORT"
# DB: /var/lib/fridgetrack/fridgetrack.db
```

### (b) Shared token for LAN (`token`)

All `/api/*` routes (except `/api/health`, `/api/app/latest`, `/api/app/latest.apk`, and `/api/auth/config`) require `Authorization: Bearer <FRIDGETRACK_API_TOKEN>`. Still single-user, still one DB. Only run this behind HTTPS (e.g. a local Caddy reverse proxy) when exposing beyond loopback.

```bash
export FRIDGETRACK_AUTH_MODE=token
export FRIDGETRACK_API_TOKEN='replace-with-a-long-random-secret'
export FRIDGETRACK_DATA_DIR=/var/lib/fridgetrack
# Optional, needed for non-loopback browser access:
export FRIDGETRACK_AUTH_ORIGIN='https://fridge.home'
uvicorn app:app --host 127.0.0.1 --port 8790
```

An unknown `FRIDGETRACK_AUTH_MODE` value fails startup closed — it never silently downgrades to `off`.

### (c) Optional self-hosted accounts for multi-user LAN/VPN (`accounts`)

For self-hosted multi-user LAN/VPN instances only (not an author-operated public
service), enable per-user accounts with HTTPS and an exact
`FRIDGETRACK_AUTH_ORIGIN`:

```bash
export FRIDGETRACK_AUTH_MODE=accounts
export FRIDGETRACK_AUTH_ORIGIN='https://fridge.home'
export FRIDGETRACK_REGISTRATION_ENABLED=1   # opt-in self-registration
export FRIDGETRACK_DATA_DIR=/var/lib/fridgetrack
uvicorn app:app --host 127.0.0.1 --port 8790
```

`off` remains the default and no login is required.

### 2. Android App

Requires JDK 21 and Android SDK (API 35).

```bash
cd android
./gradlew assembleDebug
```

The APK will be generated at `android/app/build/outputs/apk/debug/app-debug.apk`.
Configure your server URL inside the app via **Settings (gear icon)**.

#### Signed release builds and GitHub Releases

`./gradlew assembleRelease` requires a release keystore outside the repository.
On the build host, source `/etc/nixos/secrets/fridgetrack-release.env` (root-only
`0600`; never commit keystores or passwords) and run:

```bash
cd android
set -a; . /etc/nixos/secrets/fridgetrack-release.env; set +a
./gradlew assembleRelease --no-daemon
```

Environment variables: `FRIDGETRACK_KEYSTORE`, `FRIDGETRACK_KEYSTORE_PASSWORD`,
`FRIDGETRACK_KEY_PASSWORD`, `FRIDGETRACK_KEY_ALIAS` (default `fridgetrack`).
Release builds fail if the keystore or passwords are missing — they never silently
produce an unsigned APK.

The `.github/workflows/release.yml` workflow (tag push `v*`) enforces the
`v<versionName>-<versionCode>` tag format, verifies v2/v3 signatures against the
pinned certificate, builds the signed APK and publishes `FridgeTrack.apk` plus
`sha256sums.txt` as GitHub Release assets, then verifies that the published APK
asset carries the matching `sha256:` digest. The Android in-app updater reads
`assets[].digest` on `FridgeTrack.apk` — **not** `sha256sums.txt` (that file is
provided only as a human-readable checksum). Configure these **repository secrets** first:

| Secret | Value |
| --- | --- |
| `FRIDGETRACK_KEYSTORE_BASE64` | Base64 of the release `.keystore` file (single line) |
| `FRIDGETRACK_KEYSTORE_PASSWORD` | Keystore password |
| `FRIDGETRACK_KEY_PASSWORD` | Release key password |
| `FRIDGETRACK_KEY_ALIAS` | Key alias (optional; defaults to `fridgetrack`) |

Certificate SHA-256 fingerprint (public; pin for `AllowedAPKSigningKeys`):
`06:B6:CE:38:87:04:DE:34:9C:7C:22:04:C3:BE:C7:59:0B:66:A8:60:50:E4:0C:4C:70:53:78:39:24:52:DE:31`.

## License & Credits

FridgeTrack itself is licensed under the [MIT License](LICENSE) (Copyright (c) 2026 Nio).

### Third-party libraries

The backend, Android app, and installable web app build on open-source libraries and fonts — see
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) for the full list of dependencies,
their licenses, and upstream project links.

### Shout-outs

Big thanks to the maintainers and contributors of FastAPI, Jetpack Compose, CameraX, ZXing, tess-two,
html5-qrcode, qrcode-generator, yt-dlp, and the wider open-source community — plus Open Food Facts,
Open Beauty Facts, and Open Products Facts for their open product databases.
