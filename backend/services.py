"""Business logic for FridgeTrack: expiry status, Open Food Facts, FEFO, recipes, receipts."""

from __future__ import annotations

import asyncio
import gzip
import http.client
import html as html_lib
import json
import os
import re
import shutil
import socket
import ipaddress
import sqlite3
import subprocess
import urllib.error
import urllib.parse
import urllib.request
import zlib
from datetime import date, datetime, timedelta, timezone
from typing import Any, Optional

from db import utc_now_iso

OPEN_FOOD_FACTS_URL = "https://world.openfoodfacts.org/api/v2/product/{barcode}.json"
OPEN_FOOD_FACTS_DE_URL = "https://de.openfoodfacts.org/api/v0/product/{barcode}.json"
OPEN_BEAUTY_FACTS_URL = "https://world.openbeautyfacts.org/api/v2/product/{barcode}.json"
OPEN_PRODUCTS_FACTS_URL = "https://world.openproductsfacts.org/api/v2/product/{barcode}.json"
OPEN_FOOD_FACTS_FIELDS = (
    "product_name_de,product_name,generic_name_de,generic_name,"
    "brands,categories_tags,quantity,image_front_url"
)
OPEN_FOOD_FACTS_USER_AGENT = "FridgeTrack/1.0 (http://localhost:8790)"
OPEN_FOOD_FACTS_TIMEOUT = 6.0

# Additional Open Food Facts family endpoints for drugstore / household products
FALLBACK_PRODUCT_SOURCES: list[tuple[str, str, str]] = [
    (OPEN_BEAUTY_FACTS_URL, "Drogerie & Bad", "household"),
    (OPEN_PRODUCTS_FACTS_URL, "Haushalt", "household"),
]

KNOWN_STORES = [
    "ALDI SÜD",
    "ALDI NORD",
    "ALDI",
    "REWE",
    "EDEKA",
    "LIDL",
    "KAUFLAND",
    "PENNY",
    "NETTO",
    "ROSSMANN",
    "DM",
    "MÜLLER",
    "TEGUT",
    "GLOBUS",
    "NORMA",
    "ALNATURA",
    "DENNS",
]

# Header/summary keywords that mark non-product lines. Kept narrow enough that
# ordinary product names like "PROTEIN BAR" or "NETTO BIO MILCH" are not dropped.
IGNORE_LINE_KEYWORDS = (
    "ZWISCHENSUMME",
    "GESAMT",
    "ZU ZAHLEN",
    "SUBTOTAL",
    "MWST",
    "UST",
    "STEUER",
    "BRUTTO",
    "PFAND",
    "LEERGUT",
    "EC-KARTE",
    "EC KARTE",
    "GIROCARD",
    "KREDITKARTE",
    "MASTERCARD",
    "VISA",
    "RÜCKGELD",
    "RUECKGELD",
    "WECHSELGELD",
    "RABATT",
    "PAYBACK",
    "PUNKTE",
    "TREUEPUNKTE",
    "SPAREN",
    "BELEG",
    "KASSE",
    "DATUM",
    "UHRZEIT",
    "ST-NR",
    "UST-ID",
    "VIELEN DANK",
    "PREISVORTEIL",
    "GUTHABEN",
)
# Match summary markers only at the start of a line (optionally prefixed by
# "SUMME" / "NETTO" / "BAR" as receipt labels), so product lines containing
# those words are preserved.
# Summary/metadata lines: anchored at line start so product names containing
# "BAR" ("PROTEIN BAR") or "NETTO" ("NETTO BIO MILCH") are preserved.
# "NETTO"/"BAR"/"BRUTTO" only count as labels when followed by a price-like
# number or another summary keyword, not when followed by product words.
_SUMMARY_PREFIX = (
    r"(?:SUMME|GESAMT(?:BETRAG)?|ZWISCHENSUMME|ZU\s+ZAHLEN|SUBTOTAL|PAYBACK|"
    r"BAR|NETTO|BRUTTO)"
)
IGNORE_LINE_RE = re.compile(
    r"^\s*" + _SUMMARY_PREFIX + r"(?:\s+(?:EUR|CHF|\d)|$)"
    + r"|^\s*(?:"
    + "|".join(
        re.escape(kw)
        for kw in IGNORE_LINE_KEYWORDS
        if kw not in ("SUMME", "PAYBACK")
    )
    + r")\b",
    re.IGNORECASE,
)

CATEGORY_KEYWORDS: list[tuple[str, tuple[str, ...]]] = [
    (
        "Drogerie & Bad",
        (
            "shampoo", "duschgel", "dusche", "seife", "zahnpasta", "zahnbürste",
            " deo ", "deodorant", "bodylotion", "handcreme", "gesichtscreme",
            "rasier", "wattepad", "ohrenstäbchen", "taschentuch", "taschentücher",
            "hygiene", "pflege", "babywindel", "windeln",
        ),
    ),
    (
        "Haushalt",
        (
            "toilettenpapier", "klopapier", "küchenrolle", "zewa", "spülmittel",
            "waschmittel", "weichspüler", "reiniger", "putzmittel", "müllbeutel",
            "müllsack", "müllsäcke", "schwamm", "lappen", "alu", "alufolie",
            "backpapier", "frischhaltefolie", "serviette", "kerze", "spültabs",
            "geschirrspül", "staubsaugerbeutel", "putz", "haushalt",
        ),
    ),
    (
        "Obst & Gemüse",
        (
            "apfel", "äpfel", "banane", "tomate", "gurke", "paprika", "zwiebel",
            "knoblauch", "kartoffel", "karotte", "möhre", "salat", "spinat",
            "brokkoli", "blumenkohl", "zucchini", "aubergine", "avocado",
            "zitrone", "orange", "mandarine", "erdbeere", "blaubeere", "himbeere",
            "traube", "birne", "kiwi", "mango", "champignon", "pilz", "lauch",
            "sellerie", "ingwer", "petersilie", "basilikum", "gemüse", "obst",
            "rucola", "radieschen", "kohl", "kürbis", "spargel", "beeren",
        ),
    ),
    (
        "Milchprodukte",
        (
            "milch", "vollmilch", "hafermilch", "joghurt", "quark", "käse",
            "gouda", "mozzarella", "parmesan", "emmentaler", "butter", "sahne",
            "schmand", "crème", "creme", "frischkäse", "mascarpone", "ricotta",
            "buttermilch", "kefir", "skyr", "ei ", "eier", "bio-eier", "freiland",
        ),
    ),
    (
        "Fleisch & Fisch",
        (
            "hähnchen", "hühnchen", "pute", "rind", "schwein", "hack", "steak",
            "schnitzel", "wurst", "bratwurst", "salami", "schinken", "speck",
            "bacon", "lachs", "thunfisch", "forelle", "garnelen", "fisch",
            "leberkäse", "fleisch", "geflügel", "lyoner", "wiener",
        ),
    ),
    (
        "Backwaren",
        (
            "brot", "brötchen", "semmel", "toast", "croissant", "brezel",
            "baguette", "kuchen", "torte", "muffin", "keks", "gebäck",
            "knäckebrot", "vollkorn", "roggen", "weizen", "mehl", "hefe",
        ),
    ),
    (
        "Getränke",
        (
            "wasser", "mineralwasser", "sprudel", "saft", "apfelsaft",
            "orangensaft", "cola", "limo", "limonade", "fanta", "sprite",
            "bier", "wein", "sekt", "kaffee", "espresso", "tee", "eistee",
            "energy", "schorle", "smoothie", "kakao", "getränk",
        ),
    ),
]


def compute_expiry_status(expiry_date: Optional[str], today: Optional[date] = None) -> str:
    if not expiry_date:
        return "none"
    try:
        exp = date.fromisoformat(expiry_date.strip()[:10])
    except ValueError:
        return "none"
    ref = today or date.today()
    days = (exp - ref).days
    if days < 0:
        return "expired"
    if days <= 3:
        return "soon"
    return "fresh"


def serialize_item(row: sqlite3.Row) -> dict[str, Any]:
    d = dict(row)
    d["expiry_status"] = compute_expiry_status(d.get("expiry_date"))
    if "is_favorite" in d:
        d["is_favorite"] = bool(d["is_favorite"])
    if "min_quantity" in d:
        d["min_quantity"] = int(d["min_quantity"] or 0)
    return d


def serialize_shopping_item(row: sqlite3.Row) -> dict[str, Any]:
    d = dict(row)
    d["checked"] = bool(d.get("checked"))
    return d


def _request_openfoodfacts(url: str) -> tuple[Optional[dict[str, Any]], bool]:
    """Fetch an OFF product endpoint. Returns (payload, transient_error)."""
    req = urllib.request.Request(
        url,
        headers={"User-Agent": OPEN_FOOD_FACTS_USER_AGENT},
    )
    try:
        with _safe_urlopen(req, timeout=OPEN_FOOD_FACTS_TIMEOUT) as resp:
            if resp.status == 404:
                return None, False
            if resp.status != 200:
                return None, True
            body = _read_and_decode_bounded(resp)
            payload = json.loads(body)
    except urllib.error.HTTPError as exc:
        if exc.code == 404:
            return None, False
        return None, True
    except (urllib.error.URLError, TimeoutError, OSError, json.JSONDecodeError, ValueError):
        return None, True
    return payload if isinstance(payload, dict) else None, False


