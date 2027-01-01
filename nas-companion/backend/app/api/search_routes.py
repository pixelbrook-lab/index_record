from __future__ import annotations

import asyncio
from typing import Any, Literal

from fastapi import APIRouter, Depends, Response
from pydantic import BaseModel, Field

from app.api.deps import AppContainer, get_container, require_archive
from app.api.lookup_routes import router as lookup_router
from app.db.archive_identity import ArchiveGuard
from app.search.hybrid_search import ALL_SOURCES, SearchRequestParams

router = APIRouter(prefix="/api/v1", tags=["search"])
router.include_router(lookup_router)


class SearchPayload(BaseModel):
    query: str = ""
    sources: list[str] = Field(default_factory=lambda: list(ALL_SOURCES))
    limit: int = Field(default=60, ge=1, le=200)
    offset: int = Field(default=0, ge=0, le=599)
    webPage: bool = False
    groupThreads: bool = False
    groupTopics: bool = False
    includeThreadContext: bool = False
    startMillis: int | None = None
    endMillis: int | None = None
    platforms: list[str] = Field(default_factory=list)
    types: list[str] = Field(default_factory=list)
    onlyPrimary: bool = False
    onlyWithImages: bool = False
    onlyStarred: bool = False
    tag: str | None = None
    author: str | None = None
    sort: Literal["relevance", "capture_desc", "capture_asc", "publish_desc"] = "relevance"


@router.get("/search/facets")
def get_search_facets(
    response: Response,
    expected: ArchiveGuard | None = Depends(require_archive),
    container: AppContainer = Depends(get_container),
) -> dict[str, Any]:
    response.headers["Cache-Control"] = "no-store"
    return container.archive_db.search_facets(expected)


@router.post("/search")
async def hybrid_search_endpoint(
    body: SearchPayload,
    expected: ArchiveGuard | None = Depends(require_archive),
    container: AppContainer = Depends(get_container),
) -> dict[str, Any]:
    grouped = body.groupThreads or body.groupTopics
    grouping = grouped and (container.library.thread is None or container.library.ready.is_set())
    params = SearchRequestParams(
        query=body.query,
        sources=body.sources,
        limit=body.limit,
        offset=body.offset,
        start_millis=body.startMillis,
        end_millis=body.endMillis,
        platforms=body.platforms,
        types=body.types,
        only_primary=body.onlyPrimary,
        only_with_images=body.onlyWithImages,
        only_starred=body.onlyStarred,
        tag=body.tag,
        author=body.author,
        sort=body.sort,
        web=body.webPage or grouped,
        group_topics=body.groupTopics,
        group_index=container.library if grouping else None,
    )
    response = await container.search_service.search(params, container.settings_manager.get())
    if body.includeThreadContext and response["results"]:
        response["contextPending"] = await asyncio.to_thread(container.library.attach_context, response["results"])
    response.update(await asyncio.to_thread(container.archive_db.identity, expected))
    if grouped and not grouping:
        response["error_message"] = "资料索引正在准备，先显示逐条结果。稍后可再点按讨论。"
        response["groupingPending"] = True
    return response
