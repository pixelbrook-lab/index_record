"""Explicit human activity. Listing, preloading and MCP reads have no write path."""

from __future__ import annotations

from contextlib import contextmanager
from typing import Literal
from uuid import UUID

from fastapi import APIRouter, HTTPException, Query, Response
from pydantic import BaseModel, ConfigDict, Field

from app.api.reading_routes import MAX_TIME, Guard, Key, Platform, Services, _clock
from app.db.archive_identity import guard_write, read_identity
from app.services import reading_activity as activity
from app.services.relations import _canonical_identity_id as canonical

router = APIRouter(prefix="/api/v1/library", tags=["reading"])


class Topic(BaseModel):
    model_config = ConfigDict(extra="forbid")
    platform: Platform
    topicId: Key


class Visit(Topic):
    eventId: UUID
    platformId: Key
    openedAt: int = Field(gt=0, le=MAX_TIME)
    source: Literal["android", "web", "host"]


class Visits(BaseModel):
    model_config = ConfigDict(extra="forbid")
    visits: list[Visit] = Field(min_length=1, max_length=100)


class Follow(Topic):
    state: Literal["default", "followed", "muted"]
    changedAt: int = Field(gt=0, le=MAX_TIME)
    platformId: Key | None = None
    offline: bool = False


@contextmanager
def _library(services, guard):
    with services.library.reader() as c:
        c.execute("BEGIN")
        identity = read_identity(c, guard)
        if not c.execute("SELECT 1 FROM meta WHERE k='graph' AND v=1").fetchone():
            raise HTTPException(503, "正在更新讨论目录，请稍后重试")
        yield c, identity


def _validate(services, guard, items):
    if not guard or not guard.archive_id:
        raise HTTPException(422, "写入阅读活动前请确认资料库")
    # A visit can arrive before the synced article. Reject an established,
    # conflicting membership without blocking an incomplete/offline receipt.
    if services.library.ready.is_set() and not services.library.error:
        with services.library.reader() as c:
            c.execute("BEGIN")
            if not c.execute("SELECT 1 FROM meta WHERE k='graph' AND v=1").fetchone():
                return
            for item in items:
                if item.platformId:
                    member = activity.membership(c, item.platform, item.platformId)
                    if member and not member[1] and member[0] != canonical(item.platform, item.topicId):
                        raise HTTPException(422, "打开的内容不属于该主题")


@router.put("/visits")
def put_visits(body: Visits, guard: Guard, services: Services):
    _validate(services, guard, body.visits)

    def save(c):
        guard_write(c, guard)
        for v in body.visits:
            platform = v.platform
            target = canonical(platform, v.platformId)
            topic = canonical(platform, v.topicId)
            key = str(v.eventId)
            changed = c.execute(
                """INSERT INTO reading_visits(event_id,platform,topic_id,platform_id,source,opened_at)
                   VALUES (?,?,?,?,?,?) ON CONFLICT(event_id) DO NOTHING""",
                (key, platform, topic, target, v.source, _clock(v.openedAt)),
            ).rowcount
            if not changed:
                previous = c.execute(
                    "SELECT platform,topic_id,platform_id,source FROM reading_visits WHERE event_id=?", (key,)
                ).fetchone()
                if tuple(previous) != (platform, topic, target, v.source):
                    raise HTTPException(409, "这次访问的编号已用于另一条内容")
        return read_identity(c)

    identity = services.archive_db.write(save)
    return {"ok": True, **identity, "accepted": [str(v.eventId) for v in body.visits]}


@router.get("/focus")
def get_focus(
    platform: Platform,
    guard: Guard,
    services: Services,
    response: Response,
    topicId: Key | None = None,
    platformId: Key | None = None,
):
    response.headers["Cache-Control"] = "no-store"
    with _library(services, guard) as (c, identity):
        if not topicId:
            if not platformId:
                raise HTTPException(422, "缺少主题或记录编号")
            member = activity.membership(c, platform, platformId)
            if not member:
                raise HTTPException(404, "该记录暂未加入讨论目录")
            topicId = member[0]
        return {
            "ok": True,
            **identity,
            "item": activity.topic_focus(c, platform=platform, topic_id=topicId, include_hidden=True),
        }


@router.put("/focus")
def put_focus(body: Follow, guard: Guard, services: Services):
    _validate(services, guard, [body])
    platform = body.platform
    topic = canonical(platform, body.topicId)
    target = canonical(platform, body.platformId or topic)

    def save(c):
        guard_write(c, guard)
        activity.edit_focus(
            c, platform, topic, target, body.state, _clock(body.changedAt), offline=body.offline
        )

    services.archive_db.write(save)
    with _library(services, guard) as (c, identity):
        return {
            "ok": True,
            **identity,
            "item": activity.topic_focus(c, platform=platform, topic_id=topic, include_hidden=True),
        }


@router.get("/focus/list")
def list_focus(
    guard: Guard,
    services: Services,
    response: Response,
    scope: activity.Scope = "followed",
    page: int = Query(0, ge=0, le=100_000),
    size: int = Query(40, ge=1, le=80),
):
    response.headers["Cache-Control"] = "no-store"
    with _library(services, guard) as (c, identity):
        return {
            "ok": True,
            **identity,
            **activity.focus_list(c, scope=scope, page=page, size=size, include_hidden=True),
        }


@router.get("/changes")
def list_changes(
    platform: Platform,
    topicId: Key,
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
            **activity.topic_changes(
                c, platform=platform, topic_id=topicId, page=page, size=size, include_hidden=True
            ),
        }
