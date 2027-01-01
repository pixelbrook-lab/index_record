"""User-initiated visits and follows, independent of capture and reading position.

Reads use a LibraryIndex query-only connection with archive.sqlite attached as src.
Only explicit visit writes mark items read. Listing or searching cannot do so.
"""

from __future__ import annotations

import sqlite3
import time
from typing import Literal

from app.services.archive_history import visibility
from app.services.relations import _canonical_identity_id

DAY = 86_400_000
WINDOW = 30 * DAY
SESSION_GAP = 30 * 60_000
ZONE = 8 * 60 * 60_000
Scope = Literal["followed", "repeated", "muted"]


def _status_fields(alias: str) -> str:
    # Keep large body/metadata payloads out of the list projection. Legacy S1
    # records can also carry a short, unmarked source notice.
    return f"""CASE WHEN json_valid({alias}.extra_metadata)
                 THEN json_extract({alias}.extra_metadata,'$.archive_visibility') END AS {alias}_status,
               CASE WHEN {alias}.platform='stage1st' AND json_valid({alias}.extra_metadata)
                 THEN json_type({alias}.extra_metadata,'$.banned') END AS {alias}_banned,
               CASE WHEN {alias}.platform='stage1st'
                 THEN substr({alias}.content,1,256) END AS {alias}_notice"""


def _visibility(row, platform: str, alias: str) -> str:
    return visibility(
        platform,
        row[f"{alias}_notice"] or "",
        {"archive_visibility": row[f"{alias}_status"], "banned": row[f"{alias}_banned"] == "true"},
    )


def _hidden(status: str | None) -> bool:
    return status in ("deleted", "unavailable")


def install_activity(c: sqlite3.Connection) -> None:
    # No record FK. Offline reading and the original post may arrive in either order.
    c.executescript("""
        CREATE TABLE IF NOT EXISTS reading_visits (
            event_id TEXT PRIMARY KEY,
            platform TEXT NOT NULL, topic_id TEXT NOT NULL, platform_id TEXT NOT NULL,
            opened_at INTEGER NOT NULL,
            source TEXT NOT NULL CHECK(source IN ('android','web','host'))
        ) WITHOUT ROWID;
        CREATE INDEX IF NOT EXISTS idx_visit_time ON reading_visits(opened_at);
        CREATE INDEX IF NOT EXISTS idx_visit_topic ON reading_visits(platform,topic_id,opened_at);
        CREATE INDEX IF NOT EXISTS idx_visit_target ON reading_visits(platform,platform_id);
        CREATE TABLE IF NOT EXISTS topic_focus (
            platform TEXT NOT NULL, topic_id TEXT NOT NULL, platform_id TEXT NOT NULL,
            state TEXT NOT NULL CHECK(state IN ('followed','muted','default')),
            changed_at INTEGER NOT NULL, followed_at INTEGER NOT NULL, baseline INTEGER,
            PRIMARY KEY(platform,topic_id)
        ) WITHOUT ROWID;
        CREATE INDEX IF NOT EXISTS idx_focus_state ON topic_focus(state,changed_at DESC);
        -- A branch is anchored to one captured item. Topic memberships may be
        -- repaired later, so the derived topic id never participates in this key.
        CREATE TABLE IF NOT EXISTS branch_focus (
            platform TEXT NOT NULL, platform_id TEXT NOT NULL,
            followed_at INTEGER NOT NULL, baseline INTEGER NOT NULL,
            PRIMARY KEY(platform,platform_id)
        ) WITHOUT ROWID;
        CREATE INDEX IF NOT EXISTS idx_branch_focus_time ON branch_focus(followed_at DESC);
        CREATE TRIGGER IF NOT EXISTS clear_branches_on_wipe
        AFTER UPDATE OF uid ON archive_identity
        WHEN old.uid!=new.uid AND new.records_count=0 AND new.snapshots_count=0
        BEGIN
            DELETE FROM branch_focus;
        END;
        CREATE TRIGGER IF NOT EXISTS clear_activity_on_wipe
        AFTER UPDATE OF uid ON archive_identity
        WHEN old.uid!=new.uid AND new.records_count=0 AND new.snapshots_count=0
        BEGIN
            DELETE FROM reading_visits;
            DELETE FROM topic_focus;
        END;
    """)


