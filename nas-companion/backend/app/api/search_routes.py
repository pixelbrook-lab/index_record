from __future__ import annotations

from typing import Any, Literal

from fastapi import APIRouter, Depends
from pydantic import BaseModel, Field

from app.api.deps import AppContainer, AuthPrincipal, get_container, require_auth
from app.search.hybrid_search import ALL_SOURCES, SearchRequestParams

router = APIRouter(prefix="/api/v1", tags=["search"])


class SearchPayload(BaseModel):
    query: str = ""
    sources: list[str] = Field(default_factory=lambda: list(ALL_SOURCES))
    limit: int = Field(default=60, ge=1, le=200)
    offset: int = Field(default=0, ge=0, le=599)
    webPage: bool = False
    groupThreads: bool = False
    groupTopics: bool = False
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


@router.post("/search")
async def hybrid_search_endpoint(
    body: SearchPayload,
    _: AuthPrincipal = Depends(require_auth),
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
    if grouped and not grouping:
        response["error_message"] = "资料索引正在准备，先显示逐条结果。稍后可再点按讨论。"
        response["groupingPending"] = True
    return response
