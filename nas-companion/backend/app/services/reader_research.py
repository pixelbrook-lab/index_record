"""Small, provenance-preserving views for the read-only reader. No web access."""

from __future__ import annotations

import asyncio
import sqlite3
from contextlib import closing

from app import reader_models as models
from app.db.archive_identity import read_identity
from app.services import discussion_branches as branches
from app.services import reader_content as content
from app.services import reader_queries as queries
from app.services import research_library as library
from app.services.archive_lookup import lookup_url
from app.services.library_index import extract_links
from app.services.picture_search import find_pictures
from app.services.reader_content import ReaderError, clean, page, ref, source, stamp
from app.services.reading_activity import _hidden, _status_fields, _visibility
from app.services.relations import _canonical_identity_id, record_for_identity


def _item(r, origin):
    return {
        **ref(r["platform"], r["platformId"], origin=origin),
        "title": clean(r.get("title"), 160),
        "excerpt": clean(r.get("excerpt"), 200),
        "author": clean(r.get("author"), 80),
        "collected_at": stamp(r.get("captureTime") or r.get("time")),
    }


def _branch(c, name, arg, origin):
    try:
        block = branches.branch_page(
            c,
            scope="branch" if name == "branch_updates" else "topic",
            platform=arg.platform,
            platform_id=arg.platform_id,
            mode=arg.mode,
            filter_by=arg.filter_by,
            since=arg.since_ms,
            page=arg.page,
            size=arg.size,
        )
    except LookupError as exc:
        raise ReaderError("尚无此内容的讨论目录。") from exc
    entries = []
    for row in block["items"]:
        entries.append(
            dict(
                **_item(row, origin),
                floor=row["floor"],
                relation=row["relation"],
                parent_id=row["parentId"] or None,
                partial=row["partial"],
                owner=row["owner"],
                with_images=row["images"],
                with_links=row["links"],
                kind=row["kind"],
                published_at=stamp(row["publishTime"]),
            )
        )
    return dict(
        **page(entries, block["total"], arg),
        topic_id=block["topicId"],
        scope=block["scope"],
        summary=block["summary"],
        owner_known=block["ownerKnown"],
        followed=block["followed"],
        note="汇总只涵盖已收录、可定位的内容。引用或回复关系不完整时请核对原文。",
    )


def _related(c, arg, origin):
    row = content.record(c, arg)
    # Use evidence that survives re-indexing. Never infer a thread relation from a common word.
    cur = c.execute(
        """
        WITH evidence AS (
            SELECT b.record_id rid,'link' basis,a.url url
              FROM links a JOIN links b ON b.url=a.url WHERE a.record_id=:id
            UNION ALL
            SELECT b.record_id,'picture',NULL FROM src.record_media a
              JOIN src.media_map ma ON ma.id=a.media_id AND ma.status='DONE' AND ma.sha256!=''
              JOIN src.media_map mb ON mb.sha256=ma.sha256 AND mb.status='DONE'
              JOIN src.record_media b ON mb.id=b.media_id WHERE a.record_id=:id
        ), candidates AS (
            SELECT e.rid,min(e.url) url,max(e.basis='picture') shared_image
              FROM evidence e JOIN src.records r ON r.id=e.rid
            WHERE e.rid!=:id AND (:other=0 OR r.platform!=:p) GROUP BY e.rid
        )
        SELECT r.platform,r.platform_id,substr(r.title,1,180),r.author_name,r.capture_time,
               a.url,a.shared_image,count(*) OVER()
        FROM candidates a JOIN src.records r ON r.id=a.rid
        ORDER BY r.capture_time DESC,r.id DESC LIMIT :n OFFSET :off""",
        {
            "id": row["id"],
            "other": arg.other_platforms_only,
            "p": arg.platform,
            "n": arg.size,
            "off": arg.page * arg.size,
        },
    )
    rows = cur.fetchall()
    entries = [
        dict(
            **ref(p, key, origin=origin),
            title=clean(title, 160),
            author=clean(author, 80),
            collected_at=stamp(ts),
            shared_url=source(url),
            shared_link=bool(url),
            same_image=bool(photo),
        )
        for p, key, title, author, ts, url, photo, _ in rows
    ]
    return page(entries, rows[0][-1] if rows else 0, arg)


