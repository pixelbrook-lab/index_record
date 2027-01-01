from __future__ import annotations

import asyncio
import gzip
import json
import tempfile
import time
from pathlib import Path
from typing import Any, Literal

from fastapi import APIRouter, Depends, File, HTTPException, Request, Response, UploadFile, status
from fastapi.responses import FileResponse
from pydantic import BaseModel, Field
from starlette.background import BackgroundTask

from app import ARCHIVE_VERSION, PROTOCOL_VERSION, __version__
from app.api.deps import (
    AppContainer,
    AuthPrincipal,
    get_container,
    require_admin_session,
    require_archive,
    require_auth,
)
from app.db.archive_identity import ArchiveGuard
from app.security import SecurityError
from app.services.exporter import write_backup_zip, write_markdown_bundle_zip
from app.services.importer import import_backup_zip

router = APIRouter(prefix="/api/v1", tags=["sync"])

MAX_PUSH_DECOMPRESSED_BYTES = 32 * 1024 * 1024
MAX_ZIP_UPLOAD_BYTES = 512 * 1024 * 1024
_RETRY_COOLDOWN_SECONDS = 10.0
VERIFY_BATCH_LIMIT = 1000


class MobileRetryQueuePayload(BaseModel):
    queue: Literal["all", "media", "ocr", "vector"] = "all"


class VerifyIdentityItem(BaseModel):
    platform: str
    platformId: str


class VerifyRequest(BaseModel):
    identities: list[VerifyIdentityItem] = Field(min_length=1, max_length=200)


@router.get("/capabilities")
def get_capabilities(
    response: Response,
    _: AuthPrincipal = Depends(require_auth),
    container: AppContainer = Depends(get_container),
) -> dict[str, Any]:
    response.headers["Cache-Control"] = "no-store"
    settings = container.settings_manager.get()
    vec_info = container.vector_store.active_info()
    ocr_info = container.worker_manager.ocr_worker.status_info()
    sources = ["TEXT_EXACT", "OCR_EXACT"]
    if settings.embedding.provider != "disabled":
        sources.append("TEXT_SEMANTIC")
    if settings.vision.provider != "disabled" and settings.vision.model.strip():
        sources.append("IMAGE_VISUAL")
    return {
        "service": "index-record-nas",
        "version": __version__,
        "protocolVersion": PROTOCOL_VERSION,
        "archiveVersion": ARCHIVE_VERSION,
        "searchSources": sources,
        "mediaProxyEnabled": True,
        "mediaUploadEnabled": True,
        **container.archive_db.identity(),
        "verifyBatchLimit": VERIFY_BATCH_LIMIT,
        "searchFacets": 1,
        "threadContext": 1,
        "contentVerification": 1,
        "discussionTopology": 2,
        "readingProgress": 1,
        "readingCollection": 1,
        "readingActivity": 1,
        "archiveLookup": 1,
        "branchTracking": 1,
        "readingPassages": 1,
        "researchLibrary": 1,
        "archiveHistory": 1,
        "mediaStatus": 1,
        "mediaArchiveEnabled": settings.workers.media_archive_enabled,
        "ocrAvailable": ocr_info["available"],
        "vectorReady": vec_info["text"]["count"] > 0,
        "serverTime": int(time.time() * 1000),
    }


@router.get("/sync/identity")
def sync_identity(
    response: Response,
    _: AuthPrincipal = Depends(require_auth),
    container: AppContainer = Depends(get_container),
) -> dict[str, Any]:
    response.headers["Cache-Control"] = "no-store"
    return container.archive_db.identity()


@router.get("/sync/status")
async def get_sync_status(
    response: Response,
    _: AuthPrincipal = Depends(require_auth),
    container: AppContainer = Depends(get_container),
) -> dict[str, Any]:
    """Read-only companion status telemetry for mobile app dashboard (exposes zero secrets/admin config)."""
    report = await asyncio.to_thread(container.worker_manager.build_sync_status)
    response.headers["Cache-Control"] = "no-store"
    report.update(await asyncio.to_thread(container.archive_db.identity))
    report["version"] = __version__
    return report


