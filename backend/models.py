"""Pydantic request and response schemas for FridgeTrack."""

from __future__ import annotations

from datetime import date
from typing import Any, Literal, Optional
from urllib.parse import urlparse

from pydantic import BaseModel, Field, StrictInt, ValidationInfo, field_validator


def _validate_iso_date(v: Optional[str]) -> Optional[str]:
    if v is None:
        return None
    stripped = v.strip()
    if not stripped:
        return None
    return date.fromisoformat(stripped[:10]).isoformat()


def _validate_name(v: Optional[str]) -> Optional[str]:
    if v is None:
        return None
    stripped = v.strip()
    if not stripped:
        raise ValueError("name must not be empty or whitespace-only")
    return stripped

LocationType = Literal["fridge", "freezer", "pantry", "household"]
ExpiryStatusType = Literal["expired", "soon", "fresh", "none"]


class HealthResponse(BaseModel):
    status: str = "ok"
    version: str = "2.5.0"


class ItemCreate(BaseModel):
    barcode: Optional[str] = None
    name: str = Field(..., min_length=1)
    brand: Optional[str] = None
    category: Optional[str] = None
    quantity: int = Field(default=1, ge=1)
    unit: str = "Stk"
    expiry_date: Optional[str] = None
    location: LocationType = "fridge"
    price_cents: Optional[int] = Field(default=None, ge=0)
    notes: Optional[str] = None
    is_favorite: bool = False
    min_quantity: int = Field(default=0, ge=0)

    @field_validator("name")
    @classmethod
    def validate_name(cls, v: str) -> str:
        return _validate_name(v)  # type: ignore[return-value]

    @field_validator("expiry_date")
    @classmethod
    def validate_expiry_date(cls, v: Optional[str]) -> Optional[str]:
        return _validate_iso_date(v)


class ItemUpdate(BaseModel):
    barcode: Optional[str] = None
    name: Optional[str] = Field(default=None, min_length=1)
    brand: Optional[str] = None
    category: Optional[str] = None
    quantity: Optional[int] = Field(default=None, ge=0)
    unit: Optional[str] = None
    expiry_date: Optional[str] = None
    location: Optional[LocationType] = None
    price_cents: Optional[int] = Field(default=None, ge=0)
    notes: Optional[str] = None
    is_favorite: Optional[bool] = None
    min_quantity: Optional[int] = Field(default=None, ge=0)

    @field_validator(
        "name", "quantity", "unit", "location", "price_cents", "is_favorite", "min_quantity"
    )
    @classmethod
    def validate_not_null(cls, v: Any, info: ValidationInfo) -> Any:
        if v is None:
            raise ValueError(f"{info.field_name} must not be null")
        return v

    @field_validator("name")
    @classmethod
    def validate_name(cls, v: Optional[str]) -> Optional[str]:
        return _validate_name(v)

    @field_validator("expiry_date")
    @classmethod
    def validate_expiry_date(cls, v: Optional[str]) -> Optional[str]:
        return _validate_iso_date(v)


class ItemAdjustRequest(BaseModel):
    delta: int
    auto_add_to_shopping: bool = True


class ProductLookupResponse(BaseModel):
    found: bool
    barcode: str
    name: Optional[str] = None
    brand: Optional[str] = None
    category: Optional[str] = None
    unit: Optional[str] = None
    image_url: Optional[str] = None


class ScanRequest(BaseModel):
    code: str = Field(..., min_length=1)
    mode: Literal["in", "out"] = "in"
    quantity: int = Field(default=1, ge=1)
    expiry_date: Optional[str] = None
    location: LocationType = "fridge"
    name: Optional[str] = None
    auto_add_to_shopping: bool = True

    @field_validator("expiry_date")
    @classmethod
    def validate_expiry_date(cls, v: Optional[str]) -> Optional[str]:
        return _validate_iso_date(v)


class ShoppingItemCreate(BaseModel):
    name: str = Field(..., min_length=1)
    barcode: Optional[str] = None
    quantity: StrictInt = Field(default=1, ge=1)
    unit: str = "Stk"
    category: Optional[str] = None
    checked: bool = False
    notes: Optional[str] = None

    @field_validator("name")
    @classmethod
    def validate_name(cls, v: str) -> str:
        return _validate_name(v)  # type: ignore[return-value]


class ShoppingItemUpdate(BaseModel):
    name: Optional[str] = Field(default=None, min_length=1)
    barcode: Optional[str] = None
    quantity: Optional[StrictInt] = Field(default=None, ge=1)
    unit: Optional[str] = None
    category: Optional[str] = None
    checked: Optional[bool] = None
    notes: Optional[str] = None

    @field_validator("name", "unit", "checked", "quantity")
    @classmethod
    def validate_not_null(cls, v: Any, info: ValidationInfo) -> Any:
        if v is None:
            raise ValueError(f"{info.field_name} must not be null")
        return v

    @field_validator("name")
    @classmethod
    def validate_name(cls, v: Optional[str]) -> Optional[str]:
        return _validate_name(v)


