from __future__ import annotations

import json
import re
import sqlite3
from typing import Any


def _storage_ids_for_identity(platform: str, platform_id: str) -> list[str]:
    if platform == "twitter":
        if platform_id.startswith("twitter_status_"):
            suffix = platform_id.removeprefix("twitter_status_")
            return [f"twitter_tweet_{suffix}", f"twitter_comment_{suffix}"]
        if platform_id.startswith("twitter_tweet_"):
            suffix = platform_id.removeprefix("twitter_tweet_")
            return [platform_id, f"twitter_comment_{suffix}"]
        if platform_id.startswith("twitter_comment_"):
            suffix = platform_id.removeprefix("twitter_comment_")
            return [platform_id, f"twitter_tweet_{suffix}"]
    if platform == "coolapk":
        for prefix in ("coolapk_feed_", "coolapk_rating_", "coolapk_article_"):
            if platform_id.startswith(prefix):
                suffix = platform_id.rsplit("_", 1)[-1]
                return [f"coolapk_feed_{suffix}", f"coolapk_rating_{suffix}", f"coolapk_article_{suffix}"]
    return [platform_id]


def _canonical_identity_id(platform: str, platform_id: str) -> str:
    if platform == "twitter":
        if platform_id.startswith("twitter_tweet_"):
            return "twitter_status_" + platform_id.removeprefix("twitter_tweet_")
        if platform_id.startswith("twitter_comment_"):
            return "twitter_status_" + platform_id.removeprefix("twitter_comment_")
    if platform == "coolapk":
        for prefix in ("coolapk_feed_", "coolapk_rating_", "coolapk_article_"):
            if platform_id.startswith(prefix):
                return "coolapk_feed_" + platform_id.rsplit("_", 1)[-1]
    return platform_id


_INT = r"([1-9][0-9]{0,18})"
_B_COMMENT = re.compile(f"bilibili_comment_{_INT}_{_INT}_{_INT}")
_B_SUBJECT = re.compile(f"bilibili_(?:video_{_INT}|opus_{_INT}_{_INT})")
def _positive(value, *, signed=False):
    s = str(value or "")
    return s if re.fullmatch("[1-9][0-9]{0,24}", s) and (not signed or int(s) < 2**63) else ""


def bili_subject(key):
    match = _B_COMMENT.fullmatch(key)
    if not match or not all(_positive(n, signed=True) for n in match.groups()):
        return ""
    kind, oid, _ = match.groups()
    return f"bilibili_video_{oid}" if kind == "1" else f"bilibili_opus_{kind}_{oid}"


def bili_facts(key, parent, meta):
    if _B_SUBJECT.fullmatch(key):
        return key, "", ""
    if not (topic := bili_subject(key)):
        return "", "", ""
    prefix = key.rsplit("_", 1)[0] + "_"
    _, _, kind, oid, _ = key.split("_")
    if str(meta.get("topic_type", kind)) != kind or str(meta.get("topic_id", oid)) != oid:
        return "", "", ""

    def comment_id(value):
        suffix = _positive(value, signed=True)
        return prefix + suffix if suffix and prefix + suffix != key else ""

    root = comment_id(meta.get("root"))
    if parent and parent != topic and not (parent.startswith(prefix) and comment_id(parent[len(prefix) :])):
        return "", "", ""
    direct = parent or comment_id(meta.get("parent"))
    if not direct and not root:
        direct = topic
    return topic, direct, root


def _metadata(record):
    try:
        obj = json.loads(record["extra_metadata"] or "{}")
        return obj if isinstance(obj, dict) else {}
    except (ValueError, TypeError, RecursionError):
        return {}


def _read_x_record(rows):
    """Newest content, retaining an explicit reply edge from the other role."""
    records = sorted(rows, key=lambda r: (r["capture_time"], r["publish_time"], r["platform_id"]), reverse=True)
    result = dict(records[0])
    result["parent_id"] = next((r["parent_id"] for r in records if r["parent_id"]), "")
    meta = _metadata(result)
    if meta.get("is_retweet") is not True:
        before = dict(meta)
        for record in records[1:]:
            fallback = _metadata(record)
            for field in ("conversation_id", "in_reply_to_status_id"):
                if not _positive(meta.get(field)) and _positive(fallback.get(field)):
                    meta[field] = fallback[field]
        if meta != before:
            result["extra_metadata"] = json.dumps(meta, ensure_ascii=False, separators=(",", ":"))
        if not result["parent_id"] and (reply := _positive(meta.get("in_reply_to_status_id"))):
            result["parent_id"] = "twitter_tweet_" + reply
    return result


def record_for_identity(conn, platform, key):
    ids = _storage_ids_for_identity(platform, key) if platform == "twitter" else [key]
    rows = conn.execute(
        f"SELECT * FROM records WHERE platform=? AND platform_id IN ({','.join('?' for _ in ids)})",
        [platform, *ids],
    ).fetchall()
    if not rows:
        return None
    return _read_x_record(rows) if platform == "twitter" else dict(rows[0])