@router.post("/sync/retry-failed")
async def mobile_retry_failed_queues(
    body: MobileRetryQueuePayload,
    _: ArchiveGuard | None = Depends(require_archive),
    container: AppContainer = Depends(get_container),
) -> dict[str, Any]:
    """Least-privilege mobile remote action: retries failed media/OCR/vector queue items with cooldown."""
    allowed, wait_s, counts = await asyncio.to_thread(
        container.worker_manager.retry_failed_throttled,
        body.queue,
        _RETRY_COOLDOWN_SECONDS,
    )
    if not allowed:
        raise HTTPException(
            status_code=status.HTTP_429_TOO_MANY_REQUESTS,
            detail=f"重试操作过于频繁，请 {wait_s} 秒后再试",
        )
    return {"ok": True, "queue": body.queue, "retried": counts}


def _decompress_capped_gzip(raw: bytes, max_bytes: int) -> bytes:
    with gzip.GzipFile(fileobj=__import__("io").BytesIO(raw)) as gz:
        out = bytearray()
        while True:
            chunk = gz.read(65536)
            if not chunk:
                break
            out.extend(chunk)
            if len(out) > max_bytes:
                raise HTTPException(
                    status_code=status.HTTP_413_REQUEST_ENTITY_TOO_LARGE,
                    detail="解压后的同步负载超过单批安全上限 (32 MB)",
                )
        return bytes(out)