class ShoppingCheckoutRequest(BaseModel):
    store: Optional[str] = None
    total_cents: Optional[int] = Field(default=None, ge=0)
    location: LocationType = "fridge"


def _validate_http_url(v: Optional[str]) -> Optional[str]:
    """Allow only empty/None or absolute http(s) URLs for recipe link fields."""
    if v is None:
        return None
    stripped = v.strip()
    if not stripped:
        return None
    parsed = urlparse(stripped)
    if parsed.scheme not in ("http", "https") or not parsed.netloc:
        raise ValueError("only http:// or https:// URLs are allowed")
    return stripped


class RecipeIngredientInput(BaseModel):
    name: str = Field(..., min_length=1)
    quantity: float = Field(default=1, gt=0, allow_inf_nan=False)
    unit: str = "Stk"

    @field_validator("name")
    @classmethod
    def validate_name(cls, v: str) -> str:
        return _validate_name(v)  # type: ignore[return-value]


class RecipeCreate(BaseModel):
    name: str = Field(..., min_length=1)
    description: Optional[str] = None
    servings: int = Field(default=2, ge=1)
    prep_minutes: int = Field(default=20, ge=0)
    cook_minutes: int = Field(default=0, ge=0)
    image_url: Optional[str] = None
    source_url: Optional[str] = None
    instructions: Optional[str] = None
    steps: Optional[list[str]] = None
    tags: list[str] = Field(default_factory=list)
    ingredients: list[RecipeIngredientInput] = Field(default_factory=list)

    @field_validator("name")
    @classmethod
    def validate_name(cls, v: str) -> str:
        return _validate_name(v)  # type: ignore[return-value]

    @field_validator("image_url", "source_url")
    @classmethod
    def validate_urls(cls, v: Optional[str]) -> Optional[str]:
        return _validate_http_url(v)


class RecipeUpdate(BaseModel):
    name: Optional[str] = Field(default=None, min_length=1)
    description: Optional[str] = None
    servings: Optional[int] = Field(default=None, ge=1)
    prep_minutes: Optional[int] = Field(default=None, ge=0)
    cook_minutes: Optional[int] = Field(default=None, ge=0)
    image_url: Optional[str] = None
    source_url: Optional[str] = None
    instructions: Optional[str] = None
    steps: Optional[list[str]] = None
    tags: Optional[list[str]] = None
    ingredients: Optional[list[RecipeIngredientInput]] = None

    @field_validator(
        "name", "servings", "prep_minutes", "cook_minutes", "steps", "tags", "ingredients"
    )
    @classmethod
    def validate_not_null(cls, v: Any, info: ValidationInfo) -> Any:
        if v is None:
            raise ValueError(f"{info.field_name} must not be null")
        return v

    @field_validator("name")
    @classmethod
    def validate_name(cls, v: Optional[str]) -> Optional[str]:
        return _validate_name(v)

    @field_validator("image_url", "source_url")
    @classmethod
    def validate_urls(cls, v: Optional[str]) -> Optional[str]:
        return _validate_http_url(v)


class RecipeServingsRequest(BaseModel):
    servings: Optional[int] = Field(default=None, ge=1)


import ipaddress as _ipaddress
import os
import re as _re
import socket as _socket

_NUMERIC_IPV4_RE = _re.compile(r"^[0-9a-fA-FxX.]+$")


def _numeric_alternate_ipv4(host: str) -> str | None:
    """Canonicalize numeric-alternate IPv4 literals (0177.0.0.1, 2130706433, 0x7f000001).

    Returns None for ordinary hostnames. Raises ValueError for numeric-looking hosts
    that cannot be parsed as an IPv4 literal, so they cannot slip through to DNS.
    """
    stripped = host.strip("[]")
    if not _NUMERIC_IPV4_RE.fullmatch(stripped) or not any(c.isdigit() for c in stripped):
        return None
    try:
        return _socket.inet_ntoa(_socket.inet_aton(stripped))
    except OSError as exc:
        raise ValueError("invalid numeric IP literal") from exc


