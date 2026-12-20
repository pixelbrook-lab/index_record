from __future__ import annotations

import asyncio
import ipaddress
import json
import threading
import time
from dataclasses import dataclass
from typing import Any

from fastapi import Depends, HTTPException, Request, status

from app.config import DataPaths, SettingsManager
from app.services.library_index import LibraryIndex
from app.services.vault import Vault
from app.db.archive_db import ArchiveDB
from app.db.archive_identity import ArchiveGuard
from app.db.fts_db import SearchFtsDB
from app.search.embedder import EmbeddingClient
from app.search.hybrid_search import HybridSearchService
from app.search.vector_store import VectorStoreManager
from app.security import LoginRateLimiter, hash_token, sanitize_external_url
from app.services.content_render import (
    default_proxy_url,
    render_clean_markdown,
    render_safe_html,
)
from app.workers.manager import WorkerManager

SESSION_COOKIE_NAME = "irnas_session"
_TOKEN_TOUCH_THROTTLE_MS = 60_000
_token_last_touch_lock = threading.Lock()
_token_last_touch: dict[int, int] = {}


@dataclass
class AuthPrincipal:
    kind: str  # "session" | "bearer"
    subject: str
    token_id: int | None = None


class AppContainer:
    def __init__(
        self,
        paths: DataPaths,
        settings_manager: SettingsManager,
        archive_db: ArchiveDB,
        fts_db: SearchFtsDB,
        vector_store: VectorStoreManager,
        embedder: EmbeddingClient,
        search_service: HybridSearchService,
        worker_manager: WorkerManager,
        rate_limiter: LoginRateLimiter,
    ):
        self.paths = paths
        self.library = LibraryIndex(paths)
        self.settings_manager = settings_manager
        self.archive_db = archive_db
        self.fts_db = fts_db
        self.vector_store = vector_store
        self.embedder = embedder
        self.search_service = search_service
        self.worker_manager = worker_manager
        self.rate_limiter = rate_limiter
        self.image_search_lock = asyncio.Semaphore(1)
        self.vault = Vault(self)


def get_container(request: Request) -> AppContainer:
    container = getattr(request.app.state, "container", None)
    if container is None:
        raise RuntimeError("Application container is not initialized")
    return container


def _is_trusted_proxy_peer(peer_host: str) -> bool:
    if not peer_host:
        return False
    try:
        ip = ipaddress.ip_address(peer_host.split("%", 1)[0])
        if isinstance(ip, ipaddress.IPv6Address) and ip.ipv4_mapped is not None:
            ip = ip.ipv4_mapped
        return ip.is_loopback or ip.is_private or ip.is_link_local
    except ValueError:
        return False


def _parse_valid_ip(raw: str) -> str | None:
    cleaned = (raw or "").strip()
    if not cleaned:
        return None
    try:
        ip = ipaddress.ip_address(cleaned.split("%", 1)[0])
        if isinstance(ip, ipaddress.IPv6Address) and ip.ipv4_mapped is not None:
            ip = ip.ipv4_mapped
        return str(ip)
    except ValueError:
        return None


def get_client_ip(request: Request, trust_proxy: bool = False) -> str:
    peer = request.client.host if request.client else "unknown"
    if trust_proxy and _is_trusted_proxy_peer(peer):
        # Prefer rightmost non-private hop in X-Forwarded-For (appended by trusted reverse proxy,
        # immune to client-forged leftmost XFF entries or unstripped X-Real-IP headers).
        xff = request.headers.get("x-forwarded-for", "").strip()
        if xff:
            parts = [_parse_valid_ip(p) for p in xff.split(",")]
            valid_parts = [p for p in parts if p is not None]
            for hop in reversed(valid_parts):
                if not _is_trusted_proxy_peer(hop):
                    return hop
            if valid_parts:
                return valid_parts[-1]
        xri = _parse_valid_ip(request.headers.get("x-real-ip", ""))
        if xri:
            return xri
    return peer


