"""Read a bounded slice of a topic by stable platform identity, not a device's row id."""

from __future__ import annotations

from collections import defaultdict
from typing import Annotated, Literal

from fastapi import APIRouter, Depends, HTTPException, Query

from app.api.deps import (
    AppContainer,
    build_media_url_map,
    get_container,
    require_archive,
    serialize_record,
)

router = APIRouter()
View = Literal["members", "replies", "references", "backlinks", "all"]
Sort = Literal["default", "publish_desc", "capture_desc", "votes"]

# A topic member is a peer of other members, not a comment on one of them.
MEMBER_TYPES = {
    "zhihu": "answer",
    "tieba": "floor",
    "stage1st": "comment",
    "nga": "comment",
}

MISSING = {
    "record": None,
    "title": "",
    "authorName": "",
    "authorId": "",
    "excerpt": "",
    "publishTime": 0,
    "captureTime": 0,
    "replyCount": 0,
    "voteCount": 0,
    "floor": None,
    "referenceIds": [],
    "backlinkCount": 0,
    "parentId": "",
    "partial": True,
    "state": "missing",
}


def _stub(platform, key, summary=None):
    item = {**MISSING, "platform": platform, "platformId": key}
    if summary is not None:
        item.update(
            state="summary",
            parentId=summary["question"],
            excerpt=summary["excerpt"],
            authorName=summary["author"],
            authorId=summary["author_id"],
            publishTime=summary["published"],
            voteCount=summary["votes"],
        )
    return item


def _metadata(c, platform, key):
    return c.execute(
        """SELECT d.id,d.storage,d.parent,d.par,d.root,d.depth,m.kind,m.topic,m.branch,m.partial
                        FROM docs d JOIN topic_members m ON m.id=d.id
                        WHERE d.platform=? AND d.storage=?""",
        (platform, key),
    ).fetchone()


def _load_nodes(c, ids, brief):
    if not ids:
        return {}
    marks = ",".join("?" for _ in ids)
    # Count real descendants only, never cited floors or answers listed on a question.
    replies = dict(
        c.execute(
            f"""WITH RECURSIVE paths(anchor,id) AS (
        SELECT par,id FROM docs WHERE par IN ({marks})
        UNION ALL
        SELECT p.anchor,d.id FROM paths p JOIN docs d ON d.par=p.id
        )
        SELECT anchor,count(*) FROM paths GROUP BY anchor""",
            ids,
        )
    )
    outgoing = defaultdict(list)
    for row in c.execute(
        f"""
        SELECT e.id,e.target FROM record_edges e JOIN topic_members source ON source.id=e.id
        LEFT JOIN docs target ON target.platform=e.platform AND target.storage=e.target
        LEFT JOIN topic_members dest ON dest.id=target.id
        WHERE e.edge='quote' AND e.id IN ({marks}) AND (target.id IS NULL OR source.topic=dest.topic)
        ORDER BY e.pos""",
        ids,
    ):
        outgoing[row["id"]].append(row["target"])
    fields = (
        """r.id, r.platform, r.record_type, r.platform_id, r.title, r.author_id, r.author_name,
                r.parent_id, r.publish_time, r.capture_time,r.content_format,r.image_count,r.is_primary,
                r.is_starred,r.client_record_id, '' AS content,substr(r.plain_text,1,220) AS plain_text,
                '{}' AS extra_metadata, '' AS author_avatar, '' AS source_url"""
        if brief
        else "r.*"
    )
    result = {}
    for row in c.execute(
        f"""
        SELECT {fields},m.topic,m.branch,m.floor,m.votes,m.partial,d.depth,
          (SELECT count(*) FROM record_edges e JOIN topic_members source ON source.id=e.id
           WHERE e.platform=r.platform AND e.lookup=d.canonical AND e.edge='quote'
             AND source.topic=m.topic) AS backlinks
        FROM src.records r JOIN docs d ON d.id=r.id JOIN topic_members m ON m.id=d.id
        WHERE r.id IN ({marks})""",
        ids,
    ):
        rec = serialize_record(dict(row))
        rid = row["id"]
        parent = row["parent_id"]
        if row["platform"] == "stage1st" and row["record_type"] == "comment":
            parent = row["topic"]
        if row["platform"] == "zhihu" and row["record_type"] == "answer" and row["topic"] != row["platform_id"]:
            parent = row["topic"]
        result[rid] = {
            "platform": row["platform"],
            "platformId": row["platform_id"],
            "record": rec,
            "title": row["title"],
            "authorName": row["author_name"],
            "authorId": row["author_id"],
            "publishTime": row["publish_time"],
            "captureTime": row["capture_time"],
            "excerpt": rec["plainText"][:220],
            "replyCount": replies.get(rid, 0),
            "voteCount": row["votes"],
            "floor": row["floor"],
            "parentId": parent,
            "referenceIds": outgoing[rid],
            "backlinkCount": row["backlinks"],
            "state": "stored",
            "partial": bool(row["partial"]),
            "depth": row["depth"],
            "branchId": row["branch"],
            "topicId": row["topic"],
        }
    return result


