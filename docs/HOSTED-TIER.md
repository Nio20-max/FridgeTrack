# FridgeTrack Hosted Tier — Design & Blockers (2026-12-30)

Status: **DESIGN PROPOSAL — NOT DEPLOYED.** No public DNS record, public vhost,
Pages site, or hosted accounts have been created. Section 9 lists the decisions
required from nio before any public exposure.

This document covers a **free public hosted tier** under nio's constraint:

> The public hosted UI must use a **free `github.io` subdomain**
> (`https://nio20-max.github.io/FridgeTrack/` via GitHub Pages), **not** a
> `nikolai-linschmann.de` subdomain. The backend/API may still run on `vps_big`
> (WireGuard host), with the static website UI published on GitHub Pages.

Self-hosted FridgeTrack is unchanged: FastAPI serves `web/` directly at `/`,
no login, `FRIDGETRACK_AUTH_MODE=off` (the default).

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

## 2. Architecture

```text
  Browser (any internet user, HTTPS)
        │
        │ 1. GET https://nio20-max.github.io/FridgeTrack/
        ▼
  ┌─────────────────────────────────────────────────────────┐
  │ GitHub Pages (free, static only, TLS by GitHub)         │
  │ website/index.html + app.js + styles.css (landing/auth) │
  │ No server code, no DB, no secrets                       │
  └──────────────────────────┬──────────────────────────────┘
                             │ 2. fetch('https://api.<public-host>/api/...')
                             │    Origin: https://nio20-max.github.io
                             │    Credentials: Bearer token (no cookie)
                             ▼
  ┌─────────────────────────────────────────────────────────┐
  │ PUBLIC EDGE on vps_big (185.182.8.53) — NOT YET BUILT   │
  │ nginx vhost + forceSSL + enableACME (Let's Encrypt)     │
  │ NO WG-only ACL, NO Authelia auth_request on API paths   │
  │ Strict CORS: Access-Control-Allow-Origin:               │
  │   https://nio20-max.github.io only (never *)            │
  │ OPTIONS preflight, rate limit, request size limit       │
  │ Note: backend/auth.py currently sets SameSite=lax on    │
  │   its session cookie -> cross-site cookie NOT sent;     │
  │   hosted UI MUST use Authorization: Bearer <token>     │
  └──────────────────────────┬──────────────────────────────┘
                             │ 3. reverse proxy (loopback/WG)
                             ▼
  ┌─────────────────────────────────────────────────────────┐
  │ FastAPI backend (FRIDGETRACK_AUTH_MODE=accounts)        │
  │  - users / sessions tables (central auth DB)            │
  │  - per-user SQLite file:                                │
  │      <data_dir>/users/<user_id>/fridgetrack.db          │
  │  - ContextVar _active_db_path isolates every request    │
  └─────────────────────────────────────────────────────────┘
```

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
   default 604800 = 7 days), return the raw token to the client.
4. API client sends `Authorization: Bearer <token>` on every `/api/*` call
   (never a cross-site cookie). **Important:** `backend/auth.py` currently also
   sets `fridgetrack_session` with `samesite="lax"`; a `lax` cookie is *not*
   sent on cross-site `fetch()` from `github.io` to the API host, so the
   Bearer header is the only viable transport for the hosted UI (or change
   cookie mode deliberately to `SameSite=None; Secure` + CSRF defense, which
   is more fragile). Backend auth middleware resolves token hash →
   `user_id`, calls `set_active_db_path(user_db_path(...))`, and resets the
   ContextVar on response so every handler hits only that user's DB.
5. **Logout / revoke:** `POST /api/auth/logout` deletes the session row;
   client clears stored token. Expired sessions purged periodically.
6. **Password reset:** if email is collected, tokenized reset links with short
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
| Session TTL | 7 days (`FRIDGETRACK_SESSION_TTL_SECONDS=604800`) | Reasonable for a kitchen app |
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

1. **Public API hostname + DNS provider.** Which public hostname outside
   `nikolai-linschmann.de` may point at `vps_big` (`185.182.8.53`)? A free
   dynamic DNS name, a new domain, or a different provider? Confirm that the
   user constraint ("NOT a nikolai-linschmann.de subdomain") applies to the API
   host as well as the UI.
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
