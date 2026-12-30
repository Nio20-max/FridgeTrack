# FridgeTrack – Schnellstart (Selbst-Hosting mit Docker)

FridgeTrack läuft mit **einem Befehl** auf deinem eigenen Rechner, NAS oder Server:
FastAPI-Backend + deutsche Web-PWA in einem Container, SQLite-Datenbank in einem benannten Docker-Volume.

> **Sicherheitshinweis vorweg:** Standardmäßig ist `FRIDGETRACK_AUTH_MODE=off` (kein Login).
> Der Container lauscht intern auf `0.0.0.0:8790`, wird aber von `docker-compose.yml`
> nur auf `127.0.0.1:8790` (nur dieser Rechner) veröffentlicht. Öffne Port 8790
> **niemals direkt ins Internet**, solange die Authentifizierung aus ist. Für LAN-Nutzung
> ist `off` okay; für öffentliche Erreichbarkeit zwingend HTTPS + Auth (siehe Schritt 5).

## Voraussetzungen

- Docker mit Compose-Plugin (`docker compose version`) bzw. Docker Desktop
- ca. 200 MB freier Speicher, Port 8790 frei
- Für die Android-App: ein Smartphone im selben LAN (oder HTTPS-Reverse-Proxy)

## 1. Repository holen & starten

```bash
git clone https://github.com/Nio20-max/FridgeTrack.git
cd FridgeTrack
docker compose up -d
```

Beim ersten Start baut Docker das Image automatisch (`docker compose up -d` baut,
falls noch kein Image existiert; nach Änderungen explizit `docker compose up -d --build`).

Prüfen, ob alles läuft:

```bash
docker compose ps
curl http://localhost:8790/api/health
# {"status":"ok","version":"1.0.0"}
```

Logs ansehen: `docker compose logs -f fridgetrack`.
Stoppen: `docker compose down` (Daten bleiben im Volume `fridgetrack_data` erhalten).

## 2. Web-App öffnen

Browser: **http://localhost:8790**

Die Web-PWA ist komplett auf Deutsch: Vorrat, Einkaufsliste, Rezepte, Ausgaben,
Meal-Plan, Barcode-Scan (manuell oder per Kamera).Für den Handy-Homescreen:
URL im Browser öffnen → „Zum Startbildschirm hinzufügen“.

## 3. Android-App installieren & verbinden

**APK bekommen:**

- Aktuelles Release-Asset auf GitHub: <https://github.com/Nio20-max/FridgeTrack/releases>
  (dort liegt die signierte/gebaute APK; In-App-Updates nutzen ebenfalls GitHub Releases)
- Oder selbst bauen (JDK 21 + Android SDK API 35 erforderlich):
  ```bash
  cd android && ./gradlew assembleDebug
  # APK: android/app/build/outputs/apk/debug/app-debug.apk
  ```
  Und die APK aufs Handy übertragen/installieren (Android fragt ggf. nach „Installation aus unbekannten Quellen“).

**Server-URL in der App einstellen:**

1. App öffnen → **Einstellungen (Zahnrad)** → Feld **Server-URL**.
2. Je nachdem, wo die App läuft:
   - App auf dem **selben Rechner** (z. B. Emulator): `http://localhost:8790`
   - App auf einem **anderen Gerät im LAN** (Handy): `http://<LAN-IP-des-Hosts>:8790`,
     z. B. `http://192.168.1.10:8790`. `localhost` zeigt auf das Handy selbst → „Offline“!
3. Damit der Host aus dem LAN erreichbar ist, in `docker-compose.yml` den Port-Bind anpassen:
   ```yaml
   ports:
     - "192.168.1.10:8790:8790"   # LAN-IP des Docker-Hosts
     # oder für alle Interfaces des vertrauenswürdigen LANs:
     # - "0.0.0.0:8790:8790"
   ```
   Danach `docker compose up -d` (Compose übernimmt die neue Port-Zuordnung).

