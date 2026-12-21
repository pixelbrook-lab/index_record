from __future__ import annotations

import json
import time
from typing import Any, Literal

from fastapi import APIRouter, Depends, HTTPException, Query, status
from pydantic import BaseModel, Field

from app.api.deps import (
    AppContainer,
    AuthPrincipal,
    build_media_url_map,
    get_container,
    require_archive,
    require_auth,
    serialize_record,
)
from app.services.content_render import (
    compute_text_diff,
    default_proxy_url,
    extract_plain_text,
)
from app.db.archive_identity import ArchiveGuard, guard_write
from app.services.relations import _canonical_identity_id, fetch_record_with_relations

router = APIRouter(prefix="/api/v1", tags=["records"])


class BookmarkPayload(BaseModel):
    starred: bool


class TagsPayload(BaseModel):
    tags: list[str] = Field(default_factory=list, max_length=32)


@router.get("/platforms")
def list_platforms(
    _: AuthPrincipal = Depends(require_auth),
    container: AppContainer = Depends(get_container),
) -> dict[str, Any]:
    def _q(conn):
        platforms = [
            {
                "platform": str(r["platform"]),
                "count": int(r["cnt"]),
                "primaryCount": int(r["primary_cnt"]),
            }
            for r in conn.execute(
                """
                SELECT platform, COUNT(*) AS cnt, SUM(CASE WHEN is_primary = 1 THEN 1 ELSE 0 END) AS primary_cnt
                FROM records
                GROUP BY platform
                ORDER BY cnt DESC, platform ASC
                """
            ).fetchall()
        ]
        types = [
            {
                "platform": str(r["platform"]),
                "recordType": str(r["record_type"]),
                "key": f"{r['platform']}:{r['record_type']}",
                "count": int(r["cnt"]),
            }
            for r in conn.execute(
                """
                SELECT platform, record_type, COUNT(*) AS cnt
                FROM records
                GROUP BY platform, record_type
                ORDER BY cnt DESC
                """
            ).fetchall()
        ]
        total = int(conn.execute("SELECT COUNT(*) FROM records").fetchone()[0])
        starred = int(conn.execute("SELECT COUNT(*) FROM records WHERE is_starred = 1").fetchone()[0])
        with_images = int(conn.execute("SELECT COUNT(*) FROM records WHERE image_count > 0").fetchone()[0])
        return {
            "total": total,
            "starred": starred,
            "withImages": with_images,
            "platforms": platforms,
            "types": types,
        }

    return container.archive_db.read(_q)


@router.get("/tags")
def list_tags(
    _: AuthPrincipal = Depends(require_auth),
    container: AppContainer = Depends(get_container),
) -> dict[str, Any]:
    def _q(conn):
        counts: dict[str, int] = {}
        rows = conn.execute("SELECT tags_json FROM records WHERE tags_json != '[]'").fetchall()
        for r in rows:
            try:
                tags = json.loads(r["tags_json"])
            except Exception:
                continue
            if isinstance(tags, list):
                for t in tags:
                    ts = str(t).strip()
                    if ts:
                        counts[ts] = counts.get(ts, 0) + 1
        ordered = sorted(counts.items(), key=lambda kv: (-kv[1], kv[0]))
        return {"tags": [{"name": name, "count": cnt} for name, cnt in ordered]}

    return container.archive_db.read(_q)


RECORD_SORT_SQL: dict[str, str] = {
    "capture_desc": "capture_time DESC, id DESC",
    "capture_asc": "capture_time ASC, id ASC",
    "publish_desc": "CASE WHEN publish_time > 0 THEN publish_time ELSE capture_time END DESC, id DESC",
    "publish_asc": "CASE WHEN publish_time > 0 THEN publish_time ELSE capture_time END ASC, id ASC",
    "images_desc": "image_count DESC, capture_time DESC, id DESC",
    "length_desc": "LENGTH(plain_text) DESC, capture_time DESC, id DESC",
}

