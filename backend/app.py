"""FastAPI application and API routes for FridgeTrack."""

from __future__ import annotations

import asyncio
from contextlib import asynccontextmanager
import hashlib
import json
import re
import time
import urllib.error
import urllib.parse
import urllib.request
from datetime import date
from pathlib import Path
from typing import Any, Optional

from fastapi import BackgroundTasks, FastAPI, HTTPException, Query, Request, status
from fastapi.responses import FileResponse, Response
from fastapi.staticfiles import StaticFiles

from auth import AuthMiddleware, auth_router, init_auth_storage
from config import get_app_dir, get_auth_mode, get_auth_origin, get_host, get_port, get_web_dir, validate_auth_config
from db import db_session, init_db, utc_now_iso
from models import (
    HealthResponse,
    ItemAdjustRequest,
    ItemCreate,
    ItemUpdate,
    MealPlanCreate,
    MealPlanToShoppingRequest,
    MealPlanUpdate,
    ProductLookupResponse,
    ReceiptCreate,
    ReceiptItemInput,
    ReceiptParseRequest,
    ReceiptUpdate,
    RecipeCreate,
    RecipeImportRequest,
    RecipeTextParseRequest,
    RecipeServingsRequest,
    RecipeUpdate,
    ScanRequest,
    ShoppingCheckoutRequest,
    ShoppingItemCreate,
    ShoppingItemUpdate,
)
from services import (
    add_to_shopping_list,
    adjust_item_quantity,
    categorize_item,
    check_and_auto_restock,
    fetch_recipes_with_stock,
    get_min_quantity,
    ingredient_matches_stock,
    import_recipe_from_any_url,
    import_recipe_from_url,
    lookup_barcode,
    parse_german_receipt,
    parse_recipe_from_text,
    serialize_item,
    serialize_recipe_row,
    serialize_shopping_item,
)

MEAL_TYPE_ORDER = {"breakfast": 0, "lunch": 1, "dinner": 2, "snack": 3}
NULLABLE_SHOPPING_FIELDS = {"barcode", "category", "notes"}


def _get_recipe_or_404(conn, recipe_id: int):
    row = conn.execute("SELECT * FROM recipes WHERE id = ?", (recipe_id,)).fetchone()
    if row is None:
        raise HTTPException(status_code=404, detail="Recipe not found")
    return row


def _serialize_meal_plan(conn, row) -> dict[str, Any]:
    d = dict(row)
    recipe_id = d.get("recipe_id")
    if recipe_id is not None:
        rec = conn.execute(
            "SELECT name, image_url, prep_minutes, servings FROM recipes WHERE id = ?",
            (recipe_id,),
        ).fetchone()
        if rec is not None:
            d["recipe_name"] = rec["name"]
            d["recipe_image_url"] = rec["image_url"]
            d["recipe_prep_minutes"] = rec["prep_minutes"]
            d["recipe_servings"] = rec["servings"]
        else:
            d["recipe_name"] = None
            d["recipe_image_url"] = None
            d["recipe_prep_minutes"] = None
            d["recipe_servings"] = None
    else:
        d["recipe_name"] = None
        d["recipe_image_url"] = None
        d["recipe_prep_minutes"] = None
        d["recipe_servings"] = None
    return d


def _insert_recipe(conn, payload: RecipeImportRequest | RecipeCreate | dict[str, Any]) -> int:
    """Insert a recipe (and its ingredients) from a dict-like payload."""
    if isinstance(payload, dict):
        get = lambda k, default=None: payload.get(k, default)  # noqa: E731
    else:
        get = lambda k, default=None: getattr(payload, k, default)  # noqa: E731

    steps = get("steps")
    if steps is None:
        steps_json = "[]"
    else:
        steps_json = json.dumps([str(s).strip() for s in steps if str(s).strip()])
    tags = get("tags") or []
    tags_json = json.dumps([str(t).strip() for t in tags if str(t).strip()])

    cur = conn.execute(
        """
        INSERT INTO recipes (
            name, description, servings, prep_minutes, cook_minutes,
            image_url, source_url, instructions, steps_json, tags_json, created_at
        )
        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
        """,
        (
            get("name").strip(),
            get("description"),
            int(get("servings") or 2),
            int(get("prep_minutes") or 0),
            int(get("cook_minutes") or 0),
            get("image_url"),
            get("source_url"),
            get("instructions"),
            steps_json,
            tags_json,
            utc_now_iso(),
        ),
    )
    recipe_id = cur.lastrowid
    for ing in get("ingredients") or []:
        if isinstance(ing, dict):
            ing_name, ing_qty, ing_unit = ing["name"], ing["quantity"], ing["unit"]
        else:
            ing_name, ing_qty, ing_unit = ing.name, ing.quantity, ing.unit
        conn.execute(
            "INSERT INTO recipe_ingredients (recipe_id, name, quantity, unit) VALUES (?, ?, ?, ?)",
            (recipe_id, str(ing_name).strip(), float(ing_qty), str(ing_unit)),
        )
    return recipe_id



@asynccontextmanager
async def lifespan(_app: FastAPI):
    # Fail closed on auth misconfiguration before serving any request.
    try:
        mode = validate_auth_config()
    except ValueError as exc:
        raise RuntimeError(f"Invalid auth configuration: {exc}") from exc
    init_db()
    if mode == "accounts":
        init_auth_storage()
    yield


app = FastAPI(title="FridgeTrack API", version="2.5.0", lifespan=lifespan)

_LOOPBACK_ORIGIN_RE = re.compile(
    r"^https?://(?:localhost|127\.0\.0\.1|\[::1\])(?::\d+)?$", re.IGNORECASE
)


class DynamicCORSMiddleware:
    """CORS evaluated per request so env changes apply.

    Public vhost deployment requires FRIDGETRACK_AUTH_MODE=accounts with an exact
    FRIDGETRACK_AUTH_ORIGIN; off/token wildcard CORS is restricted to loopback Hosts
    and loopback Origins (never reflecting arbitrary external Origins).
    """

    def __init__(self, inner_app: Any):
        self.app = inner_app

    @staticmethod
    def _is_loopback_host(host_header: str) -> bool:
        host = host_header.strip().lower()
        # Strip optional port and brackets (IPv6 literal), reject anything else.
        if host.startswith("["):
            bracket_end = host.find("]")
            if bracket_end == -1:
                return False
            return host[1:bracket_end] == "::1" and (
                bracket_end + 1 == len(host) or host[bracket_end + 1:].startswith(":")
            )
        host = host.split(":", 1)[0]
        return host in ("localhost", "127.0.0.1", "::1")

    async def __call__(self, scope: dict[str, Any], receive: Any, send: Any) -> None:
        if scope.get("type") != "http":
            await self.app(scope, receive, send)
            return
        headers = dict(scope.get("headers", []))
        origin = headers.get(b"origin", b"").decode("latin-1")
        mode = get_auth_mode()
        host_header = headers.get(b"host", b"").decode("latin-1")
        loopback_host = self._is_loopback_host(host_header)
        configured_origin = get_auth_origin() or None
        if mode == "accounts":
            allowed: str | None = configured_origin
        elif loopback_host:
            # Self-hosted loopback dev/test: only loopback Origins get a CORS
            # grant; arbitrary external Origins are never reflected.
            is_loopback_origin = (
                not origin or _LOOPBACK_ORIGIN_RE.fullmatch(origin.rstrip("/"))
            )
            allowed = "reflect" if (loopback_host and is_loopback_origin) else None
        else:
            # Non-loopback Host: no wildcard/reflection; require an exact configured
            # FRIDGETRACK_AUTH_ORIGIN (public vhost must use FRIDGETRACK_AUTH_MODE=accounts).
            allowed = configured_origin
        if allowed != "reflect" and (allowed is None or origin.rstrip("/") != allowed):
            # Never forward a disallowed preflight to the auth middleware (which
            # would return 401); browsers simply get no CORS grant.
            if scope.get("method") == "OPTIONS" and b"access-control-request-method" in headers:
                await send(
                    {
                        "type": "http.response.start",
                        "status": 204,
                        "headers": [(b"vary", b"Origin")],
                    }
                )
                await send({"type": "http.response.body", "body": b""})
                return

            async def send_with_vary(message: dict[str, Any]) -> None:
                if message["type"] == "http.response.start":
                    message = dict(message)
                    message["headers"] = list(message.get("headers", [])) + [(b"vary", b"Origin")]
                await send(message)

            await self.app(scope, receive, send_with_vary)
            return
        allow_origin = origin if allowed == "reflect" else allowed
        cors_headers = [
            (b"vary", b"Origin"),
            (b"access-control-allow-origin", allow_origin.encode("latin-1")),
            (b"access-control-allow-methods", b"*"),
            (b"access-control-allow-headers", b"*"),
        ]
        if scope.get("method") == "OPTIONS" and b"access-control-request-method" in headers:
            await send(
                {
                    "type": "http.response.start",
                    "status": 204,
                    "headers": cors_headers,
                }
            )
            await send({"type": "http.response.body", "body": b""})
            return

        async def send_with_cors(message: dict[str, Any]) -> None:
            if message["type"] == "http.response.start":
                message = dict(message)
                message["headers"] = list(message.get("headers", [])) + cors_headers
            await send(message)

        await self.app(scope, receive, send_with_cors)