**Wichtig zu LAN-HTTP:** Die Android-App hat in den Server-Einstellungen den Opt-in-Schalter
**„LAN-Klartext erlauben“** (Standard: aus). Für `localhost` / `127.0.0.1` ist Klartext-HTTP
immer erlaubt; für eine LAN-IP oder einen `*.local`-mDNS-Namen ist Klartext-HTTP nur nach
Aktivierung dieses Schalters erlaubt, und zwar ausschließlich für RFC1918-Adressen
(`10/8`, `172.16/12`, `192.168/16`) und `*.local`. Öffentliche Hosts, ein absoluter
`login_endpoint` und APK-Downloads bleiben immer HTTPS-pflichtig. Ohne Opt-in oder bei
einem nicht erlaubten Host bleibt die App „Offline“. Aus Sicherheitsgründen (Klartext-Passwörter
und Token im WLAN, Kamera-Scan im Browser) wird trotzdem ein HTTPS-Reverse-Proxy empfohlen
(nächster Schritt).

## 4. HTTPS mit Caddy (empfohlen für Handy & LAN/Domain)

Caddy terminiert TLS automatisch (Let’s Encrypt für eine öffentliche Domain oder
internes CA/Zertifikat im LAN) und leitet an den loopback-gebundenen FridgeTrack-Container weiter.
Der Port 8790 bleibt dabei **nur auf 127.0.0.1** – kein direkter Zugriff von außen.

Beispiel `Caddyfile` (Domain auf deinen Host zeigen lassen, Port 80/443 freihalten):

```caddyfile
fridgetrack.example.com {
    encode gzip
    reverse_proxy 127.0.0.1:8790
}
```

Mit Caddy im Docker und gemeinsamem Netzwerk (beispielhaftes Compose-Fragment):

```yaml
services:
  caddy:
    image: caddy:2-alpine
    restart: unless-stopped
    ports:
      - "80:80"
      - "443:443"
    volumes:
      - ./Caddyfile:/etc/caddy/Caddyfile:ro
      - caddy_data:/data
      - caddy_config:/config
    depends_on:
      - fridgetrack

volumes:
  caddy_data:
  caddy_config:
```

Files in `docker-compose.yml` ergänzen, `docker compose up -d` ausführen.
Server-URL in der Android-App: `https://fridgetrack.example.com`.

**Für eine reine LAN-Domain ohne Internet/ACME** (z. B. `fridge.home`) kannst du in Caddy
ein eigenes Zertifikat nutzen:

```caddyfile
fridge.home {
    tls /etc/caddy/cert.pem /etc/caddy/key.pem
    reverse_proxy 127.0.0.1:8790
}
```

