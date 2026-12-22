from __future__ import annotations

import asyncio
import hashlib
import io
import logging
import math
import re
import sqlite3
import threading
import time
from collections.abc import Callable
from pathlib import Path
from typing import Any
from urllib.parse import parse_qs, urlsplit

import httpx
from PIL import Image, ImageOps

try:
    import pillow_heif

    pillow_heif.register_heif_opener()
    HEIF_AVAILABLE = True
except Exception:
    HEIF_AVAILABLE = False

from app.config import AppSettings, DataPaths, atomic_write_bytes
from app.db.archive_db import ArchiveDB
from app.db.archive_identity import ArchiveGuard, guard_write
from app.security import (
    ALLOWED_MEDIA_EXTS,
    SecurityError,
    is_well_formed_http_url,
    safe_media_path,
    safe_stream_get,
)
from app.services.content_render import (
    is_s1_emoticon_url,
    upgrade_platform_image_url,
    url_match_candidates,
)

logger = logging.getLogger("index_record_nas.media_worker")
_PIL_LIMIT_LOCK = threading.Lock()
_S1_EMOTICON_DIR = Path(__file__).resolve().parent.parent / "assets" / "s1-emoticon"
_S1_LEGACY_FACE_RE = re.compile(r"^face/(\d{1,3})\.(?:gif|png|jpe?g)$", re.IGNORECASE)


def _resolve_bundled_s1_emoticon(url: str) -> Path | None:
    """Resolve defunct saraba1st/stage1st smiley URLs directly to bundled official S1 emoticon assets."""
    if not _S1_EMOTICON_DIR.is_dir():
        return None
    try:
        parsed = urlsplit((url or "").strip())
    except ValueError:
        return None
    host = (parsed.hostname or "").lower()
    if not (
        host in ("saraba1st.com", "stage1st.com")
        or host.endswith(".saraba1st.com")
        or host.endswith(".stage1st.com")
    ):
        return None
    path = parsed.path or ""
    marker = "/image/smiley/"
    pos = path.lower().find(marker)
    if pos < 0:
        return None
    rel = path[pos + len(marker) :].lstrip("/")
    if not rel or ".." in rel or "\\" in rel:
        return None
    root_resolved = _S1_EMOTICON_DIR.resolve()
    candidate = (_S1_EMOTICON_DIR / rel).resolve()
    if candidate.is_relative_to(root_resolved) and candidate.is_file():
        return candidate
    # Fallback legacy S1 smiley/face/<id>.gif -> bundled face2017/<id:03d>.(png|gif)
    legacy_match = _S1_LEGACY_FACE_RE.match(rel)
    if legacy_match:
        num = int(legacy_match.group(1))
        for ext in ("png", "gif"):
            fb = (_S1_EMOTICON_DIR / "face2017" / f"{num:03d}.{ext}").resolve()
            if fb.is_relative_to(root_resolved) and fb.is_file():
                return fb
    return None

DOUBAN_USER_AGENT = (
    "api-client/1 com.douban.frodo/7.132.0(360) Android/36  "
    "udid/db87f91e63b18b9f94b50c897f792525533f0517  "
    "douban_udid/25e33fbb4f6ecfb0d41a8c29e82dd0879c05305f model/PLZ110 brand/OnePlus  "
    "rom/android  network/wifi  platform/mobile  foldable/0 product/PLZ110 vendor/OnePlus"
)
COOLAPK_USER_AGENT = (
    "Mozilla/5.0 (Linux; Android 14; 24129PN74C Build/UKQ1.231003.002; wv) "
    "AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/130.0.6723.107 "
    "Mobile Safari/537.36 #CoolMarket#14.5.3"
)
DEFAULT_BROWSER_USER_AGENT = (
    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) "
    "Chrome/130.0.0.0 Mobile Safari/537.36"
)

FORMAT_TO_EXT = {
    "JPEG": ("jpg", "image/jpeg"),
    "PNG": ("png", "image/png"),
    "WEBP": ("webp", "image/webp"),
    "GIF": ("gif", "image/gif"),
    "AVIF": ("avif", "image/avif"),
    "HEIF": ("jpg", "image/jpeg"),
    "HEIC": ("jpg", "image/jpeg"),
}

DEFAULT_IMAGE_ACCEPT = "image/webp,image/jpeg,image/png,image/heif,*/*;q=0.8"


