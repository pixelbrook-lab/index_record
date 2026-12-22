"""Scoped, read-only historical content and exact archived images."""

from __future__ import annotations

import hashlib
from typing import Annotated

from fastapi import APIRouter, Depends, HTTPException, Path, Query, Response
from fastapi.responses import FileResponse

from app.api.deps import AppContainer, get_container, require_archive
from app.db.archive_identity import ArchiveGuard, read_identity
from app.security import safe_media_path
from app.services.archive_history import read_history

router = APIRouter(prefix="/api/v1/library", tags=["history"])
Services = Annotated[AppContainer, Depends(get_container)]
Guard = Annotated[ArchiveGuard | None, Depends(require_archive)]
Platform = Annotated[str, Query(min_length=1, max_length=100)]
Key = Annotated[str, Query(alias="platformId", min_length=1, max_length=512)]
Version = Annotated[int, Path(ge=1, le=2**52)]


def _get(services, guard, platform, key, **args):
    def lookup(conn):
        with conn:
            conn.execute("BEGIN")
            read_identity(conn, guard)
            return read_history(conn, platform, key, **args)

    item = services.archive_db.read(lookup)
    if item is None:
        raise HTTPException(404, "找不到此内容的存档版本")
    return item


@router.get("/history")
def history(
    response: Response,
    platform: Platform,
    platform_id: Key,
    services: Services,
    guard: Guard,
    page: int = Query(0, ge=0, le=100000),
    size: int = Query(20, ge=1, le=80),
):
    response.headers["Cache-Control"] = "private, no-store"
    return _get(services, guard, platform, platform_id, page=page, size=size)


@router.get("/history/{version}")
def detail(
    response: Response,
    platform: Platform,
    platform_id: Key,
    version: Version,
    services: Services,
    guard: Guard,
):
    response.headers["Cache-Control"] = "private, no-store"
    return _get(services, guard, platform, platform_id, version=version, include_images=True)


@router.get("/history/{version}/images/{position}")
def image(
    platform: Platform,
    platform_id: Key,
    version: Version,
    position: Annotated[int, Path(ge=0)],
    services: Services,
    guard: Guard,
) -> FileResponse:
    item = _get(services, guard, platform, platform_id, version=version, include_images=True)["items"][0]
    images = item["images"]
    if position >= len(images) or images[position]["state"] != "stored":
        raise HTTPException(404, "此版本没有可核实的原图")
    sha, ext = images[position]["sha256"], images[position]["ext"]
    path = safe_media_path(services.paths.media_orig_dir, sha, ext)
    try:
        with path.open("rb") as stream:
            if hashlib.file_digest(stream, "sha256").hexdigest() != sha:
                raise HTTPException(409, "原图校验不一致")
    except OSError as exc:
        raise HTTPException(404, "归档文件缺失") from exc
    return FileResponse(
        path,
        media_type="image/" + ("jpeg" if ext == "jpg" else ext),
        headers={"Cache-Control": "private, no-store", "X-Content-Type-Options": "nosniff"},
    )
