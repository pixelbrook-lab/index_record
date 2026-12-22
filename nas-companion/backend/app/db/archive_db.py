from __future__ import annotations

import asyncio
import concurrent.futures
import hashlib
import json
import os
import queue
import sqlite3
import threading
import time
import weakref
from collections.abc import Callable
from datetime import UTC, datetime
from pathlib import Path
from typing import Any, TypeVar

from app.db.archive_identity import ArchiveGuard, guard_write, install_identity, read_identity
from app.services import archive_history
from app.services.reading_flags import apply_flags, roles
from app.services.content_render import (
    KNOWN_CONTENT_FORMATS,
    extract_image_urls,
    extract_plain_text,
    is_primary_record,
    is_s1_emoticon_url,
    url_match_candidates,
)
from app.services.relations import _storage_ids_for_identity

T = TypeVar("T")

KNOWN_RECORD_WIRE_KEYS = frozenset(
    {
        "version",
        "id",
        "platform",
        "recordType",
        "record_type",
        "sourceApp",
        "source_app",
        "platformId",
        "platform_id",
        "title",
        "content",
        "authorId",
        "author_id",
        "authorName",
        "author_name",
        "authorAvatar",
        "author_avatar",
        "sourceUrl",
        "source_url",
        "parentId",
        "parent_id",
        "publishTime",
        "publish_time",
        "captureTime",
        "capture_time",
        "extraMetadata",
        "extra_metadata",
        "contentFormat",
        "content_format",
    }
)

KNOWN_SNAPSHOT_WIRE_KEYS = frozenset(
    {
        "version",
        "id",
        "key",
        "platform",
        "identityId",
        "identity_id",
        "captureTime",
        "capture_time",
        "legacy",
        "recordJson",
        "record_json",
    }
)


def _now_ms() -> int:
    return int(time.time() * 1000)


def _sha256_str(value: str) -> str:
    return hashlib.sha256(value.encode("utf-8")).hexdigest()


def _configure_conn(conn: sqlite3.Connection) -> sqlite3.Connection:
    conn.row_factory = sqlite3.Row
    conn.execute("PRAGMA journal_mode=WAL;")
    conn.execute("PRAGMA busy_timeout=10000;")
    conn.execute("PRAGMA synchronous=NORMAL;")
    conn.execute("PRAGMA foreign_keys=ON;")
    conn.execute("PRAGMA temp_store=MEMORY;")
    return conn


