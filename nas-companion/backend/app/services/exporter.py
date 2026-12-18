from __future__ import annotations

import io
import json
import time
import zipfile
from pathlib import Path

from app import ARCHIVE_VERSION, __version__
from app.db.archive_db import ArchiveDB
from app.services.content_render import render_clean_markdown


def write_backup_zip(archive_db: ArchiveDB, target: Path | io.BytesIO) -> None:
    """Stream full BackupArchiveFormat v1 zip directly to a file or buffer compatible with Android's importer."""
    records_count = 0
    snapshots_count = 0

    with zipfile.ZipFile(target, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=1) as zf:
        with zf.open("records.jsonl", "w") as rf:
            last_id = 0
            while True:
                rows = archive_db.read(
                    lambda conn, lid=last_id: [
                        dict(r) for r in conn.execute("SELECT * FROM records WHERE id > ? ORDER BY id ASC LIMIT 300", (lid,)).fetchall()
                    ]
                )
                if not rows:
                    break
                for r in rows:
                    wire = {
                        "version": 1,
                        "id": int(r["id"]),
                        "platform": r["platform"],
                        "recordType": r["record_type"],
                        "sourceApp": r["source_app"],
                        "platformId": r["platform_id"],
                        "title": r["title"],
                        "content": r["content"],
                        "authorId": r["author_id"],
                        "authorName": r["author_name"],
                        "authorAvatar": r["author_avatar"],
                        "sourceUrl": r["source_url"],
                        "parentId": r["parent_id"],
                        "publishTime": int(r["publish_time"]),
                        "captureTime": int(r["capture_time"]),
                        "extraMetadata": r["extra_metadata"],
                        "contentFormat": r["content_format"],
                    }
                    rf.write((json.dumps(wire, ensure_ascii=False) + "\n").encode("utf-8"))
                    records_count += 1
                last_id = int(rows[-1]["id"])

        with zf.open("snapshots.jsonl", "w") as sf:
            last_sid = 0
            while True:
                rows = archive_db.read(
                    lambda conn, lid=last_sid: [
                        dict(r) for r in conn.execute("SELECT * FROM snapshots WHERE id > ? ORDER BY id ASC LIMIT 300", (lid,)).fetchall()
                    ]
                )
                if not rows:
                    break
                for s in rows:
                    wire = {
                        "version": 1,
                        "key": s["snap_key"],
                        "platform": s["platform"],
                        "identityId": s["identity_id"],
                        "captureTime": int(s["capture_time"]),
                        "legacy": bool(s["legacy"]),
                        "recordJson": s["record_json"],
                    }
                    sf.write((json.dumps(wire, ensure_ascii=False) + "\n").encode("utf-8"))
                    snapshots_count += 1
                last_sid = int(rows[-1]["id"])

        manifest = {
            "format": "index_record_backup",
            "version": ARCHIVE_VERSION,
            "exportedAt": int(time.time() * 1000),
            "appVersionName": f"nas-{__version__}",
            "appVersionCode": 100,
            "recordsCount": records_count,
            "snapshotsCount": snapshots_count,
            "rawDataCount": 0,
            "mode": "full",
        }
        zf.writestr("manifest.json", json.dumps(manifest, ensure_ascii=False, indent=2).encode("utf-8"))


def build_backup_zip_bytes(archive_db: ArchiveDB) -> bytes:
    """Export full BackupArchiveFormat v1 zip into bytes (for tests and small exports)."""
    buf = io.BytesIO()
    write_backup_zip(archive_db, buf)
    return buf.getvalue()


def write_markdown_bundle_zip(archive_db: ArchiveDB, target: Path | io.BytesIO, limit: int = 2000) -> None:
    """Stream Markdown exports in bounded pages so exporting up to 10k rows keeps RAM flat."""
    remaining = max(0, int(limit))
    page_size = 200
    cursor_cap: int | None = None
    cursor_id: int | None = None

    with zipfile.ZipFile(target, "w", compression=zipfile.ZIP_DEFLATED, compresslevel=3) as zf:
        while remaining > 0:
            take = min(page_size, remaining)
            if cursor_cap is None:
                rows = archive_db.read(
                    lambda conn, n=take: [
                        dict(r)
                        for r in conn.execute(
                            "SELECT * FROM records ORDER BY capture_time DESC, id DESC LIMIT ?",
                            (n,),
                        ).fetchall()
                    ]
                )
            else:
                rows = archive_db.read(
                    lambda conn, cap=cursor_cap, lid=cursor_id, n=take: [
                        dict(r)
                        for r in conn.execute(
                            """
                            SELECT * FROM records
                            WHERE (capture_time < ?) OR (capture_time = ? AND id < ?)
                            ORDER BY capture_time DESC, id DESC
                            LIMIT ?
                            """,
                            (cap, cap, lid, n),
                        ).fetchall()
                    ]
                )
            if not rows:
                break
            for r in rows:
                safe_plat = "".join(c if c.isalnum() or c in "-_" else "_" for c in str(r["platform"]))[:40] or "unknown"
                safe_pid = "".join(c if c.isalnum() or c in "-_" else "_" for c in str(r["platform_id"]))[:80] or str(r["id"])
                name = f"{safe_plat}/{r['id']}_{safe_pid}.md"
                zf.writestr(name, render_clean_markdown(r).encode("utf-8"))
            remaining -= len(rows)
            cursor_cap = int(rows[-1]["capture_time"])
            cursor_id = int(rows[-1]["id"])


def build_markdown_bundle_zip(archive_db: ArchiveDB, limit: int = 2000) -> bytes:
    buf = io.BytesIO()
    write_markdown_bundle_zip(archive_db, buf, limit=limit)
    return buf.getvalue()
