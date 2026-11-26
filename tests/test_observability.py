"""可观测性接入的开关与参数（Sentry / LangSmith）。

边界说明：
- 这里验证的是**我们的接入代码**：缺省关闭、配置齐全才启用、传给 SDK 的参数正确；
- 真实上报/图级 trace 需要外部 DSN/LangSmith 账号，属于 SD​K 与平台行为，不在单测范围。
"""

from __future__ import annotations

import os

import pytest

from agents.config import Settings
from agents.tracing import apply_tracing_env

_ENV_KEYS = (
    "LANGSMITH_TRACING",
    "LANGSMITH_API_KEY",
    "LANGSMITH_PROJECT",
    "LANGCHAIN_TRACING_V2",
)


@pytest.fixture(autouse=True)
def _restore_env():
    """apply_tracing_env 直接写 os.environ，monkeypatch 不跟踪；这里手动还原。"""
    before = {key: os.environ.get(key) for key in _ENV_KEYS}
    yield
    for key, value in before.items():
        if value is None:
            os.environ.pop(key, None)
        else:
            os.environ[key] = value


def _clear(monkeypatch):
    for key in _ENV_KEYS:
        monkeypatch.delenv(key, raising=False)


def test_tracing_disabled_without_flag(monkeypatch):
    _clear(monkeypatch)

    assert apply_tracing_env(Settings(langsmith_tracing=False, langsmith_api_key="k")) is False
    assert "LANGSMITH_TRACING" not in os.environ


def test_tracing_disabled_without_key(monkeypatch):
    _clear(monkeypatch)

    assert apply_tracing_env(Settings(langsmith_tracing=True, langsmith_api_key="")) is False
    assert "LANGSMITH_TRACING" not in os.environ


def test_tracing_enabled_sets_both_generations_of_env(monkeypatch):
    _clear(monkeypatch)

    enabled = apply_tracing_env(
        Settings(
            langsmith_tracing=True,
            langsmith_api_key="key-123",
            langsmith_project="yanmo-test",
        )
    )

    assert enabled is True
    assert os.environ["LANGSMITH_TRACING"] == "true"
    assert os.environ["LANGCHAIN_TRACING_V2"] == "true"
    assert os.environ["LANGSMITH_API_KEY"] == "key-123"
    assert os.environ["LANGSMITH_PROJECT"] == "yanmo-test"


def test_sentry_skips_without_dsn(monkeypatch):
    from agents import app as app_module

    monkeypatch.setattr(app_module, "get_settings", lambda: Settings(sentry_dsn=""))

    assert app_module._init_sentry() is False


def test_sentry_wires_fastapi_integration_when_dsn_present(monkeypatch):
    sentry_sdk = pytest.importorskip("sentry_sdk")
    from agents import app as app_module

    captured: dict = {}
    monkeypatch.setattr(
        app_module,
        "get_settings",
        lambda: Settings(sentry_dsn="https://public@example.com/1"),
    )
    monkeypatch.setattr(sentry_sdk, "init", lambda **kwargs: captured.update(kwargs))

    assert app_module._init_sentry() is True
    assert captured["dsn"] == "https://public@example.com/1"
    assert captured["traces_sample_rate"] == 0.0
    assert captured["send_default_pii"] is False      # 不把对话/用户标识发给第三方
    assert captured["integrations"]                   # 必须挂 FastApiIntegration
    assert captured["release"].startswith("yanmo-ai@")
