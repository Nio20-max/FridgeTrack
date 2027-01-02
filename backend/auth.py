"""Optional authentication for self-hosted FridgeTrack deployments.

There is no public hosted tier; every instance is self-hosted/local-only.

Modes (FRIDGETRACK_AUTH_MODE):
  off      - no auth, zero schema or behaviour changes (default, self-hosted)
  token    - single shared Bearer token on all /api/* except exempt paths
  accounts - opt-in, strictly self-hosted per-user accounts with isolated SQLite
             databases under <data_dir>/users/<user_id>/fridgetrack.db

Design trade-off for accounts mode: per-user DB files selected via a
ContextVar give complete data isolation without modifying ~40 existing SQL
handlers. The cost is one SQLite file per account (no cross-account queries;
backups must include the users/ tree). Sessions and user records live in the
central registry DB (FRIDGETRACK_DB_PATH).
"""

from __future__ import annotations

import hashlib
import hmac
import re
import secrets
import sqlite3
import threading
import time
from collections import OrderedDict, deque
from pathlib import Path
from typing import Any

from fastapi import APIRouter, HTTPException, Request, status
from fastapi.responses import JSONResponse
from pydantic import AliasChoices, BaseModel, Field

from config import (
    get_api_token,
    get_auth_mode,
    get_auth_origin,
    get_registration_enabled,
    get_session_ttl_seconds,
    get_db_path,
)
from db import (
    db_session,
    init_auth_db,
    init_db,
    reset_active_db_path,
    set_active_db_path,
    user_db_path,
    utc_now_iso,
)

USERNAME_RE = re.compile(r"^[A-Za-z0-9_.@-]{3,32}$")
MIN_PASSWORD_LENGTH = 10
# 2**16 with r=8 needs 64 MiB; OpenSSL's default 32 MiB scrypt maxmem must be
# raised explicitly (see _scrypt).
SCRYPT_N = 2**16
SCRYPT_R = 8
SCRYPT_P = 1
SCRYPT_MAXMEM = 256 * 1024 * 1024

# Paths reachable without authentication in token/accounts modes.
PUBLIC_API_PREFIXES = (
    "/api/health",
    "/api/app/latest",
    "/api/app/latest.apk",
    "/api/auth/register",
    "/api/auth/login",
    "/api/auth/config",
)

_auth_db_init_lock = threading.Lock()
_auth_db_initialized: set[str] = set()


def _auth_db_path() -> str:
    return get_db_path()


def _ensure_auth_db() -> str:
    """Idempotently ensure users/sessions tables exist in the central DB."""
    path = _auth_db_path()
    if path not in _auth_db_initialized:
        with _auth_db_init_lock:
            if path not in _auth_db_initialized:
                init_auth_db(path)
                _auth_db_initialized.add(path)
    return path

auth_router = APIRouter(prefix="/api/auth", tags=["auth"])

# Bounded in-memory rate limiting for login/register with separate buckets.
# Login is keyed by (client IP, normalized username) plus a higher per-IP cap,
# so one noisy IP cannot lock out every other user on the host. Registration
# uses its own higher, IP-keyed bucket. X-Forwarded-For is never trusted.
_RATE_LIMIT_MAX_ATTEMPTS = 10  # per (IP, username) login attempts / window
_LOGIN_IP_MAX_ATTEMPTS = 60  # total login attempts per IP / window
_REGISTER_MAX_ATTEMPTS = 20  # registration attempts per IP / window
_TOKEN_IP_MAX_ATTEMPTS = 30  # failed Bearer token checks per IP / window
_RATE_LIMIT_WINDOW_SECONDS = 60.0
_RATE_LIMIT_MAX_KEYS = 500
_rate_lock = threading.Lock()
_rate_attempts: OrderedDict[Any, deque[float]] = OrderedDict()


def _client_key(request: Request) -> str:
    return request.client.host if request.client else "unknown"


def _hit_rate_limit(key: Any, max_attempts: int, now: float) -> None:
    with _rate_lock:
        while _rate_attempts and len(_rate_attempts) >= _RATE_LIMIT_MAX_KEYS:
            _rate_attempts.popitem(last=False)
        attempts = _rate_attempts.setdefault(key, deque())
        cutoff = now - _RATE_LIMIT_WINDOW_SECONDS
        while attempts and attempts[0] <= cutoff:
            attempts.popleft()
        if len(attempts) >= max_attempts:
            raise HTTPException(
                status_code=status.HTTP_429_TOO_MANY_REQUESTS,
                detail="Too many attempts, please try again later",
            )
        attempts.append(now)
        _rate_attempts.move_to_end(key)


