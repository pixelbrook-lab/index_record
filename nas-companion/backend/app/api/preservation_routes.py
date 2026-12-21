from __future__ import annotations

import asyncio
import hashlib
import re
import time
from pathlib import Path
from typing import Annotated, Literal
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


# A path such as ".../403.png" or an HTTP 4030 placeholder is not a refusal.
# Only an explicit HTTP result excludes an image from a bulk retry.
_DENIED = "(lower(m.last_error) || ' ' GLOB '*http 403[^0-9]*' OR trim(m.last_error)='403')"
_REASON = f"""CASE WHEN {_DENIED} THEN 'denied'
    WHEN m.status='GONE' THEN 'gone'
    WHEN m.status='FAILED' OR (m.status='PENDING' AND (m.retry_count>0 OR m.last_error!='')) THEN 'temporary'
    ELSE 'pending' END"""
_SIZE = 30


def _failure_filters(args):
    # Positive status matches let SQLite start at idx_media_status, including
    # archives where almost every attachment is already complete.
    filters = ["m.status IN ('PENDING','FAILED','GONE')" if args["state"] == "ALL" else "m.status=:state"]
    if args["host"]:
        filters.append("instr(lower(m.url),:host)>0")
    if args["reason"] != "all":
        filters.append(f"({_REASON})=:reason")
    if args["media"]:
        filters.append("m.id=:media")
    return " AND ".join(filters)


def _group_failures(c, args, by_record):
    """Page verified memberships. One attachment can affect multiple floors or topics."""
    links = """ FROM src.media_map m JOIN src.record_media x ON x.media_id=m.id
        JOIN src.records r ON r.id=x.record_id
        JOIN docs d ON d.id=r.id AND d.platform=r.platform AND d.storage=r.platform_id
        JOIN topic_members t ON t.id=d.id AND t.platform=d.platform
        WHERE t.topic!='' AND """ + _failure_filters(args)
    if args["platform"]:
        links += " AND t.platform=:platform"
    if args["topic"]:
        links += " AND t.topic=:topic"
    grouping = " GROUP BY t.id" if by_record else " GROUP BY t.platform,t.topic"
    if by_record:
        extra = "recordId AS sourceId,floor"
        owner = "g.sourceId"
        order = "g.floor IS NULL,g.floor,g.sourceId"
    else:
        extra = "NULL AS sourceId,NULL AS floor"
        owner = """CASE WHEN g.platform='twitter' THEN
                     (SELECT sn.chosen FROM docs owner JOIN social_nodes sn ON sn.id=owner.id
                       WHERE owner.platform='twitter' AND owner.canonical=g.topicId AND sn.subject=1 LIMIT 1)
                   ELSE (SELECT record.id FROM src.records record WHERE record.platform=g.platform
                         AND record.platform_id=g.topicId AND record.is_primary=1) END"""
        order = "g.platform='stage1st' DESC,g.imageCount DESC,g.updated DESC,g.platform,g.topicId"
    # First reduce links to the identities on this page. Read source text only
    # for those rows, never for an entire forum or all images on the NAS.
    summary = f"""WITH affected AS (
        SELECT t.platform,t.topic AS topicId,t.id AS recordId,t.floor,m.id AS mid,m.updated_at,{_REASON} AS reason
        {links}
    ), groups AS (
        SELECT platform,topicId,{extra},max(updated_at) AS updated,
            count(DISTINCT recordId) AS recordCount,count(DISTINCT floor) AS floorCount,
            count(DISTINCT mid) AS imageCount,
            count(DISTINCT CASE WHEN reason='denied' THEN mid END) AS deniedCount,
            count(DISTINCT CASE WHEN reason='temporary' THEN mid END) AS temporaryCount,
            count(DISTINCT CASE WHEN reason='gone' THEN mid END) AS goneCount,
            count(DISTINCT CASE WHEN reason='pending' THEN mid END) AS pendingCount
            FROM affected GROUP BY {"recordId" if by_record else "platform,topicId"}
    ), paged AS (
        SELECT *,count(*) OVER() AS total FROM groups g ORDER BY {order} LIMIT {_SIZE} OFFSET :offset
    ) SELECT g.*,r.id AS recordId,coalesce(r.author_name,'') AS author,
             substr(coalesce(nullif(r.title,''),r.plain_text,''),1,100) AS title
        FROM paged g LEFT JOIN src.records r ON r.id={owner} ORDER BY {order}"""
    rows = c.execute(summary, args).fetchall()
    total = rows[0]["total"] if rows else 0
    if not rows and args["offset"]:
        total = c.execute("SELECT count(*) FROM (SELECT 1 " + links + grouping + ")", args).fetchone()[0]
    items = []
    for row in rows:
        item = dict(row)
        item.pop("total")
        item.pop("sourceId")
        items.append(item)
    return {"items": items, "total": total, "size": _SIZE}


