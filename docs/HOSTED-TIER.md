# FridgeTrack Hosted Tier — Design & Blockers (2026-12-30)

Status (2026-12-30): **LIVE — two-instance topology deployed on `vps_big`.**
The public accounts instance at **`https://fridgetrack.duckdns.org`** (PR #403/#404)
is deployed with `FRIDGETRACK_AUTH_MODE=accounts`, a Let's Encrypt TLS
certificate, and a **separate DB**; nginx serves the legal pages at
`/datenschutz.html` and `/impressum.html` (currently **drafts pending nio's
operator facts** — see [docs/PRIVACY.md](PRIVACY.md)). The existing private
single-user instance remains **WG-only** at
`https://fridge.agents.nikolai-linschmann.de` with
`FRIDGETRACK_AUTH_MODE=off` and nio's real data, untouched. GitHub Pages
(`https://nio20-max.github.io/FridgeTrack/`) is **optional**, not the primary
domain; `pages.yml` exists but Pages has not been enabled. Section 8 lists
decisions and section 10 lists the remaining audit/ops items.

**Deployed topology (two separate instances on `vps_big`):** the existing
single-user DB containing real data stays **WG-only** at
`https://fridge.agents.nikolai-linschmann.de` with
`FRIDGETRACK_AUTH_MODE=off`; a **brand-new, separate DB** serves the public
hosted tier at `https://fridgetrack.duckdns.org` with
`FRIDGETRACK_AUTH_MODE=accounts`. Never switch the existing single-user DB to
`accounts` and never expose it publicly.

Original design constraint (superseded as the primary domain by nio's
2026-12-30 decision to use `fridgetrack.duckdns.org` as the standard public
domain pointing at `vps_big`):

> The public hosted UI must use a **free `github.io` subdomain**
> (`https://nio20-max.github.io/FridgeTrack/` via GitHub Pages), **not** a
> `nikolai-linschmann.de` subdomain. The backend/API may still run on `vps_big`
> (WireGuard host), with the static website UI published on GitHub Pages.

Self-hosted FridgeTrack is unchanged: FastAPI serves `web/` directly at `/`,
no login, `FRIDGETRACK_AUTH_MODE=off` (the default). The deployed `vps_big`
service (`fridgetrack.service`, `127.0.0.1:8790`, `/var/lib/fridgetrack/fridgetrack.db`)
continues to run in this single-user `off` mode behind the WG-only vhost
`https://fridge.agents.nikolai-linschmann.de`; the public accounts instance
runs on its own port with its own data directory behind
`https://fridgetrack.duckdns.org`.

---

## 1. What is actually free on GitHub Pages

Verified against the live GitHub API on 2026-12-30 using the repo token
(secrets never printed):

| Command | Result |
| --- | --- |
| `gh api repos/Nio20-max/FridgeTrack --jq '{name,private,visibility,default_branch,html_url,has_pages,homepage}'` | `{"default_branch":"main","has_pages":false,"homepage":null,"html_url":"https://github.com/Nio20-max/FridgeTrack","name":"FridgeTrack","private":false,"visibility":"public"}` |
| `gh api repos/Nio20-max/FridgeTrack/pages ...` | `404 Not Found` (Pages not yet enabled) |
| `gh api user --jq '{login,type}'` | `{"login":"Nio20-max","type":"User"}` |

`Nio20-max/FridgeTrack` is already a **public** repo on a **User** account, so
GitHub Pages is available at zero cost. Enabling it does not require a domain
or any payment.

### Project site vs. user site

From GitHub's official docs
(`https://docs.github.com/en/pages/getting-started-with-github-pages/what-is-github-pages`):

| | User / organization site | Project site (ours) |
| --- | --- | --- |
| Source | Repo named `<owner>.github.io` | Any folder in any repo |
| Default URL | `https://nio20-max.github.io/` | `https://nio20-max.github.io/FridgeTrack/` |
| Count limit | Max **one** per account | Max **one** per repository |

**We use the project site** `https://nio20-max.github.io/FridgeTrack/`. No
`<owner>.github.io` repository is needed, and we do not consume the single
user-site slot. Note the `/FridgeTrack` path prefix: `web/app.js` currently uses
`const API_BASE = '/api';` and `web/index.html` loads `styles.css`,
`manifest.json`, and Google Fonts via root/relative paths. On a project site,
relative asset URLs (`./styles.css`) or a `<base href="/FridgeTrack/">` are
required; `/api` is an absolute path and would hit
`https://nio20-max.github.io/api` (a 404), so `API_BASE` must become an
absolute configured HTTPS API URL in hosted mode.

### Exact constraints (official GitHub Pages limits)

From `https://docs.github.com/en/pages/getting-started-with-github-pages/github-pages-limits`
and `.../securing-your-github-pages-site-with-https`:

- **Static only.** HTML/CSS/JS straight from a repo, optionally through a build
  process. No server-side code, no FastAPI, no SQLite, no background jobs.
- **Free HTTPS** with automatic TLS on `*.github.io` (sites created after
  2016-06-15 are HTTPS by default; "Enforce HTTPS" can be toggled in Settings →
  Pages). GitHub provisions a Let's Encrypt certificate for custom domains too.
- **Soft bandwidth limit: 100 GB/month.**
- **Published site size ≤ 1 GB**; source repo recommended ≤ 1 GB.
- **Deployment timeout: 10 minutes.**
- **Soft limit: 10 builds/hour** (does not apply when publishing via a custom
  GitHub Actions workflow; our `.github/workflows/pages.yml` uses the official
  `actions/deploy-pages`, which counts as a custom workflow).
- **Additional rate limits may apply** (HTTP 429 on abuse).
- **Domain name length:** full domain must be < 64 characters for a TLS cert
  (`nio20-max.github.io/FridgeTrack` is fine).
- **Usage policy (important):** GitHub Pages is *not allowed* as free hosting
  for an online business, e-commerce site, or "any other website that is
  primarily directed at either facilitating commercial transactions or providing
  commercial software as a service (SaaS)". It also explicitly says Pages
  "shouldn't be used for sensitive transactions like sending passwords or
  credit card numbers", and Pages sites are **publicly available even if the
  repo is private**. A non-commercial, free, personal/hobby hosted tier for
  friends is plausible; a paid or commercial SaaS on Pages is not permitted.
- **Visitor IPs are logged** by GitHub for security.
- `.github/workflows/pages.yml` (created with this doc) publishes `website/`
  (the standalone landing page with the hosted sign-up/login form) on push to
  `main` with minimal permissions: `contents: read`, `pages: write`,
  `id-token: write`, using `actions/configure-pages@v5`,
  `actions/upload-pages-artifact@v3`, `actions/deploy-pages@v4`. Pages must be
  set to source "GitHub Actions" in repo Settings → Pages (can be done via
  `POST /repos/Nio20-max/FridgeTrack/pages` with `build_type: "workflow"`).

**Known deployment gap in `website/` (found 2026-12-30):** `website/index.html`
references `../docs/screenshots/*.png`, `../LICENSE`,
`../THIRD_PARTY_NOTICES.md`, and `../README.md`. Those work in the local
preview (`python3 -m http.server` from the repo root) but **break** when only
`website/` is uploaded as the Pages artifact, because the published site root
becomes `website/`. Fix before enabling Pages: either copy the referenced
assets into `website/` (e.g. `website/screenshots/`, `website/LICENSE`) and
rewrite links to relative paths inside `website/`, or change the workflow to
publish a staging directory that contains `website/` at root plus the needed
`docs/screenshots/`, `LICENSE`, `THIRD_PARTY_NOTICES.md`, `README.md` siblings
(note the documented `PATH` prefix of a project site: with
`https://nio20-max.github.io/FridgeTrack/`, `../LICENSE` resolves to
`https://nio20-max.github.io/LICENSE`, which does not exist unless the user
site repo has it). Also: `website/app.js` defaults `DEFAULT_HOSTED_API_BASE` to
`'/api/auth'`, which on the project site resolves to
`https://nio20-max.github.io/api/auth` (404) — hosted mode must set
`window.FRIDGETRACK_HOSTED_API_BASE` to the absolute HTTPS API URL.

---

## 2. Architecture (target state, 2026-12-30)

Primary public domain is `fridgetrack.duckdns.org` (A → `185.182.8.53`,
`vps_big`), owned by nio and intended to remain the stable domain across updates
(including APK server URL). GitHub Pages is an optional static UI/landing host,
not the primary domain, and is not enabled yet.

```text
  Browser (any internet user, HTTPS)
        │
        │ 1. GET https://fridgetrack.duckdns.org/   (primary, same-origin)
        │    OR (optional, not primary):
        │       GET https://nio20-max.github.io/FridgeTrack/  (Pages, static only)
        ▼
  ┌─────────────────────────────────────────────────────────┐
  │ GitHub Pages (OPTIONAL — disabled as of 2026-12-30)     │
  │ website/index.html + app.js + styles.css (landing/auth) │
  │ No server code, no DB, no secrets                       │
  └──────────────────────────┬──────────────────────────────┘
                             │ 2. fetch('https://fridgetrack.duckdns.org/api/...')
                             │    Origin: https://nio20-max.github.io (if Pages used)
                             │    Credentials: Bearer token (no cookie)
                             ▼
  ┌─────────────────────────────────────────────────────────┐
  │ PUBLIC EDGE on vps_big (185.182.8.53) — DRAFTED,        │
  │ INTENTIONALLY NOT DEPLOYED (security hold)              │
  │ fridgetrack.duckdns.org: nginx + forceSSL + enableACME  │
  │ NO WG-only ACL, NO Authelia auth_request on API paths   │
  │ Strict CORS / FRIDGETRACK_AUTH_ORIGIN (exact HTTPS      │
  │   origin, never *), OPTIONS preflight, rate limit,      │
  │   request size limit, security headers                  │
  │ Auth is Bearer-only (no session cookie is issued);      │
  │   hosted UI MUST use Authorization: Bearer <token>     │
  └──────────────────────────┬──────────────────────────────┘
                             │ 3. reverse proxy (loopback)
                             │    Hosted: 127.0.0.1:8791
                             │    Private WG-only vhost:
                             │    https://fridge.agents.nikolai-linschmann.de
                             │    (WG-only, 403 from internet)
                             ▼
  ┌─────────────────────────────────────────────────────────┐
  │ TWO separate FastAPI instances / TWO separate DBs       │
  │ (a) PRIVATE (existing, WG-only, 127.0.0.1:8790):        │
  │     FRIDGETRACK_AUTH_MODE=off                           │
  │     FRIDGETRACK_DATA_DIR=/var/lib/fridgetrack           │
  │     FRIDGETRACK_DB_PATH=/var/lib/fridgetrack/fridgetrack.db │
  │ (b) HOSTED (new, public, 127.0.0.1:8791):               │
  │     FRIDGETRACK_AUTH_MODE=accounts                      │
  │     FRIDGETRACK_DATA_DIR=/var/lib/fridgetrack-hosted    │
  │     FRIDGETRACK_DB_PATH=/var/lib/fridgetrack-hosted/fridgetrack.db │
  │  - users / sessions tables (central auth DB)            │
  │  - per-user SQLite file:                                │
  │      <data_dir>/users/<user_id>/fridgetrack.db          │
  │  - ContextVar _active_db_path isolates every request    │
  │  - DELETE /api/auth/me erases user DB + sessions + row  │
  └─────────────────────────────────────────────────────────┘
```

### Deployment config (copy-paste)

`FRIDGETRACK_AUTH_MODE` is the single switch for enabling/disabling accounts and
authentication (`off` | `token` | `accounts`). See
[README.md](../README.md#authentication--deployment-modes) for the full
self-hosted reference with all three modes.

```bash
# (a) Private WG-only instance — existing real data, NO login, unchanged DB
FRIDGETRACK_AUTH_MODE=off \
FRIDGETRACK_DATA_DIR=/var/lib/fridgetrack \
FRIDGETRACK_DB_PATH=/var/lib/fridgetrack/fridgetrack.db \
FRIDGETRACK_PORT=8790 \
uvicorn app:app --host 127.0.0.1 --port 8790

# (b) Public hosted-tier instance — brand-new separate DB, multi-user accounts
FRIDGETRACK_AUTH_MODE=accounts \
FRIDGETRACK_DATA_DIR=/var/lib/fridgetrack-hosted \
FRIDGETRACK_DB_PATH=/var/lib/fridgetrack-hosted/fridgetrack.db \
FRIDGETRACK_AUTH_ORIGIN=https://fridgetrack.duckdns.org \
FRIDGETRACK_REGISTRATION_ENABLED=1 \
FRIDGETRACK_PORT=8791 \
uvicorn app:app --host 127.0.0.1 --port 8791
```

- `FRIDGETRACK_DATA_DIR` is the base for the central DB, `app/`, and the
  `users/` tree; `FRIDGETRACK_DB_PATH` pins the central SQLite file so two
  instances never collide even on the same host. `FRIDGETRACK_AUTH_ORIGIN`
  must be an exact `https://host[:port]` origin (never `*`) in `accounts` mode.
- `FRIDGETRACK_REGISTRATION_ENABLED=0` disables new sign-ups
  (`POST /api/auth/register` → 403, `/api/auth/config` reports
  `registration_enabled: false`) for an invite-only or closed hosted instance,
  while existing users can still log in.
- **Backups:** in `accounts` mode each user's application data lives in
  `<data_dir>/users/<user_id>/fridgetrack.db` (with `-wal`/`-shm` sidecars
  while in use). Backups **must include the entire `users/` directory** plus
  the central `fridgetrack.db` users/sessions registry. In `off`/`token` mode
  there is no `users/` tree; only the single DB needs backing up.
- **Account deletion (privacy/store policy):** `DELETE /api/auth/me` with a
  valid Bearer token deletes every session for that user, removes
  `<data_dir>/users/<user_id>/fridgetrack.db` (and `-wal`/`-shm` if present),
  and removes the users row; other accounts are untouched and old tokens
  immediately return 401.
- **Public update endpoints:** `/api/app/latest` and `/api/app/latest.apk`
  remain reachable without a token in `accounts` mode so Android clients can
  self-update. They serve only static metadata/APK from `FRIDGETRACK_APP_DIR`
  and never touch any user's DB.

The backend work in the current working tree already anticipates this:
`backend/config.py` defines `FRIDGETRACK_AUTH_MODE` (`off` / `token` /
`accounts`), `FRIDGETRACK_API_TOKEN`, `FRIDGETRACK_AUTH_ORIGIN` (single allowed
browser origin, "no wildcard CORS"), `FRIDGETRACK_REGISTRATION_ENABLED`, and
`FRIDGETRACK_SESSION_TTL_SECONDS`; `backend/db.py` defines
`set_active_db_path`/`resolve_db_path` and `user_db_path(data_dir, user_id)` so
all ~40 existing SQL handlers work unchanged against a per-user SQLite file.
`/api/app/latest` now reads GitHub Releases, which works for both hosted and
self-hosted clients.

**Self-hosted:** unchanged — FastAPI serves `web/` at `/`, `API_BASE = '/api'`,
same-origin, no login, one SQLite DB, no CORS needed.

---

## 3. The critical browser constraint (cross-origin API)

A page at `https://nio20-max.github.io/FridgeTrack/` calling an API on `vps_big`
is a **cross-origin** request. Browsers enforce:

1. **HTTPS is mandatory** on the API endpoint. Mixed content
   (`https://` page → `http://` API) is blocked. GitHub Pages provides HTTPS
   for the UI; the API host must have its own valid public TLS certificate.
2. **CORS** must be returned by the API:
   `Access-Control-Allow-Origin: https://nio20-max.github.io` (or with a custom
   domain, that exact origin), `Access-Control-Allow-Credentials` only if
   cookies are used, `Access-Control-Allow-Methods: GET, POST, PUT, DELETE,
   OPTIONS`, `Access-Control-Allow-Headers: Content-Type, Authorization`, and a
   handled `OPTIONS` preflight. **Never `*`** — the credentialed Bearer token /
   cookie model plus `*` is invalid or unsafe. `FRIDGETRACK_AUTH_ORIGIN`
   supports a single exact origin; multi-origin (Pages origin + custom domains)
   requires an explicit allowlist check, not a wildcard.
3. **Preflight + origin validation** must be paired with CSRF defense.

### What would be needed on vps_big (concrete)

Today's public edge (`/root/work/infra/nixos-vps-big/services/combined-plan.nix`,
KB #793) is:

- `*.agents.nikolai-linschmann.de` → `A 185.182.8.53` (public DNS), with
  `forceSSL = true; enableACME = true;` (ACME HTTP-01 cert), but the vhost is
  **WG-only**: `allow 10.50.0.0/24; allow 127.0.0.1; deny all;` plus a
  `$peer_acl_denied` guard. An internet browser gets HTTP 403, not a login or
  an API response.
- Other public vhosts additionally sit behind Authelia `auth_request` — which
  is a homelab SSO gate, **not** suitable for public end-user sign-up/login
  (no public account creation, and an extra login page that conflicts with the
  app's own auth flow).

Therefore a hosted API requires **all** of:

| Item | Detail |
| --- | --- |
| Public DNS record | A/AAAA for a dedicated API hostname (e.g. `fridgetrack-api.<something>`) → `185.182.8.53`. Per nio's constraint this must NOT be a `nikolai-linschmann.de` subdomain if the constraint covers the whole hosted tier. A **free** public DNS option is needed (see below). |
| Public nginx vhost | `forceSSL = true; enableACME = true;` for that hostname; **no** `allow 10.50.0.0/24; deny all;`, **no** Authelia `auth_request` on `/api/*`, but still the `$peer_acl_denied` guard if appropriate. ACME HTTP-01 requires port 80 reachable from the internet on that vhost (already how other vps_big vhosts get certs). |
| CORS | Exact allowlist of the Pages origin (and per-user custom domain origins if enabled); explicit `OPTIONS` handling; `Vary: Origin`; no `*`; reject unlisted origins with 403. |
| Auth transport | Recommended: **Bearer token** in `Authorization` header, stored by the web app in `localStorage`/`sessionStorage`; `Access-Control-Allow-Headers: Authorization, Content-Type`; no cookie → no CSRF via cookies, no `SameSite=None; Secure` complexity. Alternative: session cookie with `SameSite=None; Secure; HttpOnly`, `Access-Control-Allow-Credentials: true`, exact origin, plus double-submit CSRF token — more fragile across `github.io` (some browsers' third-party cookie blocking affects `SameSite=None` on cross-site subdomains). |
| Rate limits & quotas | Per-IP and per-account limits on `/api/auth/*` (registration, login, password reset), on expensive endpoints (`/api/recipes/import`, `/api/recipes/parse-text`, `/api/receipts/parse`, `/api/lookup/{barcode}`), and global concurrency caps. |
| SSRF controls | Recipe URL import (`/api/recipes/import`, `import-async`, `parse-text`) and barcode lookup fetch arbitrary URLs. Must block RFC1918/loopback/link-local/metadata IPs, enforce DNS-rebinding-safe resolution, redirect limits, timeouts, max response sizes, and an allowlist of schemes (`https` only). `yt-dlp` / Instagram Reel import is especially high-risk in a public multitenant service. |
| Backups & isolation | `users/` tree (one SQLite file per account) plus central users/sessions DB included in `services/backup.nix` coverage; per-user DB path derived from authenticated `user_id` only (never from client input); `sqlite` WAL and busy timeouts. |
| Resource limits | Disk quota per user, max upload sizes (receipt photos), max recipe import jobs per user, background job queue bounds (currently in-memory async tasks die on restart). |

### Is a free hosted API on vps_big realistic without nio exposing a public host?

**No — not as a zero-change/free add-on.** Both hard browser requirements fail
today: `*.agents` vhosts are WG-only (403 from the internet) and there is no
public, non-`nikolai-linschmann.de` API hostname pointing at `vps_big`. GitHub
Pages can only serve static files; it cannot proxy to vps_big, and GitHub does
not offer a free reverse-proxy/API tunnel for arbitrary origins.

To make it work, nio must explicitly approve **public exposure of an API
endpoint on vps_big** (port 80 for ACME HTTP-01 + 443), plus a **public DNS name
outside `nikolai-linschmann.de`** (e.g. a free DuckDNS/No-IP-style dynamic DNS
name, or a new domain nio owns — note Let's Encrypt rate limits and that some
free dynamic-DNS domains are on the Public Suffix List, which changes cert
eligibility). Alternatively, run the API on a different free hosting tier
(e.g. Cloudflare Workers + D1 / Fly.io / Render free tier), which moves the
backend off vps_big entirely and needs its own DB/backup design.

Without one of those, the honest options are:
- **Pages-only demo:** static UI with a pre-seeded read-only fixture or a
  "connect to your own self-hosted server URL" setting (no hosted backend at
  all). Note: the current Android app already has a settings field for server
  URL; the web PWA would need a similar setting.
- **Invite-only WG/VPN:** users join the WireGuard overlay to reach the API;
  then the UI need not be on GitHub Pages at all and the browser constraint
  still applies for cross-origin, but the public surface is minimized.

---

## 4. Custom domain per user on a GitHub Pages site

GitHub Pages supports custom domains on a **project site**, but this is a
**manual, user-controlled delegation** — not something nio can provision for
arbitrary user domains, because nio has no DNS API credentials for a user's
registrar and cannot verify ownership of their domain.

Exact steps (from GitHub docs `managing-a-custom-domain-for-your-github-pages-site`
and `verifying-your-custom-domain-for-github-pages`):

**Subdomain** (e.g. `fridge.example.com`):
1. User verifies domain ownership in their own GitHub account first
   (Settings → Verified domains → Add domain → add the GitHub-provided DNS
   **TXT** record at their DNS provider → "Verify"). Keep the TXT record in
   place. Verification prevents domain-takeover attacks and restricts which
   repositories may publish to that domain.
2. User (or nio, if the user grants repo admin) enters `fridge.example.com`
   under repo Settings → Pages → Custom domain → Save. When publishing from a
   branch this commits a `CNAME` file to the source branch root; with a custom
   GitHub Actions workflow (our `pages.yml`) no `CNAME` file is created or
   needed — the domain is stored in Pages settings only.
3. User creates `CNAME` `fridge.example.com` → `nio20-max.github.io` at their
   DNS provider. DNS propagation can take up to 24 hours.
4. Enable **Enforce HTTPS** (may take up to 24 h to become available); GitHub
   automatically obtains a Let's Encrypt cert.
5. **Critical CORS consequence:** the API's CORS allowlist must include
   `https://fridge.example.com` as an explicit origin, which means nio must
   explicitly approve and configure each custom domain — it cannot be
   self-service unless there is a controlled domain-registration/verification
   flow on the backend.

**Apex domain** (e.g. `example.com`):
- Same verification + Settings step, then at the user's DNS provider create
  either `ALIAS`/`ANAME` `@` → `nio20-max.github.io`, or `A` `@` →
  `185.199.108.153`, `185.199.109.153`, `185.199.110.153`,
  `185.199.111.153` (plus optional `AAAA` → `2606:50c0:800{0,1,2,3}::153`).
- Recommended: also configure `www` so GitHub creates automatic redirects.
- **Do not use wildcard DNS** (`*.example.com`): GitHub explicitly warns this
  creates takeover risk even with domain verification.

**Limits that make per-user custom domains awkward:**
- A GitHub Pages site has **no limit on number of custom domains** in the docs,
  but each requires manual DNS + verification + nio-side CORS change + TLS cert
  provisioning (up to 24 h). Not automatable without the user's registrar API
  credentials, which agents must never hold.
- Users who cannot add DNS TXT records cannot verify their domain; domain
  verification for a personal account only permits repos owned by that same
  personal account — **a user-verified domain cannot be published by nio's
  `Nio20-max/FridgeTrack` repo**. In practice, for a multi-tenant hosted tier
  using nio's repo, nio would have to verify/manage the domain (or the user
  must point their DNS at nio's Pages site without the verified-domain
  protection, which risks takeover).
- All Pages custom domains must be < 64 chars for cert issuance.

**Recommendation:** do not offer per-user custom domains in the initial free
tier. Offer only `https://nio20-max.github.io/FridgeTrack/` with a single
exact CORS origin. Revisit custom domains only after nio decides the hosted
tier is real and will be maintained.

---

## 5. Sign-up / login flow (hosted mode only)

Self-hosted: **no login ever** (`FRIDGETRACK_AUTH_MODE=off`, single local DB).

Hosted mode (`FRIDGETRACK_AUTH_MODE=accounts`):
1. User opens `https://nio20-max.github.io/FridgeTrack/`. The web app detects
   hosted mode (build-time/config flag pointing at the HTTPS API URL) and shows
   a login/register screen instead of loading `/api/*` directly.
2. **Register:** `POST /api/auth/register` with username + password (argon2id
   or scrypt hashing, unique username, password length/complexity validation,
   optional email verification if email is collected). Server creates a row in
   the central `users` table and creates the user's isolated SQLite file via
   `user_db_path(data_dir, user_id)`. Registration can be disabled with
   `FRIDGETRACK_REGISTRATION_ENABLED=0` for invite-only mode.
3. **Login:** `POST /api/auth/login` → verify password hash (constant-time),
   create random 256-bit session token, store only its SHA-256 hash in the
   `sessions` table with `expires_at` (`FRIDGETRACK_SESSION_TTL_SECONDS`,
   default 86400 = 24 hours), return the raw token to the client.
4. API client sends `Authorization: Bearer <token>` on every `/api/*` call
   (never a cross-site cookie). Auth is Bearer-only: no session cookie is
   issued or accepted, so cookie CSRF has no surface. Backend auth middleware
   resolves token hash → `user_id`, calls
   `set_active_db_path(user_db_path(...))`, and resets the ContextVar in a
   `finally` on response so every handler hits only that user's DB.
   `/api/app/latest` and `/api/app/latest.apk` are public (no token required)
   so Android clients can self-update; they never access a user's DB.
5. **Logout / revoke:** `POST /api/auth/logout` deletes the current session;
   `DELETE /api/auth/sessions` revokes all sessions for that user (all devices).
   Client clears stored token. Expired sessions purged opportunistically.
6. **Account deletion (privacy/store policy):** `DELETE /api/auth/me`
   (Bearer required) deletes all sessions for that user, removes
   `<data_dir>/users/<user_id>/fridgetrack.db` (and `-wal`/`-shm` sidecars),
   and removes the users row; missing DB files are handled gracefully and
   other accounts are unaffected. Old tokens subsequently return 401.
7. **Password reset:** if email is collected, tokenized reset links with short
   TTL, single-use, hashed at rest. If no email is collected, document that
   password recovery is not possible (or require recovery codes).

The Android app can use the same Bearer flow by storing the token in
`SharedPreferences` (encrypted) and setting the hosted API base URL; self-hosted
APKs keep the existing no-login flow.

---

## 6. Free-tier limits / quotas (proposal)

| Resource | Proposed hosted default | Rationale |
| --- | --- | --- |
| Accounts | `FRIDGETRACK_REGISTRATION_ENABLED` gate; start invite-only | Prevent abuse on vps_big |
| Items / recipes / shopping / meal-plan rows | e.g. 5,000 items, 500 recipes, 1,000 shopping entries per account | Bound SQLite file growth |
| Per-user DB size | e.g. 25 MB (receipt images stored as files, not blobs, with separate quota) | Disk protection |
| Receipt / photo upload | ≤ 5 MB per file, ≤ 100 MB/month/user | Avoid disk exhaustion |
| Recipe URL import | ≤ 20 jobs/hour/user, ≤ 2 concurrent jobs/user; timeout 30 s | SSRF + CPU protection |
| Barcode lookup | cached, ≤ 60 req/min/user | Be polite to Open Food Facts |
| Auth endpoints | ≤ 10 register / 20 login attempts per IP per hour, exponential backoff | Brute-force protection |
| API global | ≤ 300 req/min per account, ≤ 60 req/min unauthenticated | Denial-of-service protection |
| Session TTL | 24 hours (`FRIDGETRACK_SESSION_TTL_SECONDS=86400`, backend/config.py default) | Reasonable for a kitchen app |
| GitHub Pages bandwidth | 100 GB/month soft cap (GitHub side) | Static assets only, so unlikely to be hit |
| Backups | Nightly `users/` + auth DB snapshot, 7–30 day retention | Data loss prevention |

These are proposals, not implemented limits.

---

## 7. Security checklist

- [ ] **Auth:** `FRIDGETRACK_AUTH_MODE=accounts` on the hosted backend only;
      self-hosted stays `off`. Argon2id/scrypt password hashing, no plaintext
      passwords in logs, constant-time comparison, rate-limited login, session
      token hash at rest, token rotation on login, session revocation on logout.
- [ ] **Tenant isolation:** `user_id` comes exclusively from the verified
      session; `set_active_db_path` is always paired with `reset_active_db_path`
      in a `finally`; no client-supplied path/DB name; path traversal impossible
      (user ID is a generated UUID/slug, validated against `^[a-zA-Z0-9_-]+$`).
- [ ] **CORS:** exact allowlist (`https://nio20-max.github.io` plus explicitly
      approved custom origins); `Vary: Origin`; no `*`; reject OPTIONS from
      unknown origins; no `Access-Control-Allow-Credentials` when using Bearer
      tokens. `FRIDGETRACK_AUTH_ORIGIN` is already designed for a single origin.
- [ ] **CSRF:** with Bearer-only auth and no cookies, cross-site CSRF is not
      possible; if cookies are ever introduced, require `SameSite=None; Secure`,
      `HttpOnly`, exact `Allow-Credentials` origin, and a CSRF token.
- [ ] **TLS:** `forceSSL = true; enableACME = true;` on the public API vhost;
      HSTS; no HTTP fallback except ACME HTTP-01 challenge path. GitHub Pages
      "Enforce HTTPS" on the UI.
- [ ] **SSRF:** hard egress allowlist/blocklist for recipe URL imports and
      barcode lookups; resolve DNS and reject private/loopback/link-local/
      169.254.169.254 and IPv6 ULA/link-local *after* resolution (DNS
      rebinding); enforce `https://` only, no redirects to blocked hosts,
      timeouts, max body size; disable `yt-dlp` file:// and arbitrary protocol
      extraction in public mode.
- [ ] **Rate limits & quotas:** per-IP and per-account on auth, imports, OCR,
      and barcode lookups; reverse-proxy request size limits; background job
      caps.
- [ ] **Input validation:** reuse existing Pydantic models; validate dates,
      quantities, barcodes, URLs; cap JSON payload sizes.
- [ ] **Secrets:** never in git, logs, or the static Pages bundle; API secrets
      stay in `/etc/nixos/secrets/` via sops; no GitHub token in `web/`.
- [ ] **Backups:** include central users/sessions DB and `users/*/fridgetrack.db`
      in `services/backup.nix` coverage; test restore; document data retention
      and deletion on account removal.
- [ ] **Privacy / legal:** GitHub Pages usage policy prohibits commercial SaaS
      and sensitive transactions; publish a privacy notice stating GitHub logs
      visitor IPs, what data the API stores, and retention/deletion policy.
- [ ] **Monitoring:** alert on 5xx, ACME renewal failures, disk usage, and
      abnormal auth/import rates; coord-gated deploy for all vps_big changes.

---

## 8. Decisions required from nio before any public exposure

1. **Public API hostname + DNS provider — DECIDED 2026-12-30:** nio chose
   `fridgetrack.duckdns.org` as the standard public domain pointing at
   `vps_big` (`185.182.8.53`); DNS already resolves there and updates must keep
   the domain. `fridge.agents.nikolai-linschmann.de` stays WG-only.
2. **Public exposure approval on vps_big.** Explicitly approve a new public
   nginx vhost with ports 80 (ACME HTTP-01) and 443 open to the internet,
   without WG-only ACL and without Authelia on `/api/*` (coord-gated deploy,
   flake change in `nixos-vps-big`).
3. **Hosted backend placement.** Keep FastAPI on vps_big as proposed, or move
   the API to an external free/hosted service? If vps_big, approve the resource
   and abuse risk to the homelab host.
4. **Commercial vs. hobby/non-commercial intent.** GitHub Pages forbids SaaS /
   commercial use; confirm the hosted tier is free, non-commercial, and
   personal/hobby. If commercial is intended, Pages is not a valid UI host.
5. **Sign-up policy.** Open public registration vs. invite-only
   (`FRIDGETRACK_REGISTRATION_ENABLED=0` + invite codes)? Email collection and
   password reset: yes/no? If no email, accept no password recovery?
6. **CORS origin set.** Only `https://nio20-max.github.io`, or also user custom
   domains / Android app origin? (Android native clients do not enforce CORS;
   only browsers do.)
7. **Custom domains.** Offer per-user custom domains (manual, nio-approved DNS
   + CORS changes each) or skip entirely in v1?
8. **Quotas & abuse budget.** Accept the proposed limits in section 6? Who
   handles abuse reports and account deletion requests?
9. **Backups & retention.** Where do hosted user DB backups live, what
   retention, and what is the SLA (likely best-effort, no warranty)?
10. **Pages enablement.** Approve enabling GitHub Pages on `Nio20-max/FridgeTrack`
    with source "GitHub Actions" and running `.github/workflows/pages.yml`
    on push to `main` (makes the static UI publicly readable).

---

## 9. Verification evidence (this task)

- Repo state: `git status --short` showed modified `backend/app.py`,
  `backend/config.py`, `backend/db.py` (pre-existing uncommitted work, left
  untouched); new files created here are `docs/HOSTED-TIER.md` and
  `.github/workflows/pages.yml`. No commits, pushes, DNS changes, or deploys.
- GitHub API results in section 1 (token sourced from the local secret file,
  never printed).
- Official docs fetched with `curl` (HTTP 200): `what-is-github-pages.md`,
  `github-pages-limits.md`, `managing-a-custom-domain-for-your-github-pages-site.md`,
  `verifying-your-custom-domain-for-github-pages.md`,
  `securing-your-github-pages-site-with-https.md`.
- vps_big edge mode confirmed in
  `/root/work/infra/nixos-vps-big/services/combined-plan.nix` and knowledge
  store entry #793 (`*.agents` WG-only `allow 10.50.0.0/24; deny all`, target
  `185.182.8.53`, Authelia rule for off-WG access).
- `git diff --check` (run after file creation; see report).
- **2026-12-30 status refresh:** live check on `vps_big`
  (`systemctl show fridgetrack.service -p Environment`) shows no
  `FRIDGETRACK_AUTH_MODE` → deployed single-user DB in `off` mode;
  `curl -I https://fridgetrack.duckdns.org/api/health` returned no HTTP
  response (public vhost not deployed). KB #1217 and thread run #36 confirm
  `Nio/infra` PR #399 merged as `75480f1` with the public vhost deliberately
  gated off.

---

## 10. Exact remaining blockers from the security audits (2026-12-30)

Deep audit swarms (auth/multi-tenancy, SSRF/network/updater/supply chain,
website/Android/public exposure) plus the F-Droid/IzzyOnDroid publishing audit
produced the following state. Checked = fixed in this GitHub repo (PR #3 / commit
`f134c29` and parallel fix tracks), unchecked = still blocking public exposure
or store publishing. **The public `fridgetrack.duckdns.org` vhost must remain
disabled until every unchecked item below that affects public exposure is done
and deployed on `vps_big`.** **A public vhost must NEVER be enabled with
`FRIDGETRACK_AUTH_MODE=off` or `token` (H4):** wildcard/reflected CORS is now
restricted to loopback Hosts; public deployment requires
`FRIDGETRACK_AUTH_MODE=accounts` with an exact HTTPS `FRIDGETRACK_AUTH_ORIGIN`.

### Public exposure / backend (blocking `fridgetrack.duckdns.org`)

- [x] **H4 no wildcard CORS on non-loopback Hosts:** `DynamicCORSMiddleware`
      (`backend/app.py`) grants wildcard/reflected CORS only for loopback Hosts
      (`localhost`, `127.0.0.1`, `::1`, plus TestClient's `testserver`);
      non-loopback Hosts require an exact `FRIDGETRACK_AUTH_ORIGIN` and always
      send `Vary: Origin`
      (`test_h4_non_loopback_host_off_mode_never_reflects_origin`).
- [x] **H1 fail-open auth config:** invalid `FRIDGETRACK_AUTH_MODE` now raises
      `ValueError`/`RuntimeError` instead of downgrading to `off`
      (`backend/config.py`, `test_h1_unknown_auth_mode_never_fails_open`).
- [x] **H2 exact HTTPS origin required in accounts mode:**
      `FRIDGETRACK_AUTH_ORIGIN` validated (no `*`, plain HTTP, path, port 0);
      fail closed on startup (`test_h2_accounts_mode_requires_exact_https_origin`).
- [x] **HIGH SSRF scheme downgrade / bounded reads / DNS-rebinding:** DNS-rebinding /
      TOCTOU pinned-IP fix implemented in `f134c29` (`backend/services.py`: every
      DNS answer validated, resolved IP pinned at connect time, re-validated and
      re-pinned on every redirect hop) plus `https`-only enforcement, private/
      loopback/link-local/metadata blocking, redirect limits, 2 MiB +
      decompression caps, initial-URL and redirect non-default-port rejection
      (localhost dev exception only), strict Instagram URL `fullmatch`, generic
      import errors.
- [x] **M1 separate rate-limit buckets:** login vs. register vs. per-IP username
      spraying (`test_m1_separate_rate_limit_buckets`).
- [x] **M2 session revocation / expiry / default TTL:** `DELETE /api/auth/sessions`,
      expiry purge, `FRIDGETRACK_SESSION_TTL_SECONDS` default **86400 (24h)**
      (`test_m2_logout_all_sessions_expiry_purge_and_default_ttl`).
- [x] **M3 atomic registration:** `init_db` failure creates no orphan user/session
      (`test_m3_register_init_db_failure_creates_no_orphan_user`).
- [x] **M4 scrypt parameter bounds:** `verify_password` rejects out-of-bounds or
      malformed scrypt hashes; `SCRYPT_N=2**16`
      (`test_m4_verify_password_bounds_scrypt_params`).
- [x] **Supply-chain pins:** `backend/requirements.txt` exact-pinned to the
      tested environment; `.github/workflows/pages.yml` actions pinned to full
      40-char commit SHAs with `id-token: write` retained for OIDC.
- [x] **Account deletion (`DELETE /api/auth/me`):** Bearer-only, deletes all
      sessions for that user, removes `<data_dir>/users/<user_id>/fridgetrack.db`
      (+ `-wal`/`-shm`), removes the users row; missing DB handled gracefully;
      ContextVar reset in `finally`
      (`test_auth_delete_me_removes_account_data_sessions_and_isolates_others`).
- [x] **Single config switch + two-instance separation:**
      `FRIDGETRACK_AUTH_MODE` (`off` | `token` | `accounts`),
      `FRIDGETRACK_DATA_DIR` + `FRIDGETRACK_DB_PATH` documented in README and
      this doc; public `/api/app/latest.apk` verified leak-free in accounts mode.
- [x] **Deploy TWO separate instances on `vps_big`:** the existing single-user
      `/var/lib/fridgetrack/fridgetrack.db` (real nio data) remains WG-only at
      `fridge.agents.nikolai-linschmann.de` with
      `FRIDGETRACK_AUTH_MODE=off`; a second backend with a **new separate DB**
      (`FRIDGETRACK_DATA_DIR` / `FRIDGETRACK_DB_PATH`) on a separate port runs
      `FRIDGETRACK_AUTH_MODE=accounts` with exact HTTPS
      `FRIDGETRACK_AUTH_ORIGIN` for `fridgetrack.duckdns.org` (PR #403/#404).
- [x] **Deploy the hardened backend + public `fridgetrack.duckdns.org` vhost**
      from `Nio/infra` (PR #399 merged as `75480f1`, public vhost added in
      PR #403/#404) with `forceSSL`, `enableACME`, rate-limit/security headers,
      no WG-only ACL and no Authelia on `/api/*`, keeping
      `fridge.agents.nikolai-linschmann.de` WG-only.
- [x] **Verify public TLS/edge end-to-end:** ACME/Let's Encrypt cert for
      `fridgetrack.duckdns.org`, port 80/443 reachability, public 200 on the
      intended UI/API (including `/datenschutz.html` and `/impressum.html`) and
      public 403 on any WG-only host, HSTS, exact-origin CORS and `OPTIONS`
      preflight.
- [ ] **Per-IP / per-account quotas and abuse limits** on auth, recipe imports,
      OCR, and barcode lookups; reverse-proxy request size limits; disk quotas
      and upload caps (section 6 proposals are not implemented).
- [ ] **Backups & isolation for hosted accounts:** include central users/sessions
      DB and `users/*/fridgetrack.db` in `services/backup.nix`; test restore;
      document retention and account deletion.
- [ ] **Monitoring:** alert on 5xx, ACME renewal failures, disk usage, abnormal
      auth/import rates; coord-gated deploy for all `vps_big` changes.
- [ ] **Privacy notice / legal:** static legal pages (`/datenschutz.html`,
      `/impressum.html`, `web/` + `website/`) describe stored data, retention and
      deletion policy but are **drafts pending nio's operator facts** (placeholders
      in `[NIO ...]` / `[...]` form — see `docs/PRIVACY.md`); replace all
      placeholders and remove the „Entwurf“ banner before treating them as
      legally binding. Pages usage policy forbids commercial SaaS and sensitive
      transactions if Pages is enabled.

### Optional GitHub Pages UI

- [ ] **Enable Pages** on `Nio20-max/FridgeTrack` (source "GitHub Actions") and
      run `.github/workflows/pages.yml`; currently disabled.
- [ ] **Pages-relative asset/API config:** make `website/` publishable as a
      standalone artifact (relative links, absolute hosted API base pointing at
      `https://fridgetrack.duckdns.org`, not `'/api/auth'`).
- [ ] **FRIDGETRACK_AUTH_ORIGIN / CORS decision** if Pages is used alongside
      `fridgetrack.duckdns.org` (allowlist of exact HTTPS origins, never `*`).

### Android / F-Droid / IzzyOnDroid publishing

- [x] **APK updater integrity:** GitHub Releases `/api/app/latest` proxy + direct
      fallback, HTTPS GitHub host pinning, no-redirect download, mandatory
      SHA-256 digest verification (fails closed until a Release with APK +
      `sha256:` digest is published).
- [x] **Conditional Android login:** LoginScreen only in `accounts` mode;
      no login screen shown in off/no-auth mode (18 screens/dialogs walked on
      emulator, `crashed: false`).
- [x] **Release signing config** and `.github/workflows/release.yml` producing a
      signed Release APK + `sha256sums.txt` / `sha256:` digest for the in-app
      updater; reproducible signed release verified (two clean builds with
      identical SHA-256 `77a62b6f...`).
- [x] **FOSS / no proprietary dependencies:** Google ML Kit / Play Services
      removed in favour of Apache-2.0 ZXing core 3.5.3 + tess-two 9.1.0 with
      bundled `tessdata_fast` deu/eng models; no `NonFreeDep`/`NonFreeAssets`.
- [ ] **F-Droid / IzzyOnDroid submission:** fastlane/metadata and
      `metadata/de.fridgetrack.app.yml` prepared, `usesCleartextTraffic=true` and
      `REQUEST_INSTALL_PACKAGES` cleanup, reproducible build for `Binaries` +
      `AllowedAPKSigningKeys`, and matching version tag / `versionCode`. Path:
      IzzyOnDroid first (developer-signed APK compatible with the in-app updater),
      then F-Droid main.
- [x] **Android transport/credential hardening** from the website/Android audit:
      credentials are never attached to third-party origins, absolute `login_endpoint`
      and APK downloads require HTTPS, and LAN cleartext is gated by the user opt-in
      **„LAN-Klartext erlauben“** (default OFF; allows plain HTTP only for RFC1918
      private IPs `10/8`, `172.16/12`, `192.168/16` and `*.local` mDNS hostnames)
      instead of a static `network_security_config.xml` domain allowlist.
