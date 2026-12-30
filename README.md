# FridgeTrack

> **Note / Hinweis:** This entire codebase (backend, web PWA, and native Android app) was written with AI assistance.

A self-hosted kitchen & household inventory tracker with barcode/QR scanning, expiration tracking, meal planning, recipe management (with multi-site & Instagram Reel import), receipt OCR & cost tracking, and a native Android app.

> **Deploying FridgeTrack? Start with [Authentication & Deployment Modes](#authentication--deployment-modes)** — one switch (`FRIDGETRACK_AUTH_MODE`) controls no-login, shared-token, and multi-user accounts.

## Documentation

- [Privacy policy / Datenschutz](docs/PRIVACY.md)
- [F-Droid / IzzyOnDroid release guide](docs/FDROID.md)
- [Quick Start](docs/QUICKSTART.md)
- [Troubleshooting](docs/TROUBLESHOOTING.md)

The hosted tier's legal pages (`https://fridgetrack.duckdns.org/datenschutz.html` and
`https://fridgetrack.duckdns.org/impressum.html`) are **drafts pending operator facts**;
self-hosting has no operator and those pages do not apply. The public `accounts` instance at
`https://fridgetrack.duckdns.org` is live (separate DB, WireGuard-only private instance unchanged).
See [docs/PRIVACY.md](docs/PRIVACY.md) and [docs/HOSTED-TIER.md](docs/HOSTED-TIER.md).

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
├── backend/   # Python FastAPI + SQLite REST API (serves Web PWA at /)
├── web/       # Zero-build German PWA (HTML/CSS/JS)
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
| **`FRIDGETRACK_AUTH_MODE`** | **`off`** | **Single auth switch: `off` (no login) \| `token` (one shared Bearer token) \| `accounts` (multi-user accounts)** |
| `FRIDGETRACK_DATA_DIR` | `.` (parent of `FRIDGETRACK_DB_PATH`) | Base data directory: central DB, `users/` (accounts mode), `app/` |
| `FRIDGETRACK_DB_PATH` | `<data_dir>/fridgetrack.db` | Central SQLite DB path (single-user DB, or users/sessions registry in `accounts` mode) |
| `FRIDGETRACK_API_TOKEN` | *(unset)* | Shared Bearer token for `FRIDGETRACK_AUTH_MODE=token` (required in that mode) |
| `FRIDGETRACK_AUTH_ORIGIN` | *(unset)* | Exact HTTPS origin allowed for state-changing browser requests (`https://host[:port]`, never `*`); **required** in `accounts` mode and for non-loopback Hosts |
| `FRIDGETRACK_REGISTRATION_ENABLED` | `1` | In `accounts` mode, set `0`/`false`/`no`/`off` to disable new sign-ups (invite-only / closed instance) |
| `FRIDGETRACK_SESSION_TTL_SECONDS` | `86400` | Account session lifetime in seconds (minimum 60) |
| `FRIDGETRACK_HOST` | `127.0.0.1` | Bind host |
| `FRIDGETRACK_PORT` | `8790` | Bind port |
| `FRIDGETRACK_WEB_DIR` | `../web` | Static Web UI directory |
| `FRIDGETRACK_APP_DIR` | `<db_dir>/app` | Directory for `latest.json` & `FridgeTrack.apk` self-updates |

An unknown `FRIDGETRACK_AUTH_MODE` value fails startup closed — it never silently downgrades to `off`.

#### Run Backend Tests
```bash
cd backend
pytest -q
```

## Authentication & Deployment Modes

Everything is controlled by **one switch**, `FRIDGETRACK_AUTH_MODE`. Leave it unset (or set `off`) for the classic self-hosted no-login experience; set `token` for a private shared token; set `accounts` for a public multi-user hosted instance.

### (a) Self-hosted, no login (`off`, default)

No user accounts, no login screen, no schema or behaviour changes — the whole app talks to one SQLite file. Recommended for WireGuard-only / private installations.

```bash
export FRIDGETRACK_AUTH_MODE=off          # optional: this is the default
export FRIDGETRACK_DATA_DIR=/var/lib/fridgetrack
export FRIDGETRACK_PORT=8790
uvicorn app:app --host 127.0.0.1 --port "$FRIDGETRACK_PORT"
# DB: /var/lib/fridgetrack/fridgetrack.db
```

### (b) Single shared token (`token`)

All `/api/*` routes (except `/api/health`, `/api/app/latest`, `/api/app/latest.apk`, and `/api/auth/config`) require `Authorization: Bearer <FRIDGETRACK_API_TOKEN>`. Still single-user, still one DB.

```bash
export FRIDGETRACK_AUTH_MODE=token
export FRIDGETRACK_API_TOKEN='replace-with-a-long-random-secret'
export FRIDGETRACK_DATA_DIR=/var/lib/fridgetrack
# Optional, needed for non-loopback browser access:
export FRIDGETRACK_AUTH_ORIGIN='https://fridge.example.com'
uvicorn app:app --host 127.0.0.1 --port 8790
```

