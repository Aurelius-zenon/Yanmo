"""S0 配置层测试。

测试原则：
    1. 不依赖真实 .env（否则换台机器就红）→ chdir 到临时目录；
    2. 不依赖真实密钥 → monkeypatch 注入；
    3. 每个用例后清缓存 → 避免 lru_cache 串味。
"""

from __future__ import annotations

import pytest

from agents import config as cfg
from agents.llm import LLMNotConfigured, build_chat_model

_ENV_KEYS = [
    "LLM_MODEL",
    "LLM_API_KEY",
    "LLM_BASE_URL",
    "LLM_TEMPERATURE",
    "APP_PASSWORD",
    "JWT_SECRET",
    "INTERNAL_TOKEN",
    "LANGSMITH_TRACING",
    "LANGSMITH_API_KEY",
    "SENTRY_DSN",
]


@pytest.fixture(autouse=True)
def isolated_env(tmp_path, monkeypatch):
    """把测试放进干净环境：无 .env、无相关环境变量、无缓存。"""
    monkeypatch.chdir(tmp_path)
    for key in _ENV_KEYS:
        monkeypatch.delenv(key, raising=False)
    cfg.reset_settings()
    yield
    cfg.reset_settings()


def test_llm_available_false_without_key():
    """没配 Key 时必须返回 False，而不是抛异常——离线调试是合法状态。"""
    assert cfg.llm_available() is False


def test_llm_available_true_with_model_and_key(monkeypatch):
    monkeypatch.setenv("LLM_MODEL", "deepseek-chat")
    monkeypatch.setenv("LLM_API_KEY", "sk-test-only")
    cfg.reset_settings()
    assert cfg.llm_available() is True


def test_llm_requires_both_model_and_key(monkeypatch):
    """只配一半等于没配——这是最常见的配置事故。"""
    monkeypatch.setenv("LLM_MODEL", "deepseek-chat")
    cfg.reset_settings()
    assert cfg.llm_available() is False


def test_masked_summary_never_leaks_full_key(monkeypatch):
    monkeypatch.setenv("LLM_MODEL", "deepseek-chat")
    monkeypatch.setenv("LLM_API_KEY", "sk-abcdefghijklmn")
    cfg.reset_settings()

    summary = cfg.get_settings().masked_summary()
    assert "sk-abcdefghijklmn" not in str(summary)
    assert summary["llm_api_key"].startswith("sk-a")


def test_build_chat_model_raises_when_unconfigured():
    """未配置时要在最早的构造点报错，而不是返回 None 让调用方猜。"""
    with pytest.raises(LLMNotConfigured):
        build_chat_model()


def test_settings_is_cached():
    """get_settings 必须缓存：图里每个节点都读配置，不能重复解析 .env。"""
    assert cfg.get_settings() is cfg.get_settings()


def test_base_url_trailing_slash_is_stripped(monkeypatch):
    """末尾斜杠会在部分网关拼出 //v1/chat/completions，导致 403。"""
    monkeypatch.setenv("LLM_MODEL", "deepseek-chat")
    monkeypatch.setenv("LLM_API_KEY", "sk-test")
    monkeypatch.setenv("LLM_BASE_URL", "https://api.example.com/v1/")
    cfg.reset_settings()
    assert cfg.get_settings().llm_base_url == "https://api.example.com/v1"