def fetch_record_with_relations(conn: sqlite3.Connection, record: dict[str, Any]) -> dict[str, Any]:
    """
    Assemble parent/related record, flat comment list, and cycle-safe nested comment tree
    covering Zhihu Q&A, Xiaohongshu notes, Stage1st threads, Tieba floors, Reddit post_id, X & generic parent_id.
    """
    platform = str(record["platform"])
    platform_id = str(record["platform_id"])
    parent_id = str(record.get("parent_id") or "")

    # Historic S1 captures stored the first cited floor in parent_id.
    # Keep the original wire payload for sync; use the thread as the detail parent.
    if platform == "stage1st" and (match := re.fullmatch(r"stage1st_comment_([0-9]+)_[0-9]+", platform_id)):
        parent_id = "stage1st_post_" + match[1]

    if platform == "bilibili" and platform_id.startswith("bilibili_comment_"):
        _, parent_id, _ = bili_facts(platform_id, parent_id, _metadata(record))

    related_parent: dict[str, Any] | None = None
    if parent_id and platform == "twitter":
        related_parent = record_for_identity(conn, platform, parent_id)
    elif parent_id:
        p_ids = _storage_ids_for_identity(platform, parent_id)
        row = conn.execute(
            f"SELECT * FROM records WHERE platform = ? AND platform_id IN ({','.join('?' for _ in p_ids)}) ORDER BY capture_time DESC LIMIT 1",
            [platform, *p_ids],
        ).fetchone()
        if row is not None:
            related_parent = dict(row)

    # Collect comments / child nodes via breadth-first traversal (cycle-safe, depth capped at 6)
    comments_by_pid: dict[str, dict[str, Any]] = {}
    root_storage_ids = set(_storage_ids_for_identity(platform, platform_id))
    frontier = list(root_storage_ids)
    visited = set(root_storage_ids)

    # Platform-specific prefix discovery using index-backed range scans on UNIQUE(platform, platform_id)
    prefix_matches: list[str] = []
    if platform == "xiaohongshu" and platform_id.startswith("xiaohongshu_note_"):
        prefix_matches.append(f"xiaohongshu_comment_{platform_id.removeprefix('xiaohongshu_note_')}_")
    elif platform == "stage1st" and platform_id.startswith("stage1st_post_"):
        prefix_matches.append(f"stage1st_comment_{platform_id.removeprefix('stage1st_post_')}_")
    elif platform == "bilibili" and platform_id.startswith("bilibili_video_"):
        oid = platform_id.removeprefix("bilibili_video_")
        if oid:
            prefix_matches.append(f"bilibili_comment_1_{oid}_")
    elif platform == "bilibili" and platform_id.startswith("bilibili_opus_"):
        oid = platform_id.removeprefix("bilibili_opus_")
        if re.fullmatch(r"[1-9][0-9]*_[1-9][0-9]*", oid):
            prefix_matches.append(f"bilibili_comment_{oid}_")
        elif oid.isdigit():
            prefix_matches.append(f"bilibili_comment_11_{oid}_")
            prefix_matches.append(f"bilibili_comment_17_{oid}_")
    elif platform == "netease" and platform_id.startswith("netease_") and not platform_id.startswith("netease_comment_"):
        parts = platform_id.split("_", 2)
        if len(parts) == 3 and parts[2]:
            prefix_matches.append(f"netease_comment_{parts[2]}_")

    for pref in prefix_matches:
        upper = pref[:-1] + chr(ord(pref[-1]) + 1)
        rows = conn.execute(
            """
            SELECT * FROM records
            WHERE platform = ? AND platform_id >= ? AND platform_id < ?
            ORDER BY publish_time ASC, capture_time ASC
            LIMIT 500
            """,
            (platform, pref, upper),
        ).fetchall()
        for r in rows:
            rd = dict(r)
            if platform == "bilibili" and not bili_facts(rd["platform_id"], rd["parent_id"], _metadata(rd))[0]:
                continue
            if rd["platform_id"] != platform_id:
                comments_by_pid[rd["platform_id"]] = rd
                visited.add(rd["platform_id"])

    # Zhihu answers belong to the question directory. Only comments and
    # their descendants count as replies to the current record.
    kind_filter = "AND record_type='comment'" if platform == "zhihu" else ""
    if platform == "stage1st" and platform_id.startswith("stage1st_comment_"):
        frontier.clear()  # Other floors quoting this one appear as backlinks, not children.
    for _ in range(5):
        if not frontier or len(comments_by_pid) >= 500:
            break
        placeholders = ",".join("?" for _ in frontier)
        rows = conn.execute(
            f"""
            SELECT * FROM records
            WHERE platform = ? AND parent_id IN ({placeholders}) {kind_filter}
            ORDER BY publish_time ASC, capture_time ASC
            LIMIT 500
            """,
            [platform, *frontier],
        ).fetchall()
        next_frontier: list[str] = []
        for r in rows:
            rd = dict(r)
            pid = rd["platform_id"]
            if pid in root_storage_ids or pid in comments_by_pid:
                continue
            if platform == "bilibili" and pid.startswith("bilibili_comment_"):
                if not bili_facts(pid, rd["parent_id"], _metadata(rd))[0]:
                    continue
                if prefix_matches and not any(pid.startswith(pref) for pref in prefix_matches):
                    continue
                if platform_id.startswith("bilibili_comment_") and pid.rsplit("_", 1)[0] != platform_id.rsplit("_", 1)[0]:
                    continue
            comments_by_pid[pid] = rd
            for sid in _storage_ids_for_identity(platform, pid):
                if sid not in visited:
                    visited.add(sid)
                    next_frontier.append(sid)
        frontier = next_frontier

    if platform == "twitter" and comments_by_pid:
        # Refresh the body even when it was subsequently captured as a main
        # tweet, without discarding the edge used for the original traversal.
        identities = {_canonical_identity_id(platform, pid) for pid in comments_by_pid}
        aliases = [pid for key in identities for pid in _storage_ids_for_identity(platform, key)]
        groups = {}
        for i in range(0, len(aliases), 400):
            chunk = aliases[i:i + 400]
            for row in conn.execute(
                f"SELECT * FROM records WHERE platform=? AND platform_id IN ({','.join('?' for _ in chunk)})",
                [platform, *chunk],
            ):
                groups.setdefault(_canonical_identity_id(platform, row["platform_id"]), []).append(row)
        comments_by_pid = {
            item["platform_id"]: item
            for item in sorted(map(_read_x_record, groups.values()), key=lambda r: (r["publish_time"], r["capture_time"], r["id"]))
        }

    # Reddit post_id attribution for disconnected comment branches
    if platform == "reddit" and record.get("record_type") == "post" and len(comments_by_pid) < 500:
        rows = conn.execute(
            "SELECT * FROM records WHERE platform = 'reddit' AND record_type = 'comment' AND extra_metadata LIKE ? ORDER BY publish_time ASC LIMIT 400",
            (f'%{platform_id.removeprefix("reddit_post_")}%',),
        ).fetchall()
        for r in rows:
            rd = dict(r)
            try:
                meta = json.loads(rd.get("extra_metadata") or "{}")
            except Exception:
                meta = {}
            post_id = str(meta.get("post_id") or "")
            if post_id and (post_id == platform_id or f"reddit_post_{post_id}" == platform_id):
                comments_by_pid.setdefault(rd["platform_id"], rd)

    # Build cycle-safe tree
    nodes: dict[str, dict[str, Any]] = {}
    for pid, item in comments_by_pid.items():
        nodes[pid] = {**item, "children": []}

    roots: list[dict[str, Any]] = []
    for pid, node in nodes.items():
        par = "" if platform=="stage1st" else str(node.get("parent_id") or "")
        parent_node = None
        if par and par not in root_storage_ids:
            for cand in _storage_ids_for_identity(platform, par):
                if cand in nodes and cand != pid:
                    parent_node = nodes[cand]
                    break
        if parent_node is not None:
            # Guard against arbitrary cycles (including indirect loops and storage-ID aliases)
            cursor: dict[str, Any] | None = parent_node
            seen_chain: set[str] = {pid}
            is_cycle = False
            hops = 0
            while cursor is not None and hops < 32:
                cid = str(cursor["platform_id"])
                if cid in seen_chain:
                    is_cycle = True
                    break
                seen_chain.add(cid)
                c_par = str(cursor.get("parent_id") or "")
                next_node = None
                if c_par and c_par not in root_storage_ids:
                    for cand in _storage_ids_for_identity(platform, c_par):
                        if cand in nodes and cand != cid:
                            next_node = nodes[cand]
                            break
                cursor = next_node
                hops += 1
            if not is_cycle and hops < 32:
                parent_node["children"].append(node)
                continue
        roots.append(node)

    # Snapshots for this content identity
    identity_id = _canonical_identity_id(platform, platform_id)
    snaps = [
        dict(s)
        for s in conn.execute(
            """
            SELECT id, snap_key, platform, identity_id, capture_time, legacy, record_json, created_at
            FROM snapshots
            WHERE platform = ? AND (identity_id = ? OR identity_id = ?)
            ORDER BY capture_time DESC, id DESC
            LIMIT 50
            """,
            (platform, identity_id, platform_id),
        ).fetchall()
    ]

    return {
        "related_parent": related_parent,
        "comments_flat": list(comments_by_pid.values()),
        "comment_tree": roots,
        "snapshots": snaps,
    }
