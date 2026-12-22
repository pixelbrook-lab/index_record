"""Per-record capture history. A partial page is never a list of removals.

The phone's snapshots remain authoritative and append-only. We retain a small
fallback when an import or a sync without a matching snapshot displaces a body.
Only the requested identity is read; no scan of the legacy archive at startup.
"""

from __future__ import annotations

import hashlib
import heapq
import json
import sqlite3
from typing import Any

from app.db.archive_identity import read_identity
from app.security import ALLOWED_MEDIA_EXTS, SHA256_HEX_RE
from app.services.content_render import (
    extract_image_urls,
    extract_plain_text,
    url_match_candidates,
)
from app.services.discussion_index import _facts
from app.services.relations import _canonical_identity_id, _storage_ids_for_identity

SCHEMA = """
CREATE TABLE IF NOT EXISTS history_frames (
    record_id INTEGER NOT NULL REFERENCES records(id) ON DELETE CASCADE,
    captured_at INTEGER NOT NULL,
    digest BLOB NOT NULL,
    payload TEXT NOT NULL,
    PRIMARY KEY(record_id,captured_at,digest)
) WITHOUT ROWID;
-- Pins reference file bytes, not the URL's mutable current mapping. The archive
-- stores one file per hash. An empty hash can be filled only once.
CREATE TABLE IF NOT EXISTS history_images (
    record_id INTEGER NOT NULL REFERENCES records(id) ON DELETE CASCADE,
    captured_at INTEGER NOT NULL,
    media_id INTEGER NOT NULL,
    sha256 TEXT NOT NULL DEFAULT '',
    ext TEXT NOT NULL DEFAULT '',
    PRIMARY KEY(record_id,captured_at,media_id)
) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS idx_history_pending ON history_images(media_id) WHERE sha256='';
-- A pending URL stops being evidence once its link disappears. Only drop
-- the empty reservation; captured URLs, frames and stored hashes survive.
CREATE TRIGGER IF NOT EXISTS history_detached AFTER DELETE ON record_media BEGIN
    DELETE FROM history_images WHERE record_id=OLD.record_id AND media_id=OLD.media_id AND sha256='';
END;
-- Freeze pre-upgrade links before a relay or a retry replaces their bytes.
CREATE TRIGGER IF NOT EXISTS history_freeze BEFORE UPDATE OF sha256,ext,status ON media_map
WHEN OLD.status='DONE' AND OLD.sha256!=''
 AND (OLD.sha256!=NEW.sha256 OR OLD.ext!=NEW.ext OR NEW.status!='DONE') BEGIN
    INSERT OR IGNORE INTO history_images(record_id,captured_at,media_id,sha256,ext)
    SELECT r.id,r.capture_time,OLD.id,OLD.sha256,OLD.ext
    FROM record_media rm JOIN records r ON r.id=rm.record_id WHERE rm.media_id=OLD.id;
END;
CREATE TRIGGER IF NOT EXISTS history_received AFTER UPDATE OF sha256,ext,status ON media_map
WHEN NEW.status='DONE' AND NEW.sha256!='' AND (OLD.status!='DONE' OR OLD.sha256='') BEGIN
    UPDATE history_images SET sha256=NEW.sha256,ext=NEW.ext
    WHERE media_id=NEW.id AND sha256='' AND EXISTS (
        SELECT 1 FROM record_media rm
        WHERE rm.record_id=history_images.record_id AND rm.media_id=NEW.id
    );
END;
-- media_id is URL-based. Neither OCR nor a vector keyed by the same ID
-- belongs to replacement bytes. Keep detached files out of both queues.
CREATE TRIGGER IF NOT EXISTS history_replaced AFTER UPDATE OF sha256 ON media_map
WHEN OLD.sha256!='' AND NEW.sha256!='' AND NEW.sha256!=OLD.sha256 BEGIN
    UPDATE media_map SET ocr_text='',
        ocr_status=CASE WHEN NEW.ocr_status='SKIPPED' OR NOT EXISTS
            (SELECT 1 FROM record_media WHERE media_id=NEW.id) THEN 'SKIPPED' ELSE 'PENDING' END,
        vision_status=CASE WHEN NEW.vision_status='SKIPPED' OR NOT EXISTS
            (SELECT 1 FROM record_media WHERE media_id=NEW.id) THEN 'SKIPPED' ELSE 'PENDING' END
    WHERE id=NEW.id;
END;
"""