def build_platform_headers(url: str) -> dict[str, str]:
    """Mirror Android PlatformImageInterceptor anti-hotlink headers 1:1."""
    lower_url = url.lower()
    host = (urlsplit(url).hostname or "").lower()
    if "doubanio.com" in lower_url or "douban.com" in lower_url:
        return {"User-Agent": DOUBAN_USER_AGENT, "Referer": "https://frodo.douban.com/", "Accept": DEFAULT_IMAGE_ACCEPT}
    if "coolapk.com" in lower_url:
        return {"User-Agent": COOLAPK_USER_AGENT, "Accept": DEFAULT_IMAGE_ACCEPT}
    if "zhimg.com" in lower_url or "zhihu.com" in lower_url:
        return {"User-Agent": DEFAULT_BROWSER_USER_AGENT, "Referer": "https://www.zhihu.com/", "Accept": DEFAULT_IMAGE_ACCEPT}
    if host == "sinaimg.cn" or host.endswith(".sinaimg.cn"):
        return {"User-Agent": DEFAULT_BROWSER_USER_AGENT, "Referer": "https://weibo.com/", "Accept": DEFAULT_IMAGE_ACCEPT}
    if host == "xhscdn.com" or host.endswith(".xhscdn.com") or host == "ci.xiaohongshu.com":
        return {"User-Agent": DEFAULT_BROWSER_USER_AGENT, "Referer": "https://www.xiaohongshu.com/", "Accept": DEFAULT_IMAGE_ACCEPT}
    if host.endswith(".hdslb.com"):
        return {"User-Agent": DEFAULT_BROWSER_USER_AGENT, "Referer": "https://www.bilibili.com/", "Accept": DEFAULT_IMAGE_ACCEPT}
    if (
        host in ("saraba1st.com", "stage1st.com")
        or host.endswith(".saraba1st.com")
        or host.endswith(".stage1st.com")
    ):
        return {"User-Agent": DEFAULT_BROWSER_USER_AGENT, "Referer": "https://bbs.saraba1st.com/2b/", "Accept": DEFAULT_IMAGE_ACCEPT}
    return {"User-Agent": DEFAULT_BROWSER_USER_AGENT, "Accept": DEFAULT_IMAGE_ACCEPT}


def _xhs_jpeg_fallback_url(url: str) -> str | None:
    parsed = urlsplit(url)
    host = (parsed.hostname or "").lower()
    if not (host == "xhscdn.com" or host.endswith(".xhscdn.com") or host == "ci.xiaohongshu.com"):
        return None
    if "/format/heif" in parsed.query:
        return url.replace("/format/heif", "/format/jpg")
    if "/format/heic" in parsed.query:
        return url.replace("/format/heic", "/format/jpg")
    return None


def _is_expired_signed_xhs_url(url: str, now_ts: float | None = None) -> bool:
    """Detect Xiaohongshu comment/private URLs whose hex expiry timestamp (&sign=...&t=HEX) already elapsed."""
    parsed = urlsplit(url)
    host = (parsed.hostname or "").lower()
    if not (host == "xhscdn.com" or host.endswith(".xhscdn.com") or host == "ci.xiaohongshu.com"):
        return False
    qs = parse_qs(parsed.query)
    if "sign" not in qs or "t" not in qs:
        return False
    try:
        expiry = int(qs["t"][0], 16)
    except (ValueError, IndexError):
        return False
    now = time.time() if now_ts is None else now_ts
    # Only treat as expired when expiry looks like a valid Unix timestamp in the past (>1h ago)
    return 1_500_000_000 < expiry < (now - 3600)


def should_use_proxy(url: str, proxy_url: str, proxy_domains: list[str]) -> bool:
    if not proxy_url or not proxy_url.strip():
        return False
    host = (urlsplit(url).hostname or "").lower()
    if not host:
        return False
    for domain in proxy_domains:
        d = domain.strip().lower().lstrip(".")
        if host == d or host.endswith(f".{d}"):
            return True
    return False


class DomainCircuitBreaker:
    """Per-host breaker: 5 consecutive 403/429 responses open the breaker for 30 minutes."""

    def __init__(self, threshold: int = 5, cooldown_seconds: int = 1800):
        self.threshold = threshold
        self.cooldown_seconds = cooldown_seconds
        self._lock = threading.Lock()
        self._failures: dict[str, int] = {}
        self._open_until: dict[str, float] = {}
        self._reasons: dict[str, str] = {}

    def is_open(self, host: str, now: float | None = None) -> tuple[bool, int]:
        ts = time.time() if now is None else now
        with self._lock:
            until = self._open_until.get(host, 0.0)
            if until > ts:
                return True, int(until - ts)
            if until > 0.0:
                self._open_until.pop(host, None)
                self._failures.pop(host, None)
            return False, 0

    def record_success(self, host: str) -> None:
        with self._lock:
            self._failures.pop(host, None)
            self._open_until.pop(host, None)
            self._reasons.pop(host, None)

    def record_throttle(self, host: str, status_code: int, now: float | None = None) -> bool:
        ts = time.time() if now is None else now
        with self._lock:
            count = self._failures.get(host, 0) + 1
            self._failures[host] = count
            if count >= self.threshold:
                self._open_until[host] = ts + self.cooldown_seconds
                self._reasons[host] = f"连续 {count} 次 HTTP {status_code}"
                return True
            return False

    def active_breakers(self, now: float | None = None) -> list[dict[str, Any]]:
        ts = time.time() if now is None else now
        out: list[dict[str, Any]] = []
        with self._lock:
            for host, until in list(self._open_until.items()):
                if until > ts:
                    out.append(
                        {
                            "host": host,
                            "remaining_seconds": int(until - ts),
                            "reason": self._reasons.get(host, "限流熔断"),
                        }
                    )
                else:
                    self._open_until.pop(host, None)
                    self._failures.pop(host, None)
        return out


