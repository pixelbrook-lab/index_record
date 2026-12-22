from __future__ import annotations

import asyncio
import logging
import time
from collections.abc import Callable
from typing import Any

from app.config import AppSettings, DataPaths, EmbeddingSettings
from app.db.archive_db import ArchiveDB
from app.db.fts_db import SearchFtsDB, deterministic_chunk_id
from app.search.embedder import EmbeddingClient
from app.search.tokenizer import chunk_text
from app.search.vector_store import VectorStoreManager
from app.security import safe_media_path

logger = logging.getLogger("index_record_nas.vector_worker")


def _iter_embed_batches(
    texts: list[str],
    cids: list[int],
    cfg: EmbeddingSettings,
) -> list[tuple[list[str], list[int]]]:
    """
    Pack texts into provider-safe sub-batches so Ollama bge-m3 never exceeds n_batch=2048 tokens.
    """
    if not texts:
        return []
    is_ollama = cfg.provider == "ollama"
    max_items = 16 if is_ollama else 64
    max_chars = 1600 if is_ollama else 32000
    max_single = 1500 if is_ollama else 8000

    batches: list[tuple[list[str], list[int]]] = []
    cur_t: list[str] = []
    cur_c: list[int] = []
    cur_chars = 0
    for text, cid in zip(texts, cids):
        safe_text = text[:max_single] if len(text) > max_single else text
        tlen = len(safe_text)
        if cur_t and (len(cur_t) >= max_items or cur_chars + tlen > max_chars):
            batches.append((cur_t, cur_c))
            cur_t = []
            cur_c = []
            cur_chars = 0
        cur_t.append(safe_text)
        cur_c.append(cid)
        cur_chars += tlen
    if cur_t:
        batches.append((cur_t, cur_c))
    return batches