### (c) Public multi-user accounts (`accounts`)

Each account has its own isolated SQLite database under `<data_dir>/users/<user_id>/fridgetrack.db`. The central DB (`FRIDGETRACK_DB_PATH`, default `<data_dir>/fridgetrack.db`) holds only `users` and `sessions`. Authentication is Bearer-only (no cookies → no CSRF surface). `POST /api/auth/register`, `POST /api/auth/login`, `POST /api/auth/logout`, `DELETE /api/auth/sessions`, `GET /api/auth/me`, and `DELETE /api/auth/me` provide accounts and self-service deletion.

```bash
export FRIDGETRACK_AUTH_MODE=accounts
export FRIDGETRACK_DATA_DIR=/var/lib/fridgetrack-hosted
# Central users/sessions registry (default: $FRIDGETRACK_DATA_DIR/fridgetrack.db):
export FRIDGETRACK_DB_PATH="$FRIDGETRACK_DATA_DIR/fridgetrack.db"
# Exact HTTPS browser origin, never '*' — required in accounts mode:
export FRIDGETRACK_AUTH_ORIGIN='https://fridgetrack.duckdns.org'
# Set 0 to close sign-ups (invite-only / existing users only):
export FRIDGETRACK_REGISTRATION_ENABLED=1
uvicorn app:app --host 127.0.0.1 --port 8791
```

- **Registration toggle:** `FRIDGETRACK_REGISTRATION_ENABLED=0` disables `POST /api/auth/register` (HTTP 403) and reports `"registration_enabled": false` in `GET /api/auth/config`, while existing accounts can still log in. Default is enabled (`1`).
- **Public app update path:** `/api/app/latest` and `/api/app/latest.apk` remain public in `accounts` mode (and `token` mode) so Android clients can check/download updates before logging in. Both read only `FRIDGETRACK_APP_DIR` — never any user's DB or user data.
- **Account deletion / privacy:** `DELETE /api/auth/me` (Bearer required) deletes all sessions for that user, removes `<data_dir>/users/<user_id>/fridgetrack.db` (plus `-wal`/`-shm`), and removes the users row. Other users are unaffected; old tokens immediately return 401.

### Running two instances side by side on the same host

Give each instance its **own data directory (and DB path) and port**. Never point a public instance at an existing private/self-hosted DB.

```bash
# Instance 1: existing private single-user DB, WG-only, no login
FRIDGETRACK_AUTH_MODE=off \
FRIDGETRACK_DATA_DIR=/var/lib/fridgetrack \
FRIDGETRACK_DB_PATH=/var/lib/fridgetrack/fridgetrack.db \
FRIDGETRACK_PORT=8790 \
uvicorn app:app --host 127.0.0.1 --port 8790

# Instance 2: NEW separate DB, public hosted tier with accounts
FRIDGETRACK_AUTH_MODE=accounts \
FRIDGETRACK_DATA_DIR=/var/lib/fridgetrack-hosted \
FRIDGETRACK_DB_PATH=/var/lib/fridgetrack-hosted/fridgetrack.db \
FRIDGETRACK_AUTH_ORIGIN=https://fridgetrack.duckdns.org \
FRIDGETRACK_PORT=8791 \
uvicorn app:app --host 127.0.0.1 --port 8791
```

`FRIDGETRACK_DATA_DIR` is the base for the central DB, the `app/` self-update directory, and (in `accounts` mode) the `users/` tree; `FRIDGETRACK_DB_PATH` explicitly pins the central SQLite file. In `accounts` mode, **backups must include the entire `<data_dir>/users/` directory** (all `<user_id>/fridgetrack.db` files, ideally with `-wal`/`-shm` or via SQLite's online backup API) **in addition to** the central `fridgetrack.db` users/sessions registry — backing up only the central DB loses every account's inventory, recipes, shopping list, receipts, and meal plans. See [docs/HOSTED-TIER.md](docs/HOSTED-TIER.md) for the hosted tier design and security checklist.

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

The `.github/workflows/release.yml` workflow (tag push `v*` or manual dispatch)
builds the signed APK and publishes `FridgeTrack.apk` plus `sha256sums.txt` as
GitHub Release assets. GitHub computes the `sha256:` asset digest that the
Android in-app updater verifies. Configure these **repository secrets** first:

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

The backend, Android app, and Web PWA build on open-source libraries and fonts — see
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) for the full list of dependencies,
their licenses, and upstream project links.

### Shout-outs

Big thanks to the maintainers and contributors of FastAPI, Jetpack Compose, CameraX, ZXing, tess-two,
html5-qrcode, qrcode-generator, yt-dlp, and the wider open-source community — plus Open Food Facts,
Open Beauty Facts, and Open Products Facts for their open product databases.
