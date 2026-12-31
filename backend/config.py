"""Configuration helpers for the self-hosted FridgeTrack backend (local-only, no public hosted tier)."""

import os
import re
from pathlib import Path
from urllib.parse import urlsplit

VALID_AUTH_MODES = frozenset({"off", "token", "accounts"})
_AUTH_ORIGIN_RE = re.compile(r"^https://[A-Za-z0-9.-]+(?::[0-9]{1,5})?$")


def get_data_dir() -> str:
    """Base data directory for the central DB, per-user users/ tree, and app/.

    Defaults to the parent of FRIDGETRACK_DB_PATH (or '.' when unset).
    """
    env_dir = os.environ.get("FRIDGETRACK_DATA_DIR", "").strip()
    if env_dir:
        return env_dir
    return str(Path(os.environ.get("FRIDGETRACK_DB_PATH", "./fridgetrack.db")).parent)


def get_db_path() -> str:
    """Central SQLite DB path (single-user DB or accounts user/session registry)."""
    explicit = os.environ.get("FRIDGETRACK_DB_PATH", "").strip()
    if explicit:
        return explicit
    if not os.environ.get("FRIDGETRACK_DATA_DIR", "").strip():
        return "./fridgetrack.db"
    return str(Path(get_data_dir()) / "fridgetrack.db")


def get_auth_mode() -> str:
    """Return 'off' (only when unset/empty), 'token', or 'accounts'.

    A misspelled or unknown value must NEVER silently downgrade an installation
    to unauthenticated 'off' mode; raise instead so startup fails closed.
    """
    raw = os.environ.get("FRIDGETRACK_AUTH_MODE", "")
    mode = raw.strip().lower()
    if not mode:
        return "off"
    if mode not in VALID_AUTH_MODES:
        raise ValueError(
            f"Invalid FRIDGETRACK_AUTH_MODE={raw!r}; expected one of "
            f"{sorted(VALID_AUTH_MODES)} (or unset/empty for 'off')"
        )
    return mode


def get_api_token() -> str:
    return os.environ.get("FRIDGETRACK_API_TOKEN", "")


def get_auth_origin() -> str:
    """Single allowed browser origin in accounts mode (no wildcard CORS)."""
    return os.environ.get("FRIDGETRACK_AUTH_ORIGIN", "").strip().rstrip("/")


def validate_auth_origin() -> str:
    """Validate the exact HTTPS origin required in accounts mode.

    Returns the normalized origin or raises ValueError on missing/invalid values
    (including '*'), so startup fails closed instead of breaking the web UI with
    403 on every state-changing request.
    """
    origin = get_auth_origin()
    if not origin or origin == "*" or not _AUTH_ORIGIN_RE.fullmatch(origin):
        raise ValueError(
            "FRIDGETRACK_AUTH_ORIGIN must be an exact https://host[:port] origin "
            f"(no wildcard, path, query or userinfo); got {origin!r}"
        )
    try:
        parsed = urlsplit(origin)
        port = parsed.port
    except ValueError as exc:
        raise ValueError(f"Invalid FRIDGETRACK_AUTH_ORIGIN={origin!r}") from exc
    if parsed.scheme != "https" or not parsed.hostname or port == 0 or (port is not None and port > 65535):
        raise ValueError(
            "FRIDGETRACK_AUTH_ORIGIN must be an exact https://host[:port] origin; "
            f"got {origin!r}"
        )
    return parsed.geturl().rstrip("/")


def validate_auth_config() -> str:
    """Fail-closed startup validation of auth-related configuration."""
    mode = get_auth_mode()
    if mode == "accounts":
        validate_auth_origin()
    return mode


def get_registration_enabled() -> bool:
    return os.environ.get("FRIDGETRACK_REGISTRATION_ENABLED", "1").strip().lower() not in (
        "0",
        "false",
        "no",
        "off",
    )


def get_session_ttl_seconds() -> int:
    try:
        return max(60, int(os.environ.get("FRIDGETRACK_SESSION_TTL_SECONDS", "86400")))
    except ValueError:
        return 86400


def get_host() -> str:
    return os.environ.get("FRIDGETRACK_HOST", "127.0.0.1")


def get_port() -> int:
    return int(os.environ.get("FRIDGETRACK_PORT", "8790"))


def get_web_dir() -> str:
    env_dir = os.environ.get("FRIDGETRACK_WEB_DIR")
    if env_dir:
        return env_dir
    return str(Path(__file__).resolve().parent.parent / "web")


def get_app_dir() -> Path:
    env_dir = os.environ.get("FRIDGETRACK_APP_DIR")
    if env_dir:
        return Path(env_dir)
    return Path(get_db_path()).parent / "app"