_OFF_CATEGORY_MAP = {
    "beverages": "Getränke",
    "getraenke": "Getränke",
    "dairy": "Milchprodukte",
    "milchprodukte": "Milchprodukte",
    "milk": "Milchprodukte",
    "plant-based-milk": "Milchprodukte",
    "plant-based-beverages": "Milchprodukte",
    "meat": "Fleisch & Fisch",
    "meats": "Fleisch & Fisch",
    "fish": "Fleisch & Fisch",
    "seafood": "Fleisch & Fisch",
    "fruits": "Obst & Gemüse",
    "vegetables": "Obst & Gemüse",
    "fresh-fruits-and-vegetables": "Obst & Gemüse",
    "cereals-and-potatoes": "Backwaren",
    "bread": "Backwaren",
    "bakery-products": "Backwaren",
    "snacks": "Sonstiges",
    "sweet-snacks": "Sonstiges",
    "chocolates": "Sonstiges",
    "confectioneries": "Sonstiges",
    "household": "Haushalt",
    "household-products": "Haushalt",
    "cleaning-products": "Haushalt",
    "cleaning": "Haushalt",
    "detergents": "Haushalt",
    "laundry": "Haushalt",
    "dishwashing": "Haushalt",
    "dishwashing-products": "Haushalt",
    "paper-products": "Haushalt",
    "toilet-paper": "Haushalt",
    "kitchen-rolls": "Haushalt",
    "beauty": "Drogerie & Bad",
    "personal-care": "Drogerie & Bad",
    "body-care": "Drogerie & Bad",
    "skin-care": "Drogerie & Bad",
    "hair-care": "Drogerie & Bad",
    "shampoos": "Drogerie & Bad",
    "shower-gels": "Drogerie & Bad",
    "soaps": "Drogerie & Bad",
    "deodorants": "Drogerie & Bad",
    "oral-care": "Drogerie & Bad",
    "toothpastes": "Drogerie & Bad",
    "cosmetics": "Drogerie & Bad",
    "bathroom": "Drogerie & Bad",
}


def _category_from_tags(tags: Any, raw_categories: Any = None) -> Optional[str]:
    """Map en/DE category tags to a readable German category."""
    if isinstance(tags, list):
        for tag in tags:
            if not isinstance(tag, str):
                continue
            slug = tag.rsplit(":", 1)[-1].strip().lower()
            if slug in _OFF_CATEGORY_MAP:
                return _OFF_CATEGORY_MAP[slug]
    if isinstance(raw_categories, str) and raw_categories.strip():
        return raw_categories.split(",")[0].strip()
    return None


def _category_from_name(name: str) -> Optional[str]:
    """Guess a known category from product name keywords (None if unknown)."""
    cat = categorize_item(name)
    return None if cat == "Sonstiges" else cat


def _parse_off_product(
    payload: Optional[dict[str, Any]],
    *,
    default_category: Optional[str] = None,
    default_location: Optional[str] = None,
) -> dict[str, Any]:
    if not payload or payload.get("status") != 1 or not isinstance(payload.get("product"), dict):
        return {"found": False}

    p = payload["product"]
    raw_name = (
        p.get("product_name_de")
        or p.get("product_name")
        or p.get("generic_name_de")
        or p.get("generic_name")
    )
    name = str(raw_name).strip() if isinstance(raw_name, (str, int, float)) else ""
    if not name:
        return {"found": False}

    brand = p.get("brands") or None
    if isinstance(brand, str):
        brand = brand.split(",")[0].strip() or None
    else:
        brand = None

    # Prefix brand if it is informative and not already part of the name
    if brand and brand.lower() not in name.lower():
        name = f"{brand} {name}"

    category = (
        _category_from_tags(p.get("categories_tags"), p.get("categories"))
        or _category_from_name(name)
        or default_category
    )

    raw_qty = p.get("quantity")
    unit = str(raw_qty).strip() if isinstance(raw_qty, (str, int, float)) and str(raw_qty).strip() else "Stk"
    image_url = p.get("image_front_url") or p.get("image_url") or None

    result: dict[str, Any] = {
        "found": True,
        "name": name,
        "brand": brand,
        "category": category,
        "unit": unit,
        "image_url": image_url,
    }
    if default_location:
        result["location"] = default_location
    return result


NEGATIVE_CACHE_TTL_HOURS = 24


def _cache_is_fresh(updated_at: Optional[str], ttl_hours: float) -> bool:
    """Return True when a cached timestamp is recent enough to reuse."""
    if not updated_at:
        return False
    try:
        cached_dt = datetime.fromisoformat(updated_at)
    except (TypeError, ValueError):
        return False
    if cached_dt.tzinfo is None:
        cached_dt = cached_dt.replace(tzinfo=timezone.utc)
    age = datetime.now(timezone.utc) - cached_dt
    return age.total_seconds() < ttl_hours * 3600


def _fetch_openfoodfacts_sync(barcode: str) -> dict[str, Any]:
    quoted = urllib.parse.quote(barcode, safe="")
    qs = urllib.parse.urlencode({"fields": OPEN_FOOD_FACTS_FIELDS})
    world_url = f"{OPEN_FOOD_FACTS_URL.format(barcode=quoted)}?{qs}"
    payload, transient = _request_openfoodfacts(world_url)
    if transient:
        return {"found": False, "transient_error": True}

    result = _parse_off_product(payload)
    if result.get("found"):
        return result

    # Fallback to the German OFF instance when world returns no usable product
    de_url = f"{OPEN_FOOD_FACTS_DE_URL.format(barcode=quoted)}?{qs}"
    de_payload, de_transient = _request_openfoodfacts(de_url)
    if de_transient:
        return {"found": False, "transient_error": True}
    result = _parse_off_product(de_payload)
    if result.get("found"):
        return result

    # Drugstore / household products live in Open Beauty Facts / Open Products Facts
    for url_template, default_category, default_location in FALLBACK_PRODUCT_SOURCES:
        fallback_url = f"{url_template.format(barcode=quoted)}?{qs}"
        fallback_payload, fallback_transient = _request_openfoodfacts(fallback_url)
        if fallback_transient:
            return {"found": False, "transient_error": True}
        result = _parse_off_product(
            fallback_payload,
            default_category=default_category,
            default_location=default_location,
        )
        if result.get("found"):
            return result

    return {"found": False}


async def lookup_barcode(conn: sqlite3.Connection, barcode: str) -> dict[str, Any]:
    clean_code = barcode.strip()
    cached = conn.execute(
        "SELECT barcode, found, name, brand, category, unit, image_url, updated_at FROM products WHERE barcode = ?",
        (clean_code,),
    ).fetchone()
    if cached is not None and (
        bool(cached["found"])
        or _cache_is_fresh(cached["updated_at"], NEGATIVE_CACHE_TTL_HOURS)
    ):
        return {
            "found": bool(cached["found"]),
            "barcode": cached["barcode"],
            "name": cached["name"],
            "brand": cached["brand"],
            "category": cached["category"],
            "unit": cached["unit"],
            "image_url": cached["image_url"],
        }

    result = await asyncio.to_thread(_fetch_openfoodfacts_sync, clean_code)
    if not result.get("transient_error"):
        now = utc_now_iso()
        conn.execute(
            """
            INSERT INTO products (barcode, found, name, brand, category, unit, image_url, updated_at)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            ON CONFLICT(barcode) DO UPDATE SET
                found = excluded.found,
                name = excluded.name,
                brand = excluded.brand,
                category = excluded.category,
                unit = excluded.unit,
                image_url = excluded.image_url,
                updated_at = excluded.updated_at
            """,
            (
                clean_code,
                1 if result.get("found") else 0,
                result.get("name"),
                result.get("brand"),
                result.get("category"),
                result.get("unit"),
                result.get("image_url"),
                now,
            ),
        )
    return {
        "found": bool(result.get("found")),
        "barcode": clean_code,
        "name": result.get("name"),
        "brand": result.get("brand"),
        "category": result.get("category"),
        "unit": result.get("unit"),
        "image_url": result.get("image_url"),
    }


def get_min_quantity(conn: sqlite3.Connection, snapshot: sqlite3.Row | dict[str, Any]) -> int:
    """Return the minimum stock threshold for the item group of snapshot."""
    keys = snapshot.keys() if hasattr(snapshot, "keys") else snapshot
    barcode = str(snapshot["barcode"] or "").strip() if "barcode" in keys else ""
    name = str(snapshot["name"] or "").strip()
    if barcode:
        rows = conn.execute(
            "SELECT min_quantity FROM items WHERE barcode = ? AND barcode != ''",
            (barcode,),
        ).fetchall()
    else:
        rows = conn.execute(
            "SELECT min_quantity FROM items WHERE LOWER(TRIM(name)) = LOWER(TRIM(?))",
            (name,),
        ).fetchall()
    return max((int(r["min_quantity"] or 0) for r in rows), default=0)


def add_to_shopping_list(
    conn: sqlite3.Connection,
    *,
    name: str,
    barcode: Optional[str] = None,
    quantity: int = 1,
    unit: str = "Stk",
    category: Optional[str] = None,
) -> dict[str, Any]:
    existing = conn.execute(
        """
        SELECT * FROM shopping_items
        WHERE checked = 0
          AND LOWER(TRIM(name)) = LOWER(TRIM(?))
          AND LOWER(TRIM(unit)) = LOWER(TRIM(?))
        ORDER BY id DESC LIMIT 1
        """,
        (name, unit),
    ).fetchone()
    if existing is not None:
        new_qty = existing["quantity"] + quantity
        if barcode and not existing["barcode"]:
            conn.execute(
                "UPDATE shopping_items SET quantity = ?, barcode = ? WHERE id = ?",
                (new_qty, barcode, existing["id"]),
            )
        else:
            conn.execute(
                "UPDATE shopping_items SET quantity = ? WHERE id = ?",
                (new_qty, existing["id"]),
            )
        updated = conn.execute("SELECT * FROM shopping_items WHERE id = ?", (existing["id"],)).fetchone()
        return serialize_shopping_item(updated)

    now = utc_now_iso()
    cur = conn.execute(
        """
        INSERT INTO shopping_items (name, barcode, quantity, unit, category, checked, created_at)
        VALUES (?, ?, ?, ?, ?, 0, ?)
        """,
        (name, barcode, quantity, unit, category, now),
    )
    row = conn.execute("SELECT * FROM shopping_items WHERE id = ?", (cur.lastrowid,)).fetchone()
    return serialize_shopping_item(row)


