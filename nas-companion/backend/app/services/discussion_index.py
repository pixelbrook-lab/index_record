"""Rebuildable topic membership and typed relations for archived discussions.

docs.root remains the original discussion boundary (a single Zhihu answer).
A topic is a separate stable identity and need not have a stored page. All
derived state is local to library.sqlite. No archive text is rewritten.
"""

from __future__ import annotations

import json
import re
import sqlite3
from collections import defaultdict
from html.parser import HTMLParser
from urllib.parse import parse_qs, urlsplit

from app.services import social_discussion as social
from app.services.content_render import extract_plain_text
from app.services.relations import _canonical_identity_id as canonical
from app.services.relations import bili_subject

# Changes carry both the old and new identity. A late parent can therefore
# repair descendants that used to be independent partial discussions.
SCHEMA = social.SCHEMA + """
CREATE INDEX IF NOT EXISTS docs_storage ON docs(platform,storage);
CREATE TABLE IF NOT EXISTS topic_members (
    id INTEGER PRIMARY KEY, platform TEXT NOT NULL, kind TEXT NOT NULL,
    scope TEXT NOT NULL, floor INTEGER, votes INTEGER NOT NULL,
    topic TEXT NOT NULL DEFAULT '', branch TEXT NOT NULL DEFAULT '',
    partial INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS topic_directory ON topic_members(platform,topic,kind,floor);
CREATE TABLE IF NOT EXISTS record_edges (
    id INTEGER, platform TEXT, edge TEXT, target TEXT, lookup TEXT, pos INTEGER,
    PRIMARY KEY(id,edge,target)
);
CREATE INDEX IF NOT EXISTS edge_incoming ON record_edges(platform,lookup,edge,id);
CREATE TABLE IF NOT EXISTS answer_refs (
    owner INTEGER, question TEXT, answer TEXT, excerpt TEXT, author TEXT, author_id TEXT,
    published INTEGER, votes INTEGER, PRIMARY KEY(owner,answer)
);
CREATE INDEX IF NOT EXISTS refs_by_answer ON answer_refs(answer,question);
CREATE INDEX IF NOT EXISTS refs_by_question ON answer_refs(question,answer);
CREATE TABLE IF NOT EXISTS graph_dirty(platform TEXT, identity TEXT, PRIMARY KEY(platform,identity));
"""


def _number(value):
    try:
        return max(0, min(int(value), 2**63 - 1))
    except (ValueError, TypeError, OverflowError):
        return 0


def _id(value):
    s = str(value or "")
    return s if re.fullmatch("[1-9][0-9]{0,24}", s) else ""


class _S1Quotes(HTMLParser):
    """Only Discuz findpost links inside quotation blocks of this thread."""

    def __init__(self, tid):
        super().__init__()
        self.tid = tid
        self.depth = 0
        self.ids = []

    def handle_starttag(self, tag, attrs):
        if tag == "blockquote":
            self.depth += 1
        if tag != "a" or not self.depth:
            return
        href = dict(attrs).get("href") or ""
        if "findpost" not in href.lower() or len(href) > 4096:
            return
        try:
            url = urlsplit(href)
            if url.scheme not in ("", "http", "https") or url.hostname not in (
                None,
                "bbs.saraba1st.com",
                "www.saraba1st.com",
                "saraba1st.com",
                "bbs.stage1st.com",
                "stage1st.com",
            ):
                return
            args = parse_qs(url.query, max_num_fields=80)
        except ValueError:
            return
        # HTMLParser already unescapes &amp; in href attributes. Parameter order varies.
        if args.get("goto") != ["findpost"] or args.get("ptid", args.get("tid")) != [self.tid]:
            return
        pid = args.get("pid", [])
        if len(pid) == 1 and _id(pid[0]):
            self.ids.append(f"stage1st_comment_{self.tid}_{pid[0]}")

    def handle_endtag(self, tag):
        if tag == "blockquote" and self.depth:
            self.depth -= 1


