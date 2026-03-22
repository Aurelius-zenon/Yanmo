from pathlib import Path

import fitz  # PyMuPDF

import core.db as db
from scheduler.scheduler import schedule_new_card


def ingest_pdf(path: str, title: str, subject: str, chapter: str = "未分类") -> int:
    """Parse a PDF, insert source + one card per page chunk, return source_id."""
    p = Path(path)
    if not p.exists():
        raise FileNotFoundError(path)

    doc = fitz.open(path)
    try:
        page_count = doc.page_count

        source_id = db.insert_source(
            path=str(p.resolve()),
            title=title,
            subject=subject,
            page_count=page_count,
        )

        for page_num in range(page_count):
            page = doc[page_num]
            text = (page.get_text() or "").strip()
            if not text:
                continue
            for chunk in _chunk_text(text, size=500):
                card_id = db.insert_card(
                    source_id=source_id,
                    chapter=chapter,
                    card_type="concept",
                    front=f"[p.{page_num + 1}] {chunk[:120]}",
                    back=chunk,
                    page_number=page_num + 1,
                    context_snippet=chunk[:200],
                )
                schedule_new_card(card_id)
    finally:
        doc.close()

    return source_id


def _chunk_text(text: str, size: int) -> list[str]:
    """Split text into chunks of ~size chars at sentence boundaries."""
    chunks, current = [], []
    length = 0
    for line in text.splitlines():
        line = line.strip()
        if not line:
            continue
        current.append(line)
        length += len(line)
        if length >= size:
            chunks.append("\n".join(current))
            current, length = [], 0
    if current:
        chunks.append("\n".join(current))
    return chunks