def _check_login_rate_limit(request: Request, username: str) -> None:
    ip = _client_key(request)
    now = time.monotonic()
    _hit_rate_limit(("login", ip, username.strip().lower()), _RATE_LIMIT_MAX_ATTEMPTS, now)
    _hit_rate_limit(("login-ip", ip), _LOGIN_IP_MAX_ATTEMPTS, now)


def _check_register_rate_limit(request: Request) -> None:
    _hit_rate_limit(
        ("register", _client_key(request)), _REGISTER_MAX_ATTEMPTS, time.monotonic()
    )


def _check_token_rate_limit(request: Request) -> None:
    """Bound failed Bearer token checks per client IP in token mode."""
    _hit_rate_limit(("token", _client_key(request)), _TOKEN_IP_MAX_ATTEMPTS, time.monotonic())


# Bound concurrent scrypt computations (~64 MiB each) to avoid OOM under
# simultaneous login/register/password-change bursts.
_SCRYPT_SEMAPHORE = threading.Semaphore(4)


def _scrypt(password: str, salt: bytes, n: int, r: int, p: int, dklen: int) -> bytes:
    with _SCRYPT_SEMAPHORE:
        return hashlib.scrypt(
            password.encode("utf-8"),
            salt=salt,
            n=n,
            r=r,
            p=p,
            dklen=dklen,
            maxmem=SCRYPT_MAXMEM,
        )


def hash_password(password: str) -> str:
    salt = secrets.token_bytes(16)
    dk = _scrypt(password, salt, SCRYPT_N, SCRYPT_R, SCRYPT_P, 32)
    return f"scrypt${SCRYPT_N}${SCRYPT_R}${SCRYPT_P}${salt.hex()}${dk.hex()}"


def verify_password(password: str, stored: str) -> bool:
    try:
        algo, n_s, r_s, p_s, salt_hex, dk_hex = stored.split("$")
        if algo != "scrypt":
            return False
        n, r, p = int(n_s), int(r_s), int(p_s)
        if (
            n <= 0
            or n > SCRYPT_N
            or n & (n - 1)
            or r != SCRYPT_R
            or p != SCRYPT_P
            or len(salt_hex) != 32
            or len(dk_hex) != 64
        ):
            return False
        salt = bytes.fromhex(salt_hex)
        expected = bytes.fromhex(dk_hex)
        actual = _scrypt(password, salt, n, r, p, len(expected))
        return hmac.compare_digest(actual, expected)
    except (ValueError, TypeError):
        return False


def _hash_token(token: str) -> str:
    return hashlib.sha256(token.encode("utf-8")).hexdigest()


def _validate_password(password: str) -> None:
    if (
        len(password) < MIN_PASSWORD_LENGTH
        or not any(c.isalpha() for c in password)
        or not any(c.isdigit() for c in password)
    ):
        raise HTTPException(
            status_code=status.HTTP_400_BAD_REQUEST,
            detail=f"Password must be at least {MIN_PASSWORD_LENGTH} characters and contain letters and digits",
        )


def _validate_username(username: str) -> str:
    normalized = username.strip().lower()
    if not USERNAME_RE.match(normalized):
        raise HTTPException(
            status_code=status.HTTP_400_BAD_REQUEST,
            detail="Username must be 3-32 characters (letters, digits, _, ., -, @)",
        )
    return normalized


def _extract_bearer(request: Request) -> str | None:
    header = request.headers.get("authorization", "")
    parts = header.split(None, 1)
    if len(parts) == 2 and parts[0].lower() == "bearer":
        token = parts[1].strip()
        return token or None
    return None


def _purge_expired_sessions(conn: sqlite3.Connection) -> None:
    """Opportunistically delete expired sessions during login/register."""
    conn.execute("DELETE FROM sessions WHERE expires_at <= ?", (time.time(),))


def _create_session(conn: sqlite3.Connection, user_id: str) -> tuple[str, float]:
    token = secrets.token_urlsafe(32)
    expires_at = time.time() + get_session_ttl_seconds()
    conn.execute(
        "INSERT INTO sessions (token_hash, user_id, expires_at, created_at) VALUES (?, ?, ?, ?)",
        (_hash_token(token), user_id, expires_at, utc_now_iso()),
    )
    conn.commit()
    return token, expires_at