def _zhihu_anchor(source_url: str) -> str:
    """A captured comments endpoint proves branch membership, not a direct reply."""
    try:
        u = urlsplit(source_url)
        if u.hostname not in ("api.zhihu.com", "www.zhihu.com", "zhihu.com"):
            return ""
    except ValueError:
        return ""
    m = re.fullmatch(
        r"(?:/api/v4)?/comment_v5/(answers|articles|questions|pins)/([0-9]+)(?:/segment)?/root_comment/?", u.path
    )
    if m:
        return f"zhihu_{m[1][:-1]}_{m[2]}"
    m = re.fullmatch(r"(?:/api/v4)?/comment_v5/comment/([0-9]+)/child_comment/?", u.path)
    return f"zhihu_comment_{m[1]}" if m else ""


def fallback_parent(p: str, key: str) -> tuple[str, ...]:
    if p == "bilibili" and (subject := bili_subject(key)):
        return (subject,)
    if p in ("xiaohongshu", "stage1st"):
        m = re.match(rf"{p}_comment_([^_]+)_", key)
        if m:
            return (("xiaohongshu_note_" if p == "xiaohongshu" else "stage1st_post_") + m[1],)
    return ()


def _facts(row, meta):
    p, k, parent, kind = row["platform"], row["platform_id"], row["parent_id"], row["record_type"]
    floor = _number(meta.get("floor") or meta.get("lou")) or None
    scope = ""
    quotes = []
    targets = [parent, *fallback_parent(p, k)] if not row["is_primary"] else []
    declared = meta.get("reference_ids")
    if not isinstance(declared, list):
        declared = []
    if p == "zhihu":
        if kind == "answer":
            if re.fullmatch(r"zhihu_question_[1-9][0-9]*", parent):
                scope = parent
            elif qid := _id(meta.get("question_id")):
                scope = "zhihu_question_" + qid
        elif kind == "comment":
            if root := _id(meta.get("reply_root_comment_id")):
                targets.append("zhihu_comment_" + root)
            targets.append(_zhihu_anchor(row["source_url"]))
    elif (p, kind) in (("nga", "post"), ("tieba", "lou")):
        scope = k
    elif p == "nga" and kind == "comment":
        if re.fullmatch(r"nga_post_[0-9]+", str(meta.get("post_id", ""))):
            scope = meta["post_id"]
        elif parent.startswith("nga_post_"):
            scope = parent
        targets.append(scope)
        quotes = [s for s in declared if isinstance(s, str) and re.fullmatch(r"nga_(?:post|comment)_[0-9]+", s)]
    elif p == "tieba" and kind in ("floor", "comment"):
        if tid := _id(meta.get("thread_id")):
            scope = "tieba_thread_" + tid
        elif parent.startswith("tieba_thread_"):
            scope = parent
        # reply_to_id is a user ID, never a comment ID.
        if kind == "comment" and (pid := _id(meta.get("floor_post_id"))):
            targets.append("tieba_post_" + pid)
        targets.append(scope)

    if p == "stage1st" and kind in ("post", "comment"):
        # The stored record identity is authoritative even if imported metadata disagrees.
        match = re.fullmatch(r"stage1st_(?:post|comment)_([0-9]+)(?:_[0-9]+)?", k)
        tid = match[1] if match else _id(meta.get("tid"))
        if tid:
            scope = f"stage1st_post_{tid}"
            # Older mobile builds used quoted PID as parent. A citation does not
            # prove that the entire post was a reply to the quoted floor.
            targets = [scope] if kind == "comment" else []
            parser = _S1Quotes(tid)
            if "findpost" in row["content"].lower():
                try:
                    parser.feed(row["content"])
                    parser.close()
                except (ValueError, AssertionError):
                    pass  # malformed archived markup cannot invalidate the rest of the batch
            quotes = [
                s
                for s in (*parser.ids, *declared, parent)
                if isinstance(s, str) and re.fullmatch(rf"stage1st_comment_{tid}_[0-9]+", s)
            ]
            if scope in declared:
                quotes.append(scope)
    targets = list(dict.fromkeys(s for s in targets if s and s != k))
    quotes = list(dict.fromkeys(s for s in quotes if s != k))
    return scope, floor, _number(meta.get("voteup_count") or meta.get("vote_good")), targets, quotes


