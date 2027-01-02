"""Integration and unit tests for FridgeTrack backend."""

from __future__ import annotations

import gzip
import hashlib
import json
import urllib.error
import urllib.parse
import zlib
from datetime import date, timedelta
from unittest.mock import patch

import pytest
from fastapi.testclient import TestClient

import app as app_module


@pytest.fixture()
def client(tmp_path, monkeypatch):
    db_file = tmp_path / "test_fridgetrack.db"
    monkeypatch.setenv("FRIDGETRACK_DB_PATH", str(db_file))
    app_module.init_db(str(db_file))
    with TestClient(app_module.app) as c:
        yield c


def test_health(client: TestClient):
    resp = client.get("/api/health")
    assert resp.status_code == 200
    assert resp.json() == {"status": "ok", "version": "2.5.0"}


def test_inventory_crud_sorting_and_filters(client: TestClient):
    today = date.today()
    expired_date = (today - timedelta(days=2)).isoformat()
    soon_date = (today + timedelta(days=2)).isoformat()
    fresh_date = (today + timedelta(days=10)).isoformat()

    r1 = client.post(
        "/api/items",
        json={"name": "Milch", "location": "fridge", "expiry_date": soon_date, "quantity": 2},
    )
    r2 = client.post(
        "/api/items",
        json={"name": "Joghurt", "location": "fridge", "expiry_date": expired_date, "quantity": 1},
    )
    r3 = client.post(
        "/api/items",
        json={"name": "Nudeln", "location": "pantry", "expiry_date": fresh_date, "quantity": 3},
    )
    r4 = client.post(
        "/api/items",
        json={"name": "Salz", "location": "pantry", "expiry_date": None, "quantity": 1},
    )
    assert r1.status_code == 201
    assert r2.status_code == 201
    assert r3.status_code == 201
    assert r4.status_code == 201

    # Sorted by expiry_date ASC with nulls last
    items = client.get("/api/items").json()
    assert [it["name"] for it in items] == ["Joghurt", "Milch", "Nudeln", "Salz"]
    assert [it["expiry_status"] for it in items] == ["expired", "soon", "fresh", "none"]

    # Location filter
    pantry = client.get("/api/items?location=pantry").json()
    assert [it["name"] for it in pantry] == ["Nudeln", "Salz"]

    # Search filter
    search = client.get("/api/items?search=jog").json()
    assert [it["name"] for it in search] == ["Joghurt"]

    # Expiring within 3 days filter
    expiring = client.get("/api/items?expiring_days=3").json()
    assert [it["name"] for it in expiring] == ["Joghurt", "Milch"]

    # Update item
    milch_id = r1.json()["id"]
    upd = client.put(f"/api/items/{milch_id}", json={"quantity": 5, "notes": "Vollmilch"})
    assert upd.status_code == 200
    assert upd.json()["quantity"] == 5
    assert upd.json()["notes"] == "Vollmilch"

    # Adjust -1 then delete via adjust to 0 with auto_add_to_shopping
    adj1 = client.post(f"/api/items/{milch_id}/adjust", json={"delta": -1, "auto_add_to_shopping": True})
    assert adj1.status_code == 200
    assert adj1.json()["deleted"] is False
    assert adj1.json()["item"]["quantity"] == 4

    joghurt_id = r2.json()["id"]
    adj2 = client.post(f"/api/items/{joghurt_id}/adjust", json={"delta": -1, "auto_add_to_shopping": True})
    assert adj2.status_code == 200
    assert adj2.json()["deleted"] is True
    assert adj2.json()["shopping_item"]["name"] == "Joghurt"

    # Delete item directly
    nudeln_id = r3.json()["id"]
    del_resp = client.delete(f"/api/items/{nudeln_id}")
    assert del_resp.status_code == 200
    assert client.delete(f"/api/items/{nudeln_id}").status_code == 404


def test_action_qr_codes(client: TestClient):
    r_in = client.post("/api/scan", json={"code": "FRIDGE:MODE:IN"})
    assert r_in.status_code == 200
    assert r_in.json() == {"action": "mode_change", "mode": "in", "message": "Modus: Einlagern"}

    r_out = client.post("/api/scan", json={"code": "FRIDGE:MODE:OUT"})
    assert r_out.status_code == 200
    assert r_out.json() == {"action": "mode_change", "mode": "out", "message": "Modus: Entnehmen"}


def test_lookup_cache_and_fefo_scan(client: TestClient):
    fake_off_payload = json.dumps(
        {
            "status": 1,
            "product": {
                "product_name_de": "Haferdrink Barista",
                "brands": "Oatly",
                "categories": "Milchalternativen, Getränke",
                "quantity": "1L",
                "image_front_url": "https://example.com/oatly.jpg",
            },
        }
    ).encode("utf-8")

    class FakeResp:
        status = 200
        headers = {}

        def read(self):
            return fake_off_payload

        def __enter__(self):
            return self

        def __exit__(self, *args):
            return False

    with patch("services._safe_urlopen", return_value=FakeResp()) as mock_open:
        res1 = client.get("/api/lookup/7394376616501")
        assert res1.status_code == 200
        data1 = res1.json()
        assert data1["found"] is True
        assert data1["name"] == "Oatly Haferdrink Barista"
        assert data1["brand"] == "Oatly"
        assert data1["category"] == "Milchalternativen"
        assert data1["unit"] == "1L"
        assert data1["image_url"] == "https://example.com/oatly.jpg"
        assert mock_open.call_count == 1
        req = mock_open.call_args[0][0]
        assert req.full_url.startswith("https://world.openfoodfacts.org/api/v2/product/7394376616501.json?")
        assert "fields=" in req.full_url
        assert "product_name_de" in req.full_url
        assert "categories_tags" in req.full_url
        assert req.get_header("User-agent") == "FridgeTrack/1.0 (http://localhost:8790)"
        assert mock_open.call_args[1]["timeout"] == 6.0

        # Second call hits local products cache
        res2 = client.get("/api/lookup/7394376616501")
        assert res2.status_code == 200
        assert res2.json()["name"] == "Oatly Haferdrink Barista"
        assert mock_open.call_count == 1

    # Scan in two batches with different expiry dates
    later = (date.today() + timedelta(days=20)).isoformat()
    sooner = (date.today() + timedelta(days=5)).isoformat()

    s1 = client.post(
        "/api/scan",
        json={"code": "7394376616501", "mode": "in", "quantity": 1, "expiry_date": later},
    )
    assert s1.status_code == 200
    assert s1.json()["action"] == "created"
    assert s1.json()["item"]["name"] == "Oatly Haferdrink Barista"

    s2 = client.post(
        "/api/scan",
        json={"code": "7394376616501", "mode": "in", "quantity": 2, "expiry_date": sooner},
    )
    assert s2.status_code == 200
    assert s2.json()["action"] == "created"

    # Scan in again with same expiry_date -> increments
    s3 = client.post(
        "/api/scan",
        json={"code": "7394376616501", "mode": "in", "quantity": 1, "expiry_date": later},
    )
    assert s3.status_code == 200
    assert s3.json()["action"] == "incremented"
    assert s3.json()["item"]["quantity"] == 2

    # Scan out -> FEFO takes from `sooner` first
    out1 = client.post("/api/scan", json={"code": "7394376616501", "mode": "out", "quantity": 1})
    assert out1.status_code == 200
    assert out1.json()["item"]["expiry_date"] == sooner
    assert out1.json()["item"]["quantity"] == 1

    # Scan out again -> `sooner` hits 0 and is removed & added to shopping list
    out2 = client.post(
        "/api/scan",
        json={"code": "7394376616501", "mode": "out", "quantity": 1, "auto_add_to_shopping": True},
    )
    assert out2.status_code == 200
    assert out2.json()["action"] == "removed"
    assert out2.json()["shopping_item"]["name"] == "Oatly Haferdrink Barista"

    remaining = client.get("/api/items?search=Haferdrink").json()
    assert len(remaining) == 1
    assert remaining[0]["expiry_date"] == later
    assert remaining[0]["quantity"] == 2


def test_shopping_crud_and_checkout(client: TestClient):
    s1 = client.post("/api/shopping", json={"name": "Äpfel", "quantity": 4, "checked": True})
    s2 = client.post("/api/shopping", json={"name": "Brot", "quantity": 1, "checked": False})
    assert s1.status_code == 201
    assert s2.status_code == 201

    s2_id = s2.json()["id"]
    upd = client.put(f"/api/shopping/{s2_id}", json={"checked": True})
    assert upd.status_code == 200
    assert upd.json()["checked"] is True

    # Uncheck Brot so only Äpfel is checked out
    client.put(f"/api/shopping/{s2_id}", json={"checked": False})

    co = client.post("/api/shopping/checkout", json={"store": "REWE", "total_cents": 350})
    assert co.status_code == 200
    assert co.json()["moved_count"] == 1
    assert co.json()["receipt_id"] is not None

    remaining_shopping = client.get("/api/shopping").json()
    assert [it["name"] for it in remaining_shopping] == ["Brot"]

    inv = client.get("/api/items?search=Äpfel").json()
    assert len(inv) == 1
    assert inv[0]["quantity"] == 4


def test_empty_fresh_database(client: TestClient):
    assert client.get("/api/items").json() == []
    assert client.get("/api/recipes").json() == []
    assert client.get("/api/shopping").json() == []
    assert client.get("/api/meal-plan").json() == []
    assert client.get("/api/receipts").json() == []


def _create_omelett(client: TestClient) -> dict:
    cr = client.post(
        "/api/recipes",
        json={
            "name": "Gemüse-Omelett",
            "servings": 2,
            "prep_minutes": 10,
            "cook_minutes": 15,
            "image_url": "https://example.com/omelett.jpg",
            "source_url": "https://example.com/rezept/omelett",
            "steps": ["Eier verquirlen", "Gemüse anbraten", "Stocken lassen"],
            "ingredients": [
                {"name": "Eier", "quantity": 3, "unit": "Stk"},
                {"name": "Milch", "quantity": 50, "unit": "ml"},
                {"name": "Käse", "quantity": 40, "unit": "g"},
                {"name": "Paprika", "quantity": 1, "unit": "Stk"},
                {"name": "Tomaten", "quantity": 1, "unit": "Stk"},
            ],
        },
    )
    assert cr.status_code == 201
    return cr.json()


def test_recipes_enhanced_fields_matching_missing_and_cook(client: TestClient):
    assert client.get("/api/recipes").json() == []

    omelett = _create_omelett(client)
    rid = omelett["id"]
    assert omelett["cook_minutes"] == 15
    assert omelett["image_url"] == "https://example.com/omelett.jpg"
    assert omelett["source_url"] == "https://example.com/rezept/omelett"
    assert omelett["steps"] == ["Eier verquirlen", "Gemüse anbraten", "Stocken lassen"]
    assert all(isinstance(i["quantity"], float) for i in omelett["ingredients"])

    detail = client.get(f"/api/recipes/{rid}")
    assert detail.status_code == 200
    assert detail.json()["steps"] == omelett["steps"]
    assert detail.json()["cook_minutes"] == 15

    # Add some ingredients (Eier, Milch, Käse) -> 3/5 matched
    client.post("/api/items", json={"name": "Bio-Eier", "quantity": 6})
    client.post("/api/items", json={"name": "Vollmilch", "quantity": 1})
    client.post("/api/items", json={"name": "Gouda Käse", "quantity": 1})

    recipes = client.get("/api/recipes").json()
    omelett = next(r for r in recipes if r["id"] == rid)
    assert omelett["match_percent"] == 60
    assert omelett["missing_count"] == 2

    # Add missing (Paprika, Tomaten) to shopping list
    add_missing = client.post(f"/api/recipes/{rid}/add-missing")
    assert add_missing.status_code == 200
    assert add_missing.json()["added_count"] == 2
    shopping_names = {it["name"] for it in client.get("/api/shopping").json()}
    assert {"Paprika", "Tomaten"}.issubset(shopping_names)

    # Cook recipe -> decrements scaled ingredient quantities for matched items
    # (Eier 3 Stk, Milch 50 ml, Käse 40 g)
    cook = client.post(f"/api/recipes/{rid}/cook")
    assert cook.status_code == 200
    assert len(cook.json()["decremented_items"]) == 3
    eier = client.get("/api/items?search=Bio-Eier").json()
    assert eier[0]["quantity"] == 3

    # Update all new fields and steps fallback from instructions
    up = client.put(
        f"/api/recipes/{rid}",
        json={
            "servings": 4,
            "cook_minutes": 25,
            "image_url": "https://example.com/new.jpg",
            "source_url": "https://example.com/new",
            "instructions": "Schritt A\nSchritt B",
            "steps": [],
        },
    )
    assert up.status_code == 200
    assert up.json()["servings"] == 4
    assert up.json()["cook_minutes"] == 25
    assert up.json()["image_url"] == "https://example.com/new.jpg"
    assert up.json()["source_url"] == "https://example.com/new"
    assert up.json()["steps"] == ["Schritt A", "Schritt B"]
    assert client.delete(f"/api/recipes/{rid}").status_code == 200
    assert client.get(f"/api/recipes/{rid}").status_code == 404


def test_recipe_servings_scaling(client: TestClient):
    rec = client.post(
        "/api/recipes",
        json={
            "name": "Pasta",
            "servings": 2,
            "ingredients": [{"name": "Spaghetti", "quantity": 250, "unit": "g"}],
        },
    ).json()
    rid = rec["id"]

    # 4 servings -> 500 g scaled
    add = client.post(f"/api/recipes/{rid}/add-missing", json={"servings": 4})
    assert add.status_code == 200
    assert add.json()["servings"] == 4
    assert add.json()["items"][0]["quantity"] == 500

    # Cook with 4 servings (factor 2) -> decrements 500 g from stock
    client.put(f"/api/recipes/{rid}", json={"servings": 2})
    for s in client.get("/api/shopping").json():
        client.delete(f"/api/shopping/{s['id']}")
    client.post("/api/items", json={"name": "Spaghetti", "quantity": 600, "unit": "g"})
    cook = client.post(f"/api/recipes/{rid}/cook", json={"servings": 4})
    assert cook.status_code == 200
    assert cook.json()["servings"] == 4
    assert cook.json()["decremented_items"] == ["Spaghetti"]
    assert client.get("/api/items?search=Spaghetti").json()[0]["quantity"] == 100


def test_german_receipt_parser_and_stats(client: TestClient):
    raw_bon = """
    REWE Markt GmbH
    Musterstraße 12
    29.12.2026 10:15
    BIO TOMATEN RISPE        2,49 B
    VOLLMILCH 3,5%           1,19 B
    HÄHNCHENBRUSTFILET       4,99 B
    PFAND 0,25               0,25 A
    ZWISCHENSUMME            8,92
    SUMME EUR                8,67
    MWST 7%                  0,57
    EC-KARTE                 8,67
    """
    parsed = client.post("/api/receipts/parse", json={"raw_text": raw_bon})
    assert parsed.status_code == 200
    pdata = parsed.json()
    assert pdata["store"] == "REWE"
    assert pdata["receipt_date"] == "2026-12-29"
    assert pdata["total_cents"] == 867
    assert len(pdata["items"]) == 3
    cats = {it["name"]: it["category"] for it in pdata["items"]}
    assert cats["BIO TOMATEN RISPE"] == "Obst & Gemüse"
    assert cats["VOLLMILCH 3,5%"] == "Milchprodukte"
    assert cats["HÄHNCHENBRUSTFILET"] == "Fleisch & Fisch"

    # Save receipt with add_to_inventory=True
    saved = client.post(
        "/api/receipts",
        json={
            "store": pdata["store"],
            "receipt_date": date.today().isoformat(),
            "total_cents": pdata["total_cents"],
            "items": pdata["items"],
            "add_to_inventory": True,
        },
    )
    assert saved.status_code == 201
    rid = saved.json()["id"]

    inv = client.get("/api/items?search=VOLLMILCH").json()
    assert len(inv) == 1

    ym = date.today().strftime("%Y-%m")
    listed = client.get(f"/api/receipts?month={ym}").json()
    assert len(listed) == 1

    stats = client.get("/api/stats/spending?months=6").json()
    assert stats["receipt_count"] == 1
    assert stats["current_month_cents"] == 867
    assert stats["avg_receipt_cents"] == 867
    assert stats["by_store"]["REWE"] == 867
    assert len(stats["by_month"]) == 6

    assert client.delete(f"/api/receipts/{rid}").status_code == 200


def test_validation_dates_whitespace_and_quantity(client: TestClient):
    # Invalid ISO dates rejected (422)
    assert (
        client.post("/api/items", json={"name": "Milch", "expiry_date": "29.12.2026"}).status_code
        == 422
    )
    assert (
        client.post("/api/items", json={"name": "Milch", "expiry_date": "not-a-date"}).status_code
        == 422
    )
    assert (
        client.post("/api/scan", json={"code": "123456", "expiry_date": "2026-13-45"}).status_code
        == 422
    )
    assert (
        client.post("/api/receipts", json={"receipt_date": "invalid-date", "items": []}).status_code
        == 422
    )

    # Empty / whitespace dates normalized to None
    r_empty_date = client.post("/api/items", json={"name": "Mehl", "expiry_date": "   "})
    assert r_empty_date.status_code == 201
    assert r_empty_date.json()["expiry_date"] is None
    item_id = r_empty_date.json()["id"]

    # Invalid date on ItemUpdate rejected; whitespace date normalized to None
    assert client.put(f"/api/items/{item_id}", json={"expiry_date": "bad"}).status_code == 422
    r_upd_date = client.put(f"/api/items/{item_id}", json={"expiry_date": "  "})
    assert r_upd_date.status_code == 200
    assert r_upd_date.json()["expiry_date"] is None

    # Quantity 0 rejected on ItemCreate
    assert client.post("/api/items", json={"name": "Butter", "quantity": 0}).status_code == 422

    # Whitespace-only name rejected and padded names stripped
    assert client.post("/api/items", json={"name": "   "}).status_code == 422
    assert client.put(f"/api/items/{item_id}", json={"name": "   "}).status_code == 422
    assert client.post("/api/shopping", json={"name": "  \t "}).status_code == 422
    assert client.post("/api/recipes", json={"name": "   "}).status_code == 422

    s_item = client.post("/api/shopping", json={"name": "  Käse  "}).json()
    assert s_item["name"] == "Käse"
    assert client.put(f"/api/shopping/{s_item['id']}", json={"name": "   "}).status_code == 422

    rec = client.post("/api/recipes", json={"name": "  Suppe  "}).json()
    assert rec["name"] == "Suppe"
    assert client.put(f"/api/recipes/{rec['id']}", json={"name": "   "}).status_code == 422

    # Scan normalizes whitespace expiry_date to None and merges with None expiry_date
    sc1 = client.post("/api/scan", json={"code": "999888777", "name": "Wasser", "expiry_date": "  "})
    assert sc1.status_code == 200
    assert sc1.json()["action"] == "created"
    assert sc1.json()["item"]["expiry_date"] is None

    sc2 = client.post("/api/scan", json={"code": "999888777", "name": "Wasser", "expiry_date": None})
    assert sc2.status_code == 200
    assert sc2.json()["action"] == "incremented"
    assert sc2.json()["item"]["quantity"] == 2


def test_openfoodfacts_transient_error_not_cached(client: TestClient):
    import urllib.error

    fake_off_payload = json.dumps(
        {
            "status": 1,
            "product": {
                "product_name_de": "Bio Apfelsaft",
                "brands": "Alnatura",
                "categories": "Getränke",
                "quantity": "1L",
            },
        }
    ).encode("utf-8")

    class FakeResp:
        status = 200
        headers = {}

        def read(self):
            return fake_off_payload

        def __enter__(self):
            return self

        def __exit__(self, *args):
            return False

    # 1. Transient network error -> returns found=False, NOT cached
    with patch(
        "services._safe_urlopen",
        side_effect=urllib.error.URLError("temporary DNS failure"),
    ) as mock_open:
        res1 = client.get("/api/lookup/4001234567890")
        assert res1.status_code == 200
        assert res1.json()["found"] is False
        assert mock_open.call_count == 1

    # 2. Subsequent lookup hits upstream again because transient error wasn't cached
    with patch("services._safe_urlopen", return_value=FakeResp()) as mock_open:
        res2 = client.get("/api/lookup/4001234567890")
        assert res2.status_code == 200
        assert res2.json()["found"] is True
        assert res2.json()["name"] == "Alnatura Bio Apfelsaft"
        assert mock_open.call_count == 1

    # 3. Genuine 404 IS cached as found=0
    with patch(
        "services._safe_urlopen",
        side_effect=urllib.error.HTTPError(
            url="https://world.openfoodfacts.org/api/v2/product/0000000000000.json",
            code=404,
            msg="Not Found",
            hdrs=None,  # type: ignore[arg-type]
            fp=None,
        ),
    ) as mock_open:
        res3 = client.get("/api/lookup/0000000000000")
        assert res3.status_code == 200
        assert res3.json()["found"] is False
        assert mock_open.call_count == 4  # world + de + beauty + products 404

    with patch("services._safe_urlopen") as mock_open:
        res4 = client.get("/api/lookup/0000000000000")
        assert res4.status_code == 200
        assert res4.json()["found"] is False
        assert mock_open.call_count == 0


