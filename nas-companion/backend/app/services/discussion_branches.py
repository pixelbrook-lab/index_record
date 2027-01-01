"""Branch follows and read-only digests of already archived evidence.

Use a single library.reader() transaction. The reachability set is bounded by the
topic and deduplicated by record id, even with cyclic quotes or multiple paths.
Only human visits dismiss unread items. Reading this projection has no side effects.
"""

from __future__ import annotations

from typing import Literal

from app.services.reading_activity import _hidden, _status_fields, _visibility
from app.services.relations import _canonical_identity_id as canonical

Scope = Literal["branch", "topic"]
Mode = Literal["all", "updates", "new", "late"]
Filter = Literal["all", "author", "images", "links", "substantial", "long", "versions"]
PLATFORMS = ("stage1st", "nga", "tieba", "zhihu", "bilibili", "twitter")

# An older terminal can supply a quote as a parent. The index resolves these into
# separate, typed relations before this traversal. Do not infer replies from floor
# numbers, names in text, or a shared question id. Drive each step from the
# frontier. Otherwise SQLite can re-scan a whole topic or platform per edge.
_BRANCH = """
walk(id) AS (
    SELECT :root
    UNION
    SELECT d.id FROM walk w CROSS JOIN docs d ON d.par=w.id
    CROSS JOIN topic_members m ON m.id=d.id
    WHERE m.platform=:p AND m.topic=:topic
    UNION
    SELECT e.id FROM walk w CROSS JOIN docs d ON d.id=w.id
    CROSS JOIN record_edges e ON e.platform=:p AND e.lookup=d.canonical AND e.edge='quote'
    CROSS JOIN topic_members m ON m.id=e.id
    WHERE m.platform=:p AND m.topic=:topic
)"""
_TOPIC = "walk(id) AS (SELECT id FROM topic_members WHERE platform=:p AND topic=:topic)"
_MODES = {
    "all": "1",
    "updates": "unread",
    "new": "unread AND NOT late",
    "late": "unread AND late",
}
_FILTERS = {
    "all": "1",
    "author": "owner",
    "images": "images",
    "links": "links",
    "long": "lengthy",
    "versions": "variants",
    "substantial": "(owner OR images OR links OR lengthy)",
}
# A distinct archived title/body following an earlier version can be a completed
# excerpt, not necessarily a source edit. Repeated identical captures do not count.
_VARIANTS = """EXISTS (
    SELECT 1 FROM versions v WHERE v.platform=:p AND v.canonical=d.canonical
      AND v.first_time>=:version_start AND v.id>(
         SELECT min(z.id) FROM versions z WHERE z.platform=:p AND z.canonical=d.canonical)
)"""


def _anchor(c, platform, platform_id):
    if platform not in PLATFORMS:
        return None
    return c.execute(
        f"""SELECT d.id,d.canonical,m.topic,m.branch,m.floor,m.kind,m.partial,
            substr(r.title,1,180) title,substr(r.author_name,1,100) author,
            substr(r.plain_text,1,160) snippet,{_status_fields("r")}
            FROM docs d JOIN topic_members m ON m.id=d.id
            JOIN src.records r ON r.id=d.id AND r.platform=d.platform AND r.platform_id=d.storage
            LEFT JOIN social_nodes sn ON sn.id=d.id
            WHERE d.platform=? AND d.canonical=? AND coalesce(sn.chosen,d.id)=d.id
            ORDER BY d.main DESC,d.id LIMIT 1""",
        (platform, canonical(platform, platform_id)),
    ).fetchone()


def _text(row, platform, include_hidden):
    status = _visibility(row, platform, "r")
    hide = _hidden(status) and not include_hidden
    return {
        "title": "" if hide else row["title"],
        "author": "" if hide else row["author"],
        "excerpt": "原站已不可见，归档保留" if hide else row["snippet"],
        "visibility": status,
    }


def _owner(c, platform, anchor, scope):
    key = anchor["topic"]
    if (
        scope == "branch"
        and platform == "zhihu"
        and anchor["branch"].startswith("zhihu_answer_")
    ):
        key = anchor["branch"]
    row = c.execute(
        """SELECT r.author_id FROM docs d JOIN src.records r ON r.id=d.id
            WHERE d.platform=? AND d.canonical=? ORDER BY d.main DESC,d.id LIMIT 1""",
        (platform, canonical(platform, key)),
    ).fetchone()
    if not row or row[0].strip().lower() in ("", "0", "-1", "null", "anonymous"):
        return None
    return row[0]


