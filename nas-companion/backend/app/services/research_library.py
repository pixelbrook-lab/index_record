"""Project and resource dossiers, user-curated collections and calendar-year review.

Only the user's choices are stored in archive.sqlite. Read queries use the derived
library index and its read-only src attachment. They never fetch remote links.
"""

from __future__ import annotations

import re
from datetime import datetime, timedelta, timezone

from app.services.reader_content import clean
from app.services.reader_queries import _project
from app.services.reading_activity import _hidden, _status_fields, _visibility
from app.services.relations import _canonical_identity_id, _storage_ids_for_identity

ZONE = timezone(timedelta(hours=8))


def install_research(c):
    c.executescript("""
        CREATE TABLE IF NOT EXISTS project_states (
            repo TEXT PRIMARY KEY, state TEXT NOT NULL
        ) WITHOUT ROWID;
        CREATE TABLE IF NOT EXISTS research_collections (
            id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT UNIQUE NOT NULL COLLATE NOCASE,
            keyword TEXT NOT NULL, mcp_allowed INTEGER NOT NULL DEFAULT 0
        );
        CREATE TABLE IF NOT EXISTS research_pins (
            folder_id INTEGER NOT NULL REFERENCES research_collections(id) ON DELETE CASCADE,
            platform TEXT NOT NULL, canonical TEXT NOT NULL,
            PRIMARY KEY (folder_id, platform, canonical)
        ) WITHOUT ROWID;
        CREATE TRIGGER IF NOT EXISTS clear_research_on_wipe
        AFTER UPDATE OF uid ON archive_identity
        WHEN old.uid != new.uid AND new.records_count=0 AND new.snapshots_count=0
        BEGIN
            DELETE FROM project_states;
            DELETE FROM research_pins;
            DELETE FROM research_collections;
        END;
    """)
    if not any(
        row[1] == "mcp_allowed"
        for row in c.execute("PRAGMA table_info(research_collections)")
    ):
        c.execute(
            "ALTER TABLE research_collections ADD COLUMN mcp_allowed INTEGER NOT NULL DEFAULT 0"
        )


def repo_key(path):
    # Match the existing projects MCP tool exactly, including its reserved paths.
    return _project("https://github.com/" + path)


def _page(items, total, page, size):
    return {"items": items, "total": total, "page": page, "size": size}


# Project the text only AFTER selecting a page of record IDs. Some archived
# answers are several MiB and have dozens of links to the same project.
_FIELDS = f"""r.id,r.platform,r.platform_id,r.capture_time,
    substr(r.title,1,180) title,substr(r.author_name,1,96) author,{_status_fields("r")}"""


def _ref(row):
    hidden = _hidden(_visibility(row, row["platform"], "r"))
    return {
        "id": row["id"],
        "platform": row["platform"],
        "platformId": _canonical_identity_id(row["platform"], row["platform_id"]),
        "title": "原站已不可见" if hidden else clean(row["title"], 160),
        "author": "" if hidden else clean(row["author"], 80),
        "excerpt": ""
        if hidden
        else clean(" ".join((row["snippet"] or "").split()), 220),
        "captureTime": row["capture_time"],
    }


def _purpose(sources):
    """Present a source sentence, never a guess about what a repository does."""
    for item in sources:
        text = re.sub(r"https?://[^\s，。！？]+", "", item["excerpt"]).strip(
            " ·，,。:：-()[]"
        )
        if text and not re.fullmatch(
            r"(?:参考|项目|资料|下载|仓库|代码|原文|链接|地址|来源|网址|传送门|源码|github|repo|link|source|见这里|在这里|在此|见下|点击这里|附上)+",
            text,
            re.IGNORECASE,
        ):
            return text[:160]
    return next((r["title"] for r in sources if r["title"]), "")


