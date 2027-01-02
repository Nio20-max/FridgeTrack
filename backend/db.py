"""SQLite database schema, connection management, and migrations."""

from __future__ import annotations

import re
import sqlite3
from contextlib import contextmanager
from contextvars import ContextVar
from datetime import datetime, timezone
from pathlib import Path
from typing import Iterator

from config import get_db_path

# Per-request DB path override. Set by auth middleware in accounts mode so all
# existing handlers (which call db_session() with no arguments) transparently
# read/write only the authenticated user's isolated SQLite database.
_active_db_path: ContextVar[str | None] = ContextVar("fridgetrack_active_db_path", default=None)


def set_active_db_path(path: str | None) -> object:
    """Set the contextvar; returns a token for reset_active_db_path."""
    return _active_db_path.set(path)


def reset_active_db_path(token: object) -> None:
    _active_db_path.reset(token)  # type: ignore[arg-type]


def resolve_db_path(db_path: str | None = None) -> str:
    if db_path is not None:
        return db_path
    override = _active_db_path.get()
    if override is not None:
        return override
    return get_db_path()


USER_ID_RE = re.compile(r"^[A-Za-z0-9_-]{16,64}$")


def user_db_path(data_dir: str | Path, user_id: str) -> str:
    """Path of a single user's completely isolated application database.

    Trade-off: per-user files give full isolation with zero changes to the ~40
    existing SQL handlers, at the cost of one SQLite file per account (no
    cross-account queries, and backups must cover the users/ tree).

    Defense in depth: user_id must be a strict token and the resolved path must
    stay under <data_dir>/users, so a corrupted/attacker-controlled session row
    can never traverse outside the users directory.
    """
    if not isinstance(user_id, str) or not USER_ID_RE.fullmatch(user_id):
        raise ValueError("Invalid user_id for user database path")
    users_root = (Path(data_dir).resolve() / "users")
    path = (users_root / user_id / "fridgetrack.db").resolve()
    if path.parent.parent != users_root:
        raise ValueError("User database path escapes data_dir/users")
    return str(path)


ACCOUNTS_SCHEMA_SQL = """
CREATE TABLE IF NOT EXISTS users (
    id TEXT PRIMARY KEY,
    username TEXT NOT NULL UNIQUE,
    password_hash TEXT NOT NULL,
    created_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS sessions (
    token_hash TEXT PRIMARY KEY,
    user_id TEXT NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    expires_at REAL NOT NULL,
    created_at TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_sessions_user ON sessions(user_id);
"""

SCHEMA_SQL = """
CREATE TABLE IF NOT EXISTS items (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    barcode TEXT,
    name TEXT NOT NULL,
    brand TEXT,
    category TEXT,
    quantity INTEGER NOT NULL DEFAULT 1,
    unit TEXT NOT NULL DEFAULT 'Stk',
    expiry_date TEXT,
    location TEXT NOT NULL DEFAULT 'fridge',
    price_cents INTEGER,
    notes TEXT,
    is_favorite INTEGER NOT NULL DEFAULT 0,
    min_quantity INTEGER NOT NULL DEFAULT 0,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_items_barcode ON items(barcode);
CREATE INDEX IF NOT EXISTS idx_items_expiry ON items(expiry_date);

CREATE TABLE IF NOT EXISTS products (
    barcode TEXT PRIMARY KEY,
    found INTEGER NOT NULL DEFAULT 0,
    name TEXT,
    brand TEXT,
    category TEXT,
    unit TEXT,
    image_url TEXT,
    updated_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS shopping_items (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    name TEXT NOT NULL,
    barcode TEXT,
    quantity INTEGER NOT NULL DEFAULT 1,
    unit TEXT NOT NULL DEFAULT 'Stk',
    category TEXT,
    checked INTEGER NOT NULL DEFAULT 0,
    notes TEXT,
    created_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS recipes (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    name TEXT NOT NULL,
    description TEXT,
    servings INTEGER NOT NULL DEFAULT 2,
    prep_minutes INTEGER NOT NULL DEFAULT 20,
    cook_minutes INTEGER NOT NULL DEFAULT 0,
    image_url TEXT,
    source_url TEXT,
    instructions TEXT,
    steps_json TEXT NOT NULL DEFAULT '[]',
    tags_json TEXT NOT NULL DEFAULT '[]',
    created_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS recipe_ingredients (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    recipe_id INTEGER NOT NULL REFERENCES recipes(id) ON DELETE CASCADE,
    name TEXT NOT NULL,
    quantity REAL NOT NULL DEFAULT 1,
    unit TEXT NOT NULL DEFAULT 'Stk'
);

CREATE TABLE IF NOT EXISTS receipts (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    store TEXT,
    receipt_date TEXT NOT NULL,
    total_cents INTEGER NOT NULL DEFAULT 0,
    raw_text TEXT,
    created_at TEXT NOT NULL
);

CREATE TABLE IF NOT EXISTS receipt_items (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    receipt_id INTEGER NOT NULL REFERENCES receipts(id) ON DELETE CASCADE,
    name TEXT NOT NULL,
    category TEXT NOT NULL DEFAULT 'Sonstiges',
    quantity INTEGER NOT NULL DEFAULT 1,
    price_cents INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS meal_plans (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    plan_date TEXT NOT NULL,
    meal_type TEXT NOT NULL,
    recipe_id INTEGER REFERENCES recipes(id) ON DELETE SET NULL,
    custom_title TEXT,
    servings INTEGER NOT NULL DEFAULT 2,
    notes TEXT,
    created_at TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_meal_plans_date ON meal_plans(plan_date);

CREATE TABLE IF NOT EXISTS import_jobs (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    url TEXT NOT NULL,
    status TEXT NOT NULL DEFAULT 'pending',
    source_type TEXT NOT NULL DEFAULT 'web',
    recipe_id INTEGER REFERENCES recipes(id) ON DELETE SET NULL,
    recipe_name TEXT,
    error TEXT,
    created_at TEXT NOT NULL,
    updated_at TEXT NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_import_jobs_created ON import_jobs(created_at DESC);
"""


