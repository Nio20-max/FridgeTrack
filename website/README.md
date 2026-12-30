# FridgeTrack Website (statisch)

Eigenständige, einseitige Landing Page für FridgeTrack — getrennt von der App-PWA in `../web/`.

## Vorschau

Kein Build und keine externen Abhängigkeiten nötig. Einfach `website/index.html` im Browser öffnen oder lokal servieren (damit die relativen Pfade zu `../docs/screenshots/`, `../LICENSE` und `../README.md` funktionieren):

```bash
cd ..
python3 -m http.server 8000
# http://localhost:8000/website/
```

## Gehosteter Tarif / API-Basis

Das Registrierungs- und Anmeldeformular ist **optional** und ausschließlich für den kostenlosen gehosteten Tarif gedacht. Für den Selbst-Hosting-Betrieb ist kein Konto erforderlich.

Standardmäßig sendet das Formular `POST <origin>/api/auth/register` bzw. `POST <origin>/api/auth/login` mit JSON `{ "username": "...", "password": "..." }` (Benutzername oder E-Mail-Adresse; Passwort mindestens 10 Zeichen mit Buchstaben und Ziffern). Das Backend antwortet mit einem Bearer-Token (`access_token`), es werden keine Session-Cookies gesetzt. Ist kein gehostetes Backend konfiguriert, zeigt die Seite eine verständliche Fehlermeldung statt eines kaputten Formulars.

Die Basis-URL lässt sich überschreiben über:

- `window.FRIDGETRACK_HOSTED_API_BASE` (vor `app.js` setzen), oder
- `data-hosted-api-base="/api/auth"` am Formular `#hosted-register-form`.

## Dateien

- `index.html` — kompletteresponsive Landing Page (deutsch, barrierearm)
- `styles.css` — Dark-Theme-Designsystem passend zu `../web/styles.css`, optional `data-theme="light"` auf `<html>`
- `app.js` — Mobile-Navigation, Tab-Wechsel, gehostetes Auth-Formular, Copy-to-Clipboard