def test_openfoodfacts_brand_prefix_german_name_and_de_fallback(client: TestClient):
    import urllib.error

    class FakeResp:
        status = 200
        headers = {}

        def __init__(self, payload: dict):
            self._body = json.dumps(payload).encode("utf-8")

        def read(self):
            return self._body

        def __enter__(self):
            return self

        def __exit__(self, *args):
            return False

    # World OFF product with German generic name (no product_name) -> brand prefixed,
    # categories_tags mapped to German category.
    world_payload = {
        "status": 1,
        "product": {
            "generic_name_de": "Schokolade mit Marzipan",
            "brands": "Ritter Sport, Ritter",
            "categories_tags": ["en:chocolates", "en:sweet-snacks"],
            "quantity": "100g",
            "image_front_url": "https://example.com/ritter.jpg",
        },
    }
    with patch("services._safe_urlopen", return_value=FakeResp(world_payload)):
        res = client.get("/api/lookup/4001234567899")
    assert res.status_code == 200
    data = res.json()
    assert data["found"] is True
    assert data["name"] == "Ritter Sport Schokolade mit Marzipan"
    assert data["brand"] == "Ritter Sport"
    assert data["category"] == "Sonstiges"

    # Brand already present in name (case-insensitive) -> no prefix
    world_payload2 = {
        "status": 1,
        "product": {
            "product_name_de": "Ritter Sport Marzipan",
            "brands": "Ritter Sport",
            "categories_tags": ["en:beverages"],
        },
    }
    with patch("services._safe_urlopen", return_value=FakeResp(world_payload2)):
        res2 = client.get("/api/lookup/4001234567898")
    assert res2.json()["name"] == "Ritter Sport Marzipan"
    assert res2.json()["category"] == "Getränke"

    # World 404 -> DE v0 fallback succeeds; brand "Nürnberger" is in name so no prefix
    de_payload = {
        "status": 1,
        "product": {
            "product_name_de": "Nürnberger Rostbratwurst",
            "brands": "Nürnberger",
            "categories_tags": ["en:meats"],
        },
    }
    with patch(
        "services._safe_urlopen",
        side_effect=[
            urllib.error.HTTPError(
                url="https://world.openfoodfacts.org/api/v2/product/4001234567897.json",
                code=404, msg="Not Found", hdrs=None, fp=None,  # type: ignore[arg-type]
            ),
            FakeResp(de_payload),
        ],
    ) as mock_open:
        res3 = client.get("/api/lookup/4001234567897")
    assert res3.status_code == 200
    assert res3.json()["found"] is True
    assert res3.json()["name"] == "Nürnberger Rostbratwurst"
    assert res3.json()["category"] == "Fleisch & Fisch"
    assert mock_open.call_count == 2
    assert "de.openfoodfacts.org/api/v0/product/4001234567897.json" in mock_open.call_args[0][0].full_url


def test_rename_item_with_barcode_updates_products_cache(client: TestClient):
    barcode = "4001234567895"
    create = client.post(
        "/api/items",
        json={
            "name": "Unbekanntes Produkt",
            "barcode": barcode,
            "brand": "Ritter Sport",
            "category": "Sonstiges",
            "unit": "100g",
        },
    )
    assert create.status_code == 201
    item_id = create.json()["id"]

    # Simulate an unknown/not-found barcode lookup before renaming
    with patch("services._safe_urlopen", side_effect=urllib.error.HTTPError(
        url="https://world.openfoodfacts.org/api/v2/product/" + barcode + ".json",
        code=404, msg="Not Found", hdrs=None, fp=None,  # type: ignore[arg-type]
    )):
        pre = client.get(f"/api/lookup/{barcode}")
    assert pre.json()["found"] is False

    rename = client.put(f"/api/items/{item_id}", json={"name": "Ritter Sport Marzipan"})
    assert rename.status_code == 200
    assert rename.json()["name"] == "Ritter Sport Marzipan"

    # Subsequent lookup returns the renamed name without hitting OFF
    with patch("services._safe_urlopen") as mock_open:
        lookup = client.get(f"/api/lookup/{barcode}")
    assert lookup.status_code == 200
    assert lookup.json()["found"] is True
    assert lookup.json()["name"] == "Ritter Sport Marzipan"
    assert lookup.json()["brand"] == "Ritter Sport"
    assert lookup.json()["category"] == "Sonstiges"
    assert lookup.json()["unit"] == "100g"
    assert mock_open.call_count == 0

    # A second rename updates the cache again (upsert, not stale)
    assert client.put(f"/api/items/{item_id}", json={"name": "Ritter Sport Nuss"}).status_code == 200
    lookup2 = client.get(f"/api/lookup/{barcode}")
    assert lookup2.json()["name"] == "Ritter Sport Nuss"


CHEFKOCH_LD = {
    "@context": "https://schema.org",
    "@graph": [
        {
            "@type": "Organization",
            "name": "Chefkoch",
        },
        {
            "@type": "Recipe",
            "name": "Spaghetti mit Tomatensoße",
            "description": "Klassische Pasta",
            "recipeYield": "4 Portionen",
            "prepTime": "PT15M",
            "cookTime": "PT1H15M",
            "image": ["https://img.chefkoch-cdn.de/spaghetti.jpg"],
            "keywords": "Pasta, Schnell, Italiano",
            "recipeCategory": "Hauptgerichte",
            "recipeIngredient": [
                "250 g Spaghetti",
                "1/2 TL Salz",
                "2 EL Olivenöl",
                "3 Eier",
                "1,5 l Milch",
            ],
            "recipeInstructions": [
                {"@type": "HowToStep", "text": "Nudeln kochen"},
                {"@type": "HowToStep", "text": "Soße anrühren"},
            ],
        },
    ],
}

CHEFKOCH_HTML = (
    "<html><head>"
    "<script type=\"application/ld+json\">" + json.dumps(CHEFKOCH_LD) + "</script>"
    "</head><body>Chekoch</body></html>"
)


class FakeHtmlResp:
    status = 200

    def __init__(self, body: bytes):
        self._body = body
        self.headers = type("H", (), {
            "get_content_charset": lambda self: "utf-8",
            "get": lambda self, k, default=None: None,
        })()

    def read(self, size=None):
        return self._body

    def __enter__(self):
        return self

    def __exit__(self, *args):
        return False


def test_recipe_import_chefkoch_jsonld_preview_and_save(client: TestClient):
    url = "https://www.chefkoch.de/rezepte/1234567890123456/Spaghetti.html"
    with patch(
        "services._safe_urlopen",
        return_value=FakeHtmlResp(CHEFKOCH_HTML.encode("utf-8")),
    ) as mock_open:
        resp = client.post("/api/recipes/import", json={"url": url, "save": False})
        assert resp.status_code == 200
        data = resp.json()
        assert mock_open.call_count == 1
        # req inspection not available when patching _safe_urlopen
        pass

    assert data["name"] == "Spaghetti mit Tomatensoße"
    assert data["description"] == "Klassische Pasta"
    assert data["source_url"] == url
    assert data["servings"] == 4
    assert data["prep_minutes"] == 15
    assert data["cook_minutes"] == 75
    assert data["image_url"] == "https://img.chefkoch-cdn.de/spaghetti.jpg"
    assert data["tags"] == ["Pasta", "Schnell", "Italiano", "Hauptgerichte"]
    assert data["steps"] == ["Nudeln kochen", "Soße anrühren"]
    assert data["instructions"] == "Nudeln kochen\nSoße anrühren"
    assert data["ingredients"] == [
        {"name": "Spaghetti", "quantity": 250.0, "unit": "g"},
        {"name": "Salz", "quantity": 0.5, "unit": "TL"},
        {"name": "Olivenöl", "quantity": 2.0, "unit": "EL"},
        {"name": "Eier", "quantity": 3.0, "unit": "Stk"},
        {"name": "Milch", "quantity": 1.5, "unit": "l"},
    ]
    assert client.get("/api/recipes").json() == []

    with patch(
        "services._safe_urlopen",
        return_value=FakeHtmlResp(CHEFKOCH_HTML.encode("utf-8")),
    ):
        saved = client.post("/api/recipes/import", json={"url": url, "save": True})
        assert saved.status_code == 200
        sdata = saved.json()
        assert sdata["id"] is not None
        assert sdata["steps"] == ["Nudeln kochen", "Soße anrühren"]
        assert sdata["cook_minutes"] == 75
        assert len(sdata["ingredients"]) == 5
    assert len(client.get("/api/recipes").json()) == 1


def test_recipe_import_variants_and_errors(client: TestClient):
    # Single object, @type list, HowToSection, image as object, P0DT0H30M duration
    ld = {
        "@type": ["Recipe", "Other"],
        "name": "Auflauf",
        "recipeYield": ["6 Portionen"],
        "prepTime": "P0DT0H30M",
        "cookTime": "PT25M",
        "image": {"url": "https://example.com/auflauf.png"},
        "recipeInstructions": [
            {
                "@type": "HowToSection",
                "name": "Vorbereitung",
                "itemListElement": [{"@type": "HowToStep", "text": "Alles schneiden"}],
            }
        ],
        "recipeIngredient": ["500 g Kartoffeln"],
    }
    html = f'<script type="application/ld+json">{json.dumps(ld)}</script>'
    with patch(
        "services._safe_urlopen",
        return_value=FakeHtmlResp(html.encode("utf-8")),
    ):
        resp = client.post(
            "/api/recipes/import",
            json={"url": "https://example.com/auflauf", "save": False},
        )
    assert resp.status_code == 200
    d = resp.json()
    assert d["servings"] == 6
    assert d["prep_minutes"] == 30
    assert d["cook_minutes"] == 25
    assert d["image_url"] == "https://example.com/auflauf.png"
    assert d["steps"] == ["Alles schneiden"]

    # Newline-separated string instructions
    ld2 = {"@type": "Recipe", "name": "Suppe", "recipeInstructions": "Zwiebeln\nKochen"}
    html2 = f'<script type="application/ld+json">{json.dumps(ld2)}</script>'
    with patch(
        "services._safe_urlopen",
        return_value=FakeHtmlResp(html2.encode("utf-8")),
    ):
        resp = client.post(
            "/api/recipes/import",
            json={"url": "https://example.com/suppe", "save": False},
        )
    assert resp.json()["steps"] == ["Zwiebeln", "Kochen"]

    # Invalid URL -> 422
    assert client.post("/api/recipes/import", json={"url": "not-a-url"}).status_code == 422

    # No JSON-LD recipe metadata -> 422
    with patch(
        "services._safe_urlopen",
        return_value=FakeHtmlResp(b"<html><body>Nothing</body></html>"),
    ):
        err = client.post(
            "/api/recipes/import",
            json={"url": "https://example.com/empty", "save": False},
        )
    assert err.status_code == 422

    # Network error -> 400
    import urllib.error

    with patch(
        "services._safe_urlopen",
        side_effect=urllib.error.URLError("down"),
    ):
        err = client.post(
            "/api/recipes/import",
            json={"url": "https://example.com/down", "save": False},
        )
    assert err.status_code == 400


def test_recipe_import_microdata_html_entities_and_compressed_response(client: TestClient):
    url = "https://example.com/microdata-rezept"
    microdata_html = (
        "<html><head><title>Irgendwas</title></head><body>"
        '<div itemscope itemtype="https://schema.org/Recipe">'
        '<h1 itemprop="name">Bratäpfel &amp; Vanille&shy;creme</h1>'
        '<img itemprop="image" content="https://example.com/apfel.jpg" />'
        '<span itemprop="description">Süßes &quot;Dessert&quot; f&uuml;r alle</span>'
        '<span itemprop="recipeYield">4 Portionen</span>'
        '<span itemprop="prepTime">PT25M</span>'
        '<span itemprop="cookTime">PT40M</span>'
        '<div itemprop="keywords">Dessert, Obst</div>'
        '<ul><li itemprop="recipeIngredient">4 &nbsp;Äpfel</li>'
        '<li itemprop="recipeIngredient">2 EL Zucker</li></ul>'
        '<ol><li itemprop="recipeInstructions">Äpfel entkernen &amp; füllen</li>'
        '<li itemprop="recipeInstructions">Bei 180 °C backen</li></ol>'
        "</div></body></html>"
    )
    fake = FakeHtmlResp(gzip.compress(microdata_html.encode("utf-8")))
    fake.headers = type("H", (), {
        "get_content_charset": lambda self: "utf-8",
        "get": lambda self, k, default=None: "gzip" if k.lower() == "content-encoding" else default,
    })()
    with patch("services._safe_urlopen", return_value=fake) as mock_open:
        resp = client.post("/api/recipes/import", json={"url": url, "save": False})
    assert resp.status_code == 200
    d = resp.json()
    assert d["name"] == "Bratäpfel & Vanille­creme"
    assert d["description"] == 'Süßes "Dessert" für alle'
    assert d["servings"] == 4
    assert d["prep_minutes"] == 25
    assert d["cook_minutes"] == 40
    assert d["image_url"] == "https://example.com/apfel.jpg"
    assert d["tags"] == ["Dessert", "Obst"]
    assert d["ingredients"] == [
        {"name": "Äpfel", "quantity": 4.0, "unit": "Stk"},
        {"name": "Zucker", "quantity": 2.0, "unit": "EL"},
    ]
    assert d["steps"] == ["Äpfel entkernen & füllen", "Bei 180 °C backen"]

    # Deflate-encoded response with HTML entity escaping in JSON-LD
    ld = {
        "@type": "Recipe",
        "name": "Kürbis &amp; Ingwer Suppe",
        "description": "Cremig &amp; lecker",
        "recipeYield": 4,
        "recipeIngredient": ["500 g Kürbis", "1 TL Ingwer"],
        "recipeInstructions": [{"@type": "HowToStep", "text": "Alles pürieren &amp; servieren"}],
        "keywords": "Herbst, Suppe",
    }
    ld_html = "<script type=\"application/ld+json\">" + json.dumps(ld) + "</script>"
    deflate_resp = FakeHtmlResp(zlib.compress(ld_html.encode("utf-8")))
    deflate_resp.headers = type("H", (), {
        "get_content_charset": lambda self: None,
        "get": lambda self, k, default=None: "deflate" if k.lower() == "content-encoding" else default,
    })()
    with patch("services._safe_urlopen", return_value=deflate_resp):
        resp2 = client.post(
            "/api/recipes/import",
            json={"url": "https://example.com/suppe", "save": False},
        )
    assert resp2.status_code == 200
    d2 = resp2.json()
    assert d2["name"] == "Kürbis & Ingwer Suppe"
    assert d2["description"] == "Cremig & lecker"
    assert d2["servings"] == 4
    assert d2["steps"] == ["Alles pürieren & servieren"]
    assert d2["ingredients"] == [
        {"name": "Kürbis", "quantity": 500.0, "unit": "g"},
        {"name": "Ingwer", "quantity": 1.0, "unit": "TL"},
    ]
    assert d2["tags"] == ["Herbst", "Suppe"]


def test_recipe_import_opengraph_heuristic_fallback(client: TestClient):
    html = (
        "<html><head>"
        '<meta property="og:title" content="Pfannkuchen | Meine Küche" />'
        '<meta property="og:description" content="Fluffig &amp; schnell" />'
        '<meta property="og:image" content="https://example.com/pfannkuchen.jpg" />'
        "</head><body>"
        "<h2>Zutaten</h2><ul><li>200 g Mehl</li><li>2 Eier</li></ul>"
        "<h2>Zubereitung</h2><ol><li>Alles verrühren</li><li>In der Pfanne backen</li></ol>"
        "</body></html>"
    )
    with patch("services._safe_urlopen", return_value=FakeHtmlResp(html.encode("utf-8"))):
        resp = client.post(
            "/api/recipes/import",
            json={"url": "https://example.com/pfannkuchen", "save": False},
        )
    assert resp.status_code == 200
    d = resp.json()
    assert d["name"] == "Pfannkuchen"
    assert d["description"] == "Fluffig & schnell"
    assert d["image_url"] == "https://example.com/pfannkuchen.jpg"
    assert d["ingredients"] == [
        {"name": "Mehl", "quantity": 200.0, "unit": "g"},
        {"name": "Eier", "quantity": 2.0, "unit": "Stk"},
    ]
    assert d["steps"] == ["Alles verrühren", "In der Pfanne backen"]


def test_recipe_parse_text(client: TestClient):
    raw = (
        "Apfelkuchen\n"
        "für 4 Portionen\n"
        "25 Min.\n"
        "\n"
        "Zutaten:\n"
        "- 250 g Mehl\n"
        "- 3 Äpfel\n"
        "- 1/2 TL Zimt\n"
        "\n"
        "Zubereitung:\n"
        "1. Teig anrühren\n"
        "2. Äpfel darauf verteilen\n"
        "3. Bei 180 °C backen\n"
    )
    resp = client.post("/api/recipes/parse-text", json={"raw_text": raw})
    assert resp.status_code == 200
    d = resp.json()
    assert d["name"] == "Apfelkuchen"
    assert d["servings"] == 4
    assert d["prep_minutes"] == 25
    assert d["ingredients"] == [
        {"name": "Mehl", "quantity": 250.0, "unit": "g"},
        {"name": "Äpfel", "quantity": 3.0, "unit": "Stk"},
        {"name": "Zimt", "quantity": 0.5, "unit": "TL"},
    ]
    assert d["steps"] == [
        "Teig anrühren",
        "Äpfel darauf verteilen",
        "Bei 180 °C backen",
    ]
    assert d["instructions"] == "Teig anrühren\nÄpfel darauf verteilen\nBei 180 °C backen"

    # English / OCR variant with quantity bullets and numbered steps but no headers
    raw2 = (
        "Pasta Salad\n"
        "2 Pers. - 30 Minuten\n"
        "500 g Pasta\n"
        "* 2 Tomaten\n"
        "1. Pasta kochen\n"
        "2. Alles mischen\n"
    )
    resp2 = client.post("/api/recipes/parse-text", json={"raw_text": raw2})
    assert resp2.status_code == 200
    d2 = resp2.json()
    assert d2["name"] == "Pasta Salad"
    assert d2["servings"] == 2
    assert d2["prep_minutes"] == 30
    assert len(d2["ingredients"]) == 2
    assert d2["steps"] == ["Pasta kochen", "Alles mischen"]

    assert client.post("/api/recipes/parse-text", json={"raw_text": "   "}).status_code == 422


