from __future__ import annotations

import re
from dataclasses import dataclass

CJK_RE = re.compile(r"[\u4e00-\u9fff\u3400-\u4dbf\u3040-\u30ff\uac00-\ud7af]")
ASCII_WORD_RE = re.compile(r"[a-zA-Z0-9_]+")
CJK_RUN_RE = re.compile(r"[\u4e00-\u9fff\u3400-\u4dbf\u3040-\u30ff\uac00-\ud7af]+")
CONTROL_ZERO_WIDTH_RE = re.compile(r"[\x00-\x1f\x7f\u200b-\u200f\ufeff]+")
TOKEN_SPLIT_RE = re.compile(r"[\s,.;:!?()\[\]{}<>/\\|\"'`~@#$%^&*+=，。；：！？（）【】《》、“”‘’·—…]+")

MAX_FTS_QUERY_CHARS = 256
MAX_FTS_PARTS = 16
MAX_FTS_TOTAL_TOKENS = 48


def tokenize_for_fts(text: str) -> str:
    """
    Generate CJK bigrams + unigrams (for 1-char queries) and lowercased ASCII terms
    so SQLite FTS5 unicode61 matches Chinese, Japanese, Korean, and English substrings accurately.
    """
    if not text:
        return ""
    tokens: list[str] = []
    lowered = text.lower()

    for m in ASCII_WORD_RE.finditer(lowered):
        word = m.group(0)
        if word:
            tokens.append(word)

    for m in CJK_RUN_RE.finditer(lowered):
        run = m.group(0)
        n = len(run)
        if n == 1:
            tokens.append(run)
        else:
            for i in range(n - 1):
                tokens.append(run[i : i + 2])
            # Index distinct unigrams for every CJK run so 1-char queries match inside long sentences too
            seen_chars: set[str] = set()
            for ch in run:
                if ch not in seen_chars:
                    seen_chars.add(ch)
                    tokens.append(ch)
    return " ".join(tokens)


def build_fts5_match_query(query: str) -> str:
    """Convert raw user query into a bounded, safe FTS5 MATCH expression immune to syntax/depth DoS."""
    cleaned = CONTROL_ZERO_WIDTH_RE.sub(" ", query or "").strip()[:MAX_FTS_QUERY_CHARS]
    if not cleaned:
        return ""
    parts: list[str] = []
    total_tokens = 0
    for raw_piece in TOKEN_SPLIT_RE.split(cleaned):
        if len(parts) >= MAX_FTS_PARTS or total_tokens >= MAX_FTS_TOTAL_TOKENS:
            break
        piece = raw_piece.strip().lower()
        if not piece:
            continue
        piece_tokens: list[str] = []
        for m in ASCII_WORD_RE.finditer(piece):
            if total_tokens >= MAX_FTS_TOTAL_TOKENS:
                break
            w = m.group(0)[:64]
            if w:
                piece_tokens.append(f'"{w}"')
                total_tokens += 1
        for m in CJK_RUN_RE.finditer(piece):
            if total_tokens >= MAX_FTS_TOTAL_TOKENS:
                break
            run = m.group(0)
            if len(run) == 1:
                piece_tokens.append(f'"{run}"')
                total_tokens += 1
            else:
                for i in range(len(run) - 1):
                    if total_tokens >= MAX_FTS_TOTAL_TOKENS:
                        break
                    piece_tokens.append(f'"{run[i : i + 2]}"')
                    total_tokens += 1
        if piece_tokens:
            parts.append("(" + " AND ".join(piece_tokens) + ")")
    return " AND ".join(parts)


def extract_highlight_terms(query: str) -> list[str]:
    trimmed = CONTROL_ZERO_WIDTH_RE.sub(" ", query or "").strip()[:MAX_FTS_QUERY_CHARS]
    if not trimmed:
        return []
    terms: list[str] = []
    seen: set[str] = set()
    for part in TOKEN_SPLIT_RE.split(trimmed):
        p = part.strip()[:64]
        if not p:
            continue
        key = p.lower()
        if key not in seen:
            seen.add(key)
            terms.append(p)
    return terms[:12]


def extract_snippet(text: str, terms: list[str], max_chars: int = 140) -> str:
    compact = re.sub(r"\s+", " ", (text or "").replace("\n", " ")).strip()
    if not compact:
        return ""
    if len(compact) <= max_chars:
        return compact
    lower_compact = compact.lower()
    for term in terms:
        if not term:
            continue
        idx = lower_compact.find(term.lower())
        if idx >= 0:
            start = max(0, idx - 40)
            end = min(len(compact), idx + len(term) + max_chars - 45)
            prefix = "…" if start > 0 else ""
            suffix = "…" if end < len(compact) else ""
            return f"{prefix}{compact[start:end]}{suffix}"
    return compact[:max_chars] + "…"


@dataclass(frozen=True)
class TextChunk:
    chunk_index: int
    char_start: int
    char_end: int
    text: str


def chunk_text(text: str, chunk_size: int = 500, overlap: int = 80) -> list[TextChunk]:
    """Split long content into overlapping 500-char chunks (matching upstream eadf05b chunking strategy)."""
    cleaned = (text or "").strip()
    if not cleaned:
        return []
    size = max(100, chunk_size)
    safe_overlap = max(0, min(overlap, size // 2))
    if len(cleaned) <= size:
        return [TextChunk(chunk_index=0, char_start=0, char_end=len(cleaned), text=cleaned)]

    chunks: list[TextChunk] = []
    pos = 0
    idx = 0
    n = len(cleaned)
    while pos < n:
        end = min(n, pos + size)
        # Prefer breaking cleanly on sentence/paragraph boundary when near end
        if end < n:
            boundary = max(
                cleaned.rfind("\n", pos + size // 2, end),
                cleaned.rfind("。", pos + size // 2, end),
                cleaned.rfind(". ", pos + size // 2, end),
                cleaned.rfind("！", pos + size // 2, end),
                cleaned.rfind("？", pos + size // 2, end),
            )
            if boundary > pos + size // 2:
                end = boundary + 1
        slice_text = cleaned[pos:end].strip()
        if slice_text:
            chunks.append(TextChunk(chunk_index=idx, char_start=pos, char_end=end, text=slice_text))
            idx += 1
        if end >= n:
            break
        pos = max(pos + 1, end - safe_overlap)
        if idx >= 64:
            # Cap per-document chunks to protect memory/vector store against pathological megabyte pastes
            break
    return chunks
