"""Bounded searches of archived URLs and historical plain text. Never resolve shared URLs."""

from __future__ import annotations

import re
from urllib.parse import parse_qsl, urlsplit

from app.search.tokenizer import (
    build_fts5_match_query,
    extract_highlight_terms,
    extract_snippet,
)
from app.services.reader_content import clean, source
from app.services.relations import _storage_ids_for_identity


def _identity(host, path, params):
    """Shared public paths frequently differ from the captured API endpoint."""
    digits = {k: v for k, v in params if re.fullmatch(r"[0-9]{1,24}", v)}
    if host in (
        "x.com",
        "twitter.com",
        "www.x.com",
        "www.twitter.com",
        "mobile.twitter.com",
    ):
        match = re.fullmatch(
            r"/(?:i/web|[A-Za-z0-9_]+)/status/(\d+)(?:/(?:photo|video)/\d+)?", path
        )
        if match:
            return "twitter", "twitter_status_" + match[1]
    if host == "www.bilibili.com":
        match = re.fullmatch(r"/video/av(\d+)", path)
        if match:
            return "bilibili", "bilibili_video_" + match[1]
    if host in ("zhihu.com", "www.zhihu.com", "zhuanlan.zhihu.com", "api.zhihu.com"):
        match = re.fullmatch(
            r"/(?:question/\d+/|api/v4/|v4/)?(answer|answers|question|pin|p)/(\d+)",
            path,
        )
        if match:
            key = {"answers": "answer", "p": "article"}.get(match[1], match[1])
            return "zhihu", f"zhihu_{key}_{match[2]}"
    if host in (
        "bbs.saraba1st.com",
        "stage1st.com",
        "www.stage1st.com",
        "bbs.stage1st.com",
    ):
        match = re.fullmatch(r"/(?:2b/)?thread-(\d+)(?:-\d+-\d+)?\.html", path)
        tid = match[1] if match else digits.get("ptid") or digits.get("tid")
        if tid:
            if "pid" in digits:
                return "stage1st", f"stage1st_comment_{tid}_{digits['pid']}"
            return "stage1st", f"stage1st_post_{tid}"
    if host in ("tieba.baidu.com", "tieba.baidu.cn"):
        match = re.fullmatch(r"/p/(\d+)", path)
        if match:
            if "pid" in digits:
                return "tieba", "tieba_post_" + digits["pid"]
            return "tieba", "tieba_thread_" + match[1]
    if host in ("nga.178.com", "bbs.nga.cn", "ngabbs.com"):
        if "pid" in digits and digits["pid"] != "0":
            return "nga", "nga_comment_" + digits["pid"]
        if "tid" in digits:
            return "nga", "nga_post_" + digits["tid"]
    if host in ("www.xiaohongshu.com", "xiaohongshu.com"):
        match = re.fullmatch(r"/(?:explore|discovery/item)/([a-fA-F0-9]{24})", path)
        if match:
            return "xiaohongshu", "xiaohongshu_note_" + match[1].lower()
    return None


def _url_key(value):
    safe = source(value)
    if not safe:
        return None
    parsed = urlsplit(safe)
    path = parsed.path.rstrip("/")
    if not path and not parsed.query:
        return None
    host = parsed.netloc.lower()
    if host in (
        "bilibili.com",
        "m.bilibili.com",
        "www.bilibili.com",
    ) and path.startswith(("/video/", "/opus/")):
        return "www.bilibili.com", path, ()
    return host, path, tuple(sorted(parse_qsl(parsed.query)))