class VectorWorker:
    """Worker 3: Incremental chunk/vision embedding + zero-downtime Shadow Index rebuild."""

    def __init__(
        self,
        paths: DataPaths,
        archive_db: ArchiveDB,
        fts_db: SearchFtsDB,
        vector_store: VectorStoreManager,
        embedder: EmbeddingClient,
        *,
        on_alert: Callable[[str, str, str], None] | None = None,
    ):
        self.paths = paths
        self.archive_db = archive_db
        self.fts_db = fts_db
        self.vector_store = vector_store
        self.embedder = embedder
        self.on_alert = on_alert
        self._vision_commit = asyncio.Lock()

    def _emit_alert(self, level: str, message: str) -> None:
        if self.on_alert:
            self.on_alert(level, "vector", message)

    def pick_pending_records(self, limit: int = 8) -> list[dict[str, Any]]:
        return self.archive_db.read(
            lambda conn: [
                dict(r)
                for r in conn.execute(
                    """
                    SELECT r.id, r.title, r.plain_text, r.content
                    FROM vector_status v
                    JOIN records r ON r.id = v.record_id
                    WHERE v.status = 'PENDING'
                    ORDER BY r.id ASC LIMIT ?
                    """,
                    (int(limit),),
                ).fetchall()
            ]
        )

    def pick_pending_vision(self, limit: int = 4) -> list[dict[str, Any]]:
        return self.archive_db.read(
            lambda conn: [
                dict(r)
                for r in conn.execute(
                    """
                    SELECT m.id, m.sha256, m.ext, m.thumb_ready
                    FROM media_map m
                    WHERE m.status = 'DONE' AND m.vision_status = 'PENDING' AND m.sha256 != ''
                      AND EXISTS (SELECT 1 FROM record_media rm WHERE rm.media_id = m.id)
                    ORDER BY m.id ASC LIMIT ?
                    """,
                    (int(limit),),
                ).fetchall()
            ]
        )

    async def process_text_record(self, record: dict[str, Any], settings: AppSettings) -> bool:
        if settings.embedding.provider == "disabled":
            return False
        rid = int(record["id"])
        chunks = self.fts_db.get_chunks_for_record(rid)
        if not chunks:
            # Ensure FTS chunks exist for record
            full_rec = self.archive_db.read(
                lambda conn: conn.execute("SELECT * FROM records WHERE id = ?", (rid,)).fetchone()
            )
            if full_rec is not None:
                self.fts_db.upsert_records(
                    [dict(full_rec)],
                    chunk_size=settings.embedding.chunk_size,
                    chunk_overlap=settings.embedding.chunk_overlap,
                )
                chunks = self.fts_db.get_chunks_for_record(rid)
        if not chunks:
            now = int(time.time() * 1000)
            await self.archive_db.write_async(
                lambda conn: conn.execute(
                    "UPDATE vector_status SET status = 'DONE', chunk_count = 0, last_error = '', updated_at = ? WHERE record_id = ?",
                    (now, rid),
                )
            )
            return True

        texts = [str(c.get("full_text") or c["text_preview"]) for c in chunks]
        chunk_ids = [int(c["chunk_id"]) for c in chunks]
        try:
            vecs: list[list[float]] = []
            for sub_t, _ in _iter_embed_batches(texts, chunk_ids, settings.embedding):
                try:
                    sub_v = await self.embedder.embed_texts(sub_t, settings.embedding)
                except Exception:
                    # Fallback item-by-item with tighter truncation for dense CJK / symbol sequences
                    sub_v = []
                    for single in sub_t:
                        v1 = await self.embedder.embed_texts([single[:900]], settings.embedding)
                        if not v1 or not v1[0]:
                            raise RuntimeError("单块向量模型返回空向量")
                        sub_v.append(v1[0])
                if not sub_v or len(sub_v) != len(sub_t):
                    raise RuntimeError("向量模型返回空向量或数量不匹配")
                vecs.extend(sub_v)
            if not vecs or not vecs[0]:
                raise RuntimeError("向量模型返回空向量")
            dim = len(vecs[0])
            fp = settings.embedding.fingerprint(effective_dim=dim)
            active = self.vector_store.active_info()["text"]
            # If an active index exists with a DIFFERENT fingerprint/dimension, never corrupt it in-place!
            if active["fingerprint"] and active["fingerprint"] != fp:
                await self.rebuild_text_shadow(settings)
                return True
            await asyncio.to_thread(self.vector_store.add_text_vectors, fp, dim, chunk_ids, vecs, flush=False)
            now = int(time.time() * 1000)
            await self.archive_db.write_async(
                lambda conn: conn.execute(
                    "UPDATE vector_status SET text_fingerprint = ?, status = 'DONE', chunk_count = ?, last_error = '', updated_at = ? WHERE record_id = ?",
                    (fp, len(chunk_ids), now, rid),
                )
            )
            return True
        except Exception as exc:
            err = str(exc)
            now = int(time.time() * 1000)
            await self.archive_db.write_async(
                lambda conn: conn.execute(
                    "UPDATE vector_status SET status = 'FAILED', last_error = ?, updated_at = ? WHERE record_id = ?",
                    (err[:300], now, rid),
                )
            )
            self._emit_alert("warn", f"文本向量化失败 (record #{rid}): {err[:160]}")
            return False

    async def process_text_batch(self, records: list[dict[str, Any]], settings: AppSettings) -> int:
        """High-throughput batch embedding for multiple records (maximizes GPU / ONNX batch efficiency & avoids per-row index fsync)."""
        if not records or settings.embedding.provider == "disabled":
            return 0
        try:
            empty_rids: list[int] = []
            # (record_id, chunk_ids, texts)
            prepared: list[tuple[int, list[int], list[str]]] = []
            for rec in records:
                rid = int(rec["id"])
                chunks = self.fts_db.get_chunks_for_record(rid)
                if not chunks:
                    full_rec = self.archive_db.read(
                        lambda conn, r_id=rid: conn.execute("SELECT * FROM records WHERE id = ?", (r_id,)).fetchone()
                    )
                    if full_rec is not None:
                        self.fts_db.upsert_records(
                            [dict(full_rec)],
                            chunk_size=settings.embedding.chunk_size,
                            chunk_overlap=settings.embedding.chunk_overlap,
                        )
                        chunks = self.fts_db.get_chunks_for_record(rid)
                if not chunks:
                    empty_rids.append(rid)
                else:
                    prepared.append(
                        (
                            rid,
                            [int(c["chunk_id"]) for c in chunks],
                            [str(c.get("full_text") or c["text_preview"]) for c in chunks],
                        )
                    )

            now = int(time.time() * 1000)
            if empty_rids:
                await self.archive_db.write_async(
                    lambda conn, rids=empty_rids, ts=now: conn.executemany(
                        "UPDATE vector_status SET status = 'DONE', chunk_count = 0, last_error = '', updated_at = ? WHERE record_id = ?",
                        [(ts, rid) for rid in rids],
                    )
                )

            if not prepared:
                return len(empty_rids)

            all_texts: list[str] = []
            all_cids: list[int] = []
            for _, cids, texts in prepared:
                all_cids.extend(cids)
                all_texts.extend(texts)

            # Embed in provider-safe token/char budgeted sub-batches (avoids Ollama n_batch=2048 overflow)
            all_vecs: list[list[float]] = []
            for sub_texts, _ in _iter_embed_batches(all_texts, all_cids, settings.embedding):
                sub_vecs = await self.embedder.embed_texts(sub_texts, settings.embedding)
                if not sub_vecs or len(sub_vecs) != len(sub_texts):
                    raise RuntimeError("批量向量模型返回数量不匹配")
                all_vecs.extend(sub_vecs)

            dim = len(all_vecs[0])
            fp = settings.embedding.fingerprint(effective_dim=dim)
            active = self.vector_store.active_info()["text"]
            if active["fingerprint"] and active["fingerprint"] != fp:
                await self.rebuild_text_shadow(settings)
                return len(records)

            await asyncio.to_thread(self.vector_store.add_text_vectors, fp, dim, all_cids, all_vecs, flush=False)
            done_ts = int(time.time() * 1000)
            updates = [(fp, len(cids), done_ts, rid) for rid, cids, _ in prepared]
            await self.archive_db.write_async(
                lambda conn, rows=updates: conn.executemany(
                    "UPDATE vector_status SET text_fingerprint = ?, status = 'DONE', chunk_count = ?, last_error = '', updated_at = ? WHERE record_id = ?",
                    rows,
                )
            )
            return len(empty_rids) + len(prepared)
        except Exception as exc:
            logger.warning("Batch vectorize failed (%s), falling back per-record", exc)
            ok = 0
            for rec in records:
                if await self.process_text_record(rec, settings):
                    ok += 1
            return ok

    async def process_vision_item(self, item: dict[str, Any], settings: AppSettings) -> bool:
        if settings.vision.provider == "disabled" or not settings.vision.model.strip():
            return False
        mid = int(item["id"])
        sha256_hex = str(item["sha256"])
        ext = str(item["ext"])
        try:
            path = (
                safe_media_path(self.paths.media_thumb_dir, sha256_hex, "webp")
                if int(item.get("thumb_ready") or 0) == 1
                else safe_media_path(self.paths.media_orig_dir, sha256_hex, ext)
            )
            if not path.is_file():
                path = safe_media_path(self.paths.media_orig_dir, sha256_hex, ext)
            img_bytes = await asyncio.to_thread(path.read_bytes)
            vec = await self.embedder.embed_image(img_bytes, settings.vision)
            if not vec:
                raise RuntimeError("视觉模型未返回向量")
            dim = len(vec)
            fp = settings.vision.fingerprint(effective_dim=dim)
            # Serialize only publication, not inference. A replacement between
            # the two checks leaves its queued state intact and the stale vector
            # invisible to search until the new worker replaces the same key.
            async with self._vision_commit:
                still_current = self.archive_db.read(
                    lambda conn: conn.execute(
                        "SELECT 1 FROM media_map WHERE id=? AND status='DONE' AND sha256=?",
                        (mid, sha256_hex),
                    ).fetchone()
                )
                if not still_current:
                    return False
                await asyncio.to_thread(self.vector_store.add_vision_vectors, fp, dim, [mid], [vec], flush=False)
                now = int(time.time() * 1000)
                updated = await self.archive_db.write_async(
                    lambda conn: conn.execute(
                        """UPDATE media_map SET vision_status='DONE', updated_at=?
                           WHERE id=? AND status='DONE' AND sha256=?""",
                        (now, mid, sha256_hex),
                    ).rowcount
                )
                return bool(updated)
        except Exception as exc:
            err = str(exc)
            now = int(time.time() * 1000)
            failed = await self.archive_db.write_async(
                lambda conn: conn.execute(
                    """UPDATE media_map SET vision_status='FAILED', last_error=?, updated_at=?
                       WHERE id=? AND status='DONE' AND sha256=?""",
                    (err[:300], now, mid, sha256_hex),
                ).rowcount
            )
            if failed:
                self._emit_alert("warn", f"视觉向量化失败 (media #{mid}): {err[:160]}")
            return False

    async def rebuild_text_shadow(self, settings: AppSettings) -> dict[str, Any]:
        """
        Zero-downtime Shadow Index rebuild:
        1. Probe embedding dimension -> derive immutable target fingerprint
        2. Stream records from archive.sqlite and chunk in memory WITHOUT touching live FTS5 or old text_chunks
        3. Build complete new index in a shadow file while live queries continue uninterrupted on old index
        4. Atomically promote shadow index AND only then commit refreshed text_chunks + vector_status
        """
        if settings.embedding.provider == "disabled":
            return {"ok": False, "error": "向量模型未启用"}

        probe = await self.embedder.embed_texts(["dimension probe"], settings.embedding)
        if not probe or not probe[0]:
            raise RuntimeError("模型维度探测失败，返回空向量")
        dim = len(probe[0])
        target_fp = settings.embedding.fingerprint(effective_dim=dim)

        record_ids = self.archive_db.read(
            lambda conn: [int(r[0]) for r in conn.execute("SELECT id FROM records ORDER BY id ASC").fetchall()]
        )
        total = len(record_ids)
        shadow = self.vector_store.create_shadow_space("text", target_fp, dim)
        self.vector_store.set_shadow_progress(
            active=True,
            kind="text",
            target_fingerprint=target_fp,
            processed=0,
            total=total,
            last_error="",
        )
        self._emit_alert("info", f"开始影子重建文本向量索引 (dim={dim}, fp={target_fp}, total={total})")

        processed = 0
        # Store lightweight (chunk_count, original_updated_at) only — never retain 75k full chunk payloads in RAM!
        record_snapshots: dict[int, tuple[int, int]] = {}
        failed_records: dict[int, str] = {}
        consecutive_chunk_failures = 0
        succeeded_chunks = 0
        try:
            batch_size = 50
            for start in range(0, total, batch_size):
                batch_ids = record_ids[start : start + batch_size]
                placeholders = ",".join("?" for _ in batch_ids)
                rows = self.archive_db.read(
                    lambda conn, ph=placeholders, ids=batch_ids: [
                        dict(r)
                        for r in conn.execute(
                            f"SELECT id, title, plain_text, content, updated_at FROM records WHERE id IN ({ph}) ORDER BY id ASC",
                            ids,
                        ).fetchall()
                    ]
                )
                batch_texts: list[str] = []
                batch_cids: list[int] = []
                cid_to_rid: dict[int, int] = {}
                for row in rows:
                    rid = int(row["id"])
                    orig_updated = int(row.get("updated_at") or 0)
                    title = str(row.get("title") or "")
                    plain = str(row.get("plain_text") or row.get("content") or "")
                    searchable = f"{title}\n{plain}".strip() if title else plain
                    chunks = chunk_text(
                        searchable,
                        chunk_size=settings.embedding.chunk_size,
                        overlap=settings.embedding.chunk_overlap,
                    )
                    if chunks:
                        for c in chunks:
                            cid = deterministic_chunk_id(rid, c.chunk_index)
                            batch_texts.append(c.text)
                            batch_cids.append(cid)
                            cid_to_rid[cid] = rid
                    record_snapshots[rid] = (len(chunks), orig_updated)
                    processed += 1

                for sub_texts, sub_cids in _iter_embed_batches(batch_texts, batch_cids, settings.embedding):
                    try:
                        vecs = await self.embedder.embed_texts(sub_texts, settings.embedding)
                        if not vecs or len(vecs) != len(sub_texts):
                            raise RuntimeError("影子重建批量向量返回数量不匹配")
                        await asyncio.to_thread(shadow.add_batch, sub_cids, vecs)
                        succeeded_chunks += len(sub_cids)
                        consecutive_chunk_failures = 0
                    except Exception as batch_exc:
                        logger.warning("Shadow batch embed failed (%s), falling back per-chunk", batch_exc)
                        batch_succeeded = 0
                        last_item_exc: Exception = batch_exc
                        for single_t, single_cid in zip(sub_texts, sub_cids):
                            try:
                                v1 = await self.embedder.embed_texts([single_t[:900]], settings.embedding)
                                if not v1 or not v1[0]:
                                    raise RuntimeError("单块返回空向量")
                                await asyncio.to_thread(shadow.add_batch, [single_cid], v1)
                                succeeded_chunks += 1
                                batch_succeeded += 1
                                consecutive_chunk_failures = 0
                            except Exception as item_exc:
                                last_item_exc = item_exc
                                consecutive_chunk_failures += 1
                                bad_rid = cid_to_rid.get(single_cid)
                                if bad_rid is not None and bad_rid not in failed_records:
                                    failed_records[bad_rid] = str(item_exc)[:300]
                                if consecutive_chunk_failures >= 3:
                                    raise item_exc from batch_exc
                        # If an entire sub-batch failed with zero progress, abort instead of promoting an empty shadow index
                        if batch_succeeded == 0 and succeeded_chunks == 0:
                            raise last_item_exc from batch_exc

                self.vector_store.set_shadow_progress(
                    active=True,
                    kind="text",
                    target_fingerprint=target_fp,
                    processed=processed,
                    total=total,
                )

            # Atomically flip live vector pointer first, then stream-refresh text_chunks in small batches
            await asyncio.to_thread(self.vector_store.promote_shadow_space, "text", shadow)
            for idx in range(0, len(record_ids), 200):
                chunk_batch_ids = record_ids[idx : idx + 200]
                ph = ",".join("?" for _ in chunk_batch_ids)
                ref_rows = self.archive_db.read(
                    lambda conn, p=ph, ids=chunk_batch_ids: [
                        dict(r)
                        for r in conn.execute(
                            f"SELECT id, title, plain_text, content, updated_at FROM records WHERE id IN ({p}) ORDER BY id ASC",
                            ids,
                        ).fetchall()
                    ]
                )
                chunk_updates: list[tuple[int, list[Any]]] = []
                for row in ref_rows:
                    rid = int(row["id"])
                    snap = record_snapshots.get(rid)
                    if snap is not None and int(row.get("updated_at") or 0) != snap[1]:
                        # Record was updated during shadow rebuild — keep newer FTS chunks untouched
                        continue
                    title = str(row.get("title") or "")
                    plain = str(row.get("plain_text") or row.get("content") or "")
                    searchable = f"{title}\n{plain}".strip() if title else plain
                    chunks = chunk_text(
                        searchable,
                        chunk_size=settings.embedding.chunk_size,
                        overlap=settings.embedding.chunk_overlap,
                    )
                    chunk_updates.append((rid, chunks))
                if chunk_updates:
                    await asyncio.to_thread(self.fts_db.replace_text_chunks_batch, chunk_updates)

            now = int(time.time() * 1000)

            def _mark_all_done(conn):
                for rid in record_ids:
                    snap = record_snapshots.get(rid)
                    if snap is None:
                        continue
                    cnt, orig_updated = snap
                    # Never overwrite vector_status if record was modified concurrently during shadow rebuild
                    cur_row = conn.execute("SELECT updated_at FROM records WHERE id = ?", (rid,)).fetchone()
                    if cur_row is None or int(cur_row["updated_at"] or 0) != orig_updated:
                        continue
                    if rid in failed_records:
                        conn.execute(
                            """
                            INSERT INTO vector_status (record_id, text_fingerprint, status, chunk_count, last_error, updated_at)
                            VALUES (?, ?, 'FAILED', ?, ?, ?)
                            ON CONFLICT(record_id) DO UPDATE SET
                                text_fingerprint=excluded.text_fingerprint,
                                status='FAILED',
                                chunk_count=excluded.chunk_count,
                                last_error=excluded.last_error,
                                updated_at=excluded.updated_at
                            """,
                            (rid, target_fp, cnt, failed_records[rid], now),
                        )
                    else:
                        conn.execute(
                            """
                            INSERT INTO vector_status (record_id, text_fingerprint, status, chunk_count, last_error, updated_at)
                            VALUES (?, ?, 'DONE', ?, '', ?)
                            ON CONFLICT(record_id) DO UPDATE SET
                                text_fingerprint=excluded.text_fingerprint,
                                status='DONE',
                                chunk_count=excluded.chunk_count,
                                last_error='',
                                updated_at=excluded.updated_at
                            """,
                            (rid, target_fp, cnt, now),
                        )

            await self.archive_db.write_async(_mark_all_done)
            self.vector_store.set_shadow_progress(
                active=False,
                kind="text",
                target_fingerprint=target_fp,
                processed=total,
                total=total,
                last_error="",
            )
            self._emit_alert("info", f"影子重建完成并已原子切换至新向量索引 (fp={target_fp}, dim={dim})")
            return {"ok": True, "fingerprint": target_fp, "dimensions": dim, "processed": processed}
        except Exception as exc:
            err = str(exc)
            self.vector_store.set_shadow_progress(
                active=False,
                kind="text",
                target_fingerprint=target_fp,
                processed=processed,
                total=total,
                last_error=err,
            )
            self._emit_alert("error", f"影子重建失败（旧索引未受影响）: {err[:160]}")
            raise
