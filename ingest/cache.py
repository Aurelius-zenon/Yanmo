"""ODL parse-result cache — JSON files at data/cache/{source_id}/."""

import json
from datetime import datetime
from pathlib import Path

CACHE_DIR = Path("data/cache")
_CACHE_FILENAME = "odl_elements.json"


def _cache_path(source_id: int) -> Path:
    return CACHE_DIR / str(source_id) / _CACHE_FILENAME


def write_odl_cache(source_id: int, data: dict) -> Path:
    """Write parsed element data to JSON cache. Returns the written path."""
    p = _cache_path(source_id)
    p.parent.mkdir(parents=True, exist_ok=True)
    p.write_text(json.dumps(data, ensure_ascii=False, indent=2), encoding="utf-8")
    return p


def read_odl_cache(source_id: int) -> dict | None:
    """Read cached ODL JSON. Returns None if not cached."""
    p = _cache_path(source_id)
    if not p.exists():
        return None
    return json.loads(p.read_text(encoding="utf-8"))


def has_odl_cache(source_id: int) -> bool:
    return _cache_path(source_id).exists()


def build_cache_payload(
    source_id: int,
    page_count: int,
    parser: str,
    elements: list[dict],
) -> dict:
    """Build the standardized cache dict."""
    return {
        "version": 1,
        "parser": parser,
        "source_id": source_id,
        "page_count": page_count,
        "parsed_at": datetime.now().isoformat(),
        "elements": elements,
    }
