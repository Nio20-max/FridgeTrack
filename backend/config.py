"""Configuration helpers for FridgeTrack backend."""

import os
from pathlib import Path


def get_db_path() -> str:
    return os.environ.get("FRIDGETRACK_DB_PATH", "./fridgetrack.db")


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
