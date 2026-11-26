"""Swagger UI 必须自托管，不能依赖公网 CDN。

背景：FastAPI 默认 /docs 从 cdn.jsdelivr.net 取 swagger-ui-bundle.js。
国内网络下 jsdelivr 常被 reset，浏览器控制台报
`SwaggerUIBundle is not defined`，整页空白——这跟业务无关，却让人以为服务坏了。
这里把「/docs 只引用 /static/swagger/ 本地资源」钉死。
"""

from fastapi.testclient import TestClient

from agents.app import create_app


def _client() -> TestClient:
    return TestClient(create_app())


def test_docs_references_local_assets_only():
    html = _client().get("/docs").text
    assert "/static/swagger/swagger-ui-bundle.js" in html
    assert "/static/swagger/swagger-ui.css" in html
    assert "jsdelivr" not in html.lower()
    assert "unpkg" not in html.lower()


def test_local_swagger_assets_are_served():
    client = _client()
    css = client.get("/static/swagger/swagger-ui.css")
    assert css.status_code == 200
    assert "text/css" in css.headers["content-type"]

    js = client.get("/static/swagger/swagger-ui-bundle.js")
    assert js.status_code == 200
    # 只校验体积量级，避免把 1.4MB 内容读进断言
    assert len(js.content) > 500_000


def test_openapi_schema_still_available():
    body = _client().get("/openapi.json").json()
    assert body["info"]["title"] == "yanmo-ai"
    assert "/internal/v1/feynman/chat" in body["paths"]
