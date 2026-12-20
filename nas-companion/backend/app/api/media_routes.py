from __future__ import annotations

from typing import Any

from fastapi import APIRouter, Depends, HTTPException, Query, Request, status
from fastapi.responses import FileResponse
from pydantic import BaseModel, Field

from app.api.deps import AppContainer, AuthPrincipal, get_container, require_archive, require_auth
from app.db.archive_identity import ArchiveGuard
from app.security import SHA256_HEX_RE, SecurityError, is_well_formed_http_url
from app.services.content_render import url_match_candidates

router = APIRouter(prefix="/api/v1/media", tags=["media"])


class MediaExistsRequest(BaseModel):
    urls: list[str] = Field(min_length=1, max_length=100)


@router.post("/exists")
def check_media_exists(
    body: MediaExistsRequest,
    _: ArchiveGuard | None = Depends(require_archive),
    container: AppContainer = Depends(get_container),
) -> dict[str, Any]:
    """Batch check whether image URLs are already archived on NAS before mobile relay uploads."""
    result = container.worker_manager.media_worker.check_urls_existing(body.urls)
    return {"ok": True, **result}


@router.post("/upload")
async def upload_relayed_media(
    request: Request,
    url: str = Query(min_length=8, max_length=4096),
    expected: ArchiveGuard | None = Depends(require_archive),
    container: AppContainer = Depends(get_container),
) -> dict[str, Any]:
    """
    Receive raw image bytes relayed from mobile host app (zero cookies transmitted).
    Verifies image integrity, stores deduplicated original + WebP thumb, revives GONE/403 items,
    and schedules OCR + visual indexing.
    """
    settings = container.settings_manager.get()
    max_bytes = max(1024 * 1024, int(settings.workers.max_image_bytes))
    cl_header = request.headers.get("content-length", "").strip()
    if cl_header.isdigit() and int(cl_header) > max_bytes:
        raise HTTPException(
            status_code=status.HTTP_413_REQUEST_ENTITY_TOO_LARGE,
            detail=f"上传图片超过单张上限 ({max_bytes} bytes)",
        )

    buf = bytearray()
    async for chunk in request.stream():
        buf.extend(chunk)
        if len(buf) > max_bytes:
            raise HTTPException(
                status_code=status.HTTP_413_REQUEST_ENTITY_TOO_LARGE,
                detail=f"上传图片超过单张上限 ({max_bytes} bytes)",
            )

    try:
        res = await container.worker_manager.media_worker.ingest_uploaded_media(
            url.strip(),
            bytes(buf),
            settings,
            expected=expected,
        )
    except SecurityError as exc:
        raise HTTPException(status_code=status.HTTP_400_BAD_REQUEST, detail=str(exc))

    return {
        "ok": True,
        "status": res["status"],
        "mediaId": res["media_id"],
        "sha256": res["sha256"],
        "ext": res["ext"],
        "mimeType": res["mime_type"],
        "width": res["width"],
        "height": res["height"],
        "byteSize": res["byte_size"],
        "revived": res["revived"],
    }


@router.get("/proxy")
async def media_proxy(
    url: str = Query(min_length=8, max_length=4096),
    thumb: int = Query(default=0),
    force_retry: int = Query(default=0),
    _: ArchiveGuard | None = Depends(require_archive),
    container: AppContainer = Depends(get_container),
) -> FileResponse:
    """
    Zero-tracking同源媒体代理：
    1. 优先命中已归档的本地原图 / WebP 缩略图
    2. 未命中或 force_retry=1 时经过严格 SSRF 校验 + 平台防盗链头直连原图源抓取并落盘归档
    """
    clean_url = url.strip()
    if not is_well_formed_http_url(clean_url):
        raise HTTPException(status_code=status.HTTP_400_BAD_REQUEST, detail="非法图片 URL")
    candidates = url_match_candidates(clean_url)
    placeholders = ",".join("?" for _ in candidates)
    existing = container.archive_db.read(
        lambda conn: conn.execute(
            f"SELECT id, sha256, status FROM media_map WHERE url IN ({placeholders}) ORDER BY CASE WHEN status='DONE' THEN 0 ELSE 1 END, id ASC LIMIT 1",
            tuple(candidates),
        ).fetchone()
    )
    want_thumb = thumb == 1
    if force_retry == 0 and existing is not None and existing["status"] == "DONE" and existing["sha256"]:
        resolved = container.worker_manager.media_worker.resolve_stored_file(str(existing["sha256"]), thumb=want_thumb)
        if resolved is not None:
            file_path, media_type = resolved
            return FileResponse(
                path=str(file_path),
                media_type=media_type,
                headers={"Cache-Control": "private, max-age=86400"},
            )

    media_id = int(existing["id"]) if existing is not None else None
    result = await container.worker_manager.media_worker.fetch_and_archive_url(
        url.strip(),
        container.settings_manager.get(),
        media_id=media_id,
    )
    if result.get("status") == "DONE":
        target = result["thumb_path"] if want_thumb else result["orig_path"]
        mime = "image/webp" if want_thumb else result["mime_type"]
        return FileResponse(
            path=str(target),
            media_type=mime,
            headers={"Cache-Control": "private, max-age=86400"},
        )

    err = result.get("error") or "无法代理该图片"
    code = status.HTTP_403_FORBIDDEN if "SSRF" in err or "拒绝" in err else status.HTTP_502_BAD_GATEWAY
    if result.get("status") == "GONE" and "HTTP 404" in err:
        code = status.HTTP_404_NOT_FOUND
    raise HTTPException(status_code=code, detail=err)


@router.get("/{sha256_hex}")
def serve_archived_media(
    sha256_hex: str,
    thumb: int = Query(default=0),
    _: AuthPrincipal = Depends(require_auth),
    container: AppContainer = Depends(get_container),
) -> FileResponse:
    if not SHA256_HEX_RE.match(sha256_hex.lower()):
        raise HTTPException(status_code=status.HTTP_400_BAD_REQUEST, detail="非法媒体标识")
    try:
        resolved = container.worker_manager.media_worker.resolve_stored_file(sha256_hex.lower(), thumb=(thumb == 1))
    except SecurityError as exc:
        raise HTTPException(status_code=status.HTTP_400_BAD_REQUEST, detail=str(exc))
    if resolved is None:
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="媒体尚未归档或不存在")
    file_path, media_type = resolved
    return FileResponse(
        path=str(file_path),
        media_type=media_type,
        headers={"Cache-Control": "private, max-age=31536000, immutable"},
    )
