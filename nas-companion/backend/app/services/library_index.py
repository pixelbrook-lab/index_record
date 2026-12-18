"""Rebuildable read model. The authoritative archive is only attached in read-only mode."""

from __future__ import annotations

import hashlib
import html
import json
import logging
import re
import sqlite3
import threading
import time
from contextlib import closing, contextmanager
from urllib.parse import parse_qsl, urlencode, urlsplit, urlunsplit

from app.search.tokenizer import tokenize_for_fts
from app.security import sanitize_external_url
from app.services.content_render import extract_plain_text
from app.services.relations import _canonical_identity_id

log = logging.getLogger("index_record_nas.library")
SCHEMA = """
CREATE TABLE IF NOT EXISTS meta(k TEXT PRIMARY KEY,v INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS docs (
    id INTEGER PRIMARY KEY,platform TEXT,storage TEXT,canonical TEXT,parent TEXT,main INTEGER,
    root INTEGER NOT NULL DEFAULT 0,par INTEGER,depth INTEGER NOT NULL DEFAULT 0);
CREATE INDEX IF NOT EXISTS docs_root ON docs(root,id);
CREATE INDEX IF NOT EXISTS docs_identity ON docs(platform,canonical,main DESC,id);
CREATE INDEX IF NOT EXISTS docs_parent ON docs(par);
CREATE TABLE IF NOT EXISTS links (
    record_id INTEGER NOT NULL, url TEXT NOT NULL,host TEXT NOT NULL,category TEXT NOT NULL,
    PRIMARY KEY(record_id,url));
CREATE INDEX IF NOT EXISTS links_by_url ON links(url);
CREATE INDEX IF NOT EXISTS links_by_host ON links(host,category);
CREATE TABLE IF NOT EXISTS versions (
    id INTEGER PRIMARY KEY,platform TEXT,canonical TEXT,digest BLOB,title TEXT,body TEXT,
    first_time INTEGER,last_time INTEGER,first_snap INTEGER,last_snap INTEGER,n INTEGER,
    UNIQUE(platform,canonical,digest));
CREATE INDEX IF NOT EXISTS version_date ON versions(last_time DESC,id DESC);
CREATE VIRTUAL TABLE IF NOT EXISTS history_fts USING fts5(tokens,tokenize='unicode61 remove_diacritics 0');
CREATE TABLE IF NOT EXISTS captures (
    id INTEGER PRIMARY KEY,version_id INTEGER NOT NULL,ts INTEGER NOT NULL);
CREATE INDEX IF NOT EXISTS captures_time ON captures(ts DESC,id DESC);
CREATE INDEX IF NOT EXISTS captures_version ON captures(version_id,ts DESC,id DESC);
"""
URL_RE = re.compile(r"""https?://[^\s<>"'，。？！；【】（）「」《》\x00-\x1f]{1,2048}""", re.I)
BAD_PARAM = re.compile(r"token|auth|sign|secret|password|access_key|^key$|^utm_|^x-amz-", re.I)
IMG_RE = re.compile(r"\.(?:jpe?g|png|gif|webp|avif|heic|bmp|svg|ico)$", re.I)
FILE_RE = re.compile(r"\.(?:zip|rar|7z|apk|ipa|dmg|exe|msi|tar|gz|deb|rpm|pdf|epub|docx?|xlsx?|pptx?)$", re.I)