def test_meal_plan_crud_ordering_and_to_shopping(client: TestClient):
    rec = client.post(
        "/api/recipes",
        json={
            "name": "Nudeln",
            "servings": 2,
            "ingredients": [
                {"name": "Spaghetti", "quantity": 200, "unit": "g"},
                {"name": "Tomaten", "quantity": 2, "unit": "Stk"},
            ],
        },
    ).json()
    rid = rec["id"]

    # Create entries out of order
    e_dinner = client.post(
        "/api/meal-plan",
        json={"plan_date": "2026-12-30", "meal_type": "dinner", "recipe_id": rid, "servings": 4},
    )
    assert e_dinner.status_code == 201
    e_breakfast = client.post(
        "/api/meal-plan",
        json={"plan_date": "2026-12-30", "meal_type": "breakfast", "custom_title": "Müsli"},
    )
    assert e_breakfast.status_code == 201
    e_lunch = client.post(
        "/api/meal-plan",
        json={"plan_date": "2026-12-29", "meal_type": "lunch", "custom_title": "Salat"},
    )
    assert e_lunch.status_code == 201

    entries = client.get("/api/meal-plan?start=2026-12-29&end=2026-12-30").json()
    assert [(e["plan_date"], e["meal_type"]) for e in entries] == [
        ("2026-12-29", "lunch"),
        ("2026-12-30", "breakfast"),
        ("2026-12-30", "dinner"),
    ]
    dinner = entries[2]
    assert dinner["recipe_name"] == "Nudeln"
    assert dinner["recipe_prep_minutes"] == 20
    assert dinner["recipe_servings"] == 2
    assert dinner["recipe_image_url"] is None
    assert entries[0]["recipe_name"] is None

    # Update entry
    up = client.put(
        f"/api/meal-plan/{e_lunch.json()['id']}",
        json={"meal_type": "snack", "notes": "mit Joghurt", "servings": 3},
    )
    assert up.status_code == 200
    assert up.json()["meal_type"] == "snack"
    assert up.json()["notes"] == "mit Joghurt"
    assert up.json()["servings"] == 3

    # Invalid meal_type / date rejected
    assert (
        client.post(
            "/api/meal-plan", json={"plan_date": "2026-12-30", "meal_type": "brunch"}
        ).status_code
        == 422
    )
    assert (
        client.post(
            "/api/meal-plan", json={"plan_date": "bad", "meal_type": "lunch"}
        ).status_code
        == 422
    )

    # Stock Tomaten so only Spaghetti is missing; 4 servings on 2-serving recipe -> 400 g
    client.post("/api/items", json={"name": "Tomaten", "quantity": 5})
    to_shop = client.post(
        "/api/meal-plan/to-shopping",
        json={"start": "2026-12-30", "end": "2026-12-30"},
    )
    assert to_shop.status_code == 200
    assert to_shop.json()["added"] == 1
    assert to_shop.json()["items"][0]["name"] == "Spaghetti"
    assert to_shop.json()["items"][0]["quantity"] == 400

    # Delete entry
    assert client.delete(f"/api/meal-plan/{e_breakfast.json()['id']}").status_code == 200
    assert client.delete(f"/api/meal-plan/{e_breakfast.json()['id']}").status_code == 404
    assert len(client.get("/api/meal-plan").json()) == 2


def test_schema_migration_existing_database(tmp_path, monkeypatch):
    import sqlite3

    from db import init_db

    db_file = tmp_path / "legacy.db"
    conn = sqlite3.connect(str(db_file))
    conn.executescript(
        """
        CREATE TABLE recipes (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            name TEXT NOT NULL,
            description TEXT,
            servings INTEGER NOT NULL DEFAULT 2,
            prep_minutes INTEGER NOT NULL DEFAULT 20,
            instructions TEXT,
            created_at TEXT NOT NULL
        );
        INSERT INTO recipes (name, created_at) VALUES ('Alt', '2026-01-01');
        """
    )
    conn.commit()
    conn.close()

    init_db(str(db_file))
    with sqlite3.connect(str(db_file)) as c:
        c.row_factory = sqlite3.Row
        cols = {r["name"] for r in c.execute("PRAGMA table_info(recipes)").fetchall()}
        assert {"cook_minutes", "image_url", "source_url", "steps_json"}.issubset(cols)
        row = c.execute("SELECT * FROM recipes WHERE name = 'Alt'").fetchone()
        assert row["cook_minutes"] == 0
        assert row["steps_json"] == "[]"
        assert c.execute("SELECT name FROM sqlite_master WHERE name = 'meal_plans'").fetchone()


def test_household_location_accepted(client: TestClient):
    created = client.post(
        "/api/items",
        json={"name": "Shampoo", "location": "household", "quantity": 2},
    )
    assert created.status_code == 201
    assert created.json()["location"] == "household"
    item_id = created.json()["id"]

    household_items = client.get("/api/items?location=household").json()
    assert [it["name"] for it in household_items] == ["Shampoo"]

    upd = client.put(f"/api/items/{item_id}", json={"location": "household", "quantity": 3})
    assert upd.status_code == 200
    assert upd.json()["location"] == "household"
    assert upd.json()["quantity"] == 3

    scan = client.post(
        "/api/scan",
        json={"code": "4009990001111", "name": "Toilettenpapier", "location": "household"},
    )
    assert scan.status_code == 200
    assert scan.json()["item"]["location"] == "household"

    assert client.post("/api/items", json={"name": "X", "location": "cellar"}).status_code == 422
    assert client.post("/api/scan", json={"code": "1", "location": "cellar"}).status_code == 422


def test_openbeauty_and_openproducts_fallback(client: TestClient):
    class FakeResp:
        status = 200
        headers = {}

        def __init__(self, payload: dict):
            self._body = json.dumps(payload).encode("utf-8")

        def read(self):
            return self._body

        def __enter__(self):
            return self

        def __exit__(self, *args):
            return False

    def not_found(url):
        return urllib.error.HTTPError(
            url=url, code=404, msg="Not Found", hdrs=None, fp=None  # type: ignore[arg-type]
        )

    # Shampoo: world + de OFF 404 -> Open Beauty Facts succeeds
    beauty_payload = {
        "status": 1,
        "product": {
            "product_name_de": "Shampoo Feuchtigkeit",
            "brands": "Nivea",
            "quantity": "250ml",
        },
    }
    with patch(
        "services._safe_urlopen",
        side_effect=lambda req, **kw: (
            not_found(req.full_url)
            if "openfoodfacts.org" in req.full_url
            else FakeResp(beauty_payload)
        ),
    ) as mock_open:
        res = client.get("/api/lookup/4001234567801")
    assert res.status_code == 200
    data = res.json()
    assert data["found"] is True
    assert data["name"] == "Nivea Shampoo Feuchtigkeit"
    assert data["category"] == "Drogerie & Bad"
    assert data["unit"] == "250ml"
    assert mock_open.call_count == 3
    urls = [c[0][0].full_url for c in mock_open.call_args_list]
    assert "world.openfoodfacts.org/api/v2/product/4001234567801.json" in urls[0]
    assert "de.openfoodfacts.org/api/v0/product/4001234567801.json" in urls[1]
    assert "world.openbeautyfacts.org/api/v2/product/4001234567801.json" in urls[2]

    # Toilettenpapier: world + de OFF + Beauty Facts 404 -> Open Products Facts succeeds
    products_payload = {
        "status": 1,
        "product": {
            "product_name_de": "Toilettenpapier 3-lagig",
            "brands": "Zewa",
            "quantity": "8 Rollen",
        },
    }
    with patch(
        "services._safe_urlopen",
        side_effect=lambda req, **kw: (
            not_found(req.full_url)
            if "openproductsfacts.org" not in req.full_url
            else FakeResp(products_payload)
        ),
    ) as mock_open:
        res2 = client.get("/api/lookup/4001234567802")
    assert res2.status_code == 200
    data2 = res2.json()
    assert data2["found"] is True
    assert data2["name"] == "Zewa Toilettenpapier 3-lagig"
    assert data2["category"] == "Haushalt"
    assert mock_open.call_count == 4
    urls2 = [c[0][0].full_url for c in mock_open.call_args_list]
    assert "world.openbeautyfacts.org/api/v2/product/4001234567802.json" in urls2[2]
    assert "world.openproductsfacts.org/api/v2/product/4001234567802.json" in urls2[3]

    # Household default location is applied by the fallback helper
    from services import _fetch_openfoodfacts_sync

    with patch(
        "services._safe_urlopen",
        side_effect=lambda req, **kw: (
            not_found(req.full_url)
            if "openbeautyfacts.org" not in req.full_url
            else FakeResp(beauty_payload)
        ),
    ):
        raw = _fetch_openfoodfacts_sync("4001234567803")
    assert raw["found"] is True
    assert raw["category"] == "Drogerie & Bad"
    assert raw["location"] == "household"


def test_household_receipt_categorization(client: TestClient):
    raw_bon = """
    DM Drogerie
    SHAMPOO 250ML             2,45 B
    ZAHNPASTA MINT            1,79 B
    DUSCHGEL ZITRONE          1,49 B
    TOILETTENPAPIER 8 RLL     4,95 B
    WASCHMITTEL FLUESSIG      5,49 B
    SPÜLMITTEL ZITRONE        1,29 B
    MÜLLBEUTEL 30L            1,99 B
    SUMME EUR                18,45
    """
    resp = client.post("/api/receipts/parse", json={"raw_text": raw_bon})
    assert resp.status_code == 200
    cats = {it["name"]: it["category"] for it in resp.json()["items"]}
    assert cats["SHAMPOO 250ML"] == "Drogerie & Bad"
    assert cats["ZAHNPASTA MINT"] == "Drogerie & Bad"
    assert cats["DUSCHGEL ZITRONE"] == "Drogerie & Bad"
    assert cats["TOILETTENPAPIER 8 RLL"] == "Haushalt"
    assert cats["WASCHMITTEL FLUESSIG"] == "Haushalt"
    assert cats["SPÜLMITTEL ZITRONE"] == "Haushalt"
    assert cats["MÜLLBEUTEL 30L"] == "Haushalt"

    saved = client.post(
        "/api/receipts",
        json={
            "store": "DM",
            "items": resp.json()["items"],
            "add_to_inventory": True,
            "location": "household",
        },
    )
    assert saved.status_code == 201
    inv = client.get("/api/items?location=household").json()
    assert len(inv) == 7


def test_app_self_update_endpoints(client: TestClient, tmp_path, monkeypatch):
    import config

    app_dir = tmp_path / "app"
    monkeypatch.setenv("FRIDGETRACK_APP_DIR", str(app_dir))
    assert config.get_app_dir() == app_dir
    monkeypatch.setattr(app_module, "_github_release_cache", None)

    # GitHub unreachable + no local files -> default fallback, never 500
    with patch("app.urllib.request.urlopen", side_effect=urllib.error.URLError("offline")):
        latest = client.get("/api/app/latest")
    assert latest.status_code == 200
    assert latest.json() == {
        "version_code": 6,
        "version_name": "2.5.0",
        "apk_url": "/api/app/latest.apk",
        "changelog": "",
    }

    # Legacy APK endpoint still works for backwards compatibility
    missing = client.get("/api/app/latest.apk")
    assert missing.status_code == 404
    assert missing.json() == {"detail": "APK not uploaded yet"}

    app_dir.mkdir()
    (app_dir / "FridgeTrack.apk").write_bytes(b"fake-apk-bytes")
    apk = client.get("/api/app/latest.apk")
    assert apk.status_code == 200
    assert apk.content == b"fake-apk-bytes"
    assert apk.headers["content-type"] == "application/vnd.android.package-archive"
    assert "FridgeTrack.apk" in apk.headers["content-disposition"]

    # Local latest.json is still respected as a dev override when GitHub is down
    meta = {
        "version_code": 7,
        "version_name": "3.0.0",
        "apk_url": "/api/app/latest.apk",
        "changelog": "Neue Funktionen",
    }
    (app_dir / "latest.json").write_text(json.dumps(meta), encoding="utf-8")
    with patch("app.urllib.request.urlopen", side_effect=urllib.error.URLError("offline")):
        latest2 = client.get("/api/app/latest")
    assert latest2.status_code == 200
    assert latest2.json() == {**meta, "sha256": hashlib.sha256(b"fake-apk-bytes").hexdigest()}

    # A writable latest.json must NOT inject an arbitrary apk_url.
    meta_injected = {
        **meta,
        "apk_url": "https://evil.example/update.apk",
        "sha256": "f" * 64,
    }
    (app_dir / "latest.json").write_text(json.dumps(meta_injected), encoding="utf-8")
    with patch("app.urllib.request.urlopen", side_effect=urllib.error.URLError("offline")):
        latest_injected = client.get("/api/app/latest")
    assert latest_injected.status_code == 200
    assert latest_injected.json()["apk_url"] == "/api/app/latest.apk"
    assert latest_injected.json()["sha256"] == hashlib.sha256(b"fake-apk-bytes").hexdigest()

    # Corrupt latest.json must fall back to default metadata, not 500
    (app_dir / "latest.json").write_text("{not-valid-json", encoding="utf-8")
    with patch("app.urllib.request.urlopen", side_effect=urllib.error.URLError("offline")):
        latest3 = client.get("/api/app/latest")
    assert latest3.status_code == 200
    assert latest3.json() == {
        "version_code": 6,
        "version_name": "2.5.0",
        "apk_url": "/api/app/latest.apk",
        "changelog": "",
    }


def test_app_latest_uses_github_release_and_caches(client: TestClient, monkeypatch):
    import config

    monkeypatch.setattr(app_module, "_github_release_cache", None)
    release_payload = {
        "tag_name": "v2.4.1-6",
        "name": "FridgeTrack 2.4.1",
        "body": "- Fix APK updater\n- Use GitHub Releases",
        "assets": [
            {"name": "checksums.txt", "browser_download_url": "https://github.com/Nio20-max/FridgeTrack/releases/download/v2.4.1-6/checksums.txt"},
            {
                "name": "FridgeTrack.apk",
                "browser_download_url": "https://github.com/Nio20-max/FridgeTrack/releases/download/v2.4.1-6/FridgeTrack.apk",
                "digest": "sha256:" + "a" * 64,
            },
        ],
    }

    class FakeResp:
        def __init__(self, data: bytes):
            self._data = data

        def read(self) -> bytes:
            return self._data

        def __enter__(self):
            return self

        def __exit__(self, *args):
            return None

    with patch("app.urllib.request.urlopen", return_value=FakeResp(json.dumps(release_payload).encode("utf-8"))) as mock_open:
        resp = client.get("/api/app/latest")
        assert resp.status_code == 200
        assert resp.json() == {
            "version_code": 6,
            "version_name": "2.4.1",
            "apk_url": "https://github.com/Nio20-max/FridgeTrack/releases/download/v2.4.1-6/FridgeTrack.apk",
            "changelog": "- Fix APK updater\n- Use GitHub Releases",
            "sha256": "a" * 64,
        }
        # Request must carry a proper User-Agent and hit the GitHub releases URL.
        request = mock_open.call_args.args[0]
        assert request.full_url == app_module.GITHUB_LATEST_RELEASE_URL
        assert "FridgeTrack" in request.get_header("User-agent")

        # Second call is served from the in-memory cache (no second upstream request).
        resp2 = client.get("/api/app/latest")
        assert resp2.json() == resp.json()
        assert mock_open.call_count == 1

    # Upstream failure after a successful fetch still serves cached metadata.
    with patch("app.urllib.request.urlopen", side_effect=urllib.error.HTTPError(
        app_module.GITHUB_LATEST_RELEASE_URL, 403, "rate limit", {}, None
    )):
        resp3 = client.get("/api/app/latest")
    assert resp3.status_code == 200
    assert resp3.json() == resp.json()


def test_parse_github_release_strips_version_code_suffix_from_version_name():
    payload = {
        "tag_name": "v2.5.0-6",
        "name": "FridgeTrack 2.5.0",
        "body": "- Release notes",
        "assets": [
            {
                "name": "FridgeTrack.apk",
                "browser_download_url": "https://github.com/Nio20-max/FridgeTrack/releases/download/v2.5.0-6/FridgeTrack.apk",
                "digest": "sha256:" + "b" * 64,
            }
        ],
    }
    parsed = app_module._parse_github_release(payload)
    assert parsed is not None
    assert parsed["version_code"] == 6
    assert parsed["version_name"] == "2.5.0"
    assert parsed["sha256"] == "b" * 64


def test_apk_url_allowlist_live_redirect_host_and_lookalikes():
    # Live redirect chain (verified via curl -sIL on 2026-12-31):
    # github.com/.../releases/download/v2.5.0-6/FridgeTrack.apk
    #   -> 302 https://release-assets.githubusercontent.com/github-production-release-asset/...
    original = "https://github.com/Nio20-max/FridgeTrack/releases/download/v2.5.0-6/FridgeTrack.apk"
    redirect = (
        "https://release-assets.githubusercontent.com/github-production-release-asset/"
        "1517810772/33cbf7b6-b82e-4af7-b3fb-007a14aff19c?sp=r&sv=2018-11-09"
    )
    assert app_module._is_allowed_apk_url(original)
    assert app_module._is_allowed_apk_url(redirect)
    assert app_module._is_allowed_apk_url(
        "https://objects.githubusercontent.com/github-production-release-asset/123"
    )
    assert app_module._is_allowed_apk_url("/api/app/latest.apk")

    for bad in (
        "https://release-assets.githubusercontent.com.evil.com/github-production-release-asset/1",
        "https://evil-release-assets.githubusercontent.com/github-production-release-asset/1",
        "https://release-assets.githubusercontent.com@evil.com/FridgeTrack.apk",
        "https://objects.githubusercontent.com.evil.com/FridgeTrack.apk",
        "https://github.com.evil.com/Nio20-max/FridgeTrack/releases/download/v2.5.0-6/FridgeTrack.apk",
        "http://github.com/Nio20-max/FridgeTrack/releases/download/v2.5.0-6/FridgeTrack.apk",
        "http://release-assets.githubusercontent.com/github-production-release-asset/1",
        "https://release-assets.githubusercontent.com:8443/github-production-release-asset/1",
        "https://evil.example/FridgeTrack.apk",
        "ftp://github.com/FridgeTrack.apk",
    ):
        assert not app_module._is_allowed_apk_url(bad), bad


def test_parse_github_release_exact_asset_name_and_required_sha256():
    digest = "sha256:" + "c" * 64
    payload = {
        "tag_name": "v2.5.0-6",
        "name": "FridgeTrack 2.5.0",
        "body": "- Fix",
        "assets": [
            {
                "name": "FridgeTrack-debug.apk",
                "browser_download_url": "https://github.com/Nio20-max/FridgeTrack/releases/download/v2.5.0-6/FridgeTrack-debug.apk",
                "digest": "sha256:" + "d" * 64,
            },
            {
                "name": "FridgeTrack.apk",
                "browser_download_url": "https://github.com/Nio20-max/FridgeTrack/releases/download/v2.5.0-6/FridgeTrack.apk",
                "digest": digest,
            },
        ],
    }
    parsed = app_module._parse_github_release(payload)
    assert parsed is not None
    assert parsed["apk_url"].endswith("/FridgeTrack.apk")
    assert not parsed["apk_url"].endswith("debug.apk")
    assert parsed["sha256"] == "c" * 64
    assert parsed["version_code"] == 6

    # Case-insensitive exact name is accepted
    case_payload = json.loads(json.dumps(payload))
    case_payload["assets"][1]["name"] = "fridgetrack.APK"
    assert app_module._parse_github_release(case_payload)["sha256"] == "c" * 64

    # Missing / malformed digest on the exact asset fails closed (no update metadata)
    for bad_digest in (None, "", "sha256:short", "sha256:" + "z" * 64, "md5:" + "a" * 32):
        no_digest = json.loads(json.dumps(payload))
        if bad_digest is None:
            no_digest["assets"][1].pop("digest")
        else:
            no_digest["assets"][1]["digest"] = bad_digest
        assert app_module._parse_github_release(no_digest) is None, bad_digest

    # Only a debug APK (no exact FridgeTrack.apk) -> no release
    debug_only = json.loads(json.dumps(payload))
    debug_only["assets"] = [debug_only["assets"][0]]
    assert app_module._parse_github_release(debug_only) is None


def test_app_latest_github_release_without_apk_falls_back(client: TestClient, monkeypatch):
    monkeypatch.setattr(app_module, "_github_release_cache", None)
    payload = {
        "tag_name": "v9.9.9",
        "name": "No APK",
        "body": "source only",
        "assets": [{"name": "source.tar.gz", "browser_download_url": "https://github.com/x/y/releases/download/v9.9.9/source.tar.gz"}],
    }

    class FakeResp:
        def read(self) -> bytes:
            return json.dumps(payload).encode("utf-8")

        def __enter__(self):
            return self

        def __exit__(self, *args):
            return None

    with patch("app.urllib.request.urlopen", return_value=FakeResp()):
        resp = client.get("/api/app/latest")
    assert resp.status_code == 200
    assert resp.json() == dict(app_module.DEFAULT_APP_METADATA)


def test_add_to_shopping_list_separates_incompatible_units_and_backfills_barcode(client: TestClient):
    import services

    from db import db_session

    with db_session() as conn:
        client.post("/api/shopping", json={"name": "Mehl", "quantity": 200, "unit": "g"})
        client.post("/api/shopping", json={"name": "Mehl", "quantity": 2, "unit": "Stk"})
        # Same name/unit with whitespace and case differences should merge
        merged = services.add_to_shopping_list(
            conn, name="  mehl ", quantity=300, unit=" G ", barcode="4001234567890"
        )
        assert merged["quantity"] == 500
        assert merged["unit"] == "g"
        assert merged["barcode"] == "4001234567890"

    rows = client.get("/api/shopping").json()
    assert sorted((r["unit"], r["quantity"]) for r in rows) == [
        ("Stk", 2),
        ("g", 500),
    ]