_NOTICE = ("deleted", "unavailable")
_S1_NOTICE = "提示: <em>作者被禁止或删除 内容自动屏蔽</em>"
_BODY_FIELDS = (
    "images",
    "title_image",
    "message_cover",
    "cover",
    "cover_url",
    "thumbnail",
    "reference_ids",
    "floor",
    "lou",
    "pid",
    "zhihu_body",
)


def _dict(value: Any) -> dict:
    if isinstance(value, dict):
        return value
    try:
        obj = json.loads(value) if value else None
    except (ValueError, TypeError, RecursionError):
        return {}
    return obj if isinstance(obj, dict) else {}


def _number(value: Any) -> int:
    try:
        return int(value) if not isinstance(value, bool) else 0
    except (TypeError, ValueError, OverflowError):
        return 0


def _notice(platform: str, body: str, meta: dict) -> str | None:
    marker = meta.get("archive_visibility")
    if marker in _NOTICE:
        return marker
    if platform == "stage1st" and (body.strip() == _S1_NOTICE or (meta.get("banned") is True and not body.strip())):
        return "unavailable"
    return None


def visibility(platform: str, content: str, extra_metadata: str | dict) -> str:
    """The same structural marker policy for history, summaries and MCP reads."""
    return _notice(platform, content or "", _dict(extra_metadata)) or "visible"


def _body_time(row: dict, meta: dict, hidden: str | None) -> int:
    timestamp = row["capture_time"]
    if not hidden:
        return timestamp
    saved = _number(meta.get("archive_body_time"))
    return saved if 0 < saved <= timestamp else 0


def normalize_notice(rec: dict) -> None:
    """Never promote an unavailable-page message to the searchable body."""
    if rec["platform"] != "stage1st" and "archive_visibility" not in rec["extra_metadata"]:
        return
    meta = _dict(rec["extra_metadata"])
    hidden = _notice(rec["platform"], rec["content"], meta)
    if not hidden:
        return
    meta["archive_visibility"] = hidden
    if not _body_time(rec, meta, hidden):
        meta.pop("archive_body_time", None)
        for field in _BODY_FIELDS:
            if field not in ("pid", "floor", "lou"):
                meta.pop(field, None)
        rec.update(content="", plain_text="", image_urls=[], image_count=0)
    rec["extra_metadata"] = json.dumps(meta, ensure_ascii=False)


def _use_body_fields(meta: dict, source: dict) -> None:
    for key in _BODY_FIELDS:
        if key in source:
            meta[key] = source[key]
        else:
            meta.pop(key, None)


def retained_body(newest: dict, other: dict, merged_metadata: str) -> tuple[dict | None, str]:
    """Keep separate clocks for the latest source status and last readable content.

    A late delivery can fill a gap behind a deletion marker but must not clear
    it. Only a subsequent visible observation can do that. Text length is not
    evidence of deletion: even a one-character edit can be legitimate.
    """
    blank_forum_post = (
        newest["platform"] in ("stage1st", "nga", "tieba")
        and not newest["content"].strip()
        and not newest["image_count"]
        and (other["content"].strip() or other["image_count"])
    )
    if not blank_forum_post and newest["platform"] != "stage1st" and "archive_visibility" not in merged_metadata:
        return None, merged_metadata
    head, tail = (_dict(s["extra_metadata"]) for s in (newest, other))
    status = _notice(newest["platform"], newest["content"], head)
    previous = _notice(other["platform"], other["content"], tail)
    if not (status or previous):
        if blank_forum_post:
            meta = _dict(merged_metadata)
            _use_body_fields(meta, tail)
            return other, json.dumps(meta, ensure_ascii=False)
        return None, merged_metadata
    meta = _dict(merged_metadata)
    if not status and (newest["content"].strip() or newest.get("image_count")):
        meta.pop("archive_visibility", None)
        meta.pop("archive_body_time", None)
        # A restored shorter message may no longer contain the earlier
        # attachment list or a quoted floor.
        for field in _BODY_FIELDS:
            if field not in head and field not in ("pid", "floor", "lou"):
                meta.pop(field, None)
        return None, json.dumps(meta, ensure_ascii=False)
    meta["archive_visibility"] = status or previous
    meta.pop("archive_body_time", None)
    candidates = [
        (_body_time(row, extra, flag), row, extra)
        for row, extra, flag in ((newest, head, status), (other, tail, previous))
        if row["content"].strip() or row.get("image_count")
    ]
    stamp, readable, source = max(candidates, key=lambda item: item[0], default=(0, newest, head))
    if stamp:
        meta["archive_body_time"] = stamp
        _use_body_fields(meta, source)
    else:
        readable = dict(newest, content="")
    return readable, json.dumps(meta, ensure_ascii=False)


