"""Reading state is independent of capture timestamps and the synchronization ledger."""
from __future__ import annotations

import json
import time
from typing import Annotated, Literal

from fastapi import APIRouter, Depends, HTTPException, Query, Response
from pydantic import BaseModel, ConfigDict, Field, StringConstraints

from app.api.deps import AppContainer, get_container, require_archive
from app.db.archive_identity import ArchiveGuard, guard_write
from app.services.relations import _canonical_identity_id, _storage_ids_for_identity

router = APIRouter(prefix="/api/v1/library", tags=["reading"])
Guard = Annotated[ArchiveGuard | None, Depends(require_archive)]
Services = Annotated[AppContainer, Depends(get_container)]
Key = Annotated[str, StringConstraints(strip_whitespace=True, min_length=1, max_length=512, pattern=r"^[^\s\x00-\x1f]+$")]
Platform = Annotated[str, StringConstraints(strip_whitespace=True, min_length=1, max_length=64, pattern=r"^[a-zA-Z0-9_+-]+$")]
MAX_TIME = 253402300799999


def _now() -> int:
    return int(time.time() * 1000)


def _clock(value: int) -> int:
    # Don't let an incorrect device clock block future updates indefinitely.
    return min(value, _now() + 60_000)


def _aliases(platform: str, key: str) -> list[str]:
    if platform == "twitter" and key.startswith("twitter_status_"):
        key = "twitter_tweet_" + key.removeprefix("twitter_status_")
    return _storage_ids_for_identity(platform, key)


def _record(c, platform, key):
    candidates = _aliases(platform, key)
    marks = ",".join("?" for _ in candidates)
    return c.execute(
        f"""SELECT r.id,r.platform,r.platform_id,r.title,r.author_name,r.is_starred,
            r.tags_json,substr(r.plain_text,1,130) AS snippet,r.capture_time
            FROM records r WHERE platform=? AND platform_id IN ({marks})
            ORDER BY is_primary DESC,capture_time DESC,id DESC LIMIT 1""",
        [platform, *candidates],
    ).fetchone()


class Progress(BaseModel):
    model_config = ConfigDict(extra="forbid")
    platform: Platform
    topicId: Key
    platformId: Key
    floor: int | None = Field(None, ge=0, le=2_147_483_647)
    openedAt: int = Field(gt=0, le=MAX_TIME)
    seenThrough: int = Field(default=0, ge=0, le=MAX_TIME)


def _mark(row):
    if row is None:
        return None
    return dict(platform=row["platform"], topicId=row["topic_id"], platformId=row["platform_id"],
                openedAt=row["opened_at"], seenThrough=row["seen_through"], floor=row["floor"])


def _position(c, platform, topic):
    return c.execute("SELECT * FROM reading_progress WHERE platform=? AND topic_id=?", (platform, topic)).fetchone()


@router.get("/progress")
def get_progress(platform: Platform, topicId: Key, guard: Guard, services: Services, response: Response):
    response.headers["Cache-Control"] = "no-store"
    topic = _canonical_identity_id(platform, topicId)
    return {"ok": True, **services.archive_db.identity(guard), "progress": services.archive_db.read(lambda c: _mark(_position(c, platform, topic)))}


@router.put("/progress")
def put_progress(body: Progress, guard: Guard, services: Services):
    platform = body.platform
    topic = _canonical_identity_id(platform, body.topicId)
    target = _canonical_identity_id(platform, body.platformId)
    opened = _clock(body.openedAt)
    through = _clock(body.seenThrough)
    # A missing target or an index still catching up is a valid offline read.
    # Reject known cross-topic targets without requiring a full index refresh.
    if services.library.ready.is_set():
        with services.library.reader() as index:
            for key in _aliases(platform, target):
                row = index.execute(
                    """SELECT t.topic, t.partial FROM docs d JOIN topic_members t ON d.id=t.id
                       WHERE d.platform=? AND d.storage=?""", (platform, key)
                ).fetchone()
                if row and not row["partial"] and _canonical_identity_id(platform, row["topic"]) != topic:
                    raise HTTPException(422, "阅读位置不属于当前讨论")

    def save(c):
        guard_write(c, guard)
        c.execute(
            """INSERT INTO reading_progress(platform,topic_id,platform_id,floor,opened_at,seen_through)
               VALUES(?,?,?,?,?,?) ON CONFLICT(platform,topic_id) DO UPDATE SET
               platform_id=excluded.platform_id, floor=excluded.floor, opened_at=excluded.opened_at,
               seen_through=max(reading_progress.seen_through,excluded.seen_through)
               WHERE excluded.opened_at > reading_progress.opened_at""",
            (platform, topic, target, body.floor, opened, through)
        )
        return _mark(_position(c, platform, topic))

    return {"ok": True, "progress": services.archive_db.write(save)}


@router.get("/progress/recent")
def recent(guard: Guard, services: Services, response: Response, limit: int = Query(20, ge=1, le=80)):
    response.headers["Cache-Control"] = "no-store"

    def load(c):
        items = []
        for row in c.execute("SELECT * FROM reading_progress ORDER BY opened_at DESC,platform,topic_id LIMIT ?", (limit,)):
            mark = _mark(row)
            target = _record(c, row["platform"], row["platform_id"])
            root = _record(c, row["platform"], row["topic_id"])
            subject = root or target
            title = ((subject["title"] or subject["snippet"]) if subject else "")[:110]
            items.append({**mark, "title": title, "stored": target is not None})
        return items

    return {"ok": True, "items": services.archive_db.read(load)}


