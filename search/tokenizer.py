"""Chinese text tokenization for FTS5 search."""

_jieba_available = False
try:
    import jieba
    jieba.setLogLevel(20)  # suppress jieba debug logs
    _jieba_available = True
except ImportError:
    pass


def tokenize(text: str) -> str:
    """Segment Chinese text into space-separated tokens for FTS5.
    Falls back to original text if jieba is not installed."""
    if not _jieba_available or not text:
        return text
    return " ".join(jieba.cut(text))