def inspect_and_make_thumbnail(
    raw_bytes: bytes,
    *,
    max_pixels: int = 40_000_000,
    hard_bomb_pixels: int = 120_000_000,
    thumb_max_side: int = 640,
) -> tuple[str, str, int, int, bytes, bytes]:
    """
    Validate image payload against decompression bombs, extract (ext, mime, width, height, normalized_orig_bytes, thumb_bytes).
    - Legitimate high-res images/long screenshots between max_pixels and hard_bomb_pixels are proportionally downsampled
      to fit <= max_pixels instead of being permanently discarded as GONE.
    - Transcodes HEIF/HEIC/AVIF into universally browser-readable JPEG.
    """
    bomb_ceiling = max(int(max_pixels) * 3, int(hard_bomb_pixels))
    with _PIL_LIMIT_LOCK:
        prev_limit = Image.MAX_IMAGE_PIXELS
        Image.MAX_IMAGE_PIXELS = bomb_ceiling
        try:
            with Image.open(io.BytesIO(raw_bytes)) as img:
                img.verify()
            with Image.open(io.BytesIO(raw_bytes)) as img:
                fmt = (img.format or "").upper()
                width, height = img.size
                if width <= 0 or height <= 0:
                    raise SecurityError("图片尺寸非法")
                if width * height > bomb_ceiling:
                    raise SecurityError(f"图片像素远超安全上限 ({width}x{height} > {bomb_ceiling})")
                ext, mime = FORMAT_TO_EXT.get(fmt, ("jpg", "image/jpeg"))
                if ext not in ALLOWED_MEDIA_EXTS:
                    ext, mime = "jpg", "image/jpeg"

                final_orig = raw_bytes
                oversized = width * height > max_pixels
                if fmt == "JPEG" and not oversized:
                    # Record the full oriented size BEFORE libjpeg reduces the decode.
                    # draft() affects the thumbnail only, never the original bytes.
                    if img.getexif().get(274) in (5, 6, 7, 8):
                        width, height = height, width
                    # libjpeg chooses the coarsest reduction satisfying *both* axes.
                    # A square request would miss all reduction for narrow screenshots.
                    ratio = min(1.0, thumb_max_side / max(img.size))
                    img.draft("RGB", tuple(max(1, round(px * ratio)) for px in img.size))
                    ImageOps.exif_transpose(img, in_place=True)
                else:
                    ImageOps.exif_transpose(img, in_place=True)
                    width, height = img.size

                # Start with one owner. Release superseded full-size pixel buffers immediately.
                frame = img
                if oversized:
                    scale = math.sqrt((max_pixels * 0.98) / float(width * height))
                    width, height = max(1, int(width * scale)), max(1, int(height * scale))
                    frame = img.resize((width, height), Image.Resampling.LANCZOS)
                    img.close()

                if oversized or fmt in ("HEIF", "HEIC", "AVIF"):
                    orig_buf = io.BytesIO()
                    if frame.mode == "RGBA" and fmt == "PNG":
                        frame.save(orig_buf, format="PNG", optimize=True)
                        ext, mime = "png", "image/png"
                    else:
                        if frame.mode != "RGB":
                            rgb = frame.convert("RGB")
                            frame.close()
                            frame = rgb
                        frame.save(orig_buf, format="JPEG", quality=92, optimize=True)
                        ext, mime = "jpg", "image/jpeg"
                    final_orig = orig_buf.getvalue()

                # thumbnail() mutates the working image after the original is finalized.
                frame.thumbnail((thumb_max_side, thumb_max_side), Image.Resampling.LANCZOS)
                if frame.mode not in ("RGB", "RGBA"):
                    frame = frame.convert("RGB")
                thumb_buf = io.BytesIO()
                frame.save(thumb_buf, format="WEBP", quality=82, method=4)
                return ext, mime, int(width), int(height), final_orig, thumb_buf.getvalue()
        except Image.DecompressionBombError as exc:
            raise SecurityError(f"拦截到疑似图片解压炸弹: {exc}") from exc
        except SecurityError:
            raise
        except Exception as exc:
            raise SecurityError(f"无效或损坏的图片文件: {exc}") from exc
        finally:
            Image.MAX_IMAGE_PIXELS = prev_limit


