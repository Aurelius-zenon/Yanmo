"""docker-compose 的两条硬约束（REQ-F-14 / REQ-NF-08）用测试锁住。

为什么在没有 Docker 的机器上也值得写？
    "AI 只能 expose 不能 ports"「app 对 ai 是可失败依赖」这类约束，
    最容易在后续改编排时被无意破坏，而破坏后本机双进程 smoke 完全测不出来
    （两个进程本来就都在 127.0.0.1 上）。把它们固化成断言，
    至少保证"改 compose 的人会看到红灯"。

它证明什么、不证明什么：
    证明：文件结构符合约束；健康检查命令与镜像能力匹配（curl 已装）。
    不证明：容器真的能起来、网络隔离真的生效——那需要 Docker 运行时。
"""

from __future__ import annotations

from pathlib import Path

import pytest

pytest.importorskip("yaml", reason="PyYAML 仅用于编排结构断言")

ROOT = Path(__file__).resolve().parents[1]
COMPOSE = ROOT / "docker-compose.yml"
ENV_EXAMPLE = ROOT / ".env.example"


@pytest.fixture(scope="module")
def compose() -> dict:
    yaml = pytest.importorskip("yaml")
    return yaml.safe_load(COMPOSE.read_text(encoding="utf-8"))


def test_ai_is_internal_only(compose):
    ai = compose["services"]["ai"]
    # 只 expose 不 ports：宿主机 curl 不到 AI（REQ-F-14）
    assert "ports" not in ai
    assert [str(p) for p in ai["expose"]] == ["8090"]


def test_app_is_the_only_published_port(compose):
    services = compose["services"]
    published = [svc for svc, spec in services.items() if spec.get("ports")]
    assert published == ["app"]
    assert services["app"]["ports"] == ["8080:8080"]


def test_app_starts_even_if_ai_is_unhealthy(compose):
    # service_started 而不是 service_healthy：AI 挂了主站仍要起（REQ-NF-08）
    assert compose["services"]["app"]["depends_on"]["ai"]["condition"] == "service_started"


def test_healthcheck_commands_match_image_capabilities(compose):
    app = compose["services"]["app"]
    ai = compose["services"]["ai"]
    app_cmd = " ".join(app["healthcheck"]["test"])
    ai_cmd = " ".join(str(x) for x in ai["healthcheck"]["test"])
    assert "curl" in app_cmd and "8080" in app_cmd
    assert "8090" in ai_cmd

    # app 镜像的健康检查依赖 curl：Dockerfile 必须真的装了它，
    # 否则容器永远 unhealthy（compose 的 depends_on 与运维巡检都会失真）。
    dockerfile = (ROOT / "yanmo-app" / "Dockerfile").read_text(encoding="utf-8")
    assert "curl" in dockerfile


def test_internal_wiring_uses_service_dns(compose):
    app_env = compose["services"]["app"]["environment"]
    ai_env = compose["services"]["ai"]["environment"]
    # 容器里不能用 127.0.0.1 跨服务调用
    assert app_env["AI_BASE_URL"] == "http://ai:8090"
    assert ai_env["APP_BASE_URL"] == "http://app:8080"
    # 两端内部令牌必须来自同一个变量，避免"配了但不一致"的静默 403
    assert app_env["INTERNAL_TOKEN"] == ai_env["INTERNAL_TOKEN"] == "${INTERNAL_TOKEN:?请在 .env 里设置 INTERNAL_TOKEN}"


def test_required_secrets_fail_fast(compose):
    app_env = compose["services"]["app"]["environment"]
    for key in ("APP_PASSWORD", "JWT_SECRET", "INTERNAL_TOKEN"):
        assert ":?" in app_env[key], f"{key} 缺少 :? 前缀，compose 不会在缺失时报错"


def test_build_contexts_exist(compose):
    for svc in ("app", "ai"):
        spec = compose["services"][svc]["build"]
        assert spec["context"] == "."
        assert (ROOT / spec["dockerfile"]).exists()


def test_env_example_covers_required_keys():
    text = ENV_EXAMPLE.read_text(encoding="utf-8")
    for key in ("APP_PASSWORD=", "JWT_SECRET=", "INTERNAL_TOKEN="):
        assert key in text, f".env.example 缺少 {key}，照文档 cp 出来的 .env 会启动失败"
