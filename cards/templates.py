"""Card templates — loads from TOML config, falls back to built-in defaults."""
from plugins.loader import get_card_types

# Built-in fallback (used when no TOML is loaded)
_BUILTIN = {
    "concept": {"label": "概念卡", "fields": ["front", "back"]},
    "theorem": {"label": "定理卡", "fields": ["front", "back"]},
    "procedural": {"label": "步骤卡", "fields": ["front", "steps"]},
    "computation": {"label": "计算卡", "fields": ["front", "back"]},
    "judgment": {"label": "判断卡", "fields": ["front", "choice_a", "choice_b", "answer", "reasoning"]},
    "explanation": {"label": "解释卡", "fields": ["front", "back"]},
}

# Legacy constant for backward compat
CARD_TEMPLATES = _BUILTIN


def get_templates(subject_code: str = "") -> dict:
    """Get card templates for a subject. Falls back to built-in."""
    if not subject_code:
        return _BUILTIN
    loaded = get_card_types(subject_code)
    return loaded if loaded else _BUILTIN


def format_card_back(card_type: str, **kwargs) -> str:
    """Format card back content based on template type."""
    if card_type == "procedural":
        return kwargs.get("steps", "")
    elif card_type == "judgment":
        answer = kwargs.get("answer", "")
        reasoning = kwargs.get("reasoning", "")
        choice_a = kwargs.get("choice_a", "A")
        choice_b = kwargs.get("choice_b", "B")
        return f"选择：{answer}\n\n方法A：{choice_a}\n方法B：{choice_b}\n\n理由：{reasoning}"
    else:
        return kwargs.get("back", "")


def get_template(card_type: str, subject_code: str = "") -> dict:
    templates = get_templates(subject_code)
    return templates.get(card_type, {"label": card_type, "fields": ["front", "back"]})
