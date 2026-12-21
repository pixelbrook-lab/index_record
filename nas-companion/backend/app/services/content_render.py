from __future__ import annotations

import difflib
import html
import json
import re
from collections.abc import Callable
from html.parser import HTMLParser
from urllib.parse import quote, urlsplit, urlunsplit

from markdown_it import MarkdownIt

from app.security import is_well_formed_http_url, sanitize_html

KNOWN_CONTENT_FORMATS = frozenset({"plain_text", "html", "markdown", "markdown_math"})

_MD_RENDERER = MarkdownIt("gfm-like", {"html": True, "linkify": False, "breaks": True})

MD_IMAGE_RE = re.compile(r"!\[[^\]]*\]\(\s*<?(https?://[^)\s>]+)>?(?:\s+[\"'][^\"']*[\"'])?\s*\)")
HTML_IMG_SRC_RE = re.compile(r"""<img\b[^>]*?\bsrc\s*=\s*(?:"(https?://[^"]+)"|'(https?://[^']+)')""", re.IGNORECASE)
FENCED_CODE_RE = re.compile(r"(```[\s\S]*?```|~~~[\s\S]*?~~~)")
INLINE_CODE_RE = re.compile(r"(`+[^`]+`+)")
BLOCK_MATH_RE = re.compile(r"\$\$(.+?)\$\$", re.DOTALL)
INLINE_MATH_RE = re.compile(r"(?<!\\)(?<!\$)\$(?!\$)([^$\n]+?)(?<!\\)\$")

# Known primary content rules aligned with Android RecordContentPolicy,
# while gracefully treating unknown future platforms' non-comment items as primary!
_NON_PRIMARY_TYPES = frozenset({"comment", "floor", "reply", "subfloor"})


def is_primary_record(platform: str, record_type: str) -> bool:
    rt = (record_type or "").strip().lower()
    if not rt:
        return True
    if rt in _NON_PRIMARY_TYPES:
        return False
    return True


class _PlainTextExtractor(HTMLParser):
    def __init__(self) -> None:
        super().__init__(convert_charrefs=True)
        self._parts: list[str] = []
        self._skip_depth = 0

    def handle_starttag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        t = tag.lower()
        if t in ("script", "style", "noscript"):
            self._skip_depth += 1
        elif t in ("p", "br", "div", "li", "tr", "h1", "h2", "h3", "h4", "h5", "h6", "blockquote"):
            self._parts.append("\n")

    def handle_endtag(self, tag: str) -> None:
        t = tag.lower()
        if t in ("script", "style", "noscript") and self._skip_depth > 0:
            self._skip_depth -= 1

    def handle_data(self, data: str) -> None:
        if self._skip_depth == 0 and data:
            self._parts.append(data)

    def get_text(self) -> str:
        raw = "".join(self._parts)
        return re.sub(r"\n{3,}", "\n\n", raw).strip()


def html_to_plain_text(raw_html: str) -> str:
    if not raw_html:
        return ""
    extractor = _PlainTextExtractor()
    extractor.feed(raw_html)
    extractor.close()
    return extractor.get_text()


def markdown_to_plain_text(md_text: str) -> str:
    if not md_text:
        return ""
    rendered = _MD_RENDERER.render(md_text)
    return html_to_plain_text(rendered)


def extract_plain_text(content: str, content_format: str) -> str:
    if not content:
        return ""
    fmt = (content_format or "plain_text").strip().lower()
    if fmt == "html":
        return html_to_plain_text(content)
    if fmt in ("markdown", "markdown_math"):
        return markdown_to_plain_text(content)
    return content.strip()


def extract_image_urls(
    content: str,
    content_format: str,
    extra_metadata: str,
    *,
    author_avatar: str = "",
    include_avatar: bool = False,
) -> list[str]:
    """Extract all image URLs matching Android ImageSearchProcessor.extractImageUrls semantics."""
    urls: list[str] = []
    seen: set[str] = set()

    def _add(candidate: str | None) -> None:
        if not candidate or not isinstance(candidate, str):
            return
        u = candidate.strip()
        if is_well_formed_http_url(u) and u not in seen:
            seen.add(u)
            urls.append(u)

    if content:
        for m in MD_IMAGE_RE.finditer(content):
            _add(m.group(1))
        for m in HTML_IMG_SRC_RE.finditer(content):
            _add(m.group(1) or m.group(2))

    if extra_metadata and extra_metadata.strip() not in ("", "{}"):
        try:
            meta = json.loads(extra_metadata)
            if isinstance(meta, dict):
                for key in ("title_image", "message_cover", "cover", "cover_url", "thumbnail"):
                    val = meta.get(key)
                    if isinstance(val, str):
                        _add(val)
                imgs = meta.get("images")
                if isinstance(imgs, list):
                    for item in imgs:
                        if isinstance(item, str):
                            _add(item)
                        elif isinstance(item, dict):
                            _add(item.get("url") or item.get("src") or item.get("original"))
        except Exception:
            pass

    if include_avatar and author_avatar:
        _add(author_avatar)

    return urls