def utc_now_iso() -> str:
    return datetime.now(timezone.utc).isoformat()


def get_connection(db_path: str | None = None) -> sqlite3.Connection:
    path = resolve_db_path(db_path)
    if path != ":memory:":
        Path(path).parent.mkdir(parents=True, exist_ok=True)
    conn = sqlite3.connect(path, timeout=15.0, check_same_thread=False)
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA busy_timeout = 15000;")
    conn.execute("PRAGMA foreign_keys = ON;")
    return conn


@contextmanager
def db_session(db_path: str | None = None) -> Iterator[sqlite3.Connection]:
    conn = get_connection(db_path)
    try:
        yield conn
        conn.commit()
    except Exception:
        conn.rollback()
        raise
    finally:
        conn.close()


def _migrate(conn: sqlite3.Connection) -> None:
    """Add newer columns/tables to pre-existing databases idempotently."""
    recipe_cols = {
        row["name"]
        for row in conn.execute("PRAGMA table_info(recipes)").fetchall()
    }
    migrations = {
        "cook_minutes": "INTEGER NOT NULL DEFAULT 0",
        "image_url": "TEXT",
        "source_url": "TEXT",
        "steps_json": "TEXT NOT NULL DEFAULT '[]'",
        "tags_json": "TEXT NOT NULL DEFAULT '[]'",
    }
    for col, definition in migrations.items():
        if col not in recipe_cols:
            conn.execute(f"ALTER TABLE recipes ADD COLUMN {col} {definition}")

    item_cols = {
        row["name"]
        for row in conn.execute("PRAGMA table_info(items)").fetchall()
    }
    item_migrations = {
        "is_favorite": "INTEGER NOT NULL DEFAULT 0",
        "min_quantity": "INTEGER NOT NULL DEFAULT 0",
    }
    for col, definition in item_migrations.items():
        if col not in item_cols:
            conn.execute(f"ALTER TABLE items ADD COLUMN {col} {definition}")


def init_db(db_path: str | None = None) -> None:
    path = resolve_db_path(db_path)
    with db_session(path) as conn:
        if path != ":memory:":
            conn.execute("PRAGMA journal_mode = WAL;")
        conn.executescript(SCHEMA_SQL)
        _migrate(conn)


def init_auth_db(db_path: str | None = None) -> None:
    """Create the accounts registry (users + sessions) in the central DB."""
    path = resolve_db_path(db_path)
    with db_session(path) as conn:
        if path != ":memory:":
            conn.execute("PRAGMA journal_mode = WAL;")
        conn.executescript(ACCOUNTS_SCHEMA_SQL)