# AuthMiddleware is added before CORS so CORS is the outermost wrapper.
app.add_middleware(AuthMiddleware)
app.add_middleware(DynamicCORSMiddleware)

# Security response headers for self-hosters running uvicorn directly (no reverse
# proxy adding them). Added last so BaseHTTPMiddleware wraps CORS and auth too.
# CSP mirrors the <meta http-equiv="Content-Security-Policy"> in web/index.html.
SECURITY_HEADERS = {
    "X-Content-Type-Options": "nosniff",
    "Referrer-Policy": "strict-origin-when-cross-origin",
    "X-Frame-Options": "DENY",
    "Permissions-Policy": "camera=(self), microphone=(), geolocation=()",
    "Content-Security-Policy": (
        "default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; "
        "font-src 'self'; img-src 'self' https: data: blob: http://localhost:* "
        "http://127.0.0.1:* http://[::1]:*; connect-src 'self'; "
        "media-src 'self' blob:; worker-src 'self' blob:; object-src 'none'; "
        "base-uri 'self'; form-action 'self'; frame-ancestors 'none'"
    ),
}


@app.middleware("http")
async def security_headers_middleware(request: Request, call_next) -> Response:
    response = await call_next(request)
    for name, value in SECURITY_HEADERS.items():
        response.headers.setdefault(name, value)
    return response


app.include_router(auth_router)


@app.get("/api/health", response_model=HealthResponse)
def health() -> HealthResponse:
    return HealthResponse(status="ok", version="2.5.0")


# ---------------------------------------------------------------------------
# App self-update
# ---------------------------------------------------------------------------


GITHUB_LATEST_RELEASE_URL = (
    "https://api.github.com/repos/Nio20-max/FridgeTrack/releases/latest"
)
GITHUB_USER_AGENT = "FridgeTrack-API/1.0 (+https://github.com/Nio20-max/FridgeTrack)"
GITHUB_RELEASE_CACHE_TTL_SECONDS = 600.0
GITHUB_RELEASE_TIMEOUT_SECONDS = 5.0
LEGACY_LOCAL_APK_URL = "/api/app/latest.apk"
ALLOWED_GITHUB_APK_HOSTS = {
    "github.com",
    "objects.githubusercontent.com",
    # GitHub release asset downloads 302 here (verified live 2026-12-31).
    "release-assets.githubusercontent.com",
}
APK_ASSET_NAME = "fridgetrack.apk"
SHA256_HEX_RE = re.compile(r"^[0-9a-f]{64}$")

DEFAULT_APP_METADATA: dict[str, Any] = {
    "version_code": 6,
    "version_name": "2.5.0",
    "apk_url": LEGACY_LOCAL_APK_URL,
    "changelog": "",
}

# In-memory cache of the last successful GitHub release fetch: (fetched_at, metadata).
_github_release_cache: tuple[float, dict[str, Any]] | None = None


def _version_code_from_release(tag: str, name: str) -> int:
    """Derive an Android versionCode integer from a release tag/name.

    Accepts numeric tags (``5``, ``v5``), trailing code suffixes (``v2.4.0-5``),
    or falls back to encoding the semver parts as ``major * 10000 + minor * 100 + patch``.
    """
    for candidate in (tag, name):
        digits = re.findall(r"\d+", candidate or "")
        if not digits:
            continue
        # Numeric tag or explicit trailing version code (e.g. v2.4.0-5 or v2.4.0-code5).
        plain = (candidate or "").strip().lstrip("vV")
        if plain.isdigit():
            return int(plain)
        match = re.search(r"(?:-|\bcode)(\d+)$", (candidate or "").strip(), re.IGNORECASE)
        if match:
            return int(match.group(1))
        if len(digits) >= 3:
            return int(digits[0]) * 10000 + int(digits[1]) * 100 + int(digits[2])
        return int("".join(digits))
    return DEFAULT_APP_METADATA["version_code"]


def _parse_github_release(payload: Any) -> dict[str, Any] | None:
    """Convert a GitHub latest-release JSON object into Android app metadata."""
    if not isinstance(payload, dict):
        return None
    tag = str(payload.get("tag_name") or "").strip()
    title = str(payload.get("name") or "").strip()
    # Strip an explicit trailing Android versionCode suffix (e.g. v2.5.0-6 -> 2.5.0).
    version_name = re.sub(r"-\d+$", "", tag.lstrip("vV")) or title
    if not version_name:
        return None
    assets = payload.get("assets")
    apk_url = ""
    sha256 = ""
    if isinstance(assets, list):
        for asset in assets:
            if not isinstance(asset, dict):
                continue
            # Exact release asset name only: never pick a debug/signed/unaligned APK
            # that happens to be listed before FridgeTrack.apk.
            if str(asset.get("name") or "").strip().lower() != APK_ASSET_NAME:
                continue
            download_url = str(asset.get("browser_download_url") or "")
            if not _is_allowed_apk_url(download_url):
                continue
            # GitHub exposes a digest as "sha256:<64 hex>"; require a valid one so
            # the Android client can verify the downloaded APK before installing.
            digest = str(asset.get("digest") or "").strip()
            if not digest.lower().startswith("sha256:"):
                continue
            digest_hex = digest.split(":", 1)[1].strip().lower()
            if not SHA256_HEX_RE.fullmatch(digest_hex):
                continue
            apk_url = download_url
            sha256 = digest_hex
            break
    if not apk_url or not sha256:
        return None
    return {
        "version_code": _version_code_from_release(tag, title),
        "version_name": version_name,
        "apk_url": apk_url,
        "changelog": str(payload.get("body") or "").strip(),
        "sha256": sha256,
    }


def _fetch_github_latest_release() -> dict[str, Any] | None:
    """Fetch and cache the latest GitHub release; returns None on any upstream failure."""
    global _github_release_cache
    now = time.monotonic()
    if _github_release_cache is not None:
        fetched_at, cached = _github_release_cache
        if now - fetched_at < GITHUB_RELEASE_CACHE_TTL_SECONDS:
            return cached

    req = urllib.request.Request(
        GITHUB_LATEST_RELEASE_URL,
        headers={
            "User-Agent": GITHUB_USER_AGENT,
            "Accept": "application/vnd.github+json",
        },
    )
    try:
        with urllib.request.urlopen(req, timeout=GITHUB_RELEASE_TIMEOUT_SECONDS) as resp:
            raw = resp.read()
        metadata = _parse_github_release(json.loads(raw.decode("utf-8")))
    except (urllib.error.URLError, OSError, TimeoutError, ValueError, TypeError):
        # Upstream unavailable / rate limited / malformed: keep serving cached data if any.
        return _github_release_cache[1] if _github_release_cache else None
    if metadata is None:
        return _github_release_cache[1] if _github_release_cache else None
    _github_release_cache = (now, metadata)
    return metadata