GALLERY_SORT_SQL: dict[str, str] = {
    "capture_desc": "r.capture_time DESC, rm.position ASC",
    "capture_asc": "r.capture_time ASC, rm.position ASC",
    "size_desc": "(COALESCE(m.width, 0) * COALESCE(m.height, 0)) DESC, r.capture_time DESC",
}


def _escape_like(value: str) -> str:
    return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")


@router.get("/records")
def list_records(
    platform: str | None = None,
    record_type: str | None = None,
    author: str | None = None,
    only_primary: bool = True,
    only_with_images: bool = False,
    only_starred: bool = False,
    tag: str | None = None,
    start_millis: int | None = None,
    end_millis: int | None = None,
    sort: Literal["capture_desc", "capture_asc", "publish_desc", "publish_asc", "images_desc", "length_desc"] = "capture_desc",
    include_total: bool = True,
    offset: int = Query(default=0, ge=0),
    limit: int = Query(default=40, ge=1, le=200),
    _: AuthPrincipal = Depends(require_auth),
    container: AppContainer = Depends(get_container),
) -> dict[str, Any]:
    clauses: list[str] = []
    params: list[Any] = []
    if platform and platform.strip():
        clauses.append("platform = ?")
        params.append(platform.strip())
    if record_type and record_type.strip():
        if ":" in record_type:
            p, rt = record_type.split(":", 1)
            clauses.append("(platform = ? AND record_type = ?)")
            params.extend([p.strip(), rt.strip()])
        else:
            clauses.append("record_type = ?")
            params.append(record_type.strip())
    if author and author.strip():
        aq = author.strip()
        clauses.append("(LOWER(author_name) LIKE ? ESCAPE '\\' OR LOWER(author_id) = ?)")
        params.extend([f"%{_escape_like(aq.lower())}%", aq.lower()])
    if only_primary:
        clauses.append("is_primary = 1")
    if only_with_images:
        clauses.append("image_count > 0")
    if only_starred:
        clauses.append("is_starred = 1")
    if tag and tag.strip():
        clauses.append("EXISTS (SELECT 1 FROM json_each(records.tags_json) WHERE value = ?)")
        params.append(tag.strip())
    if start_millis is not None and end_millis is not None and start_millis > end_millis:
        start_millis, end_millis = end_millis, start_millis
    if start_millis is not None:
        clauses.append("capture_time >= ?")
        params.append(int(start_millis))
    if end_millis is not None:
        clauses.append("capture_time <= ?")
        params.append(int(end_millis))

    where_sql = ("WHERE " + " AND ".join(clauses)) if clauses else ""
    order_sql = RECORD_SORT_SQL.get(sort, RECORD_SORT_SQL["capture_desc"])

    def _q(conn):
        total = int(conn.execute(f"SELECT COUNT(*) FROM records {where_sql}", params).fetchone()[0]) if include_total else -1
        rows = [
            dict(r)
            for r in conn.execute(
                f"SELECT * FROM records {where_sql} ORDER BY {order_sql} LIMIT ? OFFSET ?",
                [*params, limit, offset],
            ).fetchall()
        ]
        media_map = build_media_url_map(conn, [int(r["id"]) for r in rows])
        items = [
            serialize_record(r, media_items=media_map.get(int(r["id"]), [])[:4], include_rendered_html=False)
            for r in rows
        ]
        return {"total": total, "offset": offset, "limit": limit, "sort": sort, "items": items}

    return container.archive_db.read(_q)


