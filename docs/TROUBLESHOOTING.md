# FridgeTrack – Fehlerbehebung (Troubleshooting)

Konkrete Ursachen und Fixes für die häufigsten Probleme bei der Selbst-Host-Installation.
Vorher prüfen: `docker compose ps`, `docker compose logs -f fridgetrack`,
`curl -v http://localhost:8790/api/health`.

---

## Android-App zeigt „Offline“

**Ursache 1: `localhost` auf dem Handy.**
`http://localhost:8790` zeigt auf das **Smartphone selbst**, nicht auf deinen Server.
Nur wenn die App auf demselben Rechner (oder Emulator mit Loopback-Weiterleitung) läuft,
ist `localhost` richtig.

**Fix:** In der App → **Einstellungen (Zahnrad)** → **Server-URL** die LAN-IP des
Docker-Hosts eintragen, z. B. `http://192.168.1.10:8790`. Host-IP herausfinden:
`ip addr` / `hostname -I` (Linux) oder `ipconfig` (Windows).
In `docker-compose.yml` den Port nicht nur an `127.0.0.1` binden, sondern an die LAN-IP:

```yaml
ports:
  - "192.168.1.10:8790:8790"
```

Danach `docker compose up -d` und testen:
`curl http://192.168.1.10:8790/api/health` vom Handy-Browser oder einem anderen LAN-Gerät.
Firewall (UFW/firewalld/Windows-Firewall) muss eingehend TCP 8790 erlauben.

**Ursache 2: Klartext-HTTP für LAN-IP ist in der App nicht freigeschaltet.**
Standardmäßig erlaubt die Android-App unverschlüsseltes HTTP nur für `localhost`,
`127.0.0.1` und `::1`. Für eine LAN-IP wie `http://192.168.1.10:8790` oder einen
`*.local`-mDNS-Namen muss der User-Opt-in **„LAN-Klartext erlauben“** in den
Server-Einstellungen aktiviert sein; ohne Opt-in wird der Request abgelehnt →
Anzeige „Offline“. Der Schalter erlaubt Klartext **nur** für RFC1918-IPs
(`10/8`, `172.16/12`, `192.168/16`) und `*.local`; öffentliche Hosts, ein absoluter
`login_endpoint` und APK-Downloads bleiben HTTPS-pflichtig. Eine `network_security_config.xml`
muss nicht angepasst werden.