def _is_allowed_apk_url(url: str) -> bool:
    """Only the legacy relative APK path or HTTPS GitHub release asset URLs are allowed."""
    url = url.strip()
    if url == LEGACY_LOCAL_APK_URL:
        return True
    try:
        parsed = urllib.parse.urlsplit(url)
    except ValueError:
        return False
    if parsed.scheme.lower() != "https" or not parsed.hostname:
        return False
    if parsed.username or parsed.password:
        return False
    try:
        port = parsed.port
    except ValueError:
        return False
    if port not in (None, 443):
        return False
    host = parsed.hostname.lower()
    if host.endswith("."):
        host = host[:-1]
    # Align with Android: github.com / *.github.com plus exact
    # objects.githubusercontent.com and release-assets.githubusercontent.com.
    # Exact host matching rejects look-alikes like
    # release-assets.githubusercontent.com.evil.com.
    return host in ALLOWED_GITHUB_APK_HOSTS or host.endswith(".github.com")


def _local_apk_sha256() -> str:
    """SHA-256 of the locally uploaded legacy APK, or empty if absent."""
    apk_path = get_app_dir() / "FridgeTrack.apk"
    if not apk_path.is_file():
        return ""
    digest = hashlib.sha256()
    try:
        with apk_path.open("rb") as f:
            for chunk in iter(lambda: f.read(65536), b""):
                digest.update(chunk)
    except OSError:
        return ""
    return digest.hexdigest()


def _local_app_metadata() -> dict[str, Any] | None:
    """Local/dev override from <app_dir>/latest.json (optional, legacy).

    Never returns an arbitrary apk_url: only the legacy relative path or a trusted
    HTTPS GitHub release URL is accepted. Any other apk_url is replaced with the
    legacy path so a writable latest.json cannot inject an attacker-controlled URL.
    """
    latest_json = get_app_dir() / "latest.json"
    if not latest_json.is_file():
        return None
    try:
        with latest_json.open("r", encoding="utf-8") as f:
            data = json.load(f)
        if not isinstance(data, dict):
            return None
    except (OSError, ValueError):
        return None
    safe: dict[str, Any] = {
        key: value for key, value in data.items() if key != "apk_url" and key != "sha256"
    }
    raw_url = str(data.get("apk_url") or "").strip()
    if _is_allowed_apk_url(raw_url):
        safe["apk_url"] = raw_url
    else:
        safe["apk_url"] = LEGACY_LOCAL_APK_URL
    # Only publish a digest that actually describes the served APK.
    if safe["apk_url"] == LEGACY_LOCAL_APK_URL:
        local_digest = _local_apk_sha256()
        if local_digest:
            safe["sha256"] = local_digest
    else:
        digest = str(data.get("sha256") or "").strip().lower()
        if digest.startswith("sha256:"):
            digest = digest[7:]
        if len(digest) == 64 and all(c in "0123456789abcdef" for c in digest):
            safe["sha256"] = digest
    return safe


@app.get("/api/app/latest")
def get_latest_app() -> dict[str, Any]:
    # Prefer GitHub Releases (the source of truth for published APKs). A local
    # latest.json in FRIDGETRACK_APP_DIR is respected as a dev/override fallback.
    release = _fetch_github_latest_release()
    if release is not None:
        return dict(release)
    local = _local_app_metadata()
    if local is not None:
        return local
    return dict(DEFAULT_APP_METADATA)


# Legacy alias: kept for backwards compatibility with older Android clients that
# expect a locally uploaded APK at /api/app/latest.apk. New releases are downloaded
# directly from the GitHub release asset URL returned by /api/app/latest.
@app.get("/api/app/latest.apk")
def download_latest_apk():
    apk_path = get_app_dir() / "FridgeTrack.apk"
    if not apk_path.is_file():
        raise HTTPException(status_code=404, detail="APK not uploaded yet")
    return FileResponse(
        apk_path,
        media_type="application/vnd.android.package-archive",
        filename="FridgeTrack.apk",
    )


# ---------------------------------------------------------------------------
# Inventory
# ---------------------------------------------------------------------------


@app.get("/api/items")
def list_items(
    location: Optional[str] = Query(default=None),
    search: Optional[str] = Query(default=None),
    expiring_days: Optional[int] = Query(default=None, ge=0),
    favorites_only: bool = Query(default=False),
) -> list[dict[str, Any]]:
    clauses: list[str] = []
    params: list[Any] = []

    if location:
        clauses.append("location = ?")
        params.append(location)

    if favorites_only:
        clauses.append("is_favorite = 1")

    if search:
        like = f"%{search.strip()}%"
        clauses.append("(name LIKE ? OR brand LIKE ? OR category LIKE ? OR barcode LIKE ?)")
        params.extend([like, like, like, like])

    where_sql = f"WHERE {' AND '.join(clauses)}" if clauses else ""
    sql = f"""
        SELECT * FROM items
        {where_sql}
        ORDER BY
            CASE WHEN expiry_date IS NULL OR expiry_date = '' THEN 1 ELSE 0 END ASC,
            expiry_date ASC,
            id ASC
    """
    with db_session() as conn:
        rows = conn.execute(sql, params).fetchall()

    items = [serialize_item(r) for r in rows]

    if expiring_days is not None:
        today = date.today()
        filtered = []
        for it in items:
            exp_str = it.get("expiry_date")
            if not exp_str:
                continue
            try:
                exp = date.fromisoformat(exp_str[:10])
            except ValueError:
                continue
            if (exp - today).days <= expiring_days:
                filtered.append(it)
        items = filtered

    return items


@app.post("/api/items", status_code=status.HTTP_201_CREATED)
def create_item(payload: ItemCreate) -> dict[str, Any]:
    now = utc_now_iso()
    category = payload.category or categorize_item(payload.name)
    with db_session() as conn:
        cur = conn.execute(
            """
            INSERT INTO items (
                barcode, name, brand, category, quantity, unit,
                expiry_date, location, price_cents, notes,
                is_favorite, min_quantity, created_at, updated_at
            )
            VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            """,
            (
                payload.barcode,
                payload.name.strip(),
                payload.brand,
                category,
                payload.quantity,
                payload.unit,
                payload.expiry_date,
                payload.location,
                payload.price_cents,
                payload.notes,
                1 if payload.is_favorite else 0,
                payload.min_quantity,
                now,
                now,
            ),
        )
        row = conn.execute("SELECT * FROM items WHERE id = ?", (cur.lastrowid,)).fetchone()
    return serialize_item(row)


@app.put("/api/items/{item_id}")
def update_item(item_id: int, payload: ItemUpdate) -> dict[str, Any]:
    updates = payload.model_dump(exclude_unset=True)
    if not updates:
        with db_session() as conn:
            row = conn.execute("SELECT * FROM items WHERE id = ?", (item_id,)).fetchone()
            if row is None:
                raise HTTPException(status_code=404, detail="Item not found")
            return serialize_item(row)

    updates["updated_at"] = utc_now_iso()
    set_clause = ", ".join(f"{col} = ?" for col in updates.keys())
    params = list(updates.values()) + [item_id]

    with db_session() as conn:
        old_row = conn.execute("SELECT * FROM items WHERE id = ?", (item_id,)).fetchone()
        if old_row is None:
            raise HTTPException(status_code=404, detail="Item not found")
        cur = conn.execute(f"UPDATE items SET {set_clause} WHERE id = ?", params)
        if cur.rowcount == 0:
            raise HTTPException(status_code=404, detail="Item not found")
        row = conn.execute("SELECT * FROM items WHERE id = ?", (item_id,)).fetchone()
        if "quantity" in updates and row["quantity"] < old_row["quantity"]:
            check_and_auto_restock(conn, row)

        # Renaming a scanned item teaches the products cache so future scans
        # of the same barcode reuse the user's preferred name.
        barcode = (row["barcode"] or "").strip()
        if barcode and ("name" in updates or "barcode" in updates):
            conn.execute(
                """
                INSERT INTO products (
                    barcode, found, name, brand, category, unit, image_url, updated_at
                )
                VALUES (?, 1, ?, ?, ?, ?, ?, ?)
                ON CONFLICT(barcode) DO UPDATE SET
                    found = 1,
                    name = excluded.name,
                    brand = excluded.brand,
                    category = excluded.category,
                    unit = excluded.unit,
                    image_url = COALESCE(products.image_url, excluded.image_url),
                    updated_at = excluded.updated_at
                """,
                (
                    barcode,
                    row["name"],
                    row["brand"],
                    row["category"],
                    row["unit"],
                    None,
                    utc_now_iso(),
                ),
            )
    return serialize_item(row)


