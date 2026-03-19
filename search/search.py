import core.db as db
from search.tokenizer import tokenize


def search(query: str, limit: int = 20) -> list[dict]:
    """Full-text search over cards with Chinese tokenization."""
    if not query.strip():
        return []
    tokenized = tokenize(query.strip())
    return db.search_cards(tokenized, limit=limit)