Oder DuckDNS + Let’s Encrypt: Domain auf die öffentliche IP des Hosts zeigen lassen,
Port 80/443 weiterleiten und die `Caddyfile` mit der DuckDNS-Domain verwenden.
Details zu Fehlern dabei: [TROUBLESHOOTING.md](TROUBLESHOOTING.md#acme--duckdns).

## 5. Authentifizierung einschalten

Alle Modi werden über **eine** Variable gesteuert: `FRIDGETRACK_AUTH_MODE`.

| Modus | Für wen | Wirkung |
| --- | --- | --- |
| `off` (Standard) | Einzelner Nutzer im vertrauenswürdigen LAN / hinter VPN | Kein Login, eine SQLite-DB |
| `token` | Einzelner Nutzer, der ein gemeinsames Geheimnis nutzen will | Alle `/api/*` (außer Health/Update-Endpunkte) verlangen `Authorization: Bearer <FRIDGETRACK_API_TOKEN>` |
| `accounts` | Mehrere Nutzer / öffentlich erreichbar | Eigene Konten + getrennte SQLite-DB pro Konto; **exakte HTTPS-Origin Pflicht** |

**`token` aktivieren:**

```bash
# Token erzeugen und in .env ablegen (nicht in git committen!)
echo "FRIDGETRACK_API_TOKEN=$(openssl rand -hex 32)" >> .env
```

Und in `docker-compose.yml` bei `environment` auskommentieren/ergänzen:

```yaml
FRIDGETRACK_AUTH_MODE: "token"
FRIDGETRACK_API_TOKEN: "${FRIDGETRACK_API_TOKEN}"
# Bei Zugriff über einen Nicht-Loopback-Host zusätzlich:
# FRIDGETRACK_AUTH_ORIGIN: "https://fridgetrack.example.com"
```

`docker compose up -d` und `curl -H "Authorization: Bearer $FRIDGETRACK_API_TOKEN" http://localhost:8790/api/items` testen.

**`accounts` aktivieren (nur über HTTPS!):**

```yaml
FRIDGETRACK_AUTH_MODE: "accounts"
FRIDGETRACK_AUTH_ORIGIN: "https://fridgetrack.example.com"
FRIDGETRACK_REGISTRATION_ENABLED: "1"   # 0 = keine neuen Registrierungen
```

`FRIDGETRACK_AUTH_ORIGIN` **muss** eine exakte `https://host[:port]`-Origin sein
(kein `*`, kein Pfad). Bei fehlender/ungültiger Origin weigert sich der Server zu starten
bzw. lehnt Browser-Schreibzugriffe mit `403 Origin not allowed` ab.
Im `accounts`-Modus legt die Web-App ein Login/Registrierung an; jeder Account bekommt
eine eigene Datenbank unter `/data/users/<user_id>/fridgetrack.db`.

Ein unbekannter Wert für `FRIDGETRACK_AUTH_MODE` lässt den Server absichtlich nicht starten
(„fail closed“) – es gibt kein stummes Zurückfallen auf `off`.

## 6. Backup & Restore

Alle Daten liegen im benannten Volume `fridgetrack_data` (`/data` im Container).

**Empfohlen: konsistentes SQLite-Online-Backup** (auch bei laufendem Container):

```bash
mkdir -p backups
docker compose exec -T fridgetrack \
  sh -c 'command -v sqlite3 >/dev/null || (apt-get update && apt-get install -y --no-install-recommends sqlite3); \
         sqlite3 "$FRIDGETRACK_DB_PATH" ".backup /data/backup.db"'
docker cp fridgetrack:/data/backup.db backups/fridgetrack-$(date +%F).db
docker compose exec -T fridgetrack rm -f /data/backup.db
```

> Im `accounts`-Modus enthält `/data/fridgetrack.db` **nur** Benutzer und Sessions.
> Zusätzlich müssen alle Datenbanken unter `/data/users/*/fridgetrack.db` gesichert werden!

**Alternative: komplettes Volume sichern** (Container kurz stoppen für konsistenten Stand):

```bash
docker compose stop fridgetrack
docker run --rm -v fridgetrack_data:/data -v "$PWD/backups":/backup \
  alpine tar czf /backup/fridgetrack-volume-$(date +%F).tar.gz -C /data .
docker compose start fridgetrack
```

**Restore:**

```bash
docker compose stop fridgetrack
docker run --rm -v fridgetrack_data:/data -v "$PWD/backups":/backup \
  alpine sh -c 'rm -rf /data/* && tar xzf /backup/fridgetrack-volume-YYYY-MM-DD.tar.gz -C /data'
docker compose start fridgetrack
```

Danach `curl http://localhost:8790/api/health` prüfen.

## 7. Aktualisieren

```bash
cd FridgeTrack
git pull
docker compose up -d --build
docker compose ps
```

Daten bleiben im Volume `fridgetrack_data`. Vor größeren Upgrades ein Backup machen (Schritt 6).
Optional kann Instagram-Reel-Import mit `docker compose build --build-arg INSTALL_YT_DLP=1`
und anschließend `docker compose up -d --build` aktiviert werden.

## 8. Optional: yt-dlp für Instagram-Reel-Import

Standardmäßig ist `yt-dlp` **nicht** im Image. Um Reels per Share aus der Android-App
zu importieren:

```yaml
build:
  context: .
  args:
    INSTALL_YT_DLP: "1"
```

Dann `docker compose up -d --build`. Ohne `yt-dlp` greift der serverseitige
Embed/HTML-Fallback; funktioniert dieser nicht, schlägt der Import fehl.

## Nächste Schritte

- Probleme? Siehe [TROUBLESHOOTING.md](TROUBLESHOOTING.md)
- Alle Env-Variablen & Architektur: [README.md](../README.md)
- Gehosteter Betrieb mit Accounts: [HOSTED-TIER.md](HOSTED-TIER.md)
