from __future__ import annotations

import json
import re
import sqlite3
from typing import Any


def _storage_ids_for_identity(platform: str, platform_id: str) -> list[str]:
    if platform == "twitter":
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

    related_parent: dict[str, Any] | None = None
    if parent_id:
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
        if oid:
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
            if pid == platform_id or pid in comments_by_pid:
                continue
            comments_by_pid[pid] = rd
            for sid in _storage_ids_for_identity(platform, pid):
                if sid not in visited:
                    visited.add(sid)
                    next_frontier.append(sid)
        frontier = next_frontier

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