def edit_focus(
    c, platform: str, topic: str, target: str, state: str, changed_at: int, *, offline: bool
) -> None:
    # Include committed records not yet visible in the directory. Capture time
    # may advance on re-visits, but the previously allocated record id does not.
    # For edits explicitly queued offline, NULL means the first NAS arrival
    # timestamp is authoritative. A batch may already have been committed
    # by the time the offline follow reaches the NAS.
    # Retain default-state tombstones to reject delayed offline updates.
    c.execute(
        """INSERT INTO topic_focus(platform,topic_id,platform_id,state,changed_at,followed_at,baseline)
           VALUES(?,?,?,?,?,?,CASE WHEN ? THEN NULL ELSE coalesce((SELECT max(id) FROM records),0) END)
           ON CONFLICT(platform,topic_id) DO UPDATE SET
               platform_id=excluded.platform_id, state=excluded.state, changed_at=excluded.changed_at,
               followed_at=CASE WHEN excluded.state=topic_focus.state THEN topic_focus.followed_at
                                ELSE excluded.followed_at END,
               baseline=CASE WHEN excluded.state=topic_focus.state THEN topic_focus.baseline
                             ELSE excluded.baseline END
           WHERE excluded.changed_at>topic_focus.changed_at""",
        (platform, topic, target, state, changed_at, changed_at if state == "followed" else 0, offline),
    )


def membership(c, platform: str, platform_id: str) -> tuple[str, bool] | None:
    key = _canonical_identity_id(platform, platform_id)
    row = c.execute(
        """SELECT m.topic, m.partial FROM docs d JOIN topic_members m ON m.id=d.id
           WHERE d.platform=? AND d.canonical=? AND m.topic!=''
           ORDER BY d.main DESC,d.id LIMIT 1""",
        (platform, key),
    ).fetchone()
    if row:
        return _canonical_identity_id(platform, row[0]), bool(row[1])
    return None


def _sessions(scope: Scope | None) -> str:
    # Sort by original visit, not upload order. Late events may bridge two sessions.
    # Crossing midnight within one continuous visit does not add a second active day.
    # Limit each detail to one topic, each manual shelf to its own topics,
    # and discovery to visits within the trailing window, even after years of use.
    if scope is None:
        source = "src.reading_visits v"
        where = "AND v.platform=:p AND v.topic_id=:t"
    elif scope == "repeated":
        source = "src.reading_visits v INDEXED BY idx_visit_time"
        where = ""
    else:
        source = """src.topic_focus f CROSS JOIN src.reading_visits v
                    ON f.platform=v.platform AND f.topic_id=v.topic_id"""
        where = "AND f.state=:scope"
    return f"""intervals AS (
        SELECT v.platform,v.topic_id,v.opened_at,
               lag(v.opened_at) OVER (PARTITION BY v.platform,v.topic_id ORDER BY v.opened_at,v.event_id) AS prev
        FROM {source} WHERE v.opened_at BETWEEN :start AND :until {where}
    ), activity AS (
        SELECT platform,topic_id,max(opened_at) AS latest,
               sum(prev IS NULL OR opened_at-prev>={SESSION_GAP}) AS sessions,
               count(DISTINCT CASE WHEN prev IS NULL OR opened_at-prev>={SESSION_GAP}
                                   THEN (opened_at+{ZONE})/{DAY} END) AS days
        FROM intervals GROUP BY platform,topic_id
    )"""