@app.delete("/api/items/{item_id}")
def delete_item(item_id: int) -> dict[str, Any]:
    with db_session() as conn:
        cur = conn.execute("DELETE FROM items WHERE id = ?", (item_id,))
        if cur.rowcount == 0:
            raise HTTPException(status_code=404, detail="Item not found")
    return {"deleted": True, "id": item_id}


@app.post("/api/items/{item_id}/adjust")
def adjust_item(item_id: int, payload: ItemAdjustRequest) -> dict[str, Any]:
    with db_session() as conn:
        res = adjust_item_quantity(
            conn,
            item_id=item_id,
            delta=payload.delta,
            auto_add_to_shopping=payload.auto_add_to_shopping,
        )
    if res is None:
        raise HTTPException(status_code=404, detail="Item not found")
    return res


# ---------------------------------------------------------------------------
# Barcode / QR Lookup & Scan
# ---------------------------------------------------------------------------


import re as _re


@app.get("/api/lookup/{barcode}", response_model=ProductLookupResponse)
async def lookup_product(barcode: str) -> ProductLookupResponse:
    if not _re.fullmatch(r"[0-9A-Za-z-]{1,64}", barcode):
        raise HTTPException(status_code=400, detail="invalid barcode")
    with db_session() as conn:
        data = await lookup_barcode(conn, barcode)
    return ProductLookupResponse(**data)