def extract_links(content: str) -> list[tuple[str, str, str]]:
    """Harvest only content links, without fetching them or retaining credentials."""
    text = html.unescape(re.sub(r"<(?:img|source|video|audio)\b[^>]*>", " ", content, flags=re.I))
    found: dict[str, tuple[str, str, str]] = {}
    for match in URL_RE.finditer(text):
        url = match.group().rstrip(".,;:!?)]}*_")
        if len(url) >= 2048 or "\\" in url or not sanitize_external_url(url):
            continue
        try:
            u = urlsplit(url)
            host = (u.hostname or "").lower()
            if not host or u.username is not None or u.password is not None or IMG_RE.search(u.path):
                continue
            params = [(k, v) for k, v in parse_qsl(u.query, keep_blank_values=True) if not BAD_PARAM.search(k)]
            link = urlunsplit((u.scheme.lower(), u.netloc.lower(), u.path, urlencode(params), ""))
        except (TypeError, ValueError):
            continue
        category = (
            "code"
            if host in {"github.com", "gitlab.com", "gitee.com", "codeberg.org", "gist.github.com"}
            else "file"
            if FILE_RE.search(u.path)
            else "web"
        )
        found[link] = (link, host, category)
        if len(found) == 120:
            break
    return list(found.values())


def canonical(p: str, key: str) -> str:
    return _canonical_identity_id(p, key)


def fallback_parent(p: str, key: str) -> tuple[str, ...]:
    if p == "bilibili":
        m = re.match(r"bilibili_comment_(1|11|17)_([^_]+)_", key)
        if m:
            return (("bilibili_video_" if m[1] == "1" else "bilibili_opus_") + m[2],)
    if p in ("xiaohongshu", "stage1st"):
        m = re.match(r"(?:xiaohongshu|stage1st)_comment_([^_]+)_", key)
        if m:
            return (("xiaohongshu_note_" if p == "xiaohongshu" else "stage1st_post_") + m[1],)
    return ()


def resolve_graph(rows):
    """Resolve each ancestor at most once. Missing roots keep a reachable subthread."""
    keys = {}
    aliases = {}
    for rid, p, storage, norm, parent, main, *_ in rows:
        keys[p, storage] = rid
        if main or (p, norm) not in aliases:
            aliases[p, norm] = rid
    parents: dict[int, int | None] = {}
    for rid, platform, key, norm, parent, main, *_ in rows:
        target = None
        if not main:
            for pid in (parent, *fallback_parent(platform, key)):
                if not pid:
                    continue
                target = keys.get((platform, pid)) or aliases.get((platform, canonical(platform, pid)))
                if target and target != rid:
                    break
                target = None
        parents[rid] = target
    roots: dict[int, tuple[int, int]] = {}
    for rid in parents:
        if rid in roots:
            continue
        path = {}
        node = rid
        while node not in roots and node not in path and parents[node] is not None:
            path[node] = len(path)
            node = parents[node]
        if node in path:
            cycle = list(path)[path[node] :]
            node = min(cycle)
            parents[node] = None
            # Revisit the broken chain in parent order.
            path.clear()
            step = rid
            while step != node:
                path[step] = len(path)
                step = parents[step]
        root, depth = roots.setdefault(node, (node, 0))
        for current in reversed(path):
            depth += 1
            roots[current] = root, depth
    for rid, _, _, _, _, _, old, par, dep in rows:
        root, depth = roots[rid]
        if (old, par, dep) != (root, parents[rid], depth):
            yield root, parents[rid], depth, rid


