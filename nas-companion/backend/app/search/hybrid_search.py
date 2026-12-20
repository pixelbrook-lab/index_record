from __future__ import annotations

import asyncio
import json
import logging
import time
from dataclasses import dataclass, field
from typing import Any

from app.config import AppSettings
from app.db.archive_db import ArchiveDB
from app.db.fts_db import FtsFilter, SearchFtsDB
from app.search.embedder import EmbeddingClient
from app.search.tokenizer import (
    CONTROL_ZERO_WIDTH_RE,
    build_fts5_match_query,
    extract_highlight_terms,
    extract_snippet,
)
from app.search.vector_store import VectorStoreManager
from app.security import sanitize_external_url
from app.services.content_render import default_proxy_url

logger = logging.getLogger("index_record_nas.hybrid_search")

RRF_K = 60.0
WEIGHT_TEXT_EXACT = 1.25
WEIGHT_OCR_EXACT = 1.15
WEIGHT_TEXT_SEMANTIC = 1.0
WEIGHT_IMAGE_VISUAL = 1.0

ALL_SOURCES = ("TEXT_EXACT", "OCR_EXACT", "TEXT_SEMANTIC", "IMAGE_VISUAL")
VALID_SEARCH_SORTS = frozenset({"relevance", "capture_desc", "capture_asc", "publish_desc"})


@dataclass
class SearchRequestParams:
    query: str
    sources: list[str] = field(default_factory=lambda: list(ALL_SOURCES))
    limit: int = 60
    offset: int = 0
    start_millis: int | None = None
    end_millis: int | None = None
    platforms: list[str] = field(default_factory=list)
    types: list[str] = field(default_factory=list)
    only_primary: bool = False
    only_with_images: bool = False
    only_starred: bool = False
    tag: str | None = None
    author: str | None = None
    sort: str = "relevance"
    web: bool = False
    group_index: Any = None
    group_topics: bool = False


def fuse_rrf(
    *,
    text_exact_ids: list[int],
    ocr_exact_hits: list[dict[str, Any]],
    text_semantic_hits: list[tuple[int, float, dict[str, Any] | None]],
    image_visual_hits: list[tuple[int, str, float]],
    k: float = RRF_K,
) -> list[dict[str, Any]]:
    """4-way Reciprocal Rank Fusion matching Android RrfFusion weights & semantics."""
    acc: dict[int, dict[str, Any]] = {}

    def _entry(rid: int) -> dict[str, Any]:
        if rid not in acc:
            acc[rid] = {
                "record_id": rid,
                "score": 0.0,
                "sources": [],
                "text_similarity": None,
                "best_chunk": None,
                "ocr_hits": [],
                "visual_hits": [],
            }
        return acc[rid]

    for idx, rid in enumerate(text_exact_ids):
        e = _entry(rid)
        e["score"] += WEIGHT_TEXT_EXACT / (k + idx + 1)
        if "TEXT_EXACT" not in e["sources"]:
            e["sources"].append("TEXT_EXACT")

    for idx, hit in enumerate(ocr_exact_hits):
        rid = int(hit["record_id"])
        e = _entry(rid)
        e["score"] += WEIGHT_OCR_EXACT / (k + idx + 1)
        if "OCR_EXACT" not in e["sources"]:
            e["sources"].append("OCR_EXACT")
        for img in hit.get("matched_images") or []:
            if not any(
                x["image_url"] == img["image_url"] and x["ocr_text"] == img["ocr_text"]
                for x in e["ocr_hits"]
            ):
                e["ocr_hits"].append(img)

    seen_sem: set[int] = set()
    sem_rank = 0
    for rid, sim, chunk in text_semantic_hits:
        if rid in seen_sem:
            continue
        seen_sem.add(rid)
        sem_rank += 1
        e = _entry(rid)
        e["score"] += WEIGHT_TEXT_SEMANTIC / (k + sem_rank)
        if "TEXT_SEMANTIC" not in e["sources"]:
            e["sources"].append("TEXT_SEMANTIC")
        if e["text_similarity"] is None:
            e["text_similarity"] = float(sim)
            e["best_chunk"] = chunk

    seen_vis: set[int] = set()
    vis_rank = 0
    for rid, img_url, sim in image_visual_hits:
        e = _entry(rid)
        if rid not in seen_vis:
            seen_vis.add(rid)
            vis_rank += 1
            e["score"] += WEIGHT_IMAGE_VISUAL / (k + vis_rank)
            if "IMAGE_VISUAL" not in e["sources"]:
                e["sources"].append("IMAGE_VISUAL")
        if img_url and not any(v["image_url"] == img_url for v in e["visual_hits"]):
            e["visual_hits"].append({"image_url": img_url, "similarity": float(sim)})

    fused = list(acc.values())
    fused.sort(key=lambda item: item["score"], reverse=True)
    return fused


