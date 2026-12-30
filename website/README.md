# FridgeTrack Website (statisch)

Eigenständige, einseitige Landing Page für FridgeTrack — getrennt von der App-PWA in `../web/`.

## Vorschau

Kein Build und keine externen Abhängigkeiten nötig. Einfach `website/index.html` im Browser öffnen oder lokal servieren:

```bash
cd website
python3 -m http.server 8000
# http://localhost:8000/
```

Alle Screenshots liegen lokal in `website/images/`; Lizenz, Notices und README verlinken auf `https://github.com/Nio20-max/FridgeTrack/blob/main/...`. Die Seite funktioniert daher sowohl auf GitHub Pages als auch direkt im Repository.

## Gehosteter Tarif / API-Basis

Das Registrierungs- und Anmeldeformular ist **optional** und ausschließlich für den kostenlosen gehosteten Tarif gedacht. Für den Selbst-Hosting-Betrieb ist kein Konto erforderlich.

Die API-Basis ist fest auf `https://fridgetrack.duckdns.org/api/auth` verdrahtet (kein Runtime-Override über `window` oder DOM-Attribute). Das Formular sendet `POST .../register` bzw. `POST .../login` mit JSON `{ "username": "...", "password": "..." }` (Benutzername 3–32 Zeichen; Passwort mindestens 10 Zeichen mit Buchstaben und Ziffern). Das Backend antwortet mit einem Bearer-Token (`access_token`), das ausschließlich im Speicher des aktuellen Tabs gehalten wird (nicht in `sessionStorage` oder `localStorage`) und beim Verlassen der Seite (`pagehide`/`beforeunload`) sowie beim Logout (`POST .../logout`) gelöscht wird. Es werden keine Session-Cookies gesetzt und kein Token in eine URL geschrieben. Ist kein gehostetes Backend konfiguriert oder kommt kein Token zurück, zeigt die Seite eine verständliche Fehlermeldung statt eines kaputten Formulars.

## Dateien

- `index.html` — komplette responsive Landing Page (deutsch, barrierearm)
- `styles.css` — Dark-Theme-Designsystem passend zu `../web/styles.css`, optional `data-theme="light"` auf `<html>`
- `app.js` — Mobile-Navigation, Tab-Wechsel, gehostetes Auth-Formular, Copy-to-Clipboard
- `images/` — kopierte Screenshots aus `docs/screenshots/` für GitHub-Pages-kompatible relative Pfade