@router.get("/records/by-identity", dependencies=[Depends(require_archive)])
def get_record_by_identity(
    platform: str = Query(min_length=1),
    platform_id: str = Query(min_length=1),
    _: AuthPrincipal = Depends(require_auth),
    container: AppContainer = Depends(get_container),
) -> dict[str, Any]:
    """Cold-data detail fallback endpoint for Android RecordDetailRepository."""
    def _q(conn):
        row = conn.execute(
            "SELECT * FROM records WHERE platform = ? AND platform_id = ? LIMIT 1",
            (platform.strip(), platform_id.strip()),
        ).fetchone()
        if row is None:
            return None
        rec = dict(row)
        rel = fetch_record_with_relations(conn, rec)
        all_ids = [int(rec["id"])] + [int(c["id"]) for c in rel["comments_flat"]]
        if rel["related_parent"] is not None:
            all_ids.append(int(rel["related_parent"]["id"]))
        media_map = build_media_url_map(conn, all_ids)
        return {
            "record": serialize_record(rec, media_items=media_map.get(int(rec["id"]), [])),
            "relatedParent": (
                serialize_record(rel["related_parent"], media_items=media_map.get(int(rel["related_parent"]["id"]), []))
                if rel["related_parent"]
                else None
            ),
            "comments": [
                serialize_record(c, media_items=media_map.get(int(c["id"]), []))
                for c in rel["comments_flat"]
            ],
        }

    result = container.archive_db.read(_q)
    if result is None:
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="未在 NAS 归档中找到该记录")
    return result


def _serialize_comment_tree(nodes: list[dict[str, Any]], media_map: dict[int, list[dict[str, Any]]]) -> list[dict[str, Any]]:
    out: list[dict[str, Any]] = []
    for node in nodes:
        rid = int(node["id"])
        ser = serialize_record(node, media_items=media_map.get(rid, []), include_rendered_html=True)
        ser["children"] = _serialize_comment_tree(node.get("children") or [], media_map)
        out.append(ser)
    return out


@router.get("/records/{record_id}")
def get_record_detail(
    record_id: int,
    _: AuthPrincipal = Depends(require_auth),
    container: AppContainer = Depends(get_container),
) -> dict[str, Any]:
    def _q(conn):
        row = conn.execute("SELECT * FROM records WHERE id = ? LIMIT 1", (int(record_id),)).fetchone()
        if row is None:
            return None
        rec = dict(row)
        rel = fetch_record_with_relations(conn, rec)
        all_ids = [int(rec["id"])] + [int(c["id"]) for c in rel["comments_flat"]]
        if rel["related_parent"] is not None:
            all_ids.append(int(rel["related_parent"]["id"]))
        media_map = build_media_url_map(conn, all_ids)

        snapshots_summary = []
        for s in rel["snapshots"]:
            try:
                parsed = json.loads(s["record_json"])
            except Exception:
                parsed = {}
            content_preview = extract_plain_text(
                str(parsed.get("content") or ""),
                str(parsed.get("contentFormat") or "plain_text"),
            )[:120]
            snapshots_summary.append(
                {
                    "id": int(s["id"]),
                    "key": s["snap_key"],
                    "captureTime": int(s["capture_time"]),
                    "legacy": bool(s["legacy"]),
                    "title": str(parsed.get("title") or ""),
                    "preview": content_preview,
                    "charCount": len(str(parsed.get("content") or "")),
                }
            )

        return {
            "record": serialize_record(
                rec,
                media_items=media_map.get(int(rec["id"]), []),
                include_rendered_html=True,
                include_markdown=True,
            ),
            "relatedParent": (
                serialize_record(
                    rel["related_parent"],
                    media_items=media_map.get(int(rel["related_parent"]["id"]), []),
                    include_rendered_html=True,
                )
                if rel["related_parent"]
                else None
            ),
            "commentTree": _serialize_comment_tree(rel["comment_tree"], media_map),
            "commentsCount": len(rel["comments_flat"]),
            "snapshots": snapshots_summary,
        }

    data = container.archive_db.read(_q)
    if data is None:
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="记录不存在")
    return data