def is_https_request(request: Request, trust_proxy: bool = False) -> bool:
    if request.url.scheme == "https":
        return True
    peer = request.client.host if request.client else ""
    if trust_proxy and _is_trusted_proxy_peer(peer):
        proto = request.headers.get("x-forwarded-proto", "").split(",")[0].strip().lower()
        if proto == "https":
            return True
    return False


def _authenticate_request(request: Request, container: AppContainer) -> AuthPrincipal | None:
    now = int(time.time() * 1000)

    # 1. Check Bearer Token (mobile / API clients)
    auth_header = request.headers.get("authorization", "").strip()
    if auth_header.lower().startswith("bearer "):
        raw_token = auth_header[7:].strip()
        if raw_token:
            thash = hash_token(raw_token)
            row = container.archive_db.read(
                lambda conn: conn.execute(
                    "SELECT id, name, revoked_at FROM api_tokens WHERE token_hash = ? LIMIT 1",
                    (thash,),
                ).fetchone()
            )
            if row is not None and int(row["revoked_at"]) == 0:
                tid = int(row["id"])
                should_touch = False
                with _token_last_touch_lock:
                    prev_touch = _token_last_touch.get(tid, 0)
                    if now - prev_touch >= _TOKEN_TOUCH_THROTTLE_MS:
                        _token_last_touch[tid] = now
                        should_touch = True
                if should_touch:
                    try:
                        container.archive_db.write(
                            lambda conn: conn.execute(
                                "UPDATE api_tokens SET last_used_at = ? WHERE id = ?",
                                (now, tid),
                            )
                        )
                    except Exception:
                        pass
                return AuthPrincipal(kind="bearer", subject=str(row["name"]), token_id=tid)
        return None

    # 2. Check HttpOnly Web Session Cookie
    session_token = request.cookies.get(SESSION_COOKIE_NAME, "").strip()
    if session_token:
        shash = hash_token(session_token)
        row = container.archive_db.read(
            lambda conn: conn.execute(
                "SELECT token_hash, expires_at FROM sessions WHERE token_hash = ? LIMIT 1",
                (shash,),
            ).fetchone()
        )
        if row is not None:
            if int(row["expires_at"]) > now:
                return AuthPrincipal(kind="session", subject="admin")
            # Cleanup expired session lazily
            try:
                container.archive_db.write(lambda conn: conn.execute("DELETE FROM sessions WHERE token_hash = ?", (shash,)))
            except Exception:
                pass
    return None


def require_auth(
    request: Request,
    container: AppContainer = Depends(get_container),
) -> AuthPrincipal:
    principal = _authenticate_request(request, container)
    if principal is None:
        raise HTTPException(
            status_code=status.HTTP_401_UNAUTHORIZED,
            detail="未登录或凭证无效",
        )
    return principal


def require_archive(
    request: Request,
    _: AuthPrincipal = Depends(require_auth),
    container: AppContainer = Depends(get_container),
) -> ArchiveGuard | None:
    """Optional precondition. Older clients sent neither header."""
    archive_id = request.headers.get("x-archive-id", "").strip()
    minimum = request.headers.get("x-archive-min-generation", "").strip()
    if not minimum and not archive_id:
        return None
    if minimum and (len(minimum) > 19 or not minimum.isascii() or not minimum.isdecimal()):
        raise HTTPException(status_code=422, detail="归档代数必须是非负整数")
    guard = ArchiveGuard(archive_id, int(minimum or 0))
    container.archive_db.identity(guard)
    return guard


def require_admin_session(
    request: Request,
    container: AppContainer = Depends(get_container),
) -> AuthPrincipal:
    """Least privilege: admin mutations (settings, token rotation, password) require Web admin session."""
    principal = _authenticate_request(request, container)
    if principal is None:
        raise HTTPException(status_code=status.HTTP_401_UNAUTHORIZED, detail="请先登录管理后台")
    if principal.kind != "session":
        raise HTTPException(status_code=status.HTTP_403_FORBIDDEN, detail="同步令牌无权执行管理员配置操作")
    return principal