@app.post("/api/scan")
async def scan_code(payload: ScanRequest) -> dict[str, Any]:
    code = payload.code.strip()
    upper = code.upper()

    if upper == "FRIDGE:MODE:IN":
        return {"action": "mode_change", "mode": "in", "message": "Modus: Einlagern"}
    if upper == "FRIDGE:MODE:OUT":
        return {"action": "mode_change", "mode": "out", "message": "Modus: Entnehmen"}

    if payload.mode == "in":
        if not _re.fullmatch(r"[0-9A-Za-z-]{1,64}", code):
            raise HTTPException(status_code=400, detail="invalid barcode")
        expiry_date = (payload.expiry_date or "").strip() or None
        with db_session() as conn:
            existing = conn.execute(
                """
                SELECT * FROM items
                WHERE barcode = ? AND (expiry_date IS ? OR (expiry_date = '' AND ? IS NULL))
                ORDER BY id ASC LIMIT 1
                """,
                (code, expiry_date, expiry_date),
            ).fetchone()

            if existing is not None:
                now = utc_now_iso()
                new_qty = existing["quantity"] + payload.quantity
                conn.execute(
                    "UPDATE items SET quantity = ?, updated_at = ? WHERE id = ?",
                    (new_qty, now, existing["id"]),
                )
                row = conn.execute("SELECT * FROM items WHERE id = ?", (existing["id"],)).fetchone()
                return {"action": "incremented", "item": serialize_item(row)}

        name = payload.name
        brand = None
        category = None
        unit = "Stk"
        if not name:
            # Do not hold a SQLite connection while performing an outbound HTTP
            # lookup (which can block for seconds and exhaust the pool).
            with db_session() as conn:
                product = await lookup_barcode(conn, code)
            if product.get("found") and product.get("name"):
                name = product["name"]
                brand = product.get("brand")
                category = product.get("category")
                unit = product.get("unit") or "Stk"
            else:
                name = f"Artikel {code}"

        if not category:
            category = categorize_item(name)

        now = utc_now_iso()
        with db_session() as conn:
            cur = conn.execute(
                """
                INSERT INTO items (
                    barcode, name, brand, category, quantity, unit,
                    expiry_date, location, created_at, updated_at
                )
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                (
                    code,
                    name,
                    brand,
                    category,
                    payload.quantity,
                    unit,
                    expiry_date,
                    payload.location,
                    now,
                    now,
                ),
            )
            row = conn.execute("SELECT * FROM items WHERE id = ?", (cur.lastrowid,)).fetchone()
            return {"action": "created", "item": serialize_item(row)}

    # mode == "out" (FEFO)
    with db_session() as conn:
        rows = conn.execute(
            """
            SELECT * FROM items
            WHERE barcode = ? AND quantity > 0
            ORDER BY
                CASE WHEN expiry_date IS NULL OR expiry_date = '' THEN 1 ELSE 0 END ASC,
                expiry_date ASC,
                id ASC
            """,
            (code,),
        ).fetchall()

        if not rows:
            raise HTTPException(status_code=404, detail=f"No inventory item found for barcode {code}")

        remaining_to_take = payload.quantity
        last_item = None
        removed_ids: list[int] = []
        shopping_item = None

        for row in rows:
            if remaining_to_take <= 0:
                break
            take = min(row["quantity"], remaining_to_take)
            remaining_to_take -= take
            res = adjust_item_quantity(
                conn,
                item_id=row["id"],
                delta=-take,
                auto_add_to_shopping=payload.auto_add_to_shopping,
            )
            if res:
                if res["shopping_item"]:
                    shopping_item = res["shopping_item"]
                if res["deleted"]:
                    removed_ids.append(row["id"])
                else:
                    last_item = res["item"]

        return {
            "action": "removed" if removed_ids and last_item is None else "decremented",
            "item": last_item,
            "removed_ids": removed_ids,
            "shopping_item": shopping_item,
        }


# ---------------------------------------------------------------------------
# Shopping List
# ---------------------------------------------------------------------------


@app.get("/api/shopping")
def list_shopping() -> list[dict[str, Any]]:
    with db_session() as conn:
        rows = conn.execute(
            "SELECT * FROM shopping_items ORDER BY checked ASC, id DESC"
        ).fetchall()
    return [serialize_shopping_item(r) for r in rows]


@app.post("/api/shopping", status_code=status.HTTP_201_CREATED)
def create_shopping_item(payload: ShoppingItemCreate) -> dict[str, Any]:
    now = utc_now_iso()
    category = payload.category or categorize_item(payload.name)
    with db_session() as conn:
        cur = conn.execute(
            """
            INSERT INTO shopping_items (name, barcode, quantity, unit, category, checked, notes, created_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            """,
            (
                payload.name.strip(),
                payload.barcode,
                payload.quantity,
                payload.unit,
                category,
                1 if payload.checked else 0,
                payload.notes,
                now,
            ),
        )
        row = conn.execute("SELECT * FROM shopping_items WHERE id = ?", (cur.lastrowid,)).fetchone()
    return serialize_shopping_item(row)


@app.put("/api/shopping/{item_id}")
def update_shopping_item(item_id: int, payload: ShoppingItemUpdate) -> dict[str, Any]:
    updates = {
        key: value
        for key, value in payload.model_dump(exclude_unset=True).items()
        if value is not None or key in NULLABLE_SHOPPING_FIELDS
    }
    if "checked" in updates:
        updates["checked"] = 1 if updates["checked"] else 0

    if not updates:
        with db_session() as conn:
            row = conn.execute("SELECT * FROM shopping_items WHERE id = ?", (item_id,)).fetchone()
            if row is None:
                raise HTTPException(status_code=404, detail="Shopping item not found")
            return serialize_shopping_item(row)

    set_clause = ", ".join(f"{col} = ?" for col in updates.keys())
    params = list(updates.values()) + [item_id]
    with db_session() as conn:
        cur = conn.execute(f"UPDATE shopping_items SET {set_clause} WHERE id = ?", params)
        if cur.rowcount == 0:
            raise HTTPException(status_code=404, detail="Shopping item not found")
        row = conn.execute("SELECT * FROM shopping_items WHERE id = ?", (item_id,)).fetchone()
    return serialize_shopping_item(row)


@app.delete("/api/shopping/{item_id}")
def delete_shopping_item(item_id: int) -> dict[str, Any]:
    with db_session() as conn:
        cur = conn.execute("DELETE FROM shopping_items WHERE id = ?", (item_id,))
        if cur.rowcount == 0:
            raise HTTPException(status_code=404, detail="Shopping item not found")
    return {"deleted": True, "id": item_id}


@app.post("/api/shopping/checkout")
def checkout_shopping(payload: Optional[ShoppingCheckoutRequest] = None) -> dict[str, Any]:
    req = payload or ShoppingCheckoutRequest()
    now = utc_now_iso()
    moved_items: list[dict[str, Any]] = []
    receipt_id: Optional[int] = None

    with db_session() as conn:
        checked_rows = conn.execute(
            "SELECT * FROM shopping_items WHERE checked = 1 ORDER BY id ASC"
        ).fetchall()

        for srow in checked_rows:
            # Merge into an existing no-expiry inventory item with matching
            # barcode/name/location so checkout never creates duplicate stock rows.
            existing = None
            if srow["barcode"]:
                existing = conn.execute(
                    """
                    SELECT * FROM items
                    WHERE barcode = ? AND LOWER(TRIM(name)) = LOWER(TRIM(?))
                      AND location = ? AND (expiry_date IS NULL OR expiry_date = '')
                    ORDER BY id ASC LIMIT 1
                    """,
                    (srow["barcode"], srow["name"], req.location),
                ).fetchone()
            else:
                existing = conn.execute(
                    """
                    SELECT * FROM items
                    WHERE (barcode IS NULL OR barcode = '') AND LOWER(TRIM(name)) = LOWER(TRIM(?))
                      AND location = ? AND (expiry_date IS NULL OR expiry_date = '')
                    ORDER BY id ASC LIMIT 1
                    """,
                    (srow["name"], req.location),
                ).fetchone()

            if existing is not None:
                conn.execute(
                    "UPDATE items SET quantity = ?, updated_at = ? WHERE id = ?",
                    (existing["quantity"] + srow["quantity"], now, existing["id"]),
                )
                inv_row = conn.execute(
                    "SELECT * FROM items WHERE id = ?", (existing["id"],)
                ).fetchone()
            else:
                cur = conn.execute(
                    """
                    INSERT INTO items (
                        barcode, name, category, quantity, unit, location, notes, created_at, updated_at
                    )
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    (
                        srow["barcode"],
                        srow["name"],
                        srow["category"] or categorize_item(srow["name"]),
                        srow["quantity"],
                        srow["unit"],
                        req.location,
                        srow["notes"],
                        now,
                        now,
                    ),
                )
                inv_row = conn.execute(
                    "SELECT * FROM items WHERE id = ?", (cur.lastrowid,)
                ).fetchone()
            moved_items.append(serialize_item(inv_row))

        if checked_rows and (req.store is not None or req.total_cents is not None):
            cur = conn.execute(
                """
                INSERT INTO receipts (store, receipt_date, total_cents, created_at)
                VALUES (?, ?, ?, ?)
                """,
                (
                    req.store or "Einkauf",
                    date.today().isoformat(),
                    req.total_cents or 0,
                    now,
                ),
            )
            receipt_id = cur.lastrowid
            receipt_rows = [
                (
                    receipt_id,
                    srow["name"],
                    srow["category"] or categorize_item(srow["name"]),
                    srow["quantity"],
                )
                for srow in checked_rows
            ]
            # Distribute the receipt total across its items when no line prices
            # were supplied, so /api/stats/spending by_category is populated.
            line_prices = [0] * len(receipt_rows)
            total_cents = req.total_cents or 0
            if total_cents > 0 and receipt_rows:
                weights = [row[3] for row in receipt_rows]
                weight_sum = sum(weights) or len(receipt_rows)
                allocated = 0
                for idx, weight in enumerate(weights):
                    if idx == len(receipt_rows) - 1:
                        price = total_cents - allocated
                    else:
                        price = int(round(total_cents * weight / weight_sum))
                        price = min(price, total_cents - allocated)
                    line_prices[idx] = max(0, price)
                    allocated += line_prices[idx]
            for row, price in zip(receipt_rows, line_prices):
                conn.execute(
                    """
                    INSERT INTO receipt_items (receipt_id, name, category, quantity, price_cents)
                    VALUES (?, ?, ?, ?, ?)
                    """,
                    (*row, price),
                )

        conn.execute("DELETE FROM shopping_items WHERE checked = 1")

    return {
        "moved_count": len(moved_items),
        "items": moved_items,
        "receipt_id": receipt_id,
    }


# ---------------------------------------------------------------------------
# Recipes
# ---------------------------------------------------------------------------


@app.get("/api/recipes")
def list_recipes(sort: Optional[str] = Query(default=None)) -> list[dict[str, Any]]:
    with db_session() as conn:
        return fetch_recipes_with_stock(conn, sort=sort)


@app.post("/api/recipes/import")
async def import_recipe(payload: RecipeImportRequest) -> dict[str, Any]:
    try:
        parsed = await import_recipe_from_url(payload.url)
    except urllib.error.HTTPError as exc:
        raise HTTPException(status_code=400, detail=f"Could not fetch URL (HTTP {exc.code})") from exc
    except (urllib.error.URLError, TimeoutError, OSError) as exc:
        raise HTTPException(status_code=400, detail="Could not fetch URL") from exc
    except ValueError as exc:
        raise HTTPException(status_code=422, detail="Could not fetch URL") from exc

    if not payload.save:
        return parsed

    with db_session() as conn:
        recipe_id = _insert_recipe(conn, parsed)
        row = _get_recipe_or_404(conn, recipe_id)
        return serialize_recipe_row(conn, row)


def _update_import_job(
    job_id: int,
    *,
    status_value: str,
    recipe_id: Optional[int] = None,
    recipe_name: Optional[str] = None,
    error: Optional[str] = None,
) -> None:
    with db_session() as conn:
        conn.execute(
            """
            UPDATE import_jobs
            SET status = ?, recipe_id = ?, recipe_name = ?, error = ?, updated_at = ?
            WHERE id = ?
            """,
            (status_value, recipe_id, recipe_name, error, utc_now_iso(), job_id),
        )


def _run_import_job(job_id: int, url: str, source_type: str) -> None:
    """Background worker: extract recipe and record the outcome on import_jobs."""
    del source_type
    _update_import_job(job_id, status_value="processing")
    try:
        parsed = asyncio.run(import_recipe_from_any_url(url))
        with db_session() as conn:
            recipe_id = _insert_recipe(conn, parsed)
        _update_import_job(
            job_id,
            status_value="done",
            recipe_id=recipe_id,
            recipe_name=parsed.get("name"),
        )
    except urllib.error.HTTPError as exc:
        _update_import_job(job_id, status_value="failed", error=f"HTTP {exc.code}")
    except Exception as exc:
        import logging
        logging.exception("recipe import job %s failed", job_id)
        _update_import_job(job_id, status_value="failed", error="Import failed")


@app.post("/api/recipes/import-async", status_code=status.HTTP_202_ACCEPTED)
def import_recipe_async(payload: RecipeImportRequest, background_tasks: BackgroundTasks) -> dict[str, Any]:
    url = payload.url.strip()
    from services import _is_instagram_url

    source_type = "instagram" if _is_instagram_url(url) else "web"
    now = utc_now_iso()
    with db_session() as conn:
        active = conn.execute(
            "SELECT COUNT(*) FROM import_jobs WHERE status IN ('pending', 'processing')"
        ).fetchone()[0]
        if active >= 5:
            raise HTTPException(
                status_code=429, detail="Too many active recipe import jobs"
            )
        cur = conn.execute(
            """
            INSERT INTO import_jobs (url, status, source_type, created_at, updated_at)
            VALUES (?, 'pending', ?, ?, ?)
            """,
            (url, source_type, now, now),
        )
        job_id = int(cur.lastrowid)
    background_tasks.add_task(_run_import_job, job_id, url, source_type)
    return {"job_id": job_id, "status": "pending", "url": url}


@app.get("/api/recipes/import-jobs")
def list_import_jobs() -> list[dict[str, Any]]:
    with db_session() as conn:
        rows = conn.execute(
            "SELECT * FROM import_jobs ORDER BY id DESC LIMIT 20"
        ).fetchall()
    return [dict(r) for r in rows]


@app.get("/api/recipes/import-jobs/{job_id}")
def get_import_job(job_id: int) -> dict[str, Any]:
    with db_session() as conn:
        row = conn.execute(
            "SELECT * FROM import_jobs WHERE id = ?", (job_id,)
        ).fetchone()
    if row is None:
        raise HTTPException(status_code=404, detail="Import job not found")
    return dict(row)


@app.post("/api/recipes/parse-text")
def parse_recipe_text(payload: RecipeTextParseRequest) -> dict[str, Any]:
    try:
        return parse_recipe_from_text(payload.raw_text)
    except ValueError as exc:
        raise HTTPException(status_code=422, detail=str(exc)) from exc


@app.post("/api/recipes", status_code=status.HTTP_201_CREATED)
def create_recipe(payload: RecipeCreate) -> dict[str, Any]:
    with db_session() as conn:
        recipe_id = _insert_recipe(conn, payload)
        row = _get_recipe_or_404(conn, recipe_id)
        return serialize_recipe_row(conn, row)


@app.get("/api/recipes/{recipe_id}")
def get_recipe(recipe_id: int) -> dict[str, Any]:
    with db_session() as conn:
        row = _get_recipe_or_404(conn, recipe_id)
        result = serialize_recipe_row(conn, row)
        inv_names = [
            r["name"]
            for r in conn.execute("SELECT name FROM items WHERE quantity > 0").fetchall()
        ]
        in_stock = 0
        for ing in result["ingredients"]:
            matched = any(
                ingredient_matches_stock(ing["name"], inv_name) for inv_name in inv_names
            )
            ing["in_stock"] = matched
            if matched:
                in_stock += 1
        total = len(result["ingredients"])
        result["match_percent"] = round((in_stock / total) * 100) if total else 0
        result["missing_count"] = total - in_stock
        return result


@app.put("/api/recipes/{recipe_id}")
def update_recipe(recipe_id: int, payload: RecipeUpdate) -> dict[str, Any]:
    updates = payload.model_dump(exclude_unset=True)
    ingredients = updates.pop("ingredients", None)
    steps = updates.pop("steps", None)
    tags = updates.pop("tags", None)
    if steps is not None:
        updates["steps_json"] = json.dumps([str(s).strip() for s in steps if str(s).strip()])
    if tags is not None:
        updates["tags_json"] = json.dumps([str(t).strip() for t in tags if str(t).strip()])

    with db_session() as conn:
        _get_recipe_or_404(conn, recipe_id)
        if updates:
            set_clause = ", ".join(f"{col} = ?" for col in updates.keys())
            params = list(updates.values()) + [recipe_id]
            conn.execute(f"UPDATE recipes SET {set_clause} WHERE id = ?", params)

        if ingredients is not None:
            conn.execute("DELETE FROM recipe_ingredients WHERE recipe_id = ?", (recipe_id,))
            for ing in ingredients:
                conn.execute(
                    "INSERT INTO recipe_ingredients (recipe_id, name, quantity, unit) VALUES (?, ?, ?, ?)",
                    (recipe_id, ing["name"].strip(), ing["quantity"], ing["unit"]),
                )

        row = _get_recipe_or_404(conn, recipe_id)
        return serialize_recipe_row(conn, row)


@app.delete("/api/recipes/{recipe_id}")
def delete_recipe(recipe_id: int) -> dict[str, Any]:
    with db_session() as conn:
        cur = conn.execute("DELETE FROM recipes WHERE id = ?", (recipe_id,))
        if cur.rowcount == 0:
            raise HTTPException(status_code=404, detail="Recipe not found")
    return {"deleted": True, "id": recipe_id}


def _scaled_ingredients(conn, row, servings: Optional[int]) -> list[dict[str, Any]]:
    base = float(row["servings"]) if row["servings"] else 1.0
    factor = (float(servings) / base) if servings else 1.0
    ing_rows = conn.execute(
        "SELECT name, quantity, unit FROM recipe_ingredients WHERE recipe_id = ? ORDER BY id ASC",
        (row["id"],),
    ).fetchall()
    return [
        {
            "name": ing["name"],
            "quantity": float(ing["quantity"]) * factor,
            "unit": ing["unit"],
        }
        for ing in ing_rows
    ]


@app.post("/api/recipes/{recipe_id}/add-missing")
def add_missing_recipe_ingredients(
    recipe_id: int, payload: Optional[RecipeServingsRequest] = None
) -> dict[str, Any]:
    with db_session() as conn:
        row = _get_recipe_or_404(conn, recipe_id)
        servings = (payload.servings if payload else None) or row["servings"]
        scaled = _scaled_ingredients(conn, row, servings)
        inv_names = [
            r["name"]
            for r in conn.execute("SELECT name FROM items WHERE quantity > 0").fetchall()
        ]

        added: list[dict[str, Any]] = []
        for ing in scaled:
            in_stock = any(
                ingredient_matches_stock(ing["name"], inv_name) for inv_name in inv_names
            )
            if not in_stock:
                qty = ing["quantity"]
                shopping_qty = max(1, int(round(qty)))
                s_item = add_to_shopping_list(
                    conn,
                    name=ing["name"],
                    quantity=shopping_qty,
                    unit=ing["unit"],
                    category=categorize_item(ing["name"]),
                )
                added.append(s_item)

    return {"added_count": len(added), "items": added, "servings": servings}


@app.post("/api/recipes/{recipe_id}/cook")
def cook_recipe(recipe_id: int, payload: Optional[RecipeServingsRequest] = None) -> dict[str, Any]:
    with db_session() as conn:
        row = _get_recipe_or_404(conn, recipe_id)
        servings = (payload.servings if payload else None) or row["servings"]
        scaled = _scaled_ingredients(conn, row, servings)
        inv_rows = conn.execute(
            """
            SELECT * FROM items
            WHERE quantity > 0
            ORDER BY
                CASE WHEN expiry_date IS NULL OR expiry_date = '' THEN 1 ELSE 0 END ASC,
                expiry_date ASC,
                id ASC
            """
        ).fetchall()
        # Track the remaining quantity of each inventory row during this cook run
        # so a second ingredient matching the same row cannot over-decrement or
        # try to adjust an already-deleted row.
        remaining_qty: dict[int, int] = {r["id"]: int(r["quantity"]) for r in inv_rows}
        snapshot_by_id: dict[int, Any] = {r["id"]: r for r in inv_rows}

        decremented: list[str] = []
        for ing in scaled:
            # Deduct the scaled ingredient quantity when inventory units are
            # compatible with the recipe unit; otherwise deduct 1 unit.
            candidates = [
                r for r in inv_rows
                if remaining_qty.get(r["id"], 0) > 0
                and ingredient_matches_stock(ing["name"], r["name"])
            ]
            units_match = bool(candidates) and all(
                (r["unit"] or "Stk").lower() == ing["unit"].lower() for r in candidates
            )
            needed = max(1, int(round(ing["quantity"]))) if units_match else 1
            to_deduct = needed
            for match_row in inv_rows:
                if to_deduct <= 0:
                    break
                available = remaining_qty.get(match_row["id"], 0)
                if available <= 0 or not ingredient_matches_stock(ing["name"], match_row["name"]):
                    continue
                take = min(available, to_deduct)
                adjust_item_quantity(
                    conn,
                    item_id=match_row["id"],
                    delta=-take,
                    auto_add_to_shopping=False,
                    defer_restock=True,
                )
                remaining_qty[match_row["id"]] -= take
                to_deduct -= take
                decremented.append(match_row["name"])

        # Apply min_quantity auto-restock once, after all ingredient deductions,
        # for items whose current stock actually fell below their threshold.
        # Rows deleted during cooking still need a restock check from their snapshot.
        for snapshot in snapshot_by_id.values():
            if get_min_quantity(conn, snapshot) <= 0:
                continue
            barcode = str(snapshot["barcode"] or "").strip()
            name = str(snapshot["name"] or "").strip()
            if barcode:
                total = conn.execute(
                    "SELECT COALESCE(SUM(quantity), 0) FROM items WHERE barcode = ? AND barcode != ''",
                    (barcode,),
                ).fetchone()[0]
            else:
                total = conn.execute(
                    "SELECT COALESCE(SUM(quantity), 0) FROM items "
                    "WHERE LOWER(TRIM(name)) = LOWER(TRIM(?))",
                    (name,),
                ).fetchone()[0]
            if total < get_min_quantity(conn, snapshot):
                check_and_auto_restock(conn, snapshot)

    return {"cooked": row["name"], "decremented_items": decremented, "servings": servings}


# ---------------------------------------------------------------------------
# Meal Plan (Essensplan)
# ---------------------------------------------------------------------------


def _meal_plan_query(conn, start: Optional[str] = None, end: Optional[str] = None):
    clauses: list[str] = []
    params: list[Any] = []
    if start:
        clauses.append("plan_date >= ?")
        params.append(start)
    if end:
        clauses.append("plan_date <= ?")
        params.append(end)
    where_sql = f"WHERE {' AND '.join(clauses)}" if clauses else ""
    rows = conn.execute(
        f"SELECT * FROM meal_plans {where_sql} ORDER BY plan_date ASC, id ASC", params
    ).fetchall()
    entries = [_serialize_meal_plan(conn, r) for r in rows]
    entries.sort(
        key=lambda e: (
            e["plan_date"],
            MEAL_TYPE_ORDER.get(e["meal_type"], 99),
            e["id"],
        )
    )
    return entries


@app.get("/api/meal-plan")
def list_meal_plan(
    start: Optional[str] = Query(default=None),
    end: Optional[str] = Query(default=None),
) -> list[dict[str, Any]]:
    with db_session() as conn:
        return _meal_plan_query(conn, start, end)


@app.post("/api/meal-plan", status_code=status.HTTP_201_CREATED)
def create_meal_plan(payload: MealPlanCreate) -> dict[str, Any]:
    with db_session() as conn:
        if payload.recipe_id is not None:
            _get_recipe_or_404(conn, payload.recipe_id)
        cur = conn.execute(
            """
            INSERT INTO meal_plans (
                plan_date, meal_type, recipe_id, custom_title, servings, notes, created_at
            )
            VALUES (?, ?, ?, ?, ?, ?, ?)
            """,
            (
                payload.plan_date,
                payload.meal_type,
                payload.recipe_id,
                payload.custom_title,
                payload.servings,
                payload.notes,
                utc_now_iso(),
            ),
        )
        row = conn.execute("SELECT * FROM meal_plans WHERE id = ?", (cur.lastrowid,)).fetchone()
        return _serialize_meal_plan(conn, row)


@app.put("/api/meal-plan/{entry_id}")
def update_meal_plan(entry_id: int, payload: MealPlanUpdate) -> dict[str, Any]:
    updates = payload.model_dump(exclude_unset=True)
    with db_session() as conn:
        exists = conn.execute("SELECT id FROM meal_plans WHERE id = ?", (entry_id,)).fetchone()
        if exists is None:
            raise HTTPException(status_code=404, detail="Meal plan entry not found")
        if updates.get("recipe_id") is not None:
            _get_recipe_or_404(conn, updates["recipe_id"])

        if updates:
            set_clause = ", ".join(f"{col} = ?" for col in updates.keys())
            params = list(updates.values()) + [entry_id]
            conn.execute(f"UPDATE meal_plans SET {set_clause} WHERE id = ?", params)
        row = conn.execute("SELECT * FROM meal_plans WHERE id = ?", (entry_id,)).fetchone()
        return _serialize_meal_plan(conn, row)


@app.delete("/api/meal-plan/{entry_id}")
def delete_meal_plan(entry_id: int) -> dict[str, Any]:
    with db_session() as conn:
        cur = conn.execute("DELETE FROM meal_plans WHERE id = ?", (entry_id,))
        if cur.rowcount == 0:
            raise HTTPException(status_code=404, detail="Meal plan entry not found")
    return {"deleted": True, "id": entry_id}


@app.post("/api/meal-plan/to-shopping")
def meal_plan_to_shopping(payload: MealPlanToShoppingRequest) -> dict[str, Any]:
    with db_session() as conn:
        entries = conn.execute(
            """
            SELECT * FROM meal_plans
            WHERE plan_date >= ? AND plan_date <= ? AND recipe_id IS NOT NULL
            ORDER BY plan_date ASC, id ASC
            """,
            (payload.start, payload.end),
        ).fetchall()
        inv_names = [
            r["name"].lower()
            for r in conn.execute("SELECT name FROM items WHERE quantity > 0").fetchall()
        ]
        # Aggregate missing ingredients across all planned entries before rounding.
        aggregated: dict[
            tuple[str, str], dict[str, Any]
        ] = {}
        for entry in entries:
            recipe = conn.execute(
                "SELECT * FROM recipes WHERE id = ?", (entry["recipe_id"],)
            ).fetchone()
            if recipe is None:
                continue
            base = float(recipe["servings"]) if recipe["servings"] else 1.0
            factor = float(entry["servings"]) / base
            ing_rows = conn.execute(
                "SELECT name, quantity, unit FROM recipe_ingredients WHERE recipe_id = ? ORDER BY id ASC",
                (recipe["id"],),
            ).fetchall()
            for ing in ing_rows:
                ing_lower = ing["name"].lower()
                in_stock = any(
                    (ing_lower in inv_name) or (len(inv_name) >= 3 and inv_name in ing_lower)
                    for inv_name in inv_names
                )
                if in_stock:
                    continue
                key = (ing["name"].lower().strip(), (ing["unit"] or "").lower().strip())
                bucket = aggregated.get(key)
                if bucket is None:
                    bucket = {
                        "name": ing["name"].strip(),
                        "unit": ing["unit"] or "Stk",
                        "total_qty": 0.0,
                    }
                    aggregated[key] = bucket
                bucket["total_qty"] += float(ing["quantity"]) * factor

        added: list[dict[str, Any]] = []
        for bucket in aggregated.values():
            s_item = add_to_shopping_list(
                conn,
                name=bucket["name"],
                quantity=max(1, int(round(bucket["total_qty"]))),
                unit=bucket["unit"],
                category=categorize_item(bucket["name"]),
            )
            added.append(s_item)
    return {"added": len(added), "items": added}


# ---------------------------------------------------------------------------
# Receipts & Cost Tracking
# ---------------------------------------------------------------------------


@app.post("/api/receipts/parse")
def parse_receipt(payload: ReceiptParseRequest) -> dict[str, Any]:
    return parse_german_receipt(payload.raw_text)


@app.get("/api/receipts")
def list_receipts(month: Optional[str] = Query(default=None)) -> list[dict[str, Any]]:
    with db_session() as conn:
        if month:
            rows = conn.execute(
                "SELECT * FROM receipts WHERE receipt_date LIKE ? ORDER BY receipt_date DESC, id DESC",
                (f"{month.strip()}%",),
            ).fetchall()
        else:
            rows = conn.execute(
                "SELECT * FROM receipts ORDER BY receipt_date DESC, id DESC"
            ).fetchall()

        result: list[dict[str, Any]] = []
        for row in rows:
            item_rows = conn.execute(
                "SELECT * FROM receipt_items WHERE receipt_id = ? ORDER BY id ASC",
                (row["id"],),
            ).fetchall()
            d = dict(row)
            d["items"] = [dict(ir) for ir in item_rows]
            result.append(d)
    return result


@app.post("/api/receipts", status_code=status.HTTP_201_CREATED)
def create_receipt(payload: ReceiptCreate) -> dict[str, Any]:
    now = utc_now_iso()
    receipt_date = payload.receipt_date or date.today().isoformat()
    total_cents = (
        payload.total_cents
        if payload.total_cents is not None
        else sum(it.price_cents for it in payload.items)
    )

    with db_session() as conn:
        cur = conn.execute(
            """
            INSERT INTO receipts (store, receipt_date, total_cents, raw_text, created_at)
            VALUES (?, ?, ?, ?, ?)
            """,
            (payload.store, receipt_date, total_cents, payload.raw_text, now),
        )
        receipt_id = cur.lastrowid

        for it in payload.items:
            cat = it.category or categorize_item(it.name)
            conn.execute(
                """
                INSERT INTO receipt_items (receipt_id, name, category, quantity, price_cents)
                VALUES (?, ?, ?, ?, ?)
                """,
                (receipt_id, it.name.strip(), cat, it.quantity, it.price_cents),
            )
            if payload.add_to_inventory:
                conn.execute(
                    """
                    INSERT INTO items (
                        name, category, quantity, unit, location, price_cents, created_at, updated_at
                    )
                    VALUES (?, ?, ?, 'Stk', ?, ?, ?, ?)
                    """,
                    (
                        it.name.strip(),
                        cat,
                        it.quantity,
                        payload.location,
                        it.price_cents,
                        now,
                        now,
                    ),
                )

        row = conn.execute("SELECT * FROM receipts WHERE id = ?", (receipt_id,)).fetchone()
        item_rows = conn.execute(
            "SELECT * FROM receipt_items WHERE receipt_id = ? ORDER BY id ASC",
            (receipt_id,),
        ).fetchall()

    res = dict(row)
    res["items"] = [dict(ir) for ir in item_rows]
    return res


@app.put("/api/receipts/{receipt_id}")
def update_receipt(receipt_id: int, payload: ReceiptUpdate) -> dict[str, Any]:
    updates = {
        key: value
        for key, value in payload.model_dump(exclude_unset=True).items()
        if key != "items"
    }
    items = payload.items
    with db_session() as conn:
        row = conn.execute("SELECT * FROM receipts WHERE id = ?", (receipt_id,)).fetchone()
        if row is None:
            raise HTTPException(status_code=404, detail="Receipt not found")
        if updates:
            set_clause = ", ".join(f"{col} = ?" for col in updates.keys())
            conn.execute(
                f"UPDATE receipts SET {set_clause} WHERE id = ?",
                [*updates.values(), receipt_id],
            )
        if items is not None:
            conn.execute("DELETE FROM receipt_items WHERE receipt_id = ?", (receipt_id,))
            for it in items:
                cat = it.category or categorize_item(it.name)
                conn.execute(
                    """
                    INSERT INTO receipt_items (receipt_id, name, category, quantity, price_cents)
                    VALUES (?, ?, ?, ?, ?)
                    """,
                    (receipt_id, it.name.strip(), cat, it.quantity, it.price_cents),
                )
        row = conn.execute("SELECT * FROM receipts WHERE id = ?", (receipt_id,)).fetchone()
        item_rows = conn.execute(
            "SELECT * FROM receipt_items WHERE receipt_id = ? ORDER BY id ASC",
            (receipt_id,),
        ).fetchall()
    res = dict(row)
    res["items"] = [dict(ir) for ir in item_rows]
    return res


@app.delete("/api/receipts/{receipt_id}")
def delete_receipt(receipt_id: int) -> dict[str, Any]:
    with db_session() as conn:
        cur = conn.execute("DELETE FROM receipts WHERE id = ?", (receipt_id,))
        if cur.rowcount == 0:
            raise HTTPException(status_code=404, detail="Receipt not found")
    return {"deleted": True, "id": receipt_id}


@app.get("/api/export")
def export_data() -> dict[str, Any]:
    """Export all application data as a single JSON bundle (no credentials)."""
    with db_session() as conn:
        items = [dict(r) for r in conn.execute("SELECT * FROM items ORDER BY id ASC").fetchall()]
        shopping = [
            dict(r)
            for r in conn.execute("SELECT * FROM shopping_items ORDER BY id ASC").fetchall()
        ]
        recipes = [serialize_recipe_row(conn, r) for r in
                   conn.execute("SELECT * FROM recipes ORDER BY id ASC").fetchall()]
        meal_plan = [
            _serialize_meal_plan(conn, r)
            for r in conn.execute("SELECT * FROM meal_plans ORDER BY id ASC").fetchall()
        ]
        receipts = []
        for row in conn.execute("SELECT * FROM receipts ORDER BY id ASC").fetchall():
            d = dict(row)
            d["items"] = [
                dict(ir)
                for ir in conn.execute(
                    "SELECT * FROM receipt_items WHERE receipt_id = ? ORDER BY id ASC",
                    (row["id"],),
                ).fetchall()
            ]
            receipts.append(d)
    return {
        "exported_at": utc_now_iso(),
        "items": items,
        "shopping": shopping,
        "recipes": recipes,
        "meal_plan": meal_plan,
        "receipts": receipts,
    }


@app.get("/api/stats/spending")
def spending_stats(months: int = Query(default=6, ge=1, le=24)) -> dict[str, Any]:
    today = date.today()
    current_ym = today.strftime("%Y-%m")
    if today.month == 1:
        prev_ym = f"{today.year - 1}-12"
    else:
        prev_ym = f"{today.year}-{today.month - 1:02d}"

    with db_session() as conn:
        receipts = conn.execute("SELECT * FROM receipts").fetchall()
        receipt_items = conn.execute(
            """
            SELECT ri.*, r.receipt_date
            FROM receipt_items ri
            JOIN receipts r ON r.id = ri.receipt_id
            """
        ).fetchall()

    current_month_cents = sum(
        r["total_cents"] for r in receipts if r["receipt_date"].startswith(current_ym)
    )
    previous_month_cents = sum(
        r["total_cents"] for r in receipts if r["receipt_date"].startswith(prev_ym)
    )
    receipt_count = len(receipts)
    avg_receipt_cents = (
        round(sum(r["total_cents"] for r in receipts) / receipt_count)
        if receipt_count > 0
        else 0
    )

    by_category: dict[str, int] = {}
    for ri in receipt_items:
        cat = ri["category"] or "Sonstiges"
        by_category[cat] = by_category.get(cat, 0) + ri["price_cents"]

    by_store: dict[str, int] = {}
    by_month_map: dict[str, int] = {}
    for r in receipts:
        store = r["store"] or "Unbekannt"
        by_store[store] = by_store.get(store, 0) + r["total_cents"]
        ym = r["receipt_date"][:7]
        by_month_map[ym] = by_month_map.get(ym, 0) + r["total_cents"]

    # Build ordered last N months list
    by_month: list[dict[str, Any]] = []
    y, m = today.year, today.month
    month_keys: list[str] = []
    for _ in range(months):
        month_keys.append(f"{y}-{m:02d}")
        m -= 1
        if m == 0:
            m = 12
            y -= 1
    for ym in reversed(month_keys):
        by_month.append({"month": ym, "total_cents": by_month_map.get(ym, 0)})

    return {
        "current_month_cents": current_month_cents,
        "previous_month_cents": previous_month_cents,
        "receipt_count": receipt_count,
        "avg_receipt_cents": avg_receipt_cents,
        "by_category": by_category,
        "by_store": by_store,
        "by_month": by_month,
    }


# ---------------------------------------------------------------------------
# Static frontend mount (mounted last so /api/* always takes precedence)
# ---------------------------------------------------------------------------

_web_dir = Path(get_web_dir())
if _web_dir.is_dir():
    app.mount("/", StaticFiles(directory=str(_web_dir), html=True), name="web")


if __name__ == "__main__":
    import uvicorn

    uvicorn.run(app, host=get_host(), port=get_port())
