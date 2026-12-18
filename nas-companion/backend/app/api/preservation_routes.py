from __future__ import annotations

import asyncio
import hashlib
import re
import time
from pathlib import Path
from typing import Literal
from urllib.parse import urlsplit

from fastapi import APIRouter, Depends, HTTPException, Query, Request
from pydantic import BaseModel, Field

from app.api.deps import AppContainer, get_container, require_admin_session
from app.config import atomic_write_bytes
from app.security import SecurityError, safe_media_path
from app.services.picture_search import find_pictures
from app.workers.media_worker import inspect_and_make_thumbnail

router = APIRouter(prefix="/api/v1/library", tags=["preservation"], dependencies=[Depends(require_admin_session)])


class Operation(BaseModel):
    action: Literal["backup", "inspect", "verify", "recover", "fingerprints"]
    name: str | None = None
    confirm: bool = False


@router.get("/maintenance")
def maintenance(container: AppContainer = Depends(get_container)):
    return container.vault.overview()


@router.post("/jobs")
def start(body: Operation, container: AppContainer = Depends(get_container)):
    if body.name is not None and body.action not in ("recover", "verify"):
        raise HTTPException(422, "这类任务不需要备份编号")
    if body.action == "recover" and not body.confirm:
        raise HTTPException(409, "请确认恢复到新目录")
    try:
        return container.vault.run(body.action, body.name)
    except ValueError as exc:
        raise HTTPException(422, str(exc))
    except RuntimeError as exc:
        raise HTTPException(409, str(exc))


@router.post("/jobs/cancel")
def cancel(container: AppContainer = Depends(get_container)):
    container.vault.stop.set()
    return {"ok": True}


async def image_body(request, container):
    cap = container.settings_manager.get().workers.max_image_bytes
    buf = bytearray()
    async for chunk in request.stream():
        if len(buf) + len(chunk) > cap:
            raise HTTPException(413, "图片超过容器的单张大小限制")
        buf.extend(chunk)
    if not buf:
        raise HTTPException(422, "请选择一张图片")
    return bytes(buf)


@router.post("/pictures")
async def pictures(
    request: Request,
    media: int | None = None,
    external: bool = False,
    container: AppContainer = Depends(get_container),
):
    raw = await image_body(request, container) if media is None else None
    try:
        async with container.image_search_lock:
            return await find_pictures(container, raw=raw, media_id=media, use_remote=external)
    except (ValueError, SecurityError, OSError) as e:
        raise HTTPException(422, str(e) if isinstance(e, ValueError) else "图片无效或尚未归档")


@router.get("/storage")
def storage(container: AppContainer = Depends(get_container)):
    def fetch(c):
        def query(sql):
            return [dict(r) for r in c.execute(sql)]

        totals = query("""SELECT count(*) AS archived,count(distinct sha256) AS uniqueFiles,
           coalesce(sum(byte_size),0) AS logicalBytes,
           sum(NOT EXISTS (SELECT 1 FROM record_media rm WHERE rm.media_id=m.id)) AS unlinked
           FROM media_map m WHERE status='DONE'""")[0]
        totals["fileBytes"] = c.execute("""SELECT coalesce(sum(n),0) FROM
            (SELECT max(byte_size) n FROM media_map WHERE status='DONE' GROUP BY sha256,ext)""").fetchone()[0]
        totals["fingerprints"] = c.execute("SELECT count(*) FROM photo_prints").fetchone()[0]
        totals["platforms"] = query("""SELECT platform,count(*) AS items,sum(bytes) AS bytes FROM (
              SELECT r.platform,m.sha256,max(m.byte_size) AS bytes FROM record_media rm
              JOIN records r ON r.id=rm.record_id JOIN media_map m ON rm.media_id=m.id
              WHERE m.status='DONE' GROUP BY r.platform,m.sha256) GROUP BY platform ORDER BY bytes DESC""")
        totals["largest"] = (
            query("""SELECT r.id AS recordId,r.platform,substr(coalesce(nullif(r.title,''),r.plain_text),1,100) AS title,
            count(*) AS images,sum(m.byte_size) AS bytes FROM records r JOIN record_media rm ON r.id=rm.record_id
            JOIN media_map m ON rm.media_id=m.id WHERE m.status='DONE' GROUP BY r.id ORDER BY bytes DESC LIMIT 15""")
        )
        totals["shared"] = query("""SELECT m.sha256 AS sha,min(m.id) AS mediaId,count(distinct rm.record_id) AS n,
            max(m.byte_size) AS bytes FROM media_map m JOIN record_media rm ON rm.media_id=m.id
            WHERE m.status='DONE' GROUP BY m.sha256 HAVING n>1 ORDER BY n DESC LIMIT 12""")
        return totals

    result = container.archive_db.read(fetch)
    result["files"] = {
        key: sum(f.stat().st_size for f in (path, Path(str(path) + "-wal")) if f.is_file())
        for key, path in (
            ("archive", container.paths.archive_db),
            ("search", container.paths.fts_db),
            ("library", container.library.path),
        )
    }
    result["visionProvider"] = container.settings_manager.get().vision.provider
    return result


