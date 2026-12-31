# Security Policy / Sicherheitsrichtlinie

FridgeTrack ist ausschließlich eine selbst gehostete / lokal betriebene App
(kein vom Autor betriebener öffentlicher Hosting-Dienst; optionaler selbst
gehosteter Konten-Modus für Mehrbenutzer-Instanzen im LAN/VPN, standardmäßig
aus). Sicherheit wird ernst genommen — bitte hilf uns, Probleme
verantwortungsvoll zu melden.

## Supported versions / Unterstützte Versionen

| Version | Supported / Unterstützt |
| --- | --- |
| `2.5.x` (current / aktuell) | ✅ |
| `< 2.5` | ❌ (bitte auf die aktuelle Version aktualisieren) |

Sicherheitsfixes erscheinen auf `main` und im jeweiligen Patch-Release.
Bitte aktualisiere zuerst auf die neueste Version, bevor du ein Problem meldest.

## Responsible disclosure / Vertrauliche Meldung

**Bitte KEIN öffentliches GitHub-Issue für Sicherheitslücken öffnen** und keine
PoC-Daten, Tokens oder persönlichen Daten in Issues, PRs oder Commit-Messages posten.

**Do NOT open a public GitHub issue for security vulnerabilities**, and do not
post PoC data, tokens or personal data in issues, PRs or commit messages.

### Kontakt / Contact

- **Primär / Primary:** GitHub **Private Vulnerability Reporting** (Security-Tab
  des Repositories `Nio20-max/FridgeTrack` → *Report a vulnerability*).
- **Falls nicht verfügbar / If unavailable:** direkte Nachricht an den
  Repository-Inhaber **[@Nio20-max](https://github.com/Nio20-max)** via
  GitHub Private Message (nicht in einem öffentlichen Issue/Comment).

Bitte auf Deutsch oder Englisch schreiben.

### Was in die Meldung gehört / What to include

- Betroffene Komponente und Version/Commit (`backend/`, `web/`,
  `android/`, Deployment/Reverse-Proxy)
- Auslöser und Auswirkung (z. B. Auth-Bypass, Tenant-Isolation, SSRF, XSS,
  Secret-Leak), idealerweise minimale Reproduktionsschritte
- Konfiguration des Betriebs (`FRIDGETRACK_AUTH_MODE`: `off` / `token` / `accounts`)
- Keine echten Nutzerdaten, Passwörter, Bearer-Tokens oder Session-Tokens

### Ablauf / Process

1. Eingangsbestätigung nach Möglichkeit innerhalb von **72 Stunden**.
2. Analyse, gemeinsame Abstimmung eines Fix-Fensters und Veröffentlichung als
   koordinierter Patch + Security-Advisory / CHANGELOG-Eintrag.
3. Bitte gib uns angemessene Zeit zur Behebung, bevor Details öffentlich gemacht
   werden. Bitte keine aktive Ausnutzung über die minimale Reproduktion hinaus
   durchführen — insbesondere keine Brute-Force-, DoS- oder Massenabfragen
   gegen fremde Konten oder fremde selbst gehostete Instanzen.

## Bekannte Härtungsgrenzen / Known hardening boundaries

- `FRIDGETRACK_AUTH_MODE=off` ist **bewusst ohne Login** und nur für private,
  nicht öffentlich erreichbare Netze gedacht (z. B. WireGuard / LAN). Ein
  öffentlich erreichbarer Port in diesem Modus ist keine Schwachstelle im Code,
  sondern ein Konfigurationsfehler. Wer eine über das Netz erreichbare
  selbst gehostete Instanz mit Login betreibt, verwendet entweder
  `FRIDGETRACK_AUTH_MODE=token` (ein gemeinsames API-Token) oder das opt-in
  `FRIDGETRACK_AUTH_MODE=accounts` mit exakter HTTPS-Origin
  (`FRIDGETRACK_AUTH_ORIGIN`). Es gibt keinen vom Autor betriebenen öffentlichen Hosting-Dienst; der
   `accounts`-Modus ist für selbst gehostete Mehrbenutzer-Instanzen im LAN/VPN
   gedacht.
- Im `accounts`-Modus ist Auth Bearer-only (keine Cookies → kein Cookie-CSRF);
  `POST /api/auth/register` und `/api/auth/login` erzwingen die exakte Origin
  bei Browser-Requests; Passwörter werden mit scrypt (`N=2**16, r=8, p=1`)
  gehasht, Session-Tokens nur als SHA-256-Hash gespeichert (24 h TTL).
- Outbound HTTP (Rezept-Import, Barcode-Lookup, App-Update) ist auf HTTPS,
  gepinnte IP-Adressen und blockierte private/loopback/link-local/metadata-Ziele
  beschränkt; ungültige Auth-Konfiguration bricht den Start ab (fail closed).
- Rate-Limits für Login/Registrierung sind konfiguriert; Meldungen zu Missbrauch
  bitte ebenfalls vertraulich an oben genannte Konten.

## Secrets / Geheimnisse

API-Tokens, Signatur-Keystores und Datenbank-Backups gehören nie ins Repository.
Falls ein Secret versehentlich veröffentlicht wurde: sofort oben melden, damit
es rotiert und (falls öffentlich erreichbar) widerrufen werden kann.