def _arrivals(single: bool) -> str:
    where = "AND f.platform=:p AND f.topic_id=:t" if single else ""
    # A new X role for an old status is not a new reply. A visit to a high
    # floor must not mark the intervening floors read.
    return f"""arrivals AS (
        SELECT f.platform,f.topic_id,f.followed_at,f.baseline,d.canonical,min(m.id) AS arrival,
               coalesce(max(sn.chosen),min(m.id)) AS rid
        FROM src.topic_focus f
        JOIN topic_members m ON m.platform=f.platform AND m.topic=f.topic_id
        JOIN docs d ON d.id=m.id
        LEFT JOIN social_nodes sn ON sn.id=m.id
        WHERE f.state='followed' {where} AND (f.baseline IS NULL OR m.id>f.baseline)
          AND NOT EXISTS (SELECT 1 FROM docs prior
                          WHERE prior.platform=f.platform AND prior.canonical=d.canonical AND prior.id<=f.baseline)
          AND NOT EXISTS (SELECT 1 FROM src.reading_visits seen
                          WHERE seen.platform=f.platform AND seen.platform_id=d.canonical)
        GROUP BY f.platform,f.topic_id,d.canonical
    ), unread AS (
        SELECT a.*,coalesce(nullif(r.publish_time,0),r.capture_time) < a.followed_at AS late
        FROM arrivals a JOIN src.records r ON r.id=a.arrival
        WHERE a.baseline IS NOT NULL OR r.created_at>a.followed_at
    )"""


def _topics(
    c,
    *,
    scope: Scope | None,
    platform: str = "",
    topic_id: str = "",
    page: int = 0,
    size: int = 40,
    now: int | None = None,
    include_hidden: bool = False,
) -> dict:
    single = scope is None
    end = int(time.time() * 1000) if now is None else now
    args = {
        "p": platform,
        "t": _canonical_identity_id(platform, topic_id),
        "size": size,
        "offset": page * size,
        "start": end - WINDOW,
        "until": end,
        "scope": scope,
    }
    if single:
        source = "SELECT :p AS platform,:t AS topic_id"
        order = "w.topic_id"
    elif scope == "repeated":
        source = """SELECT a.platform,a.topic_id FROM activity a
                    LEFT JOIN src.topic_focus f USING(platform,topic_id)
                    WHERE a.sessions>=3 AND a.days>=2 AND coalesce(f.state,'default')='default'"""
        order = "a.days DESC,a.sessions DESC,a.latest DESC,w.platform,w.topic_id"
    else:
        source = "SELECT platform,topic_id FROM src.topic_focus WHERE state=:scope"
        order = "n.last_id DESC,f.changed_at DESC,w.platform,w.topic_id"
    counts = (
        f"""{_arrivals(single)}, counts AS (
        SELECT platform,topic_id,max(arrival) AS last_id,
               sum(late=0) AS fresh,sum(late) AS late FROM unread GROUP BY platform,topic_id
    )"""
        if scope in (None, "followed")
        else """counts AS (
        SELECT NULL platform,NULL topic_id,NULL last_id,NULL fresh,NULL late WHERE 0
    )"""
    )

    # Choose a readable representative only for each topic on this page. In
    # particular a Zhihu question or S1 OP may be missing while the replies exist.
    sql = f"""WITH {_sessions(scope)}, {counts}, wanted AS ({source}),
        page AS (
            SELECT w.*,f.platform_id,f.state,f.changed_at,a.latest,a.sessions,a.days,n.fresh,n.late,
                   row_number() OVER (ORDER BY {order}) AS ordinal
            FROM wanted w
            LEFT JOIN src.topic_focus f USING(platform,topic_id)
            LEFT JOIN activity a USING(platform,topic_id)
            LEFT JOIN counts n USING(platform,topic_id)
            ORDER BY ordinal LIMIT :size OFFSET :offset
        ), targets AS (
            SELECT p.*,coalesce(
                (SELECT v.platform_id FROM src.reading_visits v WHERE v.platform=p.platform
                     AND v.topic_id=p.topic_id AND v.opened_at=p.latest ORDER BY v.event_id DESC LIMIT 1),
                p.platform_id,p.topic_id
            ) AS target FROM page p
        )
        SELECT t.*,all_topics.total,subject.title AS subject,substr(subject.plain_text,1,110) AS subject_text,
               {_status_fields("subject")}, {_status_fields("body")},
               body.id,body.platform_id AS chosen,body.title,substr(body.plain_text,1,110) AS preview
        FROM (SELECT count(*) AS total FROM wanted) all_topics LEFT JOIN targets t ON 1
        LEFT JOIN src.records subject ON subject.id=(
           SELECT d.id FROM docs d WHERE d.platform=t.platform AND d.canonical=t.topic_id
           ORDER BY d.main DESC,d.id LIMIT 1)
        LEFT JOIN src.records body ON body.id=coalesce((
           SELECT d.id FROM docs d JOIN topic_members m ON d.id=m.id
           WHERE d.platform=t.platform AND d.canonical=t.target AND m.topic=t.topic_id
           ORDER BY d.main DESC,d.id LIMIT 1),subject.id,(
           SELECT m.id FROM topic_members m WHERE m.platform=t.platform AND m.topic=t.topic_id LIMIT 1))
        ORDER BY t.ordinal"""
    rows = c.execute(sql, args).fetchall()
    items = []
    for r in rows:
        if r["topic_id"] is None:
            continue
        mark = _visibility(r, r["platform"], "subject")
        if not _hidden(mark):
            mark = _visibility(r, r["platform"], "body") if r["id"] is not None else "unknown"
        text = (r["subject"] or r["title"] or r["subject_text"] or r["preview"] or "")[:110]
        items.append(
            {
                "platform": r["platform"],
                "topicId": r["topic_id"],
                "platformId": r["chosen"] or r["target"],
                "title": text if include_hidden or not _hidden(mark) else "原站已不可见，归档保留",
                "visibility": mark,
                "state": r["state"] or "default",
                "changedAt": r["changed_at"] or 0,
                "lastOpenedAt": r["latest"] or 0,
                "sessions": r["sessions"] or 0,
                "days": r["days"] or 0,
                "newCount": r["fresh"] or 0,
                "lateCount": r["late"] or 0,
                "stored": r["id"] is not None,
                "id": r["id"],
            }
        )
    return {"items": items, "total": rows[0]["total"], "page": page, "size": size}