def check_and_auto_restock(
    conn: sqlite3.Connection,
    item_snapshot: sqlite3.Row | dict[str, Any],
) -> Optional[dict[str, Any]]:
    """Add a staple's shortfall to the shopping list when stock falls below min_quantity.

    Quantity is summed across all batches sharing the same non-empty barcode, or
    the same normalized name when no barcode is present. Already unchecked
    shopping entries for that item count towards covering the shortfall.
    """
    keys = item_snapshot.keys() if hasattr(item_snapshot, "keys") else item_snapshot
    if "min_quantity" not in keys:
        return None
    min_quantity = int(item_snapshot["min_quantity"] or 0)
    if min_quantity <= 0:
        return None

    name = str(item_snapshot["name"] or "").strip()
    barcode = str(item_snapshot["barcode"] or "").strip() if "barcode" in keys else ""
    unit = str(item_snapshot["unit"] or "Stk")
    category = item_snapshot["category"] if "category" in keys else None

    if barcode:
        inv_rows = conn.execute(
            "SELECT quantity FROM items WHERE barcode = ? AND barcode != ''",
            (barcode,),
        ).fetchall()
    else:
        inv_rows = conn.execute(
            "SELECT quantity FROM items WHERE LOWER(TRIM(name)) = LOWER(TRIM(?))",
            (name,),
        ).fetchall()
    total_remaining = sum(int(r["quantity"] or 0) for r in inv_rows)
    if total_remaining >= min_quantity:
        return None

    needed = min_quantity - total_remaining
    existing = conn.execute(
        """
        SELECT id, quantity FROM shopping_items
        WHERE checked = 0 AND (
            (? != '' AND barcode = ?)
            OR (LOWER(TRIM(name)) = LOWER(TRIM(?)) AND LOWER(TRIM(unit)) = LOWER(TRIM(?)))
        )
        """,
        (barcode, barcode, name, unit),
    ).fetchall()
    on_list = sum(int(r["quantity"] or 0) for r in existing)
    shortfall = needed - on_list
    if shortfall <= 0:
        return None

    return add_to_shopping_list(
        conn,
        name=name,
        barcode=barcode or None,
        quantity=shortfall,
        unit=unit,
        category=category,
    )


def adjust_item_quantity(
    conn: sqlite3.Connection,
    item_id: int,
    delta: int,
    auto_add_to_shopping: bool = True,
    defer_restock: bool = False,
) -> Optional[dict[str, Any]]:
    row = conn.execute("SELECT * FROM items WHERE id = ?", (item_id,)).fetchone()
    if row is None:
        return None

    new_qty = row["quantity"] + delta
    decreased = delta < 0
    if new_qty <= 0:
        conn.execute("DELETE FROM items WHERE id = ?", (item_id,))
        restock_item = (None if defer_restock else check_and_auto_restock(conn, row)) if decreased else None
        shopping_item = None
        has_min_stock = "min_quantity" in row.keys() and int(row["min_quantity"] or 0) > 0
        if restock_item is not None:
            shopping_item = restock_item
        elif auto_add_to_shopping and not has_min_stock:
            shopping_item = add_to_shopping_list(
                conn,
                name=row["name"],
                barcode=row["barcode"],
                quantity=1,
                unit=row["unit"],
                category=row["category"],
            )
        return {
            "deleted": True,
            "item": None,
            "added_to_shopping": shopping_item is not None,
            "shopping_item": shopping_item,
        }

    now = utc_now_iso()
    conn.execute(
        "UPDATE items SET quantity = ?, updated_at = ? WHERE id = ?",
        (new_qty, now, item_id),
    )
    restock_item = (None if defer_restock else check_and_auto_restock(conn, row)) if decreased else None
    updated = conn.execute("SELECT * FROM items WHERE id = ?", (item_id,)).fetchone()
    return {
        "deleted": False,
        "item": serialize_item(updated),
        "added_to_shopping": restock_item is not None,
        "shopping_item": restock_item,
    }


def categorize_item(name: str) -> str:
    lower = f" {name.lower()} "
    for category, keywords in CATEGORY_KEYWORDS:
        if any(kw in lower for kw in keywords):
            return category
    return "Sonstiges"


def _parse_german_cents(price_str: str) -> int:
    raw = price_str.strip()
    # A dot is a thousands separator only when followed by exactly three digits
    # and a German decimal comma (e.g. "1.234,56"). Otherwise it is a decimal
    # point (e.g. "1.99" -> 199 cents).
    if not re.search(r"\d{1,3}\.\d{3},", raw):
        raw = raw.replace(",", ".")
    else:
        raw = re.sub(r"(?<=\d)\.(?=\d{3}(?:[,.]|$))", "", raw).replace(",", ".")
    return int(round(float(raw) * 100))


def parse_german_receipt(raw_text: str) -> dict[str, Any]:
    lines = [line.strip() for line in raw_text.splitlines() if line.strip()]
    upper_text = raw_text.upper()

    store = None
    for candidate in KNOWN_STORES:
        if candidate in upper_text:
            store = candidate.title() if candidate not in ("REWE", "EDEKA", "ALDI", "LIDL", "DM") else candidate
            if candidate == "ALDI SÜD":
                store = "ALDI SÜD"
            elif candidate == "ALDI NORD":
                store = "ALDI NORD"
            break

    receipt_date = date.today().isoformat()
    date_match = re.search(r"\b(\d{2})\.(\d{2})\.(\d{2,4})\b", raw_text)
    if date_match:
        day, month, year = date_match.groups()
        if len(year) == 2:
            year = f"20{year}"
        try:
            receipt_date = date(int(year), int(month), int(day)).isoformat()
        except ValueError:
            pass

    total_cents: Optional[int] = None
    total_re = re.compile(
        r"\b(?:SUMME|GESAMT(?:BETRAG)?|ZU\s+ZAHLEN|TOTAL)\b.*?(-?\d+[,.]\d{2})",
        re.IGNORECASE,
    )
    for line in lines:
        # Product lines (e.g. "TOTAL PROTEIN BAR 2,49") must not overwrite the
        # total: only summary lines whose total marker is near the start count.
        if not re.match(r"^\s*(?:SUMME|GESAMT(?:BETRAG)?|ZU\s+ZAHLEN|TOTAL)\b", line, re.IGNORECASE):
            continue
        m = total_re.search(line)
        if m:
            cents = _parse_german_cents(m.group(1))
            if cents >= 0:
                total_cents = cents

    item_re = re.compile(r"^(.*?)\s+(-?\d+[,.]\d{2})\s*([A-Z*]{0,3})$")
    qty_prefix_re = re.compile(r"^(\d+)\s*[xX*]\s+(.+)$")

    items: list[dict[str, Any]] = []
    for line in lines:
        if IGNORE_LINE_RE.search(line):
            continue

        m = item_re.match(line)
        if not m:
            continue

        raw_name = m.group(1).strip()
        price_str = m.group(2)
        cents = _parse_german_cents(price_str)
        if cents <= 0 or not raw_name:
            continue

        qty = 1
        qm = qty_prefix_re.match(raw_name)
        if qm:
            qty = max(1, int(qm.group(1)))
            raw_name = qm.group(2).strip()

        # Skip lines that look like tax rates or numeric-only codes
        if re.fullmatch(r"[\d\s%.,-]+", raw_name):
            continue

        items.append(
            {
                "name": raw_name,
                "quantity": qty,
                "price_cents": cents,
                "category": categorize_item(raw_name),
            }
        )

    if total_cents is None:
        total_cents = sum(it["price_cents"] for it in items)

    return {
        "store": store,
        "receipt_date": receipt_date,
        "total_cents": total_cents,
        "items": items,
    }


def _safe_json_list(raw: Any) -> list[Any]:
    if isinstance(raw, list):
        return raw
    if not raw:
        return []
    if isinstance(raw, str):
        try:
            parsed = json.loads(raw)
        except (ValueError, TypeError):
            return []
        return parsed if isinstance(parsed, list) else []
    return []


def parse_steps(steps_json: Any, instructions: Any) -> list[str]:
    """Return structured steps, falling back to newline-split instructions."""
    steps = [str(s).strip() for s in _safe_json_list(steps_json) if str(s).strip()]
    if steps:
        return steps
    if instructions:
        return [line.strip() for line in str(instructions).splitlines() if line.strip()]
    return []


def serialize_recipe_row(conn: sqlite3.Connection, row: sqlite3.Row) -> dict[str, Any]:
    ing_rows = conn.execute(
        "SELECT id, name, quantity, unit FROM recipe_ingredients WHERE recipe_id = ? ORDER BY id ASC",
        (row["id"],),
    ).fetchall()
    keys = row.keys()
    ingredients = [
        {
            "id": ing["id"],
            "name": ing["name"],
            "quantity": float(ing["quantity"]),
            "unit": ing["unit"],
        }
        for ing in ing_rows
    ]
    return {
        "id": row["id"],
        "name": row["name"],
        "description": row["description"],
        "servings": row["servings"],
        "prep_minutes": row["prep_minutes"],
        "cook_minutes": row["cook_minutes"] if "cook_minutes" in keys else 0,
        "image_url": row["image_url"] if "image_url" in keys else None,
        "source_url": row["source_url"] if "source_url" in keys else None,
        "instructions": row["instructions"],
        "steps": parse_steps(
            row["steps_json"] if "steps_json" in keys else None,
            row["instructions"],
        ),
        "tags": [str(t) for t in _safe_json_list(row["tags_json"] if "tags_json" in keys else None)],
        "created_at": row["created_at"],
        "ingredients": ingredients,
    }


def _contains_word(needle: str, haystack: str) -> bool:
    """Word-boundary-delimited containment of needle inside haystack."""
    return bool(re.search(r"(?<!\w)" + re.escape(needle) + r"(?!\w)", haystack))


def _prefix_word(needle: str, haystack: str) -> bool:
    """Needle starts a word in haystack (e.g. 'milch' in 'vollmilch' is NOT this)."""
    return bool(re.search(r"(?<!\w)" + re.escape(needle) + r"\w*", haystack))


def _suffix_word(needle: str, haystack: str) -> bool:
    """Needle ends a word in haystack (e.g. 'vollmilch' in 'milch' is false,
    'milch' at the end of 'vollmilch' is true)."""
    return bool(re.search(r"\w*" + re.escape(needle) + r"(?!\w)", haystack))


