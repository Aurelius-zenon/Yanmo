import importlib
import os
import sys
import warnings
from pathlib import Path

import pytest
from fastapi.testclient import TestClient

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))

import core.db as db
from ui.app import app


BASE_DIR = Path(__file__).resolve().parents[1]
TEMPLATE_DIR = BASE_DIR / "ui" / "templates"
PRIMARY_PAGES = [
    "index.html",
    "search.html",
    "tracker.html",
    "import.html",
    "review.html",
    "plan.html",
    "drill.html",
    "add_card.html",
    "reader.html",
    "reader_md.html",
    "admin.html",
]


@pytest.fixture(autouse=True)
def tmp_db(tmp_path, monkeypatch):
    monkeypatch.setattr(db, "DB_PATH", tmp_path / "test.db")
    db.migrate()


@pytest.fixture
def client():
    return TestClient(app)


@pytest.mark.parametrize("template_name", PRIMARY_PAGES)
def test_primary_pages_use_page_base(template_name):
    html = (TEMPLATE_DIR / template_name).read_text(encoding="utf-8")

    assert "{% call page_base" in html


def test_audio_shell_is_fixed_visible_and_hideable():
    html = (TEMPLATE_DIR / "_macros.html").read_text(encoding="utf-8")

    assert 'id="yanmo-audio-shell"' in html
    assert 'bottom-4 right-4' in html
    assert 'opacity-0 hover:opacity-100' not in html
    assert 'id="yanmo-audio-shell-toggle"' in html
    assert 'id="yanmo-audio-shell-show"' in html
    assert 'data-shell-state="expanded"' in html
    assert "localStorage.getItem('yanmo_audio_shell_hidden')" in html
    assert 'window.toggleYanMoAudioShell' in html


def test_shared_page_shell_does_not_embed_index_only_background_effects():
    html = (TEMPLATE_DIR / "_macros.html").read_text(encoding="utf-8")

    assert 'class="ink-breath"' not in html
    assert 'class="ember-field"' not in html


def test_home_page_renders_index_only_background_effects(client):
    response = client.get("/")
    html = response.text

    assert response.status_code == 200
    assert 'class="ink-breath"' in html
    assert 'class="ember-field"' in html

    index_html = (TEMPLATE_DIR / "index.html").read_text(encoding="utf-8")
    assert 'class="ink-breath"' in index_html
    assert 'class="ember-field"' in index_html


@pytest.mark.parametrize("route", ["/search", "/tracker", "/plan"])
def test_subpages_do_not_render_index_only_background_effects(client, route):
    response = client.get(route)
    html = response.text

    assert response.status_code == 200
    assert 'class="ink-breath"' not in html
    assert 'class="ember-field"' not in html


def test_reader_route_renders_real_pdf_mount_points(client):
    source_id = db.insert_source("__manual__", "Test Book", "通用", 5)

    response = client.get(f"/reader/{source_id}?page=1")

    assert response.status_code == 200
    html = response.text
    assert 'id="page-container"' in html
    assert f'data-source-id="{source_id}"' in html
    assert 'data-page="1"' in html
    assert 'data-page-count="5"' in html
    assert 'id="page-img"' in html
    assert f'/reader/{source_id}/page/1.png' in html
    assert 'id="annotation-svg"' in html
    assert 'id="select-box"' in html
    assert 'id="selected-text-area"' in html
    assert 'id="selected-text-content"' in html
    assert 'id="form-ann-id"' in html
    assert 'id="form-front"' in html
    assert 'id="form-back"' in html
    assert 'id="annotation-list"' in html
    assert 'id="page-jump"' in html
    assert 'Test Book' in html


def test_reader_template_does_not_reference_removed_mock_reader_handlers():
    html = (TEMPLATE_DIR / "reader.html").read_text(encoding="utf-8")

    assert 'id="pdf-canvas"' not in html
    assert 'id="draw-layer"' not in html
    assert 'mockJumpToPage(' not in html
    assert 'undoLastBox()' not in html


def test_reader_template_keeps_pdf_stage_above_decorative_mountains():
    html = (TEMPLATE_DIR / "reader.html").read_text(encoding="utf-8")

    assert 'id="mountain-system-close" class="pointer-events-none absolute inset-0 z-30 overflow-hidden"' in html
    assert 'class="flex-1 flex flex-col relative z-40 overflow-hidden bg-ink-dark/5"' in html


def test_app_import_does_not_emit_startup_deprecation_warning(monkeypatch):
    monkeypatch.delitem(sys.modules, "ui.app", raising=False)

    with warnings.catch_warnings(record=True) as caught:
        warnings.simplefilter("always", DeprecationWarning)
        importlib.import_module("ui.app")

    assert not any("on_event is deprecated" in str(w.message) for w in caught)


def test_rendering_page_does_not_emit_template_response_deprecation_warning(client):
    with warnings.catch_warnings(record=True) as caught:
        warnings.simplefilter("always", DeprecationWarning)
        response = client.get("/")

    assert response.status_code == 200
    assert not any("The `name` is not the first parameter anymore" in str(w.message) for w in caught)