def _timeline(c, arg, origin, diff):
    left, right = arg.interval()
    params = {
        "p": arg.platform,
        "a": left,
        "b": right,
        "n": arg.size,
        "off": arg.page * arg.size,
    }
    if diff and arg.followed_only:
        keys = """SELECT DISTINCT d.platform,d.canonical FROM src.topic_focus f
            CROSS JOIN topic_members m ON m.platform=f.platform AND m.topic=f.topic_id
            CROSS JOIN docs d ON d.id=m.id
            WHERE f.state='followed' AND (:p IS NULL OR f.platform=:p)"""
    elif diff:
        # A record with only one indexed text value cannot have a text change.
        keys = """SELECT platform,canonical FROM versions
            WHERE (:p IS NULL OR platform=:p) GROUP BY platform,canonical HAVING count(*)>1"""
    else:
        key = _canonical_identity_id(arg.platform, arg.platform_id)
        topic = c.execute(
            """SELECT m.topic FROM docs d JOIN topic_members m ON m.id=d.id
            WHERE d.platform=? AND d.canonical=? ORDER BY d.main DESC,d.id LIMIT 1""",
            (arg.platform, key),
        ).fetchone()
        params["topic"] = (topic and topic[0]) or key
        keys = """SELECT :p,:topic UNION SELECT d.platform,d.canonical
            FROM topic_members m JOIN docs d ON d.id=m.id
            WHERE m.platform=:p AND m.topic=:topic"""
    # Compare adjacent observations per identity. Looking up a predecessor for
    # every capture is quadratic in the number of visits to a popular post.
    # Only the first in-range observation needs the most recent pre-window
    # value; take one indexed candidate per version before sorting those.
    sorting = "DESC" if diff else "ASC"
    rows = c.execute(
        f"""
        WITH keys(platform,canonical) AS ({keys}), history AS (
            SELECT s.id,s.ts,s.version_id vid,k.platform,k.canonical,
                lag(s.version_id) OVER (PARTITION BY k.platform,k.canonical ORDER BY s.ts,s.id) prev
            FROM keys k CROSS JOIN versions v ON v.platform=k.platform AND v.canonical=k.canonical
            CROSS JOIN captures s ON s.version_id=v.id AND s.ts>=:a AND s.ts<:b
        ), ordered AS MATERIALIZED (
            SELECT h.id,h.ts,h.vid,h.platform,h.canonical,
            CASE WHEN h.prev IS NULL AND :a>0 THEN (
                SELECT prev.version_id FROM versions older
                CROSS JOIN captures prev ON prev.id=(
                    SELECT id FROM captures WHERE version_id=older.id AND ts<:a
                    ORDER BY ts DESC,id DESC LIMIT 1)
                WHERE older.platform=h.platform AND older.canonical=h.canonical
                ORDER BY prev.ts DESC,prev.id DESC LIMIT 1) ELSE h.prev END prior
            FROM history h WHERE h.prev IS NOT h.vid
        ), changes AS MATERIALIZED (
            SELECT * FROM ordered WHERE prior IS NOT vid {"AND prior IS NOT NULL" if diff else ""}
        ), batch AS (
            SELECT * FROM changes ORDER BY ts {sorting},id {sorting} LIMIT :n OFFSET :off
        )
        SELECT totals.n,b.*,substr(v.title,1,180) title,substr(v.body,1,230) excerpt,
            substr(old.title,1,160) prior_title,substr(old.body,1,210) prior_excerpt
        FROM (SELECT count(*) n FROM changes) totals LEFT JOIN batch b ON 1
        LEFT JOIN versions v ON v.id=b.vid LEFT JOIN versions old ON old.id=b.prior
        ORDER BY b.ts {sorting},b.id {sorting}""",
        params,
    ).fetchall()
    out = []
    for row in rows:
        if row["id"] is None:
            continue
        item = dict(
            **ref(row["platform"], row["canonical"], origin=origin),
            captured_at=stamp(row["ts"]),
            title=clean(row["title"], 155),
            excerpt=clean(row["excerpt"], 190),
            change="first" if not row["prior"] else "changed",
        )
        if row["prior"]:
            item.update(
                previous_title=clean(row["prior_title"], 135),
                previous_excerpt=clean(row["prior_excerpt"], 160),
            )
        out.append(item)
    return {
        **page(out, rows[0]["n"] if rows else 0, arg),
        "note": "仅按已收录的文本版本排序，可能包含摘要补全或格式变化。采集日期不等于编辑日期。",
    }