def ingredient_matches_stock(ingredient_name: str, stock_name: str) -> bool:
    """Match an ingredient against an inventory item with word-boundary safety.

    Short names (< 3 chars, e.g. "Ei") require an exact whole-word match on
    both sides so they cannot match substrings like "Reis" or "Fleisch".
    For names >= 3 chars, substring containment is allowed only when the
    matched span starts and ends at word boundaries (e.g. "Eier" in
    "Bio-Eier"), which still blocks "ei" inside "reis"/"fleisch".
    """
    ing = ingredient_name.lower().strip()
    inv = stock_name.lower().strip()
    if not ing or not inv:
        return False
    if len(ing) < 3 or len(inv) < 3:
        return bool(re.search(r"(?<!\w)" + re.escape(ing) + r"(?!\w)", inv)) or bool(
            re.search(r"(?<!\w)" + re.escape(inv) + r"(?!\w)", ing)
        )
    return (
        _contains_word(ing, inv)
        or _contains_word(inv, ing)
        or _prefix_word(ing, inv)
        or _prefix_word(inv, ing)
        or _suffix_word(ing, inv)
        or _suffix_word(inv, ing)
    )


def fetch_recipes_with_stock(
    conn: sqlite3.Connection,
    sort: Optional[str] = None,
) -> list[dict[str, Any]]:
    inv_rows = conn.execute(
        "SELECT id, name, quantity, expiry_date FROM items WHERE quantity > 0"
    ).fetchall()
    inv_names = [r["name"].lower() for r in inv_rows]
    expiring_inv_names = [
        r["name"].lower()
        for r in inv_rows
        if compute_expiry_status(r["expiry_date"]) in ("expired", "soon")
    ]

    recipes = conn.execute("SELECT * FROM recipes ORDER BY id ASC").fetchall()
    result: list[dict[str, Any]] = []

    for rec in recipes:
        d = serialize_recipe_row(conn, rec)
        ingredients = d["ingredients"]
        in_stock_count = 0
        expiring_ingredients: list[str] = []
        for ing in ingredients:
            matched = any(
                ingredient_matches_stock(ing["name"], inv_name) for inv_name in inv_names
            )
            if matched:
                in_stock_count += 1
            ing["in_stock"] = matched
            if any(
                ingredient_matches_stock(ing["name"], inv_name)
                for inv_name in expiring_inv_names
            ):
                expiring_ingredients.append(ing["name"])

        total_ings = len(ingredients)
        match_percent = round((in_stock_count / total_ings) * 100) if total_ings > 0 else 0
        missing_count = total_ings - in_stock_count

        d["match_percent"] = match_percent
        d["missing_count"] = missing_count
        d["expiring_match_count"] = len(expiring_ingredients)
        d["expiring_ingredients"] = expiring_ingredients
        result.append(d)

    if sort == "expiring":
        result.sort(key=lambda r: (-r["expiring_match_count"], -r["match_percent"], r["id"]))
    return result


# ---------------------------------------------------------------------------
# Recipe URL import (JSON-LD / schema.org Recipe)
# ---------------------------------------------------------------------------

IMPORT_USER_AGENT = (
    "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) "
    "Chrome/131.0.0.0 Safari/537.36"
)

_JSONLD_BLOCK_RE = re.compile(
    r"<script\b[^>]*type=[\"']application/ld\+json[\"'][^>]*>(.*?)</script>",
    re.IGNORECASE | re.DOTALL,
)

_ISO_DURATION_RE = re.compile(
    r"^P(?:(?P<days>\d+)D)?(?:T(?:(?P<hours>\d+)H)?(?:(?P<minutes>\d+)M)?(?:(?P<seconds>\d+)S)?)?$",
    re.IGNORECASE,
)

_KNOWN_UNITS = {
    "g", "kg", "mg", "ml", "l", "dl", "cl", "el", "tl", "stk", "stück", "st",
    "zehe", "zehen", "kopf", "köpfe", "bund", "bünde", "bündel", "scheibe",
    "scheiben", "pr", "prise", "prisen", "dose", "dosen", "flasche", "flaschen",
    "packung", "packungen", "beutel", "tasse", "tassen", "cm", "stange",
    "stangen", "spritzer", "schuss",
    # Common English units (BBC Good Food, Serious Eats, Allrecipes)
    "tsp", "tbsp", "cup", "cups", "oz", "lb", "lbs", "pt", "pint", "pints",
    "quart", "quarts", "clove", "cloves", "slice", "slices", "can", "cans",
    "tin", "tins", "bunch", "bunches", "pinch", "pinches", "stalk", "stalks",
    "handful", "handfuls", "piece", "pieces", "sprig", "sprigs", "fillet",
    "fillets", "packet", "packets", "bag", "bags", "jar", "jars",
}

_FRACTION_MAP = {"½": 0.5, "¼": 0.25, "¾": 0.75, "⅓": 1 / 3, "⅔": 2 / 3}


def parse_iso_duration_minutes(value: Any) -> Optional[int]:
    if isinstance(value, (int, float)):
        return max(0, int(round(value)))
    if not isinstance(value, str):
        return None
    raw = value.strip()
    if not raw:
        return None
    m = _ISO_DURATION_RE.match(raw)
    if m:
        days = int(m.group("days") or 0)
        hours = int(m.group("hours") or 0)
        minutes = int(m.group("minutes") or 0)
        seconds = int(m.group("seconds") or 0)
        return int(round(days * 1440 + hours * 60 + minutes + seconds / 60))
    # Fallback: "25 Min." or plain integer
    num = re.search(r"(\d+(?:[.,]\d+)?)", raw)
    if num:
        return int(round(float(num.group(1).replace(",", "."))))
    return None


def parse_servings(value: Any, default: int = 2) -> int:
    if isinstance(value, list):
        value = value[0] if value else None
    if isinstance(value, int) and value > 0:
        return value
    if isinstance(value, str):
        m = re.search(r"\d+", value)
        if m:
            n = int(m.group(0))
            if n > 0:
                return n
    if isinstance(value, float) and value > 0:
        return int(round(value))
    return default


def _parse_quantity_number(token: str) -> Optional[float]:
    token = token.strip()
    if token in _FRACTION_MAP:
        return _FRACTION_MAP[token]
    # Mixed number like "1 1/2"
    mixed = re.fullmatch(r"(\d+)\s+(\d+)/(\d+)", token)
    if mixed:
        whole, num, den = int(mixed.group(1)), int(mixed.group(2)), int(mixed.group(3))
        return whole + num / den if den else None
    frac = re.fullmatch(r"(\d+)/(\d+)", token)
    if frac:
        num, den = int(frac.group(1)), int(frac.group(2))
        return num / den if den else None
    # German decimal "1,5" or English "1.5"
    if re.fullmatch(r"\d+(?:[.,]\d+)?", token):
        return float(token.replace(",", "."))
    # Unicode vulgar fraction glued to number, e.g. "1½"
    glued = re.fullmatch(r"(\d+)([½¼¾⅓⅔])", token)
    if glued:
        return int(glued.group(1)) + _FRACTION_MAP[glued.group(2)]
    for ch, val in _FRACTION_MAP.items():
        if ch in token and re.fullmatch(r"[\d\s" + re.escape(ch) + r"]+", token):
            digits = re.sub(r"[^\d]", "", token)
            if digits:
                return int(digits) + val
    return None


def parse_german_ingredient(raw: Any) -> Optional[dict[str, Any]]:
    """Parse strings like '250 g Spaghetti', '1/2 TL Salz', '1,5 l Milch'."""
    if isinstance(raw, dict):
        name = str(raw.get("name") or "").strip()
        if not name:
            return None
        qty_raw = raw.get("quantity") or raw.get("amount")
        qty = 1.0
        if qty_raw is not None:
            if isinstance(qty_raw, (int, float)):
                qty = float(qty_raw)
            else:
                parsed = _parse_quantity_number(str(qty_raw))
                qty = parsed if parsed is not None else 1.0
        return {"name": name, "quantity": qty, "unit": str(raw.get("unit") or "Stk").strip()}

    if not isinstance(raw, str):
        return None
    text = html_lib.unescape(raw).replace("\xa0", " ").strip()
    if not text:
        return None

    quantity = 1.0
    unit = "Stk"
    # Mixed numbers like "1 1/2" must precede plain decimals so the fraction
    # is not mistaken for the rest of the ingredient line.
    qty_re = r"(?:\d+\s+\d+/\d+|\d+(?:[.,]\d+)?\s*[½¼¾⅓⅔]?|\d+/\d+|[½¼¾⅓⅔])"
    m = re.match(rf"^({qty_re})(?:\s*-\s*({qty_re}))?(?:\s+|(?=[A-Za-zÄÖÜäöüß]))(.*)$", text)
    if m:
        first = _parse_quantity_number(m.group(1))
        second = _parse_quantity_number(m.group(2)) if m.group(2) else None
        if first is not None:
            quantity = (first + second) / 2 if second is not None else first
            rest = m.group(3).strip()
            # Unit can be whitespace-separated ("250 g Mehl") or glued ("250g Mehl").
            unit_match = re.match(r"^([A-Za-zÄÖÜäöüß]+)\.?\s*(.*)$", rest)
            if unit_match and unit_match.group(1).lower() in _KNOWN_UNITS:
                unit = unit_match.group(1)
                rest = unit_match.group(2).strip()
            text = rest

    text = text.strip(" ,;:-")
    if not text:
        return None
    return {"name": text, "quantity": float(quantity), "unit": unit}


def _clean_text(value: Any) -> Optional[str]:
    """Strip HTML tags, unescape HTML entities, and normalize whitespace."""
    if value is None:
        return None
    text = html_lib.unescape(str(value)).replace("\xa0", " ")
    text = html_lib.unescape(text)  # handle double-encoded entities
    text = re.sub(r"<[^>]+>", " ", text)
    text = re.sub(r"\s+", " ", text).strip()
    return text or None


def _clean_lines(value: Any) -> list[str]:
    """Split raw text into entity-unescaped, cleaned non-empty lines."""
    if value is None:
        return []
    text = html_lib.unescape(str(value)).replace("\xa0", " ")
    text = html_lib.unescape(text)
    text = re.sub(r"<br\s*/?>", "\n", text, flags=re.IGNORECASE)
    text = re.sub(r"</(?:p|li|div|h[1-6])>", "\n", text, flags=re.IGNORECASE)
    text = re.sub(r"<[^>]+>", " ", text)
    return [re.sub(r"\s+", " ", line).strip() for line in text.splitlines() if line.strip()]


