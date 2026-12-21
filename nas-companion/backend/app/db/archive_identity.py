"""An archive's lineage travels with archive.sqlite, never with its URL or settings."""

from __future__ import annotations

import sqlite3
from dataclasses import dataclass
from uuid import UUID


class ArchiveMismatch(Exception):
    """The request was prepared for a different archive or a later snapshot."""


@dataclass(frozen=True)
class ArchiveGuard:
    archive_id: str
    min_generation: int


def install_identity(conn: sqlite3.Connection) -> None:
    """One count on migration. Normal reads only touch the single state row.

    Use built-in SQLite operations in triggers so older writers and inbox ZIP
    imports also maintain the counters. Reverting a transaction reverts them.
    """
    conn.execute("BEGIN IMMEDIATE")
    with conn:
        conn.execute("""CREATE TABLE IF NOT EXISTS archive_identity (
            singleton INTEGER PRIMARY KEY CHECK(singleton=1),
            uid BLOB NOT NULL CHECK(length(uid)=16),
            generation INTEGER NOT NULL CHECK(generation>=1),
            records_count INTEGER NOT NULL CHECK(records_count>=0),
            snapshots_count INTEGER NOT NULL CHECK(snapshots_count>=0)
        )""")
        if conn.execute("SELECT 1 FROM archive_identity WHERE singleton=1").fetchone() is None:
            conn.execute("""INSERT INTO archive_identity VALUES
                 (1,randomblob(16),1,(SELECT count(*) FROM records),(SELECT count(*) FROM snapshots))""")
        for table, fields in (
            (
                "records",
                (
                    "platform,platform_id,record_type,title,content,content_format,capture_time,"
                    "parent_id,extra_metadata,author_id,author_name,publish_time,source_url"
                ),
            ),
            ("snapshots", "snap_key,platform,identity_id,capture_time,legacy,record_json"),
        ):
            conn.execute(f"""CREATE TRIGGER IF NOT EXISTS identity_insert_{table} AFTER INSERT ON {table} BEGIN
                UPDATE archive_identity SET generation=generation+1, {table}_count={table}_count+1;
            END""")
            conn.execute(f"""CREATE TRIGGER IF NOT EXISTS identity_change_{table} AFTER UPDATE OF {fields} ON {table} BEGIN
                UPDATE archive_identity SET generation=generation+1;
            END""")
            # A deliberate full wipe starts a different lineage, even if a client
            # missed the zero-count state and later records reuse old identifiers.
            conn.execute(f"""CREATE TRIGGER IF NOT EXISTS identity_delete_{table} AFTER DELETE ON {table} BEGIN
                UPDATE archive_identity SET generation=generation+1, {table}_count={table}_count-1,
                  uid=CASE WHEN records_count+snapshots_count=1 THEN randomblob(16) ELSE uid END;
            END""")
        if conn.execute("SELECT 1 FROM sqlite_master WHERE type='table' AND name='reading_progress'").fetchone():
            conn.execute("""CREATE TRIGGER IF NOT EXISTS clear_progress_on_wipe
                 AFTER UPDATE OF uid ON archive_identity
                 WHEN old.uid != new.uid AND new.records_count=0 AND new.snapshots_count=0 BEGIN
                 DELETE FROM reading_progress;
                 END""")
        audit_columns = {row[1] for row in conn.execute("PRAGMA table_info(sync_audit)")}
        for column in ("snapshots_received", "snapshots_skipped", "snapshots_rejected"):
            if column not in audit_columns:
                conn.execute(f"ALTER TABLE sync_audit ADD COLUMN {column} INTEGER")


def read_identity(conn: sqlite3.Connection, guard: ArchiveGuard | None = None) -> dict[str, str | int]:
    row = conn.execute(
        "SELECT uid, generation, records_count, snapshots_count FROM archive_identity WHERE singleton=1"
    ).fetchone()
    if row is None:
        raise RuntimeError("归档身份缺失，请重新启动服务")
    archive_id = str(UUID(bytes=row[0], version=4))
    if guard and ((guard.archive_id and guard.archive_id != archive_id) or row[1] < guard.min_generation):
        raise ArchiveMismatch()
    return {
        "archiveId": archive_id,
        "archiveGeneration": row[1],
        "recordsCount": row[2],
        "snapshotsCount": row[3],
    }


def guard_write(conn: sqlite3.Connection, expected: ArchiveGuard | None) -> None:
    """Re-check on the writer, after queueing and before the first mutation."""
    if expected is not None:
        conn.execute("BEGIN IMMEDIATE")
        read_identity(conn, expected)