SCHEMA_SQL = """
CREATE TABLE IF NOT EXISTS records (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    platform TEXT NOT NULL,
    platform_id TEXT NOT NULL,
    record_type TEXT NOT NULL DEFAULT '',
    source_app TEXT,
    title TEXT NOT NULL DEFAULT '',
    content TEXT NOT NULL DEFAULT '',
    content_format TEXT NOT NULL DEFAULT 'plain_text',
    author_id TEXT NOT NULL DEFAULT '',
    author_name TEXT NOT NULL DEFAULT '',
    author_avatar TEXT NOT NULL DEFAULT '',
    source_url TEXT NOT NULL DEFAULT '',
    parent_id TEXT NOT NULL DEFAULT '',
    publish_time INTEGER NOT NULL DEFAULT 0,
    capture_time INTEGER NOT NULL DEFAULT 0,
    extra_metadata TEXT NOT NULL DEFAULT '{}',
    extra_fields_json TEXT NOT NULL DEFAULT '{}',
    plain_text TEXT NOT NULL DEFAULT '',
    image_count INTEGER NOT NULL DEFAULT 0,
    is_primary INTEGER NOT NULL DEFAULT 1,
    is_starred INTEGER NOT NULL DEFAULT 0,
    tags_json TEXT NOT NULL DEFAULT '[]',
    client_record_id INTEGER NOT NULL DEFAULT 0,
    created_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL,
    UNIQUE(platform, platform_id)
);

CREATE INDEX IF NOT EXISTS idx_records_capture_time ON records(capture_time DESC);
CREATE INDEX IF NOT EXISTS idx_records_publish_time ON records(publish_time DESC, id DESC);
CREATE INDEX IF NOT EXISTS idx_records_platform_capture ON records(platform, capture_time DESC);
CREATE INDEX IF NOT EXISTS idx_records_facet ON records(platform,record_type);
CREATE INDEX IF NOT EXISTS idx_records_parent ON records(platform, parent_id);
CREATE INDEX IF NOT EXISTS idx_records_primary_capture ON records(is_primary, capture_time DESC);
CREATE INDEX IF NOT EXISTS idx_records_starred ON records(is_starred, capture_time DESC);
CREATE INDEX IF NOT EXISTS idx_records_tagged ON records(id) WHERE tags_json!='[]';
CREATE INDEX IF NOT EXISTS idx_records_author_capture ON records(author_name, capture_time DESC);
CREATE INDEX IF NOT EXISTS idx_records_images_capture ON records(image_count DESC, capture_time DESC);

-- One position per discussion in this archive, shared by the reader's devices.
-- A target may be read offline before its content has been uploaded.
CREATE TABLE IF NOT EXISTS reading_progress (
    platform TEXT NOT NULL,
    topic_id TEXT NOT NULL,
    platform_id TEXT NOT NULL,
    floor INTEGER,
    opened_at INTEGER NOT NULL,
    seen_through INTEGER NOT NULL,
    PRIMARY KEY(platform, topic_id)
) WITHOUT ROWID;
CREATE INDEX IF NOT EXISTS idx_reading_recent ON reading_progress(opened_at DESC);

-- The existing star and tag values stay on records. Independent clocks keep
-- a queued mobile edit from undoing a newer edit of the same field on the web.
CREATE TABLE IF NOT EXISTS reading_marks (
    record_id INTEGER PRIMARY KEY REFERENCES records(id) ON DELETE CASCADE,
    later INTEGER NOT NULL DEFAULT 0,
    later_at INTEGER NOT NULL DEFAULT 0,
    starred_at INTEGER NOT NULL DEFAULT 0,
    tags_at INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS idx_reading_later ON reading_marks(later, later_at DESC);

CREATE TABLE IF NOT EXISTS snapshots (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    snap_key TEXT NOT NULL UNIQUE,
    platform TEXT NOT NULL,
    identity_id TEXT NOT NULL,
    capture_time INTEGER NOT NULL DEFAULT 0,
    legacy INTEGER NOT NULL DEFAULT 0,
    record_json TEXT NOT NULL,
    extra_fields_json TEXT NOT NULL DEFAULT '{}',
    created_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_snapshots_identity ON snapshots(platform, identity_id, capture_time DESC);

CREATE TABLE IF NOT EXISTS media_map (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    url TEXT NOT NULL UNIQUE,
    url_hash TEXT NOT NULL,
    sha256 TEXT NOT NULL DEFAULT '',
    ext TEXT NOT NULL DEFAULT '',
    mime_type TEXT NOT NULL DEFAULT '',
    byte_size INTEGER NOT NULL DEFAULT 0,
    width INTEGER NOT NULL DEFAULT 0,
    height INTEGER NOT NULL DEFAULT 0,
    thumb_ready INTEGER NOT NULL DEFAULT 0,
    status TEXT NOT NULL DEFAULT 'PENDING',
    ocr_status TEXT NOT NULL DEFAULT 'PENDING',
    ocr_text TEXT NOT NULL DEFAULT '',
    vision_status TEXT NOT NULL DEFAULT 'PENDING',
    retry_count INTEGER NOT NULL DEFAULT 0,
    next_retry_at INTEGER NOT NULL DEFAULT 0,
    last_error TEXT NOT NULL DEFAULT '',
    created_at INTEGER NOT NULL,
    updated_at INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_media_status ON media_map(status, next_retry_at);
CREATE INDEX IF NOT EXISTS idx_media_ocr_status ON media_map(ocr_status);
CREATE INDEX IF NOT EXISTS idx_media_vision_status ON media_map(vision_status);
CREATE INDEX IF NOT EXISTS idx_media_sha256 ON media_map(sha256);

CREATE TABLE IF NOT EXISTS record_media (
    record_id INTEGER NOT NULL,
    media_id INTEGER NOT NULL,
    position INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY(record_id, media_id),
    FOREIGN KEY(record_id) REFERENCES records(id) ON DELETE CASCADE,
    FOREIGN KEY(media_id) REFERENCES media_map(id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_record_media_media ON record_media(media_id);

CREATE TABLE IF NOT EXISTS vector_status (
    record_id INTEGER PRIMARY KEY,
    text_fingerprint TEXT NOT NULL DEFAULT '',
    status TEXT NOT NULL DEFAULT 'PENDING',
    chunk_count INTEGER NOT NULL DEFAULT 0,
    last_error TEXT NOT NULL DEFAULT '',
    updated_at INTEGER NOT NULL DEFAULT 0,
    FOREIGN KEY(record_id) REFERENCES records(id) ON DELETE CASCADE
);

CREATE INDEX IF NOT EXISTS idx_vector_status_state ON vector_status(status);

CREATE TABLE IF NOT EXISTS photo_prints (
    sha256 TEXT PRIMARY KEY, hash TEXT NOT NULL
);
CREATE TABLE IF NOT EXISTS smart_folders (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    name TEXT NOT NULL UNIQUE,
    filters TEXT NOT NULL,
    created_at INTEGER NOT NULL
);

-- Last edit per record. Monotonic IDs avoid dropping simultaneous edits during indexing.
CREATE TABLE IF NOT EXISTS library_edits (
    seq INTEGER PRIMARY KEY AUTOINCREMENT,
    record_id INTEGER UNIQUE NOT NULL
);
CREATE TRIGGER IF NOT EXISTS library_edit AFTER UPDATE OF platform, platform_id, record_type,
    title, content, parent_id, is_primary, source_url, extra_metadata ON records BEGIN
    DELETE FROM library_edits WHERE record_id=NEW.id;
    INSERT INTO library_edits(record_id) VALUES(NEW.id);
END;
CREATE TRIGGER IF NOT EXISTS library_delete AFTER DELETE ON records BEGIN
    DELETE FROM library_edits WHERE record_id=OLD.id;
    INSERT INTO library_edits(record_id) VALUES(OLD.id);
END;

CREATE TABLE IF NOT EXISTS sync_audit (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    device_name TEXT NOT NULL DEFAULT '',
    protocol_version INTEGER NOT NULL DEFAULT 1,
    records_received INTEGER NOT NULL DEFAULT 0,
    records_inserted INTEGER NOT NULL DEFAULT 0,
    records_merged INTEGER NOT NULL DEFAULT 0,
    snapshots_inserted INTEGER NOT NULL DEFAULT 0,
    created_at INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS sessions (
    token_hash TEXT PRIMARY KEY,
    created_at INTEGER NOT NULL,
    expires_at INTEGER NOT NULL,
    last_seen_at INTEGER NOT NULL,
    user_agent TEXT NOT NULL DEFAULT '',
    ip TEXT NOT NULL DEFAULT ''
);

CREATE TABLE IF NOT EXISTS api_tokens (
    id INTEGER PRIMARY KEY AUTOINCREMENT,
    name TEXT NOT NULL,
    token_prefix TEXT NOT NULL,
    token_hash TEXT NOT NULL UNIQUE,
    created_at INTEGER NOT NULL,
    last_used_at INTEGER NOT NULL DEFAULT 0,
    revoked_at INTEGER NOT NULL DEFAULT 0
);
"""


def content_digest(kind: str, *fields: str | int) -> str:
    """Wire v1. Length-prefix UTF-8 fields to preserve newlines, NULs and field boundaries."""
    digest = hashlib.sha256()
    for value in (kind, *fields):
        raw = str(value).encode("utf-8")
        digest.update(len(raw).to_bytes(4, "big"))
        digest.update(raw)
    return digest.hexdigest()