def _extract_json_ld_objects(html: str) -> list[Any]:
    objects: list[Any] = []
    for match in _JSONLD_BLOCK_RE.finditer(html):
        raw = match.group(1).strip()
        if not raw:
            continue
        candidates = [raw, html_lib.unescape(raw)]
        cleaned = re.sub(r"^\s*(?:<!\[CDATA\[|<!--)|(?:\]\]>|-->\s*)$", "", raw.strip())
        if cleaned != raw:
            candidates.append(cleaned)
            candidates.append(html_lib.unescape(cleaned))
        for candidate in candidates:
            try:
                objects.append(json.loads(candidate))
                break
            except (ValueError, TypeError):
                continue
    return objects


def _find_recipe_node(node: Any) -> Optional[dict[str, Any]]:
    if isinstance(node, dict):
        t = node.get("@type")
        types = t if isinstance(t, list) else [t]
        if any(isinstance(x, str) and "recipe" in x.lower() for x in types):
            return node
        graph = node.get("@graph")
        if isinstance(graph, list):
            for child in graph:
                found = _find_recipe_node(child)
                if found is not None:
                    return found
        for key, value in node.items():
            if key in ("@graph", "mainEntity", "mainEntityOfPage"):
                found = _find_recipe_node(value)
                if found is not None:
                    return found
    elif isinstance(node, list):
        for child in node:
            found = _find_recipe_node(child)
            if found is not None:
                return found
    return None


def _extract_image_url(value: Any) -> Optional[str]:
    if isinstance(value, str):
        return html_lib.unescape(value.strip()) or None
    if isinstance(value, list) and value:
        return _extract_image_url(value[0])
    if isinstance(value, dict):
        return _extract_image_url(value.get("url") or value.get("@id"))
    return None


def _extract_instructions(value: Any) -> list[str]:
    """Flatten HowToStep / HowToSection / plain-text instructions."""
    steps: list[str] = []

    def walk(node: Any) -> None:
        if isinstance(node, str):
            for line in _clean_lines(node):
                steps.append(line)
        elif isinstance(node, list):
            for item in node:
                walk(item)
        elif isinstance(node, dict):
            types = node.get("@type")
            type_list = types if isinstance(types, list) else [types]
            typ = " ".join(str(t) for t in type_list if t)
            if "HowToSection" in typ and node.get("itemListElement"):
                walk(node["itemListElement"])
                return
            text = _clean_text(node.get("text") or node.get("name"))
            if text:
                steps.append(text)
            elif node.get("itemListElement"):
                walk(node["itemListElement"])

    walk(value)
    # Deduplicate while preserving order
    seen: set[str] = set()
    unique: list[str] = []
    for s in steps:
        if s not in seen:
            seen.add(s)
            unique.append(s)
    return unique


def _extract_tags(node: dict[str, Any]) -> list[str]:
    tags: list[str] = []
    keywords = node.get("keywords")
    if isinstance(keywords, str):
        tags.extend(t.strip() for t in keywords.split(",") if t.strip())
    elif isinstance(keywords, list):
        tags.extend(str(t).strip() for t in keywords if str(t).strip())
    cat = _clean_text(node.get("recipeCategory"))
    if cat and cat not in tags:
        tags.append(cat)
    return tags


def _recipe_result(
    *,
    name: str,
    source_url: str,
    description: Optional[str] = None,
    servings: Any = None,
    prep_minutes: Any = None,
    cook_minutes: Any = None,
    image_url: Optional[str] = None,
    tags: Optional[list[str]] = None,
    steps: Optional[list[str]] = None,
    ingredients: Optional[list[dict[str, Any]]] = None,
) -> dict[str, Any]:
    prep = parse_iso_duration_minutes(prep_minutes)
    cook = parse_iso_duration_minutes(cook_minutes)
    clean_steps = [s for s in (steps or []) if s]
    return {
        "name": name,
        "description": description,
        "servings": parse_servings(servings, default=2),
        "prep_minutes": prep if prep is not None else 20,
        "cook_minutes": cook if cook is not None else 0,
        "image_url": image_url,
        "source_url": source_url,
        "tags": tags or [],
        "steps": clean_steps,
        "instructions": "\n".join(clean_steps) if clean_steps else None,
        "ingredients": ingredients or [],
    }


def _extract_from_json_ld(html: str, source_url: str) -> Optional[dict[str, Any]]:
    """Layer 1: schema.org Recipe from JSON-LD script blocks."""
    recipe = _find_recipe_node(_extract_json_ld_objects(html))
    if recipe is None:
        return None
    name = _clean_text(recipe.get("name"))
    if not name:
        return None

    raw_ings = recipe.get("recipeIngredient")
    if not isinstance(raw_ings, list) or not raw_ings:
        raw_ings = recipe.get("ingredients") or []
    if isinstance(raw_ings, str):
        raw_ings = _clean_lines(raw_ings)
    ingredients: list[dict[str, Any]] = []
    for raw_ing in raw_ings:
        parsed = parse_german_ingredient(raw_ing)
        if parsed is not None:
            ingredients.append(parsed)

    return _recipe_result(
        name=name,
        source_url=source_url,
        description=_clean_text(recipe.get("description")),
        servings=recipe.get("recipeYield") or recipe.get("yield"),
        prep_minutes=recipe.get("prepTime") or recipe.get("preparationTime"),
        cook_minutes=recipe.get("cookTime") or recipe.get("cookingTime") or recipe.get("totalTime"),
        image_url=_extract_image_url(recipe.get("image")),
        tags=_extract_tags(recipe),
        steps=_extract_instructions(recipe.get("recipeInstructions") or recipe.get("instructions")),
        ingredients=ingredients,
    )


_ATTR_RE = re.compile(r"""([a-zA-Z_:][-\w:.]*)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""")


def _parse_html_tag(tag: str) -> dict[str, str]:
    return {
        m.group(1).lower(): html_lib.unescape(m.group(2) or m.group(3) or m.group(4) or "")
        for m in _ATTR_RE.finditer(tag)
    }


_TAG_TOKEN_RE = re.compile(r"<(/?)([a-zA-Z][-\w]*)\b([^>]*)>", re.DOTALL)
_VOID_TAGS = {"meta", "img", "link", "br", "hr", "input", "source"}


def _extract_microdata(html: str, source_url: str) -> Optional[dict[str, Any]]:
    """Layer 2: schema.org Microdata (itemprop=...) fallback."""
    props: dict[str, list[tuple[str, str]]] = {}
    # itemprop="name" is only recorded when inside an itemtype containing "Recipe";
    # other properties are collected as before.
    name_props: list[tuple[str, str]] = []
    # Stack of (tag_name, is_itemprop_element, buffer, attrs) for nested content collection
    stack: list[tuple[str, bool, list[str], dict[str, str]]] = []
    pos = 0

    def in_recipe_scope() -> bool:
        return any("recipe" in (attrs.get("itemtype") or "").lower() for _, _, _, attrs in stack)

    for m in _TAG_TOKEN_RE.finditer(html):
        # Accumulate text between tags into all open itemprop containers
        segment = html[pos:m.start()]
        if segment.strip():
            for _, is_prop, buf, _ in stack:
                if is_prop:
                    buf.append(segment)
        pos = m.end()

        closing, tag_name, attrs_raw = m.group(1), m.group(2).lower(), m.group(3)
        if closing:
            # Close up to the matching open tag
            for idx in range(len(stack) - 1, -1, -1):
                if stack[idx][0] == tag_name:
                    if stack[idx][1]:
                        attrs = stack[idx][3]
                        key = attrs.get("itemprop", "").strip().lower().rsplit("/", 1)[-1]
                        content = "".join(stack[idx][2])
                        if key == "name":
                            if in_recipe_scope():
                                name_props.append((tag_name, content))
                        elif key:
                            props.setdefault(key, []).append((tag_name, content))
                    del stack[idx:]
                    break
            continue

        attrs = _parse_html_tag(attrs_raw)
        itemprop = (attrs.get("itemprop") or "").strip().lower().rsplit("/", 1)[-1]
        attr_content = attrs.get("content") or attrs.get("value") or attrs.get("datetime")
        if itemprop and attr_content is not None:
            if itemprop == "name":
                if in_recipe_scope():
                    name_props.append((tag_name, attr_content))
            else:
                props.setdefault(itemprop, []).append((tag_name, attr_content))
            is_prop = False
        else:
            is_prop = bool(itemprop) and (itemprop != "name" or in_recipe_scope())
        if tag_name not in _VOID_TAGS and not attrs_raw.rstrip().endswith("/"):
            stack.append((tag_name, is_prop, [], attrs))

    def first_text(keys: tuple[str, ...]) -> Optional[str]:
        for key in keys:
            candidates = name_props if key == "name" else props.get(key, [])
            for _, content in candidates:
                clean = _clean_text(content)
                if clean:
                    return clean
        return None

    name = first_text(("name", "recipetitle", "title"))
    if not name:
        return None

    ingredients: list[dict[str, Any]] = []
    for key in ("recipeingredient", "ingredients"):
        for tag_name, content in props.get(key, []):
            lines = _clean_lines(content) if tag_name in ("ul", "ol", "div", "p") else [_clean_text(content)]
            for line in lines:
                if not line:
                    continue
                parsed = parse_german_ingredient(line)
                if parsed is not None:
                    ingredients.append(parsed)
        if ingredients:
            break

    steps: list[str] = []
    for key in ("recipeinstructions", "instructions", "steps"):
        for tag_name, content in props.get(key, []):
            lines = _clean_lines(content) if tag_name in ("ol", "ul", "div") else [_clean_text(content)]
            for line in lines:
                if line and line not in steps:
                    steps.append(line)
        if steps:
            break

    image = None
    for _, content in props.get("image", []):
        if content.strip().startswith(("http://", "https://", "//")):
            image = _extract_image_url(content.strip())
            break
    if not image:
        for tag_match in re.finditer(r"<(?:meta|img|link)\b[^>]*>", html, re.IGNORECASE):
            attrs = _parse_html_tag(tag_match.group(0))
            if "image" in (attrs.get("itemprop") or "").lower():
                image = _extract_image_url(attrs.get("content") or attrs.get("src") or attrs.get("href"))
                if image:
                    break

    tags: list[str] = []
    for key in ("keywords", "recipecategory"):
        for _, content in props.get(key, []):
            clean = _clean_text(content)
            if clean:
                tags.extend(t.strip() for t in clean.split(",") if t.strip())

    return _recipe_result(
        name=name,
        source_url=source_url,
        description=first_text(("description",)),
        servings=first_text(("recipeyield", "yield", "servings")),
        prep_minutes=first_text(("preptime", "preparationtime")),
        cook_minutes=first_text(("cooktime", "cookingtime", "totaltime")),
        image_url=image,
        tags=tags,
        steps=steps,
        ingredients=ingredients,
    )