def test_meal_plan_to_shopping_aggregates_across_entries(client: TestClient):
    r1 = client.post(
        "/api/recipes",
        json={
            "name": "Pasta",
            "servings": 2,
            "ingredients": [
                {"name": "Spaghetti", "quantity": 200, "unit": "g"},
                {"name": "Salz", "quantity": 0.4, "unit": "TL"},
            ],
        },
    ).json()
    r2 = client.post(
        "/api/recipes",
        json={
            "name": "Auflauf",
            "servings": 2,
            "ingredients": [
                {"name": "Spaghetti", "quantity": 150, "unit": "g"},
                {"name": "Spaghetti", "quantity": 1, "unit": "Stk"},
            ],
        },
    ).json()
    client.post(
        "/api/meal-plan",
        json={"plan_date": "2026-12-30", "meal_type": "lunch", "recipe_id": r1["id"], "servings": 2},
    )
    client.post(
        "/api/meal-plan",
        json={"plan_date": "2026-12-30", "meal_type": "dinner", "recipe_id": r2["id"], "servings": 2},
    )
    res = client.post(
        "/api/meal-plan/to-shopping",
        json={"start": "2026-12-30", "end": "2026-12-30"},
    )
    assert res.status_code == 200
    data = res.json()
    assert data["added"] == 3
    by_key = {(i["name"], i["unit"]): i["quantity"] for i in data["items"]}
    # 200 g + 150 g = 350 g -> 350 (not 200 and 150 separately)
    assert by_key[("Spaghetti", "g")] == 350
    assert by_key[("Spaghetti", "Stk")] == 1
    assert by_key[("Salz", "TL")] == 1
    assert len(client.get("/api/shopping").json()) == 3


def test_cook_recipe_does_not_over_decrement_shared_inventory_row(client: TestClient):
    rec = client.post(
        "/api/recipes",
        json={
            "name": "Zwiebel-Pfanne",
            "servings": 2,
            "ingredients": [
                {"name": "Zwiebel", "quantity": 1, "unit": "Stk"},
                {"name": "Zwiebeln frisch", "quantity": 1, "unit": "Stk"},
            ],
        },
    ).json()
    item = client.post("/api/items", json={"name": "Zwiebeln", "quantity": 1}).json()
    res = client.post(f"/api/recipes/{rec['id']}/cook", json={"servings": 2})
    assert res.status_code == 200
    assert res.json()["decremented_items"] == ["Zwiebeln"]
    # Item should be deleted once, no negative quantity / double decrement
    assert client.get("/api/items").json() == []


def test_extract_microdata_ignores_nav_breadcrumb_name(client: TestClient):
    import services

    html_doc = """
    <html><body>
      <nav itemscope itemtype="https://schema.org/BreadcrumbList">
        <span itemprop="itemListElement"><span itemprop="name">Startseite</span></span>
      </nav>
      <div itemscope itemtype="https://schema.org/Recipe">
        <h1 itemprop="name">Echter Kuchen</h1>
        <span itemprop="recipeYield">4 Portionen</span>
        <ul><li itemprop="recipeIngredient">200 g Mehl</li></ul>
      </div>
    </body></html>
    """
    result = services._extract_microdata(html_doc, "https://example.test/kuchen")
    assert result is not None
    assert result["name"] == "Echter Kuchen"
    assert result["servings"] == 4
    assert result["ingredients"][0]["name"] == "Mehl"


def test_lookup_barcode_url_encodes_and_expires_negative_cache(client: TestClient):
    import services

    class FakeResp:
        status = 200
        headers = {}

        def read(self):
            return json.dumps({"status": 0}).encode("utf-8")

        def __enter__(self):
            return self

        def __exit__(self, *args):
            return False

    weird_code = "4001234567890"
    with patch("services._safe_urlopen", return_value=FakeResp()) as mock_open:
        res = client.get(f"/api/lookup/{urllib.parse.quote(weird_code, safe='')}")
        assert res.status_code == 200
        assert res.json()["found"] is False
        assert mock_open.call_count == 4

    # Age the negative cache past its 24h TTL and confirm re-check happens
    from db import db_session

    with db_session() as conn:
        conn.execute(
            "UPDATE products SET updated_at = ? WHERE barcode = ?",
            ("2000-01-01T00:00:00+00:00", weird_code),
        )
    with patch("services._safe_urlopen", return_value=FakeResp()) as mock_open:
        res2 = client.get(f"/api/lookup/{urllib.parse.quote(weird_code, safe='')}")
        assert res2.status_code == 200
        assert mock_open.call_count == 4


def test_import_async_web_job_and_status_endpoints(client: TestClient):
    fake_html = """
    <html><head><script type="application/ld+json">
    {"@context": "https://schema.org", "@type": "Recipe", "name": "Async Pfannkuchen",
     "recipeYield": "2 Portionen", "recipeIngredient": ["200 g Mehl", "2 Eier"],
     "recipeInstructions": ["Alles verrühren", "In der Pfanne backen"]}
    </script></head><body></body></html>
    """

    with patch("services._safe_urlopen", return_value=FakeHtmlResp(fake_html.encode("utf-8"))):
        resp = client.post(
            "/api/recipes/import-async",
            json={"url": "https://example.test/pfannkuchen"},
        )
    assert resp.status_code == 202
    job = resp.json()
    assert job["status"] == "pending"
    assert job["url"] == "https://example.test/pfannkuchen"
    job_id = job["job_id"]

    detail = client.get(f"/api/recipes/import-jobs/{job_id}")
    assert detail.status_code == 200
    data = detail.json()
    assert data["status"] == "done"
    assert data["source_type"] == "web"
    assert data["recipe_name"] == "Async Pfannkuchen"
    assert data["recipe_id"] is not None
    assert data["error"] is None
    assert client.get(f"/api/recipes/{data['recipe_id']}").json()["name"] == "Async Pfannkuchen"

    jobs = client.get("/api/recipes/import-jobs").json()
    assert len(jobs) == 1
    assert jobs[0]["id"] == job_id
    assert client.get("/api/recipes/import-jobs/99999").status_code == 404


def test_import_async_instagram_reel_mocked_caption(client: TestClient):
    import services

    caption = (
        "🔥 15-Minuten Pasta\n"
        "Für 2 Portionen · 15 Min\n"
        "Zutaten:\n"
        "200 g Spaghetti\n"
        "2 Tomaten\n"
        "Zubereitung:\n"
        "1. Nudeln kochen\n"
        "2. Tomaten würfeln und vermengen\n"
        "#pasta #schnell #rezept\n"
        "Follow für mehr!"
    )
    meta = {
        "description": caption,
        "title": "15-Minuten Pasta",
        "thumbnail": "https://example.test/pasta.jpg",
        "uploader": "cooker",
    }

    with (
        patch("services.shutil.which", return_value=None),
        patch("services._embed_instagram_metadata", return_value=meta) as mock_embed,
    ):
        resp = client.post(
            "/api/recipes/import-async",
            json={"url": "https://www.instagram.com/reel/ABC123xyz/"},
        )
    assert resp.status_code == 202
    job_id = resp.json()["job_id"]
    assert mock_embed.call_count == 1

    job = client.get(f"/api/recipes/import-jobs/{job_id}").json()
    assert job["status"] == "done"
    assert job["source_type"] == "instagram"
    assert job["recipe_name"] == "15-Minuten Pasta"
    recipe = client.get(f"/api/recipes/{job['recipe_id']}").json()
    assert recipe["source_url"] == "https://www.instagram.com/reel/ABC123xyz/"
    assert recipe["image_url"] == "https://example.test/pasta.jpg"
    assert recipe["servings"] == 2
    assert recipe["prep_minutes"] == 15
    assert {i["name"] for i in recipe["ingredients"]} == {"Spaghetti", "Tomaten"}
    assert len(recipe["steps"]) == 2
    assert "#pasta" not in json.dumps(recipe)


def test_import_async_instagram_ytdlp_strategy(client: TestClient):
    import services

    caption = (
        "Schneller Salat\n"
        "Zutaten:\n"
        "1 Gurke\n"
        "2 Tomaten\n"
        "Zubereitung:\n"
        "1. Schneiden\n"
        "2. Mischen\n"
    )

    with (
        patch("services.shutil.which", return_value="/usr/bin/yt-dlp"),
        patch(
            "services.subprocess.run",
            return_value=type(
                "Proc",
                (),
                {
                    "returncode": 0,
                    "stdout": json.dumps(
                        {
                            "description": caption,
                            "title": "Schneller Salat",
                            "thumbnail": "https://example.test/salat.jpg",
                            "uploader": "chef",
                        }
                    ),
                },
            )(),
        ) as mock_run,
        patch("services._embed_instagram_metadata") as mock_embed,
    ):
        result = services.import_instagram_recipe("https://www.instagram.com/reels/XYZ789/")
    assert mock_run.call_count == 1
    assert mock_embed.call_count == 0
    assert result["name"] == "Schneller Salat"
    assert result["image_url"] == "https://example.test/salat.jpg"
    assert len(result["ingredients"]) == 2


def test_instagram_embed_captioned_fallback():
    import services

    page = (
        '<html><head><meta property="og:image" content="https://example.test/cake.jpg">'
        '</head><body><div class="Caption">Schokoladenkuchen\n'
        'Zutaten:\n200 g Mehl\n3 Eier\n'
        'Zubereitung:\n1. Alles mischen\n2. Backen #kuchen\n'
        '</div></body></html>'
    )

    class FakeResp:
        headers = type("H", (), {"get": lambda s, k, d=None: d, "get_content_charset": lambda s: "utf-8"})()

        def read(self):
            return page.encode("utf-8")

        def __enter__(self):
            return self

        def __exit__(self, *args):
            return False

    with (
        patch("services.shutil.which", return_value=None),
        patch("services._safe_urlopen", return_value=FakeResp()) as mock_open,
    ):
        result = services.import_instagram_recipe("https://www.instagram.com/p/ABC_123/")
    assert "/p/ABC_123/embed/captioned/" in mock_open.call_args[0][0].full_url
    assert result["name"] == "Schokoladenkuchen"
    assert result["image_url"] == "https://example.test/cake.jpg"
    assert {i["name"] for i in result["ingredients"]} == {"Mehl", "Eier"}
    assert len(result["steps"]) == 2



def test_recipes_expiring_ingredients_and_sort(client: TestClient):
    today = date.today()
    expired = (today - timedelta(days=1)).isoformat()
    soon = (today + timedelta(days=3)).isoformat()
    fresh = (today + timedelta(days=10)).isoformat()

    omelett = _create_omelett(client)
    pasta = client.post(
        "/api/recipes",
        json={
            "name": "Pasta mit Tomatensoße",
            "ingredients": [
                {"name": "Nudeln", "quantity": 200, "unit": "g"},
                {"name": "Tomaten", "quantity": 2, "unit": "Stk"},
            ],
        },
    ).json()
    salad = client.post(
        "/api/recipes",
        json={
            "name": "Nur Nudeln",
            "ingredients": [{"name": "Nudeln", "quantity": 100, "unit": "g"}],
        },
    ).json()

    # Expiring / expired in-stock batches
    client.post("/api/items", json={"name": "Bio-Eier", "expiry_date": soon, "quantity": 4})
    client.post("/api/items", json={"name": "Vollmilch", "expiry_date": expired, "quantity": 1})
    client.post("/api/items", json={"name": "Tomaten", "expiry_date": soon, "quantity": 2})
    # Fresh stock does NOT count as expiring
    client.post("/api/items", json={"name": "Nudeln", "expiry_date": fresh, "quantity": 5})
    # Zero quantity expiring item does NOT count (not in stock)
    client.post("/api/items", json={"name": "Gouda Käse", "expiry_date": expired, "quantity": 0})

    by_id = {r["id"]: r for r in client.get("/api/recipes").json()}

    assert by_id[omelett["id"]]["expiring_match_count"] == 3
    assert set(by_id[omelett["id"]]["expiring_ingredients"]) == {"Eier", "Milch", "Tomaten"}
    assert by_id[omelett["id"]]["match_percent"] == 60  # Eier, Milch, Tomaten in stock

    assert by_id[pasta["id"]]["expiring_match_count"] == 1
    assert by_id[pasta["id"]]["expiring_ingredients"] == ["Tomaten"]
    assert by_id[pasta["id"]]["match_percent"] == 100

    assert by_id[salad["id"]]["expiring_match_count"] == 0
    assert by_id[salad["id"]]["expiring_ingredients"] == []

    sorted_recipes = client.get("/api/recipes?sort=expiring").json()
    assert [r["id"] for r in sorted_recipes] == [
        omelett["id"],
        pasta["id"],
        salad["id"],
    ]
    assert [r["expiring_match_count"] for r in sorted_recipes] == [3, 1, 0]

    # Same expiring_match_count is broken by match_percent DESC
    lower_match = client.post(
        "/api/recipes",
        json={
            "name": "Tomaten mit Pfeffer",
            "ingredients": [
                {"name": "Tomaten", "quantity": 2, "unit": "Stk"},
                {"name": "Pfeffer", "quantity": 1, "unit": "g"},
            ],
        },
    ).json()
    ordered = client.get("/api/recipes?sort=expiring").json()
    ids = [r["id"] for r in ordered]
    assert ids.index(pasta["id"]) < ids.index(lower_match["id"])
    assert ordered[ids.index(pasta["id"])]["match_percent"] == 100
    assert ordered[ids.index(lower_match["id"])]["match_percent"] == 50
    assert ordered[ids.index(lower_match["id"])]["expiring_match_count"] == 1


def test_favorites_and_min_quantity_auto_restock(client: TestClient):
    milk = client.post(
        "/api/items",
        json={
            "name": "Vollmilch",
            "barcode": "4001234567890",
            "quantity": 3,
            "unit": "Stk",
            "is_favorite": True,
            "min_quantity": 2,
        },
    )
    assert milk.status_code == 201
    milk_data = milk.json()
    assert milk_data["is_favorite"] is True
    assert milk_data["min_quantity"] == 2

    butter = client.post("/api/items", json={"name": "Butter", "quantity": 1}).json()
    assert butter["is_favorite"] is False
    assert butter["min_quantity"] == 0

    all_items = client.get("/api/items").json()
    assert all("is_favorite" in it and "min_quantity" in it for it in all_items)
    favs = client.get("/api/items?favorites_only=true").json()
    assert [it["name"] for it in favs] == ["Vollmilch"]
    assert client.get("/api/items?favorites_only=false").json() == all_items

    # Validation: min_quantity must be >= 0
    bad = client.post("/api/items", json={"name": "Zucker", "min_quantity": -1})
    assert bad.status_code == 422

    # adjust_item: 3 -> 2 is still at min_quantity, no restock
    adj = client.post(f"/api/items/{milk_data['id']}/adjust", json={"delta": -1})
    assert adj.status_code == 200
    assert adj.json()["item"]["quantity"] == 2
    assert client.get("/api/shopping").json() == []

    # 2 -> 1 triggers shortfall of 1
    adj = client.post(f"/api/items/{milk_data['id']}/adjust", json={"delta": -1})
    assert adj.json()["added_to_shopping"] is True
    shopping = client.get("/api/shopping").json()
    assert len(shopping) == 1
    assert shopping[0]["name"] == "Vollmilch"
    assert shopping[0]["barcode"] == "4001234567890"
    assert shopping[0]["quantity"] == 1

    # A second reduction to 0 adds only the additional shortfall (1)
    adj = client.post(f"/api/items/{milk_data['id']}/adjust", json={"delta": -1})
    assert adj.json()["deleted"] is True
    shopping = client.get("/api/shopping").json()
    assert len(shopping) == 1
    assert shopping[0]["quantity"] == 2

    # Existing unchecked shopping quantities count towards the shortfall
    for s in client.get("/api/shopping").json():
        client.delete(f"/api/shopping/{s['id']}")
    client.post("/api/shopping", json={"name": "Vollmilch", "quantity": 3, "unit": "Stk"})
    replenished = client.post(
        "/api/items",
        json={"name": "Vollmilch", "barcode": "4001234567890", "quantity": 1, "min_quantity": 2},
    ).json()
    client.post(f"/api/items/{replenished['id']}/adjust", json={"delta": -1})
    assert client.get("/api/shopping").json()[0]["quantity"] == 3  # already covered

    # scan_code (mode out): sums batches with the same barcode
    for s in client.get("/api/shopping").json():
        client.delete(f"/api/shopping/{s['id']}")
    batch_a = client.post(
        "/api/items",
        json={"name": "Vollmilch", "barcode": "4001234567890", "quantity": 1, "min_quantity": 3},
    ).json()
    client.post(
        "/api/items",
        json={"name": "Vollmilch", "barcode": "4001234567890", "quantity": 1, "min_quantity": 0},
    )
    scan = client.post(
        "/api/scan",
        json={"code": "4001234567890", "mode": "out", "quantity": 1},
    )
    assert scan.status_code == 200
    # 1 remaining across the two batches -> shortfall of 2
    assert client.get("/api/shopping").json()[0]["quantity"] == 2
    assert batch_a["min_quantity"] == 3

    # update_item lowering quantity triggers restock
    for s in client.get("/api/shopping").json():
        client.delete(f"/api/shopping/{s['id']}")
    staple = client.post(
        "/api/items",
        json={"name": "Reis", "quantity": 5, "min_quantity": 3, "is_favorite": True},
    ).json()
    upd = client.put(f"/api/items/{staple['id']}", json={"quantity": 1})
    assert upd.status_code == 200
    assert upd.json()["is_favorite"] is True
    assert upd.json()["min_quantity"] == 3
    shopping = client.get("/api/shopping").json()
    assert [(s["name"], s["quantity"]) for s in shopping] == [("Reis", 2)]

    # cook_recipe decreasing a staple below min_quantity also auto-restocks
    for s in client.get("/api/shopping").json():
        client.delete(f"/api/shopping/{s['id']}")
    client.post("/api/items", json={"name": "Eier", "quantity": 4, "min_quantity": 3, "unit": "Stk"})
    rec = client.post(
        "/api/recipes",
        json={"name": "Spiegelei", "ingredients": [{"name": "Eier", "quantity": 2, "unit": "Stk"}]},
    ).json()
    cook = client.post(f"/api/recipes/{rec['id']}/cook")
    assert cook.status_code == 200
    assert cook.json()["decremented_items"] == ["Eier"]
    # 4 -> 2 (scaled ingredient quantity 2 Stk) => shortfall of 1 (plus earlier Reis restock)
    shopping_names = [(s["name"], s["quantity"]) for s in client.get("/api/shopping").json()]
    assert ("Eier", 1) in shopping_names
    for s in client.get("/api/shopping").json():
        client.delete(f"/api/shopping/{s['id']}")
    client.post(f"/api/recipes/{rec['id']}/cook", json={"servings": 4})
    # 2 -> 0: no remaining inventory row to trigger min_quantity auto-restock
    assert "Eier" not in {s["name"] for s in client.get("/api/shopping").json()}

    # Update favorite / min_quantity through ItemUpdate
    fav_update = client.put(f"/api/items/{butter['id']}", json={"is_favorite": True, "min_quantity": 1})
    assert fav_update.json()["is_favorite"] is True
    assert fav_update.json()["min_quantity"] == 1
    assert [it["name"] for it in client.get("/api/items?favorites_only=true").json()] == ["Butter", "Reis"]


def test_items_migration_adds_favorite_and_min_quantity(tmp_path, monkeypatch):
    import sqlite3

    from db import init_db

    db_file = tmp_path / "legacy_items.db"
    conn = sqlite3.connect(str(db_file))
    conn.executescript(
        """
        CREATE TABLE items (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            barcode TEXT,
            name TEXT NOT NULL,
            quantity INTEGER NOT NULL DEFAULT 1,
            unit TEXT NOT NULL DEFAULT 'Stk',
            expiry_date TEXT,
            created_at TEXT NOT NULL,
            updated_at TEXT NOT NULL
        );
        INSERT INTO items (name, created_at, updated_at)
        VALUES ('Altbestand', '2026-01-01', '2026-01-01');
        """
    )
    conn.commit()
    conn.close()

    init_db(str(db_file))
    init_db(str(db_file))  # idempotent
    with sqlite3.connect(str(db_file)) as c:
        c.row_factory = sqlite3.Row
        cols = {r["name"] for r in c.execute("PRAGMA table_info(items)").fetchall()}
        assert {"is_favorite", "min_quantity"}.issubset(cols)
        row = c.execute("SELECT * FROM items WHERE name = 'Altbestand'").fetchone()
        assert row["is_favorite"] == 0
        assert row["min_quantity"] == 0