def _focus(c, platform, target, scope):
    if scope == "branch":
        return c.execute(
            "SELECT followed_at,baseline FROM src.branch_focus WHERE platform=? AND platform_id=?",
            (platform, target["canonical"]),
        ).fetchone()
    return c.execute(
        "SELECT followed_at,baseline FROM src.topic_focus WHERE platform=? AND topic_id=? AND state='followed'",
        (platform, canonical(platform, target["topic"])),
    ).fetchone()


def _graph(scope):
    return _BRANCH if scope == "branch" else _TOPIC


# Advance by archive arrivals, not the latest capture timestamp. For X, a second
# representation of the same post is not a fresh reply. Offline topic follows
# use the original server arrival timestamp, consistent with reading_activity.
_ROWS = """
SELECT d.id,d.canonical,d.par,r.capture_time,
        (:following AND
         CASE WHEN :baseline IS NULL THEN r.created_at>:start ELSE d.id>:baseline END
         AND NOT EXISTS(SELECT 1 FROM src.reading_visits seen
                        WHERE seen.platform=:p AND seen.platform_id=d.canonical)
         AND NOT EXISTS(SELECT 1 FROM docs prev
                        WHERE prev.platform=:p AND prev.canonical=d.canonical AND prev.id<=:baseline)
        ) AS unread,
        coalesce(nullif(r.publish_time,0),r.capture_time)<:start AS late
FROM walk w JOIN docs d ON d.id=w.id
JOIN src.records r ON r.id=d.id AND r.platform=d.platform AND r.platform_id=d.storage
LEFT JOIN social_nodes sn ON sn.id=d.id
WHERE (:topicView OR d.id!=:root) AND coalesce(sn.chosen,d.id)=d.id AND r.capture_time>=:since
"""


def _args(platform, anchor, scope, focus, since=0):
    start = focus["followed_at"] if focus else 0
    return {
        "p": platform,
        "topic": anchor["topic"],
        "root": anchor["id"],
        "following": bool(focus),
        "baseline": focus["baseline"] if focus else None,
        "start": start,
        "since": since,
        "topicView": scope == "topic",
        "version_start": max(start, since),
    }


