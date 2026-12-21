"""Reading state is independent of capture timestamps and the synchronization ledger."""
from __future__ import annotations

import time
from typing import Annotated, Literal

from fastapi import APIRouter, Depends, HTTPException, Query, Response
from pydantic import BaseModel, ConfigDict, Field, StringConstraints

from app.api.deps import AppContainer, get_container, require_archive
from app.db.archive_identity import ArchiveGuard, guard_write
from app.services.reading_flags import roles, flags, apply_flags, publish_flags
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


def _summary(c, row, stored_roles=None):
    if stored_roles is None:
        stored_roles = roles(c, row["platform"], row["platform_id"])
    return {
        "platform": row["platform"], "platformId": _canonical_identity_id(row["platform"], row["platform_id"]),
        "id": row["id"], "title": row["title"][:180], "excerpt": row["snippet"], "author": row["author_name"],
        "captureTime": row["capture_time"],
        **flags(stored_roles),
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
        labels = list(dict.fromkeys(t.strip() for t in body.tags if t.strip())) if body.tags is not None else None
        _, changed = apply_flags(
            c, roles(c, body.platform, body.platformId), stamp=stamp,
            starred=body.starred, later=body.later, tags=labels,
        )
        return _summary(c, row), changed

    item, changed = services.archive_db.write(save)
    publish_flags(services, item, changed)
    return {"ok": True, "item": item}


_CANDIDATES = {
    "starred": "SELECT id FROM records WHERE is_starred=1",
    "later": "SELECT record_id AS id FROM reading_marks WHERE later=1",
    "tagged": "SELECT id FROM records WHERE tags_json!='[]'",
}


def _collection_items(c, keys):
    # Only expand roles for this page. Join on the pair, never on two
    # independent IN lists, since storage keys need not be globally unique.
    aliases = [
        (slot, platform, storage)
        for slot, (platform, identity) in enumerate(keys)
        for storage in _aliases(platform, identity)
    ]
    if not aliases:
        return []
    # At most 80 identities x 3 roles x 3 parameters, below SQLite's old 999 limit.
    values = ",".join("(?,?,?)" for _ in aliases)
    grouped = [[] for _ in keys]
    for row in c.execute(
        f"""WITH wanted(slot,platform,storage) AS (VALUES {values})
            SELECT w.slot,r.id,r.platform,r.platform_id,r.title,r.author_name,r.is_primary,
                   substr(r.plain_text,1,130) AS snippet,r.capture_time,r.is_starred,r.tags_json,
                   coalesce(m.later,0) AS later,coalesce(m.later_at,0) AS later_at,
                   coalesce(m.starred_at,0) AS starred_at,coalesce(m.tags_at,0) AS tags_at
            FROM wanted w JOIN records r ON r.platform=w.platform AND r.platform_id=w.storage
            LEFT JOIN reading_marks m ON m.record_id=r.id ORDER BY r.id""",
        [value for triple in aliases for value in triple],
    ):
        grouped[row["slot"]].append(row)

    items = []
    for rows in grouped:
        if rows:
            # Match _record's representative and roles' tie order for tag merging.
            display = max(rows, key=lambda r: (r["is_primary"], r["capture_time"], r["id"]))
            items.append(_summary(c, display, rows))
    return items


@router.get("/collection/list")
def list_collection(
    guard: Guard, services: Services, response: Response,
    scope: Literal["starred", "later", "tagged", "all"] = "starred",
    tag: str = Query("", max_length=32),
    page: int = Query(0, ge=0, le=100_000),
    size: int = Query(40, ge=1, le=80),
):
    response.headers["Cache-Control"] = "no-store"
    # UNION visits the three small indexes and removes overlaps before
    # canonicalising. A tag must match the same role as the requested scope.
    candidates = " UNION ".join(_CANDIDATES.values()) if scope == "all" else _CANDIDATES[scope]
    clock = {"starred": "starred_at", "later": "later_at", "tagged": "tags_at"}.get(scope)
    stamp = f"coalesce(nullif(m.{clock},0),r.updated_at)" if clock else "r.id"
    marks = "LEFT JOIN reading_marks m ON m.record_id=r.id" if clock else ""
    label = tag.strip()
    condition = "WHERE EXISTS (SELECT 1 FROM json_each(r.tags_json) WHERE value=?)" if label else ""

    def load(c):
        c.create_function("collection_key", 2, _canonical_identity_id, deterministic=True)
        # The scalar count still returns one row when OFFSET skips the whole
        # collection. No unbounded fallback fetch and no second grouping pass.
        rows = c.execute(
            f"""WITH candidates AS ({candidates}), grouped AS (
                    SELECT r.platform,collection_key(r.platform,r.platform_id) AS identity,
                           max({stamp}) AS at,max(r.id) AS rid
                    FROM candidates v JOIN records r ON r.id=v.id {marks}
                    {condition}
                    GROUP BY r.platform,identity
                ), selected AS (
                    SELECT * FROM grouped ORDER BY at DESC,rid DESC LIMIT ? OFFSET ?
                )
                SELECT s.platform,s.identity,n.total
                FROM (SELECT count(*) AS total FROM grouped) n LEFT JOIN selected s ON 1
                ORDER BY s.at DESC,s.rid DESC""",
            ([label] if label else []) + [size, page * size],
        ).fetchall()
        keys = [(row["platform"], row["identity"]) for row in rows if row["platform"] is not None]
        return {"ok": True, "items": _collection_items(c, keys), "page": page, "size": size, "total": rows[0]["total"]}

    return services.archive_db.read(load)