# The links table already filters credentials, tracks edits and has a host index.
# Collapse multiple GitHub paths per post and X's dual tweet/comment identity.
_GITHUB = """
    paths AS (
      SELECT DISTINCT ir_repo(l.url) repo, l.record_id id
      FROM links l WHERE l.host IN ('github.com','www.github.com')
    ), candidates AS (
      SELECT p.repo, r.id, r.capture_time,
             row_number() OVER (PARTITION BY p.repo,d.platform,d.canonical
                 ORDER BY r.is_primary DESC,r.capture_time DESC,r.id DESC) role,
             max(CASE WHEN :q='' OR instr(p.repo,lower(:q)) OR instr(lower(r.title),lower(:q))
                   OR instr(lower(r.plain_text),lower(:q)) THEN 1 ELSE 0 END)
                 OVER (PARTITION BY p.repo,d.platform,d.canonical) hit
      FROM paths p JOIN docs d ON d.id=p.id JOIN src.records r ON r.id=d.id
      WHERE p.repo IS NOT NULL AND (:platform='' OR r.platform=:platform)
          AND (:repo='' OR p.repo=:repo)
    ), mentions AS (
      SELECT repo,id,capture_time,hit FROM candidates WHERE role=1
    )
"""
_CONTEXT = (
    """substr(r.plain_text,max(1,instr(lower(r.plain_text),s.repo)-120),300) snippet"""
)


def projects(c, q="", state="", platform="", page=0, size=20):
    c.create_function("ir_repo", 1, _project, deterministic=True)
    rows = c.execute(
        f"""WITH {_GITHUB}, grouped AS (
          SELECT m.repo, min(capture_time) first_seen,max(capture_time) last_seen,
                 count(*) n,coalesce(t.state,'none') state
          FROM mentions m LEFT JOIN src.project_states t ON m.repo=t.repo
          WHERE :state='' OR coalesce(t.state,'none')=:state
          GROUP BY m.repo HAVING max(m.hit)=1
        ), chosen AS (
          SELECT * FROM grouped ORDER BY last_seen DESC,repo LIMIT :size OFFSET :offset
        ), ranked AS (
          SELECT m.repo, m.id,row_number() OVER (
              PARTITION BY m.repo ORDER BY m.hit DESC,m.capture_time DESC,m.id DESC) rank
          FROM mentions m JOIN chosen p ON m.repo=p.repo
        )
        SELECT t.total,p.*,s.rank,{_FIELDS},{_CONTEXT}
        FROM (SELECT count(*) total FROM grouped) t
        LEFT JOIN chosen p ON 1 LEFT JOIN ranked s ON p.repo=s.repo AND s.rank<=4
        LEFT JOIN src.records r ON r.id=s.id
        ORDER BY p.last_seen DESC,p.repo,s.rank""",
        {
            "q": q.strip(),
            "platform": platform,
            "state": state,
            "repo": "",
            "size": size,
            "offset": page * size,
        },
    ).fetchall()
    items = {}
    for row in rows:
        if not (repo := row["repo"]):
            continue
        if repo not in items:
            items[repo] = {
                "repo": repo,
                "url": "https://github.com/" + repo,
                "state": row["state"],
                "firstSeen": row["first_seen"],
                "lastSeen": row["last_seen"],
                "sourceCount": row["n"],
                "sources": [],
            }
        items[repo]["sources"].append(_ref(row))
    for item in items.values():
        item["purpose"] = _purpose(item["sources"])
    return dict(
        **_page(list(items.values()), rows[0]["total"], page, size), limited=False
    )


def project_sources(c, repo, platform="", page=0, size=20):
    c.create_function("ir_repo", 1, _project, deterministic=True)
    rows = c.execute(
        f"""WITH {_GITHUB}, selected AS (
        SELECT * FROM mentions ORDER BY capture_time DESC,id DESC LIMIT :size OFFSET :offset
        )
        SELECT t.total,{_FIELDS},{_CONTEXT}
        FROM (SELECT count(*) total FROM mentions) t
        LEFT JOIN selected s ON 1 LEFT JOIN src.records r ON s.id=r.id
        ORDER BY s.capture_time DESC,s.id DESC""",
        {
            "q": "",
            "platform": platform,
            "repo": repo,
            "size": size,
            "offset": page * size,
        },
    ).fetchall()
    return _page([_ref(r) for r in rows if r["id"]], rows[0]["total"], page, size)