def test_shopping_update_quantity(client: TestClient):
    created = client.post(
        "/api/shopping",
        json={
            "name": "Brot",
            "barcode": "4001234567890",
            "quantity": 2,
            "unit": "Stk",
            "notes": "Vollkorn",
            "checked": False,
        },
    )
    assert created.status_code == 201
    item_id = created.json()["id"]

    def get_row() -> dict:
        rows = [r for r in client.get("/api/shopping").json() if r["id"] == item_id]
        assert len(rows) == 1
        return rows[0]

    # Increasing quantity via quantity-only PUT keeps all other fields intact
    up = client.put(f"/api/shopping/{item_id}", json={"quantity": 7})
    assert up.status_code == 200
    assert up.json()["quantity"] == 7
    assert up.json()["name"] == "Brot"
    assert up.json()["barcode"] == "4001234567890"
    assert up.json()["unit"] == "Stk"
    assert up.json()["notes"] == "Vollkorn"
    assert up.json()["checked"] is False
    assert get_row()["quantity"] == 7

    # Decreasing to the minimum allowed value of 1 persists
    down = client.put(f"/api/shopping/{item_id}", json={"quantity": 1})
    assert down.status_code == 200
    assert down.json()["quantity"] == 1
    assert down.json()["notes"] == "Vollkorn"
    assert get_row()["quantity"] == 1

    # Quantity combined with another field applies both
    combined = client.put(f"/api/shopping/{item_id}", json={"quantity": 4, "checked": True})
    assert combined.status_code == 200
    assert combined.json()["quantity"] == 4
    assert combined.json()["checked"] is True
    assert combined.json()["name"] == "Brot"
    assert combined.json()["unit"] == "Stk"
    assert get_row()["quantity"] == 4
    assert get_row()["checked"] is True

    # Invalid quantities rejected with 422, leaving the stored value untouched
    for invalid in (0, -1, -5, 1.5, True, "3", None):
        resp = client.put(f"/api/shopping/{item_id}", json={"quantity": invalid})
        assert resp.status_code == 422, f"expected 422 for quantity={invalid!r}, got {resp.status_code}"
        assert get_row()["quantity"] == 4

    # Invalid payloads mixing a bad quantity with valid fields do not partially apply
    bad_mixed = client.put(
        f"/api/shopping/{item_id}", json={"quantity": 0, "name": "Sollte nicht gespeichert werden"}
    )
    assert bad_mixed.status_code == 422
    assert get_row()["name"] == "Brot"
    assert get_row()["quantity"] == 4

    # Unknown fields are ignored; empty payload is a no-op
    unknown = client.put(f"/api/shopping/{item_id}", json={"unknown_field": 123})
    assert unknown.status_code == 200
    assert unknown.json()["quantity"] == 4
    assert unknown.json()["name"] == "Brot"
    empty = client.put(f"/api/shopping/{item_id}", json={})
    assert empty.status_code == 200
    assert empty.json()["quantity"] == 4

    # Null on other NOT NULL columns is rejected (no 500, no partial write)
    null_name = client.put(f"/api/shopping/{item_id}", json={"name": None})
    assert null_name.status_code == 422
    assert get_row()["name"] == "Brot"
    assert get_row()["quantity"] == 4

    # Nonexistent shopping item returns 404
    assert client.put("/api/shopping/999999", json={"quantity": 2}).status_code == 404

    # POST also enforces the same integer >= 1 quantity rule
    assert client.post("/api/shopping", json={"name": "Butter", "quantity": 0}).status_code == 422
    assert client.post("/api/shopping", json={"name": "Butter", "quantity": -2}).status_code == 422
    assert client.post("/api/shopping", json={"name": "Butter", "quantity": 2.5}).status_code == 422
    assert client.post("/api/shopping", json={"name": "Butter", "quantity": True}).status_code == 422
    assert client.post("/api/shopping", json={"name": "Butter", "quantity": "3"}).status_code == 422
    assert client.post("/api/shopping", json={"name": "Butter", "quantity": None}).status_code == 422
    another = client.post("/api/shopping", json={"name": "Butter", "quantity": 3})
    assert another.status_code == 201
    assert another.json()["quantity"] == 3


def test_shopping_update_clear_nullable_fields_with_explicit_null(client: TestClient):
    created = client.post(
        "/api/shopping",
        json={
            "name": "Brot",
            "barcode": "4001234567890",
            "quantity": 2,
            "unit": "Stk",
            "category": "Backwaren",
            "notes": "Vollkorn",
            "checked": False,
        },
    )
    assert created.status_code == 201
    item_id = created.json()["id"]

    def get_row() -> dict:
        rows = [r for r in client.get("/api/shopping").json() if r["id"] == item_id]
        assert len(rows) == 1
        return rows[0]

    # Clear each nullable column individually with explicit null
    for field in ("barcode", "category", "notes"):
        resp = client.put(f"/api/shopping/{item_id}", json={field: None})
        assert resp.status_code == 200, resp.text
        assert resp.json()[field] is None
        assert get_row()[field] is None

    # All other fields stay intact and NULL is persisted in the DB
    row = get_row()
    assert row["name"] == "Brot"
    assert row["quantity"] == 2
    assert row["unit"] == "Stk"
    assert row["checked"] is False
    assert row["barcode"] is None
    assert row["category"] is None
    assert row["notes"] is None

    # Clearing all nullable columns at once also works
    created2 = client.post(
        "/api/shopping",
        json={
            "name": "Käse",
            "barcode": "1234567890123",
            "quantity": 1,
            "unit": "Stk",
            "category": "Milchprodukte",
            "notes": "Gouda",
        },
    )
    assert created2.status_code == 201
    item2_id = created2.json()["id"]
    clear_all = client.put(
        f"/api/shopping/{item2_id}",
        json={"barcode": None, "category": None, "notes": None},
    )
    assert clear_all.status_code == 200
    assert all(clear_all.json()[f] is None for f in ("barcode", "category", "notes"))
    stored2 = next(r for r in client.get("/api/shopping").json() if r["id"] == item2_id)
    assert all(stored2[f] is None for f in ("barcode", "category", "notes"))
    assert stored2["name"] == "Käse"


def test_shopping_update_rejects_explicit_null_for_not_null_fields(client: TestClient):
    created = client.post(
        "/api/shopping",
        json={
            "name": "Brot",
            "barcode": "4001234567890",
            "quantity": 2,
            "unit": "Stk",
            "category": "Backwaren",
            "notes": "Vollkorn",
            "checked": True,
        },
    )
    assert created.status_code == 201
    item_id = created.json()["id"]
    before = next(r for r in client.get("/api/shopping").json() if r["id"] == item_id)

    for field in ("name", "unit", "quantity", "checked"):
        resp = client.put(f"/api/shopping/{item_id}", json={field: None})
        assert resp.status_code == 422, f"expected 422 for {field}=None, got {resp.status_code}"
        after = next(r for r in client.get("/api/shopping").json() if r["id"] == item_id)
        assert after == before, f"{field}=None must not partially write"

    # Mixed payload with a valid field and a null NOT NULL field must not partially apply
    mixed = client.put(
        f"/api/shopping/{item_id}",
        json={"quantity": 9, "checked": None, "notes": "sollte nicht gespeichert werden"},
    )
    assert mixed.status_code == 422
    after = next(r for r in client.get("/api/shopping").json() if r["id"] == item_id)
    assert after == before


# ---------------------------------------------------------------------------
# Optional authentication: off / token / accounts modes
# ---------------------------------------------------------------------------


@pytest.fixture()
def auth_client(tmp_path, monkeypatch):
    """Fresh TestClient with auth env controlled per test."""
    db_file = tmp_path / "auth_test_fridgetrack.db"
    monkeypatch.setenv("FRIDGETRACK_DB_PATH", str(db_file))
    monkeypatch.delenv("FRIDGETRACK_AUTH_MODE", raising=False)
    monkeypatch.delenv("FRIDGETRACK_API_TOKEN", raising=False)
    monkeypatch.delenv("FRIDGETRACK_AUTH_ORIGIN", raising=False)
    monkeypatch.delenv("FRIDGETRACK_REGISTRATION_ENABLED", raising=False)
    monkeypatch.delenv("FRIDGETRACK_SESSION_TTL_SECONDS", raising=False)
    with TestClient(app_module.app) as c:
        yield c


def test_auth_off_mode_preserves_self_hosted_behavior(auth_client: TestClient):
    cfg = auth_client.get("/api/auth/config")
    assert cfg.status_code == 200
    assert cfg.json() == {
        "auth_required": False,
        "auth_mode": "off",
        "mode": "off",
        "registration_enabled": False,
        "login_endpoint": "",
    }
    assert auth_client.get("/api/items").status_code == 200
    r = auth_client.post("/api/items", json={"name": "OffMilch"})
    assert r.status_code == 201
    assert auth_client.get("/api/items").json()[0]["name"] == "OffMilch"
    # Auth-only endpoints are not exposed in off mode
    assert auth_client.get("/api/auth/me").status_code == 404
    assert auth_client.post("/api/auth/login", json={"username": "a", "password": "b"}).status_code == 404


def test_auth_token_mode(auth_client: TestClient, monkeypatch):
    monkeypatch.setenv("FRIDGETRACK_AUTH_MODE", "token")
    monkeypatch.setenv("FRIDGETRACK_API_TOKEN", "super-secret-token")

    # Exempt paths stay reachable without credentials
    assert auth_client.get("/api/health").status_code == 200
    assert auth_client.get("/api/app/latest").status_code == 200
    assert auth_client.get("/api/app/latest.apk").status_code == 404  # not 401
    cfg = auth_client.get("/api/auth/config")
    assert cfg.status_code == 200
    assert cfg.json() == {
        "auth_required": True,
        "auth_mode": "token",
        "mode": "token",
        "registration_enabled": False,
        "login_endpoint": "",
    }

    # Missing / invalid token
    assert auth_client.get("/api/items").status_code == 401
    assert auth_client.get("/api/items", headers={"Authorization": "Bearer wrong"}).status_code == 401
    assert auth_client.get("/api/items", headers={"Authorization": "Basic super-secret-token"}).status_code == 401

    # Valid Bearer token
    auth = {"Authorization": "Bearer super-secret-token"}
    assert auth_client.get("/api/items", headers=auth).status_code == 200
    created = auth_client.post("/api/items", json={"name": "TokenMilch"}, headers=auth)
    assert created.status_code == 201
    assert [it["name"] for it in auth_client.get("/api/items", headers=auth).json()] == ["TokenMilch"]


def test_auth_accounts_mode_registration_login_isolation_and_logout(auth_client: TestClient, monkeypatch):
    monkeypatch.setenv("FRIDGETRACK_AUTH_MODE", "accounts")
    monkeypatch.setenv("FRIDGETRACK_AUTH_ORIGIN", "https://app.example")

    cfg = auth_client.get("/api/auth/config")
    assert cfg.json() == {
        "auth_required": True,
        "auth_mode": "accounts",
        "mode": "accounts",
        "registration_enabled": True,
        "login_endpoint": "/api/auth/login",
    }
    assert auth_client.get("/api/items").status_code == 401
    assert auth_client.get("/api/auth/me").status_code == 401

    # Weak passwords rejected
    weak = auth_client.post("/api/auth/register", json={"username": "alice", "password": "short"})
    assert weak.status_code == 400
    weak2 = auth_client.post("/api/auth/register", json={"username": "alice", "password": "onlyletters"})
    assert weak2.status_code == 400

    # Register two users
    r1 = auth_client.post("/api/auth/register", json={"username": "alice", "password": "AlicePass123"})
    assert r1.status_code == 201
    u1 = r1.json()
    assert u1["username"] == "alice"
    assert u1["token_type"] == "bearer"
    assert u1["access_token"]

    dup = auth_client.post("/api/auth/register", json={"username": "ALICE", "password": "AlicePass123"})
    assert dup.status_code == 409

    r2 = auth_client.post("/api/auth/register", json={"username": "bob", "password": "BobPass456"})
    assert r2.status_code == 201
    u2 = r2.json()

    h1 = {"Authorization": f"Bearer {u1['access_token']}"}
    h2 = {"Authorization": f"Bearer {u2['access_token']}"}

    # /api/auth/me
    me1 = auth_client.get("/api/auth/me", headers=h1)
    assert me1.status_code == 200
    assert me1.json()["username"] == "alice"
    assert auth_client.get("/api/auth/me", headers=h2).json()["username"] == "bob"

    # Login: wrong password does not leak user existence
    bad_user = auth_client.post("/api/auth/login", json={"username": "nobody", "password": "WrongPass123"})
    bad_pass = auth_client.post("/api/auth/login", json={"username": "alice", "password": "WrongPass123"})
    assert bad_user.status_code == 401
    assert bad_pass.status_code == 401
    assert bad_user.json() == bad_pass.json() == {"detail": "Invalid username or password"}

    login = auth_client.post("/api/auth/login", json={"username": "alice", "password": "AlicePass123"})
    assert login.status_code == 200
    assert login.json()["access_token"]

    # Complete data isolation between users
    i1 = auth_client.post("/api/items", json={"name": "AliceMilch"}, headers=h1)
    i2 = auth_client.post("/api/items", json={"name": "BobBrot"}, headers=h2)
    assert i1.status_code == 201 and i2.status_code == 201
    assert [it["name"] for it in auth_client.get("/api/items", headers=h1).json()] == ["AliceMilch"]
    assert [it["name"] for it in auth_client.get("/api/items", headers=h2).json()] == ["BobBrot"]
    # Both users have their own DB (per-user isolation): the same numeric ID
    # refers to a different row for each user, so Bob's delete cannot touch Alice's data.
    assert auth_client.delete(f"/api/items/{i1.json()['id']}", headers=h2).status_code == 200
    assert auth_client.get("/api/items", headers=h2).json() == []
    assert [it["name"] for it in auth_client.get("/api/items", headers=h1).json()] == ["AliceMilch"]

    # Logout invalidates only that session
    assert auth_client.post("/api/auth/logout", headers=h1).status_code == 200
    assert auth_client.get("/api/items", headers=h1).status_code == 401
    assert auth_client.get("/api/items", headers=h2).status_code == 200


def test_auth_accounts_cors_restricted_and_rate_limiting(auth_client: TestClient, monkeypatch):
    import auth as auth_module

    monkeypatch.setenv("FRIDGETRACK_AUTH_MODE", "accounts")
    monkeypatch.setenv("FRIDGETRACK_AUTH_ORIGIN", "https://app.example")

    ok = auth_client.get("/api/health", headers={"Origin": "https://app.example"})
    assert ok.headers.get("access-control-allow-origin") == "https://app.example"
    denied = auth_client.get("/api/health", headers={"Origin": "https://evil.example"})
    assert "access-control-allow-origin" not in denied.headers
    preflight = auth_client.options(
        "/api/items",
        headers={
            "Origin": "https://evil.example",
            "Access-Control-Request-Method": "GET",
        },
    )
    assert preflight.status_code == 204  # no wildcard CORS headers granted
    assert "access-control-allow-origin" not in preflight.headers

    # Bounded in-memory rate limiting on login
    monkeypatch.setattr(auth_module, "_RATE_LIMIT_MAX_ATTEMPTS", 3)
    auth_module._rate_attempts.clear()
    for _ in range(3):
        r = auth_client.post(
            "/api/auth/login", json={"username": "nobody", "password": "WrongPass123"}
        )
        assert r.status_code == 401
    limited = auth_client.post(
        "/api/auth/login", json={"username": "nobody", "password": "WrongPass123"}
    )
    assert limited.status_code == 429


def test_auth_config_contract_all_modes(auth_client: TestClient, monkeypatch):
    """Discovery contract matches Android FridgeApiClient and website expectations."""
    # off
    cfg = auth_client.get("/api/auth/config").json()
    assert cfg == {
        "auth_required": False,
        "auth_mode": "off",
        "mode": "off",
        "registration_enabled": False,
        "login_endpoint": "",
    }

    # token: API requires Bearer, but no interactive account login form
    monkeypatch.setenv("FRIDGETRACK_AUTH_MODE", "token")
    monkeypatch.setenv("FRIDGETRACK_API_TOKEN", "tok")
    cfg = auth_client.get("/api/auth/config").json()
    assert cfg == {
        "auth_required": True,
        "auth_mode": "token",
        "mode": "token",
        "registration_enabled": False,
        "login_endpoint": "",
    }

    # accounts with registration enabled
    monkeypatch.setenv("FRIDGETRACK_AUTH_MODE", "accounts")
    monkeypatch.setenv("FRIDGETRACK_AUTH_ORIGIN", "https://app.example")
    cfg = auth_client.get("/api/auth/config").json()
    assert cfg == {
        "auth_required": True,
        "auth_mode": "accounts",
        "mode": "accounts",
        "registration_enabled": True,
        "login_endpoint": "/api/auth/login",
    }

    # accounts with registration disabled
    monkeypatch.setenv("FRIDGETRACK_REGISTRATION_ENABLED", "0")
    cfg = auth_client.get("/api/auth/config").json()
    assert cfg["registration_enabled"] is False
    assert cfg["auth_mode"] == "accounts"
    assert cfg["login_endpoint"] == "/api/auth/login"

    # CORS responses carry Vary: Origin
    assert auth_client.get(
        "/api/auth/config", headers={"Origin": "https://app.example"}
    ).headers["vary"] == "Origin"
    assert auth_client.get(
        "/api/auth/config", headers={"Origin": "https://evil.example"}
    ).headers["vary"] == "Origin"


def test_auth_bearer_only_no_csrf_cookie_surface(auth_client: TestClient, monkeypatch):
    """H1 regression: no session cookie is ever issued or accepted."""
    monkeypatch.setenv("FRIDGETRACK_AUTH_MODE", "accounts")
    monkeypatch.setenv("FRIDGETRACK_AUTH_ORIGIN", "https://app.example")

    reg = auth_client.post(
        "/api/auth/register",
        json={"username": "csrfuser", "password": "CsrfPass123"},
    )
    assert reg.status_code == 201
    assert "set-cookie" not in reg.headers
    token = reg.json()["access_token"]

    login = auth_client.post(
        "/api/auth/login",
        json={"username": "csrfuser", "password": "CsrfPass123"},
    )
    assert login.status_code == 200
    assert "set-cookie" not in login.headers
    assert login.json()["access_token"]

    # Even if an attacker/broken client plants a session cookie, it is ignored.
    auth_client.cookies.set("fridgetrack_session", token)
    assert auth_client.get("/api/items").status_code == 401
    evil = auth_client.post(
        "/api/items",
        json={"name": "EvilMilch"},
        headers={"Origin": "https://evil.example"},
    )
    assert evil.status_code == 403
    assert auth_client.get("/api/items").status_code == 401

    # Allowed Origin + Bearer works; allowed Origin alone (no Bearer) does not.
    allowed = auth_client.post(
        "/api/items",
        json={"name": "GoodMilch"},
        headers={
            "Origin": "https://app.example",
            "Authorization": f"Bearer {token}",
        },
    )
    assert allowed.status_code == 201
    assert auth_client.post(
        "/api/items",
        json={"name": "NoBearer"},
        headers={"Origin": "https://app.example"},
    ).status_code == 401

    # Logout is Bearer-only and sets no cookie.
    out = auth_client.post(
        "/api/auth/logout", headers={"Authorization": f"Bearer {token}"}
    )
    assert out.status_code == 200
    assert "set-cookie" not in out.headers
    assert auth_client.get(
        "/api/items", headers={"Authorization": f"Bearer {token}"}
    ).status_code == 401
    auth_client.cookies.clear()


