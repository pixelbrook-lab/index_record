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
from app.services import discussion_index
from app.services.discussion_index import resolve_graph as resolve_graph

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
                c.executescript(SCHEMA + discussion_index.SCHEMA)
                # Upgrading from 1.2: only the rebuildable record projection
                # needs backfilling. Leave existing snapshot and search data intact.
                topology = c.execute("SELECT v FROM meta WHERE k='topology'").fetchone()
                if not topology:
                    with c:
                        c.execute("DELETE FROM docs")
                        c.execute("DELETE FROM links")
                        c.execute("INSERT OR REPLACE INTO meta VALUES('docs',0),('graph',0),('topology',2)")
                elif topology[0] < 2 and not discussion_index.backfill_social(c, self.stop_event.is_set):
                    return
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
                        discussion_index.remove_facts(c, ids)
                        c.executemany("DELETE FROM links WHERE record_id=?", ids)
                        c.executemany("DELETE FROM docs WHERE id=?", ids)
                        for row in c.execute(
                            "SELECT id,platform,platform_id,parent_id,is_primary,content,record_type,extra_metadata,source_url"
                            " FROM src.records WHERE id IN ("
                            + ",".join("?" for _ in ids)
                            + ")",
                            [v[0] for v in ids],
                        ):
                            rid, p, key, parent, primary, body = row[:6]
                            discussion_index.index_facts(c, row)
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
                with c:
                    if not discussion_index.update_graph(c, self.stop_event.is_set):
                        return
                    c.execute("INSERT OR REPLACE INTO meta VALUES('graph',1)")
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

    def _search_rows(self, keys: list[int]) -> dict[int, sqlite3.Row]:
        """One indexed join for matches. Do not materialize whole threads."""
        if not keys:
            return {}
        marks = ",".join("?" for _ in keys)
        with self.reader() as c:
            return {
                r["id"]: r
                for r in c.execute(
                    f"""
                    SELECT r.id,r.platform,r.platform_id,r.author_name,r.parent_id,r.record_type,
                           substr(r.plain_text,1,135) AS preview,r.title,
                           m.topic,m.branch,m.partial,subject.id AS topic_rid,subject.title AS topic_title,
                           coalesce(a.id,r.id) AS anchor,coalesce(a.platform_id,r.platform_id) AS thread,
                           coalesce(nullif(a.title,''),substr(a.plain_text,1,90)) AS subject,
                           coalesce(root_node.subject, a.is_primary) AS rooted, hit.parent AS direct
                    FROM src.records r LEFT JOIN docs d
                      ON r.id=d.id AND d.platform=r.platform AND d.storage=r.platform_id
                    LEFT JOIN src.records a ON a.id=d.root AND a.platform=r.platform
                    LEFT JOIN topic_members m ON m.id=d.id
                    LEFT JOIN social_nodes hit ON hit.id=d.id
                    LEFT JOIN social_nodes root_node ON root_node.id=d.root
                    LEFT JOIN src.records subject ON subject.id=CASE WHEN m.platform='twitter'
                      THEN (SELECT sn.chosen FROM docs owner JOIN social_nodes sn ON sn.id=owner.id
                            WHERE owner.platform=m.platform AND owner.canonical=m.topic AND sn.subject=1 LIMIT 1)
                      ELSE (SELECT owner.id FROM docs owner WHERE owner.platform=m.platform AND owner.storage=m.topic)
                      END
                    WHERE r.id IN ({marks})""",
                    keys,
                )
            }

    @staticmethod
    def _context(row: sqlite3.Row) -> dict:
        thread = canonical(row["platform"], row["thread"]) if row["platform"] == "twitter" else row["thread"]
        topic = row["topic"] or thread
        parent = row["direct"] if row["direct"] is not None else row["parent_id"]
        if row["platform"] == "stage1st" and row["record_type"] == "comment":
            parent = topic
        elif row["platform"] == "zhihu" and row["record_type"] == "answer" and topic != row["platform_id"]:
            parent = topic
        title = (row["subject"] or row["title"] or row["preview"] or "无标题讨论")[:120]
        return {
            "platform": row["platform"],
            "platformId": row["platform_id"],
            "threadId": thread,
            "topicId": topic,
            "branchId": row["branch"] or thread,
            "parentId": parent,
            "partial": bool(row["partial"] or not row["rooted"] or not row["topic_rid"]),
            "threadTitle": title,
            "topicTitle": (row["topic_title"] or title)[:120],
        }

    def attach_context(self, results: list[dict]) -> bool:
        """Annotate source-specific hits without collapsing them or changing rank."""
        indexed = self.thread is None or self.ready.is_set()
        rows = self._search_rows([hit["record"]["id"] for hit in results]) if indexed else {}
        pending = False
        for hit in results:
            record = hit["record"]
            row = rows.get(record["id"])
            if row and row["topic"] and (row["platform"], row["platform_id"]) == (
                record["platform"], record["platformId"]
            ):
                hit["context"] = self._context(row)
            else:
                # During a rebuild the hit is still usable, but no ownership can be inferred.
                pending = True
                key = record["platformId"]
                title = (record["title"] or record["plainSnippet"])[:120]
                hit["context"] = {
                    "platform": record["platform"], "platformId": key, "threadId": key,
                    "branchId": key, "topicId": key, "parentId": record["parentId"],
                    "partial": True, "threadTitle": title, "topicTitle": title,
                }
        return pending

    def group(self, candidates: list[dict], *, by_topic: bool = False) -> list[dict]:
        rows = self._search_rows([hit["record_id"] for hit in candidates])
        grouped = {}
        statuses = {}
        for cand in candidates:
            rid = cand["record_id"]
            row = rows.get(rid)
            if row is None:
                continue
            info = self._context(row)
            anchor = (row["platform"], info["topicId" if by_topic else "threadId"])
            if anchor not in grouped:
                grouped[anchor] = {
                    **cand,
                    "thread": {
                        "rootId": (row["topic_rid"] if by_topic else None) or row["anchor"],
                        "rooted": bool(row["topic_rid"] and row["rooted"]) if by_topic else bool(row["rooted"]),
                        "title": info["topicTitle" if by_topic else "threadTitle"],
                        **({"topicId": info["topicId"]} if by_topic else {}),
                        "matches": [],
                    },
                }
            target = grouped[anchor]
            target["sources"] = list(dict.fromkeys(target["sources"] + cand["sources"]))
            if row["platform"] == "twitter":
                status = canonical("twitter", row["platform_id"])
                if status in statuses:
                    match = statuses[status]
                    match["sources"] = list(dict.fromkeys(match["sources"] + cand["sources"]))
                    continue
            target["thread"]["matches"].append(
                {
                    "id": rid,
                    "platformId": row["platform_id"],
                    "threadId": info["threadId"],
                    "topicId": info["topicId"],
                    "branchId": info["branchId"],
                    "author": row["author_name"],
                    "text": (row["preview"] or row["title"])[:135],
                    "sources": cand["sources"],
                }
            )
            if row["platform"] == "twitter":
                statuses[status] = target["thread"]["matches"][-1]
        return list(grouped.values())