def _media_failures(c, args):
    # Keep the legacy flat list available even while the derived library is rebuilding.
    indexed = bool(args["topic"])
    db = "src." if indexed else ""
    sources = f" FROM {db}record_media x JOIN {db}records r ON r.id=x.record_id"
    if indexed:
        sources += """ JOIN docs d ON d.id=r.id AND d.platform=r.platform AND d.storage=r.platform_id
                       JOIN topic_members t ON t.id=d.id AND t.platform=d.platform"""
    sources += " WHERE x.media_id={media}"
    if args["platform"]:
        sources += " AND r.platform=:platform"
    if indexed:
        sources += " AND t.topic=:topic"
    if args["record"]:
        sources += " AND r.id=:record"
    where = f" FROM {db}media_map m WHERE " + _failure_filters(args)
    if args["platform"] or indexed:
        where += " AND EXISTS (SELECT 1" + sources.format(media="m.id") + ")"
    total = c.execute("SELECT count(*)" + where, args).fetchone()[0]
    items = []
    for row in c.execute(
        f"SELECT m.id,m.status,m.url,m.retry_count,m.next_retry_at,m.last_error,m.updated_at,{_REASON} AS reason"
        + where
        + f""" ORDER BY CASE m.status WHEN 'FAILED' THEN 0 WHEN 'PENDING' THEN 1 ELSE 2 END,
                       m.updated_at DESC,m.id DESC LIMIT {_SIZE} OFFSET :offset""",
        args,
    ):
        item = dict(row)
        try:
            item["host"] = urlsplit(item.pop("url")).hostname or "未知域名"
        except ValueError:
            item["host"] = "无效地址"
        item["last_error"] = re.sub(r"https?://\S+", "[地址已隐藏]", item["last_error"], flags=re.IGNORECASE)[:144]
        floor = "t.floor" if indexed else "NULL"
        found = c.execute(
            f"""SELECT r.id AS recordId,r.platform,r.author_name AS author,{floor} AS floor,
                   substr(coalesce(nullif(r.title,''),r.plain_text),1,100) AS title,count(*) OVER() AS n"""
            + sources.format(media=":id")
            + " ORDER BY r.capture_time DESC,r.id DESC LIMIT 12",
            {**args, "id": row["id"]},
        ).fetchall()
        item["sourceCount"] = found[0]["n"] if found else 0
        item["sources"] = []
        for src in found:
            source = dict(src)
            source.pop("n")
            item["sources"].append(source)
        items.append(item)
    return {"items": items, "total": total, "size": _SIZE}


@router.get("/failures")
def failures(
    state: Literal["ALL", "FAILED", "GONE", "PENDING"] = "ALL",
    host: str = Query("", max_length=200),
    page: int = Query(0, ge=0, le=1000000),
    platform: str = Query("", max_length=100),
    group: Literal["media", "topic", "record"] = "media",
    reason: Literal["all", "denied", "temporary", "gone", "pending"] = "all",
    topic: str = Query("", alias="topicId", max_length=512),
    record: int | None = Query(None, alias="recordId", ge=1, le=2**63 - 1),
    media: int | None = Query(None, alias="mediaId", ge=1, le=2**63 - 1),
    container: AppContainer = Depends(get_container),
):
    if (topic and not platform) or (group == "record" and not topic):
        raise HTTPException(422, "请指定平台和所属主题")
    if (record and not (group == "media" and topic)) or (media and group != "record"):
        raise HTTPException(422, "所选来源与当前列表不匹配")
    args = {
        "state": state,
        "host": host.lower(),
        "platform": platform,
        "topic": topic,
        "reason": reason,
        "offset": page * _SIZE,
        "record": record,
        "media": media,
    }
    if group == "media" and not topic:
        return container.archive_db.read(lambda c: _media_failures(c, args))
    with container.library.reader() as c:
        c.execute("BEGIN")
        if not c.execute("SELECT 1 FROM meta WHERE k='graph' AND v=1").fetchone():
            raise HTTPException(503, "正在更新讨论目录，请稍后重试")
        return _media_failures(c, args) if group == "media" else _group_failures(c, args, group == "record")


class Retry(BaseModel):
    ids: list[Annotated[int, Field(ge=1, le=2**63 - 1)]] = Field(min_length=1, max_length=100)
    bulk: bool = False


@router.post("/failures/retry")
def retry(body: Retry, container: AppContainer = Depends(get_container)):
    ids = list(dict.fromkeys(body.ids))
    marks = ",".join("?" for _ in ids)
    batch = body.bulk or len(body.ids) > 1

    def enqueue(c):
        scope = f"m.id IN ({marks}) AND m.status IN ('FAILED','GONE','PENDING')"
        skipped = 0
        if batch:
            skipped = c.execute(f"SELECT count(*) FROM media_map m WHERE {scope} AND {_DENIED}", ids).fetchone()[0]
            scope += f" AND NOT {_DENIED}"
        count = c.execute(
            """UPDATE media_map AS m SET status='PENDING',retry_count=0,
            ocr_status=CASE WHEN EXISTS(SELECT 1 FROM record_media WHERE media_id=m.id) AND url NOT LIKE '%/smiley/%' THEN 'PENDING' ELSE 'SKIPPED' END,
            vision_status=CASE WHEN EXISTS(SELECT 1 FROM record_media WHERE media_id=m.id) AND url NOT LIKE '%/smiley/%' THEN 'PENDING' ELSE 'SKIPPED' END,
            next_retry_at=0,updated_at=? WHERE """
            + scope,
            (int(time.time() * 1000), *ids),
        ).rowcount
        return {"queued": count, "skippedDenied": skipped}

    return container.archive_db.write(enqueue)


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
