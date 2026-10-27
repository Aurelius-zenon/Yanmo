"""Markdown note ingestion for Obsidian/Typora."""
from pathlib import Path
import re

import core.db as db
from scheduler.scheduler import schedule_new_card


def ingest_markdown(path: str, title: str, subject: str, chapter: str = "未分类") -> int:
    """Parse a Markdown file, extract cards, return source_id.

    Supports:
    - `front :: back` syntax for explicit cards
    - Frontmatter YAML (optional, for metadata)
    - Wikilinks [[...]] (preserved as-is in content)
    """
    p = Path(path)
    if not p.exists():
        raise FileNotFoundError(path)

    text = p.read_text(encoding="utf-8")

    # Strip frontmatter if present
    text = _strip_frontmatter(text)

    # Create source (page_count = 1 for markdown files)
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
        page_count=1,
    )

    # Extract cards using :: syntax
    cards = _extract_cards(text)

    if not cards:
        # No explicit cards found, treat whole file as one concept card
        card_id = db.insert_card(
            source_id=source_id,
            chapter=chapter,
            card_type="concept",
            front=title,
            back=text[:500],
            context_snippet=text[:200],
        )
        schedule_new_card(card_id)
    else:
        for front, back in cards:
            card_id = db.insert_card(
                source_id=source_id,
                chapter=chapter,
                card_type="concept",
                front=front,
                back=back,
                context_snippet=back[:200],
            )
            schedule_new_card(card_id)

    return source_id


def _strip_frontmatter(text: str) -> str:
    """Remove YAML frontmatter if present."""
    if text.startswith("---"):
        parts = text.split("---", 2)
        if len(parts) >= 3:
            return parts[2].strip()
    return text


def _extract_cards(text: str) -> list[tuple[str, str]]:
    """Extract cards using `front :: back` syntax.

    Supports both inline and multiline:
    - Single line: `What is X? :: X is Y`
    - Multiline: `What is X? :: X is Y\\nMore details`
    """
    cards = []

    # Pattern: anything before :: is front, anything after is back
    # Supports multiline by matching until next :: or end of paragraph
    pattern = r"(.+?)\s*::\s*(.+?)(?=\n\n|\n.+?::|$)"

    for match in re.finditer(pattern, text, re.DOTALL):
        front = match.group(1).strip()
        back = match.group(2).strip()

        # Clean up markdown formatting for front (keep it short)
        front = _clean_markdown(front)[:200]
        back = _clean_markdown(back)

        if front and back:
            cards.append((front, back))

    return cards


def _clean_markdown(text: str) -> str:
    """Remove markdown syntax for cleaner card text."""
    # Remove headers
    text = re.sub(r"^#+\s+", "", text, flags=re.MULTILINE)
    # Remove bold/italic
    text = re.sub(r"\*\*(.+?)\*\*", r"\1", text)
    text = re.sub(r"\*(.+?)\*", r"\1", text)
    # Keep wikilinks as-is (they're useful context)
    return text.strip()
