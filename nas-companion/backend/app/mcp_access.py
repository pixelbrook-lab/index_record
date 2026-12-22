"""Revocable MCP-only credentials. Separate from mobile tokens, sessions and portable backups."""

from __future__ import annotations

import re
import secrets
import sqlite3
import time
from contextlib import closing, contextmanager
from dataclasses import dataclass
from pathlib import Path
from typing import Annotated

from fastapi import APIRouter, Depends, HTTPException, Response
from pydantic import BaseModel, ConfigDict, Field, field_validator

from app.api.deps import AppContainer, get_container, require_admin_session
from app.db.archive_identity import ArchiveGuard
from app.security import hash_token

_PREFIX = "irread_"
_PATTERN = re.compile(r"irread_[a-zA-Z0-9_-]{43}")


@dataclass(frozen=True)
class Grant:
    key_id: int
    guard: ArchiveGuard
    originals: bool


class ReaderKeys:
    def __init__(self, config_dir: Path):
        self.path = config_dir / "reader-access.sqlite"
        with self.db() as db:
            db.execute("""CREATE TABLE IF NOT EXISTS access (
                id INTEGER PRIMARY KEY AUTOINCREMENT, label TEXT NOT NULL,
                token_hash TEXT NOT NULL UNIQUE, prefix TEXT NOT NULL,
                archive TEXT NOT NULL, generation INTEGER NOT NULL,
                originals INTEGER NOT NULL DEFAULT 0,
                created INTEGER NOT NULL, expires INTEGER, last_used INTEGER, revoked INTEGER
            )""")
        self.path.chmod(0o600)

    @contextmanager
    def db(self):
        with closing(sqlite3.connect(self.path, timeout=3)) as db, db:
            db.row_factory = sqlite3.Row
            yield db

    def issue(
        self, identity: dict, label: str, *, originals: bool = False, days: int = 0
    ) -> dict:
        secret = _PREFIX + secrets.token_urlsafe(32)
        now = int(time.time() * 1000)
        expires = now + 86_400_000 * days if days else None
        with self.db() as db:
            key_id = db.execute(
                """INSERT INTO access(label, token_hash, prefix, archive, generation, originals, created, expires)
                VALUES(?,?,?,?,?,?,?,?)""",
                (
                    label,
                    hash_token(secret),
                    secret[:14],
                    identity["archiveId"],
                    identity["archiveGeneration"],
                    int(originals),
                    now,
                    expires,
                ),
            ).lastrowid
        return {
            "id": key_id,
            "token": secret,
            "originals": originals,
            "expiresAt": expires,
        }

    def check(
        self, secret: str, identity: dict, *, touch: bool = False
    ) -> Grant | None:
        if not _PATTERN.fullmatch(secret):
            return None
        now = int(time.time() * 1000)
        gen = identity["archiveGeneration"]
        with self.db() as db:
            row = db.execute(
                """SELECT id, archive, generation, originals, last_used FROM access
                WHERE token_hash=? AND revoked IS NULL AND (expires IS NULL OR expires>?)
                  AND archive=? AND generation<=?""",
                (hash_token(secret), now, identity["archiveId"], gen),
            ).fetchone()
            if row is None:
                return None
            # Record only the high-water mark and approximate last use, never the query.
            if touch and (
                row["generation"] < gen or now - (row["last_used"] or 0) > 60_000
            ):
                valid = db.execute(
                    """UPDATE access SET generation=max(generation, ?), last_used=?
                       WHERE id=? AND revoked IS NULL AND generation<=?""",
                    (gen, now, row["id"], gen),
                ).rowcount
                if not valid:
                    return None
            return Grant(
                row["id"], ArchiveGuard(row["archive"], gen), bool(row["originals"])
            )

    def listing(self, identity: dict) -> list[dict]:
        with self.db() as db:
            rows = db.execute(
                """SELECT id, label, prefix, created AS createdAt, last_used AS lastUsedAt,
                   expires AS expiresAt, revoked AS revokedAt, originals,
                   (archive=? AND generation<=?) AS sameArchive FROM access ORDER BY id DESC""",
                (identity["archiveId"], identity["archiveGeneration"]),
            )
            return [
                {
                    **dict(r),
                    "originals": bool(r["originals"]),
                    "sameArchive": bool(r["sameArchive"]),
                }
                for r in rows
            ]

    def revoke(self, key_id: int) -> bool:
        with self.db() as db:
            return (
                db.execute(
                    "UPDATE access SET revoked=? WHERE id=? AND revoked IS NULL",
                    (int(time.time() * 1000), key_id),
                ).rowcount
                == 1
            )


class NewKey(BaseModel):
    model_config = ConfigDict(extra="forbid", str_strip_whitespace=True)
    label: str = Field(min_length=1, max_length=64)
    originals: bool = Field(default=False, strict=True)
    days: int = Field(default=0, ge=0, le=3650, strict=True)

    @field_validator("label")
    @classmethod
    def clean(cls, value):
        if not value.isprintable():
            raise ValueError("名称包含无效字符")
        return value


router = APIRouter(
    prefix="/api/v1/admin/mcp",
    tags=["MCP"],
    dependencies=[Depends(require_admin_session)],
)


Services = Annotated[AppContainer, Depends(get_container)]


@router.get("/keys")
def list_keys(response: Response, container: Services):
    response.headers["Cache-Control"] = "private, no-store"
    access = container.reader_keys
    return {"keys": access.listing(container.archive_db.identity())}


@router.post("/keys", status_code=201)
def new_key(body: NewKey, response: Response, container: Services):
    response.headers["Cache-Control"] = "private, no-store"
    return container.reader_keys.issue(
        container.archive_db.identity(),
        body.label,
        originals=body.originals,
        days=body.days,
    )


@router.delete("/keys/{key_id}")
def revoke(key_id: int, container: Services):
    if not container.reader_keys.revoke(key_id):
        raise HTTPException(404, "凭证不存在或已撤销")
    return {"ok": True}