def branch_page(
    c,
    *,
    platform: str,
    platform_id: str,
    scope: Scope = "branch",
    mode: Mode = "all",
    since: int = 0,
    filter_by: Filter = "all",
    page: int = 0,
    size: int = 40,
    include_hidden: bool = False,
) -> dict:
    """Summary covers the time window. Other switches narrow the page, never the archive."""
    if (
        scope not in ("branch", "topic")
        or mode not in _MODES
        or filter_by not in _FILTERS
    ):
        raise ValueError("无效的讨论筛选")
    if not (0 <= page <= 100_000 and 1 <= size <= 80 and 0 <= since <= 253402300799999):
        raise ValueError("无效的讨论范围")
    anchor = _anchor(c, platform, platform_id)
    if not anchor:
        raise LookupError("这条内容尚未收录到讨论目录")
    follow = _focus(c, platform, anchor, scope)
    args = _args(platform, anchor, scope, follow, since)
    args.update(
        owner_id=_owner(c, platform, anchor, scope), size=size, offset=size * page
    )

    # Keep text, metadata and links out of the materialized set. Paginate first.
    query = f"""
    WITH RECURSIVE {_graph(scope)}, candidates AS ({_ROWS}),
    facts AS MATERIALIZED (
        SELECT d.*,coalesce(r.author_id=:owner_id,0) AS owner,
               r.image_count>0 AS images,
               EXISTS(SELECT 1 FROM links l WHERE l.record_id=d.id) AS links,
               length(trim(substr(r.plain_text,1,2048)))>=80 AS lengthy,
               {_VARIANTS} AS variants
        FROM candidates d JOIN src.records r ON r.id=d.id
    ), visible AS (
        SELECT * FROM facts WHERE ({_MODES[mode]}) AND ({_FILTERS[filter_by]})
    ), counts AS (
        SELECT count(*) n,sum(unread AND NOT late) fresh,sum(unread AND late) backfilled,
               sum(owner) owners,sum(images) illustrated,sum(links) linked,sum(lengthy) long_text,
               sum(variants) multiple, (SELECT count(*) FROM visible) total
        FROM facts
    ), picked AS (
        SELECT * FROM visible ORDER BY capture_time DESC,id DESC LIMIT :size OFFSET :offset
    )
    SELECT counts.*, a.*, m.floor,m.partial, r.publish_time,r.parent_id,
           substr(r.author_name,1,100) author, substr(r.title,1,180) title,
           substr(r.plain_text,1,160) snippet, {_status_fields("r")},
           (SELECT p.canonical FROM docs p WHERE p.id=a.par AND p.id IN walk) parent,
           (SELECT q.canonical FROM record_edges e JOIN docs q ON q.platform=:p AND q.canonical=e.lookup
            WHERE e.id=a.id AND e.edge='quote' AND q.id IN walk ORDER BY e.pos LIMIT 1) cited
    FROM counts LEFT JOIN picked a ON 1
    LEFT JOIN src.records r ON r.id=a.id LEFT JOIN topic_members m ON m.id=a.id
    ORDER BY a.capture_time DESC,a.id DESC"""
    rows = c.execute(query, args).fetchall()
    stats = rows[0]
    summary = {
        "count": stats["n"],
        "new": stats["fresh"] or 0,
        "late": stats["backfilled"] or 0,
        "author": stats["owners"] or 0,
        "images": stats["illustrated"] or 0,
        "links": stats["linked"] or 0,
        "long": stats["long_text"] or 0,
        "versions": stats["multiple"] or 0,
        "anchorVersions": bool(
            c.execute(
                f"SELECT {_VARIANTS} FROM docs d WHERE d.id=:root", args
            ).fetchone()[0]
        ),
    }
    items = []
    for row in rows:
        if row["id"] is None:
            continue
        parent = row["parent"] or ""
        # A fallback anchor or resolved quote is weaker evidence than a direct reply.
        if row["cited"]:
            relation, parent = "quote", row["cited"]
        elif (
            parent
            and canonical(platform, row["parent_id"]) == parent
            and parent != anchor["topic"]
        ):
            relation = "reply"
        else:
            relation = "member"
        items.append(
            dict(
                id=row["id"],
                platform=platform,
                platformId=row["canonical"],
                floor=row["floor"],
                captureTime=row["capture_time"],
                publishTime=row["publish_time"],
                kind=("late" if row["late"] else "new") if row["unread"] else "stored",
                relation=relation,
                parentId=parent,
                partial=bool(row["partial"]),
                images=bool(row["images"]),
                links=bool(row["links"]),
                owner=bool(row["owner"]),
                versions=bool(row["variants"]),
                **_text(row, platform, include_hidden),
            )
        )
    return {
        "platform": platform,
        "platformId": anchor["canonical"],
        "topicId": anchor["topic"],
        "followed": bool(follow),
        "followedAt": args["start"],
        "scope": scope,
        "since": since,
        "ownerKnown": args["owner_id"] is not None,
        "summary": summary,
        "total": stats["total"],
        "anchor": dict(
            id=anchor["id"],
            floor=anchor["floor"],
            **_text(anchor, platform, include_hidden),
        ),
        "items": items,
        "page": page,
        "size": size,
    }


def branch_list(
    c, *, page: int = 0, size: int = 40, include_hidden: bool = False
) -> dict:
    if not (0 <= page <= 100_000 and 1 <= size <= 80):
        raise ValueError("无效的讨论范围")
    total = c.execute("SELECT count(*) FROM src.branch_focus").fetchone()[0]
    follows = c.execute(
        """SELECT * FROM src.branch_focus ORDER BY followed_at DESC,platform,platform_id
            LIMIT ? OFFSET ?""",
        (size, page * size),
    ).fetchall()
    items = []
    for focus in follows:
        p, key = focus["platform"], focus["platform_id"]
        row = _anchor(c, p, key)
        item = {
            "platform": p,
            "platformId": key,
            "followedAt": focus["followed_at"],
            "stored": row is not None,
        }
        if row:
            counts = c.execute(
                f"""WITH RECURSIVE {_BRANCH}, candidates AS ({_ROWS})
                    SELECT sum(NOT late),sum(late) FROM candidates WHERE unread""",
                _args(p, row, "branch", focus),
            ).fetchone()
            item.update(
                id=row["id"],
                floor=row["floor"],
                topicId=row["topic"],
                newCount=counts[0] or 0,
                lateCount=counts[1] or 0,
                **_text(row, p, include_hidden),
            )
        items.append(item)
    return {"items": items, "page": page, "size": size, "total": total}
