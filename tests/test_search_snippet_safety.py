"""搜索结果片段的安全渲染。

FTS5 的 snippet() 会插入 <mark>，但不会转义正文。模板若直接用 `|safe`，
导入的 Markdown / 模型输出里的 <script> 就会执行。`only_mark_safe` 只放行
成对的 <mark>，其它标签全部转义。
"""

from __future__ import annotations

from ui.routes._common import templates


def _render(value: str) -> str:
    return templates.env.filters["only_mark_safe"](value)


def test_keeps_mark_highlight():
    assert _render("<mark>矩阵</mark>可逆") == "<mark>矩阵</mark>可逆"


def test_escapes_script_tag():
    out = _render("<mark>矩阵</mark><script>alert(1)</script>")

    assert "<mark>矩阵</mark>" in out
    assert "<script>" not in out
    assert "&lt;script&gt;" in out


def test_escapes_event_handler_image():
    out = _render('<img src=x onerror="alert(1)">')

    assert "<img" not in out
    assert "&lt;img" in out
    assert "onerror=" in out          # 文本保留，但不再是可执行标签