def test_auth_login_and_register_email_alias(auth_client: TestClient, monkeypatch):
    """H3 regression: website/Android identifier payloads work with username and email alias."""
    import auth as auth_module

    monkeypatch.setenv("FRIDGETRACK_AUTH_MODE", "accounts")
    monkeypatch.setenv("FRIDGETRACK_AUTH_ORIGIN", "https://app.example")
    auth_module._rate_attempts.clear()

    # Website-style email-as-username registration
    reg = auth_client.post(
        "/api/auth/register",
        json={"email": "alice@example.com", "password": "AlicePass123"},
    )
    assert reg.status_code == 201
    assert reg.json()["username"] == "alice@example.com"
    assert "set-cookie" not in reg.headers

    # Login with username key and email-style value (Android payload)
    login_username = auth_client.post(
        "/api/auth/login",
        json={
            "email": "alice@example.com",
            "username": "alice@example.com",
            "password": "AlicePass123",
        },
    )
    assert login_username.status_code == 200
    assert login_username.json()["access_token"]

    # Login with email alias only
    login_email = auth_client.post(
        "/api/auth/login",
        json={"email": "alice@example.com", "password": "AlicePass123"},
    )
    assert login_email.status_code == 200
    assert login_email.json()["access_token"]

    # Plain username registration/login still works
    reg2 = auth_client.post(
        "/api/auth/register",
        json={"username": "bob", "password": "BobPass456"},
    )
    assert reg2.status_code == 201
    assert auth_client.post(
        "/api/auth/login", json={"username": "BOB", "password": "BobPass456"}
    ).status_code == 200


# ---------------------------------------------------------------------------
# SSRF / import hardening (H2) and barcode validation (M1)
# ---------------------------------------------------------------------------


def _public_addrinfo(*args, **kwargs):
    return [(2, 1, 6, "", ("93.184.216.34", 443))]


@pytest.mark.parametrize(
    "bad_url",
    [
        "https://127.0.0.1/",
        "https://127.0.0.1/secret",
        "https://169.254.169.254/latest/meta-data/",
        "https://10.0.0.1/",
        "https://192.168.1.1/",
        "https://172.16.0.1/",
        "https://[::1]/",
        "https://[fc00::1]/",
        "https://0.0.0.0/",
        "http://localhost/",
        "https://localhost/",
        "https://foo.local/",
        "https://metadata.google.internal/computeMetadata/v1/",
        "https://user:pass@example.com/recipe",
        "ftp://example.com/recipe",
        "file:///etc/passwd",
        "https:///no-host",
    ],
)
def test_import_rejects_private_and_disallowed_urls(client: TestClient, bad_url: str):
    with patch("services._resolve_addrinfo", side_effect=_public_addrinfo) as mock_dns, patch(
        "services._build_opener"
    ) as mock_opener:
        r1 = client.post("/api/recipes/import", json={"url": bad_url})
        r2 = client.post("/api/recipes/import-async", json={"url": bad_url})
    assert r1.status_code == 422, (bad_url, r1.status_code, r1.json())
    assert r2.status_code == 422, (bad_url, r2.status_code, r2.json())
    mock_opener.assert_not_called()
    # URL-level rejections must not even hit DNS
    assert mock_dns.call_count == 0


def test_import_rejects_dns_resolving_to_private_ip(client: TestClient):
    # Hostname looks public, but DNS resolves to loopback / link-local
    def private_addrinfo(*args, **kwargs):
        return [(2, 1, 6, "", ("169.254.169.254", 443))]

    with patch("services._resolve_addrinfo", side_effect=private_addrinfo), patch(
        "services._build_opener"
    ) as mock_opener:
        r = client.post("/api/recipes/import", json={"url": "https://public.example/recipe"})
    assert r.status_code in (400, 422)
    mock_opener.assert_not_called()


def test_safe_redirect_handler_revalidates_private_redirect():
    import services

    def private_addrinfo(*args, **kwargs):
        return [(2, 1, 6, "", ("127.0.0.1", 80))]

    req = urllib.request.Request("https://public.example/recipe")
    req.redirect_dict = {}
    handler = services._SafeRedirectHandler()
    with patch("services._resolve_addrinfo", side_effect=private_addrinfo):
        with pytest.raises(urllib.error.URLError):
            handler.redirect_request(
                req, None, 302, "Found", {}, "http://169.254.169.254/latest/meta-data/"
            )
        with pytest.raises(urllib.error.URLError):
            handler.redirect_request(
                req, None, 302, "Found", {}, "https://localhost/admin"
            )
    with patch("services._resolve_addrinfo", side_effect=_public_addrinfo):
        req.redirect_dict = {"https://a.example/": 1, "https://b.example/": 1, "https://c.example/": 1}
        with pytest.raises(urllib.error.URLError):
            handler.redirect_request(
                req, None, 302, "Found", {}, "https://public.example/next"
            )


def test_fetch_rejects_oversized_body_and_content_length():
    import services

    class BigClResp:
        headers = {"Content-Length": str(2 * 1024 * 1024 + 1)}

        def get(self, key, default=None):
            return self.headers.get(key, default)

        def read(self, size=-1):
            return b""

    with (
        patch("services._resolve_addrinfo", side_effect=_public_addrinfo),
        patch("services._build_opener") as mock_opener,
    ):
        mock_opener.return_value.open.return_value.__enter__.return_value = BigClResp()
        with pytest.raises(Exception, match="response too large"):
            services._fetch_recipe_html_sync("https://public.example/big")

        class BigBodyResp:
            headers = {}

            def get(self, key, default=None):
                return self.headers.get(key, default)

            def read(self, size=-1):
                return b"x" * (2 * 1024 * 1024 + 1)

        mock_opener.return_value.open.return_value.__enter__.return_value = BigBodyResp()
        with pytest.raises(Exception, match="response too large"):
            services._fetch_recipe_html_sync("https://public.example/big")


def test_fetch_bounds_decompression_ratio():
    import services

    # Compressed payload that expands well beyond the 20x decoded cap
    raw = gzip.compress(b"A" * (1024 * 1024))

    class ZipResp:
        headers = {"Content-Encoding": "gzip"}

        def get(self, key, default=None):
            return self.headers.get(key, default)

        def read(self, size=-1):
            return raw[:size] if size and size > 0 else raw

    with (
        patch("services._resolve_addrinfo", side_effect=_public_addrinfo),
        patch("services._build_opener") as mock_opener,
    ):
        mock_opener.return_value.open.return_value.__enter__.return_value = ZipResp()
        with pytest.raises(Exception, match="decompression ratio too large"):
            services._fetch_recipe_html_sync("https://public.example/zipbomb")


def test_ytdlp_rejects_non_instagram_urls_and_flags(monkeypatch):
    import services

    with patch("services.shutil.which", return_value="/usr/bin/yt-dlp"), patch(
        "services.subprocess.run"
    ) as mock_run:
        for bad in (
            "file:///etc/passwd",
            "https://169.254.169.254/latest/meta-data/",
            "https://example.com/reel/ABC123",
            "https://instagram.com.evil.example/reel/ABC123",
            "https://www.instagram.com/reel/ABC123;rm -rf /",
        ):
            assert services._yt_dlp_instagram_metadata(bad) is None
        mock_run.assert_not_called()

        monkeypatch.setenv("FRIDGETRACK_DISABLE_YTDLP", "1")
        assert services._yt_dlp_instagram_metadata("https://www.instagram.com/reel/ABC123/") is None
        mock_run.assert_not_called()

        monkeypatch.delenv("FRIDGETRACK_DISABLE_YTDLP", raising=False)
        mock_run.return_value = type(
            "Proc", (), {"returncode": 0, "stdout": json.dumps({"description": "hi"}), "stderr": ""}
        )()
        assert services._yt_dlp_instagram_metadata("https://www.instagram.com/reel/ABC123/") is not None
        cmd = mock_run.call_args[0][0]
        for flag in ("--no-config", "--ignore-config", "--simulate", "--no-playlist"):
            assert flag in cmd
        assert cmd[cmd.index("--socket-timeout") + 1] == "10"


@pytest.mark.parametrize(
    "bad_barcode",
    ["abc;drop", "400+123 456", "a" * 65, "åäö"],
)
def test_lookup_rejects_invalid_barcode(client: TestClient, bad_barcode: str):
    with patch("services._resolve_addrinfo", side_effect=_public_addrinfo), patch(
        "services._build_opener"
    ) as mock_opener:
        r = client.get(f"/api/lookup/{urllib.parse.quote(bad_barcode, safe='')}")
    assert r.status_code == 400
    mock_opener.assert_not_called()


def test_lookup_accepts_valid_barcode_chars(client: TestClient):
    with patch("services._resolve_addrinfo", side_effect=_public_addrinfo), patch(
        "services._build_opener"
    ) as mock_opener:
        mock_opener.return_value.open.return_value.__enter__.return_value = type(
            "Resp",
            (),
            {
                "status": 200,
                "headers": {},
                "read": lambda self: json.dumps({"status": 0}).encode("utf-8"),
                "__enter__": lambda self: self,
                "__exit__": lambda self, *a: False,
            },
        )()
        r = client.get("/api/lookup/400-1234567890-ABC")
    assert r.status_code == 200
    assert mock_opener.call_count >= 1


def test_import_jobs_do_not_leak_internal_error_strings(client: TestClient):
    secret = "SUPER_SECRET_INTERNAL_STACK_TRACE_DETAIL"
    with patch(
        "app.import_recipe_from_any_url",
        side_effect=RuntimeError(f"internal failure: {secret}"),
    ):
        r = client.post(
            "/api/recipes/import-async",
            json={"url": "https://public.example/recipe"},
        )
    assert r.status_code == 202
    job = client.get(f"/api/recipes/import-jobs/{r.json()['job_id']}").json()
    assert job["status"] == "failed"
    assert secret not in (job.get("error") or "")


# ---------------------------------------------------------------------------
# Deep auth security audit regressions (H1/H2, M1-M4, L1, scrypt strength)
# ---------------------------------------------------------------------------


def test_config_data_dir_and_db_path_separation(tmp_path, monkeypatch):
    """FRIDGETRACK_DATA_DIR gives two instances separate DB/users/app trees."""
    import config

    monkeypatch.delenv("FRIDGETRACK_DB_PATH", raising=False)
    monkeypatch.delenv("FRIDGETRACK_DATA_DIR", raising=False)
    monkeypatch.delenv("FRIDGETRACK_APP_DIR", raising=False)
    assert config.get_data_dir() == "."
    assert config.get_db_path() == "./fridgetrack.db"

    private_dir = tmp_path / "private"
    hosted_dir = tmp_path / "hosted"
    monkeypatch.setenv("FRIDGETRACK_DATA_DIR", str(private_dir))
    assert config.get_data_dir() == str(private_dir)
    assert config.get_db_path() == str(private_dir / "fridgetrack.db")
    assert config.get_app_dir() == private_dir / "app"

    # Explicit DB path wins over DATA_DIR for the central DB; users/ and app/
    # live beside it so both instances stay isolated.
    monkeypatch.setenv("FRIDGETRACK_DB_PATH", str(hosted_dir / "registry.db"))
    assert config.get_db_path() == str(hosted_dir / "registry.db")
    assert config.get_app_dir() == hosted_dir / "app"


def test_h1_unknown_auth_mode_never_fails_open(tmp_path, monkeypatch):
    import config

    monkeypatch.delenv("FRIDGETRACK_AUTH_MODE", raising=False)
    assert config.get_auth_mode() == "off"
    monkeypatch.setenv("FRIDGETRACK_AUTH_MODE", "   ")
    assert config.get_auth_mode() == "off"
    for valid in ("off", "OFF", " token ", "Accounts"):
        monkeypatch.setenv("FRIDGETRACK_AUTH_MODE", valid)
        assert config.get_auth_mode() == valid.strip().lower()

    for bad in ("accouts", "tocken", "of", "1", "*", "True"):
        monkeypatch.setenv("FRIDGETRACK_AUTH_MODE", bad)
        with pytest.raises(ValueError, match="FRIDGETRACK_AUTH_MODE"):
            config.get_auth_mode()
        with pytest.raises(RuntimeError, match="Invalid auth configuration"):
            with TestClient(app_module.app):
                pass

    # Even via the middleware path, a typo must not silently disable auth.
    monkeypatch.setenv("FRIDGETRACK_DB_PATH", str(tmp_path / "h1.db"))
    monkeypatch.setenv("FRIDGETRACK_AUTH_MODE", "accouts")
    with pytest.raises(ValueError, match="FRIDGETRACK_AUTH_MODE"):
        TestClient(app_module.app, raise_server_exceptions=True).get("/api/items")


def test_h2_accounts_mode_requires_exact_https_origin(tmp_path, monkeypatch):
    import config

    for bad in ("", "*", "https://*", "http://app.example", "https://", "https://app.example/path",
                "https://app.example?x=1", "https://user@app.example", "https://app.example:0",
                "app.example"):
        monkeypatch.setenv("FRIDGETRACK_AUTH_ORIGIN", bad)
        with pytest.raises(ValueError, match="FRIDGETRACK_AUTH_ORIGIN"):
            config.validate_auth_origin()

    for good in ("https://app.example", "https://app.example:8443", "https://nio20-max.github.io/"):
        monkeypatch.setenv("FRIDGETRACK_AUTH_ORIGIN", good)
        assert config.validate_auth_origin() == good.rstrip("/")

    monkeypatch.setenv("FRIDGETRACK_DB_PATH", str(tmp_path / "h2.db"))
    monkeypatch.setenv("FRIDGETRACK_AUTH_MODE", "accounts")
    for bad in (None, "", "*"):
        if bad is None:
            monkeypatch.delenv("FRIDGETRACK_AUTH_ORIGIN", raising=False)
        else:
            monkeypatch.setenv("FRIDGETRACK_AUTH_ORIGIN", bad)
        with pytest.raises(RuntimeError, match="FRIDGETRACK_AUTH_ORIGIN"):
            with TestClient(app_module.app):
                pass

    # Valid exact origin + Bearer allows state-changing requests.
    monkeypatch.setenv("FRIDGETRACK_AUTH_ORIGIN", "https://app.example")
    with TestClient(app_module.app) as c:
        reg = c.post(
            "/api/auth/register",
            json={"username": "originuser", "password": "OriginPass123"},
            headers={"Origin": "https://app.example"},
        )
        assert reg.status_code == 201
        tok = reg.json()["access_token"]
        ok = c.post(
            "/api/items",
            json={"name": "OriginMilch"},
            headers={
                "Origin": "https://app.example",
                "Authorization": f"Bearer {tok}",
            },
        )
        assert ok.status_code == 201
        # Defense-in-depth Origin enforcement stays in AuthMiddleware.
        denied = c.post(
            "/api/items",
            json={"name": "EvilMilch"},
            headers={
                "Origin": "https://evil.example",
                "Authorization": f"Bearer {tok}",
            },
        )
        assert denied.status_code == 403


def test_m1_separate_rate_limit_buckets(auth_client: TestClient, monkeypatch):
    import auth as auth_module

    monkeypatch.setenv("FRIDGETRACK_AUTH_MODE", "accounts")
    monkeypatch.setenv("FRIDGETRACK_AUTH_ORIGIN", "https://app.example")
    monkeypatch.setattr(auth_module, "_RATE_LIMIT_MAX_ATTEMPTS", 3)
    monkeypatch.setattr(auth_module, "_LOGIN_IP_MAX_ATTEMPTS", 10)
    monkeypatch.setattr(auth_module, "_REGISTER_MAX_ATTEMPTS", 3)
    auth_module._rate_attempts.clear()

    # Exhaust login bucket for alice from testclient IP.
    for _ in range(3):
        r = auth_client.post(
            "/api/auth/login",
            json={"username": "alice", "password": "WrongPass123"},
            headers={"X-Forwarded-For": "203.0.113.99"},
        )
        assert r.status_code == 401
    assert auth_client.post(
        "/api/auth/login", json={"username": "alice", "password": "WrongPass123"}
    ).status_code == 429

    # Another username from the SAME IP is unaffected (not a single global bucket).
    assert auth_client.post(
        "/api/auth/login", json={"username": "bob", "password": "WrongPass123"}
    ).status_code == 401

    # Register uses a separate, higher cap and is not blocked by login bucket.
    for i in range(3):
        rr = auth_client.post(
            "/api/auth/register",
            json={"username": f"user{i}", "password": "RegPass1234"},
        )
        assert rr.status_code == 201
    assert auth_client.post(
        "/api/auth/register", json={"username": "user3", "password": "RegPass1234"}
    ).status_code == 429

    # Per-IP login cap still stops a username-spraying attacker.
    auth_module._rate_attempts.clear()
    monkeypatch.setattr(auth_module, "_LOGIN_IP_MAX_ATTEMPTS", 3)
    for name in ("user1", "user2", "user3"):
        assert auth_client.post(
            "/api/auth/login", json={"username": name, "password": "WrongPass123"}
        ).status_code == 401
    assert auth_client.post(
        "/api/auth/login", json={"username": "user4", "password": "WrongPass123"}
    ).status_code == 429


def test_m3_register_init_db_failure_creates_no_orphan_user(auth_client: TestClient, monkeypatch):
    from pathlib import Path

    import auth as auth_module
    import config
    from db import db_session

    monkeypatch.setenv("FRIDGETRACK_AUTH_MODE", "accounts")
    monkeypatch.setenv("FRIDGETRACK_AUTH_ORIGIN", "https://app.example")
    auth_module._ensure_auth_db()
    with patch("auth.init_db", side_effect=RuntimeError("disk full")):
        with pytest.raises(RuntimeError, match="disk full"):
            auth_client.post(
                "/api/auth/register",
                json={"username": "orphan", "password": "OrphanPass123"},
            )
    with db_session(config.get_db_path()) as conn:
        assert conn.execute("SELECT COUNT(*) FROM users").fetchone()[0] == 0
        assert conn.execute("SELECT COUNT(*) FROM sessions").fetchone()[0] == 0
    users_dir = (Path(config.get_db_path()).parent / "users")
    assert not users_dir.exists() or list(users_dir.iterdir()) == []


def test_m4_verify_password_bounds_scrypt_params():
    import auth as auth_module

    good = auth_module.hash_password("StrongPass123")
    assert auth_module.verify_password("StrongPass123", good) is True
    assert auth_module.verify_password("WrongPass123", good) is False

    parts = good.split("$")
    salt_hex, dk_hex = parts[4], parts[5]
    bad_hashes = [
        f"scrypt${2**20}${8}${1}${salt_hex}${dk_hex}",  # excessive n
        f"scrypt${2**15 + 1}${8}${1}${salt_hex}${dk_hex}",  # not power of two
        f"scrypt${2**14}${16}${1}${salt_hex}${dk_hex}",  # r mismatch
        f"scrypt${2**14}${8}${2}${salt_hex}${dk_hex}",  # p mismatch
        f"scrypt${2**14}${8}${1}${salt_hex}${'a' * 32}",  # short dk hex
        f"scrypt${2**14}${8}${1}${'a' * 16}${dk_hex}",  # short salt hex
        f"scrypt${2**14}${8}${1}${salt_hex}${'z' * 64}",  # non-hex
        "argon2$16384$8$1$" + salt_hex + "$" + dk_hex,  # wrong algo
    ]
    for bad in bad_hashes:
        assert auth_module.verify_password("StrongPass123", bad) is False, bad


def test_m2_logout_all_sessions_expiry_purge_and_default_ttl(auth_client: TestClient, monkeypatch):
    import auth as auth_module
    import config
    from db import db_session

    assert config.get_session_ttl_seconds() == 86400
    monkeypatch.setenv("FRIDGETRACK_AUTH_MODE", "accounts")
    monkeypatch.setenv("FRIDGETRACK_AUTH_ORIGIN", "https://app.example")
    auth_module._rate_attempts.clear()

    r1 = auth_client.post(
        "/api/auth/register", json={"username": "multi", "password": "MultiPass123"}
    )
    assert r1.status_code == 201
    t_reg = r1.json()["access_token"]
    l1 = auth_client.post(
        "/api/auth/login", json={"username": "multi", "password": "MultiPass123"}
    )
    l2 = auth_client.post(
        "/api/auth/login", json={"username": "multi", "password": "MultiPass123"}
    )
    assert l1.status_code == 200 and l2.status_code == 200
    tokens = [t_reg, l1.json()["access_token"], l2.json()["access_token"]]
    for t in tokens:
        assert auth_client.get("/api/auth/me", headers={"Authorization": f"Bearer {t}"}).status_code == 200

    # No Bearer -> 401
    assert auth_client.delete("/api/auth/sessions").status_code == 401
    # Bearer -> all sessions for this user revoked
    assert auth_client.delete(
        "/api/auth/sessions", headers={"Authorization": f"Bearer {tokens[0]}"}
    ).status_code == 200
    for t in tokens:
        assert auth_client.get("/api/auth/me", headers={"Authorization": f"Bearer {t}"}).status_code == 401

    # Expired sessions are purged opportunistically on login/register.
    with db_session(config.get_db_path()) as conn:
        conn.execute(
            "INSERT INTO sessions (token_hash, user_id, expires_at, created_at) VALUES (?, ?, ?, ?)",
            (auth_module._hash_token("expired-token"), r1.json()["user_id"], 1.0, "2020-01-01"),
        )
    auth_client.post(
        "/api/auth/login", json={"username": "multi", "password": "MultiPass123"}
    )
    with db_session(config.get_db_path()) as conn:
        row = conn.execute(
            "SELECT token_hash FROM sessions WHERE token_hash = ?",
            (auth_module._hash_token("expired-token"),),
        ).fetchone()
        assert row is None

    # Other users' sessions are NOT revoked by DELETE /api/auth/sessions.
    other = auth_client.post(
        "/api/auth/register", json={"username": "other", "password": "OtherPass123"}
    ).json()
    assert auth_client.delete(
        "/api/auth/sessions", headers={"Authorization": f"Bearer {other['access_token']}"}
    ).status_code == 200
    assert auth_client.get("/api/auth/me", headers={"Authorization": f"Bearer {other['access_token']}"}).status_code == 401


