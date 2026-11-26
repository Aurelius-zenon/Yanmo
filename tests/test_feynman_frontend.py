"""S4 前端接线测试（静态断言）。

浏览器端到端留给联调阶段；这里只锁定三件不能回归的事：
    1. 脚本加载顺序（feynman-stream 必须先于 reader-panel）；
    2. 端点与按钮 id 的契约（改了 HTML 就红）；
    3. 模型输出不得走 innerHTML（XSS 红线）。
"""

from __future__ import annotations

from pathlib import Path

from fastapi.testclient import TestClient

READER = Path("ui/templates/reader.html")
PANEL = Path("ui/static/reader-panel.js")
REVIEW = Path("yanmo-app/src/main/resources/templates/review.html")
REVIEW_PANEL = Path("ui/static/review-panel.js")


def test_stream_client_loads_before_panel():
    html = READER.read_text(encoding="utf-8")
    assert html.index("/static/feynman-stream.js") < html.index("/static/reader-panel.js")


def test_chat_endpoint_and_button_contract():
    html = READER.read_text(encoding="utf-8")
    assert 'data-chat-endpoint="/api/feynman/chat"' in html
    assert 'data-save-endpoint="/api/feynman/save-card"' in html
    assert 'id="feynman-send-btn"' in html
    assert 'id="feynman-reply"' in html
    assert 'id="feynman-chat-history"' in html


def test_save_card_is_two_phase():
    """S5：保存必须两段式（预览 → 确认），不能在第一次点击就落库。"""
    panel = PANEL.read_text(encoding="utf-8")
    assert "postSave(false)" in panel
    assert "postSave(true)" in panel
    assert "pendingPreview" in panel


def test_mock_handlers_are_gone():
    panel = PANEL.read_text(encoding="utf-8")
    # 只断言"函数定义"不存在；文件头注释里仍会提到被删除的名字（说明用途）
    assert "function sendFeynmanMsg" not in panel
    assert "function saveToFSRS" not in panel
    assert 'onclick="sendFeynmanMsg' not in READER.read_text(encoding="utf-8")
    assert 'onclick="saveToFSRS' not in READER.read_text(encoding="utf-8")


def test_model_output_is_rendered_with_textcontent():
    """XSS 防线：费曼对话段的模型输出只能进 textContent，不能进 innerHTML。"""
    panel = PANEL.read_text(encoding="utf-8")
    chat_section = panel.split("费曼对话（S4）")[-1]

    assert "FeynmanStream.createChatStream" in chat_section
    assert "body.textContent += text" in chat_section
    assert ".innerHTML =" not in chat_section


def test_review_card_links_back_to_source():
    """S5 双向链接的"卡片 → 原文"方向。

    Java 的 CardView 带 sourceId/pageNumber，复习页据此拼 /reader/{id}。
    锚点在 HTML 里、赋值在 JS 里，两边任一改动都会让这条测试变红。
    """
    html = REVIEW.read_text(encoding="utf-8")
    panel = REVIEW_PANEL.read_text(encoding="utf-8")

    assert 'id="review-source-link"' in html
    assert "'/reader/' + sid" in panel
    # sourceId 缺省时必须隐藏，不能把用户送到 /reader/0
    assert "sid > 0" in panel


def test_static_asset_is_served():
    from ui.app import app

    with TestClient(app) as client:
        resp = client.get("/static/feynman-stream.js")
        assert resp.status_code == 200
        assert "FeynmanStream" in resp.text