def _collections(c, arg, origin):
    if arg.folder_id is None:
        folders = [
            row for row in library.collections(c)["items"] if row.get("mcpAllowed")
        ]
        entries = [
            {"folder_id": f["id"], "name": clean(f["name"], 48), "pinned": f["pinned"]}
            for f in folders[arg.page * arg.size : (arg.page + 1) * arg.size]
        ]
        return page(entries, len(folders), arg)
    if not c.execute(
        "SELECT 1 FROM src.research_collections WHERE id=? AND mcp_allowed=1",
        (arg.folder_id,),
    ).fetchone():
        raise ReaderError("未找到已授权的专题。可在资料库的专题设置中允许 MCP 查询。")
    try:
        data = library.collection(c, arg.folder_id, page=arg.page, size=arg.size)
    except KeyError as exc:
        raise ReaderError("没有找到这个专题，请先列出可用专题。") from exc
    items = [
        dict(**_item(r, origin), pinned=r["pinned"], matched=r["matched"])
        for r in data["items"]
    ]
    return {
        **page(items, data["total"], arg),
        "folder_id": arg.folder_id,
        "name": clean(data["item"]["name"], 48),
    }


def _annual(c, year, origin):
    data = library.annual(c, year)
    months = []
    for m in data["months"]:
        metrics = {
            k: m[k]
            for k in (
                "month",
                "captures",
                "records",
                "activeOpens",
                "activeDays",
                "topics",
            )
        }
        metrics["highlights"] = [_item(r, origin) for r in m["highlights"][:1]]
        months.append(metrics)
    return {
        "year": year,
        "zone": "UTC+08:00",
        "totals": data["totals"],
        "months": months,
        "platforms": data["platforms"][:25],
        "revisited": [
            dict(**_item(r, origin), opens=r["opens"], days=r["days"])
            for r in data["revisited"][:8]
        ],
        "note": "月度主内容与回复按收录计，主动打开基于已上报事件，不推断阅读时长。",
    }


def library_query(c, name, arg, origin):
    if name in ("thread_digest", "branch_updates"):
        return _branch(c, name, arg, origin)
    if name in ("topic_timeline", "archive_diff"):
        return _timeline(c, arg, origin, diff=name == "archive_diff")
    if name == "collection_read":
        return _collections(c, arg, origin)
    if name == "annual_review":
        return _annual(c, arg.year, origin)
    if name == "find_by_url":
        if not source(arg.url):
            raise ReaderError("请使用可识别的公开原文链接。")
        items = lookup_url(c, arg.url, limit=arg.size + 1)
        return {
            "items": [
                dict(
                    **_item(r, origin),
                    source_url=source(r["sourceUrl"]),
                    matched_by=r["kind"],
                )
                for r in items[: arg.size]
            ],
            "more": len(items) > arg.size,
            "note": "只查库内已知地址，未展开短链接。",
        }
    if name == "resource_search":
        data = library.assets(
            c,
            arg.query or "",
            arg.category or "",
            arg.platform or "",
            arg.page,
            arg.size,
        )
        return page(
            [
                {
                    "url": source(r["url"]),
                    "host": clean(r["host"], 100),
                    "category": r["category"],
                    "context": _item(r["source"], origin),
                }
                for r in data["items"]
            ],
            data["total"],
            arg,
        )
    if name == "related":
        return _related(c, arg, origin)
    raise ReaderError("未开放此工具。")


