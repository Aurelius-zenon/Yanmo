"""PDF ingestion — metadata + structured parse (ODL preferred, PyMuPDF fallback)."""

import json
import logging
import shutil
import tempfile
from pathlib import Path

import fitz  # PyMuPDF — still needed for page_count and fallback text extraction

import core.db as db
from ingest.cache import build_cache_payload, write_odl_cache

log = logging.getLogger(__name__)

# ── ODL availability detection ───────────────────────────────────────────────

_odl_available = False
try:
    import opendataloader_pdf
    _odl_available = True
except ImportError:
    pass


def _check_java() -> bool:
    return shutil.which("java") is not None


# ── Public API ───────────────────────────────────────────────────────────────

def ingest_pdf(path: str, title: str, subject: str, chapter: str = "未分类") -> int:
    """Import a PDF: write source metadata + structured parse cache.

    No cards are created — card creation is a deliberate user action
    in the reader ("结丹入匣").
    """
    p = Path(path)
    if not p.exists():
        raise FileNotFoundError(path)

    doc = fitz.open(path)
    try:
        page_count = doc.page_count
    finally:
        doc.close()

    # Store path relative to data/ directory
    try:
        rel_path = str(p.resolve().relative_to(Path("data").resolve()))
    except ValueError:
        # File not under data/ (e.g. tests with tmp_path) — store as-is
        rel_path = str(p)

    source_id = db.insert_source(
        path=rel_path,
        title=title,
        subject=subject,
        page_count=page_count,
    )

    # Structured parse → cache
    if _odl_available and _check_java():
        elements = _parse_with_odl(str(p.resolve()))
        parser = "odl"
    else:
        elements = _parse_with_pymupdf(str(p.resolve()))
        parser = "pymupdf"
        if _odl_available and not _check_java():
            log.warning("ODL installed but Java not found on PATH — using PyMuPDF fallback")

    data = build_cache_payload(source_id, page_count, parser, elements)
    write_odl_cache(source_id, data)

    return source_id


# ── ODL parser ───────────────────────────────────────────────────────────────

def _parse_with_odl(pdf_path: str) -> list[dict]:
    """Run OpenDataLoader, read output JSON, return normalized elements."""
    tmpdir = tempfile.mkdtemp(prefix="yanmo_odl_")
    try:
        opendataloader_pdf.convert(
            input_path=pdf_path,
            output_dir=tmpdir,
            format="json",
        )
        # ODL writes <stem>.json next to the output_dir
        json_files = list(Path(tmpdir).glob("*.json"))
        if not json_files:
            log.warning("ODL produced no JSON output — falling back to PyMuPDF")
            return _parse_with_pymupdf(pdf_path)

        raw = json.loads(json_files[0].read_text(encoding="utf-8"))
        return _normalize_odl_elements(raw.get("kids", []))
    except Exception:
        log.exception("ODL parsing failed — falling back to PyMuPDF")
        return _parse_with_pymupdf(pdf_path)
    finally:
        try:
            shutil.rmtree(tmpdir)
        except OSError:
            pass  # Windows may hold file locks briefly


def _normalize_odl_elements(kids: list[dict]) -> list[dict]:
    """Flatten ODL's nested kids tree into our flat element list."""
    elements: list[dict] = []
    for kid in kids:
        el_type = kid.get("type", "paragraph")
        page = kid.get("page number", 0)
        bbox = kid.get("bounding box")
        content = kid.get("content", "")

        # For container types (table, list), collect nested text
        nested_kids = kid.get("kids", [])
        meta: dict = {}

        if el_type == "table" and nested_kids:
            meta["structure"] = nested_kids
            content = content or _flatten_table_text(nested_kids)

        if el_type == "list" and nested_kids:
            content = content or "\n".join(
                c.get("content", "") for c in nested_kids if c.get("content")
            )

        if not content:
            # Recurse into nested kids for content
            if nested_kids:
                elements.extend(_normalize_odl_elements(nested_kids))
            continue

        elements.append({
            "type": el_type,
            "page": page,
            "content": content.strip(),
            "bbox": bbox,
            "meta": meta,
        })
    return elements


def _flatten_table_text(kids: list[dict]) -> str:
    """Extract readable text from ODL table structure."""
    texts = []
    for kid in kids:
        if kid.get("content"):
            texts.append(kid["content"])
        if kid.get("kids"):
            texts.append(_flatten_table_text(kid["kids"]))
    return " | ".join(t for t in texts if t)


# ── PyMuPDF fallback ─────────────────────────────────────────────────────────

def _parse_with_pymupdf(pdf_path: str) -> list[dict]:
    """Fallback: extract plain text per page as paragraph elements."""
    elements: list[dict] = []
    doc = fitz.open(pdf_path)
    try:
        for page_num in range(doc.page_count):
            page = doc[page_num]
            text = (page.get_text() or "").strip()
            if not text:
                continue
            for chunk in _chunk_text(text, size=500):
                elements.append({
                    "type": "paragraph",
                    "page": page_num + 1,
                    "content": chunk,
                    "bbox": None,
                    "meta": {},
                })
    finally:
        doc.close()
    return elements


def _chunk_text(text: str, size: int) -> list[str]:
    """Split text into chunks of ~size chars at line boundaries."""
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