def pin_images(conn: sqlite3.Connection, rid: int, timestamp: int, metadata: str) -> None:
    """Store immutable links as part of the same single-writer transaction."""
    # A phone's first upload can already be a retained body followed by a
    # notice. The files belong to that earlier readable observation.
    if "archive_body_time" in metadata:
        meta = _dict(metadata)
        saved = _number(meta.get("archive_body_time"))
        if meta.get("archive_visibility") in _NOTICE and 0 < saved <= timestamp:
            timestamp = saved
    conn.execute(
        """INSERT OR IGNORE INTO history_images(record_id,captured_at,media_id,sha256,ext)
           SELECT ?,?,m.id,CASE WHEN m.status='DONE' THEN m.sha256 ELSE '' END,m.ext
           FROM record_media rm JOIN media_map m ON m.id=rm.media_id WHERE rm.record_id=?""",
        (rid, timestamp, rid),
    )


def _frame(row: dict) -> dict:
    meta = _dict(row["extra_metadata"])
    status = _notice(row["platform"], row["content"], meta)
    number = _number(meta.get("floor") or meta.get("lou"))
    floor = number if 0 < number < 2**31 else None
    refs: list[str] = []
    if row["platform"] in ("stage1st", "nga"):
        refs = _facts(row, meta)[-1]
    images = row.get("image_urls")
    if images is None:
        images = extract_image_urls(row["content"], row["content_format"], row["extra_metadata"])
    body = row.get("plain_text")
    if body is None:
        body = extract_plain_text(row["content"], row["content_format"])
    return {
        "status": status or ("visible" if body or images or row["title"] else "unknown"),
        "title": row["title"],
        "body": body,
        "floor": floor,
        "references": refs,
        "urls": images,
        "bodyTime": _body_time(row, meta, status) if status else 0,
    }


def remember(conn: sqlite3.Connection, rid: int, rec: dict) -> None:
    """Keep versions arriving without snapshots and older records superseded by sync."""
    frame = _frame(rec)
    platform, stored, stamp = rec["platform"], rec["platform_id"], rec["capture_time"]
    key = _canonical_identity_id(platform, stored)
    # No second body copy for a routine sync or a revisit. Presence alone
    # is insufficient: a snapshot can be a preview of the merged record.
    for (raw,) in conn.execute(
        """SELECT record_json FROM snapshots WHERE platform=?
           AND identity_id IN (?,?) AND capture_time=? LIMIT 4""",
        (platform, key, stored, stamp),
    ):
        if _snapshot(raw, platform, key, stamp) == frame:
            return
    payload = json.dumps(frame, ensure_ascii=False, separators=(",", ":"))
    conn.execute(
        """INSERT OR IGNORE INTO history_frames(record_id, captured_at, digest, payload)
           VALUES(?,?,?,?)""",
        (rid, rec["capture_time"], hashlib.sha256(payload.encode()).digest(), payload),
    )


def _snapshot(raw: str, platform: str, key: str, timestamp: int, memo: dict | None = None) -> dict | None:
    try:
        return _decode_snapshot(raw, platform, key, timestamp, memo)
    except (ValueError, TypeError, KeyError, AttributeError, OverflowError, RecursionError):
        return None