_CATEGORIES = {
    "docker": ("hub.docker.com", "ghcr.io", "quay.io", "docker.io"),
    "model": ("huggingface.co", "hf.co", "modelscope.cn", "ollama.com"),
    "paper": (
        "arxiv.org",
        "doi.org",
        "pubmed.ncbi.nlm.nih.gov",
        "cnki.net",
        "openreview.net",
    ),
    "cloud": (
        "pan.baidu.com",
        "drive.google.com",
        "onedrive.live.com",
        "1drv.ms",
        "aliyundrive.com",
        "alipan.com",
        "pan.quark.cn",
        "115.com",
        "115cdn.com",
        "123pan.com",
    ),
    "video": (
        "bilibili.com",
        "b23.tv",
        "youtube.com",
        "youtu.be",
        "vimeo.com",
        "douyin.com",
    ),
}
_BY_HOST = {host: category for category, hosts in _CATEGORIES.items() for host in hosts}


def _kind(host, url, fallback):
    if host in ("github.com", "www.github.com"):
        return "github" if _project(url) else "code"
    # A label boundary is significant. For example, fakearxiv.org is not arxiv.org.
    while host:
        if host in _BY_HOST:
            return _BY_HOST[host]
        host = host.partition(".")[2]
    return fallback


def assets(c, q="", category="", platform="", page=0, size=20):
    c.create_function("ir_kind", 3, _kind, deterministic=True)
    rows = c.execute(
        f"""
        WITH matches AS (
          SELECT l.record_id,l.url,l.host,l.category,r.capture_time
          FROM links l JOIN src.records r ON l.record_id=r.id
          WHERE (:category='' OR ir_kind(l.host,l.url,l.category)=:category)
            AND (:platform='' OR r.platform=:platform)
            AND (:q='' OR instr(lower(l.url),lower(:q)) OR instr(lower(r.title),lower(:q))
              OR instr(lower(r.author_name),lower(:q)))
        ), selected AS (
          SELECT * FROM matches ORDER BY capture_time DESC,record_id DESC,url LIMIT :size OFFSET :offset
        )
        SELECT t.total,s.url,s.host,s.category,{_FIELDS},substr(r.plain_text,1,240) snippet
        FROM (SELECT count(*) total FROM matches) t
        LEFT JOIN selected s ON 1 LEFT JOIN src.records r ON r.id=s.record_id
        ORDER BY s.capture_time DESC,s.record_id DESC,s.url""",
        {
            "q": q.strip(),
            "category": category,
            "platform": platform,
            "size": size,
            "offset": page * size,
        },
    ).fetchall()
    items = [
        {
            "url": r["url"],
            "host": r["host"],
            "category": _kind(r["host"], r["url"], r["category"]),
            "source": _ref(r),
        }
        for r in rows
        if r["id"]
    ]
    return _page(items, rows[0]["total"], page, size)


def keywords(value):
    return list(
        dict.fromkeys(
            part.strip() for part in re.split("[,，、]", value) if part.strip()
        )
    )


def folder(c, folder_id):
    row = c.execute(
        """SELECT id,name,keyword,mcp_allowed AS mcpAllowed,
        (SELECT count(*) FROM research_pins WHERE folder_id=id) pinned
        FROM research_collections WHERE id=?""",
        (folder_id,),
    ).fetchone()
    if row is None:
        raise KeyError(folder_id)
    return {**row, "mcpAllowed": bool(row["mcpAllowed"])}


def collections(c):
    rows = c.execute("""SELECT id,name,keyword,mcp_allowed AS mcpAllowed,
        (SELECT count(*) FROM src.research_pins WHERE folder_id=id) pinned
        FROM src.research_collections ORDER BY id DESC""")
    return {"items": [{**row, "mcpAllowed": bool(row["mcpAllowed"])} for row in rows]}


def _contains(token):
    return f"""(instr(lower(r.title),lower(:{token})) OR instr(lower(r.plain_text),lower(:{token}))
        OR EXISTS (SELECT 1 FROM links WHERE record_id=d.id AND instr(lower(url),lower(:{token}))))"""


