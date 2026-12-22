from __future__ import annotations

import asyncio
import logging
import os
import threading
import time
from collections.abc import Callable
from pathlib import Path
from typing import Any

import numpy as np
from PIL import Image, ImageOps

from app.config import DataPaths
from app.db.archive_db import ArchiveDB
from app.db.fts_db import SearchFtsDB
from app.search.embedder import trim_process_memory
from app.security import safe_media_path

logger = logging.getLogger("index_record_nas.ocr_worker")


def _ocr_input(image_path: Path) -> str | np.ndarray:
    """Bound large inputs before colour conversion and return an owned BGR array."""
    with Image.open(image_path) as img:
        orientation = img.getexif().get(274, 1)
        # Size constraints apply after EXIF rotation. Resize in the source axes
        # first so a 90-degree rotation never needs a full-size second buffer.
        bounds = (3072, 2048) if orientation in (5, 6, 7, 8) else (2048, 3072)
        if img.width <= bounds[0] and img.height <= bounds[1] and orientation == 1:
            return str(image_path)
        if img.format == "JPEG":
            ratio = min(1.0, bounds[0] / img.width, bounds[1] / img.height)
            img.draft("RGB", tuple(max(1, round(px * ratio)) for px in img.size))
        img.thumbnail(bounds, Image.Resampling.BILINEAR)
        ImageOps.exif_transpose(img, in_place=True)
        if img.mode == "RGB":
            return np.asarray(img)[:, :, ::-1].copy()
        with img.convert("RGB") as rgb:
            return np.asarray(rgb)[:, :, ::-1].copy()