def _summaries(rid, key, refs):
    if not isinstance(refs, list):
        return
    for entry in refs:
        if not isinstance(entry, dict) or not (aid := _id(entry.get("id"))):
            continue
        author = entry.get("author")
        if not isinstance(author, dict):
            author = {}
        created = _number(entry.get("created_time"))
        if created < 10**11:
            created *= 1000
        excerpt = extract_plain_text(str(entry.get("excerpt") or "")[:4096], "html")
        yield (
            rid,
            key,
            "zhihu_answer_" + aid,
            excerpt[:800],
            str(author.get("name") or "")[:256],
            str(author.get("id") or "")[:256],
            created,
            _number(entry.get("voteup_count")),
        )


def remove_facts(c: sqlite3.Connection, ids):
    c.executemany("INSERT OR IGNORE INTO graph_dirty SELECT platform,canonical FROM docs WHERE id=?", ids)
    c.executemany("INSERT OR IGNORE INTO graph_dirty SELECT 'zhihu',answer FROM answer_refs WHERE owner=?", ids)
    c.executemany("DELETE FROM answer_refs WHERE owner=?", ids)
    c.executemany("DELETE FROM record_edges WHERE id=?", ids)
    c.executemany("DELETE FROM topic_members WHERE id=?", ids)
    c.executemany("DELETE FROM social_nodes WHERE id=?", ids)


def index_facts(c: sqlite3.Connection, row):
    rid, p, key, kind = row["id"], row["platform"], row["platform_id"], row["record_type"]
    try:
        data = json.loads(row["extra_metadata"]) if row["extra_metadata"] else {}
    except (ValueError, RecursionError):
        data = {}
    meta = data if isinstance(data, dict) else {}
    if p in ("bilibili", "twitter"):
        scope, direct, anchor = social.social_facts(row, meta)
        floor, votes, quotes = None, _number(meta.get("like") or meta.get("voteup_count") or meta.get("like_count")), []
        targets = list(dict.fromkeys(t for t in (direct, anchor, scope) if t and t != canonical(p, key)))
        c.execute("INSERT INTO social_nodes(id,direct,anchor) VALUES(?,?,?)", (rid, direct, anchor))
    else:
        scope, floor, votes, targets, quotes = _facts(row, meta)
    c.execute(
        "INSERT INTO topic_members(id,platform,kind,scope,floor,votes) VALUES(?,?,?,?,?,?)",
        (rid, p, kind, scope, floor, votes),
    )
    c.execute("INSERT OR IGNORE INTO graph_dirty VALUES(?,?)", (p, canonical(p, key)))
    c.executemany(
        "INSERT INTO record_edges VALUES(?,?,?,?,?,?)",
        (
            (rid, p, edge, target, canonical(p, target), pos)
            for edge, entries in (("parent", targets), ("quote", quotes))
            for pos, target in enumerate(entries)
        ),
    )
    if p == "zhihu" and kind == "question":
        c.executemany(
            "INSERT OR IGNORE INTO answer_refs VALUES(?,?,?,?,?,?,?,?)", _summaries(rid, key, meta.get("answer_refs"))
        )
        c.execute("INSERT OR IGNORE INTO graph_dirty SELECT 'zhihu',answer FROM answer_refs WHERE owner=?", (rid,))