def _lookup_session(token: str) -> str | None:
    """Return user_id for a valid, unexpired session token, else None."""
    token_hash = _hash_token(token)
    with db_session(_ensure_auth_db()) as conn:
        row = conn.execute(
            "SELECT user_id, expires_at FROM sessions WHERE token_hash = ?",
            (token_hash,),
        ).fetchone()
        if row is None:
            return None
        if row["expires_at"] <= time.time():
            conn.execute("DELETE FROM sessions WHERE token_hash = ?", (token_hash,))
            conn.commit()
            return None
        return str(row["user_id"])


def require_user(request: Request) -> str:
    """Authenticate a request in accounts mode via Bearer token and return user_id."""
    token = _extract_bearer(request)
    if not token:
        raise HTTPException(
            status_code=status.HTTP_401_UNAUTHORIZED,
            detail="Authentication required",
            headers={"WWW-Authenticate": "Bearer"},
        )
    user_id = _lookup_session(token)
    if user_id is None:
        raise HTTPException(
            status_code=status.HTTP_401_UNAUTHORIZED,
            detail="Invalid or expired session",
            headers={"WWW-Authenticate": "Bearer"},
        )
    return user_id


def _is_public_api_path(path: str) -> bool:
    return any(path == p or path.startswith(p + "/") for p in PUBLIC_API_PREFIXES)


class AuthMiddleware:
    """ASGI middleware enforcing token/accounts mode on /api/* routes.

    Authentication is Bearer-only: no session cookie is ever issued or accepted,
    so cross-site cookie CSRF has no surface. As defense in depth, state-changing
    requests carrying an Origin header must match the exact configured auth
    origin when one is set (and are rejected when no origin is configured).
    """

    def __init__(self, app: Any):
        self.app = app

    async def __call__(self, scope: dict[str, Any], receive: Any, send: Any) -> None:
        if scope.get("type") != "http":
            await self.app(scope, receive, send)
            return

        mode = get_auth_mode()
        if mode == "off":
            await self.app(scope, receive, send)
            return

        path = scope.get("path", "")
        if not path.startswith("/api/"):
            await self.app(scope, receive, send)
            return

        # Defense in depth: public account-auth endpoints issue/accept credentials
        # but were exempt from the Origin check below because they return early.
        # In accounts mode with a configured allowed origin, reject cross-origin
        # browser state-changing requests before the public-prefix bypass.
        # Non-browser clients (no Origin header) are unaffected.
        if mode == "accounts":
            allowed_origin = get_auth_origin()
            if (
                allowed_origin
                and scope.get("method", "").upper() not in ("GET", "HEAD", "OPTIONS")
                and path in ("/api/auth/register", "/api/auth/login")
            ):
                request = Request(scope, receive)
                origin = request.headers.get("origin")
                if origin is not None and origin.rstrip("/") != allowed_origin:
                    await self._forbidden(send)
                    return

        if _is_public_api_path(path):
            await self.app(scope, receive, send)
            return

        request = Request(scope, receive)
        if scope.get("method", "").upper() not in ("GET", "HEAD", "OPTIONS"):
            origin = request.headers.get("origin")
            if origin is not None:
                allowed_origin = get_auth_origin()
                if not allowed_origin or origin.rstrip("/") != allowed_origin:
                    await self._forbidden(send)
                    return

        if mode == "token":
            expected = get_api_token()
            provided = _extract_bearer(request)
            if not expected or provided is None or not hmac.compare_digest(provided, expected):
                try:
                    _check_token_rate_limit(request)
                except HTTPException:
                    await self._too_many_requests(send)
                    return
                await self._unauthorized(send)
                return
            await self.app(scope, receive, send)
            return

        # accounts mode (Bearer-only)
        token = _extract_bearer(request)
        user_id = _lookup_session(token) if token else None
        if user_id is None:
            await self._unauthorized(send)
            return
        db_token = set_active_db_path(user_db_path(Path(get_db_path()).parent, user_id))
        try:
            await self.app(scope, receive, send)
        finally:
            reset_active_db_path(db_token)

    @staticmethod
    async def _response(send: Any, status_code: int, body: bytes) -> None:
        await send(
            {
                "type": "http.response.start",
                "status": status_code,
                "headers": [
                    (b"content-type", b"application/json"),
                    (b"content-length", str(len(body)).encode()),
                    (b"www-authenticate", b"Bearer"),
                ],
            }
        )
        await send({"type": "http.response.body", "body": body})

    @classmethod
    async def _unauthorized(cls, send: Any) -> None:
        await cls._response(send, 401, b'{"detail":"Authentication required"}')

    @classmethod
    async def _forbidden(cls, send: Any) -> None:
        await cls._response(send, 403, b'{"detail":"Origin not allowed"}')

    @classmethod
    async def _too_many_requests(cls, send: Any) -> None:
        await cls._response(send, 429, b'{"detail":"Too many attempts, please try again later"}')


