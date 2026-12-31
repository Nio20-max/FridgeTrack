# Contributing to FridgeTrack / Mitwirken

Beiträge sind willkommen — Bugfixes, Tests, Dokumentation, Übersetzungen und Features.
Deutsch oder Englisch ist in Issues, PRs und Code-Kommentaren beide okay.

> **Hinweis:** Die gesamte Codebasis (Backend, Web-PWA, Android-App) wurde mit
> KI-Unterstützung geschrieben. Review deine Änderungen entsprechend sorgfältig.
> **Note:** The entire codebase was written with AI assistance. Review your own
> changes carefully before submitting.

## Sicherheitsregeln / Security rules

- **Keine Secrets in Git:** keine Passwörter, API-Tokens, Session-Tokens, Keystore-Dateien
  oder privaten Daten in Code, Tests, Logs, Issues oder PRs.
  **Never commit secrets** — passwords, API tokens, session tokens, keystores or personal data.
- **Sicherheitslücken nicht öffentlich melden:** siehe [SECURITY.md](SECURITY.md) für
  vertrauliche Offenlegung. **Report vulnerabilities privately** via SECURITY.md.
- Zwei Sicherheitseigenschaften dürfen nie geschwächt werden:
  1. Fail-closed Auth-Konfiguration (`FRIDGETRACK_AUTH_MODE`, exakte HTTPS-Origin
     `FRIDGETRACK_AUTH_ORIGIN` im `accounts`-Modus).
  2. SSRF-Härtung (HTTPS-only, DNS-Rebinding-Pinning, Blocklist privater IPs,
     begrenzte Antwortgrößen) in `backend/services.py`.
- Der Standardbetrieb `FRIDGETRACK_AUTH_MODE=off` (kein Login, eine lokale SQLite-DB)
  muss weiterhin ohne Konto und ohne externe Abhängigkeiten funktionieren.

## Entwicklung / Development

### Backend & Web-PWA

```bash
cd backend
python3 -m venv .venv
source .venv/bin/activate
pip install -r requirements.txt
pytest -q test_api.py

# Server (served Web-PWA unter /)
uvicorn app:app --host 127.0.0.1 --port 8790
```

Die Web-PWA in `web/` ist bewusst **build-frei** (reines HTML/CSS/JS, lokale
Vendoren für QR-Bibliotheken und Fonts). Kein npm-Build nötig; Syntax mit
`node --check web/app.js` prüfen. Es gibt keine öffentliche Website und keinen gehosteten Dienst.

### Android

```bash
cd android
./gradlew assembleDebug
```

Benötigt JDK 21 und Android SDK (API 35, Build-Tools 35.0.0). Der Debug-APK
liegt danach unter `android/app/build/outputs/apk/debug/app-debug.apk`.
Release-Signatur-Material niemals ins Repository legen.

### Vor jedem PR / Before every PR

```bash
pytest -q backend/test_api.py
node --check web/app.js
git diff --check
(cd android && ./gradlew assembleDebug)   # bei Android-Änderungen
```

Die GitHub Actions CI (`.github/workflows/ci.yml`) führt diese Prüfungen bei
Push/PR auf `main` automatisch aus.

## Branch- & Commit-Konvention / Branch & commit workflow

1. Forken oder auf einem Feature-Branch arbeiten (`feature/<topic>`, `fix/<topic>`).
   Nicht direkt auf `main` committen.
2. Kleine, fokussierte Commits mit aussagekräftiger Nachricht
   (`Fix ...`, `Add ...`, `Harden ...`).
3. Tests für neues Verhalten ergänzen (`backend/test_api.py` bzw. Android-Tests).
4. PR mit ausgefüllter Vorlage öffnen; Beschreibung, Verifizierungsbefehle und
   Ausgabe angeben.
5. Bei Änderungen an Nutzung oder Konfiguration:
   `README.md`, `docs/QUICKSTART.md` und `CHANGELOG.md` im selben PR aktualisieren.
   FridgeTrack ist ausschließlich selbst gehostet / lokal — es gibt keinen
   öffentlichen Hosting-Dienst und keine hosted accounts.

## Lizenzen / Licenses

Mit einem Beitrag stimmst du zu, dass dein Beitrag unter der
[MIT-Lizenz](LICENSE) (Copyright (c) 2026 Nio) veröffentlicht wird.
Externe Bibliotheken und Fonts müssen in [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)
mit Version, Lizenz und Upstream-Link dokumentiert werden; neue Abhängigkeiten
sollten nach Möglichkeit lokal vendort oder exakt gepinnt werden.

## Kontakt / Contact

Fragen zu Beiträgen: GitHub Issues oder Diskussionen im Repository.
Sicherheitsmeldungen: ausschließlich wie in [SECURITY.md](SECURITY.md) beschrieben.