class OcrWorker:
    """Worker 2: RapidOCR image text recognizer (gracefully degrades if RapidOCR package is absent)."""

    def __init__(
        self,
        paths: DataPaths,
        archive_db: ArchiveDB,
        fts_db: SearchFtsDB,
        *,
        ocr_runner: Callable[[Path], str] | None = None,
        on_alert: Callable[[str, str, str], None] | None = None,
    ):
        self.paths = paths
        self.archive_db = archive_db
        self.fts_db = fts_db
        self._custom_runner = ocr_runner
        self._engine_lock = threading.Lock()
        self._engine: Any = None
        self._engine_checked = False
        self._engine_available = ocr_runner is not None
        self._engine_error = ""
        self._last_used: float = 0.0
        self._processed_since_reset: int = 0
        self._running = 0
        self._reset_every_n: int = max(30, int(os.environ.get("OCR_RESET_EVERY_N", "120") or "120"))
        self.on_alert = on_alert

    def status_info(self) -> dict[str, Any]:
        if not self._engine_checked and self._custom_runner is None:
            self._check_availability_only()
        return {
            "available": self._engine_available,
            "engine": "custom" if self._custom_runner else ("rapidocr_onnxruntime" if self._engine_available else "unavailable"),
            "error": self._engine_error,
        }

    def _check_availability_only(self) -> None:
        with self._engine_lock:
            if self._engine_checked:
                return
            self._engine_checked = True
            try:
                import rapidocr_onnxruntime  # noqa: F401

                self._engine_available = True
                self._engine_error = ""
            except Exception as exc:
                self._engine = None
                self._engine_available = False
                self._engine_error = f"RapidOCR 未安装或初始化失败: {exc}"

    def _ensure_engine_loaded(self) -> Any:
        with self._engine_lock:
            if self._engine is not None:
                self._last_used = time.monotonic()
                return self._engine
            self._engine_checked = True
            try:
                from rapidocr_onnxruntime import RapidOCR

                threads = max(1, min(4, int(os.environ.get("OCR_INTRA_THREADS", "2") or "2")))
                # A short-side minimum can upscale tall screenshots by an order of
                # magnitude even after thumbnailing. Bound the detector's long edge.
                init_kwargs: dict[str, Any] = {
                    "intra_op_num_threads": threads, "inter_op_num_threads": 1,
                    "det_limit_type": "max", "max_side_len": 1600, "rec_batch_num": 3,
                }
                try:
                    self._engine = RapidOCR(**init_kwargs, det_use_cuda=False, cls_use_cuda=False, rec_use_cuda=False)
                except TypeError:
                    self._engine = RapidOCR(**init_kwargs)
                self._engine_available = True
                self._engine_error = ""
                self._last_used = time.monotonic()
                self._processed_since_reset = 0
                return self._engine
            except Exception as exc:
                self._engine = None
                self._engine_available = False
                self._engine_error = f"RapidOCR 未安装或初始化失败: {exc}"
                return None

    def evict_idle(self, idle_seconds: float = 180.0) -> bool:
        """Release RapidOCR ONNX sessions after idle period to minimize standby RAM."""
        with self._engine_lock:
            if self._engine is None or self._running:
                return False
            if self._last_used > 0.0 and (time.monotonic() - self._last_used) >= idle_seconds:
                self._engine = None
                self._last_used = 0.0
            else:
                return False
        trim_process_memory()
        logger.info("Evicted idle RapidOCR engine and trimmed heap")
        return True

    def _run_sync(self, image_path: Path) -> str:
        if self._custom_runner is not None:
            return (self._custom_runner(image_path) or "").strip()
        with self._engine_lock:
            self._running += 1
        try:
            # Keep the engine, image buffers and results out of this frame when trimming.
            return self._recognize(image_path)
        finally:
            should_recycle = False
            with self._engine_lock:
                self._running -= 1
                if self._engine is not None:
                    self._last_used = time.monotonic()
                    self._processed_since_reset += 1
                    if not self._running and self._processed_since_reset >= self._reset_every_n:
                        self._engine = None
                        self._processed_since_reset = 0
                        should_recycle = True
            if should_recycle:
                trim_process_memory()
                logger.info("Recycled RapidOCR engine after %d images to cap ONNX arena memory", self._reset_every_n)

    def _recognize(self, image_path: Path) -> str:
        engine = self._ensure_engine_loaded()
        if not self._engine_available or engine is None:
            raise RuntimeError(self._engine_error or "RapidOCR 不可用")
        result, _ = engine(_ocr_input(image_path))
        if not result:
            return ""
        lines: list[str] = []
        for item in result:
            if isinstance(item, (list, tuple)) and len(item) >= 2 and isinstance(item[1], str):
                text = item[1].strip()
                if text:
                    lines.append(text)
        return "\n".join(lines)

    def pick_pending_batch(self, limit: int = 4) -> list[dict[str, Any]]:
        return self.archive_db.read(
            lambda conn: [
                dict(r)
                for r in conn.execute(
                    """
                    SELECT m.id, m.url, m.sha256, m.ext
                    FROM media_map m
                    WHERE m.status = 'DONE' AND m.ocr_status = 'PENDING' AND m.sha256 != ''
                      AND EXISTS (SELECT 1 FROM record_media rm WHERE rm.media_id = m.id)
                    ORDER BY m.id ASC LIMIT ?
                    """,
                    (int(limit),),
                ).fetchall()
            ]
        )

    async def process_media_item(self, item: dict[str, Any]) -> bool:
        media_id = int(item["id"])
        sha256_hex = str(item["sha256"])
        ext = str(item["ext"])
        try:
            img_path = safe_media_path(self.paths.media_orig_dir, sha256_hex, ext)
            if not img_path.is_file():
                raise FileNotFoundError("归档原图文件缺失")
            ocr_text = await asyncio.to_thread(self._run_sync, img_path)
            now = int(time.time() * 1000)

            def _commit(conn):
                return conn.execute(
                    """UPDATE media_map SET ocr_status='DONE', ocr_text=?, last_error='', updated_at=?
                       WHERE id=? AND status='DONE' AND sha256=?""",
                    (ocr_text, now, media_id, sha256_hex),
                ).rowcount

            if not await self.archive_db.write_async(_commit):
                return False  # A newer image was stored while recognition was running.
            await asyncio.to_thread(self.fts_db.refresh_ocr_links, self.archive_db, [media_id])
            return True
        except Exception as exc:
            err = str(exc)
            now = int(time.time() * 1000)
            failed = await self.archive_db.write_async(
                lambda conn: conn.execute(
                    """UPDATE media_map SET ocr_status='FAILED', last_error=?, updated_at=?
                       WHERE id=? AND status='DONE' AND sha256=?""",
                    (err[:300], now, media_id, sha256_hex),
                ).rowcount
            )
            if failed and self.on_alert:
                self.on_alert("warn", "ocr", f"OCR 处理失败 (media #{media_id}): {err[:160]}")
            return False