class RegisterRequest(BaseModel):
    username: str = Field(
        ...,
        min_length=1,
        max_length=64,
        validation_alias=AliasChoices("username", "email"),
    )
    password: str = Field(..., min_length=1, max_length=256)


class LoginRequest(BaseModel):
    username: str = Field(
        ...,
        min_length=1,
        max_length=64,
        validation_alias=AliasChoices("username", "email"),
    )
    password: str = Field(..., min_length=1, max_length=256)


def _session_response(token: str, expires_at: float) -> dict[str, Any]:
    return {
        "access_token": token,
        "token_type": "bearer",
        "expires_at": expires_at,
    }


@auth_router.get("/config")
def auth_config() -> dict[str, Any]:
    mode = get_auth_mode()
    return {
        "auth_required": mode != "off",
        "auth_mode": mode,
        "mode": mode,
        "registration_enabled": mode == "accounts" and get_registration_enabled(),
        "login_endpoint": "/api/auth/login" if mode == "accounts" else "",
    }


@auth_router.post("/register", status_code=status.HTTP_201_CREATED)
def register(payload: RegisterRequest, request: Request):
    if get_auth_mode() != "accounts":
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="Not found")
    if not get_registration_enabled():
        raise HTTPException(
            status_code=status.HTTP_403_FORBIDDEN, detail="Registration is disabled"
        )
    _check_register_rate_limit(request)
    username = _validate_username(payload.username)
    _validate_password(payload.password)
    user_id = secrets.token_urlsafe(16)
    now = utc_now_iso()
    db_path = user_db_path(Path(get_db_path()).parent, user_id)
    # Initialize this user's isolated application database BEFORE committing the
    # user/session rows so a failure cannot leave an orphan account behind.
    init_db(db_path)
    try:
        with db_session(_ensure_auth_db()) as conn:
            _purge_expired_sessions(conn)
            conn.execute(
                "INSERT INTO users (id, username, password_hash, created_at) VALUES (?, ?, ?, ?)",
                (user_id, username, hash_password(payload.password), now),
            )
            token, expires_at = _create_session(conn, user_id)
    except sqlite3.IntegrityError:
        # Compensating cleanup if another request won the username race.
        user_dir = Path(db_path).parent
        for suffix in ("", "-wal", "-shm"):
            Path(db_path + suffix).unlink(missing_ok=True)
        try:
            user_dir.rmdir()
        except OSError:
            pass
        raise HTTPException(
            status_code=status.HTTP_409_CONFLICT, detail="Username already exists"
        )
    response_data = {"user_id": user_id, "username": username}
    response_data.update(_session_response(token, expires_at))
    return JSONResponse(response_data, status_code=status.HTTP_201_CREATED)


@auth_router.post("/login")
def login(payload: LoginRequest, request: Request):
    if get_auth_mode() != "accounts":
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="Not found")
    username = payload.username.strip().lower()
    _check_login_rate_limit(request, username)
    with db_session(_ensure_auth_db()) as conn:
        row = conn.execute(
            "SELECT id, password_hash FROM users WHERE username = ?",
            (username,),
        ).fetchone()
    # Always run a hash verification to reduce timing differences between
    # existing and non-existing users, and return an identical error message.
    stored_hash = row["password_hash"] if row is not None else hash_password(payload.password)
    if row is None or not verify_password(payload.password, stored_hash):
        raise HTTPException(
            status_code=status.HTTP_401_UNAUTHORIZED, detail="Invalid username or password"
        )
    user_id = str(row["id"])
    db_path = user_db_path(Path(get_db_path()).parent, user_id)
    init_db(db_path)
    with db_session(_ensure_auth_db()) as conn:
        _purge_expired_sessions(conn)
        token, expires_at = _create_session(conn, user_id)
    return JSONResponse(_session_response(token, expires_at))


class PasswordChangeRequest(BaseModel):
    current_password: str = Field(..., min_length=1, max_length=256)
    new_password: str = Field(..., min_length=1, max_length=256)


