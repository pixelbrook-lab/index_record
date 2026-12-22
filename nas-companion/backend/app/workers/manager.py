from __future__ import annotations

import asyncio
import logging
import os
import shutil
import threading
import time
from collections import deque
from datetime import datetime
from pathlib import Path
from typing import Any

from app.config import DataPaths, SettingsManager, atomic_write_text
from app.db.archive_db import ArchiveDB
from app.db.fts_db import SearchFtsDB
from app.search.embedder import EmbeddingClient
from app.search.vector_store import VectorStoreManager
from app.workers.media_worker import MediaWorker
from app.workers.ocr_worker import OcrWorker
from app.workers.vector_worker import VectorWorker

logger = logging.getLogger("index_record_nas.worker_manager")


_DIR_SIZE_CACHE: dict[str, tuple[float, int]] = {}
_DIR_SIZE_TTL_SECONDS = 30.0


def _dir_size_bytes(directory: Path) -> int:
    key = str(directory)
    now = time.monotonic()
    cached = _DIR_SIZE_CACHE.get(key)
    if cached is not None and (now - cached[0]) < _DIR_SIZE_TTL_SECONDS:
        return cached[1]
    total = 0
    if not directory.exists():
        _DIR_SIZE_CACHE[key] = (now, 0)
        return 0
    for root, _, files in os.walk(directory):
        for name in files:
            try:
                total += (Path(root) / name).stat().st_size
            except OSError:
                pass
    _DIR_SIZE_CACHE[key] = (now, total)
    return total


class ThumbnailUsage:
    """Never walk thousands of cold NAS files on the status or health request path."""

    def __init__(self, paths: DataPaths) -> None:
        self._directory = paths.media_thumb_dir
        self._cache = paths.db_dir / "thumbnail-usage.cache"
        self._lock = threading.Lock()
        self._running = False
        self._next_refresh = 0.0
        self._bytes: int | None = None
        try:
            self._bytes = max(0, int(self._cache.read_text(encoding="ascii")))
        except (OSError, ValueError):
            pass

    def read(self) -> tuple[int, bool]:
        with self._lock:
            if not self._running and time.monotonic() >= self._next_refresh:
                self._running = True
                try:
                    threading.Thread(target=self._refresh, name="thumbnail-usage", daemon=True).start()
                except RuntimeError:
                    self._running = False
                    self._next_refresh = time.monotonic() + 60
            return self._bytes or 0, self._running or self._bytes is None

    def _refresh(self) -> None:
        result = None
        try:
            result = _dir_size_bytes(self._directory)
            if result != self._bytes:
                atomic_write_text(self._cache, str(result))
        except OSError as exc:
            logger.warning("Could not refresh thumbnail usage: %s", exc)
        finally:
            with self._lock:
                if result is not None:
                    self._bytes = result
                # Start the TTL *after* the walk, even if it took several minutes.
                self._next_refresh = time.monotonic() + (900 if result is not None else 60)
                self._running = False


