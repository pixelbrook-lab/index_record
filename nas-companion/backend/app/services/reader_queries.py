"""Queries for the read-only MCP. Always return provenance, never live web or sync metadata."""

from __future__ import annotations

import asyncio
import re
from collections import defaultdict
from urllib.parse import urlsplit

from app.search.hybrid_search import SearchRequestParams
from app.search.tokenizer import (
    build_fts5_match_query,
    extract_highlight_terms,
    extract_snippet,
)
from app.services import reading_activity
from app.services.archive_history import visibility
from app.services.reader_content import clean, page, ref, source, stamp

MODES = {
    "text": ["TEXT_EXACT"],
    "ocr": ["OCR_EXACT"],
    "exact": ["TEXT_EXACT", "OCR_EXACT"],
    "semantic": ["TEXT_SEMANTIC"],
    "visual": ["IMAGE_VISUAL"],
    "hybrid": ["TEXT_EXACT", "OCR_EXACT", "TEXT_SEMANTIC", "IMAGE_VISUAL"],
}


async def search(services, arg, origin):
    left, right = arg.interval()
    ready = services.library.thread is None or services.library.ready.is_set()
    group = arg.group == "topic" and ready
    cfg = services.settings_manager.get()
    requested = MODES[arg.mode]
    req = SearchRequestParams(
        query=arg.query,
        sources=requested,
        offset=arg.page * arg.size,
        limit=min(arg.size, 600 - arg.page * arg.size),
        web=True,
        sort=arg.sort,
        start_millis=left if arg.start else None,
        end_millis=right - 1 if arg.end else None,
        platforms=[arg.platform] if arg.platform else [],
        types=[arg.record_type] if arg.record_type else [],
        only_primary=arg.primary_only,
        only_with_images=arg.with_images,
        only_starred=arg.starred_only,
        tag=arg.tag,
        author=arg.author,
        group_topics=group,
        group_index=services.library if group else None,
    )
    result = await services.search_service.search(req, cfg)
    data = result["results"]
    context_pending = not ready
    if data and ready:
        context_pending = await asyncio.to_thread(services.library.attach_context, data)
    notices = []
    if context_pending:
        notices.append("讨论目录仍在准备，暂时只能确认当前记录。")
    if (
        result.get("error_message")
        or ("TEXT_SEMANTIC" in requested and cfg.embedding.provider == "disabled")
        or (
            "IMAGE_VISUAL" in requested
            and (cfg.vision.provider == "disabled" or not cfg.vision.model)
        )
    ):
        notices.append("请求的部分检索通道不可用，已保留其他命中。")
    if result.get("windowFull") or result.get("matchedCount", 0) >= 600:
        notices.append(
            "候选已达到 600 条上限，请按时间或平台缩小范围。数量不代表全库总数。"
        )
    items = []
    for hit in data:
        r = hit["record"]
        ctx = hit.get("context", {})
        thread = hit.get("thread", {})
        matches = thread.get("matches", [])
        topic = ctx.get("topicId") or thread.get("topicId")
        state = visibility(r["platform"], r["content"], r["extraMetadata"])
        title = r.get("title") or ctx.get("topicTitle")
        text = (
            hit["textExactSnippet"] or hit["textSemanticSnippet"] or r["plainSnippet"]
        )
        hidden = state in ("deleted", "unavailable")
        items.append(
            dict(
                **ref(r["platform"], r["platformId"], topic=topic, origin=origin),
                title="" if hidden else clean(title, 160),
                record_type=r["recordType"],
                primary=r["isPrimary"],
                author=clean(r["authorName"], 70),
                visibility=state,
                excerpt="原站已不可见，归档保留" if hidden else clean(text),
                collected_at=stamp(r["captureTime"]),
                published_at=stamp(r["publishTime"]),
                source_url=source(r["sourceUrl"]),
                image_count=r["imageCount"],
                matched_by=hit["sources"],
                ocr_excerpts=[]
                if hidden
                else [clean(v["snippet"], 140) for v in hit["matchedOcrItems"][:2]],
                partial_context=ctx.get("partial", True),
                hits_in_group=len(matches) or 1,
                other_hit_ids=[
                    m["platformId"]
                    for m in matches
                    if m["platformId"] != r["platformId"]
                ][:4],
            )
        )
    output = page(items, result["total"], arg)
    if (arg.page + 1) * arg.size >= 600:
        output["next_page"] = None
    return dict(
        **output,
        group="topic" if group else "record",
        requested_sources=requested,
        candidate_counts=result["route_counts"],
        notices=notices,
    )