**Fix (empfohlen): HTTPS-Reverse-Proxy (Caddy)** vor den Container schalten und in der
App `https://fridge.example.com` einstellen; `docker-compose.yml` kann auf
`127.0.0.1:8790:8790` bleiben. Rezept siehe [QUICKSTART.md](QUICKSTART.md#4-https-mit-caddy-empfohlen-für-handy--lan-domain).
Für ein vertrauenswürdiges LAN genügt alternativ der Schalter **„LAN-Klartext erlauben“**;
HTTPS ist langfristig sicherer (keine Klartext-Token im WLAN) und nötig für den
Web-Kamera-Scan.

**Ursache 3: Auth aktiviert, aber kein Token / keine Anmeldung in der App.**
Bei `FRIDGETRACK_AUTH_MODE=token` oder `accounts` liefert die API `401` → die App
meldet Offline. Siehe [401 unauthorized](#401-unauthorized) und in der App die
Zugangsdaten/Bearer-Token-Einstellung prüfen.

**Ursache 4: Container läuft nicht / Healthcheck rot.**
`docker compose logs --tail=100 fridgetrack` lesen; bei `address already in use`
den Prozess auf Port 8790 identifizieren (`ss -tlnp | grep 8790`) und Processor/Compose-Stack
auflösen, bevor neu gestartet wird.

---

## Web-Kamera-Scan funktioniert nicht

**Symptom:** „Kamera nicht verfügbar: …“, schwarzes Scanner-Feld oder Berechtigungsfehler.

**Ursache: Kein „sicherer Kontext“ (Secure Context).**
Browser (`getUserMedia` / `html5-qrcode`) erlauben Kamerazugriff nur über `https://`
oder `http://localhost` / `http://127.0.0.1`. Über `http://192.168.1.10:8790` oder
eine LAN-Domain ohne TLS ist die Kamera-API nicht verfügbar.

**Fix:**
- Lokal am Docker-Host: `http://localhost:8790` verwenden (funktioniert ohne TLS).
- Vom Handy/anderen Gerät: HTTPS über Caddy/Traefik einrichten
  (siehe [QUICKSTART.md](QUICKSTART.md#4-https-mit-caddy-empfohlen-für-handy--lan-domain))
  und die Web-App über `https://…` öffnen.
- Browser-Berechtigung für die Kamera erlauben; bei HTTP-LAN-Alternativen kann man
  Chrome-Flag `unsafely-treat-insecure-origin-as-secure` setzen – nur als Notbehelf.
- Ohne Kamera: USB-/Bluetooth-Barcode-Scanner oder manuelle Code-Eingabe nutzen.

---

## 403 `{"detail":"Origin not allowed"}`

**Ursache:** Bei aktivierter Authentifizierung (`token` oder `accounts`) sendet der
Browser bei schreibenden Requests (`POST`/`PUT`/`DELETE`) einen `Origin`-Header.
Dieser muss **exakt** `FRIDGETRACK_AUTH_ORIGIN` entsprechen. Ist die Variable leer,
falsch oder mit `*` / Pfad / `http://` gesetzt, blockiert die Auth-Middleware den Request.

**Fix in `docker-compose.yml`:**

```yaml
environment:
  FRIDGETRACK_AUTH_MODE: "accounts"          # oder "token"
  FRIDGETRACK_AUTH_ORIGIN: "https://fridgetrack.example.com"  # exakt, kein '*', kein Pfad, kein http://
```

- Kein Trailing Slash, kein Port, falls 443 genutzt wird; bei Port 8443 z. B.
  `https://fridgetrack.example.com:8443`.
- Die **im Browser tatsächlich geöffnete** Origin muss übereinstimmen
  (`https://` vs. `http://`, `www.` vs. ohne `www.`, Port!).
- Bei `accounts` ist `FRIDGETRACK_AUTH_ORIGIN` zwingend; der Container startet sonst
  gar nicht (Fail-Closed). Nach Änderung `docker compose up -d` ausführen.
- Bei nicht-Loopback-Hosts ist wildcard CORS generell deaktiviert; ohne passende Origin
  bzw. ohne passendes Origin-Schema werden auch Preflight-Requests nicht freigegeben.

---

## 401 `{"detail":"Authentication required"}`

**Ursache:** `FRIDGETRACK_AUTH_MODE` ist `token` oder `accounts`, aber der Request
trägt kein gültiges `Authorization: Bearer <TOKEN>`.

**Fix für `token`-Modus:**
- `FRIDGETRACK_API_TOKEN` in `docker-compose.yml` / `.env` gesetzt und Container neu gestartet
  (`docker compose up -d`). Ist der Token leer, lehnt der Server **alle** geschützten
  Requests ab.
- Token im Client als `Authorization: Bearer <token>` senden:
  ```bash
  curl -H "Authorization: Bearer $FRIDGETRACK_API_TOKEN" \
    http://localhost:8790/api/items
  ```
- In der Android-App / Web-UI: Token-Feld mit exakt demselben Wert befüllen (keine
  Leerzeichen, kein `Bearer `-Präfix im Feld, falls die App den Header selbst baut).
- Geheimnis ggf. neu erzeugen: `openssl rand -hex 32`, in `.env` eintragen, neu starten.

**Fix für `accounts`-Modus:**
- Über `/api/auth/register` (oder `/api/auth/login` bei bestehendem Konto) anmelden;
  die Antwort enthält `access_token`, der als `Bearer` verwendet wird.
- Session abgelaufen? `FRIDGETRACK_SESSION_TTL_SECONDS` (Standard 86400 s) → erneut login.
- Alte Sessions nach Account-Löschung oder DB-Restore: `POST /api/auth/logout` bzw.
  neu anmelden.

**Hinweis:** `/api/health`, `/api/app/latest` und `/api/app/latest.apk` sind bewusst
öffentlich, damit Healthcheck und App-Update-Prüfung funktionieren.

---

## ACME / DuckDNS: Zertifikat wird nicht ausgestellt

**Symptom:** Caddy/Traefik-log: `challenge failed`, `timeout`, `unauthorized`,
`404` auf `/.well-known/acme-challenge/`, oder `connection refused`.

**Checkliste / Fix:**
1. **DNS zeigt auf den richtigen Host:** `dig +short fridge.example.com` (oder DuckDNS-
   Domain) muss die **öffentliche IP** des Docker-Hosts zurückgeben. DuckDNS-IP ggf. mit
   `curl "https://www.duckdns.org/update?domains=<name>&token=<token>&ip="` aktualisieren.
2. **Ports 80 und 443** müssen von außen zum Host durchreichen (Router-Portfreigabe,
   UFW/firewalld: `sudo ufw allow 80,443/tcp`). Für HTTP-01 ist Port 80 zwingend offen.
3. **Caddy-Laufzeit**: `Caddyfile` mit `:80`-Zugriff testen; Logs:
   `docker compose logs -f caddy`. Kein anderer Prozess darf Port 80/443 belegen
   (`ss -tlnp | grep -E ':80|:443'`).
4. **Rate-Limit:** Let’s Encrypt erlaubt nur wenige Fehlversuche pro Domain/Stunde.
   Nach vielen Fehlversuchen warten oder Staging-Endpoint zum Testen nutzen; nicht
   im Minutentakt neu starten.
5. **Keine HTTP-Weiterleitung auf HTTPS erzwingen**, bevor ACME funktioniert – Caddy
   löst `/.well-known/acme-challenge/` selbst auf Port 80.
6. **Internes LAN ohne öffentliche IP:** ACME/HTTP-01 funktioniert nicht. Entweder
   eigene CA / selbstsigniertes Zertifikat in Caddy (`tls /etc/caddy/cert.pem /etc/caddy/key.pem`)
   und Zertifikat auf den Geräten vertrauen, oder DNS-01-Challenge mit DuckDNS-API
   (nur bei Unterstützung) / internem ACME-Server verwenden.
7. **Origin nach TLS-Wechsel anpassen:** `FRIDGETRACK_AUTH_ORIGIN` muss genau die neue
   `https://…`-Origin enthalten, sonst 403 (siehe oben).

---

## In-App-Update schlägt fehl: „Kein SHA-256-Prüfwert …“

**Symptom:** Meldung `Kein SHA-256-Prüfwert im Release vorhanden – Installation abgebrochen`
oder `SHA-256-Prüfung fehlgeschlagen`.

**Ursache:** Die Android-App verifiziert jede APK zwingend gegen einen 64-stelligen
SHA-256-Hex-Digest aus `/api/app/latest` (bzw. GitHub Releases `digest`-Feld,
Format `sha256:<hex>`). Ohne Digest oder bei abweichender Datei wird die Installation
aus Sicherheitsgründen abgebrochen – das ist kein Server-Bug.

**Fix:**
- Release auf GitHub mit APK-Asset **und** `digest` veröffentlichen: Beim Erstellen
  eines GitHub-Releases wird für Asset-Uploads ein `sha256:<hex>`-Digest gesetzt;
  alternativ in `latest.json` unter `FRIDGETRACK_APP_DIR` ein `sha256`-Feld mit dem
  Hex-Hash der ausgelieferten APK ergänzen:
  ```bash
  sha256sum FridgeTrack.apk
  ```
  Format: 64 Kleinbuchstaben `[0-9a-f]` (optional `sha256:`-Präfix).
- Hash muss zur **exakt ausgelieferten Datei** passen (nicht zu einem älteren Build/
  anderem Asset). Nach Re-Upload oder Rebuild Digest neu berechnen.
- Prüfen: `curl -s https://api.github.com/repos/Nio20-max/FridgeTrack/releases/latest`
  → `assets[].digest` und `browser_download_url` (muss von `github.com` oder
  `objects.githubusercontent.com` kommen).
- Cache: `/api/app/latest` cached GitHub-Antworten 10 Minuten; nach Release-Änderung
  bis zu 10 Minuten warten oder Container neu starten.

---

## Datenbank-Berechtigungen / `attempt to write a readonly database`

**Symptom:** Container-Log: `SQLite error: attempt to write a readonly database`,
`unable to open database file`, `permission denied` auf `/data/fridgetrack.db`,
oder Healthcheck rot.

**Ursache:** Der Container läuft als Nicht-Root-User `fridgetrack` (UID/GID 10001)
und muss in `/data` schreiben dürfen (DB, `-wal`, `-shm`, `users/`, `app/`).
Typischer Auslöser: ein per Bind-Mount eingehängtes Host-Verzeichnis mit root- ownership,
oder eine mit Root erstellte `fridgetrack.db`.

**Fix für das mitgelieferte Named Volume:**
```bash
docker compose exec fridgetrack id            # uid=10001(fridgetrack) gid=10001
docker compose exec fridgetrack ls -ld /data /data/fridgetrack.db
docker compose exec --user root fridgetrack chown -R 10001:10001 /data
docker compose restart fridgetrack
```

**Fix für eigenen Bind-Mount** (`- ./data:/data`):
```bash
sudo mkdir -p ./data
sudo chown -R 10001:10001 ./data
docker compose up -d
```

Weiteres:
- Kein `read_only: true` oder `:ro` auf `/data` setzen.
- Keine SQLite-DB auf NFS/SMB mit unpassenden Owner-/Lock-Semantiken ablegen.
- Nach `docker cp` von außen: Owner auf 10001:10001 setzen.
- Im `accounts`-Modus zusätzlich `/data/users/` prüfen (dort liegen die User-DBs).

---

## yt-dlp-Import (Instagram Reel) schlägt fehl

**Symptom:** Reel-Import über Share in der Android-App liefert keine Zutaten /
Fehler im Log `_yt_dlp_instagram_metadata`.

**Ursache & Fix:**
1. **`yt-dlp` ist standardmäßig nicht im Image.** Prüfen:
   ```bash
   docker compose exec fridgetrack sh -c 'command -v yt-dlp || echo "yt-dlp fehlt"'
   ```
   Aktivieren in `docker-compose.yml`:
   ```yaml
   build:
     context: .
     args:
       INSTALL_YT_DLP: "1"
   ```
   Danach `docker compose up -d --build`. Ohne `yt-dlp` wird nur der
   Embed/HTML-Fallback versucht, der bei vielen Reels scheitert.
2. **Netzwerk / Instagram-Login / Rate-Limits:** Der Container braucht ausgehenden
   HTTPS-Zugang zu Instagram. In Logs nach `yt-dlp`-Fehlern suchen:
   `docker compose logs fridgetrack | grep -i 'yt-dlp\|instagram'`.
   Instagram verlangt bei manchen Reels Cookies/Login oder blockiert Datacenter-IPs;
   dann hilft nur manuelles Eintragen des Rezepts (Fallback ist nicht garantiert).
3. **Kein SSRF-Bypass:** Der Server blockiert private/loopback-Ziele und DNS-Rebinding;
   das ist gewollt. Ein Reel-Link muss eine öffentliche `https://www.instagram.com/…-URL` sein.
4. **Container neu bauen nach Image-Änderung:** `docker compose build --no-cache --build-arg INSTALL_YT_DLP=1 && docker compose up -d`.

---

## Weitere nützliche Befehle

```bash
docker compose logs -f fridgetrack                     # Live-Logs
docker compose exec fridgetrack curl -fsS http://127.0.0.1:8790/api/health
docker compose exec fridgetrack env | grep FRIDGETRACK  # aktive Konfiguration
docker compose config                                  # Compose-Datei validieren
docker compose down && docker compose up -d --build     # sauber neu starten
```
