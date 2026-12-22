from __future__ import annotations

import io
import json
import zipfile
from pathlib import Path
from typing import Any

from app.db.archive_db import ArchiveDB
from app.db.fts_db import SearchFtsDB
from app.security import (
    CappedBinaryReader,
    CappedByteCounter,
    SecurityError,
    validate_zip_member,
)

STREAM_BATCH_SIZE = 200
MAX_ZIP_TOTAL_UNCOMPRESSED = 1024 * 1024 * 1024  # 1 GiB ceiling


def import_backup_zip(
    zip_source: Path | bytes,
    archive_db: ArchiveDB,
    fts_db: SearchFtsDB,
    *,
    vector_store: Any | None = None,
    chunk_size: int = 500,
    chunk_overlap: int = 80,
    max_total_bytes: int = MAX_ZIP_TOTAL_UNCOMPRESSED,
) -> dict[str, Any]:
    """
    Stream-import an Android BackupArchiveFormat v1 zip safely:
    - Validates every entry against ../ path traversal, symlinks, and zip bombs
    - Reads records.jsonl & snapshots.jsonl line-by-line in 200-item batches to keep RAM flat
    """
    zf_arg = io.BytesIO(zip_source) if isinstance(zip_source, (bytes, bytearray)) else zip_source
    try:
        zf = zipfile.ZipFile(zf_arg, "r")
    except zipfile.BadZipFile as exc:
        raise SecurityError("无效的 Zip 归档文件") from exc

    with zf:
        accumulated = 0
        normalized_map: dict[str, zipfile.ZipInfo] = {}
        for info in zf.infolist():
            if info.is_dir():
                continue
            norm = validate_zip_member(
                info,
                accumulated_bytes=accumulated,
                max_total_bytes=max_total_bytes,
            )
            accumulated += info.file_size
            normalized_map[norm] = info

        byte_counter = CappedByteCounter(max_total_bytes=max_total_bytes)

        manifest: dict[str, Any] = {}
        if "manifest.json" in normalized_map:
            with zf.open(normalized_map["manifest.json"], "r") as mf:
                capped_mf = CappedBinaryReader(mf, byte_counter, max_member_bytes=2 * 1024 * 1024)
                manifest = json.loads(capped_mf.read(2 * 1024 * 1024).decode("utf-8"))
            fmt = manifest.get("format")
            ver = manifest.get("version")
            if fmt and fmt != "index_record_backup":
                raise SecurityError(f"不支持的备份格式: {fmt}")
            if ver is not None and int(ver) != 1:
                raise SecurityError(f"不支持的备份版本号: {ver}")

        if "records.jsonl" not in normalized_map and "snapshots.jsonl" not in normalized_map:
            raise SecurityError("归档包内缺少 records.jsonl 或 snapshots.jsonl")

        totals = {
            "manifest": manifest,
            "records_inserted": 0,
            "records_merged": 0,
            "records_unchanged": 0,
            "records_rejected": 0,
            "snapshots_inserted": 0,
            "snapshots_skipped": 0,
            "snapshots_rejected": 0,
        }

        if "records.jsonl" in normalized_map:
            batch: list[dict[str, Any]] = []
            with zf.open(normalized_map["records.jsonl"], "r") as rf:
                capped_rf = CappedBinaryReader(rf, byte_counter)
                for raw_line in io.TextIOWrapper(capped_rf, encoding="utf-8", errors="replace"):
                    line = raw_line.strip()
                    if not line:
                        continue
                    try:
                        batch.append(json.loads(line))
                    except Exception:
                        totals["records_rejected"] += 1
                        continue
                    if len(batch) >= STREAM_BATCH_SIZE:
                        res = archive_db.upsert_batch(batch, [], device_name="zip_import", fsync_wal=False)
                        fts_db.update_revisits(res["revisits"])
                        removed_chunks = fts_db.upsert_records(
                            res["touched_records"], chunk_size=chunk_size, chunk_overlap=chunk_overlap
                        )
                        fts_db.refresh_ocr_links(archive_db, res["ocr_refresh_ids"])
                        if removed_chunks and vector_store is not None:
                            vector_store.remove_text_keys(removed_chunks, flush=False)
                        totals["records_inserted"] += res["records_inserted"]
                        totals["records_merged"] += res["records_merged"]
                        totals["records_unchanged"] += res["records_unchanged"]
                        totals["records_rejected"] += len(res["records_rejected"])
                        batch.clear()
                if batch:
                    res = archive_db.upsert_batch(batch, [], device_name="zip_import", fsync_wal=True)
                    fts_db.update_revisits(res["revisits"])
                    removed_chunks = fts_db.upsert_records(
                        res["touched_records"], chunk_size=chunk_size, chunk_overlap=chunk_overlap
                    )
                    fts_db.refresh_ocr_links(archive_db, res["ocr_refresh_ids"])
                    if removed_chunks and vector_store is not None:
                        vector_store.remove_text_keys(removed_chunks, flush=False)
                    totals["records_inserted"] += res["records_inserted"]
                    totals["records_merged"] += res["records_merged"]
                    totals["records_unchanged"] += res["records_unchanged"]
                    totals["records_rejected"] += len(res["records_rejected"])
            if vector_store is not None:
                vector_store.flush_all()

        if "snapshots.jsonl" in normalized_map:
            snap_batch: list[dict[str, Any]] = []
            with zf.open(normalized_map["snapshots.jsonl"], "r") as sf:
                capped_sf = CappedBinaryReader(sf, byte_counter)
                for raw_line in io.TextIOWrapper(capped_sf, encoding="utf-8", errors="replace"):
                    line = raw_line.strip()
                    if not line:
                        continue
                    try:
                        snap_batch.append(json.loads(line))
                    except Exception:
                        totals["snapshots_rejected"] += 1
                        continue
                    if len(snap_batch) >= STREAM_BATCH_SIZE:
                        res = archive_db.upsert_batch([], snap_batch, device_name="zip_import", fsync_wal=False)
                        totals["snapshots_inserted"] += res["snapshots_inserted"]
                        totals["snapshots_skipped"] += res["snapshots_skipped"]
                        totals["snapshots_rejected"] += len(res["snapshots_rejected"])
                        snap_batch.clear()
                if snap_batch:
                    res = archive_db.upsert_batch([], snap_batch, device_name="zip_import", fsync_wal=True)
                    totals["snapshots_inserted"] += res["snapshots_inserted"]
                    totals["snapshots_skipped"] += res["snapshots_skipped"]
                    totals["snapshots_rejected"] += len(res["snapshots_rejected"])

        return totals