def _normalize_record_payload(raw: dict[str, Any]) -> dict[str, Any]:
    platform = str(raw.get("platform") or "").strip()
    platform_id = str(raw.get("platformId") if raw.get("platformId") is not None else raw.get("platform_id") or "").strip()
    if not platform or not platform_id:
        raise ValueError("记录缺少必需字段 platform 或 platformId")

    record_type = str(raw.get("recordType") if raw.get("recordType") is not None else raw.get("record_type") or "").strip()
    source_app = raw.get("sourceApp") if "sourceApp" in raw else raw.get("source_app")
    if source_app is not None:
        source_app = str(source_app)
    title = str(raw.get("title") or "")
    content = str(raw.get("content") or "")
    author_id = str(raw.get("authorId") if raw.get("authorId") is not None else raw.get("author_id") or "")
    author_name = str(raw.get("authorName") if raw.get("authorName") is not None else raw.get("author_name") or "")
    author_avatar = str(raw.get("authorAvatar") if raw.get("authorAvatar") is not None else raw.get("author_avatar") or "")
    source_url = str(raw.get("sourceUrl") if raw.get("sourceUrl") is not None else raw.get("source_url") or "")
    parent_id = str(raw.get("parentId") if raw.get("parentId") is not None else raw.get("parent_id") or "")
    publish_time = int(raw.get("publishTime") if raw.get("publishTime") is not None else raw.get("publish_time") or 0)
    capture_time = int(raw.get("captureTime") if raw.get("captureTime") is not None else raw.get("capture_time") or _now_ms())
    extra_metadata = raw.get("extraMetadata") if "extraMetadata" in raw else raw.get("extra_metadata")
    if isinstance(extra_metadata, (dict, list)):
        extra_metadata_str = json.dumps(extra_metadata, ensure_ascii=False)
    else:
        extra_metadata_str = str(extra_metadata or "{}")

    content_format = str(
        raw.get("contentFormat") if raw.get("contentFormat") is not None else raw.get("content_format") or "plain_text"
    ).strip()
    if content_format not in KNOWN_CONTENT_FORMATS:
        # Preserve original wire value inside extra_fields while keeping rendering safe
        unknown_fmt = content_format
        content_format = "plain_text"
    else:
        unknown_fmt = None

    extra_fields = {k: v for k, v in raw.items() if k not in KNOWN_RECORD_WIRE_KEYS}
    if unknown_fmt:
        extra_fields["_original_content_format"] = unknown_fmt

    plain_text = extract_plain_text(content, content_format)
    image_urls = extract_image_urls(content, content_format, extra_metadata_str)

    return {
        "client_record_id": int(raw.get("id") or 0),
        "platform": platform,
        "platform_id": platform_id,
        "record_type": record_type,
        "source_app": source_app,
        "title": title,
        "content": content,
        "content_format": content_format,
        "author_id": author_id,
        "author_name": author_name,
        "author_avatar": author_avatar,
        "source_url": source_url,
        "parent_id": parent_id,
        "publish_time": publish_time,
        "capture_time": capture_time,
        "extra_metadata": extra_metadata_str,
        "extra_fields_json": json.dumps(extra_fields, ensure_ascii=False),
        "plain_text": plain_text,
        "image_urls": image_urls,
        "image_count": len(image_urls),
        "is_primary": 1 if is_primary_record(platform, record_type) else 0,
    }


def _normalize_snapshot_payload(raw: dict[str, Any]) -> dict[str, Any]:
    snap_key = str(raw.get("key") or raw.get("snap_key") or "").strip()
    platform = str(raw.get("platform") or "").strip()
    identity_id = str(raw.get("identityId") if raw.get("identityId") is not None else raw.get("identity_id") or "").strip()
    record_json = raw.get("recordJson") if "recordJson" in raw else raw.get("record_json")
    if isinstance(record_json, dict):
        record_json = json.dumps(record_json, ensure_ascii=False)
    record_json = str(record_json or "")
    if not snap_key or not platform or not identity_id or not record_json:
        raise ValueError("快照缺少必需字段 key/platform/identityId/recordJson")
    capture_time = int(raw.get("captureTime") if raw.get("captureTime") is not None else raw.get("capture_time") or 0)
    legacy = 1 if bool(raw.get("legacy", False)) else 0
    extra_fields = {k: v for k, v in raw.items() if k not in KNOWN_SNAPSHOT_WIRE_KEYS}
    return {
        "snap_key": snap_key,
        "platform": platform,
        "identity_id": identity_id,
        "capture_time": capture_time,
        "legacy": legacy,
        "record_json": record_json,
        "extra_fields_json": json.dumps(extra_fields, ensure_ascii=False),
    }


def _answer_body_state(item: dict[str, Any]) -> str:
    try:
        value = json.loads(item.get("extra_metadata") or "{}").get("zhihu_body")
    except (ValueError, TypeError, AttributeError):
        return "unknown"
    return value if value in ("body", "partial", "excerpt") else "unknown"


def _merge_json_dicts(older_json: str, newer_json: str) -> str:
    try:
        older = json.loads(older_json) if older_json else {}
    except Exception:
        older = {}
    try:
        newer = json.loads(newer_json) if newer_json else {}
    except Exception:
        newer = {}
    if not isinstance(older, dict) or not isinstance(newer, dict):
        return newer_json or older_json or "{}"
    merged = dict(older)
    for k, v in newer.items():
        if v is not None and v != "":
            merged[k] = v
        elif k not in merged:
            merged[k] = v
    return json.dumps(merged, ensure_ascii=False)


class _ThreadReader:
    """Thread-local owner. Drop the connection as soon as its worker exits."""

    def __init__(self, path: Path):
        self.conn = sqlite3.connect(str(path), check_same_thread=False)
        # The callback must not reference this owner. It also runs at most once if
        # shutdown closes a live worker's connection before the thread exits.
        self.close = weakref.finalize(self, self.conn.close)
        _configure_conn(self.conn)


