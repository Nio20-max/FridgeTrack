# FridgeTrack

> **Note / Hinweis:** This entire codebase (backend, web PWA, and native Android app) was written with AI assistance.

A self-hosted kitchen & household inventory tracker with barcode/QR scanning, expiration tracking, meal planning, recipe management (with multi-site & Instagram Reel import), receipt OCR & cost tracking, and a native Android app.

## Features

- **Inventory & Expiration Tracking (Kühlschrank, Gefrierfach, Vorrat, Bad & Haushalt)**
  - Track food, freezer items, pantry staples, and household/drugstore products (shampoo, toilet paper, detergent, etc.).
  - Automatic grouping of multiple batches of the same product with different expiration dates (showing combined total, soonest expiry, and expandable per-batch controls).
  - Colorblind-safe status indicators (high-contrast Teal / Amber / Magenta paired with distinct icons and labels).
  - **Favorites & Auto-Restock (Mindestbestand):** Set a minimum stock quantity on staples — when stock drops below the threshold, the shortfall is automatically added to your shopping list.
- **Barcode & QR Scanning (In / Out)**
  - Camera scanning (Android ML Kit + Web `html5-qrcode`) and USB/Bluetooth HID barcode scanner support.
  - FEFO (*First Expired, First Out*) scan-out mode.
  - Printable action QR codes (`FRIDGE:MODE:IN` / `FRIDGE:MODE:OUT`) to switch modes by scanning a sticker on the fridge door.
  - Automatic product lookup via **Open Food Facts**, **Open Beauty Facts**, and **Open Products Facts** with local caching and one-tap renaming (renamed products are remembered for future scans).
- **Recipes & Meal Planning (Rezepte & Essensplan)**
  - Full recipe detail view with step-by-step checkable cooking instructions and a live **portion/person scaler**.
  - **"Reste verwerten" filter:** Highlights and sorts recipes that use ingredients expiring soon.
  - **Multi-site URL import:** Supports Schema.org JSON-LD, Microdata, and OpenGraph (e.g. Einfach Backen, EatSmarter, Bianca Zapatka, Gaumenfreundin, BBC Good Food, Chefkoch, etc.).
  - **Instagram Reel background import:** Share a Reel directly from Instagram to FridgeTrack on Android (`ACTION_SEND`) — the server extracts the recipe in the background using `yt-dlp` + embed fallback.
  - **Photo/OCR recipe import:** Photograph a cookbook or magazine page on Android to parse ingredients and steps via on-device ML Kit OCR.
  - **Weekly Meal Plan (Essensplan):** Plan Breakfast, Lunch, Dinner, and Snacks by day with per-meal servings and one-tap **"Wocheneinkauf erstellen"** to add all missing ingredients for the week to the shopping list.
- **Shopping List & Receipt Cost Tracking (Einkaufsliste & Ausgaben)**
  - Check off items and move them straight into inventory on checkout.
  - Full-resolution receipt camera capture & gallery import with on-device ML Kit OCR + German supermarket receipt parser (REWE, EDEKA, Aldi, Lidl, Kaufland, dm, Rossmann, etc.).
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
└── android/   # Native Kotlin + Jetpack Compose + Material 3 + CameraX + ML Kit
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
| `FRIDGETRACK_DB_PATH` | `./fridgetrack.db` | SQLite database file path |
| `FRIDGETRACK_WEB_DIR` | `../web` | Static Web UI directory |
| `FRIDGETRACK_APP_DIR` | `<db_dir>/app` | Directory for `latest.json` & `FridgeTrack.apk` self-updates |

#### Run Backend Tests
```bash
cd backend
pytest -q
```

### 2. Android App

Requires JDK 21 and Android SDK (API 35).

```bash
cd android
./gradlew assembleDebug
```

The APK will be generated at `android/app/build/outputs/apk/debug/app-debug.apk`.
Configure your server URL inside the app via **Settings (gear icon)**.

## License & Credits

FridgeTrack itself is licensed under the [MIT License](LICENSE) (Copyright (c) 2026 Nio).

### Third-party libraries

The backend, Android app, and Web PWA build on open-source libraries and fonts — see
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) for the full list of dependencies,
their licenses, and upstream project links.

### Shout-outs

Big thanks to the maintainers and contributors of FastAPI, Jetpack Compose, CameraX, ML Kit,
html5-qrcode, qrcode-generator, yt-dlp, and the wider open-source community — plus Open Food Facts,
Open Beauty Facts, and Open Products Facts for their open product databases.