class HybridSearchService:
    def __init__(
        self,
        archive_db: ArchiveDB,
        fts_db: SearchFtsDB,
        vector_store: VectorStoreManager,
        embedder: EmbeddingClient,
    ):
        self.archive_db = archive_db
        self.fts_db = fts_db
        self.vector_store = vector_store
        self.embedder = embedder

    async def search(self, req: SearchRequestParams, settings: AppSettings) -> dict[str, Any]:
        started = time.perf_counter()
        trimmed = CONTROL_ZERO_WIDTH_RE.sub(" ", req.query or "").strip()
        effective_limit = max(1, min(200, int(req.limit or 60)))
        effective_offset = max(0, int(req.offset or 0))
        sort_mode = (req.sort or "relevance").strip().lower()
        if sort_mode not in VALID_SEARCH_SORTS:
            sort_mode = "relevance"
        needed_window = min(600, max(40, effective_offset + effective_limit))
        # Fixed candidate pool for paged Web searches. Android retains its original window.
        route_limit = 600 if req.web else max(40, needed_window)
        sources = {s.upper() for s in (req.sources or ALL_SOURCES) if s.upper() in ALL_SOURCES}
        vec_meta = self.vector_store.active_info()["text"]

        def _empty_resp(err: str | None = None, *, terms_list: list[str] | None = None, used_vec: bool = False) -> dict[str, Any]:
            return {
                "query": trimmed,
                "highlight_terms": terms_list or [],
                "used_vector_search": used_vec,
                "latency_ms": max(1, int((time.perf_counter() - started) * 1000)),
                "embedding_provider": settings.embedding.provider,
                "embedding_model": settings.embedding.model,
                "vector_dimensions": int(vec_meta.get("dimensions") or 0),
                "sort": sort_mode,
                "offset": effective_offset,
                "route_counts": {s: 0 for s in ALL_SOURCES},
                "results": [],
                "total": 0,
                "error_message": err,
            }

        if not trimmed or not sources:
            return _empty_resp()

        start_ms = req.start_millis
        end_ms = req.end_millis
        if start_ms is not None and end_ms is not None and start_ms > end_ms:
            start_ms, end_ms = end_ms, start_ms

        terms = extract_highlight_terms(trimmed)
        semantic_query = trimmed[:512]
        has_meaningful_query = bool(build_fts5_match_query(semantic_query))
        author_q = (req.author or "").strip() or None
        flt = FtsFilter(
            start_millis=start_ms,
            end_millis=end_ms,
            platforms=req.platforms or None,
            types=req.types or None,
            only_primary=req.only_primary,
            only_with_images=req.only_with_images,
            only_starred=req.only_starred,
            tag=req.tag,
        )

        # Author filter is resolved directly against authoritative archive.sqlite so existing
        # derived FTS indexes remain 100% accurate even before a full FTS rebuild.
        author_allowed_ids: set[int] | None = None
        if author_q:
            escaped_author = author_q.lower().replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
            like_pat = f"%{escaped_author}%"
            author_allowed_ids = await asyncio.to_thread(
                self.archive_db.read,
                lambda conn: {
                    int(r[0])
                    for r in conn.execute(
                        "SELECT id FROM records WHERE LOWER(author_name) LIKE ? ESCAPE '\\' OR LOWER(author_id) = ?",
                        (like_pat, author_q.lower()),
                    ).fetchall()
                },
            )
            if not author_allowed_ids:
                return _empty_resp(terms_list=terms)

        run_text_exact = "TEXT_EXACT" in sources
        run_ocr_exact = "OCR_EXACT" in sources
        run_text_sem = "TEXT_SEMANTIC" in sources
        run_img_vis = "IMAGE_VISUAL" in sources

        def _run_fts_stage():
            t_ids = (
                self.fts_db.search_text_exact(trimmed, limit=route_limit * (3 if author_allowed_ids is not None else 1), flt=flt)
                if run_text_exact
                else []
            )
            o_hits = (
                self.fts_db.search_ocr_exact(trimmed, limit=route_limit * (3 if author_allowed_ids is not None else 1), flt=flt)
                if run_ocr_exact
                else []
            )
            f_allowed = self.fts_db.get_matching_record_ids(flt) if (run_text_sem or run_img_vis) else None
            return t_ids, o_hits, f_allowed

        text_exact_ids, ocr_exact_hits, fts_allowed = await asyncio.to_thread(_run_fts_stage)
        if author_allowed_ids is not None:
            text_exact_ids = [rid for rid in text_exact_ids if rid in author_allowed_ids][:route_limit]
            ocr_exact_hits = [h for h in ocr_exact_hits if int(h["record_id"]) in author_allowed_ids][:route_limit]

        allowed_ids: set[int] | None = None
        if run_text_sem or run_img_vis:
            if fts_allowed is not None and author_allowed_ids is not None:
                allowed_ids = fts_allowed & author_allowed_ids
            elif fts_allowed is not None:
                allowed_ids = fts_allowed
            elif author_allowed_ids is not None:
                allowed_ids = author_allowed_ids

        used_vector = False
        semantic_error: str | None = None
        text_semantic_hits: list[tuple[int, float, dict[str, Any] | None]] = []
        image_visual_hits: list[tuple[int, str, float]] = []

        async def _run_text_semantic() -> None:
            nonlocal used_vector, semantic_error, text_semantic_hits
            if not run_text_sem:
                return
            if settings.embedding.provider == "disabled":
                if not run_text_exact and not run_ocr_exact:
                    semantic_error = "NAS 尚未配置文本向量模型，请前往控制中心配置或勾选精确/OCR搜索"
                return
            vec_info = self.vector_store.active_info()["text"]
            if vec_info["count"] == 0 or not has_meaningful_query:
                return
            try:
                q_vec = await self.embedder.embed_query(semantic_query, settings.embedding)
                if not q_vec:
                    return
                used_vector = True
                if allowed_ids is not None and len(allowed_ids) == 0:
                    return
                total_vecs = int(vec_info["count"])

                def _search_text_adaptive() -> list[tuple[int, float, dict[str, Any] | None]]:
                    # For narrow filtered subsets (minority platforms / author / tag), perform exact vector scoring
                    # over candidate chunks so HNSW approximation never drops minority-platform results.
                    if allowed_ids is not None and len(allowed_ids) <= 4000:
                        chunk_map = self.fts_db.get_chunks_for_records(list(allowed_ids))
                        if not chunk_map:
                            return []
                        raw_hits = self.vector_store.search_text_subset(
                            q_vec,
                            list(chunk_map.keys()),
                            top_k=max(route_limit * 4, 240),
                            min_similarity=0.20,
                        )
                        best_by_record: dict[int, tuple[float, dict[str, Any] | None]] = {}
                        for h in raw_hits:
                            info = chunk_map.get(h.key)
                            if info is None:
                                continue
                            rid = int(info["record_id"])
                            prev = best_by_record.get(rid)
                            if prev is None or h.similarity > prev[0]:
                                best_by_record[rid] = (h.similarity, info)
                        ordered = sorted(best_by_record.items(), key=lambda kv: kv[1][0], reverse=True)[:route_limit]
                        return [(rid, sim, info) for rid, (sim, info) in ordered]

                    if allowed_ids is None:
                        budgets = [min(total_vecs, route_limit * 4)]
                    else:
                        # Escalate global top_k when filtering broader subsets
                        budgets = []
                        for k_cand in (
                            max(route_limit * 8, 1000),
                            max(route_limit * 32, 6000),
                            min(total_vecs, 24000),
                        ):
                            capped = min(total_vecs, k_cand)
                            if capped > 0 and capped not in budgets:
                                budgets.append(capped)
                    best_by_record = {}
                    for top_k in budgets:
                        raw_hits = self.vector_store.search_text(q_vec, top_k=top_k, min_similarity=0.20)
                        if not raw_hits:
                            return []
                        chunk_map = self.fts_db.get_chunk_info_map([h.key for h in raw_hits])
                        best_by_record.clear()
                        for h in raw_hits:
                            info = chunk_map.get(h.key)
                            if info is None:
                                continue
                            rid = int(info["record_id"])
                            if allowed_ids is not None and rid not in allowed_ids:
                                continue
                            prev = best_by_record.get(rid)
                            if prev is None or h.similarity > prev[0]:
                                best_by_record[rid] = (h.similarity, info)
                        if len(best_by_record) >= route_limit or len(raw_hits) < top_k:
                            break
                    ordered = sorted(best_by_record.items(), key=lambda kv: kv[1][0], reverse=True)[:route_limit]
                    return [(rid, sim, info) for rid, (sim, info) in ordered]

                text_semantic_hits = await asyncio.to_thread(_search_text_adaptive)
            except Exception as exc:
                logger.warning("Text semantic search degraded: %s", exc)
                if not run_text_exact and not run_ocr_exact:
                    semantic_error = f"语义检索暂不可用：{exc}"

        async def _run_image_visual() -> None:
            nonlocal used_vector, semantic_error, image_visual_hits
            if not run_img_vis:
                return
            if settings.vision.provider == "disabled":
                return
            vis_info = self.vector_store.active_info()["vision"]
            if vis_info["count"] == 0 or not has_meaningful_query:
                return
            try:
                q_vec = await self.embedder.embed_visual_query(semantic_query, settings.vision)
                if not q_vec:
                    return
                used_vector = True
                if allowed_ids is not None and len(allowed_ids) == 0:
                    return
                is_siglip = "siglip" in (settings.vision.model or "").lower()
                base_min_sim = 0.075 if is_siglip else 0.18
                total_vis = int(vis_info["count"])

                def _search_vision_adaptive() -> list[tuple[int, str, float]]:
                    # Exact subset visual scoring for narrow platform/author/tag filters
                    if allowed_ids is not None and len(allowed_ids) <= 4000:
                        allowed_list = list(allowed_ids)

                        def _fetch_allowed_media(conn):
                            by_mid: dict[int, list[tuple[int, str]]] = {}
                            for start in range(0, len(allowed_list), 500):
                                batch = allowed_list[start : start + 500]
                                ph = ",".join("?" for _ in batch)
                                for r in conn.execute(
                                    f"""
                                    SELECT m.id AS media_id, m.url, rm.record_id
                                    FROM record_media rm
                                    JOIN media_map m ON m.id = rm.media_id
                                    WHERE rm.record_id IN ({ph}) AND m.vision_status = 'DONE'
                                    """,
                                    batch,
                                ).fetchall():
                                    by_mid.setdefault(int(r["media_id"]), []).append((int(r["record_id"]), str(r["url"])))
                            return by_mid

                        by_media = self.archive_db.read(_fetch_allowed_media)
                        if not by_media:
                            return []
                        raw_hits = self.vector_store.search_vision_subset(
                            q_vec,
                            list(by_media.keys()),
                            top_k=route_limit * 2,
                            min_similarity=base_min_sim,
                        )
                        if not raw_hits:
                            return []
                        filtered_hits = raw_hits
                        if is_siglip:
                            top_sim = float(raw_hits[0].similarity)
                            if top_sim < 0.082:
                                return []
                            dynamic_floor = max(base_min_sim, top_sim * 0.62)
                            filtered_hits = [h for h in raw_hits if float(h.similarity) >= dynamic_floor]
                        out_sub: list[tuple[int, str, float]] = []
                        for h in filtered_hits:
                            for rid, url in by_media.get(h.key, []):
                                out_sub.append((rid, url, h.similarity))
                        return out_sub[: route_limit * 2]

                    if allowed_ids is None:
                        budgets = [min(total_vis, route_limit * 2)]
                    else:
                        budgets = []
                        for k_cand in (
                            max(route_limit * 6, 800),
                            max(route_limit * 24, 4000),
                            min(total_vis, 16000),
                        ):
                            capped = min(total_vis, k_cand)
                            if capped > 0 and capped not in budgets:
                                budgets.append(capped)
                    out: list[tuple[int, str, float]] = []
                    for top_k in budgets:
                        raw_hits = self.vector_store.search_vision(q_vec, top_k=top_k, min_similarity=base_min_sim)
                        if not raw_hits:
                            return []
                        filtered_hits = raw_hits
                        if is_siglip:
                            top_sim = float(raw_hits[0].similarity)
                            if top_sim < 0.082:
                                return []
                            # Use gentler relative floor when narrowed by platform/author/tag filter
                            floor_ratio = 0.62 if allowed_ids is not None else 0.72
                            dynamic_floor = max(base_min_sim, top_sim * floor_ratio)
                            filtered_hits = [h for h in raw_hits if float(h.similarity) >= dynamic_floor]
                            if not filtered_hits:
                                return []
                        media_ids = [h.key for h in filtered_hits]
                        media_rows = self.archive_db.read(
                            lambda conn, mids=media_ids: [
                                dict(r)
                                for r in conn.execute(
                                    f"""
                                    SELECT m.id AS media_id, m.url, rm.record_id
                                    FROM media_map m
                                    JOIN record_media rm ON rm.media_id = m.id
                                    WHERE m.id IN ({','.join('?' for _ in mids)})
                                    """,
                                    mids,
                                ).fetchall()
                            ]
                        )
                        by_media: dict[int, list[tuple[int, str]]] = {}
                        for r in media_rows:
                            by_media.setdefault(int(r["media_id"]), []).append((int(r["record_id"]), str(r["url"])))
                        out = []
                        for h in filtered_hits:
                            for rid, url in by_media.get(h.key, []):
                                if allowed_ids is not None and rid not in allowed_ids:
                                    continue
                                out.append((rid, url, h.similarity))
                        if len(out) >= route_limit or len(raw_hits) < top_k:
                            break
                    return out[: route_limit * 2]

                image_visual_hits = await asyncio.to_thread(_search_vision_adaptive)
            except Exception as exc:
                logger.warning("Visual image search degraded: %s", exc)
                if not run_text_exact and not run_ocr_exact and not run_text_sem:
                    semantic_error = f"以文搜图暂不可用：{exc}"

        await asyncio.gather(_run_text_semantic(), _run_image_visual())

        fused_all = fuse_rrf(
            text_exact_ids=text_exact_ids,
            ocr_exact_hits=ocr_exact_hits,
            text_semantic_hits=text_semantic_hits,
            image_visual_hits=image_visual_hits,
        )
        route_counts = {
            "TEXT_EXACT": len(text_exact_ids),
            "OCR_EXACT": len(ocr_exact_hits),
            "TEXT_SEMANTIC": len(text_semantic_hits),
            "IMAGE_VISUAL": len(image_visual_hits),
        }

        if not fused_all:
            resp = _empty_resp(semantic_error, terms_list=terms, used_vec=used_vector)
            resp["route_counts"] = route_counts
            return resp

        if sort_mode == "relevance":
            window = fused_all[:600] if req.web else fused_all
        else:
            # Cap time-resorted window to 600 top candidates so sorting remains sub-10ms
            window = fused_all[:600]
            total_fused = len(window)
            window_ids = [c["record_id"] for c in window]
            time_rows = await asyncio.to_thread(
                self.archive_db.read,
                lambda conn: {
                    int(r["id"]): (int(r["capture_time"]), int(r["publish_time"]))
                    for r in conn.execute(
                        f"SELECT id, capture_time, publish_time FROM records WHERE id IN ({','.join('?' for _ in window_ids)})",
                        window_ids,
                    ).fetchall()
                },
            )
            if sort_mode == "capture_desc":
                window.sort(key=lambda c: (time_rows.get(c["record_id"], (0, 0))[0], c["score"]), reverse=True)
            elif sort_mode == "capture_asc":
                window.sort(key=lambda c: (time_rows.get(c["record_id"], (0, 0))[0], -c["score"]))
            elif sort_mode == "publish_desc":
                window.sort(
                    key=lambda c: (
                        time_rows.get(c["record_id"], (0, 0))[1] or time_rows.get(c["record_id"], (0, 0))[0],
                        c["score"],
                    ),
                    reverse=True,
                )
        matched_count = len(window)
        if req.group_index is not None:
            window = await asyncio.to_thread(req.group_index.group, window, by_topic=req.group_topics)
        total_fused = len(window)
        fused = window[effective_offset : effective_offset + effective_limit]

        if not fused:
            resp = _empty_resp(None, terms_list=terms, used_vec=used_vector)
            resp["total"] = total_fused
            resp["route_counts"] = route_counts
            return resp

        rids = [c["record_id"] for c in fused]

        def _fetch_records(conn):
            placeholders = ",".join("?" for _ in rids)
            rec_rows = {
                int(r["id"]): dict(r)
                for r in conn.execute(f"SELECT * FROM records WHERE id IN ({placeholders})", rids).fetchall()
            }
            media_rows = conn.execute(
                f"""
                SELECT rm.record_id, m.id AS media_id, m.url, m.sha256, m.ext, m.status, m.thumb_ready
                FROM record_media rm
                JOIN media_map m ON m.id = rm.media_id
                WHERE rm.record_id IN ({placeholders})
                ORDER BY rm.position ASC
                """,
                rids,
            ).fetchall()
            media_by_rec: dict[int, list[dict[str, Any]]] = {}
            for m in media_rows:
                md = dict(m)
                if md["status"] == "DONE" and md["sha256"]:
                    md["thumb_url"] = f"/api/v1/media/{md['sha256']}?thumb=1"
                    md["orig_url"] = f"/api/v1/media/{md['sha256']}"
                else:
                    md["thumb_url"] = default_proxy_url(md["url"], thumb=True)
                    md["orig_url"] = default_proxy_url(md["url"], thumb=False)
                media_by_rec.setdefault(int(md["record_id"]), []).append(md)
            return rec_rows, media_by_rec

        rec_map, media_by_rec = await asyncio.to_thread(self.archive_db.read, _fetch_records)

        results: list[dict[str, Any]] = []
        for cand in fused:
            rid = cand["record_id"]
            rec = rec_map.get(rid)
            if rec is None:
                continue
            plain = rec.get("plain_text") or rec.get("content") or ""
            sources_list = cand["sources"]
            text_exact_snippet = extract_snippet(plain, terms, 140) if "TEXT_EXACT" in sources_list else None
            text_semantic_snippet = None
            if "TEXT_SEMANTIC" in sources_list:
                best_chunk = cand.get("best_chunk")
                if best_chunk and best_chunk.get("text_preview"):
                    text_semantic_snippet = extract_snippet(best_chunk["text_preview"], terms, 140)
                else:
                    text_semantic_snippet = extract_snippet(plain, terms, 140)

            rec_media = media_by_rec.get(rid, [])
            url_to_thumb = {
                str(m["url"]): str(m["thumb_url"])
                for m in rec_media
                if m.get("thumb_url")
            }
            url_to_orig = {
                str(m["url"]): str(m["orig_url"])
                for m in rec_media
                if m.get("orig_url")
            }

            matched_ocr_items = [
                {
                    "image_url": h["image_url"],
                    "thumb_url": url_to_thumb.get(h["image_url"]) or default_proxy_url(h["image_url"], thumb=True),
                    "orig_url": url_to_orig.get(h["image_url"]) or default_proxy_url(h["image_url"], thumb=False),
                    "snippet": extract_snippet(h["ocr_text"], terms, 120),
                }
                for h in cand["ocr_hits"]
            ]
            matched_visual_items = [
                {
                    "image_url": v["image_url"],
                    "thumb_url": url_to_thumb.get(v["image_url"]) or default_proxy_url(v["image_url"], thumb=True),
                    "orig_url": url_to_orig.get(v["image_url"]) or default_proxy_url(v["image_url"], thumb=False),
                    "similarity": round(float(v["similarity"]), 4),
                }
                for v in cand["visual_hits"]
            ]

            author_avatar = str(rec.get("author_avatar") or "")
            avatar_proxy = (
                default_proxy_url(author_avatar, thumb=True)
                if author_avatar.startswith(("http://", "https://"))
                else ""
            )

            try:
                rec_tags = json.loads(rec.get("tags_json") or "[]")
                if not isinstance(rec_tags, list):
                    rec_tags = []
            except Exception:
                rec_tags = []

            results.append(
                {
                    "record": {
                        "id": int(rec["id"]),
                        "clientRecordId": int(rec["client_record_id"]),
                        "platform": rec["platform"],
                        "recordType": rec["record_type"],
                        "sourceApp": rec["source_app"],
                        "platformId": rec["platform_id"],
                        "title": rec["title"],
                        "content": rec["content"],
                        "contentFormat": rec["content_format"],
                        "authorId": rec["author_id"],
                        "authorName": rec["author_name"],
                        "authorAvatar": author_avatar,
                        "authorAvatarProxy": avatar_proxy,
                        "sourceUrl": sanitize_external_url(str(rec.get("source_url") or "")),
                        "parentId": rec["parent_id"],
                        "publishTime": int(rec["publish_time"]),
                        "captureTime": int(rec["capture_time"]),
                        "extraMetadata": rec["extra_metadata"],
                        "isPrimary": bool(rec["is_primary"]),
                        "isStarred": bool(rec["is_starred"]),
                        "tags": rec_tags,
                        "imageCount": int(rec["image_count"]),
                        "charCount": len(plain),
                        "plainSnippet": extract_snippet(plain, terms, 160),
                        "media": rec_media[:4],
                    },
                    **({"thread": cand["thread"]} if "thread" in cand else {}),
                    "rrfScore": round(float(cand["score"]), 6),
                    "sources": sources_list,
                    "textExactSnippet": text_exact_snippet,
                    "textSemanticSnippet": text_semantic_snippet,
                    "textSimilarity": round(float(cand["text_similarity"]), 4)
                    if cand["text_similarity"] is not None
                    else None,
                    "matchedOcrItems": matched_ocr_items,
                    "matchedVisualItems": matched_visual_items,
                }
            )

        return {
            "query": trimmed,
            "highlight_terms": terms,
            "used_vector_search": used_vector,
            "latency_ms": max(1, int((time.perf_counter() - started) * 1000)),
            "embedding_provider": settings.embedding.provider,
            "embedding_model": settings.embedding.model,
            "vector_dimensions": int(vec_meta.get("dimensions") or 0),
            "sort": sort_mode,
            "offset": effective_offset,
            "route_counts": route_counts,
            "results": results,
            "total": total_fused,
            "matchedCount": matched_count,
            "windowFull": req.web and matched_count >= 600,
            "error_message": None if results else semantic_error,
        }
