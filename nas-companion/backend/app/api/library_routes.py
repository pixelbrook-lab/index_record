from __future__ import annotations

import json
import sqlite3
import tempfile
import time
from datetime import date, datetime, timedelta, timezone
from pathlib import Path
from typing import Literal

from fastapi import APIRouter, Depends, HTTPException, Query
from fastapi.responses import FileResponse
from pydantic import BaseModel, Field
from starlette.background import BackgroundTask

from app.api.discussion import router as discussion_router
from app.api.deps import (
    AppContainer,
    build_media_url_map,
    get_container,
    require_admin_session,
    require_auth,
    serialize_record,
)
from app.search.tokenizer import (
    build_fts5_match_query,
    extract_highlight_terms,
    extract_snippet,
)
from app.services.offline_page import write_page

router = APIRouter(prefix="/api/v1/library", tags=["library"], dependencies=[Depends(require_auth)])
router.include_router(discussion_router)
admin = APIRouter(prefix="/api/v1/library", tags=["library"], dependencies=[Depends(require_admin_session)])
LIMIT = 40


@router.get("/status")
def status(container: AppContainer = Depends(get_container)):
    lib = container.library
    return {"ready": lib.ready.is_set(), "error": lib.error, "progress": lib.progress, "updated": lib.updated}


def _row(row):
    if row is None:
        raise HTTPException(404, "找不到这条记录")
    return row


# A Bilibili root RPID can anchor a partial branch without being the parent
# that the author actually replied to. Only expose validated direct links.
_DIRECT_EDGE = """LEFT JOIN social_nodes sn ON sn.id=d.id
    LEFT JOIN docs p ON sn.id IS NOT NULL AND p.id=d.par"""
_DIRECT_PARENT = "CASE WHEN sn.id IS NULL OR sn.parent=p.canonical THEN d.par END"


def _ids(c, ids: list[int]):
    if not ids:
        return {}
    marks = ",".join("?" for _ in ids)
    media = build_media_url_map(c, ids)
    result = {}
    for row in c.execute(
        f"""SELECT r.*,{_DIRECT_PARENT} AS par,d.depth FROM src.records r
        LEFT JOIN docs d ON d.id=r.id {_DIRECT_EDGE} WHERE r.id IN ({marks})""",
        ids,
    ):
        obj = dict(row)
        result[row["id"]] = {
            **serialize_record(obj, media_items=media.get(row["id"], [])),
            "parentRecordId": obj["par"],
            "depth": obj["depth"] or 0,
        }
    return result


def thread_ids(c, record_id: int):
    row = _row(c.execute("SELECT root FROM docs WHERE id=?", (record_id,)).fetchone())
    anchor = row[0] or record_id
    order = [
        r[0]
        for r in c.execute(
            """SELECT r.id FROM docs d JOIN src.records r ON r.id=d.id
        LEFT JOIN social_nodes sn ON sn.id=d.id
        WHERE d.root=? AND r.id!=? AND coalesce(sn.chosen,d.id)=d.id ORDER BY coalesce(nullif(r.publish_time,0),r.capture_time),r.id""",
            (anchor, anchor),
        )
    ]
    return anchor, order


