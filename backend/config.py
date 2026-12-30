"""Configuration helpers for FridgeTrack backend."""

import os
from pathlib import Path

VALID_AUTH_MODES = frozenset({"off", "token", "accounts"})


def get_db_path() -> str:
    return os.environ.get("FRIDGETRACK_DB_PATH", "./fridgetrack.db")


def get_auth_mode() -> str:
    """Return 'off' (default), 'token', or 'accounts'.

    Unrecognised values fall back to 'off' so a typo can never lock out a
    self-hosted deployment.
    """
    mode = os.environ.get("FRIDGETRACK_AUTH_MODE", "off").strip().lower()
    return mode if mode in VALID_AUTH_MODES else "off"


def get_api_token() -> str:
    return os.environ.get("FRIDGETRACK_API_TOKEN", "")


def get_auth_origin() -> str:
    """Single allowed browser origin in accounts mode (no wildcard CORS)."""
    return os.environ.get("FRIDGETRACK_AUTH_ORIGIN", "").strip().rstrip("/")


def get_registration_enabled() -> bool:
    return os.environ.get("FRIDGETRACK_REGISTRATION_ENABLED", "1").strip().lower() not in (
        "0",
        "false",
        "no",
        "off",
    )


def get_session_ttl_seconds() -> int:
    try:
        return max(60, int(os.environ.get("FRIDGETRACK_SESSION_TTL_SECONDS", "604800")))
    except ValueError:
        return 604800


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
