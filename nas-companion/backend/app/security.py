from __future__ import annotations

import hashlib
import hmac
import ipaddress
import posixpath
import re
import secrets
import socket
import threading
import time
import zipfile
from collections.abc import Callable
from html import escape as html_escape
from html.parser import HTMLParser
from pathlib import Path
from urllib.parse import SplitResult, urljoin, urlsplit

import httpx
from argon2 import PasswordHasher, Type
from argon2.exceptions import InvalidHashError, VerificationError, VerifyMismatchError

_PASSWORD_HASHER = PasswordHasher(
    time_cost=2,
    memory_cost=65536,
    parallelism=2,
    hash_len=32,
    salt_len=16,
    type=Type.ID,
)

SHA256_HEX_RE = re.compile(r"^[0-9a-f]{64}$")
SAFE_LOCAL_MEDIA_PATH_RE = re.compile(r"^/api/v1/media/(?:[0-9a-f]{64}|proxy)$")
ALLOWED_MEDIA_EXTS = frozenset({"jpg", "jpeg", "png", "webp", "gif", "avif"})
ALLOWED_LINK_SCHEMES = frozenset({"http", "https", "mailto"})
MAX_HTTP_URL_LENGTH = 4096

CLOUD_METADATA_NETWORKS = (
    ipaddress.ip_network("169.254.0.0/16"),
    ipaddress.ip_network("fd00:ec2::/32"),
)
CGNAT_NETWORK = ipaddress.ip_network("100.64.0.0/10")
TRANSPARENT_PROXY_FAKEIP_NETWORK = ipaddress.ip_network("198.18.0.0/15")


class SecurityError(ValueError):
    """Raised when a security invariant (SSRF, traversal, zip bomb, etc.) is violated."""


def hash_password(password: str) -> str:
    if len(password) < 8:
        raise ValueError("口令长度至少需要 8 个字符")
    return _PASSWORD_HASHER.hash(password)


def verify_password(password_hash: str, password: str) -> bool:
    if not password_hash or not password:
        return False
    try:
        return bool(_PASSWORD_HASHER.verify(password_hash, password))
    except (VerifyMismatchError, VerificationError, InvalidHashError):
        return False


def generate_session_token() -> str:
    return secrets.token_urlsafe(32)


def generate_bearer_token() -> str:
    return f"irnas_{secrets.token_urlsafe(32)}"


def hash_token(token: str) -> str:
    return hashlib.sha256(token.encode("utf-8")).hexdigest()


def constant_time_equals(a: str, b: str) -> bool:
    return hmac.compare_digest(a.encode("utf-8"), b.encode("utf-8"))