@router.get("/thread/{record_id}")
def thread(
    record_id: int,
    page: int | None = Query(None, ge=0),
    size: int = Query(40, ge=1, le=100),
    container: AppContainer = Depends(get_container),
):
    with container.library.reader() as c:
        social = c.execute(
            "SELECT sn.chosen,t.partial FROM social_nodes sn JOIN topic_members t ON t.id=sn.id WHERE sn.id=?",
            (record_id,),
        ).fetchone()
        if social and social[0]:
            record_id = social[0]
        anchor, order = thread_ids(c, record_id)
        hit = order.index(record_id) if record_id in order else -1
        start = ((max(hit, 0) // size) if page is None else page) * size
        page_ids = order[start : start + size]
        parents = []
        node = record_id
        while node != anchor and len(parents) < 64:
            par = c.execute(f"SELECT {_DIRECT_PARENT} FROM docs d {_DIRECT_EDGE} WHERE d.id=?", (node,)).fetchone()
            if not par or not par[0] or par[0] == anchor or par[0] in parents:
                break
            node = par[0]
            parents.append(node)
        rows = _ids(c, [anchor, *page_ids, *parents])
        root = _row(rows.get(anchor))
        subject = c.execute("SELECT subject FROM social_nodes WHERE id=?", (anchor,)).fetchone() if social else None
        return {
            "root": root,
            "partial": bool(social and social[1]) or not (subject[0] if subject else root["isPrimary"]),
            "target": record_id,
            "targetIndex": hit,
            "ancestors": [rows[p] for p in reversed(parents) if p in rows],
            "page": start // size,
            "size": size,
            "total": len(order),
            "items": [rows[i] for i in page_ids if i in rows],
        }


def _range(day: date, minutes: int):
    zone = timezone(timedelta(minutes=minutes))
    return int(datetime.combine(day, datetime.min.time(), tzinfo=zone).timestamp() * 1000)


@router.get("/calendar")
def calendar(
    month: str = Query(pattern=r"^\d{4}-\d{2}$"),
    zone: int = Query(480, ge=-720, le=840),
    platform: str = "",
    container: AppContainer = Depends(get_container),
):
    try:
        first = date.fromisoformat(month + "-01")
        following = (first.replace(day=28) + timedelta(days=4)).replace(day=1)
    except (ValueError, OverflowError):
        raise HTTPException(422, "月份无效")
    start, end = _range(first, zone), _range(following, zone)
    with container.library.reader() as c:
        rows = c.execute(
            """SELECT CAST((s.ts-?)/86400000 AS INTEGER)+1 AS day,
                  count(*) AS captures,count(distinct v.platform||char(0)||v.canonical) AS records
                  FROM captures s JOIN versions v ON v.id=s.version_id
                  WHERE s.ts>=? AND s.ts<? AND (?='' OR v.platform=?) GROUP BY 1 ORDER BY 1""",
            (start, start, end, platform, platform),
        ).fetchall()
        span = c.execute(
            "SELECT (SELECT min(ts) FROM captures WHERE ts>0),(SELECT max(ts) FROM captures)"
        ).fetchone()
        return {"days": [dict(r) for r in rows], "first": span[0], "last": span[1]}


# One row per captured payload; a stable identity can have multiple versions and roles.
DOC_ID = """(SELECT d.id FROM docs d WHERE d.platform=v.platform AND d.canonical=v.canonical
              ORDER BY d.main DESC,d.id LIMIT 1)"""


def _version(row, terms=None):
    return {
        "id": row["id"],
        "recordId": row["rid"],
        "platform": row["platform"],
        "title": row["title"][:250],
        "preview": extract_snippet(row["body"], terms or [], 180),
        "count": row["n"],
        "firstTime": row["first_time"],
        "lastTime": row["last_time"],
        "firstSnapshot": row["first_snap"],
        "lastSnapshot": row["last_snap"],
    }


@router.get("/timeline")
def timeline(
    day: date,
    zone: int = Query(480, ge=-720, le=840),
    platform: str = "",
    primary: bool = True,
    page: int = Query(0, ge=0),
    container: AppContainer = Depends(get_container),
):
    start = _range(day, zone)
    args = (start, start + 86400000, platform, platform, int(primary))
    join = f"""FROM captures s JOIN versions v ON s.version_id=v.id LEFT JOIN docs d ON d.id={DOC_ID}
          WHERE s.ts>=? AND s.ts<? AND (?='' OR v.platform=?) AND (?=0 OR d.main=1)"""
    with container.library.reader() as c:
        count = c.execute("SELECT count(*) " + join, args).fetchone()[0]
        rows = c.execute(
            "SELECT s.id AS snap,s.ts,v.*,d.id AS rid " + join + " ORDER BY s.ts DESC,s.id DESC LIMIT ? OFFSET ?",
            (*args, LIMIT, page * LIMIT),
        ).fetchall()
        return {
            "items": [{**_version(r), "time": r["ts"], "snapshot": r["snap"]} for r in rows],
            "total": count,
            "size": LIMIT,
        }


@router.get("/versions")
def versions(
    q: str = Query("", max_length=256),
    record: int | None = None,
    platform: str = "",
    changed: bool = False,
    page: int = Query(0, ge=0),
    container: AppContainer = Depends(get_container),
):
    with container.library.reader() as c:
        table = "versions v"
        tests = ["1=1"]
        args = []
        if record is not None:
            item = _row(c.execute("SELECT platform,canonical FROM docs WHERE id=?", (record,)).fetchone())
            tests.append("v.platform=? AND v.canonical=?")
            args.extend(item)
        if q.strip():
            query = build_fts5_match_query(q)
            if not query:
                return {"items": [], "total": 0, "size": LIMIT}
            table += " JOIN history_fts ON history_fts.rowid=v.id"
            tests.append("history_fts MATCH ?")
            args.append(query)
        if platform:
            tests.append("v.platform=?")
            args.append(platform)
        if changed:
            tests.append(
                "EXISTS(SELECT 1 FROM versions x WHERE x.platform=v.platform AND x.canonical=v.canonical AND x.id!=v.id)"
            )
        part = " FROM " + table + " WHERE " + " AND ".join(tests)
        total = c.execute("SELECT count(*)" + part, args).fetchone()[0]
        rows = c.execute(
            "SELECT v.*," + DOC_ID + " AS rid" + part + " ORDER BY v.last_time DESC,v.id DESC LIMIT ? OFFSET ?",
            (*args, LIMIT, page * LIMIT),
        )
        terms = extract_highlight_terms(q)
        return {"items": [_version(r, terms) for r in rows], "total": total, "size": LIMIT}


@router.get("/versions/{version}")
def version_detail(version: int, page: int = Query(0, ge=0), container: AppContainer = Depends(get_container)):
    with container.library.reader() as c:
        row = _row(
            c.execute("SELECT v.*," + DOC_ID + " AS rid FROM versions v WHERE v.id=?", (version,)).fetchone()
        )
        dates = c.execute(
            """SELECT id,ts FROM captures WHERE version_id=? ORDER BY ts DESC,id DESC
                         LIMIT ? OFFSET ?""",
            (version, LIMIT, page * LIMIT),
        ).fetchall()
        return {
            **_version(row),
            "title": row["title"],
            "text": row["body"],
            "size": LIMIT,
            "captures": [dict(r) for r in dates],
        }


@router.get("/resources")
def resources(
    q: str = Query("", max_length=200),
    category: Literal["", "code", "web", "file"] = "",
    platform: str = "",
    page: int = Query(0, ge=0),
    container: AppContainer = Depends(get_container),
):
    with container.library.reader() as c:
        args = (q, q, category, category, platform, platform)
        where = """ FROM links l JOIN src.records r ON r.id=l.record_id
            WHERE (instr(lower(l.url),lower(?)) OR instr(lower(r.title),lower(?)))
              AND (?='' OR l.category=?) AND (?='' OR r.platform=?)"""
        total = c.execute("SELECT count(*)" + where, args).fetchone()[0]
        items = c.execute(
            """SELECT l.url,l.host,l.category,r.id AS recordId,r.platform,
              r.author_name AS author,substr(r.title,1,130) AS title,substr(r.plain_text,1,180) AS preview,
              r.capture_time AS time"""
            + where
            + " ORDER BY time DESC,r.id DESC,l.url LIMIT ? OFFSET ?",
            (*args, LIMIT, page * LIMIT),
        )
        return {"items": [dict(r) for r in items], "total": total, "size": LIMIT}


class Folder(BaseModel):
    name: str = Field(min_length=1, max_length=48)
    query: str = Field(min_length=1, max_length=256)
    platforms: list[str] = Field(default_factory=list, max_length=50)
    sources: list[Literal["TEXT_EXACT", "TEXT_SEMANTIC", "OCR_EXACT", "IMAGE_VISUAL"]] = Field(
        min_length=1, max_length=4
    )
    startDate: date | None = None
    endDate: date | None = None
    onlyPrimary: bool = False
    onlyStarred: bool = False
    onlyWithImages: bool = False
    author: str = Field("", max_length=160)
    sort: Literal["relevance", "capture_desc", "capture_asc", "publish_desc"] = "relevance"


@router.get("/folders")
def folders(container: AppContainer = Depends(get_container)):
    return {
        "items": container.archive_db.read(
            lambda c: [
                {"id": r["id"], "name": r["name"], "filters": json.loads(r["filters"])}
                for r in c.execute("SELECT * FROM smart_folders ORDER BY created_at DESC,id DESC")
            ]
        )
    }


@admin.post("/folders")
def save_folder(body: Folder, container: AppContainer = Depends(get_container)):
    if not body.name.strip() or not body.query.strip() or any(len(p) > 100 for p in body.platforms):
        raise HTTPException(422, "请填写文件夹名称和检索词")
    data = body.model_dump(mode="json", exclude={"name"})
    for k in ["startDate", "endDate"]:
        data[k] = data[k] or ""
    try:
        rid = container.archive_db.write(
            lambda c: (
                c.execute(
                    "INSERT INTO smart_folders(name,filters,created_at) VALUES(?,?,?)",
                    (body.name.strip(), json.dumps(data, ensure_ascii=False), int(time.time() * 1000)),
                ).lastrowid
            )
        )
    except sqlite3.IntegrityError:
        raise HTTPException(409, "文件夹名称已存在")
    return {"id": rid}


@admin.delete("/folders/{folder_id}")
def remove_folder(folder_id: int, container: AppContainer = Depends(get_container)):
    count = container.archive_db.write(
        lambda c: c.execute("DELETE FROM smart_folders WHERE id=?", (folder_id,)).rowcount
    )
    if not count:
        raise HTTPException(404, "文件夹已不存在")
    return {"ok": True}


@router.get("/stats")
def stats(zone: int = Query(480, ge=-720, le=840), container: AppContainer = Depends(get_container)):
    with container.library.reader() as c:

        def value(sql):
            return c.execute(sql).fetchone()[0]

        platforms = [
            dict(r)
            for r in c.execute("""SELECT platform,count(*) AS records,sum(is_primary) AS primaryCount,
            sum(image_count>0) AS illustrated FROM src.records GROUP BY platform ORDER BY records DESC""")
        ]
        hours = [
            dict(r)
            for r in c.execute(
                """SELECT strftime('%H',ts/1000,'unixepoch',?) AS hour,
            count(*) AS n FROM captures GROUP BY 1 ORDER BY 1""",
                (f"{zone:+d} minutes",),
            )
        ]
        top = [
            dict(r)
            for r in c.execute(
                """SELECT v.platform,v.canonical,max(v.last_time) AS latest,
            sum(v.n) AS times,count(*) AS versions,substr(v.title,1,130) AS title,
            substr(v.body,1,120) AS preview,"""
                + DOC_ID
                + """ AS recordId
            FROM versions v GROUP BY v.platform,v.canonical ORDER BY times DESC LIMIT 10"""
            )
        ]
        return {
            "platforms": platforms,
            "hours": hours,
            "top": top,
            "captures": value("SELECT count(*) FROM captures"),
            "versions": value("SELECT count(*) FROM versions"),
            "links": value("SELECT count(distinct url) FROM links"),
            "changed": value(
                "SELECT count(*) FROM (SELECT 1 FROM versions GROUP BY platform,canonical HAVING count(*)>1)"
            ),
        }


@router.get("/export/{record_id}")
def export_item(
    record_id: int,
    fmt: Literal["html", "md"] = "html",
    images: bool = True,
    discussion: bool = False,
    container: AppContainer = Depends(get_container),
):
    with tempfile.NamedTemporaryFile(prefix="index-export-", suffix="." + fmt, delete=False) as tmp:
        path = Path(tmp.name)
    try:
        with container.library.reader() as c:
            ids = [record_id]
            if discussion:
                anchor, children = thread_ids(c, record_id)
                ids = [anchor, *children]
            title = write_page(c, container.paths, ids, path, images=images, markdown=fmt == "md")
        return FileResponse(
            path,
            filename=title + "." + fmt,
            media_type="text/markdown" if fmt == "md" else "text/html",
            headers={"Cache-Control": "no-store"},
            background=BackgroundTask(path.unlink, missing_ok=True),
        )
    except BaseException as e:
        path.unlink(missing_ok=True)
        if isinstance(e, ValueError):
            raise HTTPException(422, str(e))
        raise