_META_RE = re.compile(r"<meta\b[^>]*>", re.IGNORECASE)
_INGREDIENT_SECTION_RE = re.compile(
    r"<(?:h[1-6]|strong|b|p|div)[^>]*>\s*(?:zutaten|ingredients|zutatenliste)\b[^<]*</(?:h[1-6]|strong|b|p|div)>",
    re.IGNORECASE,
)
_STEP_SECTION_RE = re.compile(
    r"<(?:h[1-6]|strong|b|p|div)[^>]*>\s*(?:zubereitung|anleitung|instructions|methode)\b[^<]*</(?:h[1-6]|strong|b|p|div)>",
    re.IGNORECASE,
)


def _extract_opengraph_heuristic(html: str, source_url: str) -> Optional[dict[str, Any]]:
    """Layer 3: OpenGraph meta tags plus HTML ingredient/instruction lists."""
    metas: dict[str, str] = {}
    for m in _META_RE.finditer(html):
        attrs = _parse_html_tag(m.group(0))
        key = (attrs.get("property") or attrs.get("name") or "").strip().lower()
        if key and attrs.get("content"):
            metas.setdefault(key, attrs["content"])

    name = _clean_text(metas.get("og:title") or metas.get("twitter:title"))
    if not name:
        title_match = re.search(r"<title[^>]*>(.*?)</title>", html, re.IGNORECASE | re.DOTALL)
        name = _clean_text(title_match.group(1)) if title_match else None
    if not name:
        return None
    name = re.split(r"\s+[|–—-]\s+", name)[0].strip() or name

    list_re = re.compile(r"<(ul|ol)\b[^>]*>(.*?)</\1\s*>", re.IGNORECASE | re.DOTALL)
    li_re = re.compile(r"<li\b[^>]*>(.*?)</li\s*>", re.IGNORECASE | re.DOTALL)

    ing_marker = _INGREDIENT_SECTION_RE.search(html)
    step_marker = _STEP_SECTION_RE.search(html)
    search_from = ing_marker.start() if ing_marker else 0
    ingredients: list[dict[str, Any]] = []
    for lm in list_re.finditer(html, search_from):
        if step_marker and lm.start() >= step_marker.start():
            break
        candidates = [_clean_text(li.group(1)) for li in li_re.finditer(lm.group(2))]
        for line in candidates:
            if line:
                parsed = parse_german_ingredient(line)
                if parsed is not None:
                    ingredients.append(parsed)
        if ingredients:
            break

    steps: list[str] = []
    steps_from = step_marker.start() if step_marker else 0
    for lm in list_re.finditer(html, steps_from):
        candidates = [_clean_text(li.group(1)) for li in li_re.finditer(lm.group(2))]
        candidates = [c for c in candidates if c]
        if len(candidates) >= 2:
            steps = candidates
            break
    if not steps and step_marker:
        tail = html[step_marker.end():step_marker.end() + 20000]
        steps = _clean_lines(tail)[:30]

    return _recipe_result(
        name=name,
        source_url=source_url,
        description=_clean_text(metas.get("og:description") or metas.get("description")),
        image_url=_extract_image_url(metas.get("og:image") or metas.get("twitter:image")),
        tags=[t.strip() for t in (_clean_text(metas.get("article:tag")) or "").split(",") if t.strip()],
        steps=steps,
        ingredients=ingredients,
    )


def parse_recipe_html(html: str, source_url: str) -> dict[str, Any]:
    """Extract a recipe using JSON-LD, Microdata, then OpenGraph/HTML heuristics."""
    for extractor in (_extract_from_json_ld, _extract_microdata, _extract_opengraph_heuristic):
        result = extractor(html, source_url)
        if result is not None:
            return result
    raise ValueError("No recipe metadata found")


MAX_FETCH_BYTES = 2 * 1024 * 1024
MAX_DECOMPRESSION_RATIO = 20


def _max_decoded_bytes(wire_len: int) -> int:
    """Bound decompressed output to both 2 MiB and 20x the compressed wire size."""
    return min(MAX_FETCH_BYTES, max(1024, wire_len) * MAX_DECOMPRESSION_RATIO)


def _bounded_decompress(raw: bytes, wbits: int, max_length: int) -> bytes:
    """Decompress with an explicit max_length so a zip bomb cannot allocate unbounded memory."""
    decomp = zlib.decompressobj(wbits)
    out = decomp.decompress(raw, max_length)
    if decomp.unconsumed_tail or (len(out) >= max_length and not decomp.eof):
        raise ValueError("decompression ratio too large")
    return out


def _decode_http_body(
    raw: bytes,
    content_encoding: Optional[str],
    charset: Optional[str],
    *,
    max_length: Optional[int] = None,
) -> str:
    limit = max_length if max_length is not None else _max_decoded_bytes(len(raw))
    encoding = (content_encoding or "").strip().lower()
    decoded = raw
    if "gzip" in encoding:
        try:
            decoded = _bounded_decompress(raw, 16 + zlib.MAX_WBITS, limit)
        except (OSError, EOFError, zlib.error):
            pass
    elif "deflate" in encoding:
        for wbits in (zlib.MAX_WBITS, -zlib.MAX_WBITS):
            try:
                decoded = _bounded_decompress(raw, wbits, limit)
                break
            except (OSError, EOFError, zlib.error):
                pass
    if len(decoded) > limit or len(decoded) > MAX_FETCH_BYTES:
        raise ValueError("decompression ratio too large")
    header_charset = (charset or "").strip().lower()
    if not header_charset:
        # Prefer an explicit HTML meta charset if present
        meta = re.search(rb"""<meta[^>]+charset=["']?([a-zA-Z0-9_-]+)""", decoded[:4096], re.IGNORECASE)
        if meta:
            header_charset = meta.group(1).decode("ascii", errors="ignore").lower()
    for candidate in (header_charset, "utf-8", "cp1252", "latin-1"):
        if not candidate:
            continue
        try:
            return decoded.decode(candidate)
        except (LookupError, UnicodeDecodeError):
            continue
    return decoded.decode("utf-8", errors="replace")


def _read_bounded_response(resp: Any) -> tuple[bytes, Any]:
    """Read an outbound HTTP response with a hard wire cap and check Content-Length."""
    headers = getattr(resp, "headers", None)
    cl = headers.get("Content-Length") if hasattr(headers, "get") else None
    if cl is not None:
        try:
            cl_int = int(cl)
        except (TypeError, ValueError):
            cl_int = None
        if cl_int is not None and cl_int > MAX_FETCH_BYTES:
            raise ValueError("response too large")
    try:
        raw = resp.read(MAX_FETCH_BYTES + 1)
    except TypeError:  # minimal test doubles with a no-arg read()
        raw = resp.read()
    if len(raw) > MAX_FETCH_BYTES:
        raise ValueError("response too large")
    return raw, headers


def _read_and_decode_bounded(resp: Any) -> str:
    raw, headers = _read_bounded_response(resp)
    decoded = _decode_http_body(
        raw,
        headers.get("Content-Encoding") if hasattr(headers, "get") else None,
        headers.get_content_charset() if hasattr(headers, "get_content_charset") else None,
        max_length=_max_decoded_bytes(len(raw)),
    )
    decoded_len = len(decoded.encode("utf-8", "replace"))
    if decoded_len > MAX_FETCH_BYTES or (raw and decoded_len > max(1024, len(raw)) * MAX_DECOMPRESSION_RATIO):
        raise ValueError("decompression ratio too large")
    return decoded


_PRIVATE_NETWORKS = [
    ipaddress.ip_network("10.0.0.0/8"),
    ipaddress.ip_network("172.16.0.0/12"),
    ipaddress.ip_network("192.168.0.0/16"),
    ipaddress.ip_network("127.0.0.0/8"),
    ipaddress.ip_network("169.254.0.0/16"),
    ipaddress.ip_network("0.0.0.0/32"),
    ipaddress.ip_network("::1/128"),
    ipaddress.ip_network("fc00::/7"),
    ipaddress.ip_network("fe80::/10"),
]


def _is_safe_ip(ip: str) -> bool:
    try:
        addr = ipaddress.ip_address(ip)
    except ValueError:
        return False
    if not addr.is_global:
        return False
    for net in _PRIVATE_NETWORKS:
        if addr in net:
            return False
    return True


# Injectable seams for hermetic tests (production defaults are the real libc/OpenerDirector).
_resolve_addrinfo = socket.getaddrinfo
_build_opener = urllib.request.build_opener

_NUMERIC_IPV4_RE = re.compile(r"^[0-9a-fA-FxX.]+$")


def _allow_insecure_import() -> bool:
    return os.environ.get("FRIDGETRACK_ALLOW_INSECURE_IMPORT", "").strip().lower() in (
        "1",
        "true",
        "yes",
        "on",
    )


def _numeric_alternate_ipv4(host: str) -> str | None:
    """Canonicalize numeric-alternate IPv4 literals (0177.0.0.1, 2130706433, 0x7f000001).

    Returns None for ordinary hostnames. Raises ValueError for numeric-looking hosts
    that cannot be parsed as IPv4 so they cannot slip through to DNS.
    """
    stripped = host.strip("[]")
    if not _NUMERIC_IPV4_RE.fullmatch(stripped) or not any(c.isdigit() for c in stripped):
        return None
    try:
        return socket.inet_ntoa(socket.inet_aton(stripped))
    except OSError as exc:
        raise ValueError("invalid numeric IP literal") from exc