def _decode_snapshot(raw: str, platform: str, key: str, timestamp: int, memo: dict | None) -> dict | None:
    data = _dict(raw)
    if not data or data.get("platform", platform) != platform:
        return None
    stored = str(data.get("platformId") or data.get("platform_id") or key)
    if _canonical_identity_id(platform, stored) != key:
        return None
    kind = str(data.get("recordType") or data.get("record_type") or "")
    if not kind and platform == "stage1st":
        kind = "comment" if stored.startswith("stage1st_comment_") else "post"
    meta = data.get("extraMetadata") or data.get("extra_metadata") or "{}"
    if not isinstance(meta, str):
        meta = json.dumps(meta)
    row = {
        "platform": platform,
        "platform_id": stored,
        "record_type": kind,
        "title": str(data.get("title") or ""),
        "content": str(data.get("content") or ""),
        "content_format": str(data.get("contentFormat") or data.get("content_format") or "plain_text"),
        "extra_metadata": meta,
        "parent_id": str(data.get("parentId") or data.get("parent_id") or ""),
        "is_primary": kind not in ("comment", "floor"),
    }
    # Many captures can share the same HTML. Cache only within this single
    # request and never cache the time-specific file bindings or status clock.
    cacheable = memo is not None and "archive_body_time" not in meta
    if cacheable:
        cache_key = tuple(row.values())
        if cache_key in memo:
            return memo[cache_key]
    row["capture_time"] = timestamp
    frame = _frame(row)
    if cacheable and len(memo) < 24:
        memo[cache_key] = frame
    return frame


def _evidence(conn, ids: list[int], frames: list[tuple[int, dict]]) -> dict:
    """Batch the immutable lookups; only current same-capture links may fill a legacy gap."""
    moments = sorted({f["bodyTime"] or t for t, f in frames if f["urls"]})
    found: dict[int, dict] = {}
    if not moments or not ids:
        return found
    placeholders = ",".join("?" for _ in moments)
    for rid in ids:
        for stamp, url, sha, ext in conn.execute(
            f"""SELECT p.captured_at,m.url,p.sha256,p.ext FROM history_images p
                JOIN media_map m ON m.id=p.media_id
                WHERE p.record_id=? AND p.captured_at IN ({placeholders})
                UNION ALL
                SELECT r.capture_time,m.url,CASE WHEN m.status='DONE' THEN m.sha256 ELSE '' END,m.ext
                FROM records r JOIN record_media rm ON r.id=rm.record_id
                JOIN media_map m ON m.id=rm.media_id
                WHERE r.id=? AND r.capture_time IN ({placeholders})""",
            (rid, *moments, rid, *moments),
        ):
            found.setdefault(stamp, {}).setdefault(url, (sha, ext))
    return found


def _attachments(links: dict, urls: list[str]) -> list[dict]:
    """A matching URL alone does not prove that the original bytes are still available."""
    result = []
    for pos, url in enumerate(urls):
        matched = links.get(url) or next((links[k] for k in url_match_candidates(url) if k in links), None)
        sha, ext = matched or ("", "")
        ok = SHA256_HEX_RE.fullmatch(sha) and ext in ALLOWED_MEDIA_EXTS
        result.append(
            {
                "position": pos,
                "sha256": sha if ok else None,
                "ext": ext if ok else None,
                "state": "stored" if ok else "missing" if matched else "unverified",
            }
        )
    return result


