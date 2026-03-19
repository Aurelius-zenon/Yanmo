"""Tests for TOML profile loader and subject generalization."""
import os
import sys
import pytest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))

from plugins.loader import load_profile, get_card_types, get_error_types, get_rules, list_profiles, clear_cache


@pytest.fixture(autouse=True)
def fresh_cache():
    clear_cache()
    yield
    clear_cache()


def test_load_advanced_math():
    p = load_profile("advanced_math")
    assert p["subject"]["name"] == "高等数学"
    assert "procedural" in p["card_types"]
    assert p["error_types"]["calculation"] == "计算错误"
    assert p["rules"]["interleave"] is True


def test_load_english():
    p = load_profile("english")
    assert p["subject"]["name"] == "考研英语一"
    assert "vocabulary" in p["card_types"]
    assert "sentence" in p["card_types"]
    assert p["error_types"]["vocabulary"] == "词义混淆"
    assert p["rules"]["interleave"] is False


def test_load_politics():
    p = load_profile("politics")
    assert p["subject"]["name"] == "考研政治"
    assert "timeline" in p["card_types"]
    assert "comparison" in p["card_types"]
    assert p["rules"]["interleave"] is False
    assert p["rules"]["normal_cap"] == 50


def test_load_probability():
    p = load_profile("probability")
    assert p["subject"]["name"] == "概率论与数理统计"
    assert "theorem" in p["card_types"]


def test_load_linear_algebra():
    p = load_profile("linear_algebra")
    assert "judgment" in p["card_types"]


def test_fallback_for_unknown():
    p = load_profile("nonexistent_subject")
    assert p["subject"]["name"] == "通用"
    assert "concept" in p["card_types"]


def test_list_profiles():
    profiles = list_profiles()
    codes = [p["code"] for p in profiles]
    assert "english" in codes
    assert "politics" in codes
    assert "advanced_math" in codes
    assert len(profiles) >= 5


def test_get_card_types_english():
    ct = get_card_types("english")
    assert "vocabulary" in ct
    assert ct["vocabulary"]["label"] == "词汇卡"


def test_get_error_types_politics():
    et = get_error_types("politics")
    assert et["confusion"] == "概念混淆"
    assert et["timeline"] == "时间线错误"


def test_get_rules_english_no_interleave():
    r = get_rules("english")
    assert r["interleave"] is False
    assert r["normal_cap"] == 40