def test_l1_user_db_path_validation_and_scrypt_strength(tmp_path):
    import auth as auth_module
    from db import user_db_path

    assert auth_module.SCRYPT_N == 2**16
    assert auth_module.hash_password("StrongPass123").startswith("scrypt$65536$8$1$")

    valid_id = "AbCdEf0123456789_-xyz"
    assert user_db_path(tmp_path, valid_id) == str(
        (tmp_path.resolve() / "users" / valid_id / "fridgetrack.db")
    )
    for bad in ("../escape", "a/b", "..", "short", "A" * 65, "abc.def", "a" * 15, "", 123):
        with pytest.raises(ValueError):
            user_db_path(tmp_path, bad)


def test_auth_delete_me_removes_account_data_sessions_and_isolates_others(
    auth_client: TestClient, monkeypatch
):
    """Privacy/store policy: DELETE /api/auth/me fully erases one user's data."""
    from pathlib import Path

    import auth as auth_module
    import config
    from db import _active_db_path, db_session, resolve_db_path, user_db_path

    monkeypatch.setenv("FRIDGETRACK_AUTH_MODE", "accounts")
    monkeypatch.setenv("FRIDGETRACK_AUTH_ORIGIN", "https://app.example")
    auth_module._rate_attempts.clear()

    r1 = auth_client.post(
        "/api/auth/register", json={"username": "deletealice", "password": "AlicePass123"}
    )
    r2 = auth_client.post(
        "/api/auth/register", json={"username": "keepbob", "password": "BobPass456"}
    )
    assert r1.status_code == 201 and r2.status_code == 201
    alice_id, alice_token = r1.json()["user_id"], r1.json()["access_token"]
    bob_id, bob_token = r2.json()["user_id"], r2.json()["access_token"]
    alice_login = auth_client.post(
        "/api/auth/login", json={"username": "deletealice", "password": "AlicePass123"}
    )
    assert alice_login.status_code == 200
    alice_tokens = [alice_token, alice_login.json()["access_token"]]
    alice_headers = [{"Authorization": f"Bearer {t}"} for t in alice_tokens]
    bob_headers = {"Authorization": f"Bearer {bob_token}"}

    assert auth_client.post("/api/items", json={"name": "AliceSecret"}, headers=alice_headers[0]).status_code == 201
    assert auth_client.post("/api/items", json={"name": "BobBrot"}, headers=bob_headers).status_code == 201
    alice_db = Path(user_db_path(Path(config.get_db_path()).parent, alice_id))
    bob_db = Path(user_db_path(Path(config.get_db_path()).parent, bob_id))
    assert alice_db.is_file() and bob_db.is_file()
    # Simulate WAL/SHM sidecar files that SQLite leaves behind.
    for suffix in ("-wal", "-shm"):
        Path(str(alice_db) + suffix).write_bytes(b"sidecar")
    with db_session(str(alice_db)) as conn:
        assert [r["name"] for r in conn.execute("SELECT name FROM items").fetchall()] == ["AliceSecret"]

    # During deletion the ContextVar must no longer point at the deleted user's DB.
    seen_paths: list[str | None] = []
    real_delete = auth_module._delete_user_data

    def spy_delete(data_dir, user_id):
        seen_paths.append(resolve_db_path())
        return real_delete(data_dir, user_id)

    monkeypatch.setattr(auth_module, "_delete_user_data", spy_delete)
    resp = auth_client.delete("/api/auth/me", headers=alice_headers[0])
    assert resp.status_code == 200
    assert resp.json()["deleted"] is True
    assert resp.json()["user_id"] == alice_id
    assert seen_paths == [config.get_db_path()]
    assert _active_db_path.get() is None  # middleware reset the ContextVar

    # Alice's DB file, sidecars, and directory are gone; Bob's are untouched.
    assert not alice_db.exists()
    for suffix in ("-wal", "-shm"):
        assert not Path(str(alice_db) + suffix).exists()
    assert not alice_db.parent.exists()
    assert bob_db.is_file()

    # All of Alice's sessions (registration + login) are gone; Bob's still works.
    with db_session(config.get_db_path()) as conn:
        assert conn.execute("SELECT COUNT(*) FROM users WHERE id = ?", (alice_id,)).fetchone()[0] == 0
        assert conn.execute("SELECT COUNT(*) FROM sessions WHERE user_id = ?", (alice_id,)).fetchone()[0] == 0
        assert conn.execute("SELECT COUNT(*) FROM users WHERE id = ?", (bob_id,)).fetchone()[0] == 1
        assert conn.execute("SELECT COUNT(*) FROM sessions WHERE user_id = ?", (bob_id,)).fetchone()[0] >= 1
    for headers in alice_headers:
        assert auth_client.get("/api/items", headers=headers).status_code == 401
        assert auth_client.get("/api/auth/me", headers=headers).status_code == 401
    assert auth_client.get("/api/items", headers=bob_headers).json()[0]["name"] == "BobBrot"

    # Re-registering the same username is possible after deletion.
    again = auth_client.post(
        "/api/auth/register", json={"username": "deletealice", "password": "NewAlicePass123"}
    )
    assert again.status_code == 201
    assert again.json()["user_id"] != alice_id


def test_auth_delete_me_handles_missing_user_db(auth_client: TestClient, monkeypatch):
    """Deletion succeeds even when the per-user DB file is already absent."""
    from pathlib import Path

    import auth as auth_module
    import config
    from db import user_db_path

    monkeypatch.setenv("FRIDGETRACK_AUTH_MODE", "accounts")
    monkeypatch.setenv("FRIDGETRACK_AUTH_ORIGIN", "https://app.example")
    auth_module._rate_attempts.clear()

    reg = auth_client.post(
        "/api/auth/register", json={"username": "nodbuser", "password": "NoDbPass123"}
    )
    assert reg.status_code == 201
    user_id, token = reg.json()["user_id"], reg.json()["access_token"]
    headers = {"Authorization": f"Bearer {token}"}
    db_file = Path(user_db_path(Path(config.get_db_path()).parent, user_id))
    assert db_file.unlink() is None
    db_file.parent.rmdir()

    resp = auth_client.delete("/api/auth/me", headers=headers)
    assert resp.status_code == 200
    assert resp.json()["data_removed"] is False
    assert auth_client.get("/api/items", headers=headers).status_code == 401


def test_auth_delete_me_not_exposed_outside_accounts_mode(auth_client: TestClient, monkeypatch):
    monkeypatch.setenv("FRIDGETRACK_AUTH_MODE", "token")
    monkeypatch.setenv("FRIDGETRACK_API_TOKEN", "tok")
    assert auth_client.delete("/api/auth/me", headers={"Authorization": "Bearer tok"}).status_code == 404
    assert auth_client.delete("/api/auth/me").status_code == 401


def test_auth_accounts_public_app_update_endpoints_leak_no_user_data(
    auth_client: TestClient, tmp_path, monkeypatch
):
    """/api/app/latest and /api/app/latest.apk stay public in accounts mode."""
    import auth as auth_module

    monkeypatch.setenv("FRIDGETRACK_AUTH_MODE", "accounts")
    monkeypatch.setenv("FRIDGETRACK_AUTH_ORIGIN", "https://app.example")
    app_dir = tmp_path / "app"
    app_dir.mkdir()
    (app_dir / "FridgeTrack.apk").write_bytes(b"APK-BYTES-NOT-USER-DATA")
    (app_dir / "latest.json").write_text(
        json.dumps({"version_name": "9.9.9", "apk_url": "/api/app/latest.apk"}),
        encoding="utf-8",
    )
    monkeypatch.setenv("FRIDGETRACK_APP_DIR", str(app_dir))
    monkeypatch.setattr(app_module, "_fetch_github_latest_release", lambda: None)
    auth_module._rate_attempts.clear()

    reg = auth_client.post(
        "/api/auth/register", json={"username": "appuser", "password": "AppUserPass123"}
    )
    assert reg.status_code == 201
    headers = {"Authorization": f"Bearer {reg.json()['access_token']}"}
    assert auth_client.post("/api/items", json={"name": "PrivateSecretMilk"}, headers=headers).status_code == 201

    assert auth_client.get("/api/items").status_code == 401
    latest = auth_client.get("/api/app/latest")
    assert latest.status_code == 200
    assert latest.json()["apk_url"] == "/api/app/latest.apk"
    assert "PrivateSecretMilk" not in latest.text
    apk = auth_client.get("/api/app/latest.apk")
    assert apk.status_code == 200
    assert apk.content == b"APK-BYTES-NOT-USER-DATA"


# ---------------------------------------------------------------------------
# Network security regression tests (H1/H2, hostname normalization, bounded reads)
# ---------------------------------------------------------------------------


def test_dns_rebinding_pins_validated_ip_and_preserves_host_and_sni():
    import http.client
    import services

    with patch("services._resolve_addrinfo", side_effect=_public_addrinfo) as dns:
        assert services._validate_safe_host("rebind.example") == "93.184.216.34"
    assert dns.call_args[0][0] == "rebind.example"

    class FakeSocket:
        def setsockopt(self, *args):
            pass

    class FakeTLSContext:
        def __init__(self):
            self.server_hostname = None

        def wrap_socket(self, sock, server_hostname=None):
            self.server_hostname = server_hostname
            return sock

    # HTTP connects to the pinned IP but preserves the original Host header
    created = []

    def fake_create_connection(address, *args, **kwargs):
        created.append(address)
        return FakeSocket()

    conn = services._PinnedHTTPConnection("rebind.example", pinned_ip="93.184.216.34", timeout=5)
    conn._create_connection = fake_create_connection
    conn.connect()
    assert created == [("93.184.216.34", 80)]
    assert conn.host == "rebind.example"

    # HTTPS connects to the pinned IP while SNI/cert verification use the hostname
    created.clear()
    tls_ctx = FakeTLSContext()
    conn2 = services._PinnedHTTPSConnection(
        "rebind.example", pinned_ip="93.184.216.34", context=tls_ctx, timeout=5
    )
    conn2._create_connection = fake_create_connection
    conn2.connect()
    assert created == [("93.184.216.34", 443)]
    assert conn2.host == "rebind.example"
    assert tls_ctx.server_hostname == "rebind.example"


def test_redirect_revalidates_and_repins_relative_location():
    import services

    pin = services._PinState("93.184.216.34")
    handler = services._SafeRedirectHandler(pin)
    req = urllib.request.Request("https://a.example/start")
    req.redirect_dict = {}
    with patch(
        "services._resolve_addrinfo",
        return_value=[(2, 1, 6, "", ("93.184.216.35", 443))],
    ) as dns:
        new_req = handler.redirect_request(req, None, 302, "Found", {}, "/next")
    assert new_req.full_url == "https://a.example/next"
    assert pin.ip == "93.184.216.35"
    assert dns.call_args[0][0] == "a.example"


def test_redirect_blocks_http_downgrade_credentials_ports_and_private_targets():
    import services

    handler = services._SafeRedirectHandler(services._PinState("93.184.216.34"))
    req = urllib.request.Request("https://public.example/recipe")
    req.redirect_dict = {}
    with patch("services._resolve_addrinfo", side_effect=_public_addrinfo):
        for bad in (
            "http://public.example/recipe",
            "http://169.254.169.254/latest/meta-data/",
            "https://user:pass@public.example/recipe",
            "https://public.example:8443/recipe",
            "ftp://public.example/recipe",
        ):
            with pytest.raises(urllib.error.URLError):
                handler.redirect_request(req, None, 302, "Found", {}, bad)


def test_safe_urlopen_requires_https_with_localhost_dev_exception(monkeypatch):
    import services

    monkeypatch.delenv("FRIDGETRACK_ALLOW_INSECURE_IMPORT", raising=False)
    with pytest.raises(ValueError, match="only https"):
        services._safe_urlopen("http://public.example/recipe")
    monkeypatch.setenv("FRIDGETRACK_ALLOW_INSECURE_IMPORT", "1")
    with pytest.raises(ValueError, match="only https"):
        services._safe_urlopen("http://public.example/recipe")
    with (
        patch(
            "services._resolve_addrinfo",
            return_value=[(2, 1, 6, "", ("127.0.0.1", 80))],
        ),
        patch("services._build_opener") as mock_opener,
    ):
        services._safe_urlopen("http://localhost:8790/recipe")
    assert mock_opener.call_count == 1


@pytest.mark.parametrize(
    "bad_url",
    [
        "https://localhost./",
        "https://metadata.google.internal./computeMetadata/v1/",
        "https://foo.local./",
        "https://0177.0.0.1/",
        "https://2130706433/",
        "https://0x7f000001/",
        "https://127.1/",
        "https://0/",
    ],
)
def test_import_rejects_trailing_dot_bypass_and_numeric_alternate_ipv4(client, bad_url):
    with patch("services._resolve_addrinfo", side_effect=_public_addrinfo) as dns, patch(
        "services._build_opener"
    ) as mock_opener:
        r1 = client.post("/api/recipes/import", json={"url": bad_url})
        r2 = client.post("/api/recipes/import-async", json={"url": bad_url})
    assert r1.status_code == 422, (bad_url, r1.status_code, r1.json())
    assert r2.status_code == 422, (bad_url, r2.status_code, r2.json())
    mock_opener.assert_not_called()
    assert dns.call_count == 0


def test_hostname_trailing_dot_normalized_before_dns():
    import services

    with patch("services._resolve_addrinfo", side_effect=_public_addrinfo) as dns:
        assert services._validate_safe_host("public.example.") == "93.184.216.34"
    assert dns.call_args[0][0] == "public.example"


def test_import_rejects_dns_with_any_private_answer():
    import services

    mixed = [
        (2, 1, 6, "", ("93.184.216.34", 443)),
        (2, 1, 6, "", ("169.254.169.254", 443)),
    ]
    with patch("services._resolve_addrinfo", return_value=mixed):
        with pytest.raises(ValueError, match="non-global"):
            services._validate_safe_host("mixed.example")


def test_instagram_url_is_anchored_and_embed_bounds_read_and_decompression():
    import services

    assert services._is_instagram_url("https://www.instagram.com/reel/ABC123/")
    assert services._is_instagram_url("https://instagram.com/p/ABC_123/?igsh=xyz")
    assert not services._is_instagram_url(
        "https://evil.example/?x=https://instagram.com/reel/ABC123/"
    )
    assert not services._is_instagram_url("https://instagram.com.evil.example/reel/ABC123/")

    class BigResp:
        headers = {"Content-Length": str(2 * 1024 * 1024 + 1)}

        def read(self, size=-1):
            return b"x" * (size if size > 0 else 0)

        def __enter__(self):
            return self

        def __exit__(self, *args):
            return False

    with patch("services._safe_urlopen", return_value=BigResp()):
        with pytest.raises(ValueError, match="response too large"):
            services._embed_instagram_metadata("https://www.instagram.com/reel/ABC123/")

    bomb = gzip.compress(b"A" * (1024 * 1024))

    class BombResp:
        headers = {
            "Content-Encoding": "gzip",
            "get": lambda self, k, default=None: "gzip" if k == "Content-Encoding" else default,
            "get_content_charset": lambda self: "utf-8",
        }

        def read(self, size=-1):
            return bomb[:size] if size and size > 0 else bomb

        def __enter__(self):
            return self

        def __exit__(self, *args):
            return False

    with patch("services._safe_urlopen", return_value=BombResp()):
        with pytest.raises(ValueError, match="decompression ratio too large"):
            services._embed_instagram_metadata("https://www.instagram.com/reel/ABC123/")


def test_openfoodfacts_bounds_outbound_read():
    import services

    class BigResp:
        status = 200
        headers = {}

        def read(self, size=-1):
            return b"x" * (size if size > 0 else 0)

        def __enter__(self):
            return self

        def __exit__(self, *args):
            return False

    with patch("services._safe_urlopen", return_value=BigResp()) as mock_open:
        payload, transient = services._request_openfoodfacts(
            "https://world.openfoodfacts.org/api/v2/product/123.json"
        )
    assert payload is None and transient is True
    assert mock_open.call_count == 1


@pytest.mark.parametrize(
    "bad_url",
    [
        "https://user:pass@github.com/Nio20-max/FridgeTrack/releases/download/v1/FridgeTrack.apk",
        "https://user@objects.githubusercontent.com/FridgeTrack.apk",
        "https://github.com:8443/Nio20-max/FridgeTrack/releases/download/v1/FridgeTrack.apk",
        "https://objects.githubusercontent.com:8443/FridgeTrack.apk",
        "https://evil.githubusercontent.com/FridgeTrack.apk",
        "http://objects.githubusercontent.com/FridgeTrack.apk",
    ],
)
def test_is_allowed_apk_url_rejects_credentials_ports_and_wrong_hosts(bad_url):
    assert app_module._is_allowed_apk_url(bad_url) is False


@pytest.mark.parametrize(
    "good_url",
    [
        "https://github.com/Nio20-max/FridgeTrack/releases/download/v1/FridgeTrack.apk",
        "https://objects.githubusercontent.com/github-release-download?foo=bar",
    ],
)
def test_is_allowed_apk_url_accepts_expected_hosts(good_url):
    assert app_module._is_allowed_apk_url(good_url) is True


def test_h4_non_loopback_host_off_mode_never_reflects_origin(auth_client: TestClient, monkeypatch):
    """Public vhost in off/token mode must not grant wildcard/reflected CORS (H4)."""
    monkeypatch.delenv("FRIDGETRACK_AUTH_ORIGIN", raising=False)
    r = auth_client.get(
        "/api/health",
        headers={"Host": "fridge.example.org", "Origin": "https://evil.example"},
    )
    assert r.status_code == 200
    assert "access-control-allow-origin" not in r.headers
    assert r.headers.get("vary") == "Origin"

    preflight = auth_client.options(
        "/api/items",
        headers={
            "Host": "fridge.example.org",
            "Origin": "https://evil.example",
            "Access-Control-Request-Method": "GET",
        },
    )
    assert preflight.status_code == 204
    assert "access-control-allow-origin" not in preflight.headers

    # Loopback Host only grants CORS to loopback Origins, never external ones.
    local = auth_client.get(
        "/api/health",
        headers={"Host": "localhost:8790", "Origin": "https://evil.example"},
    )
    assert "access-control-allow-origin" not in local.headers
    local_ok = auth_client.get(
        "/api/health",
        headers={"Host": "localhost:8790", "Origin": "http://localhost:3000"},
    )
    assert local_ok.headers.get("access-control-allow-origin") == "http://localhost:3000"