@router.get("/failures")
def failures(
    state: Literal["ALL", "FAILED", "GONE", "PENDING"] = "ALL",
    host: str = Query("", max_length=200),
    page: int = Query(0, ge=0),
    platform: str = "",
    container: AppContainer = Depends(get_container),
):
    def query(c):
        args = (state, state, host.lower(), platform, platform)
        where = """ FROM media_map m WHERE status!='DONE' AND (?='ALL' OR status=?)
            AND instr(lower(m.url),?) AND (?='' OR EXISTS (SELECT 1 FROM record_media x JOIN records y ON y.id=x.record_id
              WHERE x.media_id=m.id AND y.platform=?))"""
        total = c.execute("SELECT count(*)" + where, args).fetchone()[0]
        items = []
        for row in c.execute(
            """SELECT m.id,m.status,m.url,m.retry_count,m.next_retry_at,m.last_error,m.updated_at"""
            + where
            + " ORDER BY CASE status WHEN 'FAILED' THEN 0 WHEN 'PENDING' THEN 1 ELSE 2 END,m.updated_at DESC,m.id DESC LIMIT 30 OFFSET ?",
            (*args, page * 30),
        ):
            item = dict(row)
            try:
                item["host"] = urlsplit(item.pop("url")).hostname or "未知域名"
            except ValueError:
                item["host"] = "无效地址"
            item["last_error"] = re.sub(r"https?://\S+", "[地址已隐藏]", item["last_error"])[:144]
            item["sources"] = [
                dict(r)
                for r in c.execute(
                    """SELECT r.id AS recordId,r.platform,r.author_name AS author,
                substr(coalesce(nullif(r.title,''),r.plain_text),1,100) AS title FROM record_media rm
                JOIN records r ON r.id=rm.record_id WHERE rm.media_id=? ORDER BY r.capture_time DESC LIMIT 12""",
                    (row["id"],),
                )
            ]
            items.append(item)
        return {"items": items, "total": total, "size": 30}

    return container.archive_db.read(query)


class Retry(BaseModel):
    ids: list[int] = Field(min_length=1, max_length=100)


@router.post("/failures/retry")
def retry(body: Retry, container: AppContainer = Depends(get_container)):
    marks = ",".join("?" for _ in body.ids)
    count = container.archive_db.write(
        lambda c: (
            c.execute(
                """UPDATE media_map SET status='PENDING',retry_count=0,
        ocr_status=CASE WHEN EXISTS(SELECT 1 FROM record_media WHERE media_id=media_map.id) AND url NOT LIKE '%/smiley/%' THEN 'PENDING' ELSE 'SKIPPED' END,
        vision_status=CASE WHEN EXISTS(SELECT 1 FROM record_media WHERE media_id=media_map.id) AND url NOT LIKE '%/smiley/%' THEN 'PENDING' ELSE 'SKIPPED' END,
        next_retry_at=0,updated_at=? WHERE id IN ("""
                + marks
                + ") AND status IN ('FAILED','GONE','PENDING')",
                (int(time.time() * 1000), *body.ids),
            ).rowcount
        )
    )
    return {"queued": count}


@router.post("/repair/{mid}")
async def repair(
    mid: int, request: Request, confirm: bool = False, container: AppContainer = Depends(get_container)
):
    if not confirm:
        raise HTTPException(409, "请先确认补图")
    raw = await image_body(request, container)

    def apply():
        try:
            ext, mime, width, height, original, thumb = inspect_and_make_thumbnail(
                raw, max_pixels=container.settings_manager.get().workers.max_image_pixels
            )
        except SecurityError:
            raise HTTPException(422, "图片格式无效或超出像素限制")
        sha = hashlib.sha256(original).hexdigest()
        rec = container.archive_db.read(
            lambda c: c.execute("SELECT status,sha256 FROM media_map WHERE id=?", (mid,)).fetchone()
        )
        if not rec:
            raise HTTPException(404, "媒体不存在")
        if rec["status"] == "DONE" and rec["sha256"] != sha:
            raise HTTPException(409, "已归档文件只接受哈希一致的原件")
        path = safe_media_path(container.paths.media_orig_dir, sha, ext)
        icon = safe_media_path(container.paths.media_thumb_dir, sha, "webp")
        if not path.is_file() or hashlib.sha256(path.read_bytes()).hexdigest() != sha:
            atomic_write_bytes(path, original)
        if not icon.is_file() or rec["status"] == "DONE":
            atomic_write_bytes(icon, thumb)

        def save(c):
            linked = c.execute("SELECT 1 FROM record_media WHERE media_id=? LIMIT 1", (mid,)).fetchone()
            pending = "PENDING" if linked else "SKIPPED"
            return c.execute(
                """UPDATE media_map SET sha256=?,ext=?,mime_type=?,width=?,height=?,byte_size=?,
                status='DONE',thumb_ready=1,ocr_status=CASE WHEN status='DONE' THEN ocr_status ELSE ? END,
                vision_status=CASE WHEN status='DONE' THEN vision_status ELSE ? END,
                last_error='',next_retry_at=0,retry_count=0,updated_at=? WHERE id=? AND status=? AND sha256=?""",
                (
                    sha,
                    ext,
                    mime,
                    width,
                    height,
                    len(original),
                    pending,
                    pending,
                    int(time.time() * 1000),
                    mid,
                    rec["status"],
                    rec["sha256"],
                ),
            ).rowcount

        if not container.archive_db.write(save):
            raise HTTPException(409, "记录已变化，请刷新后重试")
        return {"ok": True, "mediaId": mid}

    return await asyncio.to_thread(apply)
