"""PDF page rendering — pure functions, no DB access."""

from pathlib import Path

import fitz  # PyMuPDF


CACHE_DIR = Path("data/cache")


def render_page(pdf_path: str, page_num: int, dpi: int = 150,
                source_id: int | None = None) -> bytes:
    """Render a PDF page to PNG bytes. Uses file cache when source_id given."""
    if source_id is not None:
        cached = _cache_path(source_id, page_num)
        if cached.exists():
            return cached.read_bytes()

    doc = fitz.open(pdf_path)
    page = doc[page_num - 1]  # 1-indexed
    mat = fitz.Matrix(dpi / 72, dpi / 72)
    pix = page.get_pixmap(matrix=mat)
    png = pix.tobytes("png")
    doc.close()

    if source_id is not None:
        cached = _cache_path(source_id, page_num)
        cached.parent.mkdir(parents=True, exist_ok=True)
        cached.write_bytes(png)

    return png


def get_word_boxes(pdf_path: str, page_num: int) -> list[dict]:
    """Return word bounding boxes as normalized 0.0-1.0 coordinates."""
    doc = fitz.open(pdf_path)
    page = doc[page_num - 1]
    w, h = page.rect.width, page.rect.height
    words = page.get_text("words")  # (x0, y0, x1, y1, word, block, line, word_n)
    doc.close()
    return [
        {"x0": x0 / w, "y0": y0 / h, "x1": x1 / w, "y1": y1 / h, "text": word}
        for x0, y0, x1, y1, word, *_ in words
    ]


def extract_rect_text(pdf_path: str, page_num: int,
                      x0: float, y0: float, x1: float, y1: float) -> str:
    """Extract text within a normalized rectangle (0.0-1.0 coords)."""
    doc = fitz.open(pdf_path)
    page = doc[page_num - 1]
    w, h = page.rect.width, page.rect.height
    rect = fitz.Rect(x0 * w, y0 * h, x1 * w, y1 * h)
    text = page.get_text("text", clip=rect).strip()
    doc.close()
    return text


def get_toc(pdf_path: str) -> list[dict]:
    """Return PDF table of contents as flat list."""
    doc = fitz.open(pdf_path)
    toc = doc.get_toc()  # [[level, title, page], ...]
    doc.close()
    return [{"level": lvl, "title": title, "page": pg} for lvl, title, pg in toc]


def get_page_count(pdf_path: str) -> int:
    doc = fitz.open(pdf_path)
    count = doc.page_count
    doc.close()
    return count


def _cache_path(source_id: int, page_num: int) -> Path:
    return CACHE_DIR / str(source_id) / f"{page_num}.png"