def _resolve(rows, options=None, scopes=None):
    """Iterative parent walk. Break cycles at a stable record, keeping the whole subthread."""
    keys = {}
    aliases = {}
    for rid, p, storage, norm, _, main, *_ in rows:
        keys[p, storage] = rid
        if main or (p, norm) not in aliases:
            aliases[p, norm] = rid
    parents = {}
    for rid, platform, key, norm, parent, main, *_ in rows:
        parents[rid] = None
        if main and platform != "twitter":
            continue
        choices = options.get(rid, ()) if options is not None else (parent, *fallback_parent(platform, key))
        for pid in choices:
            if not pid:
                continue
            target = keys.get((platform, pid)) or aliases.get((platform, canonical(platform, pid)))
            if not target or target == rid:
                continue
            if scopes and scopes[rid] and scopes[target] and scopes[rid] != scopes[target]:
                continue
            parents[rid] = target
            break

    roots = {}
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
            path.clear()
            step = rid
            while step != node:
                path[step] = len(path)
                step = parents[step]
        root, depth = roots.setdefault(node, (node, 0))
        for current in reversed(path):
            depth += 1
            roots[current] = root, depth
    return {rid: (root, parents[rid], depth) for rid, (root, depth) in roots.items()}


def resolve_graph(rows):
    """Existing v1.2 resolver contract for callers providing only raw rows."""
    resolved = _resolve(rows)
    for rid, _, _, _, _, _, old, par, dep in rows:
        if (old, par, dep) != resolved[rid]:
            yield (*resolved[rid], rid)


def _update_slice(c, ids):
    # Include only possible ancestors. UNION terminates cycles before Python
    # runs the same deterministic resolver for every chunk.
    marks = ",".join("?" for _ in ids)
    rows = {}
    options = defaultdict(list)
    for row in c.execute(
        f"""
        WITH RECURSIVE needed(id) AS (
          SELECT d.id FROM docs seed JOIN docs d ON d.platform=seed.platform AND d.canonical=seed.canonical
            WHERE seed.id IN ({marks})
          UNION
          SELECT d.id FROM needed n JOIN record_edges e ON e.id=n.id AND e.edge='parent'
          JOIN docs d ON d.platform=e.platform AND d.canonical=e.lookup
        )
        SELECT d.id,d.platform,d.storage,d.canonical,d.parent,d.main,d.root,d.par,d.depth,
               m.kind,m.scope,m.topic,m.branch,m.partial,e.target,
               CASE WHEN m.kind='answer' AND m.platform='zhihu' AND m.scope=''
                    THEN (SELECT min(question) FROM answer_refs WHERE answer=d.storage
                          HAVING count(distinct question)=1) END AS inferred,
               s.direct,s.anchor,t.capture_time AS captured,t.publish_time AS published
          FROM needed n JOIN docs d ON n.id=d.id JOIN topic_members m ON m.id=n.id
          LEFT JOIN social_nodes s ON s.id=n.id
          LEFT JOIN src.records t ON t.id=s.id AND s.direct IS NOT NULL
          LEFT JOIN record_edges e ON e.id=n.id AND e.edge='parent'
         ORDER BY d.id,e.pos""",
        ids,
    ):
        rid = row["id"]
        rows[rid] = row
        if row["target"]:
            options[rid].append(row["target"])
    regular = {rid: r for rid, r in rows.items() if r["direct"] is None}
    graph = _resolve(regular.values(), options, {rid: r["scope"] for rid, r in regular.items()})
    membership = {}
    for rid in sorted(regular, key=lambda k: graph[k][2]):
        row = rows[rid]
        storage, kind, p = row["storage"], row["kind"], row["platform"]
        par = graph[rid][1]
        hints = []
        if p == "zhihu" and kind == "comment":
            hints = [pid for pid in options[rid] if re.fullmatch(r"zhihu_(answer|article|pin|question)_[0-9]+", pid)]
        # A concrete capture endpoint contradicting an otherwise reachable answer
        # is not a license to join two conversations. Retain the safe fragment.
        conflict = len(hints) > 1 or (
            bool(hints)
            and par is not None
            and membership[par][1] != hints[0]
            and not membership[par][1].startswith("zhihu_comment_")
        )
        if conflict:
            par = None
            graph[rid] = (rid, None, 0)
        if par:
            graph[rid] = (graph[par][0], par, graph[par][2] + 1)
            topic, branch, partial = membership[par]
            if options[rid][0] != rows[par]["storage"] and canonical(p, options[rid][0]) != rows[par]["canonical"]:
                partial = True
        else:
            topic = branch = storage
            partial = not bool(row["main"])
            if partial and hints and not conflict:
                topic = branch = hints[0]
        if row["scope"] or row["inferred"]:
            topic = row["scope"] or row["inferred"]
            if p in ("stage1st", "nga", "tieba"):
                branch = topic
        if p == "tieba":
            if kind == "floor":
                branch = storage
            elif kind == "comment" and options[rid] and options[rid][0].startswith("tieba_post_"):
                branch = options[rid][0]
        membership[rid] = (topic, branch, int(partial))
    social_graph, social_membership, selected = social.resolve_social(
        {rid: r for rid, r in rows.items() if r["direct"] is not None}, _resolve
    )
    graph.update(social_graph)
    membership.update(social_membership)
    c.executemany(
        "UPDATE social_nodes SET chosen=?,parent=?,subject=? WHERE id=?",
        ((*selected[rid], rid) for rid in ids if rid in selected),
    )
    c.executemany(
        "UPDATE docs SET root=?,par=?,depth=? WHERE id=?",
        ((*graph[rid], rid) for rid in ids if tuple(rows[rid][6:9]) != graph[rid]),
    )
    c.executemany(
        "UPDATE topic_members SET topic=?,branch=?,partial=? WHERE id=?",
        ((*membership[rid], rid) for rid in ids if tuple(rows[rid][11:14]) != membership[rid]),
    )