def lookup_url(conn, url: str, limit=40):
    """Use primary identity or exact sanitized URL. Include mentions when library is attached."""
    key = _url_key(url)
    if not key:
        return []
    host, path, _ = key
    repo = None
    if host in ("github.com", "www.github.com") and re.fullmatch(
        r"/[\w-]+/[\w.-]+", path
    ):
        repo = path.lower().removesuffix(".git")
    identity = _identity(*key)
    limit = max(1, min(limit, 60))
    result = {}
    fields = """r.platform, r.platform_id, substr(r.title,1,180), substr(r.author_name,1,100),
                r.capture_time,substr(r.plain_text,1,240), r.source_url"""

    def add(row, kind):
        platform, pid, title, author, ts, excerpt, link = row[:7]
        result.setdefault(
            (platform, pid),
            {
                "platform": platform,
                "platformId": pid,
                "title": clean(title, 160),
                "author": clean(author, 70),
                "time": ts,
                "excerpt": clean(excerpt, 200),
                "sourceUrl": source(link),
                "kind": kind,
            },
        )

    if identity:
        for pid in _storage_ids_for_identity(*identity):
            row = conn.execute(
                f"SELECT {fields} FROM records r WHERE r.platform=? AND r.platform_id=?",
                (identity[0], pid),
            ).fetchone()
            if row:
                add(row, "url")
                break
    has_links = conn.execute(
        "SELECT 1 FROM sqlite_master WHERE type='table' AND name='links'"
    ).fetchone()
    # The hostname/path is only a cheap SQL prefilter. Exact compare prevents sibling
    # PHP threads (different tid/pid) and prefix-colliding repository names from matching.
    for mention in (False, True):
        if len(result) >= limit or (mention and not has_links):
            break
        if identity and not mention and result:
            continue
        table = "links l JOIN records r ON r.id=l.record_id" if mention else "records r"
        col = "l.url" if mention else "r.source_url"
        where = f"instr({col},?)>0"
        needle = "//" + host + path
        if repo and mention:
            where = (
                "l.host IN ('github.com','www.github.com') AND instr(lower(l.url),?)>0"
            )
            needle = "github.com" + repo
        rows = conn.execute(
            f"""SELECT {fields},{col} FROM {table}
            WHERE {where} ORDER BY r.capture_time DESC, r.id DESC LIMIT 512""",
            (needle,),
        )
        for row in rows:
            candidate = _url_key(row[-1])
            if (
                repo
                and mention
                and candidate
                and candidate[0] in ("github.com", "www.github.com")
            ):
                sub = candidate[1].lower()
                if sub in (repo, repo + ".git") or sub.startswith(repo + "/"):
                    add(row, "repository")
            elif candidate == key:
                add(row, "mention" if mention else "url")
            if len(result) >= limit:
                break
    return list(result.values())


def match_versions(c, query, offset=0, size=30):
    match = build_fts5_match_query(query)
    if not match:
        return {"items": [], "more": False}
    rows = c.execute(
        """SELECT v.id,v.platform,v.canonical,v.title,v.body,v.last_time,v.n,v.digest
           FROM history_fts JOIN versions v ON v.id=history_fts.rowid
           WHERE history_fts MATCH ? ORDER BY v.last_time DESC,v.id DESC LIMIT ? OFFSET ?""",
        (match, size + 1, offset),
    ).fetchall()
    terms = extract_highlight_terms(query)
    items = [
        {
            "id": vid,
            "platform": platform,
            "platformId": key,
            "title": title[:180],
            "excerpt": extract_snippet(text, terms, 200),
            "time": ts,
            "count": count,
            "digest": bytes(digest).hex(),
        }
        for vid, platform, key, title, text, ts, count, digest in rows[:size]
    ]
    return {"items": items, "more": len(rows) > size}


def read_version(c, arg):
    # A rebuilt index can reuse a row ID. Pin both the platform identity and
    # title/body digest so a stale list can never open a different version.
    row = c.execute(
        """SELECT substr(title,1,500),substr(body,?,?),length(body),first_time,last_time,n
           FROM versions WHERE id=? AND platform=? AND canonical=? AND digest=?""",
        (
            arg.offset + 1,
            24_000,
            arg.id,
            arg.platform,
            arg.platformId,
            bytes.fromhex(arg.digest),
        ),
    ).fetchone()
    if not row or arg.offset > row[2]:
        return None
    title, body, length, first, last, count = row
    end = arg.offset + len(body)
    return {
        "title": title,
        "body": body,
        "firstTime": first,
        "lastTime": last,
        "count": count,
        "nextOffset": end if end < length else None,
    }
