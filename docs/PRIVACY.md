# Datenschutz / Privacy Policy

Stand / Last updated: 2026-12-30 · Verantwortlich / Controller: **Nio**
([@Nio20-max](https://github.com/Nio20-max))

FridgeTrack ist primär eine **selbst gehostete** Anwendung. Der optional
**bereits live betriebene gehostete Konten-Tarif**
(`FRIDGETRACK_AUTH_MODE=accounts`, API: `https://fridgetrack.duckdns.org`,
eigene Datenbank, Let's Encrypt-TLS) ist ein kostenloses, nicht-kommerzielles
Angebot für Privatpersonen; die private Single-User-Instanz bleibt
WireGuard-only. Diese Seite beschreibt genau, welche Daten dabei verarbeitet
werden — und dass im Selbst-Hosting-Betrieb **nichts** an den Betreiber
gesendet wird.

---

## 0. Rechtliche Webseiten / Legal web pages

Die vollständige deutsche **Datenschutzerklärung** (Art. 13 DSGVO, § 25 Abs. 2 Nr. 2 TDDDG)
und das **Impressum** (§ 5 DDG) liegen als statische, CSP-kompatible HTML-Seiten
ohne externe Abhängigkeiten vor:

| Seite | Landing Page (`website/`) | Web-PWA (`web/`) |
| --- | --- | --- |
| Datenschutzerklärung | [`website/datenschutz.html`](../website/datenschutz.html) | [`web/datenschutz.html`](../web/datenschutz.html) |
| Impressum | [`website/impressum.html`](../website/impressum.html) | [`web/impressum.html`](../web/impressum.html) |

Beide Seiten sind im Footer der Landing Page verlinkt; die Datenschutzerklärung
ist außerdem im gehosteten Auth-Bereich der Landing Page und im
`#auth-overlay .auth-card` der Web-PWA verlinkt (Art. 13 DSGVO bei Registrierung).
Auf der gehosteten Instanz sind sie unter
`https://fridgetrack.duckdns.org/datenschutz.html` und
`https://fridgetrack.duckdns.org/impressum.html` erreichbar (FastAPI
`StaticFiles` liefert keine endungslosen URLs aus). Auf beiden Seiten steht bis
zur Ergänzung der Platzhalter der sichtbare Hinweis
„Entwurf – Angaben vor Veröffentlichung ergänzen“.

**Ausnahme Selbst-Hosting:** Im Modus `FRIDGETRACK_AUTH_MODE=off` (und `token`)
ist der Selbst-Hostende Verantwortlicher nach Art. 4 Nr. 7 DSGVO; es wird nichts
an den Betreiber übertragen und die Datenschutzerklärung gilt nicht für diesen
Betrieb (siehe Abschnitt 1).

### Rechtliche Blocker vor Veröffentlichung / Legal blockers before publication

Nur nio kann die folgenden Tatsachen ergänzen — sie sind bewusst als Platzhalter
markiert und **nicht** erfunden:

- `[NIO LEGAL NAME]` — vollständiger legaler Name des Anbieters (§ 5 Abs. 1 Nr. 1 DDG)
- `[STREET, POSTAL CODE, CITY, GERMANY]` — ladungsfähige Anschrift (§ 5 Abs. 1 Nr. 1 DDG)
- `[PRIVACY EMAIL]` — Kontakt-E-Mail für Impressum und Datenschutzanfragen
- `[PHONE OPTIONAL]` — Telefonnummer (nur falls vorhanden, sonst entfernen)
- `[UST-IDNR ODER 'keine']` — USt-IdNr., falls vorhanden
- `[HANDELSREGISTER ODER 'nicht eingetragen']` — Handelsregistereintrag, falls vorhanden
- `[CONTABO LEGAL ENTITY + ADDRESS]` — verantwortliche Contabo-Rechtsentität und Anschrift
- `[COMPETENT LANDESDATENSCHUTZBEHOERDE]` — zuständige Landesdatenschutzbehörde (ergibt sich aus dem Bundesland der Anschrift; Art. 77 DSGVO)
- `[NGINX LOG RETENTION]` — konkrete Aufbewahrungsfrist der nginx-Zugriffsprotokolle
- `[BACKUP RETENTION]` — konkrete Rotationsfrist der Sicherheits-/Datenbank-Backups
- `[DUCKDNS ACCOUNT EMAIL]` — für den DuckDNS-Account hinter `fridgetrack.duckdns.org` verwendete E-Mail-Adresse
- `[EU-US TRANSFER MECHANISM]` — tatsächlicher Übermittlungsmechanismus für DuckDNS / Let's Encrypt (ISRG) nach Art. 44 ff. DSGVO

Erst wenn alle Platzhalter ersetzt und der Hinweis „Entwurf – Angaben vor
Veröffentlichung ergänzen“ entfernt ist, dürfen die Seiten als rechtsverbindlich
veröffentlicht werden. § 18 Abs. 2 MStV („verantwortlich i. S. d. …“) ist für
dieses Angebot nicht anwendbar; der VSBG-Hinweis ist freiwillig.

---

## 1. Zwei Betriebsarten / Two deployment modes

| | **Selbst gehostet (`off`, Standard)** | **Gehosteter Konten-Tarif (`accounts`, optional)** |
| --- | --- | --- |
| Konto nötig? / Account required? | **Nein / No** | Ja (Benutzername + Passwort) |
| Wer speichert die Daten? | **Du / You**, auf deinem eigenen Server | Der Betreiber auf `vps_big` |
| Daten an Betreiber? / Sent to operator? | **Nein, gar nichts / No, nothing at all** | Nur die unten aufgeführten Kontodaten |
| Datenbank | Eine lokale SQLite-Datei | Zentrale `users`/`sessions`-DB + eine getrennte SQLite-DB pro Konto |

**Wichtig / Important:** Im Modus `FRIDGETRACK_AUTH_MODE=off` (und `token`)
sendet die App **keine** Daten an den Betreiber — kein Telemetrie-Ping, keine
Kontodaten, keine Nutzungsstatistik. Deine Lebensmittel, Rezepte, Einkaufslisten,
Bons und Essenspläne verbleiben ausschließlich auf deinem eigenen Server bzw.
Gerät. Es gibt keine Phone-Home-Funktion und keine Lizenzprüfung.
**In self-hosted off/token mode, nothing is sent to the operator** — no telemetry,
no account data, no usage statistics. Your inventory, recipes, shopping lists,
receipts and meal plans stay on your own server/device. No phone-home, no licence check.

Externe Dienste werden nur auf **deine ausdrückliche Aktion hin** kontaktiert:
der Barcode-Lookup (Open Food Facts / Open Beauty Facts / Open Products Facts)
und — falls du ihn aktivierst — der Rezept-URL-/Instagram-Import. Diese Requests
gehen direkt vom von dir betriebenen Backend an den jeweiligen Dienst, nicht
über den Betreiber. Die Android-App prüft optional GitHub Releases nach APK-Updates.
/ Third-party services are contacted **only by your explicit action** (barcode
lookup, recipe URL/Instagram import, optional GitHub Releases update check) and
not relayed through the operator.

---

## 2. Was der gehostete Tarif speichert / What the hosted tier stores

### 2.1 Konto & Authentifizierung / Account & authentication

- **Benutzername / Username** (3–32 Zeichen, normalisiert auf Kleinbuchstaben)
  in der zentralen SQLite-DB (`users`-Tabelle), zusammen mit einer zufälligen
  `user_id` und dem Erstellungszeitpunkt. **Keine E-Mail-Adresse**, kein Name,
  keine Telefonnummer, kein Geburtsdatum. Es werden **keine E-Mails versendet**;
  ein Passwort-Reset ist daher nicht möglich (bitte ein starkes, merkbares
  Passwort wählen).
- **Passwort-Hash / Password hash**: ausschließlich ein **scrypt**-Hash
  (`N=2**16, r=8, p=1`, 16 Byte Salt, 32 Byte Ableitung). Das Klartext-Passwort
  wird nie gespeichert, nie geloggt und nie an den Client zurückgesendet.
- **Session-Token-Hash / Session token hash**: Bei Login/Registrierung wird ein
  zufälliges 256-Bit-Bearer-Token erzeugt; in der `sessions`-Tabelle liegt nur
  dessen **SHA-256-Hash** zusammen mit `user_id`, `created_at` und `expires_at`
  (Standard-TTL **24 Stunden** / `FRIDGETRACK_SESSION_TTL_SECONDS=86400`).
  Das Klartext-Token existiert nur im Client: auf `website/` ausschließlich im
  Arbeitsspeicher des aktuellen Tabs (gelöscht beim Verlassen/Logout), in der
  Web-PWA und Android-App im jeweiligen lokalen/verschlüsselten Speicher.
  **Keine Session-Cookies**, kein Tracking-Cookie, kein Token in URLs.
- **Zugriffsprotokolle / Access logs**: Der Reverse-Proxy kann zur
  Fehlerdiagnose und Missbrauchsabwehr vorübergehend IP-Adresse, Zeitstempel,
  Pfad und Statuscode protokollieren (ohne Passwörter oder Token-Inhalte).

### 2.2 Deine App-Daten / Your application data

Alle Inhalte liegen in einer **pro Konto getrennten SQLite-Datei**
`<data_dir>/users/<user_id>/fridgetrack.db`:

- Kühlschrank-/Vorrats-/Haushaltsartikel, Mengen, Mindestbestände, Favoriten,
  Ablaufdaten
- Rezepte (inkl. importierter Rezepttexte/Bilder-URLs), Essensplan,
  Einkaufsliste
- Kassenbons / Ausgaben (Beträge, Kategorien, Datum, ggf. hochgeladene
  Bon-Fotos)
- Lokal zwischengespeicherte Produktinformationen aus Barcode-Lookups

Es gibt **keine Analyse / no analytics**, **kein Werbe-Tracking**, **keine
Third-Party-Tracker**, **kein Pixel**, **keine Verkauf oder Weitergabe** deiner
Daten an Dritte. Die statische Landing Page (`website/`) und die Web-PWA laden
alle Skripte, Fonts und Bilder lokal (keine CDN-Requests, strict CSP).

### 2.3 Hosting & Infrastruktur

Der gehostete Tarif läuft auf einem privaten Homelab-Server (`vps_big`) über
HTTPS (`https://fridgetrack.duckdns.org`, Let's Encrypt). Die statische UI kann
über GitHub Pages (`https://nio20-max.github.io/FridgeTrack/`) ausgeliefert
werden; GitHub protokolliert dabei nach seiner eigenen Datenschutzerklärung
Zugriffe (u. a. IP-Adressen) auf die statischen Dateien.

---

## 3. Löschung & Aufbewahrung / Deletion & retention

- **Konto sofort löschen / Delete your account immediately**:
  - In der Web-PWA: Einstellungen → **Konto löschen** (ruft `DELETE /api/auth/me`
    mit deinem Bearer-Token auf).
  - Per API: `DELETE /api/auth/me` mit `Authorization: Bearer <token>`.
  - Auf der Landing Page: logout löscht das Token im Tab; für die Kontolöschung
    bitte die Web-PWA nach dem Login verwenden oder den Betreiber kontaktieren.
- `DELETE /api/auth/me` löscht **in einer Transaktion** alle Sessions und den
  `users`-Eintrag und entfernt anschließend
  `<data_dir>/users/<user_id>/fridgetrack.db` einschließlich `-wal`/`-shm`/
  `-journal`-Sidecars. Danach sind alle alten Tokens sofort ungültig (HTTP 401).
  Andere Konten sind nicht betroffen.
- **Logout** (`POST /api/auth/logout`) löscht nur die aktuelle Session;
  `DELETE /api/auth/sessions` widerruft alle Sessions aller Geräte.
- **Aufbewahrung / Retention**: Es gibt keine feste Aufbewahrungsfrist für
  Kontodaten; Daten bleiben bis zur Kontolöschung bestehen. Sicherheits- und
  Datenbank-Backups können gelöschte Daten vorübergehend bis zum nächsten
  Backup-Rotationszyklus enthalten (best-effort, keine Garantie).
- **Keine E-Mail-Wiederherstellung**: Da keine E-Mail gespeichert wird, ist nach
  Passwortverlust nur eine neue Registrierung oder Kontolöschung durch den
  Betreiber (nach Identitätsprüfung) möglich.

---

## 4. Deine Rechte / Your rights

Du kannst jederzeit Auskunft über deine gespeicherten Kontodaten verlangen,
die Berichtigung falscher Daten, die Einschränkung der Verarbeitung oder die
Löschung des Kontos. Kontakt: GitHub Private Message an
[@Nio20-max](https://github.com/Nio20-max) (keine Geheimnisse in öffentlichen
Issues). Der Dienst ist kostenlos und nicht-kommerziell; es werden keine Daten
zu Werbezwecken verarbeitet.

---

## 5. English summary

FridgeTrack is primarily self-hosted. In the default `FRIDGETRACK_AUTH_MODE=off`
(and `token`) mode, **nothing is sent to the operator**: no telemetry, no account
data, no analytics. All data stays in your own SQLite database and no phone-home
or licence check exists. Third-party lookups (Open Food Facts etc.) and recipe
imports happen only on your explicit action, directly from your backend.

The optional free, non-commercial hosted accounts tier
(`FRIDGETRACK_AUTH_MODE=accounts` at `https://fridgetrack.duckdns.org`) stores:
- a **username** (3–32 chars, lowercased), random `user_id` and creation time —
  **no email address**, no name, no phone number, **no emails sent**, no password
  recovery;
- a **scrypt password hash** (`N=2**16, r=8, p=1`) — never the plaintext password;
- a **SHA-256 hash of a random 256-bit Bearer session token** with expiry
  (24 h default) — no session cookies, no token in URLs;
- your app data (inventory, recipes, meal plan, shopping list, receipts/expenses)
  in a **separate SQLite database per account**;
- temporary reverse-proxy access logs (IP, timestamp, path, status) for security
  and abuse prevention; GitHub logs requests to static Pages assets if used.

**No analytics, no email, no advertising, no third-party trackers, no data sale.**
Delete your account at any time via **Settings → „Konto löschen“** in the web PWA
or `DELETE /api/auth/me` with your Bearer token: this revokes all sessions, deletes
the user row, and removes your per-user SQLite database including WAL/SHM files.
Backups may retain deleted data until the next rotation cycle.