@auth_router.put("/password")
def change_password(payload: PasswordChangeRequest, request: Request) -> dict[str, Any]:
    """Change the current account's password and revoke all other sessions."""
    if get_auth_mode() != "accounts":
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="Not found")
    user_id = require_user(request)
    current_token = _extract_bearer(request)
    _validate_password(payload.new_password)
    with db_session(_ensure_auth_db()) as conn:
        row = conn.execute(
            "SELECT password_hash FROM users WHERE id = ?", (user_id,)
        ).fetchone()
        if row is None:
            raise HTTPException(
                status_code=status.HTTP_401_UNAUTHORIZED, detail="Invalid or expired session"
            )
        if not verify_password(payload.current_password, row["password_hash"]):
            raise HTTPException(
                status_code=status.HTTP_400_BAD_REQUEST, detail="Current password is incorrect"
            )
        new_hash = hash_password(payload.new_password)
        conn.execute("UPDATE users SET password_hash = ? WHERE id = ?", (new_hash, user_id))
        conn.execute(
            "DELETE FROM sessions WHERE user_id = ? AND token_hash != ?",
            (user_id, _hash_token(current_token) if current_token else ""),
        )
        conn.commit()
    return {"status": "ok"}


@auth_router.get("/me")
def me(request: Request) -> dict[str, Any]:
    if get_auth_mode() != "accounts":
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="Not found")
    user_id = require_user(request)
    with db_session(_ensure_auth_db()) as conn:
        row = conn.execute(
            "SELECT id, username, created_at FROM users WHERE id = ?", (user_id,)
        ).fetchone()
    if row is None:
        raise HTTPException(
            status_code=status.HTTP_401_UNAUTHORIZED, detail="Invalid or expired session"
        )
    return {"user_id": row["id"], "username": row["username"], "created_at": row["created_at"]}


def _delete_user_data(data_dir: str | Path, user_id: str) -> bool:
    """Remove <data_dir>/users/<user_id>/fridgetrack.db (+ -wal/-shm) and its dir.

    Returns True if at least one file was removed. Missing files are not an error
    (e.g. a user whose DB was never initialized or already cleaned up).
    """
    db_path = Path(user_db_path(data_dir, user_id))
    user_dir = db_path.parent
    removed = False
    for suffix in ("", "-wal", "-shm", "-journal"):
        target = Path(str(db_path) + suffix)
        try:
            target.unlink()
            removed = True
        except FileNotFoundError:
            continue
    try:
        user_dir.rmdir()
    except OSError:
        # Directory may contain unrelated files; never delete recursively.
        pass
    return removed


@auth_router.delete("/me")
def delete_me(request: Request) -> JSONResponse:
    """Delete the authenticated account, all its sessions, and its isolated DB.

    Required for local data-deletion policies. All registry writes happen
    in a single transaction so sessions and the user row disappear together.
    """
    if get_auth_mode() != "accounts":
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="Not found")
    user_id = require_user(request)
    data_dir = Path(get_db_path()).parent
    user_db = user_db_path(data_dir, user_id)
    # Clear the per-request ContextVar override for the duration of cleanup and
    # always restore the middleware's token afterwards, so nothing in this
    # request can touch the deleted user's DB file again.
    context_token = set_active_db_path(None)
    try:
        with db_session(_ensure_auth_db()) as conn:
            conn.execute("DELETE FROM sessions WHERE user_id = ?", (user_id,))
            cur = conn.execute("DELETE FROM users WHERE id = ?", (user_id,))
            conn.commit()
            if cur.rowcount == 0:
                raise HTTPException(
                    status_code=status.HTTP_401_UNAUTHORIZED,
                    detail="Invalid or expired session",
                )
        deleted_db = _delete_user_data(data_dir, user_id)
    finally:
        reset_active_db_path(context_token)
    return JSONResponse({"status": "ok", "deleted": True, "user_id": user_id, "data_removed": deleted_db})


@auth_router.post("/logout")
def logout(request: Request) -> dict[str, Any]:
    if get_auth_mode() != "accounts":
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="Not found")
    token = _extract_bearer(request)
    if not token:
        raise HTTPException(
            status_code=status.HTTP_401_UNAUTHORIZED,
            detail="Authentication required",
            headers={"WWW-Authenticate": "Bearer"},
        )
    with db_session(_ensure_auth_db()) as conn:
        conn.execute("DELETE FROM sessions WHERE token_hash = ?", (_hash_token(token),))
        conn.commit()
    return JSONResponse({"status": "ok"})


@auth_router.delete("/sessions")
def logout_all_sessions(request: Request) -> JSONResponse:
    """Revoke every active session for the authenticated user (all devices)."""
    if get_auth_mode() != "accounts":
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="Not found")
    user_id = require_user(request)
    with db_session(_ensure_auth_db()) as conn:
        conn.execute("DELETE FROM sessions WHERE user_id = ?", (user_id,))
        conn.commit()
    return JSONResponse({"status": "ok"})


def init_auth_storage() -> None:
    """Called from lifespan in accounts mode (also ensured lazily per request)."""
    _ensure_auth_db()
