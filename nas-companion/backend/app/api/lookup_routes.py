"""Authenticated, read-only Android lookups. No admin session or web index rebuild required."""

from __future__ import annotations

import asyncio
import base64
import io
from contextlib import contextmanager
from typing import Annotated, Literal

from fastapi import APIRouter, Depends, Header, HTTPException, Request, Response
from PIL import Image
from pydantic import BaseModel, ConfigDict, Field

from app.api.deps import AppContainer, get_container, require_archive
from app.api.preservation_routes import image_body
from app.db.archive_identity import ArchiveGuard, read_identity
from app.security import SecurityError, safe_media_path
from app.services.archive_lookup import lookup_url, match_versions, read_version
from app.services.picture_search import find_pictures


def _private(response: Response):
    response.headers["Cache-Control"] = "private, no-store"


router = APIRouter(prefix="/search", dependencies=[Depends(_private)])
Services = Annotated[AppContainer, Depends(get_container)]
Guard = Annotated[ArchiveGuard | None, Depends(require_archive)]


class Body(BaseModel):
    model_config = ConfigDict(extra="forbid", str_strip_whitespace=True)


class Link(Body):
    url: str = Field(min_length=1, max_length=2048)


class History(Body):
    query: str = Field(min_length=1, max_length=256)
    offset: int = Field(default=0, ge=0, le=3_000_000)


class Version(Body):
    id: int = Field(ge=1, le=2**52)
    digest: str = Field(pattern=r"^[0-9a-f]{64}$")
    platform: str = Field(min_length=1, max_length=100)
    platformId: str = Field(min_length=1, max_length=512)
    offset: int = Field(default=0, ge=0, le=2**31 - 1)


class Warm(Body):
    sources: list[Literal["TEXT_SEMANTIC", "IMAGE_VISUAL"]] = Field(
        min_length=1, max_length=2
    )


@contextmanager
def _open(services, guard):
    with services.library.reader() as c:
        c.execute("BEGIN")
        yield c, read_identity(c, guard)


@router.post("/url")
def lookup(body: Link, services: Services, guard: Guard):
    with _open(services, guard) as (c, identity):
        return {**identity, "items": lookup_url(c, body.url)}


@router.post("/history")
def history(body: History, services: Services, guard: Guard):
    with _open(services, guard) as (c, identity):
        return {**identity, **match_versions(c, body.query, body.offset)}


@router.post("/history/read")
def version(body: Version, services: Services, guard: Guard):
    with _open(services, guard) as (c, identity):
        result = read_version(c, body)
        if result is None:
            raise HTTPException(404, "历史版本已变化，请重新搜索")
        return {**identity, **result}


def _add_previews(services, items):
    """Return small comparison tiles from archived thumbnails only. Never fetch originals."""
    for item in items:
        try:
            path = safe_media_path(services.paths.media_thumb_dir, item["sha"], "webp")
            with Image.open(path, formats=["WEBP"]) as image:
                if image.width * image.height > 4_000_000:
                    continue
                image.thumbnail((144, 144))
                out = io.BytesIO()
                image.convert("RGB").save(out, format="JPEG", quality=75)
                item["preview"] = base64.b64encode(out.getvalue()).decode("ascii")
        except (OSError, SecurityError, ValueError, Image.DecompressionBombError):
            continue


@router.post("/pictures")
async def pictures(
    request: Request,
    services: Services,
    guard: Guard,
    original_sha: Annotated[
        str | None, Header(alias="x-original-sha256", pattern=r"^[0-9a-f]{64}$")
    ] = None,
    visual: bool = True,
):
    # Bound concurrent decoding AND buffering, and never invoke an external embedding service.
    async with services.image_search_lock:
        raw = await image_body(request, services)
        try:
            result = await find_pictures(
                services,
                raw=raw,
                use_remote=False,
                limit=18,
                original_sha=original_sha,
                source_limit=12,
                visual=visual,
            )
            await asyncio.to_thread(_add_previews, services, result["items"])
        except (OSError, ValueError, SecurityError):
            raise HTTPException(422, "图片无法解析或超过限制")
    identity = await asyncio.to_thread(services.archive_db.identity, guard)
    return {**identity, **result}


@router.post("/warmup", status_code=202)
async def warmup(body: Warm, services: Services, guard: Guard):
    # Do not await model initialization on the endpoint. Actual searches can start immediately.
    identity = await asyncio.to_thread(services.archive_db.identity, guard)
    active = await asyncio.to_thread(services.vector_store.active_info)
    started = services.embedder.schedule_warmup(
        services.settings_manager.get(), active, body.sources
    )
    return {**identity, "started": started}
