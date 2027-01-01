"""Authenticated research-library endpoints for paired phones and the reading room."""

from __future__ import annotations

import sqlite3
from contextlib import contextmanager
from typing import Annotated, Literal

from fastapi import APIRouter, Depends, HTTPException, Path, Query, Response
from pydantic import BaseModel, ConfigDict, Field, StringConstraints

from app.api.reading_routes import Guard, Key, Platform, Services
from app.db.archive_identity import guard_write, read_identity
from app.services import research_library as research


def _private(response: Response):
    response.headers["Cache-Control"] = "no-store"


router = APIRouter(
    prefix="/api/v1/library", tags=["research"], dependencies=[Depends(_private)]
)
Page = Annotated[int, Query(ge=0, le=1_000_000)]
Size = Annotated[int, Query(ge=1, le=40)]
Term = Annotated[str, Query(max_length=200)]
Origin = Annotated[str, Query(max_length=64)]
FolderId = Annotated[int, Path(ge=1, le=9_007_199_254_740_991)]
Repo = Annotated[
    str,
    StringConstraints(
        strip_whitespace=True, max_length=148, pattern=r"^[\w-]+/[\w.-]+$"
    ),
]
Status = Literal["none", "try", "deployed", "using", "retired", "alternative"]
Category = Literal[
    "", "github", "code", "docker", "model", "paper", "file", "cloud", "video", "web"
]


@contextmanager
def _indexed(services, guard):
    with services.library.reader() as c:
        c.execute("BEGIN")
        identity = read_identity(c, guard)
        try:
            yield c, identity
        except KeyError as exc:
            raise HTTPException(404, "专题已不存在") from exc


def _write(services, guard, operation):
    if guard is None or not guard.archive_id:
        raise HTTPException(422, "保存前请先确认资料库")

    def tx(c):
        guard_write(c, guard)
        try:
            return {"ok": True, **operation(c), **read_identity(c)}
        except KeyError as exc:
            raise HTTPException(404, "专题已不存在") from exc
        except LookupError as exc:
            raise HTTPException(404, "记录尚未同步到资料库") from exc

    return services.archive_db.write(tx)


def _repo(path):
    repo = research.repo_key(path)
    if not repo:
        raise HTTPException(422, "请输入 GitHub 账号和仓库名")
    return repo


@router.get("/projects")
def list_projects(
    guard: Guard,
    services: Services,
    q: Term = "",
    state: Status | Literal[""] = "",
    platform: Origin = "",
    page: Page = 0,
    size: Size = 20,
):
    with _indexed(services, guard) as (c, identity):
        return {**identity, **research.projects(c, q, state, platform, page, size)}


@router.get("/projects/sources")
def project_sources(
    guard: Guard,
    services: Services,
    repo: Repo,
    platform: Origin = "",
    page: Page = 0,
    size: Size = 20,
):
    with _indexed(services, guard) as (c, identity):
        return {
            **identity,
            **research.project_sources(c, _repo(repo), platform, page, size),
        }


class ProjectEdit(BaseModel):
    model_config = ConfigDict(extra="forbid")
    repo: Repo
    state: Status


@router.put("/projects")
def set_project_state(body: ProjectEdit, guard: Guard, services: Services):
    repo = _repo(body.repo)
    if body.state != "none":
        with _indexed(services, guard) as (c, _):
            if not research.project_sources(c, repo, size=1)["total"]:
                raise HTTPException(404, "资料库没有收录该项目")

    def save(c):
        if body.state == "none":
            c.execute("DELETE FROM project_states WHERE repo=?", (repo,))
        else:
            c.execute(
                """INSERT INTO project_states(repo,state) VALUES(?,?)
                     ON CONFLICT(repo) DO UPDATE SET state=excluded.state""",
                (repo, body.state),
            )
        return {"repo": repo, "state": body.state}

    return _write(services, guard, save)


@router.get("/assets")
def list_assets(
    guard: Guard,
    services: Services,
    q: Term = "",
    category: Category = "",
    platform: Origin = "",
    page: Page = 0,
    size: Size = 20,
):
    with _indexed(services, guard) as (c, identity):
        return {**identity, **research.assets(c, q, category, platform, page, size)}


@router.get("/collections")
def list_folders(guard: Guard, services: Services):
    with _indexed(services, guard) as (c, identity):
        return {**identity, **research.collections(c)}


class FolderEdit(BaseModel):
    model_config = ConfigDict(extra="forbid", str_strip_whitespace=True)
    id: int | None = Field(None, ge=1, le=9_007_199_254_740_991)
    name: str = Field(min_length=1, max_length=48, pattern=r"^[^\x00-\x1f]+$")
    keyword: str = Field("", max_length=120, pattern=r"^[^\x00-\x1f]*$")
    mcpAllowed: bool | None = Field(default=None, strict=True)


@router.put("/collections")
def set_folder(body: FolderEdit, guard: Guard, services: Services):
    terms = research.keywords(body.keyword)
    if len(terms) > 5 or (body.keyword and not terms):
        raise HTTPException(422, "关键词最多 5 个，多个词用逗号分开")

    def save(c):
        folder_id = body.id
        try:
            if folder_id is None:
                folder_id = c.execute(
                    "INSERT INTO research_collections(name,keyword,mcp_allowed) VALUES(?,?,?)",
                    (body.name, body.keyword, bool(body.mcpAllowed)),
                ).lastrowid
            else:
                c.execute(
                    """UPDATE research_collections SET name=?,keyword=?,
                       mcp_allowed=coalesce(?,mcp_allowed) WHERE id=?""",
                    (body.name, body.keyword, body.mcpAllowed, body.id),
                )
        except sqlite3.IntegrityError as exc:
            # The mobile transport reserves HTTP 409 for a different archive lineage.
            raise HTTPException(422, "专题名称已存在") from exc
        return {"item": research.folder(c, folder_id)}

    return _write(services, guard, save)


@router.delete("/collections/{folder_id}")
def delete_folder(folder_id: FolderId, guard: Guard, services: Services):
    def remove(c):
        c.execute("DELETE FROM research_pins WHERE folder_id=?", (folder_id,))
        if not c.execute(
            "DELETE FROM research_collections WHERE id=?", (folder_id,)
        ).rowcount:
            raise KeyError(folder_id)
        return {}

    return _write(services, guard, remove)


@router.get("/collections/{folder_id}")
def folder_detail(
    folder_id: FolderId,
    guard: Guard,
    services: Services,
    q: Term = "",
    page: Page = 0,
    size: Size = 20,
):
    with _indexed(services, guard) as (c, identity):
        return {**identity, **research.collection(c, folder_id, q, page, size)}


class Entry(BaseModel):
    model_config = ConfigDict(extra="forbid")
    platform: Platform
    platformId: Key
    pinned: bool = Field(strict=True)


@router.put("/collections/{folder_id}/entries")
def pin_entry(folder_id: FolderId, body: Entry, guard: Guard, services: Services):
    def save(c):
        return {
            "item": research.pin(
                c, folder_id, body.platform, body.platformId, body.pinned
            )
        }

    return _write(services, guard, save)


@router.get("/annual")
def annual(guard: Guard, services: Services, year: int = Query(ge=1970, le=9998)):
    with _indexed(services, guard) as (c, identity):
        return {**identity, **research.annual(c, year)}