def test_auth_accounts_public_auth_endpoints_enforce_origin(auth_client: TestClient, monkeypatch):
    """Regression: /api/auth/register and /api/auth/login must fail closed on
    mismatched Origin in accounts mode (they are public prefixes but still
    state-changing credential endpoints). Non-browser clients without Origin
    must keep working."""
    monkeypatch.setenv("FRIDGETRACK_AUTH_MODE", "accounts")
    monkeypatch.setenv("FRIDGETRACK_AUTH_ORIGIN", "https://fridge.example.org")

    # Mismatched Origin -> 403 (fail closed) for register and login
    bad_reg = auth_client.post(
        "/api/auth/register",
        json={"username": "evilreg", "password": "EvilPass123"},
        headers={"Origin": "https://evil.example"},
    )
    assert bad_reg.status_code == 403
    assert bad_reg.json() == {"detail": "Origin not allowed"}

    bad_login = auth_client.post(
        "/api/auth/login",
        json={"username": "nobody", "password": "WrongPass123"},
        headers={"Origin": "https://evil.example"},
    )
    assert bad_login.status_code == 403
    assert bad_login.json() == {"detail": "Origin not allowed"}

    # Matching Origin -> works normally
    good_reg = auth_client.post(
        "/api/auth/register",
        json={"username": "alice", "password": "AlicePass123"},
        headers={"Origin": "https://fridge.example.org"},
    )
    assert good_reg.status_code == 201
    assert good_reg.json()["username"] == "alice"
    assert good_reg.json()["access_token"]

    good_login = auth_client.post(
        "/api/auth/login",
        json={"username": "alice", "password": "AlicePass123"},
        headers={"Origin": "https://fridge.example.org"},
    )
    assert good_login.status_code == 200
    assert good_login.json()["access_token"]

    # No Origin header (non-browser clients like Android app / curl) -> works normally
    no_origin_reg = auth_client.post(
        "/api/auth/register",
        json={"username": "bob", "password": "BobPass456"},
    )
    assert no_origin_reg.status_code == 201
    assert no_origin_reg.json()["username"] == "bob"

    no_origin_login = auth_client.post(
        "/api/auth/login",
        json={"username": "bob", "password": "BobPass456"},
    )
    assert no_origin_login.status_code == 200
    assert no_origin_login.json()["access_token"]


def test_auth_public_auth_origin_check_only_in_accounts_mode(auth_client: TestClient, monkeypatch):
    """The stricter public-auth Origin check must not break off/token mode or
    accounts mode without an origin configured (startup would reject missing
    origin in accounts mode, but middleware should be defensive/no-op there)."""
    # off mode: no origin enforcement at all
    monkeypatch.setenv("FRIDGETRACK_AUTH_MODE", "off")
    monkeypatch.delenv("FRIDGETRACK_AUTH_ORIGIN", raising=False)
    # register/login are 404 in off mode, but importantly NOT 403 due to origin
    r = auth_client.post(
        "/api/auth/login",
        json={"username": "nobody", "password": "WrongPass123"},
        headers={"Origin": "https://evil.example"},
    )
    assert r.status_code == 404

    # token mode: origin enforcement is not applied (token mode keeps existing behavior)
    monkeypatch.setenv("FRIDGETRACK_AUTH_MODE", "token")
    monkeypatch.setenv("FRIDGETRACK_API_TOKEN", "super-secret-token")
    monkeypatch.setenv("FRIDGETRACK_AUTH_ORIGIN", "https://fridge.example.org")
    # /api/auth/login is 404 in token mode (accounts-only endpoint), not 403
    r2 = auth_client.post(
        "/api/auth/login",
        json={"username": "nobody", "password": "WrongPass123"},
        headers={"Origin": "https://evil.example"},
    )
    assert r2.status_code == 404
    # token-mode data endpoints still enforce origin as before (existing behavior)
    denied = auth_client.post(
        "/api/items",
        json={"name": "X"},
        headers={"Authorization": "Bearer super-secret-token", "Origin": "https://evil.example"},
    )
    assert denied.status_code == 403


def test_m1_safe_urlopen_rejects_non_default_https_port(monkeypatch):
    """Initial URL must reject non-default ports like _SafeRedirectHandler does (M1)."""
    import services

    monkeypatch.delenv("FRIDGETRACK_ALLOW_INSECURE_IMPORT", raising=False)
    with (
        patch("services._resolve_addrinfo", side_effect=_public_addrinfo) as dns,
        patch("services._build_opener") as mock_opener,
    ):
        with pytest.raises(ValueError, match="non-default port"):
            services._safe_urlopen("https://public.example:8443/x")
    dns.assert_not_called()
    mock_opener.assert_not_called()


# ---------------------------------------------------------------------------
# Wave 1 (bug/security fixes) & Wave 2 (export, receipt update)
# ---------------------------------------------------------------------------


def test_w1_recipe_ingredient_validation_and_url_schemes(client: TestClient):
    import models

    with pytest.raises(ValueError):
        models.RecipeIngredientInput(name="   ", quantity=1)
    for bad in (0, -1, float("inf"), float("nan")):
        with pytest.raises(ValueError):
            models.RecipeIngredientInput(name="Salz", quantity=bad)
    assert models.RecipeIngredientInput(name=" Salz ").name == "Salz"

    for field in ("image_url", "source_url"):
        assert client.post("/api/recipes", json={"name": "X", field: "javascript:alert(1)"}).status_code == 422
        assert client.post("/api/recipes", json={"name": "X", field: "data:text/html,hi"}).status_code == 422
        assert client.post("/api/recipes", json={"name": "X", field: "ftp://example.com/a"}).status_code == 422
        assert client.post("/api/recipes", json={"name": "X", field: "https://example.com/a"}).status_code == 201

    rid = client.post("/api/recipes", json={"name": "UrlTest"}).json()["id"]
    assert client.put(f"/api/recipes/{rid}", json={"image_url": "javascript:alert(1)"}).status_code == 422
    assert client.put(f"/api/recipes/{rid}", json={"source_url": "data:text/html,x"}).status_code == 422
    assert client.put(f"/api/recipes/{rid}", json={"image_url": "http://example.com/x"}).status_code == 200


def test_w1_update_rejects_explicit_null_on_not_null_fields(client: TestClient):
    item = client.post("/api/items", json={"name": "Milch", "quantity": 2}).json()
    for field in ("name", "quantity", "unit", "location", "price_cents", "is_favorite", "min_quantity"):
        resp = client.put(f"/api/items/{item['id']}", json={field: None})
        assert resp.status_code == 422, f"ItemUpdate {field}=None should be 422, got {resp.status_code}"
    assert client.put(f"/api/items/{item['id']}", json={"expiry_date": None}).status_code == 200

    rec = client.post("/api/recipes", json={"name": "Suppe", "servings": 2}).json()
    for field in ("name", "servings", "prep_minutes", "cook_minutes", "steps", "tags", "ingredients"):
        resp = client.put(f"/api/recipes/{rec['id']}", json={field: None})
        assert resp.status_code == 422, f"RecipeUpdate {field}=None should be 422, got {resp.status_code}"
    assert client.put(f"/api/recipes/{rec['id']}", json={"description": None}).status_code == 200

    plan = client.post(
        "/api/meal-plan",
        json={"plan_date": date.today().isoformat(), "meal_type": "dinner", "servings": 2},
    ).json()
    for field in ("plan_date", "meal_type", "recipe_id", "servings"):
        resp = client.put(f"/api/meal-plan/{plan['id']}", json={field: None})
        assert resp.status_code == 422, f"MealPlanUpdate {field}=None should be 422, got {resp.status_code}"
    assert client.put(f"/api/meal-plan/{plan['id']}", json={"notes": None}).status_code == 200


def test_w1_insecure_import_allows_loopback_host(client: TestClient, monkeypatch):
    import models

    monkeypatch.setenv("FRIDGETRACK_ALLOW_INSECURE_IMPORT", "1")
    for url in ("http://localhost:8790/r", "http://127.0.0.1:8790/r", "http://[::1]:8790/r"):
        assert models._validate_import_url(url) == url
    with pytest.raises(ValueError):
        models._validate_import_url("http://169.254.169.254/latest/meta-data/")
    with pytest.raises(ValueError):
        models._validate_import_url("http://evil.example/r")

    monkeypatch.delenv("FRIDGETRACK_ALLOW_INSECURE_IMPORT", raising=False)
    with pytest.raises(ValueError):
        models._validate_import_url("http://localhost:8790/r")


def test_w1_german_cents_and_receipt_parser_fixes():
    import services

    assert services._parse_german_cents("1.99") == 199
    assert services._parse_german_cents("1,99") == 199
    assert services._parse_german_cents("1.234,56") == 123456

    raw = """
    REWE Markt
    ZWISCHENSUMME            8,92
    PROTEIN BAR              1,99
    NETTO BIO MILCH          1,49
    SUMME EUR               11,40
    """
    parsed = services.parse_german_receipt(raw)
    assert parsed["total_cents"] == 1140
    assert {it["name"] for it in parsed["items"]} == {"PROTEIN BAR", "NETTO BIO MILCH"}
    assert {it["name"]: it["price_cents"] for it in parsed["items"]} == {
        "PROTEIN BAR": 199,
        "NETTO BIO MILCH": 149,
    }

    # Product line containing TOTAL must not overwrite the real total.
    raw2 = "TOTAL PROTEIN BAR 2,49\nSUMME EUR 2,49\n"
    assert services.parse_german_receipt(raw2)["total_cents"] == 249
    assert services.parse_german_receipt(raw2)["items"][0]["name"] == "TOTAL PROTEIN BAR"


def test_w1_parse_german_ingredient_mixed_and_glued_units():
    import services

    assert services.parse_german_ingredient("1 1/2 TL Salz") == {
        "name": "Salz", "quantity": 1.5, "unit": "TL"
    }
    assert services.parse_german_ingredient("250g Mehl") == {
        "name": "Mehl", "quantity": 250.0, "unit": "g"
    }
    assert services.parse_german_ingredient("250 g Mehl") == {
        "name": "Mehl", "quantity": 250.0, "unit": "g"
    }


def test_w1_recipe_stock_matching_word_boundaries(client: TestClient):
    import services

    assert not services.ingredient_matches_stock("Ei", "Reis")
    assert not services.ingredient_matches_stock("Ei", "Fleisch")
    assert services.ingredient_matches_stock("Ei", "Ei")
    assert services.ingredient_matches_stock("Eier", "Bio-Eier")
    assert not services.ingredient_matches_stock("Eier", "Reis")

    rec = client.post(
        "/api/recipes",
        json={"name": "Reisgericht", "ingredients": [{"name": "Ei", "quantity": 1, "unit": "Stk"}]},
    ).json()
    client.post("/api/items", json={"name": "Reis", "quantity": 5})
    client.post("/api/items", json={"name": "Fleisch", "quantity": 2})
    assert client.get("/api/recipes").json()[0]["match_percent"] == 0
    assert client.get(f"/api/recipes/{rec['id']}").json()["match_percent"] == 0
    assert client.post(f"/api/recipes/{rec['id']}/add-missing").json()["added_count"] == 1


def test_w1_busy_timeout_matches_connect_timeout():
    import db

    with db.get_connection(":memory:") as conn:
        assert conn.execute("PRAGMA busy_timeout").fetchone()[0] == 15000


def test_w1_token_mode_rate_limits_failed_bearer_checks(auth_client: TestClient, monkeypatch):
    import auth as auth_module

    monkeypatch.setenv("FRIDGETRACK_AUTH_MODE", "token")
    monkeypatch.setenv("FRIDGETRACK_API_TOKEN", "good-token")
    monkeypatch.setattr(auth_module, "_TOKEN_IP_MAX_ATTEMPTS", 3)
    auth_module._rate_attempts.clear()

    for _ in range(3):
        assert auth_client.get(
            "/api/items", headers={"Authorization": "Bearer wrong"}
        ).status_code == 401
    assert auth_client.get(
        "/api/items", headers={"Authorization": "Bearer wrong"}
    ).status_code == 429
    assert auth_client.get(
        "/api/items", headers={"Authorization": "Bearer good-token"}
    ).status_code == 200


def test_w1_scrypt_semaphore_bounds_concurrency(monkeypatch):
    import auth as auth_module

    assert auth_module._SCRYPT_SEMAPHORE._value == 4


def test_w1_password_change_updates_hash_and_revokes_other_sessions(auth_client: TestClient, monkeypatch):
    monkeypatch.setenv("FRIDGETRACK_AUTH_MODE", "accounts")
    monkeypatch.setenv("FRIDGETRACK_AUTH_ORIGIN", "https://app.example")
    reg = auth_client.post(
        "/api/auth/register", json={"username": "pwuser", "password": "OldPass123"}
    )
    assert reg.status_code == 201
    tok1 = reg.json()["access_token"]
    h1 = {"Authorization": f"Bearer {tok1}"}
    tok2 = auth_client.post(
        "/api/auth/login", json={"username": "pwuser", "password": "OldPass123"}
    ).json()["access_token"]
    h2 = {"Authorization": f"Bearer {tok2}"}

    # Not exposed outside accounts mode
    monkeypatch.setenv("FRIDGETRACK_AUTH_MODE", "off")
    assert auth_client.put(
        "/api/auth/password",
        json={"current_password": "OldPass123", "new_password": "NewPass123"},
    ).status_code == 404
    monkeypatch.setenv("FRIDGETRACK_AUTH_MODE", "accounts")

    assert auth_client.put(
        "/api/auth/password",
        json={"current_password": "WrongPass123", "new_password": "NewPass123"},
        headers=h1,
    ).status_code == 400
    assert auth_client.put(
        "/api/auth/password",
        json={"current_password": "OldPass123", "new_password": "short"},
        headers=h1,
    ).status_code == 400

    ok = auth_client.put(
        "/api/auth/password",
        json={"current_password": "OldPass123", "new_password": "NewPass123"},
        headers=h1,
    )
    assert ok.status_code == 200
    # Current session stays valid; other sessions revoked
    assert auth_client.get("/api/auth/me", headers=h1).status_code == 200
    assert auth_client.get("/api/auth/me", headers=h2).status_code == 401
    # Old password fails, new password works
    assert auth_client.post(
        "/api/auth/login", json={"username": "pwuser", "password": "OldPass123"}
    ).status_code == 401
    assert auth_client.post(
        "/api/auth/login", json={"username": "pwuser", "password": "NewPass123"}
    ).status_code == 200


def test_w1_cors_loopback_host_never_reflects_external_origin(auth_client: TestClient, monkeypatch):
    monkeypatch.delenv("FRIDGETRACK_AUTH_ORIGIN", raising=False)
    for host in ("testserver", "localhost:8790", "127.0.0.1:8790", "[::1]:8790"):
        r = auth_client.get(
            "/api/health", headers={"Host": host, "Origin": "https://evil.example"}
        )
        assert "access-control-allow-origin" not in r.headers, host
        pre = auth_client.options(
            "/api/items",
            headers={
                "Host": host,
                "Origin": "https://evil.example",
                "Access-Control-Request-Method": "GET",
            },
        )
        assert "access-control-allow-origin" not in pre.headers, host

        ok = auth_client.get(
            "/api/health", headers={"Host": host, "Origin": "http://127.0.0.1:3000"}
        )
        if host != "testserver":
            assert ok.headers.get("access-control-allow-origin") == "http://127.0.0.1:3000"


def test_w1_cook_recipe_deducts_scaled_quantity_across_fefo_batches(client: TestClient):
    today = date.today()
    client.post(
        "/api/items",
        json={"name": "Joghurt", "quantity": 2, "unit": "Stk", "expiry_date": today.isoformat()},
    )
    client.post(
        "/api/items",
        json={
            "name": "Joghurt",
            "quantity": 5,
            "unit": "Stk",
            "expiry_date": (today + timedelta(days=5)).isoformat(),
        },
    )
    rec = client.post(
        "/api/recipes",
        json={
            "name": "Joghurt-Bowl",
            "servings": 2,
            "ingredients": [{"name": "Joghurt", "quantity": 4, "unit": "Stk"}],
        },
    ).json()
    res = client.post(f"/api/recipes/{rec['id']}/cook")
    assert res.status_code == 200
    assert res.json()["decremented_items"] == ["Joghurt", "Joghurt"]
    remaining = client.get("/api/items?search=Joghurt").json()
    assert len(remaining) == 1
    assert remaining[0]["quantity"] == 3


def test_w1_scan_validates_barcode_and_returns_restock(client: TestClient):
    assert client.post("/api/scan", json={"code": "bad barcode!", "mode": "in"}).status_code == 400
    assert client.post("/api/scan", json={"code": "x" * 65, "mode": "in"}).status_code == 400

    # mode=in must not hold the DB connection open while lookup_barcode runs
    import app as app_module

    with patch("app.lookup_barcode", return_value={"found": True, "name": "Testmilch"}):
        created = client.post("/api/scan", json={"code": "4001234567890", "mode": "in"})
    assert created.status_code == 200
    assert created.json()["item"]["name"] == "Testmilch"

    # mode=out partial-decrement auto-restock returns shopping_item
    client.put(f"/api/items/{created.json()['item']['id']}", json={"min_quantity": 3})
    out = client.post("/api/scan", json={"code": "4001234567890", "mode": "out"})
    assert out.status_code == 200
    assert out.json()["shopping_item"] is not None
    assert out.json()["shopping_item"]["name"] == "Testmilch"


def test_w1_checkout_merges_existing_and_distributes_total_cents(client: TestClient):
    client.post("/api/items", json={"name": "Äpfel", "quantity": 3, "barcode": "111"})
    sh1 = client.post(
        "/api/shopping",
        json={"name": "Äpfel", "quantity": 2, "barcode": "111", "checked": True},
    )
    sh2 = client.post(
        "/api/shopping",
        json={"name": "Brot", "quantity": 1, "checked": True},
    )
    resp = client.post("/api/shopping/checkout", json={"store": "REWE", "total_cents": 350})
    assert resp.status_code == 200
    assert len(resp.json()["items"]) == 2
    inv = client.get("/api/items?search=Äpfel").json()
    assert len(inv) == 1
    assert inv[0]["quantity"] == 5

    stats = client.get("/api/stats/spending").json()
    assert sum(stats["by_category"].values()) == 350
    assert stats["by_category"]


def test_w1_import_async_caps_active_jobs(client: TestClient):
    with patch("app._run_import_job"):
        for i in range(5):
            assert client.post(
                "/api/recipes/import-async", json={"url": f"https://example.test/r{i}"}
            ).status_code == 202
        limited = client.post(
            "/api/recipes/import-async", json={"url": "https://example.test/r6"}
        )
        assert limited.status_code == 429
    # Finished/failed jobs do not count toward the cap
    with app_module.db_session() as conn:
        conn.execute("UPDATE import_jobs SET status = 'done'")
    assert client.post(
        "/api/recipes/import-async", json={"url": "https://example.test/r7"}
    ).status_code == 202


def test_w2_update_receipt_and_export_bundle(client: TestClient):
    created = client.post(
        "/api/receipts",
        json={
            "store": "REWE",
            "receipt_date": date.today().isoformat(),
            "total_cents": 500,
            "items": [{"name": "Milch", "quantity": 1, "price_cents": 500}],
        },
    )
    assert created.status_code == 201
    rid = created.json()["id"]

    assert client.put("/api/receipts/999999", json={"store": "EDEKA"}).status_code == 404
    assert client.put(f"/api/receipts/{rid}", json={"total_cents": None}).status_code == 422
    assert client.put(f"/api/receipts/{rid}", json={"items": None}).status_code == 422

    updated = client.put(
        f"/api/receipts/{rid}",
        json={
            "store": "EDEKA",
            "receipt_date": "2026-05-01",
            "total_cents": 750,
            "items": [
                {"name": "Brot", "quantity": 2, "price_cents": 300},
                {"name": "Käse", "quantity": 1, "price_cents": 450},
            ],
        },
    )
    assert updated.status_code == 200
    data = updated.json()
    assert data["store"] == "EDEKA"
    assert data["receipt_date"] == "2026-05-01"
    assert data["total_cents"] == 750
    assert [(it["name"], it["price_cents"]) for it in data["items"]] == [
        ("Brot", 300), ("Käse", 450)
    ]
    assert client.put(f"/api/receipts/{rid}", json={"store": "LIDL"}).json()["store"] == "LIDL"
    assert len(client.get("/api/receipts").json()[0]["items"]) == 2

    client.post("/api/items", json={"name": "ExportMilch", "quantity": 2})
    client.post("/api/shopping", json={"name": "ExportBrot", "quantity": 1})
    client.post(
        "/api/recipes",
        json={"name": "ExportSuppe", "ingredients": [{"name": "Wasser", "quantity": 1, "unit": "l"}]},
    )
    client.post(
        "/api/meal-plan",
        json={"plan_date": "2026-05-01", "meal_type": "lunch", "custom_title": "Rest"},
    )
    bundle = client.get("/api/export")
    assert bundle.status_code == 200
    b = bundle.json()
    assert set(b) == {"exported_at", "items", "shopping", "recipes", "meal_plan", "receipts"}
    assert b["exported_at"]
    assert any(it["name"] == "ExportMilch" for it in b["items"])
    assert any(it["name"] == "ExportBrot" for it in b["shopping"])
    assert any(r["name"] == "ExportSuppe" for r in b["recipes"])
    assert b["recipes"][0]["ingredients"]
    assert any(m["custom_title"] == "Rest" for m in b["meal_plan"])
    assert b["receipts"][0]["store"] == "LIDL"
    assert len(b["receipts"][0]["items"]) == 2