@router.post("/sync/push")
async def sync_push(
    request: Request,
    principal: AuthPrincipal = Depends(require_auth),
    expected: ArchiveGuard | None = Depends(require_archive),
    container: AppContainer = Depends(get_container),
) -> dict[str, Any]:
    cl_header = request.headers.get("content-length", "").strip()
    if cl_header.isdigit() and int(cl_header) > MAX_PUSH_DECOMPRESSED_BYTES:
        raise HTTPException(status_code=status.HTTP_413_REQUEST_ENTITY_TOO_LARGE, detail="单批同步请求过大")

    raw_buf = bytearray()
    async for chunk in request.stream():
        raw_buf.extend(chunk)
        if len(raw_buf) > MAX_PUSH_DECOMPRESSED_BYTES:
            raise HTTPException(status_code=status.HTTP_413_REQUEST_ENTITY_TOO_LARGE, detail="单批同步请求过大")
    raw_body = bytes(raw_buf)

    content_encoding = request.headers.get("content-encoding", "").lower()
    if "gzip" in content_encoding:
        try:
            raw_body = _decompress_capped_gzip(raw_body, MAX_PUSH_DECOMPRESSED_BYTES)
        except HTTPException:
            raise
        except Exception as exc:
            raise HTTPException(status_code=status.HTTP_400_BAD_REQUEST, detail=f"gzip 解压失败: {exc}")

    content_type = request.headers.get("content-type", "").lower()
    records: list[dict[str, Any]] = []
    snapshots: list[dict[str, Any]] = []
    device_name = request.headers.get("x-device-name", principal.subject)
    protocol_version = PROTOCOL_VERSION

    if "jsonl" in content_type or "ndjson" in content_type:
        for line in raw_body.decode("utf-8", errors="replace").splitlines():
            line = line.strip()
            if not line:
                continue
            try:
                obj = json.loads(line)
            except Exception:
                continue
            if not isinstance(obj, dict):
                continue
            kind = obj.get("kind") or obj.get("_kind")
            if kind == "snapshot" or ("recordJson" in obj and "key" in obj):
                snapshots.append(obj)
            else:
                records.append(obj)
    else:
        try:
            payload = json.loads(raw_body.decode("utf-8"))
        except Exception as exc:
            raise HTTPException(status_code=status.HTTP_400_BAD_REQUEST, detail=f"JSON 解析失败: {exc}")
        if not isinstance(payload, dict):
            raise HTTPException(status_code=status.HTTP_400_BAD_REQUEST, detail="同步负载必须是 JSON 对象")
        protocol_version = int(payload.get("protocolVersion") or PROTOCOL_VERSION)
        device_name = str(payload.get("deviceName") or device_name)
        raw_recs = payload.get("records") or []
        raw_snaps = payload.get("snapshots") or []
        if not isinstance(raw_recs, list) or not isinstance(raw_snaps, list):
            raise HTTPException(status_code=status.HTTP_400_BAD_REQUEST, detail="records / snapshots 必须是数组")
        # Keep malformed entries in place so rejected indices match the sent arrays.
        records = [r if isinstance(r, dict) else {} for r in raw_recs]
        snapshots = [s if isinstance(s, dict) else {} for s in raw_snaps]

    if len(records) + len(snapshots) > 2000:
        raise HTTPException(status_code=status.HTTP_400_BAD_REQUEST, detail="单批最多推送 2000 条记录与快照")

    settings = container.settings_manager.get()
    result = await asyncio.to_thread(
        container.archive_db.upsert_batch,
        records,
        snapshots,
        device_name=device_name,
        protocol_version=protocol_version,
        fsync_wal=True,
        expected=expected,
    )
    if result["revisits"]:
        await asyncio.to_thread(container.fts_db.update_revisits, result["revisits"])
    if result["ocr_refresh_ids"]:
        await asyncio.to_thread(container.fts_db.refresh_ocr_links, container.archive_db, result["ocr_refresh_ids"])
    if result["touched_records"]:
        removed_chunks = await asyncio.to_thread(
            container.fts_db.upsert_records,
            result["touched_records"],
            chunk_size=settings.embedding.chunk_size,
            chunk_overlap=settings.embedding.chunk_overlap,
        )
        if removed_chunks:
            await asyncio.to_thread(container.vector_store.remove_text_keys, removed_chunks, flush=False)

    return {
        "ok": True,
        "protocolVersion": PROTOCOL_VERSION,
        **result["identity"],
        "recordsInserted": result["records_inserted"],
        "recordsMerged": result["records_merged"],
        "recordsUnchanged": result["records_unchanged"],
        "recordsRejected": result["records_rejected"],
        "snapshotsReceived": len(snapshots),
        "snapshotsInserted": result["snapshots_inserted"],
        "snapshotsSkipped": result["snapshots_skipped"],
        "snapshotsRejected": result["snapshots_rejected"],
        "ackedRecordKeys": result["acked_record_keys"],
        "ackedSnapshotKeys": result["acked_snapshot_keys"],
        "serverTime": result["server_time"],
    }


class ContentVerificationRequest(BaseModel):
    identities: list[VerifyIdentityItem] = Field(default_factory=list, max_length=VERIFY_BATCH_LIMIT)
    snapshotKeys: list[str] = Field(default_factory=list, max_length=VERIFY_BATCH_LIMIT)


@router.post("/sync/verify-content")
def sync_verify_content(
    body: ContentVerificationRequest,
    expected: ArchiveGuard | None = Depends(require_archive),
    container: AppContainer = Depends(get_container),
) -> dict[str, Any]:
    limit = VERIFY_BATCH_LIMIT if expected and expected.archive_id else 200
    if not 1 <= len(body.identities) + len(body.snapshotKeys) <= limit:
        raise HTTPException(status_code=422, detail=f"每批须核对 1 至 {limit} 条记录或快照")
    pairs = [(item.platform, item.platformId) for item in body.identities]
    return {
        "ok": True,
        "version": 1,
        "digests": container.archive_db.content_digests(pairs, body.snapshotKeys, expected=expected),
    }