class ArchiveDB:
    """
    Authoritative SQLite store using WAL + Single-Writer Queue so concurrent sync pushes,
    background OCR/media/vector workers, and web reads never contend for write locks.
    """

    def __init__(self, db_path: Path):
        self.db_path = db_path.resolve()
        self.db_path.parent.mkdir(parents=True, exist_ok=True)
        self._write_queue: queue.Queue[tuple[Callable[[sqlite3.Connection], Any], concurrent.futures.Future] | None] = (
            queue.Queue()
        )
        self._closed = False
        self._local = threading.local()
        self._read_conns: weakref.WeakSet[_ThreadReader] = weakref.WeakSet()
        self._read_conns_lock = threading.Lock()
        self._platform_stats_lock = threading.Lock()
        self._platform_stats_cache: tuple[float, list[dict[str, Any]]] | None = None
        self._writer_ready = threading.Event()
        self._writer_init_error: BaseException | None = None
        self._writer_thread = threading.Thread(target=self._writer_loop, name="archive-sqlite-writer", daemon=True)
        self._writer_thread.start()
        self._writer_ready.wait()
        if self._writer_init_error is not None:
            raise self._writer_init_error

    def _writer_loop(self) -> None:
        conn: sqlite3.Connection | None = None
        try:
            conn = _configure_conn(sqlite3.connect(str(self.db_path), check_same_thread=True))
            # A v1.2 writer only watched parent_id and content. Upgrade that
            # trigger once, before accepting any writes to the queue.
            prior = conn.execute("SELECT sql FROM sqlite_master WHERE type='trigger' AND name='library_edit'").fetchone()
            if prior and "extra_metadata" not in prior[0]:
                conn.execute("DROP TRIGGER library_edit")
            conn.executescript(SCHEMA_SQL + archive_history.SCHEMA)
            install_identity(conn)
        except BaseException as exc:
            self._writer_init_error = exc
            self._writer_ready.set()
            return
        self._writer_ready.set()

        try:
            while True:
                item = self._write_queue.get()
                if item is None:
                    break
                fn, fut = item
                if fut.cancelled():
                    continue
                try:
                    result = fn(conn)
                    conn.commit()
                    fut.set_result(result)
                except BaseException as exc:
                    try:
                        conn.rollback()
                    except Exception:
                        pass
                    fut.set_exception(exc)
        finally:
            if conn is not None:
                try:
                    conn.execute("PRAGMA wal_checkpoint(PASSIVE);")
                except Exception:
                    pass
                conn.close()

    def _get_read_conn(self) -> sqlite3.Connection:
        if self._closed:
            raise RuntimeError("ArchiveDB already closed")
        reader = getattr(self._local, "reader", None)
        if reader is None:
            reader = _ThreadReader(self.db_path)
            with self._read_conns_lock:
                if self._closed:
                    reader.close()
                    raise RuntimeError("ArchiveDB already closed")
                self._read_conns.add(reader)
                self._local.reader = reader
        return reader.conn

    def _reset_read_conn(self) -> sqlite3.Connection:
        old = getattr(self._local, "reader", None)
        if old is not None:
            with self._read_conns_lock:
                self._read_conns.discard(old)
            del self._local.reader
            try:
                old.close()
            except Exception:
                pass
        return self._get_read_conn()

    def read(self, fn: Callable[[sqlite3.Connection], T]) -> T:
        conn = self._get_read_conn()
        try:
            return fn(conn)
        except sqlite3.OperationalError as exc:
            msg = str(exc).lower()
            if "disk i/o" in msg or "malformed" in msg or "unable to open" in msg or "readonly" in msg:
                # Auto-heal stale mmap/-shm handles (e.g. after external WAL checkpoint or ZFS snapshot)
                fresh = self._reset_read_conn()
                return fn(fresh)
            raise

    def write(self, fn: Callable[[sqlite3.Connection], T]) -> T:
        if self._closed:
            raise RuntimeError("ArchiveDB already closed")
        fut: concurrent.futures.Future[T] = concurrent.futures.Future()
        self._write_queue.put((fn, fut))
        return fut.result()

    async def write_async(self, fn: Callable[[sqlite3.Connection], T]) -> T:
        if self._closed:
            raise RuntimeError("ArchiveDB already closed")
        fut: concurrent.futures.Future[T] = concurrent.futures.Future()
        self._write_queue.put((fn, fut))
        return await asyncio.wrap_future(fut)

    def close(self) -> None:
        if self._closed:
            return
        self._closed = True
        self._write_queue.put(None)
        self._writer_thread.join(timeout=10.0)
        with self._read_conns_lock:
            for reader in list(self._read_conns):
                try:
                    reader.close()
                except Exception:
                    pass
            self._read_conns.clear()

    def identity(self, expected: ArchiveGuard | None = None) -> dict[str, str | int]:
        return self.read(lambda conn: read_identity(conn, expected))

    def search_facets(self, expected: ArchiveGuard | None = None) -> dict[str, Any]:
        def _query(conn):
            with conn:
                conn.execute("BEGIN")
                state = read_identity(conn, expected)
                pairs = conn.execute(
                    "SELECT DISTINCT platform,record_type FROM records ORDER BY platform,record_type"
                ).fetchall()
                return {
                    **state,
                    "platforms": list(dict.fromkeys(p for p, _ in pairs)),
                    "types": [f"{p}:{t}" for p, t in pairs if t],
                }
        return self.read(_query)

    def upsert_batch(
        self,
        records: list[dict[str, Any]],
        snapshots: list[dict[str, Any]],
        *,
        device_name: str = "",
        protocol_version: int = 1,
        fsync_wal: bool = True,
        expected: ArchiveGuard | None = None,
    ) -> dict[str, Any]:
        """
        Two-phase ACK authoritative ingestion:
        - Idempotent on (platform, platform_id) and snap_key
        - Returns acked keys strictly AFTER transaction commit & fsync
        """
        norm_records: list[dict[str, Any]] = []
        rejected_records: list[dict[str, Any]] = []
        for idx, r in enumerate(records):
            try:
                normalized = _normalize_record_payload(r)
                archive_history.normalize_notice(normalized)
                norm_records.append(normalized)
            except Exception as exc:
                rejected_records.append({"index": idx, "error": str(exc)})

        norm_snapshots: list[tuple[int, dict[str, Any]]] = []
        rejected_snapshots: list[dict[str, Any]] = []
        for idx, s in enumerate(snapshots):
            try:
                norm_snapshots.append((idx, _normalize_snapshot_payload(s)))
            except Exception as exc:
                rejected_snapshots.append({"index": idx, "error": str(exc)})

        def _tx(conn: sqlite3.Connection) -> dict[str, Any]:
            guard_write(conn, expected)
            now = _now_ms()
            inserted = 0
            merged = 0
            unchanged = 0
            acked_record_keys: list[str] = []
            touched_records: list[dict[str, Any]] = []
            revisits: dict[int, int] = {}
            new_media_ids: list[int] = []
            changed_ocr: set[int] = set()

            # Publish same-batch raw snapshots first within this transaction.
            # A displaced record can then reuse its immutable evidence instead
            # of copying the same body into the fallback history store.
            snapshots_inserted = 0
            snapshots_skipped = 0
            acked_snapshot_keys: list[str] = []
            snapshot_errors = list(rejected_snapshots)
            for idx, snap in norm_snapshots:
                cur = conn.execute(
                    """
                    INSERT OR IGNORE INTO snapshots (
                        snap_key, platform, identity_id, capture_time, legacy, record_json, extra_fields_json, created_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    (
                        snap["snap_key"],
                        snap["platform"],
                        snap["identity_id"],
                        snap["capture_time"],
                        snap["legacy"],
                        snap["record_json"],
                        snap["extra_fields_json"],
                        now,
                    ),
                )
                if cur.rowcount > 0:
                    snapshots_inserted += 1
                else:
                    existing = conn.execute(
                        "SELECT platform, identity_id, capture_time, legacy, record_json FROM snapshots WHERE snap_key = ?",
                        (snap["snap_key"],),
                    ).fetchone()
                    if existing is None or any(existing[k] != snap[k] for k in existing.keys()):
                        snapshot_errors.append({"index": idx, "error": "快照标识已存在且内容不同，已保留原件"})
                        continue
                    snapshots_skipped += 1
                acked_snapshot_keys.append(snap["snap_key"])

            for rec in norm_records:
                row = conn.execute(
                    "SELECT * FROM records WHERE platform = ? AND platform_id = ?",
                    (rec["platform"], rec["platform_id"]),
                ).fetchone()

                if row is None:
                    cur = conn.execute(
                        """
                        INSERT INTO records (
                            platform, platform_id, record_type, source_app, title, content,
                            content_format, author_id, author_name, author_avatar, source_url,
                            parent_id, publish_time, capture_time, extra_metadata, extra_fields_json,
                            plain_text, image_count, is_primary, is_starred, tags_json,
                            client_record_id, created_at, updated_at
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0, '[]', ?, ?, ?)
                        """,
                        (
                            rec["platform"],
                            rec["platform_id"],
                            rec["record_type"],
                            rec["source_app"],
                            rec["title"],
                            rec["content"],
                            rec["content_format"],
                            rec["author_id"],
                            rec["author_name"],
                            rec["author_avatar"],
                            rec["source_url"],
                            rec["parent_id"],
                            rec["publish_time"],
                            rec["capture_time"],
                            rec["extra_metadata"],
                            rec["extra_fields_json"],
                            rec["plain_text"],
                            len(rec["image_urls"]),
                            rec["is_primary"],
                            rec["client_record_id"],
                            now,
                            now,
                        ),
                    )
                    record_id = int(cur.lastrowid)
                    inserted += 1
                    changed_content = True
                    changed_capture_only = False
                    final_row = dict(rec)
                    final_row["id"] = record_id
                    final_row["is_starred"] = 0
                    final_row["tags_json"] = "[]"
                    if rec["platform"] in ("twitter", "coolapk"):
                        siblings = roles(conn, rec["platform"], rec["platform_id"])
                        if len(siblings) > 1:
                            selected, _ = apply_flags(conn, siblings)
                            final_row["is_starred"] = int(selected["starred"])
                            final_row["tags_json"] = json.dumps(selected["tags"], ensure_ascii=False)
                else:
                    record_id = int(row["id"])
                    incoming_newer = rec["capture_time"] > row["capture_time"] or (
                        rec["capture_time"] == row["capture_time"] and rec["publish_time"] >= row["publish_time"]
                    )
                    primary_src = rec if incoming_newer else dict(row)
                    fallback_src = dict(row) if incoming_newer else rec

                    def _pick(key: str) -> str:
                        val = primary_src.get(key) or ""
                        if val:
                            return str(val)
                        return str(fallback_src.get(key) or "")

                    chosen_content = primary_src.get("content") or ""
                    chosen_format = primary_src.get("content_format") or "plain_text"
                    if not chosen_content and (fallback_src.get("content") or ""):
                        chosen_content = str(fallback_src.get("content") or "")
                        chosen_format = str(fallback_src.get("content_format") or "plain_text")

                    merged_extra_meta = _merge_json_dicts(
                        str(fallback_src.get("extra_metadata") or "{}"),
                        str(primary_src.get("extra_metadata") or "{}"),
                    )
                    merged_extra_fields = _merge_json_dicts(
                        str(fallback_src.get("extra_fields_json") or "{}"),
                        str(primary_src.get("extra_fields_json") or "{}"),
                    )
                    body_source = primary_src
                    retained, merged_extra_meta = archive_history.retained_body(
                        primary_src, fallback_src, merged_extra_meta
                    )
                    if retained is not None:
                        body_source = retained
                        chosen_content = retained["content"]
                        chosen_format = retained["content_format"]
                    elif rec["platform"] == "zhihu" and rec["record_type"] == "answer":
                        incoming_kind = _answer_body_state(primary_src)
                        existing_kind = _answer_body_state(fallback_src)
                        # An excerpt can update counters, but must not demote a readable answer.
                        # Full edits are allowed to shorten an answer, regardless of word count.
                        if fallback_src.get("content") and (
                            not primary_src.get("content")
                            or (incoming_kind == "excerpt" and existing_kind != "excerpt")
                            or (incoming_kind == "partial" and existing_kind in ("body", "unknown"))
                        ):
                            body_source = fallback_src
                            chosen_content = body_source["content"]
                            chosen_format = body_source["content_format"]
                        if "zhihu_body" in merged_extra_meta:
                            merged_extra_meta = _merge_json_dicts(
                                merged_extra_meta, json.dumps({"zhihu_body": _answer_body_state(body_source)})
                            )
                    merged_plain = extract_plain_text(chosen_content, chosen_format)
                    merged_images = extract_image_urls(chosen_content, chosen_format, merged_extra_meta)
                    merged_record_type = _pick("record_type")
                    merged_title = body_source.get("title") or _pick("title")
                    merged_author_id = _pick("author_id")
                    merged_author_name = _pick("author_name")
                    merged_author_avatar = _pick("author_avatar")
                    merged_source_url = body_source.get("source_url") or _pick("source_url")
                    merged_parent_id = _pick("parent_id")
                    merged_source_app = primary_src.get("source_app") or fallback_src.get("source_app")
                    merged_publish = max(int(row["publish_time"]), int(rec["publish_time"]))
                    if retained is not None and (retained["content"] or retained["image_count"]):
                        # Banned/deleted records can be attributed to an anonymous
                        # system account. Keep the author of the retained text.
                        merged_author_id = retained["author_id"]
                        merged_author_name = retained["author_name"]
                        merged_author_avatar = retained["author_avatar"]
                        merged_publish = int(retained["publish_time"])
                        merged_parent_id = retained["parent_id"] or merged_parent_id
                    merged_capture = max(int(row["capture_time"]), int(rec["capture_time"]))
                    merged_primary = 1 if is_primary_record(rec["platform"], merged_record_type) else 0

                    changed_searchable = (
                        merged_record_type != row["record_type"]
                        or merged_title != row["title"]
                        or chosen_content != row["content"]
                        or chosen_format != row["content_format"]
                        or merged_author_id != row["author_id"]
                        or merged_author_name != row["author_name"]
                        or merged_author_avatar != row["author_avatar"]
                        or merged_source_url != row["source_url"]
                        or merged_extra_meta != row["extra_metadata"]
                        or merged_extra_fields != row["extra_fields_json"]
                        or merged_parent_id != row["parent_id"]
                        or merged_publish != row["publish_time"]
                    )
                    changed_capture_only = (not changed_searchable) and (merged_capture != row["capture_time"])
                    changed_content = changed_searchable
                    # Preserve only this record's previous associations. A partial
                    # page never declares that other responses have disappeared.
                    if row["image_count"] and (changed_content or changed_capture_only):
                        archive_history.pin_images(conn, record_id, row["capture_time"], row["extra_metadata"])
                    if changed_searchable or (changed_capture_only and row["image_count"]):
                        archive_history.remember(conn, record_id, dict(row))
                    if not incoming_newer and (
                        rec["content"] != row["content"] or rec["title"] != row["title"]
                        or rec["extra_metadata"] != row["extra_metadata"]
                    ):
                        archive_history.remember(conn, record_id, rec)
                    if changed_searchable:
                        conn.execute(
                            """
                            UPDATE records SET
                                record_type = ?, source_app = ?, title = ?, content = ?,
                                content_format = ?, author_id = ?, author_name = ?, author_avatar = ?,
                                source_url = ?, parent_id = ?, publish_time = ?, capture_time = ?,
                                extra_metadata = ?, extra_fields_json = ?, plain_text = ?,
                                image_count = ?, is_primary = ?, client_record_id = ?, updated_at = ?
                            WHERE id = ?
                            """,
                            (
                                merged_record_type,
                                merged_source_app,
                                merged_title,
                                chosen_content,
                                chosen_format,
                                merged_author_id,
                                merged_author_name,
                                merged_author_avatar,
                                merged_source_url,
                                merged_parent_id,
                                merged_publish,
                                merged_capture,
                                merged_extra_meta,
                                merged_extra_fields,
                                merged_plain,
                                len(merged_images),
                                merged_primary,
                                rec["client_record_id"] or int(row["client_record_id"]),
                                now,
                                record_id,
                            ),
                        )
                        merged += 1
                    elif changed_capture_only:
                        revisits[record_id] = merged_capture
                        # Capture time alone changed (re-viewing an unchanged post): avoid FTS/vector/media churn
                        conn.execute(
                            "UPDATE records SET capture_time = ?, client_record_id = ?, updated_at = ? WHERE id = ?",
                            (merged_capture, rec["client_record_id"] or int(row["client_record_id"]), now, record_id),
                        )
                        # A revisit can switch which copy of an X status represents
                        # the conversation. Only that projection needs invalidating.
                        if rec["platform"] == "twitter":
                            aliases = _storage_ids_for_identity("twitter", rec["platform_id"])
                            if len(aliases) == 2:
                                conn.execute(
                                    """INSERT OR REPLACE INTO library_edits(record_id)
                                       SELECT ? WHERE EXISTS (
                                         SELECT 1 FROM records WHERE platform='twitter' AND platform_id=?
                                       )""",
                                    (record_id, aliases[1]),
                                )
                        unchanged += 1
                    else:
                        unchanged += 1

                    final_row = {
                        "id": record_id,
                        "platform": rec["platform"],
                        "platform_id": rec["platform_id"],
                        "record_type": merged_record_type,
                        "title": merged_title,
                        "content": chosen_content,
                        "content_format": chosen_format,
                        "author_name": merged_author_name,
                        "author_id": merged_author_id,
                        "plain_text": merged_plain,
                        "capture_time": merged_capture,
                        "publish_time": merged_publish,
                        "is_primary": merged_primary,
                        "is_starred": int(row["is_starred"]),
                        "image_count": len(merged_images),
                        "tags_json": str(row["tags_json"]),
                        "image_urls": merged_images,
                    }

                # Link extracted images idempotently only on new insert or actual content/metadata change
                if changed_content:
                    # A recognized image can acquire or lose another owner without
                    # ever re-entering the OCR worker's pending queue.
                    previous_media = set() if row is None else {
                        link[0] for link in conn.execute(
                            "SELECT media_id FROM record_media WHERE record_id=?", (record_id,)
                        )
                    }
                    current_media_ids: list[int] = []
                    for pos, img_url in enumerate(final_row["image_urls"]):
                        candidates = url_match_candidates(img_url)
                        ph = ",".join("?" for _ in candidates)
                        m_row = conn.execute(
                            f"""
                            SELECT id, status, ocr_status, vision_status
                            FROM media_map
                            WHERE url IN ({ph})
                            ORDER BY CASE WHEN status = 'DONE' THEN 0 ELSE 1 END, id ASC
                            LIMIT 1
                            """,
                            tuple(candidates),
                        ).fetchone()
                        is_smiley = is_s1_emoticon_url(img_url)
                        if m_row is None:
                            init_ocr = "SKIPPED" if is_smiley else "PENDING"
                            init_vis = "SKIPPED" if is_smiley else "PENDING"
                            m_cur = conn.execute(
                                """
                                INSERT INTO media_map (url, url_hash, ocr_status, vision_status, created_at, updated_at)
                                VALUES (?, ?, ?, ?, ?, ?)
                                """,
                                (img_url, _sha256_str(img_url), init_ocr, init_vis, now, now),
                            )
                            media_id = int(m_cur.lastrowid)
                            new_media_ids.append(media_id)
                        else:
                            media_id = int(m_row["id"])
                            if (
                                not is_smiley
                                and str(m_row["status"] or "") == "DONE"
                                and (
                                    str(m_row["ocr_status"] or "") == "SKIPPED"
                                    or str(m_row["vision_status"] or "") == "SKIPPED"
                                )
                            ):
                                next_ocr = "PENDING" if str(m_row["ocr_status"] or "") == "SKIPPED" else str(m_row["ocr_status"])
                                next_vis = "PENDING" if str(m_row["vision_status"] or "") == "SKIPPED" else str(m_row["vision_status"])
                                conn.execute(
                                    "UPDATE media_map SET ocr_status = ?, vision_status = ?, updated_at = ? WHERE id = ?",
                                    (next_ocr, next_vis, now, media_id),
                                )
                        current_media_ids.append(media_id)
                        conn.execute(
                            """
                            INSERT INTO record_media (record_id, media_id, position) VALUES (?, ?, ?)
                            ON CONFLICT(record_id, media_id) DO UPDATE SET position = excluded.position
                            """,
                            (record_id, media_id, pos),
                        )
                    changed_ocr.update(previous_media.symmetric_difference(current_media_ids))
                    if current_media_ids:
                        placeholders = ",".join("?" for _ in current_media_ids)
                        conn.execute(
                            f"DELETE FROM record_media WHERE record_id = ? AND media_id NOT IN ({placeholders})",
                            [record_id, *current_media_ids],
                        )
                    else:
                        conn.execute("DELETE FROM record_media WHERE record_id = ?", (record_id,))

                    conn.execute(
                        """
                        INSERT INTO vector_status (record_id, text_fingerprint, status, chunk_count, last_error, updated_at)
                        VALUES (?, '', 'PENDING', 0, '', ?)
                        ON CONFLICT(record_id) DO UPDATE SET status = 'PENDING', last_error = '', updated_at = excluded.updated_at
                        """,
                        (record_id, now),
                    )
                    touched_records.append(final_row)

                if final_row["image_count"] and (changed_content or changed_capture_only):
                    archive_history.pin_images(
                        conn, record_id, final_row["capture_time"],
                        merged_extra_meta if row is not None else rec["extra_metadata"],
                    )
                acked_record_keys.append(f"{rec['platform']}:{rec['platform_id']}")

            if records or snapshots:
                conn.execute(
                    """
                    INSERT INTO sync_audit (
                        device_name, protocol_version, records_received, records_inserted,
                        records_merged, snapshots_inserted, created_at, snapshots_received, snapshots_skipped, snapshots_rejected
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    (
                        device_name[:120],
                        int(protocol_version),
                        len(norm_records),
                        inserted,
                        merged,
                        snapshots_inserted,
                        now,
                        len(snapshots),
                        snapshots_skipped,
                        len(snapshot_errors),
                    ),
                )

            return {
                "records_inserted": inserted,
                "records_merged": merged,
                "records_unchanged": unchanged,
                "records_rejected": rejected_records,
                "snapshots_inserted": snapshots_inserted,
                "snapshots_skipped": snapshots_skipped,
                "snapshots_rejected": snapshot_errors,
                "acked_record_keys": acked_record_keys,
                "acked_snapshot_keys": acked_snapshot_keys,
                "touched_records": touched_records,
                "revisits": revisits,
                "new_media_ids": new_media_ids,
                "ocr_refresh_ids": sorted(changed_ocr.difference(new_media_ids)),
                "server_time": now,
                "identity": read_identity(conn),
            }

        result = self.write(_tx)
        if fsync_wal:
            self._fsync_db_files()
        return result

    def _fsync_db_files(self) -> None:
        for suffix in ("", "-wal"):
            target = Path(f"{self.db_path}{suffix}")
            if target.is_file():
                try:
                    fd = os.open(str(target), os.O_RDONLY)
                    try:
                        os.fsync(fd)
                    finally:
                        os.close(fd)
                except OSError:
                    # On Windows O_RDONLY fsync may raise EBADF/EACCES; SQLite commit already flushed WAL
                    pass

    def content_digests(
        self, identities: list[tuple[str, str]], keys: list[str], *, expected: ArchiveGuard | None = None
    ) -> list[str | None]:
        """Read back the stored version rather than a digest supplied during upload."""
        def fetch(conn: sqlite3.Connection) -> list[str | None]:
            out: list[str | None] = []
            for pair in identities:
                row = conn.execute(
                    "SELECT platform, platform_id, record_type, title, content, content_format, capture_time "
                    "FROM records WHERE platform = ? AND platform_id = ?", pair,
                ).fetchone()
                out.append(content_digest("record-v1", *row) if row else None)
            for key in keys:
                row = conn.execute(
                    "SELECT snap_key, platform, identity_id, capture_time, legacy, record_json "
                    "FROM snapshots WHERE snap_key = ?", (key,),
                ).fetchone()
                out.append(content_digest("snapshot-v1", *row) if row else None)
            return out

        def consistent_read(conn):
            with conn:
                conn.execute("BEGIN")
                read_identity(conn, expected)
                return fetch(conn)
        return self.read(consistent_read)

    def verify_identities(self, identities: list[tuple[str, str]]) -> dict[str, Any]:
        """Confirm a sample of (platform, platform_id) rows are durably present and readable in archive.sqlite."""
        def _q(conn: sqlite3.Connection) -> dict[str, Any]:
            found: list[str] = []
            missing: list[str] = []
            for platform, platform_id in identities:
                row = conn.execute(
                    "SELECT id, capture_time, length(content) AS clen FROM records WHERE platform = ? AND platform_id = ?",
                    (platform, platform_id),
                ).fetchone()
                key = f"{platform}:{platform_id}"
                if row is not None:
                    found.append(key)
                else:
                    missing.append(key)
            return {"found": found, "missing": missing, "all_present": len(missing) == 0}

        return self.read(_q)

    def backup_online(self, backup_dir: Path, retain_count: int = 7) -> Path:
        backup_dir.mkdir(parents=True, exist_ok=True)
        stamp = datetime.now(UTC).strftime("%Y%m%d_%H%M%S")
        target = backup_dir / f"archive_{stamp}.sqlite"
        tmp = backup_dir / f".archive_{stamp}.sqlite.tmp"

        def _do_backup(src_conn: sqlite3.Connection) -> None:
            # Always start from a clean temp file in case self.read retries on transient error
            try:
                tmp.unlink(missing_ok=True)
            except OSError:
                pass
            dst = sqlite3.connect(str(tmp))
            try:
                # Incremental paged copy avoids holding a long read snapshot blocking WAL checkpoints
                src_conn.backup(dst, pages=256, sleep=0.05)
                dst.commit()
            finally:
                dst.close()

        try:
            self.read(_do_backup)
            os.replace(tmp, target)
        except Exception:
            try:
                tmp.unlink(missing_ok=True)
            except OSError:
                pass
            raise

        backups = sorted(
            backup_dir.glob("archive_*.sqlite"),
            key=lambda p: (p == target, p.stat().st_mtime, p.name),
            reverse=True,
        )
        for stale in backups[max(1, retain_count) :]:
            if stale == target:
                continue
            try:
                stale.unlink()
            except OSError:
                pass
        return target

    def get_counts_and_stats(self, *, include_platform_breakdown: bool = True) -> dict[str, Any]:
        def _q(conn: sqlite3.Connection) -> dict[str, Any]:
            identity = read_identity(conn)
            rec_count = identity["recordsCount"]
            snap_count = identity["snapshotsCount"]
            m = conn.execute(
                """
                SELECT
                    COUNT(*) AS total,
                    COALESCE(SUM(CASE WHEN status = 'DONE' THEN 1 ELSE 0 END), 0) AS done,
                    COALESCE(SUM(CASE WHEN status = 'PENDING' THEN 1 ELSE 0 END), 0) AS pending,
                    COALESCE(SUM(CASE WHEN status = 'FAILED' THEN 1 ELSE 0 END), 0) AS failed,
                    COALESCE(SUM(CASE WHEN status = 'GONE' THEN 1 ELSE 0 END), 0) AS gone,
                    COALESCE(SUM(CASE WHEN status = 'DONE' THEN byte_size ELSE 0 END), 0) AS done_bytes,
                    COALESCE(SUM(CASE WHEN ocr_status = 'DONE' THEN 1 ELSE 0 END), 0) AS ocr_done,
                    COALESCE(SUM(CASE
                        WHEN status = 'DONE' AND ocr_status = 'PENDING' AND sha256 != ''
                         AND EXISTS (SELECT 1 FROM record_media rm WHERE rm.media_id = media_map.id)
                        THEN 1 ELSE 0 END), 0) AS ocr_pending,
                    COALESCE(SUM(CASE WHEN ocr_status = 'FAILED' THEN 1 ELSE 0 END), 0) AS ocr_failed,
                    COALESCE(SUM(CASE WHEN vision_status = 'DONE' THEN 1 ELSE 0 END), 0) AS vis_done,
                    COALESCE(SUM(CASE
                        WHEN status = 'DONE' AND vision_status = 'PENDING' AND sha256 != ''
                         AND EXISTS (SELECT 1 FROM record_media rm WHERE rm.media_id = media_map.id)
                        THEN 1 ELSE 0 END), 0) AS vis_pending
                FROM media_map
                """
            ).fetchone()
            media_total = int(m["total"])
            media_done = int(m["done"])
            media_pending = int(m["pending"])
            media_failed = int(m["failed"])
            failure_reasons: dict[str, int] = {}
            if media_failed:
                for reason, count in conn.execute(
                    """SELECT CASE
                           WHEN last_error LIKE '%DNS 解析失败%' THEN 'dns'
                           WHEN last_error LIKE '%HTTP 403%' THEN 'forbidden'
                           WHEN last_error LIKE '%HTTP 429%' THEN 'rateLimited'
                           ELSE 'other' END AS reason, COUNT(*)
                       FROM media_map WHERE status='FAILED' GROUP BY reason"""
                ):
                    failure_reasons[reason] = int(count)
            media_gone = int(m["gone"])
            media_bytes = int(m["done_bytes"])
            ocr_done = int(m["ocr_done"])
            ocr_pending = int(m["ocr_pending"])
            ocr_failed = int(m["ocr_failed"])
            vis_done = int(m["vis_done"])
            vis_pending = int(m["vis_pending"])

            v = conn.execute(
                """
                SELECT
                    COALESCE(SUM(CASE WHEN status = 'DONE' THEN 1 ELSE 0 END), 0) AS done,
                    COALESCE(SUM(CASE WHEN status = 'PENDING' THEN 1 ELSE 0 END), 0) AS pending,
                    COALESCE(SUM(CASE WHEN status = 'FAILED' THEN 1 ELSE 0 END), 0) AS failed
                FROM vector_status
                """
            ).fetchone()
            vec_done = int(v["done"])
            vec_pending = int(v["pending"])
            vec_failed = int(v["failed"])

            by_platform: list[dict[str, Any]] = []
            if include_platform_breakdown:
                now_mono = time.monotonic()
                with self._platform_stats_lock:
                    cached = self._platform_stats_cache
                if cached is not None and (now_mono - cached[0]) < 60.0:
                    by_platform = [dict(x) for x in cached[1]]
                else:
                    by_platform = [
                        {
                            "platform": r["platform"],
                            "count": int(r["cnt"]),
                            "primary_count": int(r["primary_cnt"]),
                            "text_bytes": int(r["text_bytes"]),
                        }
                        for r in conn.execute(
                            """
                            SELECT platform,
                                   COUNT(*) AS cnt,
                                   SUM(CASE WHEN is_primary = 1 THEN 1 ELSE 0 END) AS primary_cnt,
                                   COALESCE(SUM(LENGTH(CAST(content AS BLOB)) + LENGTH(CAST(title AS BLOB))), 0) AS text_bytes
                            FROM records
                            GROUP BY platform
                            ORDER BY cnt DESC
                            """
                        ).fetchall()
                    ]
                    with self._platform_stats_lock:
                        self._platform_stats_cache = (now_mono, [dict(x) for x in by_platform])
            last_sync = conn.execute(
                "SELECT device_name, protocol_version, records_received, records_inserted, records_merged, snapshots_inserted, "
                "snapshots_received, snapshots_skipped, snapshots_rejected, created_at FROM sync_audit ORDER BY id DESC LIMIT 1"
            ).fetchone()
            return {
                "archive_id": identity["archiveId"],
                "records": rec_count,
                "snapshots": snap_count,
                "media": {
                    "total": media_total,
                    "done": media_done,
                    "pending": media_pending,
                    "failed": media_failed,
                    "failureReasons": failure_reasons,
                    "gone": media_gone,
                    "bytes": media_bytes,
                },
                "ocr": {"done": ocr_done, "pending": ocr_pending, "failed": ocr_failed},
                "vision": {"done": vis_done, "pending": vis_pending},
                "vectors": {"done": vec_done, "pending": vec_pending, "failed": vec_failed},
                "by_platform": by_platform,
                "last_sync": dict(last_sync) if last_sync else None,
            }

        return self.read(_q)