def _validate_safe_host(
    host: str,
    *,
    error_type: type[Exception] = ValueError,
    allow_insecure_localhost: bool = False,
) -> str:
    """Resolve and validate a host, returning the exact IP that must be connected to (H1).

    Every DNS answer is validated; the returned IP is pinned at connect time so
    urllib cannot resolve the hostname a second time (DNS rebinding / TOCTOU).
    """
    lowered = host.lower().strip("[]")
    if lowered.endswith("."):  # strip a single trailing dot (FQDN root label)
        lowered = lowered[:-1]
    if not lowered:
        raise error_type("hostname not allowed")
    dev_local = allow_insecure_localhost and lowered in ("localhost", "127.0.0.1", "::1")
    if not dev_local and (
        lowered in ("localhost", "metadata.google.internal") or lowered.endswith(".local")
    ):
        raise error_type("hostname not allowed")
    # Reject numeric-alternate IPv4 literals before DNS
    try:
        alternate = _numeric_alternate_ipv4(lowered)
    except ValueError as exc:
        raise error_type(str(exc)) from exc
    if alternate is not None:
        lowered = alternate
    # Literal IP: validate directly without DNS
    try:
        ipaddress.ip_address(lowered)
    except ValueError:
        pass
    else:
        if not dev_local and not _is_safe_ip(lowered):
            raise error_type("host resolves to non-global address")
        return lowered
    try:
        infos = _resolve_addrinfo(lowered, None)
    except (socket.gaierror, UnicodeError, ValueError) as exc:
        raise error_type(f"DNS resolution failed: {exc}") from exc
    if not infos:
        raise error_type("host did not resolve")
    pinned_ip: Optional[str] = None
    for info in infos:
        ip = info[4][0]
        if not dev_local and not _is_safe_ip(ip):
            raise error_type("host resolves to non-global address")
        if pinned_ip is None:
            pinned_ip = ip
    return pinned_ip or ""


class _PinState:
    """Shared mutable pin updated for every redirect hop."""

    def __init__(self, ip: str):
        self.ip = ip


class _PinnedHTTPConnection(http.client.HTTPConnection):
    """Connect to the validated IP while keeping the original Host header."""

    def __init__(self, host: str, *args, pinned_ip: Optional[str] = None, **kwargs):
        super().__init__(host, *args, **kwargs)
        self._pinned_ip = pinned_ip or host

    def connect(self) -> None:
        original_host = self.host
        self.host = self._pinned_ip
        try:
            super().connect()
        finally:
            self.host = original_host


class _PinnedHTTPSConnection(http.client.HTTPSConnection):
    """Connect to the validated IP while preserving SNI and certificate verification."""

    def __init__(self, host: str, *args, pinned_ip: Optional[str] = None, **kwargs):
        super().__init__(host, *args, **kwargs)
        self._pinned_ip = pinned_ip or host

    def connect(self) -> None:
        original_host = self.host
        self.host = self._pinned_ip
        try:
            http.client.HTTPConnection.connect(self)
        finally:
            self.host = original_host
        server_hostname = self._tunnel_host or original_host
        self.sock = self._context.wrap_socket(self.sock, server_hostname=server_hostname)


class _PinnedHTTPHandler(urllib.request.HTTPHandler):
    def __init__(self, pin_state: _PinState):
        super().__init__()
        self._pin_state = pin_state

    def http_open(self, req):
        pin = self._pin_state.ip

        def connection_factory(host, *args, **kwargs):
            return _PinnedHTTPConnection(host, *args, pinned_ip=pin, **kwargs)

        return self.do_open(connection_factory, req)


class _PinnedHTTPSHandler(urllib.request.HTTPSHandler):
    def __init__(self, pin_state: _PinState):
        super().__init__()
        self._pin_state = pin_state

    def https_open(self, req):
        pin = self._pin_state.ip

        def connection_factory(host, *args, **kwargs):
            return _PinnedHTTPSConnection(host, *args, pinned_ip=pin, **kwargs)

        return self.do_open(connection_factory, req)


class _SafeRedirectHandler(urllib.request.HTTPRedirectHandler):
    max_redirections = 3

    def __init__(self, pin_state: Optional[_PinState] = None):
        super().__init__()
        self._pin_state = pin_state if pin_state is not None else _PinState("")

    def redirect_request(self, req, fp, code, msg, headers, newurl):
        if len(getattr(req, "redirect_dict", {})) >= 3:
            raise urllib.error.URLError("too many redirects")
        # Resolve relative Location headers before validating the hop
        resolved = urllib.parse.urljoin(req.full_url, newurl)
        parsed = urllib.parse.urlparse(resolved)
        if parsed.scheme != "https":
            raise urllib.error.URLError("redirect to disallowed scheme")
        if parsed.username or parsed.password:
            raise urllib.error.URLError("redirect URL contains credentials")
        try:
            port = parsed.port
        except ValueError as exc:
            raise urllib.error.URLError("redirect URL has invalid port") from exc
        if port not in (None, 443):
            raise urllib.error.URLError("redirect URL has non-default port")
        host = parsed.hostname
        if not host:
            raise urllib.error.URLError("redirect without host")
        # Re-validate and re-pin every hop
        self._pin_state.ip = _validate_safe_host(host, error_type=urllib.error.URLError)
        return super().redirect_request(req, fp, code, msg, headers, resolved)


def _safe_urlopen(url: str | urllib.request.Request, timeout: float = 10.0):
    if isinstance(url, urllib.request.Request):
        req = url
        url_str = req.full_url
    else:
        url_str = url
    parsed = urllib.parse.urlparse(url_str)
    host = parsed.hostname
    if not host:
        raise ValueError("missing host")
    if parsed.username or parsed.password:
        raise ValueError("url must not contain credentials")
    try:
        port = parsed.port
    except ValueError as exc:
        raise ValueError("url has invalid port") from exc
    dev_localhost = (
        _allow_insecure_import()
        and parsed.scheme == "http"
        and host.lower().rstrip(".") in ("localhost", "127.0.0.1", "::1")
    )
    if parsed.scheme != "https" and not dev_localhost:
        raise ValueError("only https:// URLs are allowed")
    if not dev_localhost and port not in (None, 443):
        raise ValueError("url has non-default port")
    pinned_ip = _validate_safe_host(host, allow_insecure_localhost=dev_localhost)
    pin_state = _PinState(pinned_ip)
    opener = _build_opener(
        _SafeRedirectHandler(pin_state),
        _PinnedHTTPHandler(pin_state),
        _PinnedHTTPSHandler(pin_state),
        urllib.request.ProxyHandler({}),
    )
    if isinstance(url, urllib.request.Request):
        return opener.open(req, timeout=timeout)
    req = urllib.request.Request(
        url,
        headers={
            "User-Agent": IMPORT_USER_AGENT,
            "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
            "Accept-Language": "de-DE,de;q=0.9",
            "Accept-Encoding": "gzip, deflate",
        },
    )
    return opener.open(req, timeout=timeout)


def _fetch_recipe_html_sync(url: str) -> str:
    with _safe_urlopen(url, timeout=10.0) as resp:
        return _read_and_decode_bounded(resp)


async def import_recipe_from_url(url: str) -> dict[str, Any]:
    html = await asyncio.to_thread(_fetch_recipe_html_sync, url)
    return parse_recipe_html(html, url)


# ---------------------------------------------------------------------------
# Instagram Reel / Post recipe extraction
# ---------------------------------------------------------------------------