def timeline(c, arg, origin):
    query = build_fts5_match_query(arg.query)
    if not query:
        return page([], 0, arg)
    # The date is a capture date, not the version's last-seen date. A version
    # observed again outside the period must remain findable inside it.
    start, end = arg.interval()
    where = """ FROM history_fts h JOIN versions v ON v.id=h.rowid
        WHERE history_fts MATCH :query AND (:p IS NULL OR v.platform=:p)
        AND EXISTS (SELECT 1 FROM captures c WHERE c.version_id=v.id AND c.ts>=:a AND c.ts<:b) """
    params = {
        "query": query,
        "p": arg.platform,
        "a": start,
        "b": end,
        "n": arg.size,
        "off": arg.page * arg.size,
    }
    total = c.execute("SELECT count(*)" + where, params).fetchone()[0]
    results = c.execute(
        """SELECT v.platform,v.canonical,v.title,v.body,v.first_time,v.last_time,
            (SELECT max(c.ts) FROM captures c WHERE c.version_id=v.id AND c.ts>=:a AND c.ts<:b) seen,
            (SELECT d.storage FROM docs d WHERE d.platform=v.platform AND d.canonical=v.canonical
             ORDER BY d.main DESC,d.id LIMIT 1) stored_id"""
        + where
        + " ORDER BY seen DESC,v.id DESC LIMIT :n OFFSET :off",
        params,
    )
    terms = extract_highlight_terms(arg.query)
    items = [
        dict(
            **ref(v["platform"], v["stored_id"] or v["canonical"], origin=origin),
            title=clean(v["title"], 160),
            excerpt=clean(extract_snippet(v["body"], terms, 200)),
            seen_in_range=stamp(v["seen"]),
            first_seen=stamp(v["first_time"]),
            last_seen=stamp(v["last_time"]),
        )
        for v in results
    ]
    return dict(
        **page(items, total, arg),
        note="历史标题与正文命中。用 history 读取版本，采集时间不等于编辑时间。",
    )


def activity(c, arg, origin, *, changes):
    data = (reading_activity.topic_changes if changes else reading_activity.focus_list)(
        c, **arg.model_dump()
    )
    items = []
    for item in data["items"]:
        fields = dict(
            **ref(
                item["platform"],
                item["platformId"],
                topic=item["topicId"],
                origin=origin,
            ),
            title=clean(item["title"]),
            visibility=item["visibility"],
        )
        if changes:
            fields.update(
                kind=item["kind"],
                author=clean(item["author"], 80),
                excerpt=clean(item["excerpt"]),
                floor=item["floor"],
                collected_at=stamp(item["captureTime"]),
                published_at=stamp(item["publishTime"]),
            )
        else:
            fields.update(
                state=item["state"],
                last_opened=stamp(item["lastOpenedAt"]),
                sessions=item["sessions"],
                days=item["days"],
                new_count=item["newCount"],
                late_count=item["lateCount"],
                stored=item["stored"],
            )
        items.append(fields)
    return dict(
        **page(items, data["total"], arg),
        note="仅统计归档中已有的变化。读取不会标为已读。"
        if changes
        else "按最近 30 天的主动访问统计，间隔不足 30 分钟合并。",
    )


def recap(c, arg):
    start, end = arg.interval()
    params = {"a": start, "b": end, "p": arg.platform}
    # Collapse roles before counting: two X identities can reference one status.
    rows = c.execute(
        """WITH by_item AS (
        SELECT v.platform,v.canonical,count(*) observations,count(DISTINCT v.id) versions,
            min(c.ts) first_time,max(c.ts) last_time,
            EXISTS (SELECT 1 FROM docs d WHERE d.platform=v.platform AND d.canonical=v.canonical AND d.main=1) main
        FROM captures c JOIN versions v ON v.id=c.version_id
        WHERE c.ts>=:a AND c.ts<:b AND (:p IS NULL OR v.platform=:p)
        GROUP BY v.platform,v.canonical)
        SELECT platform,sum(observations) captures,count(*) records,sum(main) primary_records,
               sum(versions) text_versions,sum(versions>1) with_multiple_versions,min(first_time) lo,max(last_time) hi
        FROM by_item GROUP BY platform ORDER BY records DESC,platform""",
        params,
    ).fetchall()
    # Include the preceding event when a visit straddles the start boundary.
    visits = c.execute(
        """WITH seq AS (
        SELECT platform,topic_id,opened_at,lag(opened_at) OVER (
            PARTITION BY platform,topic_id ORDER BY opened_at,event_id) prev
        FROM src.reading_visits WHERE opened_at>=:a-1800000 AND opened_at<:b
          AND (:p IS NULL OR platform=:p))
        SELECT count(*),count(distinct platform||char(0)||topic_id),
               coalesce(sum(prev IS NULL OR opened_at-prev>=1800000),0),
               count(distinct (opened_at+28800000)/86400000)
        FROM seq WHERE opened_at>=:a""",
        params,
    ).fetchone()
    fields = (
        "captures",
        "records",
        "primary_records",
        "text_versions",
        "with_multiple_versions",
    )
    return {
        "period": {"start": arg.start, "end": arg.end, "zone": "UTC+08:00"},
        "first_capture": stamp(min((v["lo"] for v in rows), default=None)),
        "last_capture": stamp(max((v["hi"] for v in rows), default=None)),
        "totals": {key: sum(v[key] for v in rows) for key in fields},
        "platforms": [
            {key: v[key] for key in ("platform", *fields)} for v in rows[:40]
        ],
        "platform_count": len(rows),
        "active_opens": visits[0],
        "topics_opened": visits[1],
        "sessions_started": visits[2],
        "active_days": visits[3],
        "note": "采集包含自动加载的评论。主动打开仅从已上报的访问事件统计，缺少事件不代表没有阅读。文字版本可能是摘要补全。",
    }