class WorkerManager:
    """Coordinates media, OCR, vector, and daily backup workers with semaphore caps & live health telemetry."""

    def __init__(
        self,
        paths: DataPaths,
        settings_manager: SettingsManager,
        archive_db: ArchiveDB,
        fts_db: SearchFtsDB,
        vector_store: VectorStoreManager,
        embedder: EmbeddingClient,
        *,
        media_worker: MediaWorker | None = None,
        ocr_worker: OcrWorker | None = None,
    ):
        self.paths = paths
        self._thumbnail_usage = ThumbnailUsage(paths)
        self.settings_manager = settings_manager
        self.archive_db = archive_db
        self.fts_db = fts_db
        self.vector_store = vector_store
        self.embedder = embedder

        self._alerts_lock = threading.Lock()
        self._alerts: deque[dict[str, Any]] = deque(maxlen=100)
        self._retry_lock = threading.Lock()
        self._last_mobile_retry_ts: float = 0.0
        self._paused: dict[str, bool] = {"media": False, "ocr": False, "vector": False}
        self._tasks: list[asyncio.Task] = []
        self._shadow_task: asyncio.Task | None = None
        self._stop_event = asyncio.Event()
        self._started = False
        self._last_backup_day = ""
        self._next_backup_retry_ts: float = 0.0
        self._started_at = int(time.time() * 1000)

        self.media_worker = media_worker or MediaWorker(
            paths, archive_db, on_alert=self.add_alert,
            on_bytes_changed=lambda mids: fts_db.refresh_ocr_links(archive_db, mids),
        )
        self.ocr_worker = ocr_worker or OcrWorker(paths, archive_db, fts_db, on_alert=self.add_alert)
        self.vector_worker = VectorWorker(paths, archive_db, fts_db, vector_store, embedder, on_alert=self.add_alert)

    def add_alert(self, level: str, component: str, message: str) -> None:
        entry = {
            "timestamp": int(time.time() * 1000),
            "level": level.lower(),
            "component": component,
            "message": message[:300],
        }
        with self._alerts_lock:
            self._alerts.appendleft(entry)
        log_fn = getattr(logger, "warning" if level == "warn" else ("error" if level == "error" else "info"), logger.info)
        log_fn("[%s] %s", component, message)

    def get_alerts(self) -> list[dict[str, Any]]:
        with self._alerts_lock:
            return list(self._alerts)

    def _effective_concurrency(self, base: int) -> int:
        s = self.settings_manager.get().workers
        if not s.night_boost_enabled:
            return max(1, base)
        hour = datetime.now().hour
        in_window = (
            (s.night_start_hour <= hour < s.night_end_hour)
            if s.night_start_hour <= s.night_end_hour
            else (hour >= s.night_start_hour or hour < s.night_end_hour)
        )
        return max(1, base * s.night_concurrency_multiplier) if in_window else max(1, base)

    async def start(self) -> None:
        if self._started:
            return
        self._stop_event.clear()
        self._started = True
        self._tasks = [
            asyncio.create_task(self._media_loop(), name="worker-media"),
            asyncio.create_task(self._ocr_loop(), name="worker-ocr"),
            asyncio.create_task(self._vector_loop(), name="worker-vector"),
            asyncio.create_task(self._backup_loop(), name="worker-backup"),
        ]

    async def stop(self) -> None:
        if not self._started:
            return
        self._stop_event.set()
        for t in self._tasks:
            t.cancel()
        if self._shadow_task and not self._shadow_task.done():
            self._shadow_task.cancel()
        await asyncio.gather(*self._tasks, return_exceptions=True)
        self._tasks.clear()
        try:
            await asyncio.to_thread(self.vector_store.flush_all)
        except Exception as exc:
            logger.warning("Failed to flush vector store on shutdown: %s", exc)
        self._started = False

    def pause(self, queue_name: str = "all") -> dict[str, bool]:
        if queue_name == "all":
            for k in self._paused:
                self._paused[k] = True
        elif queue_name in self._paused:
            self._paused[queue_name] = True
        return dict(self._paused)

    def resume(self, queue_name: str = "all") -> dict[str, bool]:
        if queue_name == "all":
            for k in self._paused:
                self._paused[k] = False
        elif queue_name in self._paused:
            self._paused[queue_name] = False
        return dict(self._paused)

    def retry_failed(self, queue_name: str = "all") -> dict[str, int]:
        now = int(time.time() * 1000)

        def _tx(conn):
            counts = {"media": 0, "ocr": 0, "vector": 0}
            if queue_name in ("all", "media"):
                # Retry both FAILED and recoverable historical GONE caused by transient DNS or HEIF decoder gaps
                # Preserve SKIPPED on unlinked orphan/emoticon rows so they never stall OCR/vision queues
                cur = conn.execute(
                    """
                    UPDATE media_map
                    SET status = 'PENDING',
                        ocr_status = CASE
                            WHEN EXISTS (SELECT 1 FROM record_media rm WHERE rm.media_id = media_map.id)
                             AND LOWER(url) NOT LIKE '%/image/smiley/%'
                            THEN 'PENDING' ELSE 'SKIPPED'
                        END,
                        vision_status = CASE
                            WHEN EXISTS (SELECT 1 FROM record_media rm WHERE rm.media_id = media_map.id)
                             AND LOWER(url) NOT LIKE '%/image/smiley/%'
                            THEN 'PENDING' ELSE 'SKIPPED'
                        END,
                        retry_count = 0, next_retry_at = 0, last_error = '', updated_at = ?
                    WHERE status = 'FAILED'
                       OR (status = 'GONE' AND (last_error LIKE 'DNS 解析失败%' OR last_error LIKE '无效或损坏的图片文件%' OR last_error LIKE '图片像素超限%'))
                    """,
                    (now,),
                )
                counts["media"] = cur.rowcount
            if queue_name in ("all", "ocr"):
                cur = conn.execute(
                    "UPDATE media_map SET ocr_status = 'PENDING', last_error = '', updated_at = ? WHERE ocr_status = 'FAILED' AND status = 'DONE'",
                    (now,),
                )
                counts["ocr"] = cur.rowcount
            if queue_name in ("all", "vector"):
                cur = conn.execute(
                    "UPDATE vector_status SET status = 'PENDING', last_error = '', updated_at = ? WHERE status = 'FAILED'",
                    (now,),
                )
                cur_vis = conn.execute(
                    "UPDATE media_map SET vision_status = 'PENDING', last_error = '', updated_at = ? WHERE vision_status = 'FAILED' AND status = 'DONE'",
                    (now,),
                )
                counts["vector"] = cur.rowcount + cur_vis.rowcount
            return counts

        result = self.archive_db.write(_tx)
        self.add_alert("info", "queue", f"触发失败项重试 ({queue_name}): {result}")
        return result

    def retry_failed_throttled(self, queue_name: str = "all", cooldown_seconds: float = 10.0) -> tuple[bool, int, dict[str, int]]:
        with self._retry_lock:
            now = time.monotonic()
            elapsed = now - self._last_mobile_retry_ts
            if self._last_mobile_retry_ts > 0 and elapsed < cooldown_seconds:
                wait_s = max(1, int(cooldown_seconds - elapsed + 0.99))
                return False, wait_s, {}
            self._last_mobile_retry_ts = now
        return True, 0, self.retry_failed(queue_name)

    def trigger_shadow_vector_rebuild(self) -> dict[str, Any]:
        if self._shadow_task is not None and not self._shadow_task.done():
            return {"started": False, "message": "已有后台影子向量重建任务正在进行"}
        settings = self.settings_manager.get()
        if settings.embedding.provider == "disabled":
            return {"started": False, "message": "文本向量模型当前处于禁用状态"}

        async def _runner():
            try:
                await self.vector_worker.rebuild_text_shadow(self.settings_manager.get())
            except Exception as exc:
                logger.warning("Background shadow rebuild failed: %s", exc)

        try:
            loop = asyncio.get_running_loop()
        except RuntimeError:
            return {"started": False, "message": "当前事件循环未就绪，稍后将由后台任务自动处理"}
        self._shadow_task = loop.create_task(_runner(), name="shadow-vector-rebuild")
        return {"started": True, "message": "已启动后台影子向量索引重建（重建期间旧索引持续可用）"}

    async def _sleep_or_stop(self, seconds: float) -> bool:
        try:
            await asyncio.wait_for(self._stop_event.wait(), timeout=seconds)
            return True
        except TimeoutError:
            return False

    async def _media_loop(self) -> None:
        while not self._stop_event.is_set():
            settings = self.settings_manager.get()
            if self._paused["media"] or not settings.workers.media_archive_enabled:
                if await self._sleep_or_stop(2.0):
                    break
                continue
            concurrency = self._effective_concurrency(settings.workers.media_concurrency)
            batch = self.media_worker.pick_pending_batch(limit=concurrency * 2)
            if not batch:
                if await self._sleep_or_stop(2.5):
                    break
                continue
            sem = asyncio.Semaphore(concurrency)

            async def _run_one(item):
                async with sem:
                    await self.media_worker.fetch_and_archive_url(item["url"], settings, media_id=int(item["id"]))

            results = await asyncio.gather(*(_run_one(it) for it in batch), return_exceptions=True)
            unhandled = [r for r in results if isinstance(r, BaseException) and not isinstance(r, asyncio.CancelledError)]
            if unhandled:
                logger.error("Unhandled exception in _media_loop (%d item(s)): %r", len(unhandled), unhandled[0])
                if await self._sleep_or_stop(5.0):
                    break

    async def _ocr_loop(self) -> None:
        while not self._stop_event.is_set():
            settings = self.settings_manager.get()
            if self._paused["ocr"] or not settings.workers.ocr_enabled:
                if await self._sleep_or_stop(3.0):
                    break
                continue
            ocr_info = self.ocr_worker.status_info()
            if not ocr_info["available"]:
                if await self._sleep_or_stop(15.0):
                    break
                continue
            concurrency = self._effective_concurrency(settings.workers.ocr_concurrency)
            batch = self.ocr_worker.pick_pending_batch(limit=concurrency * 2)
            if not batch:
                try:
                    self.ocr_worker.evict_idle(idle_seconds=180.0)
                except Exception:
                    pass
                if await self._sleep_or_stop(3.0):
                    break
                continue
            sem = asyncio.Semaphore(concurrency)

            async def _run_one(item):
                async with sem:
                    await self.ocr_worker.process_media_item(item)
                    await asyncio.sleep(0.05)

            results = await asyncio.gather(*(_run_one(it) for it in batch), return_exceptions=True)
            unhandled = [r for r in results if isinstance(r, BaseException) and not isinstance(r, asyncio.CancelledError)]
            if unhandled:
                logger.error("Unhandled exception in _ocr_loop (%d item(s)): %r", len(unhandled), unhandled[0])
                if await self._sleep_or_stop(5.0):
                    break

    async def _vector_loop(self) -> None:
        while not self._stop_event.is_set():
            settings = self.settings_manager.get()
            if self._paused["vector"]:
                if await self._sleep_or_stop(3.0):
                    break
                continue
            shadow_active = self.vector_store.active_info()["shadow_rebuild"]["active"]
            if shadow_active:
                if await self._sleep_or_stop(2.0):
                    break
                continue

            did_work = False
            concurrency = self._effective_concurrency(settings.workers.vector_concurrency)

            if settings.embedding.provider != "disabled":
                batch_limit = max(32, concurrency * 24)
                rec_batch = self.vector_worker.pick_pending_records(limit=batch_limit)
                if rec_batch:
                    did_work = True
                    await self.vector_worker.process_text_batch(rec_batch, settings)

            if settings.vision.provider != "disabled" and settings.vision.model.strip():
                vis_batch = self.vector_worker.pick_pending_vision(limit=concurrency)
                if vis_batch:
                    did_work = True
                    sem = asyncio.Semaphore(concurrency)

                    async def _run_vis(it):
                        async with sem:
                            await self.vector_worker.process_vision_item(it, settings)

                    results = await asyncio.gather(*(_run_vis(v) for v in vis_batch), return_exceptions=True)
                    unhandled = [
                        r for r in results if isinstance(r, BaseException) and not isinstance(r, asyncio.CancelledError)
                    ]
                    if unhandled:
                        logger.error("Unhandled exception in _vector_loop (%d item(s)): %r", len(unhandled), unhandled[0])
                        if await self._sleep_or_stop(5.0):
                            break

            if not did_work:
                try:
                    await asyncio.to_thread(self.vector_store.flush_all)
                    self.embedder.evict_idle_models(idle_seconds=180.0)
                except Exception:
                    pass
                if await self._sleep_or_stop(3.0):
                    break

    async def _backup_loop(self) -> None:
        while not self._stop_event.is_set():
            settings = self.settings_manager.get()
            today = datetime.now().strftime("%Y-%m-%d")
            now_mono = time.monotonic()
            if (
                settings.backup.daily_backup_enabled
                and self._last_backup_day != today
                and now_mono >= self._next_backup_retry_ts
            ):
                existing_today = list(self.paths.backup_dir.glob(f"archive_{today.replace('-', '')}_*.sqlite"))
                if existing_today:
                    self._last_backup_day = today
                else:
                    try:
                        path = await asyncio.to_thread(
                            self.archive_db.backup_online,
                            self.paths.backup_dir,
                            settings.backup.retain_count,
                        )
                        self._last_backup_day = today
                        self._next_backup_retry_ts = 0.0
                        self.add_alert("info", "backup", f"每日自动在线热备完成: {path.name}")
                    except Exception as exc:
                        # Retry after 30 minutes instead of giving up for the entire day
                        self._next_backup_retry_ts = time.monotonic() + 1800.0
                        self.add_alert("error", "backup", f"自动在线热备失败（30 分钟后自动重试）: {exc}")
            if await self._sleep_or_stop(300.0):
                break

    def build_health_report(self) -> dict[str, Any]:
        settings = self.settings_manager.get()
        counts = self.archive_db.get_counts_and_stats()
        vec_info = self.vector_store.active_info()
        ocr_info = self.ocr_worker.status_info()
        breakers = self.media_worker.breaker.active_breakers()

        archive_bytes = self.paths.archive_db.stat().st_size if self.paths.archive_db.is_file() else 0
        fts_bytes = self.paths.fts_db.stat().st_size if self.paths.fts_db.is_file() else 0
        vectors_bytes = _dir_size_bytes(self.paths.vectors_dir)
        media_orig_bytes = int(counts["media"].get("bytes") or 0)
        media_thumb_bytes, pending_thumb_size = self._thumbnail_usage.read()
        backups = sorted(self.paths.backup_dir.glob("archive_*.sqlite"), key=lambda p: p.stat().st_mtime, reverse=True)
        backups_bytes = sum(b.stat().st_size for b in backups)
        logs_bytes = _dir_size_bytes(self.paths.logs_dir)

        disk = shutil.disk_usage(str(self.paths.root))
        disk_free_pct = round((disk.free / disk.total) * 100.0, 1) if disk.total > 0 else 0.0

        # 6 Core Health Indicators
        checks = [
            {
                "id": "archive_db",
                "label": "权威归档库 (WAL)",
                "status": "ok",
                "detail": f"{counts['records']} 条记录 · {counts['snapshots']} 份快照",
            },
            {
                "id": "fts_index",
                "label": "FTS5 精确检索库",
                "status": "ok",
                "detail": f"派生索引正常 ({round(fts_bytes / (1024 * 1024), 2)} MB)",
            },
            {
                "id": "vector_engine",
                "label": "向量模型与索引",
                "status": (
                    "warn"
                    if vec_info["shadow_rebuild"]["active"] or counts["vectors"]["failed"] > 0
                    else ("ok" if settings.embedding.provider != "disabled" else "idle")
                ),
                "detail": (
                    f"影子重建中 {vec_info['shadow_rebuild']['processed']}/{vec_info['shadow_rebuild']['total']}"
                    if vec_info["shadow_rebuild"]["active"]
                    else (
                        f"{settings.embedding.provider} · {vec_info['text']['count']} 块 (dim={vec_info['text']['dimensions']})"
                        if settings.embedding.provider != "disabled"
                        else "未启用外部/本地向量模型（仅精确与 OCR）"
                    )
                ),
            },
            {
                "id": "media_archiver",
                "label": "原图归档与防盗链",
                "status": "warn" if breakers or counts["media"]["failed"] > 0 else "ok",
                "detail": (
                    f"{len(breakers)} 个域名熔断冷却中"
                    if breakers
                    else f"已归档 {counts['media']['done']}/{counts['media']['total']} · 失效 {counts['media']['gone']}"
                ),
            },
            {
                "id": "ocr_engine",
                "label": "RapidOCR 识图管道",
                "status": "ok" if (ocr_info["available"] and settings.workers.ocr_enabled) else "idle",
                "detail": (
                    f"已识别 {counts['ocr']['done']} 张 · 待处理 {counts['ocr']['pending']}"
                    if ocr_info["available"]
                    else "可选 OCR 引擎未安装（不影响其余功能）"
                ),
            },
            {
                "id": "storage_backup",
                "label": "磁盘余量与热备",
                "status": "error" if disk_free_pct < 5.0 else ("warn" if disk_free_pct < 12.0 else "ok"),
                "detail": f"剩余 {round(disk.free / (1024**3), 1)} GB ({disk_free_pct}%) · 热备 {len(backups)} 份",
            },
        ]

        return {
            "uptime_seconds": max(0, int((int(time.time() * 1000) - self._started_at) / 1000)),
            "checks": checks,
            "queues": {
                "paused": dict(self._paused),
                "ingest": {
                    "archive_id": counts.get("archive_id", ""),
                    "records": counts["records"],
                    "snapshots": counts["snapshots"],
                    "last_sync": counts["last_sync"],
                },
                "media": counts["media"],
                "ocr": counts["ocr"],
                "vector": {
                    **counts["vectors"],
                    "vision": counts["vision"],
                    "active_index": vec_info,
                },
            },
            "circuit_breakers": breakers,
            "storage": {
                "thumbnail_size_pending": pending_thumb_size,
                "total_data_bytes": archive_bytes + fts_bytes + vectors_bytes + media_orig_bytes + media_thumb_bytes + backups_bytes + logs_bytes,
                "breakdown": {
                    "archive_db": archive_bytes,
                    "fts_db": fts_bytes,
                    "vectors": vectors_bytes,
                    "media_orig": media_orig_bytes,
                    "media_thumb": media_thumb_bytes,
                    "backups": backups_bytes,
                    "logs": logs_bytes,
                },
                "disk_total_bytes": disk.total,
                "disk_free_bytes": disk.free,
                "backups": [
                    {"name": b.name, "size": b.stat().st_size, "modified_at": int(b.stat().st_mtime * 1000)}
                    for b in backups[:14]
                ],
                "by_platform": counts["by_platform"],
            },
            "alerts": self.get_alerts(),
        }

    def build_sync_status(self) -> dict[str, Any]:
        """Sanitized read-only telemetry payload for mobile companion dashboard (Bearer Token safe)."""
        settings = self.settings_manager.get()
        counts = self.archive_db.get_counts_and_stats(include_platform_breakdown=False)
        vec_info = self.vector_store.active_info()
        ocr_info = self.ocr_worker.status_info()
        breakers = self.media_worker.breaker.active_breakers()
        disk = shutil.disk_usage(str(self.paths.root))
        disk_free_pct = round((disk.free / disk.total) * 100.0, 1) if disk.total > 0 else 0.0

        archive_bytes = self.paths.archive_db.stat().st_size if self.paths.archive_db.is_file() else 0
        fts_bytes = self.paths.fts_db.stat().st_size if self.paths.fts_db.is_file() else 0
        vectors_bytes = _dir_size_bytes(self.paths.vectors_dir)
        media_orig_bytes = int(counts["media"].get("bytes") or 0)
        media_thumb_bytes, pending_thumb_size = self._thumbnail_usage.read()
        total_data_bytes = archive_bytes + fts_bytes + vectors_bytes + media_orig_bytes + media_thumb_bytes

        shadow = vec_info["shadow_rebuild"]
        media_c = counts["media"]
        ocr_c = counts["ocr"]
        vec_c = counts["vectors"]
        total_failed = int(media_c["failed"]) + int(ocr_c["failed"]) + int(vec_c["failed"])
        total_pending = int(media_c["pending"]) + int(ocr_c["pending"]) + int(vec_c["pending"])
        last_sync = counts["last_sync"]

        if disk_free_pct < 5.0:
            overall = "error"
        elif shadow["active"] or total_pending > 0:
            overall = "busy" if total_failed == 0 else "warn"
        elif total_failed > 0 or breakers or disk_free_pct < 12.0:
            overall = "warn"
        else:
            overall = "ok"

        return {
            "ok": True,
            "uptimeSeconds": max(0, int((int(time.time() * 1000) - self._started_at) / 1000)),
            "overallStatus": overall,
            "recordsCount": int(counts["records"]),
            "snapshotsCount": int(counts["snapshots"]),
            "lastBatch": last_sync,
            "lastSyncAt": int(last_sync["created_at"]) if isinstance(last_sync, dict) and last_sync.get("created_at") else 0,
            "lastSyncDevice": str(last_sync.get("device_name") or "") if isinstance(last_sync, dict) else "",
            "paused": dict(self._paused),
            "media": {
                "enabled": settings.workers.media_archive_enabled,
                "total": int(media_c["total"]),
                "done": int(media_c["done"]),
                "pending": int(media_c["pending"]),
                "failed": int(media_c["failed"]),
                "failureReasons": media_c.get("failureReasons", {}),
                "gone": int(media_c["gone"]),
                "bytes": media_orig_bytes,
                "activeBreakers": len(breakers),
            },
            "ocr": {
                "available": bool(ocr_info["available"]),
                "enabled": bool(settings.workers.ocr_enabled),
                "done": int(ocr_c["done"]),
                "pending": int(ocr_c["pending"]),
                "failed": int(ocr_c["failed"]),
            },
            "vector": {
                "provider": settings.embedding.provider,
                "model": settings.embedding.model if settings.embedding.provider != "disabled" else "",
                "dimensions": int(vec_info["text"]["dimensions"]),
                "activeChunks": int(vec_info["text"]["count"]),
                "done": int(vec_c["done"]),
                "pending": int(vec_c["pending"]),
                "failed": int(vec_c["failed"]),
                "shadowActive": bool(shadow["active"]),
                "shadowProcessed": int(shadow["processed"]),
                "shadowTotal": int(shadow["total"]),
                "shadowError": str(shadow["last_error"] or ""),
            },
            "storage": {
                "totalDataBytes": total_data_bytes,
                "thumbnailSizePending": pending_thumb_size,
                "diskTotalBytes": disk.total,
                "diskFreeBytes": disk.free,
                "diskFreePct": disk_free_pct,
            },
            "serverTime": int(time.time() * 1000),
        }