@router.get("/records/{record_id}/diff")
def get_record_snapshot_diff(
    record_id: int,
    from_snapshot: int = Query(...),
    to_snapshot: int = Query(...),
    _: AuthPrincipal = Depends(require_auth),
    container: AppContainer = Depends(get_container),
) -> dict[str, Any]:
    def _q(conn):
        rec = conn.execute("SELECT id, platform, platform_id FROM records WHERE id = ?", (int(record_id),)).fetchone()
        if rec is None:
            return None
        canon_id = _canonical_identity_id(str(rec["platform"]), str(rec["platform_id"]))
        s1 = conn.execute(
            "SELECT * FROM snapshots WHERE id = ? AND platform = ? AND (identity_id = ? OR identity_id = ?)",
            (int(from_snapshot), rec["platform"], canon_id, rec["platform_id"]),
        ).fetchone()
        s2 = conn.execute(
            "SELECT * FROM snapshots WHERE id = ? AND platform = ? AND (identity_id = ? OR identity_id = ?)",
            (int(to_snapshot), rec["platform"], canon_id, rec["platform_id"]),
        ).fetchone()
        if s1 is None or s2 is None:
            return False
        try:
            p1 = json.loads(s1["record_json"])
        except Exception:
            p1 = {}
        try:
            p2 = json.loads(s2["record_json"])
        except Exception:
            p2 = {}
        t1 = extract_plain_text(str(p1.get("content") or ""), str(p1.get("contentFormat") or "plain_text"))
        t2 = extract_plain_text(str(p2.get("content") or ""), str(p2.get("contentFormat") or "plain_text"))
        title1 = str(p1.get("title") or "")
        title2 = str(p2.get("title") or "")
        full1 = f"{title1}\n\n{t1}".strip() if title1 else t1
        full2 = f"{title2}\n\n{t2}".strip() if title2 else t2
        return {
            "from": {"id": int(s1["id"]), "captureTime": int(s1["capture_time"])},
            "to": {"id": int(s2["id"]), "captureTime": int(s2["capture_time"])},
            "diff": compute_text_diff(full1, full2),
        }

    res = container.archive_db.read(_q)
    if res is None:
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="记录不存在")
    if res is False:
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="快照不存在")
    return res


@router.post("/records/{record_id}/bookmark")
def set_record_bookmark(
    record_id: int,
    body: BookmarkPayload,
    expected: ArchiveGuard | None = Depends(require_archive),
    container: AppContainer = Depends(get_container),
) -> dict[str, Any]:
    now = int(time.time() * 1000)

    def _tx(conn):
        guard_write(conn, expected)
        row = conn.execute("SELECT tags_json FROM records WHERE id = ?", (int(record_id),)).fetchone()
        if row is None:
            return None
        conn.execute(
            "UPDATE records SET is_starred = ?, updated_at = ? WHERE id = ?",
            (1 if body.starred else 0, now, int(record_id)),
        )
        conn.execute(
            """INSERT INTO reading_marks(record_id,starred_at) VALUES(?,?)
               ON CONFLICT(record_id) DO UPDATE SET starred_at=max(starred_at,excluded.starred_at)""",
            (record_id, now),
        )
        return json.loads(row["tags_json"] or "[]")

    tags = container.archive_db.write(_tx)
    if tags is None:
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="记录不存在")
    container.fts_db.update_record_meta_flags(record_id, is_starred=1 if body.starred else 0, tags=tags)
    return {"ok": True, "id": record_id, "isStarred": body.starred}


@router.put("/records/{record_id}/tags")
def set_record_tags(
    record_id: int,
    body: TagsPayload,
    expected: ArchiveGuard | None = Depends(require_archive),
    container: AppContainer = Depends(get_container),
) -> dict[str, Any]:
    cleaned: list[str] = []
    seen: set[str] = set()
    for t in body.tags:
        s = t.strip()[:32]
        if s and s not in seen:
            seen.add(s)
            cleaned.append(s)
    now = int(time.time() * 1000)

    def _tx(conn):
        guard_write(conn, expected)
        row = conn.execute("SELECT is_starred FROM records WHERE id = ?", (int(record_id),)).fetchone()
        if row is None:
            return None
        conn.execute(
            "UPDATE records SET tags_json = ?, updated_at = ? WHERE id = ?",
            (json.dumps(cleaned, ensure_ascii=False), now, int(record_id)),
        )
        conn.execute(
            """INSERT INTO reading_marks(record_id,tags_at) VALUES(?,?)
               ON CONFLICT(record_id) DO UPDATE SET tags_at=max(tags_at,excluded.tags_at)""",
            (record_id, now),
        )
        return int(row["is_starred"])

    starred = container.archive_db.write(_tx)
    if starred is None:
        raise HTTPException(status_code=status.HTTP_404_NOT_FOUND, detail="记录不存在")
    container.fts_db.update_record_meta_flags(record_id, is_starred=starred, tags=cleaned)
    return {"ok": True, "id": record_id, "tags": cleaned}


