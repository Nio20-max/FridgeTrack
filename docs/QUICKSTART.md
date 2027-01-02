# FridgeTrack – Schnellstart (Selbst-Hosting mit Docker)

FridgeTrack läuft mit **einem Befehl** auf deinem eigenen Rechner, NAS oder Server:
FastAPI-Backend + deutsche installierbare Web-App in einem Container, SQLite-Datenbank in einem benannten Docker-Volume.
Die Web-App nutzt kein Offline-Caching (kein Service Worker); die Android-App hat ein Offline-Outbox.

> **Sicherheitshinweis vorweg:** FridgeTrack ist **ausschließlich selbst gehostet / lokal** — es gibt
> keinen öffentlichen Dienst und kein Benutzerkonto beim Autor. Standardmäßig ist
> `FRIDGETRACK_AUTH_MODE=off` (kein Login). Der Container lauscht intern auf `0.0.0.0:8790`,
> wird aber von `docker-compose.yml` nur auf `127.0.0.1:8790` (nur dieser Rechner) veröffentlicht.
> Öffne Port 8790 **niemals direkt ins Internet**. Für LAN-Nutzung ist `off` im vertrauenswürdigen
> Netz okay; für HTTP-Zugriff über das LAN kann optional `FRIDGETRACK_AUTH_MODE=token` mit HTTPS
> per Caddy gesetzt werden (siehe Schritt 5).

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

Die installierbare Web-App ist komplett auf Deutsch: Vorrat, Einkaufsliste, Rezepte, Ausgaben,
Meal-Plan, Barcode-Scan (manuell oder per Kamera). Für den Handy-Homescreen:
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

Mit Caddy im Docker und gemeinsamem Netzwerk: Lege eine **eigene** Overlay-Datei
`docker-compose.caddy.yml` neben `docker-compose.yml` an (so entsteht kein
doppeltes Top-Level-`volumes:` und `fridgetrack_data` bleibt erhalten):

```yaml
# docker-compose.caddy.yml — ZUSÄTZLICH zu docker-compose.yml
services:
  caddy:
    image: caddy:2-alpine
    # Im gemeinsamen Compose-Netzwerk erreicht Caddy den Container unter
    # seinem Service-Namen (nicht 127.0.0.1, das wäre Caddy selbst).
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
  fridgetrack_data:
  caddy_data:
  caddy_config:
```

In der `Caddyfile` für Caddy **im Docker** muss das Ziel der Service-Name sein
(`127.0.0.1` wäre der Caddy-Container selbst):

```caddyfile
fridgetrack.example.com {
    encode gzip
    reverse_proxy fridgetrack:8790
}
```

Starten mit `docker compose -f docker-compose.yml -f docker-compose.caddy.yml up -d`.
Alternativ kannst du den `caddy`-Service direkt in `docker-compose.yml` ergänzen
und dort **einen einzigen** `volumes:`-Block mit `fridgetrack_data`, `caddy_data`
und `caddy_config` sowie `- ./Caddyfile:/etc/caddy/Caddyfile:ro` verwenden.
Server-URL in der Android-App: `https://fridgetrack.example.com`.

**Für eine reine LAN-Domain ohne Internet/ACME** (z. B. `fridge.home`) kannst du in Caddy
ein eigenes Zertifikat nutzen:

```caddyfile
fridge.home {
    tls /etc/caddy/cert.pem /etc/caddy/key.pem
    reverse_proxy 127.0.0.1:8790
}
```

Für einen lokalen Reverse-Proxy im LAN ohne öffentliche Domain genügt das obige
Beispiel mit eigenem Zertifikat (`fridge.home`); Port 8790 bleibt dabei auf Loopback.

## 5. Optional: Token-Authentifizierung für das LAN

Alle Modi werden über **eine** Variable gesteuert: `FRIDGETRACK_AUTH_MODE`.

| Modus | Für wen | Wirkung |
| --- | --- | --- |
| `off` (Standard) | Einzelner Nutzer auf Loopback / im vertrauenswürdigen LAN / hinter VPN | Kein Login, eine SQLite-DB |
| `token` | Einzelner Nutzer im LAN, der ein gemeinsames Geheimnis nutzen will | Alle `/api/*` (außer Health/Update-Endpunkte) verlangen `Authorization: Bearer <FRIDGETRACK_API_TOKEN>` |

Es gibt **keinen vom Autor betriebenen öffentlichen Hosting-Dienst**; für
Mehrbenutzer-Instanzen im LAN/VPN steht optional der selbst gehostete
`accounts`-Modus zur Verfügung (Standard bleibt `off`, kein Login erforderlich).
FridgeTrack läuft ausschließlich auf deiner eigenen Infrastruktur.

**`token` aktivieren:**

```bash
# Token erzeugen und in .env ablegen (nicht in git committen!)
echo "FRIDGETRACK_API_TOKEN=$(openssl rand -hex 32)" >> .env
```

Und in `docker-compose.yml` bei `environment` auskommentieren/ergänzen:

```yaml
FRIDGETRACK_AUTH_MODE: "token"
FRIDGETRACK_API_TOKEN: "${FRIDGETRACK_API_TOKEN}"
# Bei Zugriff über einen Nicht-Loopback-Host zusätzlich (exakte HTTPS-Origin):
# FRIDGETRACK_AUTH_ORIGIN: "https://fridge.home"
```

`docker compose up -d` und `curl -H "Authorization: Bearer $FRIDGETRACK_API_TOKEN" http://localhost:8790/api/items` testen.

Ein unbekannter Wert für `FRIDGETRACK_AUTH_MODE` lässt den Server absichtlich nicht starten
(„fail closed“) – es gibt kein stummes Zurückfallen auf `off`.

## 6. Backup & Restore

Alle Daten liegen im benannten Volume `fridgetrack_data` (`/data` im Container).

**Empfohlen: konsistentes SQLite-Online-Backup** (auch bei laufendem Container):

Der Container enthält kein `sqlite3`-CLI und läuft als Nicht-Root `fridgetrack` (UID 10001).
Nutze daher die Python-Standardbibliothek `sqlite3.Connection.backup()` direkt im Container:

```bash
mkdir -p backups
for db in $(docker compose exec -T fridgetrack \
  python3 -c 'import glob, os; print("\n".join(sorted([os.environ["FRIDGETRACK_DB_PATH"]] + glob.glob("/data/users/*/fridgetrack.db"))))'); do
  name="$(basename "$(dirname "$db")")-$(basename "$db")"
  docker compose exec -T fridgetrack \
    python3 -c 'import sqlite3, sys; src = sqlite3.connect(sys.argv[1]); dst = sqlite3.connect(sys.argv[2]); src.backup(dst); dst.close(); src.close()' \
    "$db" "/data/backup.db"
  docker cp "fridgetrack:/data/backup.db" "backups/fridgetrack-$(date +%F)-${name}"
  docker compose exec -T fridgetrack rm -f /data/backup.db
done
```

Im Standardmodus (`off`/`token`) wird nur `/data/fridgetrack.db` gesichert. Im
`accounts`-Modus liegt zusätzlich pro Konto eine eigene Datenbank unter
`/data/users/*/fridgetrack.db` — die obige Schleife sichert **alle** diese
Nutzer-DBs mit. Alternativ kann im `accounts`-Modus das komplette Volume
gesichert werden (siehe nächste Methode).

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