def read_history(
    conn: sqlite3.Connection,
    platform: str,
    platform_id: str,
    *,
    version: int | None = None,
    page: int = 0,
    size: int = 20,
    include_images: bool = False,
) -> dict | None:
    """Read a single identity inside the caller's read transaction, including legacy snapshots.

    Handles are scoped to the archive lineage, platform and canonical identity.
    A late import or a regenerated library index cannot move a handle to a different
    document. File keys never leave this function in the text-only projection.
    """
    identity = read_identity(conn)
    key = _canonical_identity_id(platform, platform_id)
    aliases = list(dict.fromkeys([key, *_storage_ids_for_identity(platform, platform_id)]))
    placeholders = ",".join("?" for _ in aliases)
    params = [platform, *aliases]
    records = [
        dict(r)
        for r in conn.execute(
            f"""SELECT * FROM records WHERE platform=? AND platform_id IN ({placeholders})
            ORDER BY capture_time DESC,id DESC""",
            params,
        )
    ]
    record_ids = [r["id"] for r in records]
    evidence = {}
    versions: dict[int, dict] = {}
    samples = set()
    event_status = "unknown"
    observed = -1
    complete = True
    # An unexpectedly large history should not let a single tool call monopolize
    # a 4 GiB server. Report truncation explicitly; the source rows remain intact.
    budget = 32 * 1024 * 1024
    max_events = 4096

    def add(stamp: int, frame: dict) -> None:
        nonlocal observed, event_status
        status = frame["status"]
        if stamp > observed:
            observed, event_status = stamp, status
        if status in _NOTICE:
            if frame.get("bodyTime") and (frame["body"] or frame["urls"]):
                add(frame["bodyTime"], dict(frame, status="visible", bodyTime=0))
            # A notice is an event, not another readable copy of the last body.
            frame = dict(frame, body="", urls=[], references=[], title="")
        images = _attachments(evidence.get(stamp, {}), frame["urls"])
        fields = (
            identity["archiveId"],
            platform,
            key,
            status,
            frame["title"],
            frame["body"],
            frame["floor"],
            frame["references"],
            frame["urls"],
            [i["sha256"] for i in images],
        )
        raw = json.dumps(fields, ensure_ascii=False, separators=(",", ":")).encode("utf8", "replace")
        # Nonzero and representable exactly by both a Kotlin Long and a JS Number.
        handle = int(hashlib.sha256(raw).hexdigest()[:13], 16) + 1
        if (stamp, handle) in samples:
            return
        samples.add((stamp, handle))
        if handle in versions:
            current = versions[handle]
            current["lastSeenAt"] = max(stamp, current["lastSeenAt"])
            current["capturedAt"] = min(stamp, current["capturedAt"])
            current["observations"] += 1
            return
        item = {
            "version": handle,
            "status": status,
            "capturedAt": stamp,
            "lastSeenAt": stamp,
            "observations": 1,
            "title": frame["title"][:500],
            "preview": frame["body"][:240],
            "floor": frame["floor"],
            "references": frame["references"][:100],
            "imageCount": len(images),
            "storedCount": sum(i["state"] == "stored" for i in images),
        }
        if handle == version:
            item["body"] = frame["body"]
            if include_images:
                item["images"] = images
        versions[handle] = item

    batch = [(record["capture_time"], _frame(record)) for record in records]
    memo = {}

    def flush():
        nonlocal evidence
        evidence = _evidence(conn, record_ids, batch)
        for when, event in batch:
            add(when, event)
        batch.clear()

    # Stream each index independently. Sorting all matching JSON blobs in a
    # temporary table is especially expensive for X identities with two roles.
    streams = [
        conn.execute(
            """SELECT captured_at,payload,0 FROM history_frames WHERE record_id=?
               ORDER BY captured_at DESC LIMIT ?""",
            (rid, max_events + 1),
        )
        for rid in record_ids
    ] + [
        conn.execute(
            """SELECT capture_time,record_json,1 FROM snapshots WHERE platform=? AND identity_id=?
               ORDER BY capture_time DESC LIMIT ?""",
            (platform, alias, max_events + 1),
        )
        for alias in aliases
    ]
    for stamp, payload, is_snapshot in heapq.merge(*streams, key=lambda row: row[0], reverse=True):
        budget -= len(payload.encode("utf8"))
        max_events -= 1
        if budget < 0 or max_events < 0:
            complete = False
            break
        frame = _snapshot(payload, platform, key, stamp, memo) if is_snapshot else _dict(payload)
        if not frame:
            complete = False
            continue
        batch.append((stamp, frame))
        if len(batch) >= 128:
            flush()
    if batch:
        flush()

    if not versions or (version is not None and version not in versions):
        return None
    ordered = sorted(versions.values(), key=lambda x: x["lastSeenAt"], reverse=True)
    items = [versions[version]] if version is not None else ordered[page * size : (page + 1) * size]
    return {
        **identity,
        "platform": platform,
        "platformId": platform_id,
        "status": event_status,
        "observedAt": observed,
        "complete": complete,
        "page": page,
        "size": size,
        "total": len(ordered),
        "items": items,
        "lastReadableVersion": next((v["version"] for v in ordered if v["status"] == "visible"), None),
    }
