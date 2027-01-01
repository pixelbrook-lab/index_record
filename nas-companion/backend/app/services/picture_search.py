"""Exact matches, local perceptual fingerprints, optional SigLIP similarity and provenance."""

from __future__ import annotations

import asyncio
import hashlib
import io
import logging

import numpy as np
from PIL import Image

from app.security import SecurityError, safe_media_path
from app.workers.media_worker import inspect_and_make_thumbnail

log = logging.getLogger("index_record_nas.picture_search")
_basis = np.cos(np.pi * np.arange(8)[:, None] * (np.arange(32) + 0.5) / 32)


def phash(raw: bytes) -> int:
    with Image.open(io.BytesIO(raw)) as image:
        if image.width * image.height > 4_000_000:
            raise ValueError("缩略图尺寸异常")
        pixels = np.asarray(image.convert("L").resize((32, 32), Image.Resampling.LANCZOS), np.float32)
    components = (_basis @ pixels @ _basis.T).ravel()[1:]
    bits = np.packbits(components > np.median(components))
    return int.from_bytes(bits.tobytes(), "big")


def index_hashes(app, progress):
    """Optional, bounded offline pass. Never makes requests to the source platform."""
    rows = app.archive_db.read(
        lambda c: c.execute(
            """SELECT DISTINCT m.sha256 FROM media_map m LEFT JOIN photo_prints h USING(sha256)
           WHERE m.status='DONE' AND m.thumb_ready=1 AND h.sha256 IS NULL AND m.sha256!=''"""
        ).fetchall()
    )
    batch = []
    indexed = skipped = 0

    def save():
        app.archive_db.write(lambda c: c.executemany("INSERT OR REPLACE INTO photo_prints VALUES(?,?)", batch))
        batch.clear()

    for i, (sha,) in enumerate(rows):
        progress(i, len(rows), "提取缩略图指纹")
        try:
            file = safe_media_path(app.paths.media_thumb_dir, sha, "webp")
            batch.append((sha, format(phash(file.read_bytes()), "016x")))
            indexed += 1
        except (OSError, ValueError, SecurityError, Image.DecompressionBombError):
            skipped += 1
        if len(batch) >= 128:
            save()
    if batch:
        save()
    return {"indexed": indexed, "skipped": skipped}


def _rank(c, sha, fingerprint, vectors, limit, source_limit=None):
    scores = {sha: ("exact", 1.0)}
    for row in c.execute("SELECT sha256,hash FROM photo_prints"):
        if row[0] == sha:
            continue
        dist = (int(row[1], 16) ^ fingerprint).bit_count()
        if dist <= 10:
            scores[row[0]] = ("near", 1 - dist / 63)
    if vectors:
        by_id = {h.key: h.similarity for h in vectors}
        marks = ",".join("?" for _ in by_id)
        for mid, key in c.execute(
            f"SELECT id,sha256 FROM media_map WHERE id IN ({marks}) AND status='DONE'", list(by_id)
        ):
            if key not in scores or (scores[key][0] == "visual" and by_id[mid] > scores[key][1]):
                scores[key] = ("visual", float(by_id[mid]))
    order = {"exact": 0, "near": 1, "visual": 2}
    keys = sorted(scores, key=lambda k: (order[scores[k][0]], -scores[k][1], k))[: max(limit * 4, 100)]
    marks = ",".join("?" for _ in keys)
    rows = c.execute(
        f"""SELECT m.sha256,m.id AS mediaId,m.width,m.height,r.id AS recordId,r.platform,r.platform_id AS platformId,
      r.author_name AS author,r.capture_time AS time,
      substr(coalesce(nullif(r.title,''),r.plain_text),1,110) AS title FROM media_map m
      JOIN record_media rm ON rm.media_id=m.id JOIN records r ON r.id=rm.record_id
      WHERE m.sha256 IN ({marks}) AND m.status='DONE' ORDER BY r.capture_time,r.id""",
        keys,
    )
    items = {}
    seen = set()
    for row in rows:
        key = row["sha256"]
        if source_limit and key in items and len(items[key]["sources"]) >= source_limit:
            continue
        if (key, row["recordId"]) in seen:
            continue
        seen.add((key, row["recordId"]))
        kind, sim = scores[key]
        item = items.setdefault(
            key,
            {
                "sha": key,
                "mediaId": row["mediaId"],
                "width": row["width"],
                "height": row["height"],
                "kind": kind,
                "score": round(sim, 4),
                "sources": [],
            },
        )
        item["sources"].append({k: row[k] for k in ("platform", "platformId", "recordId", "author", "time", "title")})
    return [items[k] for k in keys if k in items][:limit]


async def find_pictures(app, *, raw=None, media_id=None, limit=24, use_remote=False, original_sha=None,
                        source_limit=None, visual=True):
    settings = app.settings_manager.get()
    if media_id is not None:
        row = await asyncio.to_thread(
            app.archive_db.read,
            lambda c: c.execute(
                "SELECT sha256 FROM media_map WHERE id=? AND status='DONE'", (media_id,)
            ).fetchone(),
        )
        if not row:
            raise ValueError("图片尚未归档")
        sha = row[0]
        file = await asyncio.to_thread(app.worker_manager.media_worker.resolve_stored_file, sha, thumb=True)
        if not file:
            raise ValueError("归档文件缺失，请前往媒体修复")
        image = await asyncio.to_thread(file[0].read_bytes)
        if file[0].parent.parent.parent == app.paths.media_orig_dir:
            image = (
                await asyncio.to_thread(
                    inspect_and_make_thumbnail, image, max_pixels=settings.workers.max_image_pixels
                )
            )[-1]
    else:
        *_, stored, image = await asyncio.to_thread(
            inspect_and_make_thumbnail, raw, max_pixels=settings.workers.max_image_pixels
        )
        # Mobile clients can hash the original and send only a metadata-free preview.
        sha = original_sha or hashlib.sha256(stored).hexdigest()
    fp = await asyncio.to_thread(phash, image)
    hits = []
    reason = ""
    cfg = settings.vision
    if not visual:
        items = await asyncio.to_thread(
            app.archive_db.read, lambda c: _rank(c, sha, fp, hits, limit, source_limit)
        )
        return {"items": items, "notice": "", "external": False}
    vector = (await asyncio.to_thread(app.vector_store.active_info))["vision"]
    if cfg.provider == "disabled" or not vector["count"]:
        reason = "视觉索引未就绪，已按文件与图片指纹匹配"
    elif cfg.provider != "local_onnx" and not use_remote:
        reason = "未授权向外部模型发送缩略图，仅使用本地指纹与文件匹配"
    elif vector["fingerprint"] != cfg.fingerprint(effective_dim=vector["dimensions"]):
        reason = "视觉模型与索引不一致，仅使用本地指纹与文件匹配"
    else:
        try:
            vec = await app.embedder.embed_image(image, cfg)
            if not vec or len(vec) != vector["dimensions"]:
                raise ValueError("模型返回了不兼容的向量")
            hits = await asyncio.to_thread(app.vector_store.search_vision, vec, top_k=100, min_similarity=0.35)
        except Exception:
            log.warning("Image embedding unavailable, using local matches")
            reason = "视觉检索暂不可用，已保留本地指纹和文件匹配结果"
    items = await asyncio.to_thread(
        app.archive_db.read, lambda c: _rank(c, sha, fp, hits, limit, source_limit)
    )
    return {"items": items, "notice": reason, "external": cfg.provider not in ("disabled", "local_onnx")}