class MediaWorker:
    def __init__(
        self,
        paths: DataPaths,
        archive_db: ArchiveDB,
        *,
        on_alert: Callable[[str, str, str], None] | None = None,
        on_bytes_changed: Callable[[list[int]], None] | None = None,
        resolver: Callable[[str, int], list[str]] | None = None,
        http_transport: httpx.AsyncBaseTransport | None = None,
    ):
        self.paths = paths
        self.archive_db = archive_db
        self.breaker = DomainCircuitBreaker(threshold=5, cooldown_seconds=1800)
        self.on_alert = on_alert
        self.on_bytes_changed = on_bytes_changed
        self.resolver = resolver
        self.http_transport = http_transport

    def _emit_alert(self, level: str, message: str) -> None:
        if self.on_alert:
            self.on_alert(level, "media", message)

    async def fetch_and_archive_url(
        self,
        raw_url: str,
        settings: AppSettings,
        *,
        media_id: int | None = None,
    ) -> dict[str, Any]:
        clean_raw = (raw_url or "").strip()
        if not is_well_formed_http_url(clean_raw):
            err = "畸形或超长的图片 URL，已拒绝抓取"
            if media_id is not None:
                self._mark_media_gone(media_id, err)
            return {"status": "GONE", "error": err}
        upgraded = upgrade_platform_image_url(clean_raw)
        host = (urlsplit(upgraded).hostname or "").lower()
        # Fast-path: bundled official S1 emoticon assets (bbs.saraba1st.com is defunct; zero outbound request)
        bundled_smiley = _resolve_bundled_s1_emoticon(upgraded)
        if bundled_smiley is not None:
            data = await asyncio.to_thread(bundled_smiley.read_bytes)
            ext, mime, width, height, stored_orig, thumb_bytes = await asyncio.to_thread(
                inspect_and_make_thumbnail,
                data,
                max_pixels=settings.workers.max_image_pixels,
            )
            sha256_hex = hashlib.sha256(stored_orig).hexdigest()
            orig_path = safe_media_path(self.paths.media_orig_dir, sha256_hex, ext)
            thumb_path = safe_media_path(self.paths.media_thumb_dir, sha256_hex, "webp")

            def _persist_smiley() -> None:
                if not orig_path.is_file():
                    atomic_write_bytes(orig_path, stored_orig)
                if not thumb_path.is_file():
                    atomic_write_bytes(thumb_path, thumb_bytes)

            await asyncio.to_thread(_persist_smiley)
            now = int(time.time() * 1000)
            url_hash = hashlib.sha256(raw_url.encode("utf-8")).hexdigest()

            def _commit_smiley(conn):
                if media_id is not None:
                    conn.execute(
                        """
                        UPDATE media_map
                        SET sha256 = ?, ext = ?, mime_type = ?, byte_size = ?, width = ?, height = ?,
                            status = 'DONE', thumb_ready = 1, ocr_status = 'SKIPPED', vision_status = 'SKIPPED',
                            last_error = '', updated_at = ?
                        WHERE id = ?
                        """,
                        (sha256_hex, ext, mime, len(stored_orig), width, height, now, media_id),
                    )
                else:
                    conn.execute(
                        """
                        INSERT INTO media_map (
                            url, url_hash, sha256, ext, mime_type, byte_size, width, height,
                            status, thumb_ready, ocr_status, vision_status, created_at, updated_at
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'DONE', 1, 'SKIPPED', 'SKIPPED', ?, ?)
                        ON CONFLICT(url) DO UPDATE SET
                            sha256=excluded.sha256, ext=excluded.ext, mime_type=excluded.mime_type,
                            byte_size=excluded.byte_size, width=excluded.width, height=excluded.height,
                            status='DONE', thumb_ready=1, ocr_status='SKIPPED', vision_status='SKIPPED',
                            last_error='', updated_at=excluded.updated_at
                        """,
                        (raw_url, url_hash, sha256_hex, ext, mime, len(stored_orig), width, height, now, now),
                    )

            await self.archive_db.write_async(_commit_smiley)
            return {
                "status": "DONE",
                "sha256": sha256_hex,
                "ext": ext,
                "mime_type": mime,
                "orig_path": orig_path,
                "thumb_path": thumb_path,
            }

        opened, rem = self.breaker.is_open(host)
        if opened:
            if media_id is not None:
                # Defer next_retry_at until breaker cools down so background worker loop never busy-spins
                await self._defer_media_until(media_id, max(30, rem), f"域名 {host} 熔断冷却中（剩余 {rem}s）")
            return {"status": "CIRCUIT_OPEN", "error": f"域名 {host} 熔断冷却中（剩余 {rem}s）"}

        headers = build_platform_headers(upgraded)
        use_proxy = should_use_proxy(upgraded, settings.proxy.http_proxy, settings.proxy.domains)

        async def _download(target_url: str, via_proxy: bool) -> tuple[int, bytes]:
            ckw: dict[str, Any] = {
                "timeout": httpx.Timeout(connect=8.0, read=20.0, write=10.0, pool=8.0),
            }
            if self.http_transport is not None:
                ckw["transport"] = self.http_transport
            elif via_proxy:
                ckw["proxy"] = settings.proxy.http_proxy.strip()
            async with httpx.AsyncClient(**ckw) as client:
                sc, _, payload, _ = await safe_stream_get(
                    client,
                    target_url,
                    headers=headers,
                    max_redirects=5,
                    max_bytes=settings.workers.max_image_bytes,
                    resolver=self.resolver,
                    skip_ssrf_dns_for_proxy=via_proxy and self.http_transport is None,
                    proxy_host_allowlist=settings.proxy.domains if via_proxy else None,
                )
                return sc, payload

        try:
            status_code, data = await _download(upgraded, use_proxy)
            # If proxy fetch returned transient failure (not 404/410), fallback to direct origin connection
            if use_proxy and self.http_transport is None and status_code not in (200, 404, 410):
                try:
                    sc_dir, data_dir = await _download(upgraded, False)
                    if 200 <= sc_dir < 300 and data_dir:
                        status_code, data = sc_dir, data_dir
                except Exception:
                    pass
        except SecurityError as exc:
            err = str(exc)
            # Transient DNS resolution hiccup MUST be retried, never permanently buried as GONE
            if "DNS 解析失败" in err:
                if media_id is not None:
                    self._mark_media_retry(media_id, err, min_delay_sec=45)
                return {"status": "FAILED", "error": err}
            self._emit_alert("warn", f"安全拦截图片抓取 {host}: {err}")
            if media_id is not None:
                self._mark_media_gone(media_id, err)
            return {"status": "GONE", "error": err}
        except Exception as exc:
            # If proxy raised connection error, retry directly against origin source before backing off
            if use_proxy and self.http_transport is None:
                try:
                    status_code, data = await _download(upgraded, False)
                except Exception as dir_exc:
                    err = str(dir_exc)
                    if media_id is not None:
                        self._mark_media_retry(media_id, err)
                    return {"status": "FAILED", "error": err}
            else:
                err = str(exc)
                if media_id is not None:
                    self._mark_media_retry(media_id, err)
                return {"status": "FAILED", "error": err}

        if status_code in (404, 410):
            err = f"HTTP {status_code} 远端资源已失效"
            if media_id is not None:
                self._mark_media_gone(media_id, err)
            return {"status": "GONE", "error": err}

        if status_code in (403, 429):
            if status_code == 403 and _is_expired_signed_xhs_url(upgraded):
                err = f"小红书临时签名 URL 已过期 (HTTP 403, {host})"
                if media_id is not None:
                    self._mark_media_gone(media_id, err)
                return {"status": "GONE", "error": err}
            if status_code == 403 and host in ("img.stage1st.com", "img.saraba1st.com"):
                err = f"S1 附件图床需论坛登录态 (HTTP 403, {host}，可点击「原图源」查看)"
                if media_id is not None:
                    self._mark_media_gone(media_id, err)
                return {"status": "GONE", "error": err}
            # Quiet long backoff for proxy-domain hosts (e.g. pbs.twimg.com) when no outbound proxy is configured
            if not settings.proxy.http_proxy.strip() and should_use_proxy(upgraded, "http://127.0.0.1:1", settings.proxy.domains):
                err = f"外网域 {host} 返回 HTTP {status_code}（尚未配置出站代理，已静默长退避）"
                if media_id is not None:
                    self._mark_media_retry(media_id, err, min_delay_sec=21600)
                return {"status": "FAILED", "error": err}
            tripped = self.breaker.record_throttle(host, status_code)
            err = f"HTTP {status_code} 防盗链或频控限流 ({host})"
            if tripped:
                self._emit_alert("warn", f"域名 {host} 连续遭遇 {status_code}，已熔断退避 30 分钟")
            if media_id is not None:
                self._mark_media_retry(media_id, err, min_delay_sec=1800 if tripped else 120)
            return {"status": "FAILED", "error": err}

        if status_code < 200 or status_code >= 300 or not data:
            err = f"HTTP {status_code} 拉图异常"
            if media_id is not None:
                self._mark_media_retry(media_id, err)
            return {"status": "FAILED", "error": err}

        self.breaker.record_success(host)
        try:
            ext, mime, width, height, stored_orig, thumb_bytes = await asyncio.to_thread(
                inspect_and_make_thumbnail,
                data,
                max_pixels=settings.workers.max_image_pixels,
            )
        except SecurityError as exc:
            # Xiaohongshu HEIF fallback: re-request JPEG variant if HEIF decoder unavailable or stream corrupted
            fb_url = _xhs_jpeg_fallback_url(upgraded)
            if fb_url and fb_url != upgraded:
                try:
                    sc_fb, data_fb = await _download(fb_url, use_proxy)
                    if 200 <= sc_fb < 300 and data_fb:
                        ext, mime, width, height, stored_orig, thumb_bytes = await asyncio.to_thread(
                            inspect_and_make_thumbnail,
                            data_fb,
                            max_pixels=settings.workers.max_image_pixels,
                        )
                    else:
                        raise exc
                except Exception:
                    err = str(exc)
                    self._emit_alert("warn", f"图片校验失败 {host}: {err}")
                    if media_id is not None:
                        self._mark_media_gone(media_id, err)
                    return {"status": "GONE", "error": err}
            else:
                err = str(exc)
                self._emit_alert("warn", f"图片校验失败 {host}: {err}")
                if media_id is not None:
                    self._mark_media_gone(media_id, err)
                return {"status": "GONE", "error": err}

        sha256_hex = hashlib.sha256(stored_orig).hexdigest()
        orig_path = safe_media_path(self.paths.media_orig_dir, sha256_hex, ext)
        thumb_path = safe_media_path(self.paths.media_thumb_dir, sha256_hex, "webp")

        def _persist_files() -> None:
            if not orig_path.is_file():
                atomic_write_bytes(orig_path, stored_orig)
            if not thumb_path.is_file():
                atomic_write_bytes(thumb_path, thumb_bytes)

        await asyncio.to_thread(_persist_files)

        now = int(time.time() * 1000)
        url_hash = hashlib.sha256(raw_url.encode("utf-8")).hexdigest()

        def _commit(conn):
            if media_id is not None:
                conn.execute(
                    """
                    UPDATE media_map SET
                        sha256 = ?, ext = ?, mime_type = ?, byte_size = ?, width = ?, height = ?,
                        thumb_ready = 1, status = 'DONE', last_error = '', updated_at = ?
                    WHERE id = ? AND status!='DONE'
                    """,
                    (sha256_hex, ext, mime, len(stored_orig), width, height, now, media_id),
                )
                return media_id
            existing = conn.execute("SELECT id FROM media_map WHERE url = ?", (raw_url,)).fetchone()
            if existing:
                conn.execute(
                    """
                    UPDATE media_map SET
                        sha256 = ?, ext = ?, mime_type = ?, byte_size = ?, width = ?, height = ?,
                        thumb_ready = 1, status = 'DONE', last_error = '', updated_at = ?
                    WHERE id = ? AND status!='DONE'
                    """,
                    (sha256_hex, ext, mime, len(stored_orig), width, height, now, int(existing["id"])),
                )
                return int(existing["id"])
            # Unlinked proxy-cached assets (e.g. author avatars) skip OCR/vision queues by default
            cur = conn.execute(
                """
                INSERT INTO media_map (
                    url, url_hash, sha256, ext, mime_type, byte_size, width, height,
                    thumb_ready, status, ocr_status, vision_status, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1, 'DONE', 'SKIPPED', 'SKIPPED', ?, ?)
                """,
                (raw_url, url_hash, sha256_hex, ext, mime, len(stored_orig), width, height, now, now),
            )
            return int(cur.lastrowid)

        saved_id = await self.archive_db.write_async(_commit)
        return {
            "status": "DONE",
            "media_id": saved_id,
            "sha256": sha256_hex,
            "ext": ext,
            "mime_type": mime,
            "width": width,
            "height": height,
            "byte_size": len(stored_orig),
            "orig_path": orig_path,
            "thumb_path": thumb_path,
        }

    async def _defer_media_until(self, media_id: int, delay_seconds: int, error: str) -> None:
        now = int(time.time() * 1000)
        next_at = now + max(10, int(delay_seconds)) * 1000
        await self.archive_db.write_async(
            lambda conn: conn.execute(
                "UPDATE media_map SET next_retry_at = ?, last_error = ?, updated_at = ? WHERE id = ? AND status = 'PENDING'",
                (next_at, error[:300], now, int(media_id)),
            )
        )

    def _mark_media_gone(self, media_id: int, error: str) -> None:
        now = int(time.time() * 1000)
        self.archive_db.write(
            lambda conn: conn.execute(
                "UPDATE media_map SET status = 'GONE', ocr_status = 'SKIPPED', vision_status = 'SKIPPED', last_error = ?, updated_at = ? WHERE id = ? AND status!='DONE'",
                (error[:300], now, int(media_id)),
            )
        )

    def _mark_media_retry(self, media_id: int, error: str, *, min_delay_sec: int = 60) -> None:
        now = int(time.time() * 1000)

        def _tx(conn):
            row = conn.execute("SELECT retry_count FROM media_map WHERE id = ?", (int(media_id),)).fetchone()
            retries = int(row["retry_count"]) + 1 if row else 1
            if retries >= 6:
                conn.execute(
                    "UPDATE media_map SET status = 'FAILED', retry_count = ?, last_error = ?, updated_at = ? WHERE id = ? AND status!='DONE'",
                    (retries, error[:300], now, int(media_id)),
                )
            else:
                delay_ms = max(min_delay_sec, min(3600, 30 * (2 ** (retries - 1)))) * 1000
                conn.execute(
                    "UPDATE media_map SET status = 'PENDING', retry_count = ?, next_retry_at = ?, last_error = ?, updated_at = ? WHERE id = ? AND status!='DONE'",
                    (retries, now + delay_ms, error[:300], now, int(media_id)),
                )

        self.archive_db.write(_tx)

    def check_urls_existing(self, urls: list[str]) -> dict[str, list[str]]:
        """Batch check which URLs are already archived DONE (or bundled S1 emoticons)."""
        cleaned: list[str] = []
        seen: set[str] = set()
        for raw in urls:
            u = (raw or "").strip()
            if not u or u in seen:
                continue
            seen.add(u)
            cleaned.append(u)
        if not cleaned:
            return {"existing": [], "missing": []}

        # Expand lookup candidates bidirectionally so http:// and https:// variants match cleanly
        candidates: set[str] = set()
        cand_map: dict[str, list[str]] = {}
        for u in cleaned:
            cands = url_match_candidates(u)
            cand_map[u] = cands
            candidates.update(cands)

        cand_list = list(candidates)
        done_urls: set[str] = set()

        def _query(conn):
            placeholders = ",".join("?" for _ in cand_list)
            rows = conn.execute(
                f"SELECT url FROM media_map WHERE status = 'DONE' AND sha256 != '' AND url IN ({placeholders})",
                tuple(cand_list),
            ).fetchall()
            return {str(r["url"]) for r in rows}

        done_urls = self.archive_db.read(_query)

        existing: list[str] = []
        missing: list[str] = []
        for u in cleaned:
            cands = cand_map[u]
            if any(c in done_urls for c in cands) or _resolve_bundled_s1_emoticon(u) is not None:
                existing.append(u)
            else:
                missing.append(u)
        return {"existing": existing, "missing": missing}

    async def ingest_uploaded_media(
        self,
        raw_url: str,
        data: bytes,
        settings: AppSettings,
        *,
        expected: ArchiveGuard | None = None,
    ) -> dict[str, Any]:
        """Accept raw image bytes relayed from the mobile host app, verify safely, store & enqueue OCR/vision."""
        clean_url = (raw_url or "").strip()
        if not is_well_formed_http_url(clean_url):
            raise SecurityError("仅允许合法的 http/https 图片 URL")
        if not data:
            raise SecurityError("上传图片内容为空")
        if len(data) > settings.workers.max_image_bytes:
            raise SecurityError(f"上传图片超过单张上限 ({settings.workers.max_image_bytes} bytes)")

        ext, mime, width, height, stored_orig, thumb_bytes = await asyncio.to_thread(
            inspect_and_make_thumbnail,
            data,
            max_pixels=settings.workers.max_image_pixels,
        )

        sha256_hex = hashlib.sha256(stored_orig).hexdigest()
        orig_path = safe_media_path(self.paths.media_orig_dir, sha256_hex, ext)
        thumb_path = safe_media_path(self.paths.media_thumb_dir, sha256_hex, "webp")

        def _persist_files() -> None:
            if expected is not None:
                self.archive_db.identity(expected)
            if not orig_path.is_file():
                atomic_write_bytes(orig_path, stored_orig)
            if not thumb_path.is_file():
                atomic_write_bytes(thumb_path, thumb_bytes)

        await asyncio.to_thread(_persist_files)

        now = int(time.time() * 1000)
        candidates = url_match_candidates(clean_url)
        url_hash = hashlib.sha256(clean_url.encode("utf-8")).hexdigest()
        is_smiley = is_s1_emoticon_url(clean_url)

        def _commit(conn) -> tuple[int, bool, list[int]]:
            guard_write(conn, expected)
            placeholders = ",".join("?" for _ in candidates)
            rows = conn.execute(
                f"SELECT id, url, sha256, status, ocr_status, vision_status FROM media_map WHERE url IN ({placeholders})",
                tuple(candidates),
            ).fetchall()
            if rows:
                revived = False
                replacements = []
                primary_id = int(rows[0]["id"])
                for r in rows:
                    rid = int(r["id"])
                    if r["sha256"] and r["sha256"] != sha256_hex:
                        replacements.append(rid)
                    prev_status = str(r["status"] or "")
                    if prev_status != "DONE":
                        revived = True
                    linked = (
                        conn.execute(
                            "SELECT 1 FROM record_media WHERE media_id = ? LIMIT 1",
                            (rid,),
                        ).fetchone()
                        is not None
                    )
                    prev_ocr = str(r["ocr_status"] or "")
                    prev_vis = str(r["vision_status"] or "")
                    if is_smiley:
                        next_ocr = "DONE" if prev_ocr == "DONE" else "SKIPPED"
                        next_vis = "DONE" if prev_vis == "DONE" else "SKIPPED"
                    elif prev_status == "DONE" and not linked:
                        # Duplicate upload on an already-DONE unlinked pre-relayed asset: preserve SKIPPED guard
                        next_ocr = prev_ocr or "SKIPPED"
                        next_vis = prev_vis or "SKIPPED"
                    else:
                        next_ocr = "DONE" if prev_ocr == "DONE" else "PENDING"
                        next_vis = "DONE" if prev_vis == "DONE" else "PENDING"
                    conn.execute(
                        """
                        UPDATE media_map SET
                            sha256 = ?, ext = ?, mime_type = ?, byte_size = ?, width = ?, height = ?,
                            thumb_ready = 1, status = 'DONE', ocr_status = ?, vision_status = ?,
                            last_error = '', updated_at = ?
                        WHERE id = ?
                        """,
                        (sha256_hex, ext, mime, len(stored_orig), width, height, next_ocr, next_vis, now, rid),
                    )
                return primary_id, revived, replacements

            # Pre-record relayed asset: store as DONE so upcoming record sync hits local archive immediately,
            # while keeping OCR/vision SKIPPED until archive_db links it to an actual saved record (prevents
            # app UI icons/banners from polluting OCR & SigLIP2 visual search).
            cur = conn.execute(
                """
                INSERT INTO media_map (
                    url, url_hash, sha256, ext, mime_type, byte_size, width, height,
                    thumb_ready, status, ocr_status, vision_status, created_at, updated_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 1, 'DONE', 'SKIPPED', 'SKIPPED', ?, ?)
                """,
                (clean_url, url_hash, sha256_hex, ext, mime, len(stored_orig), width, height, now, now),
            )
            return int(cur.lastrowid), False, []

        saved_id, revived, changed = await self.archive_db.write_async(_commit)
        if changed and self.on_bytes_changed:
            try:
                await asyncio.to_thread(self.on_bytes_changed, changed)
            except sqlite3.Error:
                # The authoritative replacement has committed. Queries still
                # validate each hit, and startup repairs the derived index.
                logger.warning("Deferred OCR cleanup for %d replaced images", len(changed))
        return {
            "status": "DONE",
            "media_id": saved_id,
            "sha256": sha256_hex,
            "ext": ext,
            "mime_type": mime,
            "width": width,
            "height": height,
            "byte_size": len(stored_orig),
            "revived": revived,
            "orig_path": orig_path,
            "thumb_path": thumb_path,
        }

    def pick_pending_batch(self, limit: int = 8) -> list[dict[str, Any]]:
        now = int(time.time() * 1000)
        return self.archive_db.read(
            lambda conn: [
                dict(r)
                for r in conn.execute(
                    """
                    SELECT id, url, retry_count
                    FROM media_map
                    WHERE status = 'PENDING' AND next_retry_at <= ?
                    ORDER BY id ASC LIMIT ?
                    """,
                    (now, int(limit)),
                ).fetchall()
            ]
        )

    def resolve_stored_file(self, sha256_hex: str, *, thumb: bool = False) -> tuple[Path, str] | None:
        row = self.archive_db.read(
            lambda conn: conn.execute(
                "SELECT sha256, ext, mime_type, thumb_ready FROM media_map WHERE sha256 = ? AND status = 'DONE' LIMIT 1",
                (sha256_hex.lower(),),
            ).fetchone()
        )
        if row is None:
            return None
        if thumb and int(row["thumb_ready"]) == 1:
            p = safe_media_path(self.paths.media_thumb_dir, str(row["sha256"]), "webp")
            if p.is_file():
                return p, "image/webp"
        p = safe_media_path(self.paths.media_orig_dir, str(row["sha256"]), str(row["ext"]))
        if p.is_file():
            return p, str(row["mime_type"] or "application/octet-stream")
        return None