def is_https_upgrade_host(host: str) -> bool:
    h = (host or "").strip().lower()
    return (
        h.endswith(".hdslb.com")
        or h.endswith(".music.126.net")
        or h == "xhscdn.com"
        or h.endswith(".xhscdn.com")
        or h == "ci.xiaohongshu.com"
        or h in ("saraba1st.com", "stage1st.com")
        or h.endswith(".saraba1st.com")
        or h.endswith(".stage1st.com")
    )


def upgrade_platform_image_url(url: str) -> str:
    """Mirror Android PlatformImageInterceptor HTTPS upgrade policy safely (never raises on malformed ports)."""
    cleaned = (url or "").strip()
    if not cleaned:
        return ""
    try:
        parsed = urlsplit(cleaned)
        port = parsed.port
    except ValueError:
        return cleaned
    host = (parsed.hostname or "").lower()
    if parsed.scheme.lower() == "http" and port in (None, 80) and is_https_upgrade_host(host):
        netloc = parsed.netloc
        if netloc.endswith(":80"):
            netloc = netloc[:-3]
        return urlunsplit(("https", netloc, parsed.path, parsed.query, parsed.fragment))
    return cleaned


def url_match_candidates(url: str) -> list[str]:
    """Return deduplicated bidirectional http/https lookup variants for platform CDN URLs."""
    cleaned = (url or "").strip()
    if not cleaned:
        return []
    out: list[str] = [cleaned]
    try:
        parsed = urlsplit(cleaned)
        port = parsed.port
    except ValueError:
        return out
    host = (parsed.hostname or "").lower()
    scheme = (parsed.scheme or "").lower()
    if not host or not is_https_upgrade_host(host):
        return out
    if scheme == "http" and port in (None, 80):
        netloc = parsed.netloc[:-3] if parsed.netloc.endswith(":80") else parsed.netloc
        alt = urlunsplit(("https", netloc, parsed.path, parsed.query, parsed.fragment))
        if alt not in out:
            out.append(alt)
    elif scheme == "https" and port in (None, 443):
        netloc = parsed.netloc[:-4] if parsed.netloc.endswith(":443") else parsed.netloc
        alt = urlunsplit(("http", netloc, parsed.path, parsed.query, parsed.fragment))
        if alt not in out:
            out.append(alt)
    # These two S1 image hosts share canonical forum attachments. Keep signed,
    # transformed, thumbnail and unrelated paths separate.
    if (host in {"img.stage1st.com", "img.saraba1st.com"} and parsed.username is None
            and port is None and not parsed.query and not parsed.fragment
            and re.fullmatch(r"/forum/[0-9]{6}/[0-9]{1,2}/[A-Za-z0-9_-]+\.(?:jpg|jpeg|png|webp|gif)", parsed.path, re.I)):
        other = "img.saraba1st.com" if host == "img.stage1st.com" else "img.stage1st.com"
        out.extend([f"https://{other}{parsed.path}", f"http://{other}{parsed.path}"])
    return out


def is_s1_emoticon_url(url: str) -> bool:
    """Identify Stage1st/Saraba1st smiley URLs so they stay SKIPPED for OCR/vision."""
    cleaned = (url or "").strip()
    if not cleaned:
        return False
    try:
        parsed = urlsplit(cleaned)
    except ValueError:
        return False
    host = (parsed.hostname or "").lower()
    if not (
        host in ("saraba1st.com", "stage1st.com")
        or host.endswith(".saraba1st.com")
        or host.endswith(".stage1st.com")
    ):
        return False
    return "/image/smiley/" in (parsed.path or "").lower()


def default_proxy_url(original_url: str, *, thumb: bool = False) -> str:
    encoded = quote(original_url, safe="")
    return f"/api/v1/media/proxy?url={encoded}&thumb={'1' if thumb else '0'}"


def _protect_math(md_text: str) -> tuple[str, list[tuple[str, str, bool]]]:
    """Extract LaTeX math while leaving fenced/inline code blocks untouched (so `$HOME` in bash stays intact)."""
    code_placeholders: list[tuple[str, str]] = []
    math_placeholders: list[tuple[str, str, bool]] = []

    def _stash_code(m: re.Match[str]) -> str:
        tok = f"\x00CODEBLOCK{len(code_placeholders)}\x00"
        code_placeholders.append((tok, m.group(0)))
        return tok

    def repl_block(m: re.Match[str]) -> str:
        token = f"@@IRNASMATHB{len(math_placeholders)}@@"
        math_placeholders.append((token, m.group(1).strip(), True))
        return f"\n\n{token}\n\n"

    def repl_inline(m: re.Match[str]) -> str:
        token = f"@@IRNASMATHI{len(math_placeholders)}@@"
        math_placeholders.append((token, m.group(1).strip(), False))
        return token

    masked = FENCED_CODE_RE.sub(_stash_code, md_text)
    masked = INLINE_CODE_RE.sub(_stash_code, masked)
    masked = BLOCK_MATH_RE.sub(repl_block, masked)
    masked = INLINE_MATH_RE.sub(repl_inline, masked)
    for tok, original in reversed(code_placeholders):
        masked = masked.replace(tok, original)
    return masked, math_placeholders