_INSTAGRAM_URL_RE = re.compile(
    r"(?:https?://)?(?:www\.)?instagram\.com/(reel|reels|p)/([A-Za-z0-9_-]+)/?(?:[?#].*)?",
    re.IGNORECASE,
)
_INSTAGRAM_BROWSER_HEADERS = {
    "User-Agent": (
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 "
        "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    ),
    "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
    "Accept-Language": "de-DE,de;q=0.9,en-US;q=0.8,en;q=0.7",
    "Accept-Encoding": "gzip, deflate",
    "Referer": "https://www.instagram.com/",
    "X-Requested-With": "XMLHttpRequest",
}


def _is_instagram_url(url: str) -> bool:
    return _INSTAGRAM_URL_RE.fullmatch((url or "").strip()) is not None


def _clean_instagram_caption(raw: str) -> str:
    """Remove hashtag blocks, normalize bullets/emojis and collapse whitespace."""
    text = html_lib.unescape(raw or "").replace("\xa0", " ")
    lines: list[str] = []
    for line in text.splitlines():
        stripped = line.strip()
        if not stripped:
            continue
        # Drop pure hashtag lines and inline trailing hashtag blocks
        stripped = re.sub(r"(?:\s*#[\wäöüÄÖÜß]+)+\s*$", "", stripped).strip()
        if not stripped or stripped.startswith("#"):
            continue
        # Normalize common bullet glyphs and leading decorative emojis
        stripped = re.sub(r"^[\s•·▪▫◦‣⁃*-]+", "", stripped).strip()
        stripped = re.sub(r"^[\U0001F300-\U0001FAFF\u2600-\u27BF]+\s*", "", stripped).strip()
        if re.match(
            r"^(?:follow|folge|save|merk|like|share|teil|comment|kommentier|abonnier|"
            r"link in bio|mehr rezepte|mehr ideen)\b",
            stripped,
            re.IGNORECASE,
        ):
            continue
        if stripped:
            lines.append(stripped)
    return "\n".join(lines)


_YT_DLP_URL_RE = re.compile(r"^https://(www\.)?instagram\.com/(reel|reels|p)/[A-Za-z0-9_-]+/?$")


def _yt_dlp_instagram_metadata(url: str) -> Optional[dict[str, Any]]:
    """Strategy 1: yt-dlp JSON metadata (no media download)."""
    if os.environ.get("FRIDGETRACK_DISABLE_YTDLP", "").strip().lower() in ("1", "true", "yes", "on"):
        return None
    if not _YT_DLP_URL_RE.fullmatch(url or ""):
        return None
    yt_dlp = shutil.which("yt-dlp")
    if not yt_dlp:
        return None
    try:
        proc = subprocess.run(
            [
                yt_dlp,
                "--no-config",
                "--ignore-config",
                "--simulate",
                "--no-playlist",
                "--dump-single-json",
                "--no-download",
                "--no-warnings",
                "--socket-timeout",
                "10",
                url,
            ],
            capture_output=True,
            text=True,
            timeout=25,
            check=False,
        )
    except (OSError, subprocess.SubprocessError):
        return None
    if proc.returncode != 0 or not proc.stdout.strip():
        return None
    try:
        data = json.loads(proc.stdout)
    except ValueError:
        return None
    if not isinstance(data, dict):
        return None
    return {
        "description": data.get("description"),
        "title": data.get("title"),
        "thumbnail": data.get("thumbnail"),
        "uploader": data.get("uploader"),
    }


def _extract_meta_content(html_doc: str, *keys: str) -> Optional[str]:
    for m in _META_RE.finditer(html_doc):
        attrs = _parse_html_tag(m.group(0))
        attr_key = (attrs.get("property") or attrs.get("name") or "").strip().lower()
        if attr_key in keys and attrs.get("content"):
            return html_lib.unescape(attrs["content"])
    return None


def _embed_instagram_metadata(url: str) -> dict[str, Any]:
    """Strategy 2: public embed/captioned page fallback."""
    m = _INSTAGRAM_URL_RE.fullmatch((url or "").strip())
    if m is None:
        return {}
    kind, shortcode = m.group(1).lower(), m.group(2)
    folder = "reel" if kind.startswith("reel") else "p"
    embed_url = f"https://www.instagram.com/{folder}/{shortcode}/embed/captioned/"

    req = urllib.request.Request(embed_url, headers=_INSTAGRAM_BROWSER_HEADERS)
    with _safe_urlopen(req, timeout=10.0) as resp:
        page = _read_and_decode_bounded(resp)

    caption: Optional[str] = None
    # 1) Rendered caption block (embed HTML uses escaped markup inside .Caption)
    caption_block = re.search(
        r'class="[^"]*\bCaption\b[^"]*"[^>]*>(.*?)</(?:div|span|pre)>',
        page,
        re.IGNORECASE | re.DOTALL,
    )
    if caption_block:
        block = caption_block.group(1)
        block = re.sub(r"<(?:br\s*/?|/p|/div|/li)\s*>", "\n", block, flags=re.IGNORECASE)
        block = html_lib.unescape(re.sub(r"<[^>]+>", " ", block))
        caption = "\n".join(line.strip() for line in block.splitlines() if line.strip()) or None

    # 2) Embedded JSON caption field
    if not caption:
        json_caption = re.search(
            r'"caption"\s*:\s*\{[^}]*?"text"\s*:\s*"((?:[^"\\]|\\.)*)"',
            page,
            re.DOTALL,
        )
        if json_caption:
            try:
                caption = json.loads(f'"{json_caption.group(1)}"')
            except ValueError:
                caption = json_caption.group(1)
            caption = html_lib.unescape(caption or "")

    # 3) Meta description / OpenGraph description
    if not caption:
        caption = _extract_meta_content(
            page, "og:description", "description", "twitter:description"
        )
        if caption:
            caption = html_lib.unescape(caption)

    image = _extract_image_url(_extract_meta_content(page, "og:image", "twitter:image"))
    title = _extract_meta_content(page, "og:title", "twitter:title")
    uploader = None
    uploader_match = re.search(r'"uploader"\s*:\s*"([^"]+)"', page)
    if uploader_match:
        uploader = uploader_match.group(1)

    return {
        "description": caption,
        "title": title,
        "thumbnail": image,
        "uploader": uploader,
    }


def _get_instagram_metadata(url: str) -> dict[str, Any]:
    """Try yt-dlp first, then the embed/captioned HTML fallback."""
    meta = _yt_dlp_instagram_metadata(url)
    if meta and (meta.get("description") or meta.get("title")):
        return meta
    embed_meta = _embed_instagram_metadata(url)
    if meta:
        for key, value in embed_meta.items():
            if not meta.get(key) and value:
                meta[key] = value
        return meta
    return embed_meta


def import_instagram_recipe(url: str) -> dict[str, Any]:
    """Extract a recipe from an Instagram Reel/Post caption."""
    meta = _get_instagram_metadata(url)
    caption = _clean_instagram_caption(
        meta.get("description") or meta.get("title") or ""
    )
    if not caption:
        raise ValueError("Could not extract a caption from Instagram URL")

    parsed = parse_recipe_from_text(caption)
    if meta.get("thumbnail"):
        parsed["image_url"] = _extract_image_url(meta["thumbnail"]) or meta["thumbnail"]
    parsed["source_url"] = url
    if not parsed.get("description"):
        cleaned_desc = _clean_instagram_caption(meta.get("description") or "")
        if cleaned_desc:
            parsed["description"] = cleaned_desc[:500]
    return parsed


async def import_recipe_from_any_url(url: str) -> dict[str, Any]:
    """Dispatch Instagram URLs to the caption extractor, others to HTML recipe parsing."""
    if _is_instagram_url(url):
        return await asyncio.to_thread(import_instagram_recipe, url)
    return await import_recipe_from_url(url)


# ---------------------------------------------------------------------------
# Recipe text / OCR parser
# ---------------------------------------------------------------------------

_TEXT_SERVINGS_RE = re.compile(
    r"(?:für\s+)?(\d+)\s*(?:portionen?|personen?|pers\.?|pax|servings?)\b",
    re.IGNORECASE,
)
_TEXT_PREP_RE = re.compile(
    r"(\d+)\s*(?:min\.?|minuten|minutes?)\b",
    re.IGNORECASE,
)
_TEXT_SECTION_RE = re.compile(
    r"^(?:zutaten|ingredients|zutatenliste|zubereitung|anleitung|instructions|methode|steps)\b\s*:?\s*$",
    re.IGNORECASE,
)
_TEXT_ING_SECTION_RE = re.compile(r"^(?:zutaten|ingredients|zutatenliste)\b", re.IGNORECASE)
_TEXT_STEP_SECTION_RE = re.compile(r"^(?:zubereitung|anleitung|instructions|methode|steps)\b", re.IGNORECASE)
_TEXT_NUMBERED_RE = re.compile(r"^\s*\d+[.)]\s+(.+)$")
_TEXT_BULLET_RE = re.compile(r"^\s*[-*•·]\s*(.+)$")
_TEXT_QUANTITY_LINE_RE = re.compile(
    r"^\s*(?:\d+(?:[.,]\d+)?\s*[½¼¾⅓⅔]?|\d+\s+\d+/\d+|\d+/\d+|[½¼¾⅓⅔])\s+"
)


def parse_recipe_from_text(raw_text: str) -> dict[str, Any]:
    """Parse OCR / pasted recipe text into the same shape as parse_recipe_html."""
    text = html_lib.unescape(raw_text or "").replace("\xa0", " ")
    text = re.sub(r"[ \t]+", " ", text)
    lines = [line.strip() for line in text.splitlines() if line.strip()]
    joined = "\n".join(lines)

    # Title: first non-empty meaningful line (skip metadata-only headers)
    title: Optional[str] = None
    for line in lines:
        cleaned = re.sub(r"^\s*(?:rezept|recipe)\s*[:\-]\s*", "", line, flags=re.IGNORECASE).strip()
        if not cleaned:
            continue
        if _TEXT_SECTION_RE.match(cleaned) or _TEXT_NUMBERED_RE.match(cleaned):
            continue
        if re.fullmatch(r"[\d\s,.:;/a-zA-Z]+", cleaned) and _TEXT_SERVINGS_RE.search(cleaned):
            continue
        title = cleaned
        break
    if not title:
        raise ValueError("No recipe text found")

    servings_match = _TEXT_SERVINGS_RE.search(joined)
    servings = parse_servings(int(servings_match.group(1)) if servings_match else None, default=2)

    prep_match = _TEXT_PREP_RE.search(joined)
    prep_minutes = int(prep_match.group(1)) if prep_match else 20

    # Section split
    ing_start: Optional[int] = None
    step_start: Optional[int] = None
    for idx, line in enumerate(lines):
        if _TEXT_ING_SECTION_RE.match(line) and ing_start is None:
            ing_start = idx
        elif _TEXT_STEP_SECTION_RE.match(line) and step_start is None:
            step_start = idx

    def section_lines(start: Optional[int], stop: Optional[int]) -> list[str]:
        if start is None:
            return []
        end = stop if stop is not None and stop > start else len(lines)
        out = []
        for line in lines[start + 1:end]:
            if _TEXT_SECTION_RE.match(line):
                break
            stripped = _TEXT_BULLET_RE.sub(r"\1", line).strip()
            numbered = _TEXT_NUMBERED_RE.match(stripped)
            if numbered:
                stripped = numbered.group(1).strip()
            if stripped:
                out.append(stripped)
        return out

    if ing_start is not None and step_start is not None and ing_start < step_start:
        ing_lines = section_lines(ing_start, step_start)
        step_lines = section_lines(step_start, None)
    elif ing_start is not None:
        ing_lines = section_lines(ing_start, step_start)
        step_lines = []
    else:
        ing_lines = []
        step_lines = []

    # Fallback heuristics when no explicit section headers exist
    if not ing_lines:
        for line in lines[1:]:
            if _TEXT_SECTION_RE.match(line):
                break
            if _TEXT_NUMBERED_RE.match(line):
                break
            if _TEXT_SERVINGS_RE.search(line) or _TEXT_PREP_RE.search(line):
                continue
            stripped = _TEXT_BULLET_RE.sub(r"\1", line).strip()
            if _TEXT_QUANTITY_LINE_RE.match(stripped) or _TEXT_BULLET_RE.match(line):
                ing_lines.append(stripped)
        ing_lines = ing_lines[:40]

    if not step_lines:
        for line in lines:
            numbered = _TEXT_NUMBERED_RE.match(line)
            if numbered:
                step_lines.append(numbered.group(1).strip())
        if not step_lines and step_start is not None:
            step_lines = section_lines(step_start, None)

    ingredients: list[dict[str, Any]] = []
    for line in ing_lines:
        parsed = parse_german_ingredient(line)
        if parsed is not None:
            ingredients.append(parsed)
    steps = [s for s in step_lines if s]

    return _recipe_result(
        name=title,
        source_url=None,
        servings=servings,
        prep_minutes=prep_minutes,
        steps=steps,
        ingredients=ingredients,
    )