class Edit(BaseModel):
    model_config = ConfigDict(extra="forbid")
    platform: Platform
    platformId: Key
    changedAt: int = Field(gt=0, le=MAX_TIME)
    starred: bool | None = None
    later: bool | None = None
    tags: list[Annotated[str, StringConstraints(max_length=32)]] | None = Field(None, max_length=32)


def _summary(c, row):
    marks = c.execute("SELECT * FROM reading_marks WHERE record_id=?", (row["id"],)).fetchone()
    return {
        "platform": row["platform"], "platformId": _canonical_identity_id(row["platform"], row["platform_id"]),
        "id": row["id"], "title": row["title"][:180], "excerpt": row["snippet"], "author": row["author_name"],
        "captureTime": row["capture_time"], "starred": bool(row["is_starred"]),
        "later": bool(marks and marks["later"]), "tags": json.loads(row["tags_json"] or "[]"),
        "starredAt": marks["starred_at"] if marks else 0, "laterAt": marks["later_at"] if marks else 0,
        "tagsAt": marks["tags_at"] if marks else 0,
    }


@router.get("/collection")
def get_collection(platform: Platform, platformId: Key, guard: Guard, services: Services, response: Response):
    response.headers["Cache-Control"] = "no-store"

    def load(c):
        row = _record(c, platform, platformId)
        return _summary(c, row) if row else None

    return {"ok": True, **services.archive_db.identity(guard), "item": services.archive_db.read(load)}


@router.put("/collection")
def put_collection(body: Edit, guard: Guard, services: Services):
    if body.starred is None and body.later is None and body.tags is None:
        raise HTTPException(422, "请选择要更新的收藏项")
    stamp = _clock(body.changedAt)

    def save(c):
        guard_write(c, guard)
        row = _record(c, body.platform, body.platformId)
        if not row:
            raise HTTPException(404, "这条记录尚未同步到资料库")
        rid = row["id"]
        prev = _summary(c, row)
        c.execute("INSERT OR IGNORE INTO reading_marks(record_id) VALUES(?)", (rid,))
        if body.later is not None and stamp > prev["laterAt"]:
            c.execute("UPDATE reading_marks SET later=?,later_at=? WHERE record_id=?", (int(body.later), stamp, rid))
        starred, tags = prev["starred"], prev["tags"]
        if body.starred is not None and stamp > prev["starredAt"]:
            starred = body.starred
            c.execute("UPDATE reading_marks SET starred_at=? WHERE record_id=?", (stamp, rid))
        if body.tags is not None and stamp > prev["tagsAt"]:
            tags = list(dict.fromkeys(x.strip() for x in body.tags if x.strip()))
            c.execute("UPDATE reading_marks SET tags_at=? WHERE record_id=?", (stamp, rid))
        changed = starred != prev["starred"] or tags != prev["tags"]
        if changed:
            c.execute("UPDATE records SET is_starred=?,tags_json=?,updated_at=? WHERE id=?",
                      (int(starred), json.dumps(tags, ensure_ascii=False), _now(), rid))
        return _summary(c, _record(c, body.platform, body.platformId)), changed

    item, changed = services.archive_db.write(save)
    if changed:
        services.fts_db.update_record_meta_flags(item["id"], is_starred=int(item["starred"]), tags=item["tags"])
    return {"ok": True, "item": item}


@router.get("/collection/list")
def list_collection(
    guard: Guard, services: Services, response: Response,
    scope: Literal["starred", "later", "tagged", "all"] = "starred",
    tag: str = Query("", max_length=32),
    page: int = Query(0, ge=0, le=100_000),
    size: int = Query(40, ge=1, le=80),
):
    response.headers["Cache-Control"] = "no-store"
    where = {
        "starred": "r.is_starred=1", "later": "m.later=1", "tagged": "r.tags_json!='[]'",
        "all": "(r.is_starred=1 OR m.later=1 OR r.tags_json!='[]')",
    }[scope]
    values = []
    if tag.strip():
        where += " AND EXISTS (SELECT 1 FROM json_each(r.tags_json) WHERE value=?)"
        values.append(tag.strip())
    base = " FROM records r LEFT JOIN reading_marks m ON r.id=m.record_id WHERE " + where
    order = {"starred": "starred_at", "later": "later_at", "tagged": "tags_at"}.get(scope)
    order_by = f"coalesce(nullif(m.{order},0),r.updated_at) DESC,r.id DESC" if order else "r.id DESC"

    def load(c):
        count = c.execute("SELECT count(*)" + base, values).fetchone()[0]
        rows = c.execute(
            """SELECT r.id,r.platform,r.platform_id,r.title,r.author_name,r.is_starred,
               r.tags_json,substr(r.plain_text,1,130) AS snippet,r.capture_time""" + base +
            f" ORDER BY {order_by} LIMIT ? OFFSET ?",
            [*values, size, page * size],
        ).fetchall()
        return {"ok": True, "items": [_summary(c, r) for r in rows], "page": page, "size": size, "total": count}

    return services.archive_db.read(load)