def _restore_math(safe_html: str, placeholders: list[tuple[str, str, bool]]) -> str:
    result = safe_html
    for token, expr, is_block in placeholders:
        escaped_expr = html.escape(expr, quote=True)
        if is_block:
            replacement = f'<div class="math-block"><code class="language-math">{escaped_expr}</code></div>'
        else:
            replacement = f'<span class="math-inline"><code class="language-math">{escaped_expr}</code></span>'
        result = result.replace(token, replacement)
    return result


def render_safe_html(
    content: str,
    content_format: str,
    *,
    image_url_rewriter: Callable[[str], str] | None = None,
) -> str:
    """Render any of the 4 supported wire formats into strictly sanitized, proxy-only HTML."""
    rewriter = image_url_rewriter or (lambda u: default_proxy_url(u, thumb=False))
    if not content:
        return ""
    fmt = (content_format or "plain_text").strip().lower()
    if fmt == "plain_text":
        paragraphs = [p.strip() for p in re.split(r"\n{2,}", content.replace("\r\n", "\n")) if p.strip()]
        if not paragraphs:
            return ""
        raw_html = "".join(
            "<p>" + html.escape(p, quote=False).replace("\n", "<br>") + "</p>"
            for p in paragraphs
        )
        return sanitize_html(raw_html, image_url_rewriter=rewriter)

    if fmt == "html":
        return sanitize_html(content, image_url_rewriter=rewriter)

    if fmt == "markdown_math":
        protected, placeholders = _protect_math(content)
        rendered = _MD_RENDERER.render(protected)
        cleaned = sanitize_html(rendered, image_url_rewriter=rewriter)
        return _restore_math(cleaned, placeholders)

    # markdown
    rendered = _MD_RENDERER.render(content)
    return sanitize_html(rendered, image_url_rewriter=rewriter)


def render_clean_markdown(record: dict) -> str:
    """Export a single record as clean, readable Markdown with YAML-like header."""
    title = (record.get("title") or "").strip() or "无标题记录"
    platform = record.get("platform") or "unknown"
    record_type = record.get("record_type") or record.get("recordType") or ""
    author = (record.get("author_name") or record.get("authorName") or "").strip() or "作者未知"
    source_url = (record.get("source_url") or record.get("sourceUrl") or "").strip()
    fmt = (record.get("content_format") or record.get("contentFormat") or "plain_text").strip().lower()
    content = record.get("content") or ""

    body = html_to_plain_text(content) if fmt == "html" else content
    lines = [
        f"# {title}",
        "",
        f"- 平台：{platform} ({record_type})",
        f"- 作者：{author}",
    ]
    if source_url:
        lines.append(f"- 原链接：{source_url}")
    lines.extend(["", "---", "", body.strip(), ""])
    return "\n".join(lines)


def compute_text_diff(old_text: str, new_text: str, *, max_lines: int = 2000) -> dict:
    """Compute bounded line-level diff hunks between two snapshot versions."""
    old_lines = (old_text or "").splitlines()[:max_lines]
    new_lines = (new_text or "").splitlines()[:max_lines]
    matcher = difflib.SequenceMatcher(a=old_lines, b=new_lines, autojunk=False)
    ops: list[dict] = []
    added = 0
    removed = 0
    for tag, i1, i2, j1, j2 in matcher.get_opcodes():
        if tag == "equal":
            for line in old_lines[i1:i2]:
                ops.append({"type": "equal", "old": line, "new": line})
        elif tag == "delete":
            for line in old_lines[i1:i2]:
                removed += 1
                ops.append({"type": "delete", "old": line, "new": ""})
        elif tag == "insert":
            for line in new_lines[j1:j2]:
                added += 1
                ops.append({"type": "insert", "old": "", "new": line})
        elif tag == "replace":
            left = old_lines[i1:i2]
            right = new_lines[j1:j2]
            removed += len(left)
            added += len(right)
            max_len = max(len(left), len(right))
            for k in range(max_len):
                ops.append(
                    {
                        "type": "replace",
                        "old": left[k] if k < len(left) else "",
                        "new": right[k] if k < len(right) else "",
                    }
                )
    return {
        "added_lines": added,
        "removed_lines": removed,
        "changed": added > 0 or removed > 0,
        "lines": ops,
    }