def _proof(services, guard, items, arg):
    with closing(
        sqlite3.connect(
            services.paths.archive_db.as_uri() + "?mode=ro", uri=True, timeout=3
        )
    ) as c:
        c.row_factory = sqlite3.Row
        c.execute("PRAGMA query_only=ON")
        c.execute("BEGIN")
        read_identity(c, guard)
        for entry in items:
            row = record_for_identity(c, entry["platform"], entry["platform_id"])
            if not row or entry["visibility"] in ("deleted", "unavailable"):
                continue
            text = clean(row["plain_text"], len(row["plain_text"] or "") + 4096)
            at = text.lower().find(arg.query.lower())
            if at < 0:
                terms = queries.extract_highlight_terms(arg.query)
                at = next(
                    (
                        i
                        for word in terms
                        if word and (i := text.lower().find(word.lower())) >= 0
                    ),
                    -1,
                )
            start = max(0, at - arg.length // 3)
            entry.update(
                context=text[start : start + arg.length],
                offset=start,
                context_is_hit=at >= 0,
                total_characters=len(text),
                collected_at=stamp(row["capture_time"]),
            )
            entry["resources"] = list(
                dict.fromkeys(
                    u
                    for url, *_ in extract_links((row["content"] or "")[:120000])
                    if (u := source(url))
                )
            )[:3]


def _browse(services, guard, arg, origin):
    left, right = arg.interval()
    conditions = ["capture_time>=?", "capture_time<?"]
    args = [left, right]
    for field, val in (("platform", arg.platform), ("record_type", arg.record_type)):
        if val is not None:
            conditions.append(field + "=?")
            args.append(val)
    if arg.author:
        conditions.append("(instr(lower(author_name),lower(?))>0 OR author_id=?)")
        args.extend((arg.author, arg.author))
    if arg.primary_only:
        conditions.append("is_primary=1")
    if arg.with_images:
        conditions.append("image_count>0")
    if arg.starred_only:
        conditions.append("is_starred=1")
    if arg.tag:
        conditions.append("EXISTS (SELECT 1 FROM json_each(tags_json) WHERE value=?)")
        args.append(arg.tag)

    def fetch(c):
        read_identity(c, guard)
        where = " AND ".join(conditions)
        total = c.execute(
            "SELECT count(*) FROM records WHERE " + where, args
        ).fetchone()[0]
        rows = c.execute(
            f"""SELECT platform,platform_id,substr(title,1,160) title,
                substr(plain_text,1,240) snippet,source_url,capture_time,author_name,image_count,{_status_fields("r")}
            FROM records r WHERE {where} ORDER BY capture_time DESC,id DESC LIMIT ? OFFSET ?""",
            [*args, arg.size, arg.page * arg.size],
        )
        items = []
        for r in rows:
            state = _visibility(r, r["platform"], "r")
            hidden = _hidden(state)
            items.append(
                dict(
                    **ref(r["platform"], r["platform_id"], origin=origin),
                    visibility=state,
                    title="" if hidden else clean(r["title"], 160),
                    author=clean(r["author_name"], 80),
                    excerpt="" if hidden else clean(r["snippet"]),
                    image_count=r["image_count"],
                    source_url=source(r["source_url"]),
                    collected_at=stamp(r["capture_time"]),
                )
            )
        return page(items, total, arg)

    return services.archive_db.read(fetch)


async def multi_search(services, guard, name, arg, origin):
    if not arg.query:
        return await asyncio.to_thread(_browse, services, guard, arg, origin)
    request = models.Search(**arg.model_dump(exclude={"length"}))
    result = await queries.search(services, request, origin)
    if name == "evidence_pack":
        await asyncio.to_thread(_proof, services, guard, result["items"], arg)
        result["note"] = (
            "context_is_hit 为 false 时正文仅作背景。图片文字和近义命中请分别核对 OCR 及原文。"
        )
    return result


async def image_matches(services, arg, origin):
    def locate(c):
        row = content.record(c, arg)
        hit = c.execute(
            """SELECT CASE WHEN m.status='DONE' THEN m.id END FROM record_media rm JOIN media_map m ON m.id=rm.media_id
            WHERE rm.record_id=? ORDER BY rm.position,m.id LIMIT 1 OFFSET ?""",
            (row["id"], arg.image - 1),
        ).fetchone()
        return hit[0] if hit else None

    mid = await asyncio.to_thread(services.archive_db.read, locate)
    if not mid:
        raise ReaderError("未找到已归档的这张配图。")
    try:
        async with services.image_search_lock:
            data = await find_pictures(
                services, media_id=mid, limit=arg.size, source_limit=3, use_remote=False
            )
    except (OSError, ValueError) as exc:
        raise ReaderError("原图或缩略图不可用，暂时无法比对。") from exc
    return {
        "items": [
            {
                "kind": r["kind"],
                "score": r["score"],
                "sources": [_item(v, origin) for v in r["sources"]],
            }
            for r in data["items"]
        ],
        "notice": data["notice"],
    }