def build_media_url_map(conn, record_ids: list[int]) -> dict[int, list[dict[str, Any]]]:
    if not record_ids:
        return {}
    placeholders = ",".join("?" for _ in record_ids)
    rows = conn.execute(
        f"""
        SELECT rm.record_id, m.id AS media_id, m.url, m.sha256, m.ext, m.status,
               m.width, m.height, m.thumb_ready, m.ocr_text
        FROM record_media rm
        JOIN media_map m ON m.id = rm.media_id
        WHERE rm.record_id IN ({placeholders})
        ORDER BY rm.position ASC
        """,
        record_ids,
    ).fetchall()
    out: dict[int, list[dict[str, Any]]] = {}
    for r in rows:
        item = dict(r)
        if item["status"] == "DONE" and item["sha256"]:
            item["orig_url"] = f"/api/v1/media/{item['sha256']}"
            item["thumb_url"] = f"/api/v1/media/{item['sha256']}?thumb=1"
        else:
            item["orig_url"] = default_proxy_url(item["url"], thumb=False)
            item["thumb_url"] = default_proxy_url(item["url"], thumb=True)
        out.setdefault(int(item["record_id"]), []).append(item)
    return out


def serialize_record(
    rec: dict[str, Any],
    *,
    media_items: list[dict[str, Any]] | None = None,
    include_rendered_html: bool = False,
    include_markdown: bool = False,
) -> dict[str, Any]:
    media = media_items or []
    url_to_local = {
        str(m["url"]): str(m["orig_url"])
        for m in media
        if m.get("status") == "DONE" and m.get("sha256")
    }

    def _rewrite_img(u: str) -> str:
        return url_to_local.get(u) or default_proxy_url(u, thumb=False)

    try:
        tags = json.loads(rec.get("tags_json") or "[]")
        if not isinstance(tags, list):
            tags = []
    except Exception:
        tags = []

    author_avatar = str(rec.get("author_avatar") or "")
    avatar_proxy = default_proxy_url(author_avatar, thumb=True) if author_avatar.startswith(("http://", "https://")) else ""

    plain_text = str(rec.get("plain_text") or "")
    snippet = " ".join(plain_text.split())[:160]
    payload: dict[str, Any] = {
        "id": int(rec["id"]),
        "clientRecordId": int(rec.get("client_record_id") or 0),
        "platform": rec["platform"],
        "recordType": rec["record_type"],
        "sourceApp": rec.get("source_app"),
        "platformId": rec["platform_id"],
        "title": rec["title"],
        "content": rec["content"],
        "contentFormat": rec["content_format"],
        "authorId": rec["author_id"],
        "authorName": rec["author_name"],
        "authorAvatar": author_avatar,
        "authorAvatarProxy": avatar_proxy,
        "sourceUrl": sanitize_external_url(str(rec.get("source_url") or "")),
        "parentId": rec["parent_id"],
        "publishTime": int(rec["publish_time"]),
        "captureTime": int(rec["capture_time"]),
        "extraMetadata": rec["extra_metadata"],
        "plainText": plain_text,
        "plainSnippet": snippet,
        "charCount": len(plain_text),
        "imageCount": int(rec.get("image_count") or 0),
        "isPrimary": bool(rec.get("is_primary", 1)),
        "isStarred": bool(rec.get("is_starred", 0)),
        "tags": tags,
        "media": media,
    }
    if include_rendered_html:
        payload["safeHtml"] = render_safe_html(
            str(rec.get("content") or ""),
            str(rec.get("content_format") or "plain_text"),
            image_url_rewriter=_rewrite_img,
        )
    if include_markdown:
        payload["cleanMarkdown"] = render_clean_markdown(rec)
    return payload