@router.get("/gallery")
def list_gallery(
    platform: str | None = None,
    only_archived: bool = False,
    only_with_ocr: bool = False,
    q: str | None = None,
    sort: Literal["capture_desc", "capture_asc", "size_desc"] = "capture_desc",
    offset: int = Query(default=0, ge=0),
    limit: int = Query(default=48, ge=1, le=120),
    _: AuthPrincipal = Depends(require_auth),
    container: AppContainer = Depends(get_container),
) -> dict[str, Any]:
    clauses = ["m.status != 'GONE'"]
    params: list[Any] = []
    if platform and platform.strip():
        clauses.append("r.platform = ?")
        params.append(platform.strip())
    if only_archived:
        clauses.append("m.status = 'DONE'")
    if only_with_ocr:
        clauses.append("m.ocr_text != ''")
    if q and q.strip():
        pat = f"%{_escape_like(q.strip().lower())}%"
        clauses.append("(LOWER(m.ocr_text) LIKE ? ESCAPE '\\' OR LOWER(r.title) LIKE ? ESCAPE '\\' OR LOWER(r.author_name) LIKE ? ESCAPE '\\')")
        params.extend([pat, pat, pat])
    where_sql = "WHERE " + " AND ".join(clauses)
    order_sql = GALLERY_SORT_SQL.get(sort, GALLERY_SORT_SQL["capture_desc"])

    def _q(conn):
        total = int(
            conn.execute(
                f"""
                SELECT COUNT(*)
                FROM record_media rm
                JOIN media_map m ON m.id = rm.media_id
                JOIN records r ON r.id = rm.record_id
                {where_sql}
                """,
                params,
            ).fetchone()[0]
        )
        rows = conn.execute(
            f"""
            SELECT m.id AS media_id, m.url, m.sha256, m.ext, m.status, m.width, m.height, m.ocr_text,
                   r.id AS record_id, r.platform, r.record_type, r.title, r.author_name, r.capture_time, r.plain_text
            FROM record_media rm
            JOIN media_map m ON m.id = rm.media_id
            JOIN records r ON r.id = rm.record_id
            {where_sql}
            ORDER BY {order_sql}
            LIMIT ? OFFSET ?
            """,
            [*params, limit, offset],
        ).fetchall()
        items = []
        for row in rows:
            d = dict(row)
            if d["status"] == "DONE" and d["sha256"]:
                orig_url = f"/api/v1/media/{d['sha256']}"
                thumb_url = f"/api/v1/media/{d['sha256']}?thumb=1"
            else:
                orig_url = default_proxy_url(d["url"], thumb=False)
                thumb_url = default_proxy_url(d["url"], thumb=True)
            items.append(
                {
                    "mediaId": int(d["media_id"]),
                    "recordId": int(d["record_id"]),
                    "platform": d["platform"],
                    "recordType": d["record_type"],
                    "title": d["title"] or (d["plain_text"] or "")[:60],
                    "authorName": d["author_name"],
                    "captureTime": int(d["capture_time"]),
                    "width": int(d["width"] or 0),
                    "height": int(d["height"] or 0),
                    "status": d["status"],
                    "ocrText": d["ocr_text"] or "",
                    "origUrl": orig_url,
                    "thumbUrl": thumb_url,
                }
            )
        return {"total": total, "offset": offset, "limit": limit, "items": items}

    return container.archive_db.read(_q)
