"""Archive-bound subscription to an individual reply or its quoted branch."""

from __future__ import annotations

from fastapi import APIRouter, HTTPException, Query, Response
from pydantic import BaseModel, ConfigDict, Field

from app.api.activity_routes import _library
from app.api.reading_routes import MAX_TIME, Guard, Key, Platform, Services, _now
from app.db.archive_identity import guard_write, read_identity
from app.services import discussion_branches as branches
from app.services.relations import _canonical_identity_id as canonical

router = APIRouter(prefix="/api/v1/library", tags=["reading"])


class EditBranch(BaseModel):
    model_config = ConfigDict(extra="forbid")
    platform: Platform
    platformId: Key
    followed: bool
    expectedFollowedAt: int = Field(ge=0, le=MAX_TIME)


@router.put("/branches")
def edit_branch(body: EditBranch, guard: Guard, services: Services, response: Response):
    """Server timestamps avoid cross-device skew. Repeated PUTs retain the original baseline."""
    if not guard or not guard.archive_id:
        raise HTTPException(422, "关注前请先确认资料库")
    response.headers["Cache-Control"] = "no-store"
    platform, key = body.platform, canonical(body.platform, body.platformId)
    if body.followed:
        with _library(services, guard) as (c, _):
            anchor = branches._anchor(c, platform, key)
            if not anchor:
                raise HTTPException(404, "请等这条内容加入讨论目录后重试")

    def save(c):
        guard_write(c, guard)
        row = c.execute(
            "SELECT followed_at FROM branch_focus WHERE platform=? AND platform_id=?",
            (platform, key),
        ).fetchone()
        if bool(row) == body.followed:
            return read_identity(c), row[0] if row else 0
        if (row[0] if row else 0) != body.expectedFollowedAt:
            raise HTTPException(409, "关注状态已变化，请刷新后重试")
        if body.followed:
            if not c.execute(
                "SELECT 1 FROM records WHERE id=? AND platform=?",
                (anchor["id"], platform),
            ).fetchone():
                raise HTTPException(409, "原记录已变化，请刷新后重试")
            stamp = _now()
            c.execute(
                "INSERT INTO branch_focus VALUES (?,?,?,coalesce((SELECT max(id) FROM records),0))",
                (platform, key, stamp),
            )
        else:
            stamp = 0
            c.execute(
                "DELETE FROM branch_focus WHERE platform=? AND platform_id=?",
                (platform, key),
            )
        return read_identity(c), stamp

    identity, at = services.archive_db.write(save)
    return {"ok": True, **identity, "followedAt": at, "followed": bool(at)}


@router.get("/branches")
def list_branches(
    guard: Guard,
    services: Services,
    response: Response,
    page: int = Query(0, ge=0, le=100_000),
    size: int = Query(40, ge=1, le=80),
):
    response.headers["Cache-Control"] = "no-store"
    with _library(services, guard) as (c, identity):
        return {
            "ok": True,
            **identity,
            **branches.branch_list(c, page=page, size=size, include_hidden=True),
        }


@router.get("/branches/view")
def branch_view(
    platform: Platform,
    platformId: Key,
    guard: Guard,
    services: Services,
    response: Response,
    scope: branches.Scope = "branch",
    mode: branches.Mode = "all",
    since: int = Query(0, ge=0, le=MAX_TIME),
    filterBy: branches.Filter = "all",
    page: int = Query(0, ge=0, le=100_000),
    size: int = Query(40, ge=1, le=80),
):
    response.headers["Cache-Control"] = "no-store"
    with _library(services, guard) as (c, identity):
        try:
            result = branches.branch_page(
                c,
                platform=platform,
                platform_id=platformId,
                scope=scope,
                mode=mode,
                since=since,
                filter_by=filterBy,
                page=page,
                size=size,
                include_hidden=True,
            )
        except LookupError as exc:
            raise HTTPException(404, str(exc)) from exc
        return {"ok": True, **identity, **result}