def collection(c, folder_id, q="", page=0, size=20):
    """Without q return only the folder. A search with q opens its add-from-archive picker."""
    item = folder(c, folder_id)
    terms = keywords(item["keyword"])
    params = {f"k{i}": v for i, v in enumerate(terms)}
    rule = " OR ".join(_contains(token) for token in params) or "0"
    # A pinned-only folder does not require scanning the entire archive.
    pinned_only = not terms and not q.strip()
    tables = (
        """src.research_pins p JOIN docs d ON d.platform=p.platform
                   AND d.canonical=p.canonical AND p.folder_id=:folder"""
        if pinned_only
        else """docs d LEFT JOIN src.research_pins p ON d.platform=p.platform
                   AND d.canonical=p.canonical AND p.folder_id=:folder"""
    )
    condition = _contains("q") if q.strip() else "p.folder_id IS NOT NULL OR matched"
    rows = c.execute(
        f"""
        WITH candidates AS (
          SELECT d.id,d.platform,d.canonical,r.capture_time,r.is_primary,
             p.folder_id IS NOT NULL pinned,CASE WHEN {rule} THEN 1 ELSE 0 END matched
          FROM {tables} JOIN src.records r ON d.id=r.id
          WHERE {condition}
        ), role_order AS (
          SELECT *,row_number() OVER (PARTITION BY platform,canonical
            ORDER BY matched DESC,is_primary DESC,capture_time DESC,id DESC) choice
          FROM candidates
        ), chosen AS (
          SELECT * FROM role_order WHERE choice=1
        ), selected AS (
          SELECT * FROM chosen ORDER BY pinned DESC,capture_time DESC,id DESC LIMIT :size OFFSET :offset
        )
        SELECT t.total,s.pinned,s.matched,{_FIELDS},substr(r.plain_text,1,240) snippet
        FROM (SELECT count(*) total FROM chosen) t
        LEFT JOIN selected s ON 1 LEFT JOIN src.records r ON r.id=s.id
        ORDER BY s.pinned DESC,s.capture_time DESC,s.id DESC""",
        dict(**params, q=q.strip(), folder=folder_id, size=size, offset=page * size),
    ).fetchall()
    items = [
        dict(**_ref(r), pinned=bool(r["pinned"]), matched=bool(r["matched"]))
        for r in rows
        if r["id"]
    ]
    return dict(**_page(items, rows[0]["total"], page, size), item=item)


def pin(c, folder_id, platform, platform_id, pinned):
    folder(c, folder_id)
    key = _canonical_identity_id(platform, platform_id)
    if pinned:
        ids = _storage_ids_for_identity(platform, key)
        marks = ",".join("?" for _ in ids)
        if not c.execute(
            f"SELECT 1 FROM records WHERE platform=? AND platform_id IN ({marks})",
            (platform, *ids),
        ).fetchone():
            raise LookupError("记录尚未入库")
        c.execute(
            "INSERT OR IGNORE INTO research_pins VALUES(?,?,?)",
            (folder_id, platform, key),
        )
    else:
        c.execute(
            "DELETE FROM research_pins WHERE folder_id=? AND platform=? AND canonical=?",
            (folder_id, platform, key),
        )
    return folder(c, folder_id)


def _review_topics(c, bounds, months):
    """Use event timestamps, including a topic only when there is a verifiable local target.

    The opening can be registered before its record arrives. We still count that event
    in the totals, but never send a link to a different or unresolved post.
    """
    rows = c.execute(
        f"""
        WITH events AS (
          SELECT platform,topic_id,platform_id,opened_at,
            CAST(strftime('%m',opened_at/1000,'unixepoch','+8 hours') AS INT) month,
            (opened_at+28800000)/86400000 day
          FROM src.reading_visits WHERE opened_at>=:start AND opened_at<:end
        ), scopes AS (
          SELECT month,platform,topic_id,platform_id,opened_at,day FROM events
          UNION ALL SELECT 0,platform,topic_id,platform_id,opened_at,day FROM events
        ), grouped AS (
          SELECT month,platform,topic_id,count(*) opens,count(DISTINCT day) days,
              max(opened_at) latest
          FROM scopes GROUP BY month,platform,topic_id
          HAVING month>0 OR count(DISTINCT day)>=2
        ), top AS (
          SELECT *,row_number() OVER (
            PARTITION BY month ORDER BY days DESC,opens DESC,latest DESC,platform,topic_id) rank
          FROM grouped
        ), selected AS (
          SELECT t.*,coalesce(
            (SELECT id FROM docs WHERE platform=t.platform AND canonical=t.topic_id
              ORDER BY main DESC,id LIMIT 1),
            (SELECT d.id FROM src.reading_visits v JOIN docs d
              ON d.platform=v.platform AND d.canonical=v.platform_id
              WHERE v.platform=t.platform AND v.topic_id=t.topic_id
                AND v.opened_at>=:start AND v.opened_at<=t.latest
                AND (t.month=0 OR CAST(strftime('%m',v.opened_at/1000,'unixepoch','+8 hours') AS INT)=t.month)
              ORDER BY v.opened_at DESC,d.main DESC,d.id LIMIT 1)
          ) rid FROM top t WHERE rank <= CASE WHEN month=0 THEN 12 ELSE 4 END
        )
        SELECT s.month,s.topic_id,s.opens,s.days,s.latest,{_FIELDS},substr(r.plain_text,1,200) snippet
        FROM selected s JOIN src.records r ON s.rid=r.id
        ORDER BY s.month,s.rank""",
        bounds,
    )
    revisited = []
    for row in rows:
        bucket = (
            revisited if row["month"] == 0 else months[row["month"] - 1]["highlights"]
        )
        bucket.append(
            dict(
                **_ref(row),
                opens=row["opens"],
                days=row["days"],
                topicId=row["topic_id"],
                lastOpenedAt=row["latest"],
            )
        )
    return revisited