class LoginRateLimiter:
    """Exponential backoff per client IP after repeated authentication failures."""

    def __init__(
        self,
        max_failures: int = 5,
        base_lockout_seconds: int = 30,
        max_lockout_seconds: int = 1800,
        max_entries: int = 10000,
    ):
        self.max_failures = max_failures
        self.base_lockout_seconds = base_lockout_seconds
        self.max_lockout_seconds = max_lockout_seconds
        self.max_entries = max_entries
        self._lock = threading.Lock()
        self._state: dict[str, tuple[int, float, float]] = {}

    def _evict_if_needed(self, ts: float) -> None:
        if len(self._state) < self.max_entries:
            return
        stale_cutoff = ts - self.max_lockout_seconds * 2
        stale_keys = [k for k, (_, locked_until, last_seen) in self._state.items() if locked_until <= ts and last_seen < stale_cutoff]
        for k in stale_keys:
            self._state.pop(k, None)
        if len(self._state) >= self.max_entries:
            oldest = sorted(self._state.items(), key=lambda kv: kv[1][2])[: len(self._state) // 4 + 1]
            for k, _ in oldest:
                self._state.pop(k, None)

    def check_locked(self, client_key: str, now: float | None = None) -> int:
        ts = time.monotonic() if now is None else now
        with self._lock:
            entry = self._state.get(client_key)
            if entry is None:
                return 0
            _, locked_until, _ = entry
            if locked_until > ts:
                return int(locked_until - ts) + 1
            return 0

    def record_failure(self, client_key: str, now: float | None = None) -> int:
        ts = time.monotonic() if now is None else now
        with self._lock:
            self._evict_if_needed(ts)
            entry = self._state.get(client_key)
            failures = entry[0] if entry else 0
            failures += 1
            locked_until = 0.0
            retry_after = 0
            if failures >= self.max_failures:
                exponent = failures - self.max_failures
                delay = min(self.max_lockout_seconds, self.base_lockout_seconds * (2**exponent))
                locked_until = ts + delay
                retry_after = int(delay)
            self._state[client_key] = (failures, locked_until, ts)
            return retry_after

    def record_success(self, client_key: str) -> None:
        with self._lock:
            self._state.pop(client_key, None)


def _normalize_ip(addr: str) -> ipaddress.IPv4Address | ipaddress.IPv6Address:
    ip = ipaddress.ip_address(addr.split("%", 1)[0])
    if isinstance(ip, ipaddress.IPv6Address) and ip.ipv4_mapped is not None:
        return ip.ipv4_mapped
    return ip


def is_forbidden_public_ip(addr: str) -> bool:
    ip = _normalize_ip(addr)
    if (
        ip.is_private
        or ip.is_loopback
        or ip.is_link_local
        or ip.is_multicast
        or ip.is_reserved
        or ip.is_unspecified
    ):
        return True
    if isinstance(ip, ipaddress.IPv4Address) and ip in CGNAT_NETWORK:
        return True
    for net in CLOUD_METADATA_NETWORKS:
        if ip.version == net.version and ip in net:
            return True
    return False


def is_transparent_proxy_fakeip(addr: str) -> bool:
    ip = _normalize_ip(addr)
    return isinstance(ip, ipaddress.IPv4Address) and ip in TRANSPARENT_PROXY_FAKEIP_NETWORK


def is_cloud_metadata_ip(addr: str) -> bool:
    ip = _normalize_ip(addr)
    for net in CLOUD_METADATA_NETWORKS:
        if ip.version == net.version and ip in net:
            return True
    return False


def _resolve_host_ips(hostname: str, port: int) -> list[str]:
    try:
        ip = _normalize_ip(hostname)
        return [str(ip)]
    except ValueError:
        pass
    try:
        infos = socket.getaddrinfo(hostname, port, type=socket.SOCK_STREAM)
    except socket.gaierror as exc:
        raise SecurityError(f"DNS 解析失败: {hostname}") from exc
    ips: list[str] = []
    seen: set[str] = set()
    for info in infos:
        ip_str = info[4][0]
        if ip_str not in seen:
            seen.add(ip_str)
            ips.append(ip_str)
    if not ips:
        raise SecurityError(f"未解析到任何目标 IP: {hostname}")
    return ips


def safe_url_port(parsed: SplitResult, *, default_port: int | None = None) -> int | None:
    """Safely extract port from urllib.parse.SplitResult; raises SecurityError on malformed ports."""
    try:
        port = parsed.port
    except ValueError as exc:
        raise SecurityError(f"URL 端口无效: {exc}") from exc
    if port is None:
        return default_port
    if port < 1 or port > 65535:
        raise SecurityError("URL 端口无效")
    return port


def is_well_formed_http_url(url: str, *, max_length: int = MAX_HTTP_URL_LENGTH) -> bool:
    """Fast syntactic validation for http/https URLs (rejects malformed ports like http://data:image/...)."""
    cleaned = (url or "").strip()
    if not cleaned or len(cleaned) > max_length:
        return False
    if any(ord(c) < 32 or ord(c) == 127 for c in cleaned):
        return False
    try:
        parsed = urlsplit(cleaned)
        scheme = (parsed.scheme or "").lower()
        if scheme not in ("http", "https"):
            return False
        hostname = (parsed.hostname or "").strip().lower()
        if not hostname:
            return False
        port = parsed.port
        if port is not None and (port < 1 or port > 65535):
            return False
        return True
    except ValueError:
        return False


def validate_outbound_url(
    url: str,
    *,
    resolver: Callable[[str, int], list[str]] | None = None,
    allow_transparent_fakeip: bool = True,
) -> str:
    """Strict SSRF guard for media fetching & proxy: public http/https only, zero private/loopback/metadata IPs."""
    cleaned = (url or "").strip()
    if not cleaned or len(cleaned) > MAX_HTTP_URL_LENGTH or any(ord(c) < 32 or ord(c) == 127 for c in cleaned):
        raise SecurityError("URL 包含非法控制字符、超长或为空")
    try:
        parsed = urlsplit(cleaned)
    except ValueError as exc:
        raise SecurityError(f"URL 语法无效: {exc}") from exc
    scheme = parsed.scheme.lower()
    if scheme not in ("http", "https"):
        raise SecurityError(f"仅允许 http/https 协议，拒绝: {scheme or 'unknown'}")
    if parsed.username or parsed.password:
        raise SecurityError("拒绝包含认证凭据的 URL")
    hostname = (parsed.hostname or "").strip().lower()
    if not hostname:
        raise SecurityError("URL 缺少主机名")
    if hostname in ("localhost", "localhost.localdomain") or hostname.endswith(".local") or hostname.endswith(".internal"):
        raise SecurityError(f"禁止访问本地或内网保留域名: {hostname}")
    port = safe_url_port(parsed, default_port=(443 if scheme == "https" else 80))
    assert port is not None

    is_literal_ip = False
    if _parse_obfuscated_ipv4(hostname) is not None:
        is_literal_ip = True
    else:
        try:
            _normalize_ip(hostname)
            is_literal_ip = True
        except ValueError:
            is_literal_ip = False

    ips = (resolver or _resolve_host_ips)(hostname, port)
    for ip_str in ips:
        if is_forbidden_public_ip(ip_str):
            if (
                allow_transparent_fakeip
                and not is_literal_ip
                and "." in hostname
                and is_transparent_proxy_fakeip(ip_str)
            ):
                continue
            raise SecurityError(f"SSRF 拦截：拒绝访问内网/回环/元数据地址 ({hostname} -> {ip_str})")
    return cleaned


def validate_model_endpoint_url(
    url: str,
    *,
    resolver: Callable[[str, int], list[str]] | None = None,
) -> str:
    """Endpoint validator for local/LAN/cloud LLM & Embedding APIs (blocks non-HTTP & cloud IMDS metadata)."""
    cleaned = (url or "").strip()
    if not cleaned or len(cleaned) > MAX_HTTP_URL_LENGTH or any(ord(c) < 32 or ord(c) == 127 for c in cleaned):
        raise SecurityError("模型端点 URL 无效")
    try:
        parsed = urlsplit(cleaned)
    except ValueError as exc:
        raise SecurityError(f"模型端点 URL 语法无效: {exc}") from exc
    scheme = parsed.scheme.lower()
    if scheme not in ("http", "https"):
        raise SecurityError(f"模型端点仅支持 http/https，拒绝: {scheme or 'unknown'}")
    hostname = (parsed.hostname or "").strip().lower()
    if not hostname:
        raise SecurityError("模型端点缺少主机名")
    port = safe_url_port(parsed, default_port=(443 if scheme == "https" else 80))
    assert port is not None
    try:
        ips = (resolver or _resolve_host_ips)(hostname, port)
    except SecurityError:
        # Allow deferred DNS resolution for docker hostnames while still blocking literal IMDS IPs
        ips = []
    for ip_str in ips:
        if is_cloud_metadata_ip(ip_str):
            raise SecurityError(f"拒绝访问云元数据地址: {ip_str}")
    return cleaned.rstrip("/")


def _parse_obfuscated_ipv4(hostname: str) -> str | None:
    """Detect decimal/hex/octal/shorthand IPv4 encodings (e.g. 2130706433, 0x7f000001, 127.1, 0177.0.0.1)."""
    clean = hostname.strip().lower().rstrip(".")
    if not clean:
        return None
    parts = clean.split(".")
    if len(parts) > 4:
        return None
    try:
        vals: list[int] = []
        for part in parts:
            if not part:
                return None
            if part.startswith("0x"):
                vals.append(int(part, 16))
            elif part.startswith("0") and len(part) > 1 and all(c in "01234567" for c in part):
                vals.append(int(part, 8))
            elif part.isdigit():
                vals.append(int(part, 10))
            else:
                return None
    except ValueError:
        return None

    if len(vals) == 1:
        num = vals[0]
        if 0 <= num <= 0xFFFFFFFF:
            return str(ipaddress.IPv4Address(num))
        return None
    if len(vals) == 2:
        if 0 <= vals[0] <= 0xFF and 0 <= vals[1] <= 0xFFFFFF:
            return str(ipaddress.IPv4Address((vals[0] << 24) | vals[1]))
        return None
    if len(vals) == 3:
        if 0 <= vals[0] <= 0xFF and 0 <= vals[1] <= 0xFF and 0 <= vals[2] <= 0xFFFF:
            return str(ipaddress.IPv4Address((vals[0] << 24) | (vals[1] << 16) | vals[2]))
        return None
    if all(0 <= v <= 0xFF for v in vals):
        return str(ipaddress.IPv4Address((vals[0] << 24) | (vals[1] << 16) | (vals[2] << 8) | vals[3]))
    return None


def validate_proxy_url(url: str) -> str:
    """Validate optional outbound HTTP/SOCKS proxy URL configured by admin."""
    cleaned = (url or "").strip()
    if not cleaned:
        return ""
    if len(cleaned) > MAX_HTTP_URL_LENGTH or any(ord(c) < 32 or ord(c) == 127 for c in cleaned):
        raise SecurityError("代理地址包含非法控制字符或超长")
    try:
        parsed = urlsplit(cleaned)
    except ValueError as exc:
        raise SecurityError(f"代理地址语法无效: {exc}") from exc
    scheme = parsed.scheme.lower()
    if scheme not in ("http", "https", "socks5", "socks5h"):
        raise SecurityError(f"代理地址仅支持 http/https/socks5/socks5h，拒绝: {scheme or 'unknown'}")
    hostname = (parsed.hostname or "").strip().lower()
    if not hostname:
        raise SecurityError("代理地址缺少主机名")
    safe_url_port(parsed)
    try:
        if is_cloud_metadata_ip(hostname):
            raise SecurityError(f"代理地址拒绝指向云元数据 IP: {hostname}")
    except ValueError:
        pass
    return cleaned


def _validate_proxied_url_strict(url: str) -> str:
    """Strict syntax & IP-obfuscation guard for URLs routed through an explicit LAN proxy."""
    cleaned = (url or "").strip()
    if not cleaned or len(cleaned) > MAX_HTTP_URL_LENGTH or any(ord(c) < 32 or ord(c) == 127 for c in cleaned):
        raise SecurityError("URL 包含非法控制字符、超长或为空")
    try:
        parsed = urlsplit(cleaned)
    except ValueError as exc:
        raise SecurityError(f"URL 语法无效: {exc}") from exc
    scheme = parsed.scheme.lower()
    if scheme not in ("http", "https"):
        raise SecurityError(f"代理抓图仅允许 http/https 协议，拒绝: {scheme or 'unknown'}")
    if parsed.username or parsed.password:
        raise SecurityError("代理抓图拒绝包含认证凭据的 URL")
    host = (parsed.hostname or "").strip().lower().rstrip(".")
    if not host:
        raise SecurityError("代理抓图 URL 缺少主机名")
    # Block literal IPs (including IPv6 and obfuscated decimal/hex/octal/shorthand IPv4)
    obf_ipv4 = _parse_obfuscated_ipv4(host)
    if obf_ipv4 is not None:
        if is_forbidden_public_ip(obf_ipv4):
            raise SecurityError(f"SSRF 拦截：拒绝通过代理访问内网/回环 IP ({host} -> {obf_ipv4})")
    try:
        if is_forbidden_public_ip(host):
            raise SecurityError(f"SSRF 拦截：拒绝通过代理访问私网 IP ({host})")
    except ValueError:
        pass
    reserved_suffixes = (".local", ".internal", ".lan", ".home", ".arpa", ".localhost")
    if host in ("localhost", "localhost.localdomain") or "." not in host or host.endswith(reserved_suffixes):
        raise SecurityError(f"SSRF 拦截：拒绝通过代理访问保留或单标签内网域名 ({host})")
    safe_url_port(parsed, default_port=(443 if scheme == "https" else 80))
    return cleaned


async def safe_stream_get(
    client: httpx.AsyncClient,
    url: str,
    *,
    headers: dict[str, str] | None = None,
    max_redirects: int = 5,
    max_bytes: int = 20 * 1024 * 1024,
    resolver: Callable[[str, int], list[str]] | None = None,
    skip_ssrf_dns_for_proxy: bool = False,
    proxy_host_allowlist: list[str] | None = None,
) -> tuple[int, dict[str, str], bytes, str]:
    """
    Fetch an external URL with per-hop SSRF validation on every 30x redirect
    and strict streaming size ceiling to prevent OOM and SSRF redirect bypasses.
    """
    current_url = url
    norm_allowlist = [d.strip().lower().lstrip(".") for d in (proxy_host_allowlist or []) if d.strip()]

    def _host_in_proxy_allowlist(target_url: str) -> bool:
        if not norm_allowlist:
            return True
        h = (urlsplit(target_url).hostname or "").strip().lower().rstrip(".")
        return any(h == d or h.endswith(f".{d}") for d in norm_allowlist)

    for _ in range(max_redirects + 1):
        if skip_ssrf_dns_for_proxy:
            _validate_proxied_url_strict(current_url)
            if not _host_in_proxy_allowlist(current_url):
                # Redirect left the explicit proxy domain allowlist: enforce full public DNS SSRF validation
                validate_outbound_url(current_url, resolver=resolver)
        else:
            validate_outbound_url(current_url, resolver=resolver)

        async with client.stream("GET", current_url, headers=headers, follow_redirects=False) as resp:
            if resp.status_code in (301, 302, 303, 307, 308):
                location = resp.headers.get("location")
                if not location:
                    return resp.status_code, dict(resp.headers), b"", current_url
                current_url = urljoin(current_url, location.strip())
                continue

            content_length = resp.headers.get("content-length")
            if content_length and content_length.isdigit() and int(content_length) > max_bytes:
                raise SecurityError(f"响应体积超出上限 ({content_length} > {max_bytes})")

            buf = bytearray()
            async for chunk in resp.aiter_bytes(chunk_size=65536):
                buf.extend(chunk)
                if len(buf) > max_bytes:
                    raise SecurityError(f"流式下载体积超出上限 ({max_bytes} bytes)")
            return resp.status_code, {k.lower(): v for k, v in resp.headers.items()}, bytes(buf), current_url

    raise SecurityError("重定向次数超过安全上限")


def safe_media_path(base_dir: Path, sha256_hex: str, ext: str) -> Path:
    norm_hash = (sha256_hex or "").strip().lower()
    norm_ext = (ext or "").strip().lower().lstrip(".")
    if not SHA256_HEX_RE.match(norm_hash):
        raise SecurityError("非法媒体 SHA-256 标识")
    if norm_ext not in ALLOWED_MEDIA_EXTS:
        raise SecurityError(f"不支持的媒体扩展名: {norm_ext}")
    sub1 = norm_hash[0:2]
    sub2 = norm_hash[2:4]
    candidate = (base_dir / sub1 / sub2 / f"{norm_hash}.{norm_ext}").resolve()
    resolved_base = base_dir.resolve()
    if not candidate.is_relative_to(resolved_base):
        raise SecurityError("检测到路径穿越尝试")
    return candidate


def validate_zip_member(
    info: zipfile.ZipInfo,
    *,
    accumulated_bytes: int,
    max_total_bytes: int = 1024 * 1024 * 1024,
    max_member_bytes: int = 512 * 1024 * 1024,
    max_compression_ratio: float = 120.0,
) -> str:
    raw_name = info.filename.replace("\\", "/")
    if not raw_name or raw_name.startswith("/") or re.match(r"^[A-Za-z]:", raw_name):
        raise SecurityError(f"Zip 条目包含绝对路径: {info.filename}")
    normalized = posixpath.normpath(raw_name)
    if normalized in ("..", ".") or normalized.startswith("../") or "/../" in normalized:
        raise SecurityError(f"Zip 条目包含路径穿越: {info.filename}")
    # Unix symlink mode check (0o120000)
    unix_mode = (info.external_attr >> 16) & 0o170000
    if unix_mode == 0o120000:
        raise SecurityError(f"拒绝包含符号链接的 Zip 条目: {info.filename}")
    if info.file_size > max_member_bytes:
        raise SecurityError(f"Zip 单文件解压体积超限: {info.filename}")
    if accumulated_bytes + info.file_size > max_total_bytes:
        raise SecurityError("Zip 总解压体积超出安全上限（疑似 Zip 炸弹）")
    if info.compress_size > 0 and info.file_size > 1024 * 1024:
        ratio = info.file_size / float(info.compress_size)
        if ratio > max_compression_ratio:
            raise SecurityError(f"Zip 压缩比异常 ({ratio:.1f}x)，疑似 Zip 炸弹: {info.filename}")
    return normalized


class _WhitelistHtmlSanitizer(HTMLParser):
    ALLOWED_TAGS = frozenset(
        {
            "p",
            "br",
            "hr",
            "div",
            "span",
            "blockquote",
            "pre",
            "code",
            "h1",
            "h2",
            "h3",
            "h4",
            "h5",
            "h6",
            "ul",
            "ol",
            "li",
            "dl",
            "dt",
            "dd",
            "strong",
            "b",
            "em",
            "i",
            "u",
            "s",
            "del",
            "ins",
            "sub",
            "sup",
            "mark",
            "a",
            "img",
            "figure",
            "figcaption",
            "table",
            "thead",
            "tbody",
            "tfoot",
            "tr",
            "th",
            "td",
            "details",
            "summary",
        }
    )
    VOID_TAGS = frozenset({"br", "hr", "img"})
    # HTML void/self-closing elements that have NO end tag must never increment _drop_depth
    VOID_DROP_TAGS = frozenset(
        {
            "input",
            "meta",
            "link",
            "base",
            "embed",
            "area",
            "col",
            "param",
            "source",
            "track",
            "wbr",
        }
    )
    DROP_CONTENT_TAGS = frozenset(
        {
            "script",
            "style",
            "iframe",
            "object",
            "applet",
            "form",
            "button",
            "textarea",
            "select",
            "option",
            "svg",
            "math",
            "template",
            "noscript",
        }
    )
    ALLOWED_ATTRS: dict[str, frozenset[str]] = {
        "a": frozenset({"href", "title"}),
        "img": frozenset({"src", "alt", "title", "width", "height"}),
        "code": frozenset({"class"}),
        "pre": frozenset({"class"}),
        "span": frozenset({"class"}),
        "th": frozenset({"colspan", "rowspan"}),
        "td": frozenset({"colspan", "rowspan"}),
        "ol": frozenset({"start"}),
    }

    def __init__(self, image_url_rewriter: Callable[[str], str] | None = None):
        super().__init__(convert_charrefs=True)
        self.image_url_rewriter = image_url_rewriter
        self._chunks: list[str] = []
        self._drop_depth = 0
        self._open_stack: list[str] = []

    def _sanitize_href(self, raw: str) -> str | None:
        cleaned = "".join(ch for ch in (raw or "").strip() if ord(ch) >= 32)
        if not cleaned:
            return None
        if cleaned.startswith("#"):
            return cleaned
        parsed = urlsplit(cleaned)
        if parsed.scheme.lower() in ALLOWED_LINK_SCHEMES:
            return cleaned
        return None

    def _sanitize_img_src(self, raw: str) -> str | None:
        cleaned = "".join(ch for ch in (raw or "").strip() if ord(ch) >= 32)
        if not cleaned or len(cleaned) > MAX_HTTP_URL_LENGTH:
            return None
        if cleaned.startswith("/api/v1/media/"):
            lower = cleaned.lower()
            if "\\" in cleaned or ".." in cleaned or "%2e" in lower or "%2f" in lower or "%5c" in lower:
                return None
            try:
                parsed_local = urlsplit(cleaned)
            except ValueError:
                return None
            if parsed_local.scheme or parsed_local.netloc:
                return None
            if not SAFE_LOCAL_MEDIA_PATH_RE.match(parsed_local.path):
                return None
            return cleaned
        if not is_well_formed_http_url(cleaned):
            return None
        if self.image_url_rewriter is not None:
            return self.image_url_rewriter(cleaned)
        return None

    def handle_starttag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        t = tag.lower()
        if t in self.VOID_DROP_TAGS:
            return
        if t in self.DROP_CONTENT_TAGS:
            self._drop_depth += 1
            return
        if self._drop_depth > 0:
            return
        if t not in self.ALLOWED_TAGS:
            return

        allowed = self.ALLOWED_ATTRS.get(t, frozenset())
        safe_attrs: list[str] = []
        has_href = False
        has_img_src = False

        for k, v in attrs:
            key = (k or "").lower()
            if not key or key.startswith("on") or key not in allowed:
                continue
            val = v or ""
            if t == "a" and key == "href":
                href = self._sanitize_href(val)
                if href:
                    safe_attrs.append(f'href="{html_escape(href, quote=True)}"')
                    has_href = True
            elif t == "img" and key == "src":
                src = self._sanitize_img_src(val)
                if src:
                    safe_attrs.append(f'src="{html_escape(src, quote=True)}"')
                    has_img_src = True
            elif key in ("colspan", "rowspan", "width", "height", "start"):
                if val.isdigit():
                    safe_attrs.append(f'{key}="{val}"')
            elif key == "class":
                # Keep only safe language-* / katex-* class tokens
                tokens = [tok for tok in val.split() if re.match(r"^[a-zA-Z0-9_-]{1,40}$", tok)]
                if tokens:
                    safe_attrs.append(f'class="{html_escape(" ".join(tokens), quote=True)}"')
            else:
                safe_attrs.append(f'{key}="{html_escape(val, quote=True)}"')

        if t == "img":
            if not has_img_src:
                return
            safe_attrs.append('loading="lazy"')
            safe_attrs.append('decoding="async"')
            safe_attrs.append('referrerpolicy="no-referrer"')
        if t == "a" and has_href:
            safe_attrs.append('target="_blank"')
            safe_attrs.append('rel="noopener noreferrer nofollow"')

        attr_str = (" " + " ".join(safe_attrs)) if safe_attrs else ""
        if t in self.VOID_TAGS:
            self._chunks.append(f"<{t}{attr_str}>")
        else:
            self._chunks.append(f"<{t}{attr_str}>")
            self._open_stack.append(t)

    def handle_startendtag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        t = tag.lower()
        if t in self.VOID_DROP_TAGS or t in self.DROP_CONTENT_TAGS:
            return
        if self._drop_depth > 0:
            return
        if t in self.VOID_TAGS:
            self.handle_starttag(tag, attrs)
        elif t in self.ALLOWED_TAGS:
            self.handle_starttag(tag, attrs)
            self.handle_endtag(tag)

    def handle_endtag(self, tag: str) -> None:
        t = tag.lower()
        if t in self.VOID_DROP_TAGS:
            return
        if t in self.DROP_CONTENT_TAGS:
            if self._drop_depth > 0:
                self._drop_depth -= 1
            return
        if self._drop_depth > 0:
            return
        if t in self.ALLOWED_TAGS and t not in self.VOID_TAGS and t in self._open_stack:
            while self._open_stack:
                popped = self._open_stack.pop()
                self._chunks.append(f"</{popped}>")
                if popped == t:
                    break

    def handle_data(self, data: str) -> None:
        if self._drop_depth == 0 and data:
            self._chunks.append(html_escape(data, quote=False))

    def get_html(self) -> str:
        while self._open_stack:
            self._chunks.append(f"</{self._open_stack.pop()}>")
        return "".join(self._chunks)


def sanitize_html(raw_html: str, *, image_url_rewriter: Callable[[str], str] | None = None) -> str:
    if not raw_html:
        return ""
    parser = _WhitelistHtmlSanitizer(image_url_rewriter=image_url_rewriter)
    parser.feed(raw_html)
    parser.close()
    return parser.get_html()


def sanitize_external_url(raw_url: str) -> str:
    """Allow only safe http/https URLs for external links (blocks javascript:, data:, vbscript:, malformed ports)."""
    cleaned = "".join(ch for ch in (raw_url or "").strip() if ord(ch) >= 32)
    if not is_well_formed_http_url(cleaned):
        return ""
    return cleaned


class CappedByteCounter:
    """Tracks actual decompressed bytes across streaming zip members to defeat forged ZipInfo headers."""

    def __init__(self, max_total_bytes: int):
        self.max_total_bytes = max_total_bytes
        self.consumed = 0

    def add(self, n: int) -> None:
        self.consumed += n
        if self.consumed > self.max_total_bytes:
            raise SecurityError("Zip 实际解压体积超出安全上限（拦截疑似伪造头部 Zip 炸弹）")


class CappedBinaryReader:
    """Wraps a ZipExtFile stream and enforces real decompressed byte limits."""

    def __init__(self, stream, counter: CappedByteCounter, max_member_bytes: int = 512 * 1024 * 1024):
        self._stream = stream
        self._counter = counter
        self._max_member_bytes = max_member_bytes
        self._member_read = 0

    def read(self, size: int = -1) -> bytes:
        data = self._stream.read(size)
        if data:
            n = len(data)
            self._member_read += n
            if self._member_read > self._max_member_bytes:
                raise SecurityError("Zip 单条目实际解压体积超出安全上限")
            self._counter.add(n)
        return data

    def read1(self, size: int = -1) -> bytes:
        fn = getattr(self._stream, "read1", self._stream.read)
        data = fn(size)
        if data:
            n = len(data)
            self._member_read += n
            if self._member_read > self._max_member_bytes:
                raise SecurityError("Zip 单条目实际解压体积超出安全上限")
            self._counter.add(n)
        return data

    def readable(self) -> bool:
        return True

    def close(self) -> None:
        self._stream.close()

    def __getattr__(self, name: str):
        return getattr(self._stream, name)