def _validate_import_url(v: str) -> str:
    stripped = v.strip()
    parsed = urlparse(stripped)
    if not parsed.scheme or not parsed.netloc:
        raise ValueError("url must be an absolute http(s) URL")
    if parsed.username or parsed.password:
        raise ValueError("url must not contain credentials")
    hostname = (parsed.hostname or "").lower()
    if not hostname:
        raise ValueError("url must include a hostname")
    # Strip a single trailing dot (FQDN root label) before any checks
    if hostname.endswith("."):
        hostname = hostname[:-1]
    if not hostname:
        raise ValueError("url must include a hostname")
    insecure_allowed = os.environ.get("FRIDGETRACK_ALLOW_INSECURE_IMPORT", "").strip().lower() in (
        "1",
        "true",
        "yes",
        "on",
    )
    if parsed.scheme == "https":
        pass
    elif parsed.scheme == "http":
        if not (insecure_allowed and hostname in ("localhost", "127.0.0.1", "::1")):
            raise ValueError("only https:// URLs are allowed")
    else:
        raise ValueError("only http(s) URLs are allowed")
    insecure_local = insecure_allowed and hostname in ("localhost", "127.0.0.1", "::1")
    if not insecure_local:
        if hostname in ("localhost", "metadata.google.internal") or hostname.endswith(".local"):
            raise ValueError("hostname not allowed")
        # Reject literal IP addresses (including octal/decimal/hex/short numeric forms)
        # that are not globally routable (DNS rebinding / metadata SSRF)
        literal = hostname.strip("[]")
        alternate = _numeric_alternate_ipv4(literal)
        if alternate is not None:
            literal = alternate
        try:
            addr = _ipaddress.ip_address(literal)
        except ValueError:
            pass
        else:
            if not addr.is_global:
                raise ValueError("hostname not allowed")
    return stripped


class RecipeImportRequest(BaseModel):
    url: str = Field(..., min_length=1)
    save: bool = False

    @field_validator("url")
    @classmethod
    def validate_url(cls, v: str) -> str:
        return _validate_import_url(v)


class RecipeTextParseRequest(BaseModel):
    raw_text: str = Field(..., min_length=1)


MealType = Literal["breakfast", "lunch", "dinner", "snack"]


class MealPlanCreate(BaseModel):
    plan_date: str
    meal_type: MealType
    recipe_id: Optional[int] = None
    custom_title: Optional[str] = None
    servings: int = Field(default=2, ge=1)
    notes: Optional[str] = None

    @field_validator("plan_date")
    @classmethod
    def validate_plan_date(cls, v: str) -> str:
        return _validate_iso_date(v)  # type: ignore[return-value]


class MealPlanUpdate(BaseModel):
    plan_date: Optional[str] = None
    meal_type: Optional[MealType] = None
    recipe_id: Optional[int] = None
    custom_title: Optional[str] = None
    servings: Optional[int] = Field(default=None, ge=1)
    notes: Optional[str] = None

    @field_validator("plan_date", "meal_type", "recipe_id", "servings")
    @classmethod
    def validate_not_null(cls, v: Any, info: ValidationInfo) -> Any:
        if v is None:
            raise ValueError(f"{info.field_name} must not be null")
        return v

    @field_validator("plan_date")
    @classmethod
    def validate_plan_date(cls, v: Optional[str]) -> Optional[str]:
        return _validate_iso_date(v)


class MealPlanToShoppingRequest(BaseModel):
    start: str
    end: str

    @field_validator("start", "end")
    @classmethod
    def validate_date(cls, v: str) -> str:
        return _validate_iso_date(v)  # type: ignore[return-value]


class ReceiptParseRequest(BaseModel):
    raw_text: str = Field(..., min_length=1)


class ReceiptItemInput(BaseModel):
    name: str = Field(..., min_length=1)
    category: str = "Sonstiges"
    quantity: int = Field(default=1, ge=1)
    price_cents: int = Field(default=0, ge=0)


class ReceiptCreate(BaseModel):
    store: Optional[str] = None
    receipt_date: Optional[str] = None
    total_cents: Optional[int] = Field(default=None, ge=0)
    raw_text: Optional[str] = None
    items: list[ReceiptItemInput] = Field(default_factory=list)
    add_to_inventory: bool = False
    location: LocationType = "fridge"

    @field_validator("receipt_date")
    @classmethod
    def validate_receipt_date(cls, v: Optional[str]) -> Optional[str]:
        return _validate_iso_date(v)


class ReceiptUpdate(BaseModel):
    store: Optional[str] = None
    receipt_date: Optional[str] = None
    total_cents: Optional[int] = Field(default=None, ge=0)
    items: Optional[list[ReceiptItemInput]] = None

    @field_validator("total_cents", "items")
    @classmethod
    def validate_not_null(cls, v: Any, info: ValidationInfo) -> Any:
        if v is None:
            raise ValueError(f"{info.field_name} must not be null")
        return v

    @field_validator("receipt_date")
    @classmethod
    def validate_receipt_date(cls, v: Optional[str]) -> Optional[str]:
        return _validate_iso_date(v)
