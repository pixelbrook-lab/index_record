"""Anchors refer to text observed by the reader, including text superseded since then."""

from __future__ import annotations

import sqlite3
from typing import Annotated

from fastapi import APIRouter, HTTPException, Query, Response
from pydantic import BaseModel, ConfigDict, Field, model_validator

from app.api.reading_routes import (
    MAX_TIME,
    Guard,
    Key,
    Platform,
    Services,
    _clock,
    _record,
)
from app.db.archive_identity import guard_write, read_identity
from app.services.relations import _canonical_identity_id

router = APIRouter(prefix="/api/v1/library", tags=["reading"])


def install_passages(c: sqlite3.Connection) -> None:
    c.executescript("""
        CREATE TABLE IF NOT EXISTS reading_passages(
          platform TEXT NOT NULL, target TEXT NOT NULL, slot TEXT NOT NULL,
          title TEXT NOT NULL, part INTEGER NOT NULL, quote TEXT NOT NULL,
          prev TEXT NOT NULL, following TEXT NOT NULL, captured INTEGER NOT NULL,
          note TEXT NOT NULL, changed INTEGER NOT NULL, removed INTEGER NOT NULL,
          PRIMARY KEY(platform,target,slot)
        ) WITHOUT ROWID;
        CREATE INDEX IF NOT EXISTS idx_passage_mtime ON reading_passages(changed DESC)
            WHERE removed=0 AND slot!='position';
        CREATE TRIGGER IF NOT EXISTS clear_passages_on_wipe
        AFTER UPDATE OF uid ON archive_identity
        WHEN old.uid!=new.uid AND new.records_count=0 AND new.snapshots_count=0
        BEGIN DELETE FROM reading_passages; END;
    """)


class Passage(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True)
    platform: Platform
    platformId: Key
    slot: Annotated[str, Field(pattern=r"^(position|[0-9a-f-]{16,64})$")]
    title: str = Field("", max_length=320)
    index: int = Field(0, ge=0, le=10_000_000)
    quote: str = Field("", max_length=1600)
    before: str = Field("", max_length=120)
    after: str = Field("", max_length=120)
    captureTime: int = Field(0, ge=0, le=MAX_TIME)
    note: str = Field("", max_length=512)
    changedAt: int = Field(gt=0, le=MAX_TIME)
    removed: bool = False

    @model_validator(mode="after")
    def check_text(self):
        if not self.removed and not self.quote.strip():
            raise ValueError("请选择要保存的段落")
        return self


def _item(r):
    return {
        "platform": r["platform"],
        "platformId": r["target"],
        "slot": r["slot"],
        "title": r["title"],
        "index": r["part"],
        "quote": r["quote"],
        "before": r["prev"],
        "after": r["following"],
        "captureTime": r["captured"],
        "note": r["note"],
        "changedAt": r["changed"],
        "removed": bool(r["removed"]),
    }


@router.get("/passages")
def list_passages(
    guard: Guard,
    services: Services,
    response: Response,
    platform: Platform | None = None,
    platformId: Key | None = None,
    includeRemoved: bool = False,
    page: int = Query(0, ge=0, le=100000),
    size: int = Query(30, ge=1, le=80),
):
    if bool(platform) != bool(platformId):
        raise HTTPException(422, "请同时指定平台与内容编号")
    response.headers["Cache-Control"] = "private, no-store"
    # Selected record returns the resume point and tombstones for offline reconciliation.
    # The global list is a user-facing notebook and never exposes deleted text.
    where, params = "removed=0 AND slot!='position'", ()
    if includeRemoved:
        where = "slot!='position'"
    if platform:
        where = "platform=? AND target=?"
        params = (platform, _canonical_identity_id(platform, platformId))

    def load(c):
        identity = read_identity(c, guard)
        total = c.execute(
            f"SELECT count(*) FROM reading_passages WHERE {where}", params
        ).fetchone()[0]
        rows = c.execute(
            f"""SELECT * FROM reading_passages WHERE {where}
          ORDER BY (slot='position') DESC,changed DESC,platform,target,slot LIMIT ? OFFSET ?""",
            (*params, size, page * size),
        )
        items = []
        for r in rows:
            item = _item(r)
            if not platform and not r["removed"]:
                found = _record(c, r["platform"], r["target"])
                item["recordId"] = found["id"] if found else None
            items.append(item)
        return {**identity, "items": items, "page": page, "size": size, "total": total}

    return services.archive_db.read(load)


@router.put("/passages")
def save_passage(body: Passage, guard: Guard, services: Services, response: Response):
    response.headers["Cache-Control"] = "private, no-store"
    if guard is None or not guard.archive_id:
        raise HTTPException(428, "请先核对当前资料库")
    key = (
        body.platform,
        _canonical_identity_id(body.platform, body.platformId),
        body.slot,
    )
    values = (
        ("", 0, "", "", "", 0, "")
        if body.removed
        else (
            body.title,
            body.index,
            body.quote,
            body.before,
            body.after,
            body.captureTime,
            body.note,
        )
    )

    def save(c):
        guard_write(c, guard)
        c.execute(
            """INSERT INTO reading_passages(
            platform,target,slot,title,part,quote,prev,following,captured,note,changed,removed)
            VALUES (?,?,?,?,?,?,?,?,?,?,?,?)
            ON CONFLICT(platform,target,slot) DO UPDATE SET title=excluded.title,part=excluded.part,
            quote=excluded.quote,prev=excluded.prev,following=excluded.following,captured=excluded.captured,
            note=excluded.note,changed=excluded.changed,removed=excluded.removed
            WHERE excluded.changed>reading_passages.changed OR
            (excluded.changed=reading_passages.changed AND excluded.removed>reading_passages.removed)""",
            (*key, *values, _clock(body.changedAt), int(body.removed)),
        )
        saved = c.execute(
            "SELECT * FROM reading_passages WHERE platform=? AND target=? AND slot=?",
            key,
        ).fetchone()
        return {**read_identity(c, guard), "item": _item(saved)}

    return services.archive_db.write(save)
