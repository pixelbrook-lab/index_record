from __future__ import annotations

from typing import Any
from urllib.parse import urlsplit

from fastapi import APIRouter, Depends, HTTPException, Query, Request, status
from fastapi.responses import FileResponse
from pydantic import BaseModel, Field

from app.api.deps import (
    AppContainer,
    AuthPrincipal,
    get_container,
    require_archive,
    require_auth,
)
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
            f"SELECT id, sha256, status, last_error FROM media_map WHERE url IN ({placeholders}) ORDER BY CASE WHEN status='DONE' THEN 0 ELSE 1 END, id ASC LIMIT 1",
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

    # The forum denied an earlier attempt. Rendering the same floor should
    # not cause another origin request. A phone upload or explicit retry can repair it.
    if (not force_retry and existing is not None and existing["status"] == "GONE"
            and "403" in str(existing["last_error"])
            and urlsplit(clean_url).hostname in {"img.stage1st.com", "img.saraba1st.com"}):
        raise HTTPException(404, "源站拒绝访问，可从手机或缺图修复页补入原图")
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


class StoredImage(BaseModel):
    url: str = Field(min_length=8, max_length=4096)


def _lookup_media_batch(conn, urls: list[str]):
    """One indexed lookup per request. Keep input order, duplicates and per-URL priority."""
    variants: dict[str, list[str]] = {}
    for url in urls:
        if url not in variants:
            if not is_well_formed_http_url(url):
                raise HTTPException(422, "无效的图片地址")
            variants[url] = url_match_candidates(url)
    # At most 100 inputs and four CDN spellings per input. Signed URLs stay distinct.
    candidates = list(dict.fromkeys(key for group in variants.values() for key in group))
    if not candidates:
        return []
    marks = ",".join("?" for _ in candidates)
    matches = {
        row["url"]: row
        for row in conn.execute(
            f"SELECT url, id, status, sha256, last_error FROM media_map WHERE url IN ({marks})",
            candidates,
        )
    }
    selected = {}
    for url, group in variants.items():
        selected[url] = min(
            (matches[key] for key in group if key in matches),
            key=lambda row: (row["status"] != "DONE", row["url"] != url, row["id"]),
            default=None,
        )
    return [selected[url] for url in urls]


@router.post("/status")
def get_media_status(body: MediaExistsRequest, expected: ArchiveGuard | None = Depends(require_archive),
                     container: AppContainer = Depends(get_container)):
    """Check only local archive files. Do not probe the origin or return signed URL parameters."""
    if any(len(u)>4096 for u in body.urls):
        raise HTTPException(422, "图片地址过长")
    rows = container.archive_db.read(lambda c: _lookup_media_batch(c, [u.strip() for u in body.urls]))
    result = []
    checked: dict[str, bool] = {}
    for row in rows:
        state = "missing"
        if row:
            if row["status"] == "DONE" and row["sha256"]:
                digest = row["sha256"]
                if digest not in checked:
                    checked[digest] = bool(container.worker_manager.media_worker.resolve_stored_file(digest, thumb=False))
                if checked[digest]:
                    state = "stored"
            elif "403" in row["last_error"]:
                state = "denied"
            elif row["status"] == "PENDING":
                state = "pending"
            elif row["status"] == "FAILED":
                state = "retry"
        result.append(state)
    return {"ok": True, "states": result, **container.archive_db.identity(expected)}


@router.post("/stored")
def get_stored_image(body: StoredImage, expected: ArchiveGuard | None = Depends(require_archive),
                     container: AppContainer = Depends(get_container)) -> FileResponse:
    """Only serve already archived bytes. A share operation must never trigger a new download."""
    row = container.archive_db.read(lambda c: _lookup_media_batch(c, [body.url.strip()])[0])
    if not row or row["status"] != "DONE" or not row["sha256"]:
        raise HTTPException(404, "资料库中没有此原图")
    media = container.worker_manager.media_worker.resolve_stored_file(row["sha256"], thumb=False)
    if media is None:
        raise HTTPException(404, "资料库中缺少此文件")
    container.archive_db.identity(expected)
    return FileResponse(media[0], media_type=media[1], headers={"Cache-Control":"private, no-store"})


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