def topic_focus(
    c, *, platform: str, topic_id: str, now: int | None = None, include_hidden: bool = False
) -> dict:
    return _topics(
        c, scope=None, platform=platform, topic_id=topic_id, now=now, size=1, include_hidden=include_hidden
    )["items"][0]


def focus_list(
    c,
    *,
    scope: Scope = "followed",
    page: int = 0,
    size: int = 40,
    now: int | None = None,
    include_hidden: bool = False,
) -> dict:
    if scope not in ("followed", "repeated", "muted") or not (0 <= page <= 100_000 and 1 <= size <= 80):
        raise ValueError("无效的关注列表范围")
    return _topics(c, scope=scope, page=page, size=size, now=now, include_hidden=include_hidden)


def topic_changes(
    c,
    *,
    platform: str,
    topic_id: str,
    page: int = 0,
    size: int = 40,
    now: int | None = None,
    include_hidden: bool = False,
) -> dict:
    if not (0 <= page <= 100_000 and 1 <= size <= 80):
        raise ValueError("无效的更新范围")
    key = _canonical_identity_id(platform, topic_id)
    rows = c.execute(
        f"""WITH {_arrivals(True)}, selected AS (
            SELECT * FROM unread ORDER BY arrival DESC LIMIT :size OFFSET :offset
        )
        SELECT n.total,r.id,r.platform_id,r.publish_time,r.capture_time,r.author_name,
               {_status_fields("r")},
               substr(r.title,1,180) AS title,substr(r.plain_text,1,160) AS snippet,m.floor,s.late
        FROM (SELECT count(*) AS total FROM unread) n LEFT JOIN selected s ON 1
        LEFT JOIN src.records r ON r.id=s.rid LEFT JOIN topic_members m ON m.id=s.rid
        ORDER BY s.arrival DESC""",
        {"p": platform, "t": key, "size": size, "offset": page * size},
    ).fetchall()
    items = []
    for r in rows:
        if r["id"] is None:
            continue
        status = _visibility(r, platform, "r")
        redacted = not include_hidden and _hidden(status)
        items.append(
            {
                "id": r["id"],
                "platform": platform,
                "topicId": key,
                "platformId": r["platform_id"],
                "title": "" if redacted else r["title"],
                "author": "" if redacted else r["author_name"],
                "excerpt": "原站已不可见，归档保留" if redacted else r["snippet"],
                "visibility": status,
                "floor": r["floor"],
                "captureTime": r["capture_time"],
                "publishTime": r["publish_time"],
                "kind": "late" if r["late"] else "new",
            }
        )
    return {"items": items, "total": rows[0]["total"], "page": page, "size": size}