def _scope(platform, topic):
    if platform == "zhihu" and not topic.startswith("zhihu_question_"):
        return ""
    return MEMBER_TYPES.get(platform, "")


def _directory(c, platform, topic, member_kind):
    n = c.execute(
        """SELECT count(*) FROM topic_members m JOIN docs d ON d.id=m.id
                      WHERE m.platform=? AND m.topic=? AND d.storage!=? AND (?='' OR m.kind=?)""",
        (platform, topic, topic, member_kind, member_kind),
    ).fetchone()[0]
    summaries = 0
    if member_kind == "answer":
        summaries = c.execute(
            """SELECT count(*) FROM answer_refs s
            WHERE s.question=? AND NOT EXISTS (
              SELECT 1 FROM docs d WHERE d.platform='zhihu' AND d.storage=s.answer)""",
            (topic,),
        ).fetchone()[0]
    return n, summaries


def _listing(c, platform, key, topic, member_kind, rid, view, sort, query, author_id, floor, page, size, locate):
    # The first CTE supplies the archive ID or a reference-only stable identity.
    # Page in SQL before looking up the potentially large record bodies.
    args = {
        "p": platform,
        "topic": topic,
        "target": key,
        "kind": member_kind,
        "rid": rid,
        "query": query.strip(),
        "author": author_id,
        "floor": floor,
        "locate": locate,
    }
    if view == "replies":
        scope = """tree(id) AS (
                 SELECT id FROM docs WHERE par=:rid
                 UNION ALL SELECT d.id FROM tree t JOIN docs d ON d.par=t.id
            ), picked AS (SELECT t.id,d.storage AS key,0 AS pos FROM tree t JOIN docs d ON d.id=t.id)"""
    elif view == "references":
        scope = """picked AS (
            SELECT d.id,e.target AS key,e.pos FROM record_edges e
            LEFT JOIN docs d ON d.platform=:p AND d.storage=e.target
            LEFT JOIN topic_members m ON m.id=d.id
            WHERE e.id=:rid AND e.edge='quote' AND (d.id IS NULL OR m.topic=:topic)
        )"""
    elif view == "backlinks":
        scope = """picked AS (
            SELECT d.id,d.storage AS key,0 AS pos FROM record_edges e
            JOIN docs d ON d.id=e.id JOIN topic_members m ON m.id=d.id
            WHERE e.platform=:p AND e.lookup=:target AND e.edge='quote' AND m.topic=:topic
        )"""
    else:
        scope = """picked AS (
            SELECT m.id,d.storage AS key,0 AS pos FROM topic_members m JOIN docs d ON d.id=m.id
            WHERE m.platform=:p AND m.topic=:topic"""
        if view == "members":
            scope += " AND d.storage!=:topic"
            if member_kind:
                scope += " AND m.kind=:kind"
            if member_kind == "answer":
                scope += """ UNION ALL SELECT NULL,s.answer,0 FROM answer_refs s
                             WHERE s.question=:topic AND NOT EXISTS (
                              SELECT 1 FROM docs d WHERE d.platform='zhihu' AND d.storage=s.answer)"""
        scope += ")"
    where = []
    if args["query"]:
        where.append("""(instr(lower(coalesce(r.title,'')),lower(:query)) OR
                          instr(lower(coalesce(r.plain_text,s.excerpt,'')),lower(:query)) OR
                          instr(lower(coalesce(r.author_name,s.author,'')),lower(:query)))""")
    if author_id:
        where.append("coalesce(r.author_id,s.author_id)=:author")
    if floor is not None:
        where.append("m.floor=:floor")
    selection = """ SELECT a.id,a.key,a.pos,m.floor,coalesce(m.votes,s.votes,0) votes,
                           coalesce(nullif(r.publish_time,0),r.capture_time,s.published,0) published,
                           coalesce(r.capture_time,0) captured,
                           s.question,s.author,s.author_id,s.excerpt
                    FROM picked a
                    LEFT JOIN src.records r ON r.id=a.id
                    LEFT JOIN topic_members m ON m.id=a.id
                    LEFT JOIN answer_refs s ON a.id IS NULL AND :p='zhihu' AND s.question=:topic AND s.answer=a.key"""
    where.append("(a.id IS NULL OR r.id IS NOT NULL)")
    sql = "WITH RECURSIVE " + scope + ", selected AS (" + selection + " WHERE " + " AND ".join(where) + ") "
    order = {
        "default": "pos, floor IS NULL, floor, published"
        if member_kind != "answer" or view != "members"
        else "votes DESC, published DESC",
        "publish_desc": "published DESC",
        "capture_desc": "captured DESC",
        "votes": "votes DESC, published DESC",
    }[sort]
    if view == "members":
        order = "id IS NULL," + order
    order += ", id, key"
    total = c.execute(sql + "SELECT count(*) FROM selected", args).fetchone()[0]
    target_index = None
    previous = following = None
    if locate:
        found = c.execute(
            sql
            + f"""SELECT * FROM (SELECT key,row_number() OVER w - 1 idx,
                      lag(CASE WHEN id IS NOT NULL THEN key END) OVER w AS previous,
                      lead(CASE WHEN id IS NOT NULL THEN key END) OVER w AS following
                      FROM selected WINDOW w AS (ORDER BY {order}))
                      WHERE key=:locate""",
            args,
        ).fetchone()
        if found:
            previous, following = found["previous"], found["following"]
            target_index = found["idx"]
            page = target_index // size
    args.update(size=size, offset=page * size)
    rows = c.execute(sql + f"SELECT * FROM selected ORDER BY {order} LIMIT :size OFFSET :offset", args).fetchall()
    return rows, total, page, target_index, previous, following


