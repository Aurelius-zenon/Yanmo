"""PDF page rendering — pure functions, no DB access."""

from contextlib import contextmanager
from pathlib import Path
from typing import Generator

import fitz  # PyMuPDF


CACHE_DIR = Path("data/cache")


@contextmanager
def _open_pdf(pdf_path: str) -> Generator[fitz.Document, None, None]:
    doc = fitz.open(pdf_path)
    try:
        yield doc
    finally:
        doc.close()


def render_page(pdf_path: str, page_num: int, dpi: int = 150,
                source_id: int | None = None) -> bytes:
    """Render a PDF page to PNG bytes. Uses file cache when source_id given."""
    if source_id is not None:
        cached = _cache_path(source_id, page_num)
        if cached.exists():
            return cached.read_bytes()

    with _open_pdf(pdf_path) as doc:
        page = doc[page_num - 1]  # 1-indexed
        mat = fitz.Matrix(dpi / 72, dpi / 72)
        pix = page.get_pixmap(matrix=mat)
        png = pix.tobytes("png")

    if source_id is not None:
        cached = _cache_path(source_id, page_num)
        cached.parent.mkdir(parents=True, exist_ok=True)
        cached.write_bytes(png)

    return png


def get_word_boxes(pdf_path: str, page_num: int) -> list[dict]:
    """Return word bounding boxes as normalized 0.0-1.0 coordinates."""
    with _open_pdf(pdf_path) as doc:
        page = doc[page_num - 1]
        w, h = page.rect.width, page.rect.height
        words = page.get_text("words")
    return [
        {"x0": x0 / w, "y0": y0 / h, "x1": x1 / w, "y1": y1 / h, "text": word}
        for x0, y0, x1, y1, word, *_ in words
    ]


def extract_rect_text(pdf_path: str, page_num: int,
                      x0: float, y0: float, x1: float, y1: float) -> str:
    """Extract text within a normalized rectangle (0.0-1.0 coords)."""
    with _open_pdf(pdf_path) as doc:
        page = doc[page_num - 1]
        w, h = page.rect.width, page.rect.height
        rect = fitz.Rect(x0 * w, y0 * h, x1 * w, y1 * h)
        return page.get_text("text", clip=rect).strip()


def get_toc(pdf_path: str) -> list[dict]:
    """Return PDF table of contents as flat list."""
    with _open_pdf(pdf_path) as doc:
        toc = doc.get_toc()
    return [{"level": lvl, "title": title, "page": pg} for lvl, title, pg in toc]


def get_page_count(pdf_path: str) -> int:
    with _open_pdf(pdf_path) as doc:
        return doc.page_count


def _cache_path(source_id: int, page_num: int) -> Path:
    return CACHE_DIR / str(source_id) / f"{page_num}.png"