def backfill_social(c: sqlite3.Connection, stopped):
    """Replay just Bilibili/X facts on upgrade. Each batch can resume after interruption."""
    cursor = c.execute("SELECT v FROM meta WHERE k='social_cursor'").fetchone()
    last = cursor[0] if cursor else 0
    while not stopped():
        batch = c.execute(
            """SELECT r.id,r.platform,r.platform_id,r.parent_id,r.record_type,r.extra_metadata
                 FROM docs d JOIN src.records r ON r.id=d.id
                 WHERE d.platform IN ('bilibili','twitter') AND d.id>? ORDER BY d.id LIMIT 400""",
            (last,),
        ).fetchall()
        with c:
            if not batch:
                c.execute("DELETE FROM meta WHERE k='social_cursor'")
                c.execute("INSERT OR REPLACE INTO meta VALUES('topology',2)")
                return True
            remove_facts(c, [(r["id"],) for r in batch])
            for row in batch:
                index_facts(c, row)
            last = batch[-1]["id"]
            c.execute("INSERT OR REPLACE INTO meta VALUES('social_cursor',?),('graph',0)", (last,))
    return False


def update_graph(c: sqlite3.Connection, stopped):
    """Collect changed descendants by reverse index. Commit dirty markers with each batch.

    Only the first build normally touches every row. Pending keys survive restart.
    Reverse-lookup of quotes is dynamic so a target's arrival never requires
    rewriting a source's archived text or traversing an unrelated topic.
    """
    c.execute("CREATE TEMP TABLE graph_work(id INTEGER PRIMARY KEY)")
    c.execute("""INSERT OR IGNORE INTO graph_work
        WITH RECURSIVE changed(platform,identity) AS (
          SELECT platform,identity FROM graph_dirty
          UNION
          SELECT d.platform,d.canonical FROM changed x
            JOIN record_edges e ON e.platform=x.platform AND e.lookup=x.identity AND e.edge='parent'
            JOIN docs d ON d.id=e.id
        )
        SELECT d.id FROM changed x JOIN docs d ON d.platform=x.platform AND d.canonical=x.identity""")
    count = c.execute("SELECT count(*) FROM graph_work").fetchone()[0]
    done = 0
    while done < count:
        if stopped():
            return False
        ids = [r[0] for r in c.execute("SELECT id FROM graph_work ORDER BY id LIMIT 800")]
        _update_slice(c, ids)
        c.execute("DELETE FROM graph_work WHERE id<=?", (ids[-1],))
        done += len(ids)
    c.execute("DELETE FROM graph_dirty")
    return True