@router.get("/topic", dependencies=[Depends(require_archive)])
def topic_detail(
    container: Annotated[AppContainer, Depends(get_container)],
    platform: str = Query(min_length=1, max_length=100),
    platform_id: str = Query(alias="platformId", min_length=1, max_length=512),
    view: View = "members",
    page: int = Query(0, ge=0, le=1000000),
    size: int = Query(40, ge=1, le=100),
    brief: bool = False,
    render_target: bool = Query(False, alias="renderTarget"),
    query: str = Query("", max_length=256),
    author_id: str = Query("", alias="authorId", max_length=256),
    sort: Sort = "default",
    floor: int | None = Query(None, ge=0, le=2**31 - 1),
    locate: str = Query("", max_length=512),
):
    with container.library.reader() as c:
        c.execute("BEGIN")
        ready = c.execute("SELECT v FROM meta WHERE k='graph'").fetchone()
        if not ready or not ready[0]:
            raise HTTPException(503, "正在更新讨论目录，请稍后重试")
        target = _metadata(c, platform, platform_id)
        summary = None
        if not target and platform == "zhihu":
            summary = c.execute(
                """SELECT * FROM answer_refs WHERE answer=? ORDER BY owner LIMIT 2""", (platform_id,)
            ).fetchall()
            summary = summary[0] if len(summary) == 1 else None
        topic = target["topic"] if target else summary["question"] if summary else platform_id
        kind = _scope(platform, topic)
        count, remaining = _directory(c, platform, topic, kind)
        if not target and not summary and not count and not remaining:
            raise HTTPException(404, "归档中没有这个主题")
        subject = _metadata(c, platform, topic)
        branch_id = target["branch"] if target else platform_id
        branch = _metadata(c, platform, branch_id) if branch_id != platform_id else target
        rid = target["id"] if target else None
        rows, total, page, position, previous, following = _listing(
            c, platform, platform_id, topic, kind, rid, view, sort, query, author_id, floor, page, size, locate
        )
        ancestors = []
        parent = target["par"] if target else None
        while parent and parent != target["root"] and len(ancestors) < 64:
            ancestors.append(parent)
            up = c.execute("SELECT par FROM docs WHERE id=?", (parent,)).fetchone()
            parent = up[0] if up else None
        ancestors.reverse()
        ids = {row["id"] for row in rows if row["id"] is not None}
        ids.update(ancestors)
        ids.update(node["id"] for node in (subject, target, branch) if node)
        nodes = _load_nodes(c, list(ids), brief)
        subject_record = nodes.get(subject["id"], {}).get("record") if subject else None
        if subject_record and not subject_record["isPrimary"]:
            subject_record = None
        description = ""
        if subject_record and kind == "answer":
            description = c.execute(
                "SELECT substr(plain_text,1,4096) FROM src.records WHERE id=?", (subject["id"],)
            ).fetchone()[0]
        title = subject_record["title"] if subject_record else ""
        if not title and kind == "answer":
            row = c.execute(
                """SELECT r.title FROM topic_members m JOIN src.records r ON r.id=m.id
                WHERE m.platform=:p AND m.topic=:topic AND m.kind='answer' AND trim(r.title)!=''
                ORDER BY r.capture_time DESC,r.id LIMIT 1""",
                {"p": platform, "topic": topic},
            ).fetchone()
            if row:
                title = row[0]
        focus = nodes.get(rid) if target else _stub(platform, platform_id, summary) if summary else None
        if render_target and rid and focus:
            full = c.execute("SELECT * FROM src.records WHERE id=?", (rid,)).fetchone()
            if full:
                media = build_media_url_map(c, [rid]).get(rid, [])
                focus = {**focus, "record": serialize_record(dict(full), media_items=media, include_rendered_html=True)}
        return {
            "topic": {
                "platform": platform,
                "platformId": topic,
                "record": subject_record,
                "title": title,
                "hasDescription": bool(description.strip()),
                "description": description,
                "memberCount": count,
                "summaryCount": remaining,
            },
            "target": focus,
            "branch": nodes.get(branch["id"])
            if branch
            else _stub(platform, branch_id, summary)
            if target or summary
            else None,
            "ancestors": [nodes[i] for i in ancestors if i in nodes],
            "items": [
                nodes[r["id"]] if r["id"] in nodes else _stub(platform, r["key"], r if r["question"] else None)
                for r in rows
            ],
            "partial": not subject_record or bool(summary) or bool(target and target["partial"]),
            "total": total,
            "page": page,
            "size": size,
            "targetIndex": position,
            "previousId": previous,
            "nextId": following,
        }