_RESERVED = frozenset(
    [
        "about",
        "apps",
        "collections",
        "codespaces",
        "community",
        "contact",
        "customer-stories",
        "enterprise",
        "events",
        "explore",
        "features",
        "gist",
        "integrations",
        "issues",
        "login",
        "marketplace",
        "new",
        "notifications",
        "open-source",
        "organizations",
        "orgs",
        "pricing",
        "pulls",
        "repositories",
        "resources",
        "search",
        "security",
        "sessions",
        "settings",
        "site",
        "solutions",
        "sponsors",
        "team",
        "topics",
        "trending",
        "users",
    ]
)


def _project(url):
    parts = urlsplit(url).path.strip("/").split("/")
    if (
        len(parts) < 2
        or parts[0].lower() in _RESERVED
        or not re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9-]{0,38}", parts[0])
    ):
        return None
    name = re.sub(r"(?i)\.git$", "", parts[1])
    if not re.fullmatch(r"[a-zA-Z0-9._-]{1,104}", name) or name in (".", ".."):
        return None
    return (parts[0] + "/" + name).lower()


def projects(c, arg, origin):
    # Deduplicate by project and source before paging. Do not crawl links or expand shorteners.
    rows = c.execute(
        """SELECT l.url,r.platform,r.platform_id,r.capture_time,r.is_primary,r.id,
           substr(r.title,1,140) title, substr(r.plain_text,1,220) preview
        FROM links l JOIN src.records r ON r.id=l.record_id
        WHERE l.host IN ('github.com','www.github.com') AND (:p IS NULL OR r.platform=:p)
          AND (:comments OR r.is_primary=1)
          AND (:q IS NULL OR instr(lower(l.url),lower(:q)) OR instr(lower(r.title),lower(:q))
               OR instr(lower(r.plain_text),lower(:q)))
        ORDER BY r.capture_time DESC,r.id DESC,l.url LIMIT 20001""",
        {"p": arg.platform, "comments": int(arg.include_comments), "q": arg.query},
    )
    names = defaultdict(dict)
    bounded = False
    for i, r in enumerate(rows):
        if i == 20000:
            bounded = True
            break
        name = _project(r["url"])
        if name is None:
            continue
        group = names[name]
        if r["id"] not in group:
            group[r["id"]] = r
    items = []
    start = arg.page * arg.size
    for repo in list(names)[start : start + arg.size]:
        docs = names[repo]
        refs = [
            dict(
                **ref(r["platform"], r["platform_id"], origin=origin),
                title=clean(r["title"], 120),
                excerpt=clean(r["preview"], 200),
                primary=bool(r["is_primary"]),
                collected_at=stamp(r["capture_time"]),
                link=source(r["url"]),
            )
            for r in list(docs.values())[:2]
        ]
        items.append(
            {
                "repository": repo,
                "url": "https://github.com/" + repo,
                "sources": refs,
                "source_count": len(docs),
            }
        )
    return dict(
        **page(items, len(names), arg),
        limited=bounded,
        note="候选仓库按归档链接路径归并。来源节选仅供核对，未联网确认项目状态。",
    )


def status(c):
    row = c.execute(
        "SELECT count(*),min(ts),max(ts) FROM captures WHERE ts>0"
    ).fetchone()
    return {
        "first_capture": stamp(row[1]),
        "last_capture": stamp(row[2]),
        "dated_captures": row[0],
        "text_versions": c.execute("SELECT count(*) FROM versions").fetchone()[0],
        "records_in_topics": c.execute("SELECT count(*) FROM topic_members").fetchone()[
            0
        ],
        "timezone": "UTC+08:00",
        "note": "仅可读取已经同步的个人归档。收录次数与实际访问分开统计。",
    }
