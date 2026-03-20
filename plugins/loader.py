"""Load subject profiles from TOML config files."""
import tomllib
from pathlib import Path

CONFIGS_DIR = Path(__file__).parent / "configs"

# Fallback defaults when no TOML is found
_DEFAULTS = {
    "subject": {"name": "通用", "code": "default"},
    "fsrs": {"desired_retention": 0.90},
    "card_types": {
        "concept": {"label": "概念卡", "fields": ["front", "back"]},
    },
    "error_types": {
        "concept": "概念理解",
    },
    "rules": {
        "interleave": True,
        "normal_cap": 30,
        "sprint_cap": 15,
    },
}

# In-memory cache
_cache: dict[str, dict] = {}


def load_profile(subject_code: str) -> dict:
    """Load a subject profile by code. Returns defaults if not found."""
    if subject_code in _cache:
        return _cache[subject_code]

    path = CONFIGS_DIR / f"{subject_code}.toml"
    if not path.exists():
        return _DEFAULTS

    with open(path, "rb") as f:
        data = tomllib.load(f)

    # Merge with defaults for missing keys
    profile = {}
    for key in _DEFAULTS:
        profile[key] = {**_DEFAULTS.get(key, {}), **data.get(key, {})}

    # Pass through extra TOML sections not in defaults (schedule, chapters, etc.)
    for key in data:
        if key not in profile:
            profile[key] = data[key]

    # card_types needs special handling: TOML has nested tables
    if "card_types" in data:
        ct = data["card_types"]
        # Old format: types = ["theorem", ...] — convert to new format
        if "types" in ct and isinstance(ct["types"], list):
            profile["card_types"] = {}
            for t in ct["types"]:
                profile["card_types"][t] = _DEFAULTS["card_types"].get(t, {
                    "label": t, "fields": ["front", "back"],
                })
        else:
            # New format: [card_types.concept] with label/fields
            profile["card_types"] = {
                k: v for k, v in ct.items() if isinstance(v, dict)
            }

    _cache[subject_code] = profile
    return profile


def get_card_types(subject_code: str) -> dict:
    """Get card type definitions for a subject."""
    return load_profile(subject_code).get("card_types", _DEFAULTS["card_types"])


def get_error_types(subject_code: str) -> dict:
    """Get error type labels for a subject."""
    return load_profile(subject_code).get("error_types", _DEFAULTS["error_types"])


def get_rules(subject_code: str) -> dict:
    """Get review rules for a subject."""
    return load_profile(subject_code).get("rules", _DEFAULTS["rules"])


def get_fsrs_config(subject_code: str = "") -> dict:
    """Get FSRS configuration (desired_retention, etc.) for a subject."""
    return load_profile(subject_code).get("fsrs", _DEFAULTS["fsrs"])


def list_profiles() -> list[dict]:
    """List all available subject profiles."""
    profiles = []
    for path in sorted(CONFIGS_DIR.glob("*.toml")):
        with open(path, "rb") as f:
            data = tomllib.load(f)
        subj = data.get("subject", {})
        profiles.append({
            "code": subj.get("code", path.stem),
            "name": subj.get("name", path.stem),
        })
    return profiles


def clear_cache():
    _cache.clear()