@router.post("/sync/verify")
def sync_verify(
    body: VerifyRequest,
    _: ArchiveGuard | None = Depends(require_archive),
    container: AppContainer = Depends(get_container),
) -> dict[str, Any]:
    pairs = [(item.platform.strip(), item.platformId.strip()) for item in body.identities]
    res = container.archive_db.verify_identities(pairs)
    return {
        "ok": True,
        "allPresent": res["all_present"],
        "found": res["found"],
        "missing": res["missing"],
    }


@router.post("/import/zip")
async def import_zip_endpoint(
    file: UploadFile = File(...),
    _: AuthPrincipal = Depends(require_admin_session),
    container: AppContainer = Depends(get_container),
) -> dict[str, Any]:
    tmp_path: Path | None = None
    try:
        total_read = 0
        with tempfile.NamedTemporaryFile(delete=False, suffix=".zip") as tf:
            tmp_path = Path(tf.name)
            while True:
                chunk = await file.read(1024 * 256)
                if not chunk:
                    break
                total_read += len(chunk)
                if total_read > MAX_ZIP_UPLOAD_BYTES:
                    raise HTTPException(
                        status_code=status.HTTP_413_REQUEST_ENTITY_TOO_LARGE,
                        detail="上传的 Zip 备份超过 512 MB 上限",
                    )
                tf.write(chunk)

        settings = container.settings_manager.get()
        summary = await asyncio.to_thread(
            import_backup_zip,
            tmp_path,
            container.archive_db,
            container.fts_db,
            vector_store=container.vector_store,
            chunk_size=settings.embedding.chunk_size,
            chunk_overlap=settings.embedding.chunk_overlap,
        )
        container.worker_manager.add_alert(
            "info",
            "import",
            f"历史备份导入完成：新增 {summary['records_inserted']}、合并 {summary['records_merged']}、快照 {summary['snapshots_inserted']}",
        )
        return {"ok": True, **summary}
    except SecurityError as exc:
        raise HTTPException(status_code=status.HTTP_400_BAD_REQUEST, detail=str(exc))
    finally:
        if tmp_path is not None:
            try:
                tmp_path.unlink(missing_ok=True)
            except OSError:
                pass


def _cleanup_temp_file(path: Path) -> None:
    try:
        path.unlink(missing_ok=True)
    except OSError:
        pass


@router.get("/export/archive")
async def export_archive_zip(
    _: AuthPrincipal = Depends(require_admin_session),
    container: AppContainer = Depends(get_container),
) -> FileResponse:
    with tempfile.NamedTemporaryFile(delete=False, suffix=".zip") as tf:
        tmp_path = Path(tf.name)
    try:
        await asyncio.to_thread(write_backup_zip, container.archive_db, tmp_path)
    except Exception:
        _cleanup_temp_file(tmp_path)
        raise
    filename = f"index_record_nas_archive_{int(time.time())}.zip"
    return FileResponse(
        path=str(tmp_path),
        media_type="application/zip",
        filename=filename,
        background=BackgroundTask(_cleanup_temp_file, tmp_path),
    )


@router.get("/export/markdown")
async def export_markdown_zip(
    limit: int = 2000,
    _: AuthPrincipal = Depends(require_admin_session),
    container: AppContainer = Depends(get_container),
) -> FileResponse:
    capped = max(1, min(10000, limit))
    with tempfile.NamedTemporaryFile(delete=False, suffix=".zip") as tf:
        tmp_path = Path(tf.name)
    try:
        await asyncio.to_thread(write_markdown_bundle_zip, container.archive_db, tmp_path, capped)
    except Exception:
        _cleanup_temp_file(tmp_path)
        raise
    filename = f"index_record_markdown_{int(time.time())}.zip"
    return FileResponse(
        path=str(tmp_path),
        media_type="application/zip",
        filename=filename,
        background=BackgroundTask(_cleanup_temp_file, tmp_path),
    )