def annual(c, year):
    """Captures, distinct identities and explicit visit events use different denominators."""
    bounds = {
        key: int(datetime(y, 1, 1, tzinfo=ZONE).timestamp() * 1000)
        for key, y in (("start", year), ("end", year + 1))
    }
    totals = {
        "captures": 0,
        "records": 0,
        "activeOpens": 0,
        "activeDays": 0,
        "topics": 0,
    }
    months = [dict(**totals, month=n, highlights=[]) for n in range(1, 13)]
    platforms = {}

    def by_platform(platform):
        return platforms.setdefault(
            platform,
            {"platform": platform, "captures": 0, "records": 0, "activeOpens": 0},
        )

    # As in the MCP period report, count every capture, but merge multiple versions
    # and storage roles of an identity. Never sum monthly distincts into year totals.
    for row in c.execute(
        """
        WITH observed AS (
            SELECT CAST(strftime('%m',s.ts/1000,'unixepoch','+8 hours') AS INT) month,
                   v.platform,v.canonical
            FROM captures s JOIN versions v ON v.id=s.version_id
            WHERE s.ts>=:start AND s.ts<:end
        )
        SELECT month,NULL platform,count(*) n,
            count(DISTINCT platform||char(0)||canonical) records FROM observed GROUP BY month
        UNION ALL
        SELECT 0,platform,count(*),count(DISTINCT canonical) FROM observed GROUP BY platform""",
        bounds,
    ):
        if row["month"]:
            dest = months[row["month"] - 1]
        else:
            dest = by_platform(row["platform"])
            totals["captures"] += row["n"]
            totals["records"] += row["records"]
        dest.update(captures=row["n"], records=row["records"])

    for row in c.execute(
        """
        WITH events AS (
            SELECT CAST(strftime('%m',opened_at/1000,'unixepoch','+8 hours') AS INT) month,
                   platform,topic_id,(opened_at+28800000)/86400000 day
            FROM src.reading_visits WHERE opened_at>=:start AND opened_at<:end
        )
        SELECT month,NULL platform,count(*) opens,count(DISTINCT day) days,
             count(DISTINCT platform||char(0)||topic_id) topics FROM events GROUP BY month
        UNION ALL
        SELECT 0,platform,count(*),0,count(DISTINCT topic_id) FROM events GROUP BY platform""",
        bounds,
    ):
        if row["month"]:
            months[row["month"] - 1].update(
                activeOpens=row["opens"], activeDays=row["days"], topics=row["topics"]
            )
            totals["activeDays"] += row["days"]
        else:
            by_platform(row["platform"])["activeOpens"] = row["opens"]
            totals["activeOpens"] += row["opens"]
            totals["topics"] += row["topics"]

    revisited = _review_topics(c, bounds, months) if totals["activeOpens"] else []
    return {
        "year": year,
        "zone": "UTC+08:00",
        "totals": totals,
        "months": months,
        "revisited": revisited,
        "platforms": sorted(
            platforms.values(),
            key=lambda r: (-r["activeOpens"], -r["records"], r["platform"]),
        ),
    }