class LibraryIndex:
    def __init__(self, paths):
        self.paths = paths
        self.path = paths.db_dir / "library.sqlite"
        self.ready = threading.Event()
        self.stop_event = threading.Event()
        self.lock = threading.Lock()
        self.thread: threading.Thread | None = None
        self.progress = {"phase": "准备", "done": 0, "total": 0}
        self.error = False
        self.updated = 0

    def _connect(self):
        c = sqlite3.connect(self.path.as_uri(), uri=True, timeout=15)
        c.row_factory = sqlite3.Row
        c.execute("PRAGMA busy_timeout=15000")
        c.execute("PRAGMA cache_size=-6000")
        c.execute("PRAGMA temp_store=MEMORY")
        c.execute("ATTACH DATABASE ? AS src", (self.paths.archive_db.as_uri() + "?mode=ro",))
        return c

    def start(self):
        def worker():
            while not self.stop_event.is_set():
                try:
                    self.sync()
                    self.error = False
                except Exception:
                    self.error = True
                    log.exception("Library index refresh failed")
                self.stop_event.wait(6 if not self.error else 45)

        self.thread = threading.Thread(target=worker, daemon=True, name="library-index")
        self.thread.start()

    def close(self):
        self.stop_event.set()
        if self.thread:
            self.thread.join(timeout=15)

    @contextmanager
    def reader(self):
        if self.thread is None:
            self.sync()
        if not self.ready.is_set():
            from fastapi import HTTPException

            raise HTTPException(
                503, "正在建立资料索引，请稍后再试" if not self.error else "资料索引未就绪，请检查容器日志"
            )
        with closing(self._connect()) as c:
            c.execute("PRAGMA query_only=ON")
            yield c

    def sync(self):
        with self.lock, closing(self._connect()) as c:
            if not self.ready.is_set():
                c.execute("PRAGMA journal_mode=WAL")
                c.executescript(SCHEMA)
            c.execute("PRAGMA synchronous=NORMAL")
            meta = dict(c.execute("SELECT k,v FROM meta"))
            last = meta.get("docs", 0)
            seq = meta.get("edits", 0)
            sid = meta.get("snap", 0)
            rec_end, edit_end, snap_end = c.execute("""
                SELECT ifnull((SELECT max(id) FROM src.records),0),
                       ifnull((SELECT max(seq) FROM src.library_edits),0),
                       ifnull((SELECT max(id) FROM src.snapshots),0)""").fetchone()
            changed = last < rec_end or seq < edit_end or not meta.get("graph")
            if changed:
                while last < rec_end or seq < edit_end:
                    if self.stop_event.is_set():
                        return
                    if last < rec_end:
                        batch = c.execute(
                            "SELECT id,id FROM src.records WHERE id>? AND id<=? ORDER BY id LIMIT 400",
                            (last, rec_end),
                        ).fetchall()
                        if not batch:
                            last = rec_end
                        else:
                            last = batch[-1][0]
                    else:
                        batch = c.execute(
                            "SELECT seq,record_id FROM src.library_edits WHERE seq>? AND seq<=? ORDER BY seq LIMIT 400",
                            (seq, edit_end),
                        ).fetchall()
                        seq = batch[-1][0] if batch else edit_end
                    self.progress = {"phase": "讨论与链接", "done": last, "total": rec_end}
                    ids = [(int(r[1]),) for r in batch]
                    with c:
                        c.executemany("DELETE FROM links WHERE record_id=?", ids)
                        c.executemany("DELETE FROM docs WHERE id=?", ids)
                        for rid, p, key, parent, primary, body in c.execute(
                            "SELECT id,platform,platform_id,parent_id,is_primary,content FROM src.records WHERE id IN ("
                            + ",".join("?" for _ in ids)
                            + ")",
                            [v[0] for v in ids],
                        ):
                            c.execute(
                                "INSERT INTO docs(id,platform,storage,canonical,parent,main) VALUES(?,?,?,?,?,?)",
                                (rid, p, key, canonical(p, key), parent, primary),
                            )
                            if "http" in body.lower():
                                c.executemany(
                                    "INSERT INTO links VALUES(?,?,?,?)", [(rid, *v) for v in extract_links(body)]
                                )
                        c.executemany(
                            "INSERT OR REPLACE INTO meta VALUES(?,?)",
                            [("docs", last), ("edits", seq), ("graph", 0)],
                        )
                rows = [
                    tuple(r)
                    for r in c.execute("SELECT id,platform,storage,canonical,parent,main,root,par,depth FROM docs")
                ]
                with c:
                    c.executemany("UPDATE docs SET root=?,par=?,depth=? WHERE id=?", resolve_graph(rows))
                    c.execute("INSERT OR REPLACE INTO meta VALUES('graph',1)")
                del rows
            while sid < snap_end:
                if self.stop_event.is_set():
                    return
                self.progress = {"phase": "历史版本", "done": sid, "total": snap_end}
                batch = c.execute(
                    """SELECT id,platform,identity_id,capture_time,record_json FROM src.snapshots
                                      WHERE id>? AND id<=? ORDER BY id LIMIT 250""",
                    (sid, snap_end),
                ).fetchall()
                with c:
                    for snap, platform, identity, ts, raw in batch:
                        key = canonical(platform, identity)
                        try:
                            d = json.loads(raw)
                            title = str(d.get("title") or "")
                            text = extract_plain_text(
                                str(d.get("content") or ""), str(d.get("contentFormat") or "plain_text")
                            )
                        except (ValueError, TypeError, AttributeError, RecursionError):
                            title, text = "", raw
                        digest = hashlib.sha256(
                            (str(len(title)) + ":" + title + text).encode("utf8", "replace")
                        ).digest()
                        prior = c.execute(
                            "SELECT id FROM versions WHERE platform=? AND canonical=? AND digest=?",
                            (platform, key, digest),
                        ).fetchone()
                        if prior:
                            vid = prior[0]
                            c.execute(
                                """UPDATE versions SET first_snap=CASE WHEN ?<first_time THEN ? ELSE first_snap END,
                                last_snap=CASE WHEN ?>=last_time THEN ? ELSE last_snap END,
                                first_time=min(first_time,?),last_time=max(last_time,?),n=n+1 WHERE id=?""",
                                (ts, snap, ts, snap, ts, ts, vid),
                            )
                        else:
                            vid = c.execute(
                                """INSERT INTO versions(platform,canonical,digest,title,body,first_time,
                                last_time,first_snap,last_snap,n) VALUES(?,?,?,?,?,?,?,?,?,1)""",
                                (platform, key, digest, title, text, ts, ts, snap, snap),
                            ).lastrowid
                            c.execute(
                                "INSERT INTO history_fts(rowid,tokens) VALUES(?,?)",
                                (vid, tokenize_for_fts(title + " " + text)),
                            )
                        c.execute("INSERT INTO captures VALUES(?,?,?)", (snap, vid, ts))
                    sid = batch[-1][0] if batch else snap_end
                    c.execute("INSERT OR REPLACE INTO meta VALUES('snap',?)", (sid,))
            self.updated = int(time.time() * 1000)
            self.ready.set()
            self.progress = {"phase": "完成", "done": sid, "total": snap_end}

    def group(self, candidates: list[dict]) -> list[dict]:
        if not candidates:
            return []
        keys = [v["record_id"] for v in candidates]
        marks = ",".join("?" for _ in keys)
        with self.reader() as c:
            data = {
                r["id"]: r
                for r in c.execute(
                    f"""
                SELECT r.id,r.author_name,substr(r.plain_text,1,135) AS preview,r.title,
                       coalesce(nullif(d.root,0),r.id) AS anchor,
                       coalesce(nullif(a.title,''),substr(a.plain_text,1,90)) AS subject,
                       a.is_primary AS rooted
                FROM src.records r LEFT JOIN docs d ON r.id=d.id LEFT JOIN src.records a ON a.id=d.root
                WHERE r.id IN ({marks})""",
                    keys,
                )
            }
        grouped = {}
        for cand in candidates:
            rid = cand["record_id"]
            row = data.get(rid)
            if row is None:
                continue
            anchor = row["anchor"]
            if anchor not in grouped:
                grouped[anchor] = {
                    **cand,
                    "thread": {
                        "rootId": anchor,
                        "rooted": bool(row["rooted"]),
                        "title": (row["subject"] or row["title"] or row["preview"] or "无标题讨论")[:120],
                        "matches": [],
                    },
                }
            target = grouped[anchor]
            target["sources"] = list(dict.fromkeys(target["sources"] + cand["sources"]))
            target["thread"]["matches"].append(
                {
                    "id": rid,
                    "author": row["author_name"],
                    "text": (row["preview"] or row["title"])[:135],
                    "sources": cand["sources"],
                }
            )
        return list(grouped.values())
